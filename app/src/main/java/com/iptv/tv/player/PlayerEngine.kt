package com.iptv.tv.player

import android.content.Context
import android.view.View
import com.iptv.tv.data.AspectMode
import com.iptv.tv.audio.AudioStreamKind
import com.iptv.tv.audio.AudioTier
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.data.PictureSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 实时识别的播放信息：测不到的那一项就是 null，UI 上不显示那一项。 */
data class StreamInfo(
    val quality: String? = null,   // 标清 / HD / FHD / 4K（按分辨率）
    val audio: String? = null,     // 立体声 / 单声道 / 5.1
    val bitrateKbps: Long? = null, // 实时测到的码率；测不到不显示
    val fps: Float? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val engineName: String = "",
) {
    companion object {
        fun qualityFor(width: Int, height: Int): String? = when {
            width <= 0 || height <= 0 -> null
            height >= 2160 || width >= 3840 -> "4K"
            height >= 1080 || width >= 1920 -> "FHD"
            height >= 720 || width >= 1280 -> "HD"
            else -> "标清"
        }

        fun audioFor(channelCount: Int): String? = when (channelCount) {
            0 -> null
            1 -> "单声道"
            2 -> "立体声"
            6 -> "5.1"
            8 -> "7.1"
            else -> "$channelCount 声道"
        }
    }
}

enum class PlayerState { IDLE, LOADING, PLAYING, BUFFERING, ERROR }

/**
 * 播放器引擎边界：Media3 与 mpv 都实现这个接口，UI 不直接碰引擎。
 * 哪个引擎效果好由用户在设置里切换（Media3 默认、可切 mpv，都是最新版内核）。
 */
interface PlayerEngine {
    val name: String
    fun createView(context: Context): View
    fun load(url: String)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun setAspect(mode: AspectMode)
    fun streamInfo(): StreamInfo?
    fun release()
    /** 画质增强设置：默认空实现（Media3 忽略）；mpv 重写应用着色器/均衡器。 */
    fun applyPictureSettings(settings: PictureSettings) {}
    /**
     * 只把当前画质设置“播种”进引擎实例、不立刻应用（2026-12-13）：
     * 新建/复用的 mpv 实例内部 picSettings 是代码默认值（重链），
     * 控制器在 ensureEngine 建好实例后、load 之前把用户当前存的设置
     * 喂进来，load 的轻量先行和稳定后挂的完整链读到的就是用户的选择，
     * 手动关掉的重链不会在切引擎/重置后自己复活。刻意不走
     * applyPictureSettings——那会立刻挂完整链、顶掉画质后置。
     * 默认空实现（Media3 忽略，行为不变）。
     */
    fun seedPictureSettings(settings: PictureSettings) {}
    /** 音效设置：默认空实现（Media3 忽略）；mpv 重写应用音频滤镜链。 */
    fun applyAudioSettings(settings: AudioSettings) {}
    /** V1.2 音效：带已解析渲染层级与直播/点播分类下发（ViewModel 解析渲染模式，
     *  引擎只负责构建+下发 af/audio-delay，绝不重载视频）。默认退回旧入口，
     *  Media3 不重写即继续忽略全部音效，播放行为不变。 */
    fun applyAudioSettings(settings: AudioSettings, tier: AudioTier, streamKind: AudioStreamKind) {
        applyAudioSettings(settings)
    }
    /** 引擎探到的直播/点播分类回调（mpv 读 duration/seekable 后分类上报，
     *  ViewModel 存状态供面板提示与下次下发）。默认空实现。 */
    fun setOnAudioStreamKind(cb: ((AudioStreamKind) -> Unit)?) {}
    /** Tier2 探测结果回调：true=afir 链被 mpv 接受，false=被拒已自动降 Tier1。
     *  ViewModel 负责缓存（AppStore）与提示；引擎不存盘。默认空实现。 */
    fun setOnAudioTier2Probe(cb: ((Boolean) -> Unit)?) {}
    /** Tier1 并联图（asplit/amix）探测结果回调（殿堂级 Phase 2）：true=并联图被
     *  mpv 接受，false=被拒已自动串行回退。ViewModel 负责缓存（AppStore）。
     *  默认空实现（Media3 忽略）。 */
    fun setOnAudioTier1ParallelProbe(cb: ((Boolean) -> Unit)?) {}
    /** 把同版本缓存的 Tier1 并联探测结论喂给引擎（殿堂级 Phase 2）：
     *  false=已知被拒，引擎从一开始就串行回退、不再下发并联图重探；
     *  true=已知通过，不再探；null=没测过/版本过期，下发后现场测。
     *  默认空实现（Media3 忽略）。 */
    fun setAudioTier1ParallelProbeCached(passed: Boolean?) {}
    /** 当前流是否直播（只读，供分类器输入）：Media3 可用 isCurrentMediaItemLive 实现；
     *  本次未改 Media3Engine（不在暂存文件集内、且音效只走 mpv），默认 null=未知，
     *  分类器按直播安全处理。mpv 路径同样传 null，只靠 duration/seekable。 */
    fun currentStreamIsLive(): Boolean? = null
    /** 切离本引擎时调用：默认暂停；Media3 重写为停播清缓冲（64MB 缓冲不常驻，
     *  2GB 电视双引擎缓冲合计不能超内存），实例保留复用，下次 load 重新 prepare。 */
    fun suspendForSwitch() { pause() }
    /** 音效重新探测（手动选极客时）：清引擎内探测闩锁并重探。默认空实现。 */
    fun requestAudioReprobe() {}
    /** 按住对比：true 显示原片（全部增强临时关闭），false 恢复当前增强设置。 */
    fun setCompareOriginal(showOriginal: Boolean) {}
    /** 引擎自己判断“播不下去”（如持续卡住、报错）时回调，由 Controller 决定重连。 */
    fun setOnError(onError: (String) -> Unit)
    /** 默认 mpv 启动失败回调（2026-12-12）：首帧超时 / 创建抛错时用，Media3 默认空实现。 */
    fun setOnMpvStartupTimeout(cb: (() -> Unit)?) {}
    /** load 真正执行回调（mpv 异步投递 mpv-io 后 loadfile 已发出）：
     *  控制器据此重起首帧看门狗，从实际执行时刻计时。默认空实现。 */
    fun setOnLoadExecuted(cb: (() -> Unit)?) {}
}

/**
 * 控制器：管当前引擎、断网自动重连、播放状态。
 * 重连策略：网闪断后 1s、2s、5s 退避重试，最多 5 次；再失败就停在 ERROR，等用户手动换台/换线路。
 * 不自动换线路（用户已定）：失败只重试同一条线路。
 */
class PlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val engineFactory: (EngineKind) -> PlayerEngine,
) {
    enum class EngineKind { MEDIA3, MPV }

    private var engine: PlayerEngine? = null
    private var cachedView: View? = null
    // 默认引擎 mpv（2026-12-12）：和 AppStore / ViewModel 的默认值对齐，
    // 启动即建 mpv，不用先 Media3 再手动切。Media3 只在 mpv 失败时兜底。
    private var currentKind: EngineKind = EngineKind.MPV
    private var currentUrl: String? = null
    private var reconnectJob: Job? = null
    private var infoJob: Job? = null
    /** 最近一次下发的画质设置（2026-12-13）：引擎还没建/刚重建时先存这儿，
     *  ensureEngine 建好实例立刻播种进去（和音效 Tier1 探测缓存同模式），
     *  切回 mpv、mpv 重置、兜底恢复后手动选择不丢、不复活默认重链。 */
    private var lastPictureSettings: PictureSettings? = null
    /** 信息条/菜单/面板是否可见（MainActivity 告知）：不可见且正在播时
     *  流信息轮询从 1 秒降到 5 秒，不再每秒唤醒根 Compose 重组。 */
    private var infoUiVisible: Boolean = false
    private var reconnectTries = 0
    /** 连按换台合并（2026-12-22）：play() 先防抖 90ms，窗口内连按
     *  只保留最后一台真正 load，中间台不 loadfile 不拉流；
     *  单次换台只多等 90ms（信息栏/冻帧立刻响应，感知不到）。
     *  切引擎/回退/暂停恢复走 doPlay 直达，不经防抖。 */
    private var zapJob: Job? = null
    private var zapTargetUrl: String? = null
    /** 连按合并开始前的播放状态：窗口内连按回正在播的台时恢复它，
     *  否则 doPlay 同台守卫直接返回、状态卡在 LOADING。 */
    private var stateBeforeZap: PlayerState? = null
    /** 实际喂给引擎的地址（命中预取时是本地代理地址）；
     *  currentUrl 始终是原始地址，回退/重试/看门狗都认原始地址。 */
    private var currentPlayUrl: String? = null

    /** 默认 mpv 启动失败回调：首帧看门狗超时或 mpv 创建抛错时调，MainActivity 接到
     *  ViewModel 的 onMpvStartupFailed（弹提示 + 切回 Media3）。 */
    var onMpvStartupTimeout: (() -> Unit)? = null
    /** V1.2 音效回调（MainActivity 接到 ViewModel）：分类上报 + Tier2 探测结果。
     *  引擎新建时在 ensureEngine 里重新挂上，切引擎/重置后不丢。 */
    var onAudioStreamKind: ((AudioStreamKind) -> Unit)? = null
    var onAudioTier2Probe: ((Boolean) -> Unit)? = null
    /** Tier1 并联图探测结果回调（殿堂级 Phase 2，MainActivity 接到 ViewModel）。 */
    var onAudioTier1ParallelProbe: ((Boolean) -> Unit)? = null
    /** 同版本缓存的 Tier1 并联探测结论：引擎还没建时先存这儿，ensureEngine
     *  建引擎时喂进去；引擎已建时 setAudioTier1ParallelProbeCached 直接转发。 */
    private var audioTier1ParallelProbeCached: Boolean? = null
    /** 首帧看门狗（2026-12-12）：mpv 开始加载后 FIRST_FRAME_TIMEOUT_MS 内
     *  还没出画面（没进 PLAYING）就当启动失败，回调 onMpvStartupTimeout。
     *  只对 mpv 起作用，Media3 不走这条（Media3 的失败走原有 ERROR 路径）。 */
    private var firstFrameWatchdogJob: Job? = null
    companion object {
        /** 首帧超时：mpv 加载后 7 秒还没出画面就回退 Media3
         *  （死台由 mpv 引擎 2.5 秒无数据快速报错先行，这里只是兜底，
         *  要给小探测失败后大探测重试留出 3+3.5 秒）。 */
        const val FIRST_FRAME_TIMEOUT_MS = 7_000L
        /** 连按换台防抖窗口：窗口内只加载最后一台。 */
        const val ZAP_DEBOUNCE_MS = 90L
    }

    /**
     * 两个引擎各留一个实例复用，不反复创建/销毁。
     * mpv 的 native 实例（libmpv 单例）反复创建/销毁会崩：切到 mpv 换台闪退、
     * 退出重启后启动不了，都是这个原因。Media3 反复创建没事，但一起缓存更省事。
     * 只有 App 退出（release）时才真正销毁两个引擎。
     */
    private var media3Engine: PlayerEngine? = null
    private var mpvEngine: PlayerEngine? = null

    /** mpv 被看门狗确认卡死（10 秒不出画面）：下次手动换到别的台时先重置 mpv 再播，
     * 否则卡住的解复用器会挡住新台的 loadfile。平时不置位，不会反复重建。 */
    private var mpvStuck = false
    /** 切引擎 guard（2026-12-08）：引擎正在切换初始化时，新的切引擎请求先拦住，
     * 换台不拦但先记下来，等这次切好再加载最后选的那个台。切好 = 出画面（PLAYING）
     * 或彻底报错（ERROR），15 秒超时也放开，防止卡死一直拦着。 */
    private var engineSwitching = false
    /** 供 ViewModel 查询：控制器是否正在切引擎。切完（出画面/报错）立刻放开，不等 15 秒；
     * 15 秒 switchTimeoutJob 只是安全网。 */
    val isSwitching: Boolean get() = engineSwitching
    private var pendingUrl: String? = null
    private var switchTimeoutJob: Job? = null
    /** view 世代：mpv 重置时 +1，界面靠 key(engine, viewEpoch) 重建 AndroidView 换新画面。 */
    private val _viewEpoch = MutableStateFlow(0)
    val viewEpoch: StateFlow<Int> = _viewEpoch.asStateFlow()

    private val _state = MutableStateFlow(PlayerState.IDLE)
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /** 最近一次播放器报错原文（重连时也保留，方便在信息条里看到底卡在哪一步）。 */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _info = MutableStateFlow<StreamInfo?>(null)
    val info: StateFlow<StreamInfo?> = _info.asStateFlow()

    var autoReconnect: Boolean = true

    /** 防崩溃：引擎的播/停调用出异常不闪退，走统一报错/重连（异常流、坏地址都一样）。 */
    private inline fun safeEngine(block: PlayerEngine.() -> Unit) {
        runCatching { engine?.block() }.onFailure { e ->
            onEngineError("播放器调用失败：${e::class.java.simpleName}: ${e.message}")
        }
    }

    /** 建引擎并立刻建好画面 View（还没贴上窗口也行）；贴上窗口时画面再接管。
     * 引擎只建一次、留着复用：切引擎时不销毁旧引擎，只暂停它。
     * mpv 创建失败（native 初始化抛错）不往外抛：返回 false，调用方走启动失败回退。 */
    private fun ensureEngine(): Boolean {
        if (engine == null) {
            val created = runCatching {
                when (currentKind) {
                    EngineKind.MEDIA3 -> media3Engine
                        ?: engineFactory(EngineKind.MEDIA3).also { media3Engine = it }
                    EngineKind.MPV -> mpvEngine
                        ?: engineFactory(EngineKind.MPV).also { mpvEngine = it }
                }.also {
                    it.setOnError { msg -> onEngineError(msg) }
                    // 启动失败回调只对 mpv 有意义，Media3 拿默认空实现。
                    it.setOnMpvStartupTimeout { onMpvStartupTimeout?.invoke() }
                    // load 在 mpv-io 上真正执行后重起首帧看门狗：
                    // 投递排队时间不算进 8 秒首帧预算。
                    it.setOnLoadExecuted {
                        val url = currentUrl
                        if (url != null && currentKind == EngineKind.MPV &&
                            _state.value == PlayerState.LOADING
                        ) {
                            startFirstFrameWatchdog(url)
                        }
                    }
                    it.setOnAudioStreamKind { kind -> onAudioStreamKind?.invoke(kind) }
                    it.setOnAudioTier2Probe { ok -> onAudioTier2Probe?.invoke(ok) }
                    it.setOnAudioTier1ParallelProbe { ok -> onAudioTier1ParallelProbe?.invoke(ok) }
                    it.setAudioTier1ParallelProbeCached(audioTier1ParallelProbeCached)
                    // 画质播种（2026-12-13）：新建/复用实例在 load 之前就拿到
                    // 用户当前设置，只存不挂链，画质后置照常（轻量先行、
                    // 稳定后挂完整链，挂的是用户这份不是代码默认重链）。
                    lastPictureSettings?.let { s -> it.seedPictureSettings(s) }
                }
            }.getOrElse {
                onEngineError("播放器创建失败：${it::class.java.simpleName}: ${it.message}")
                return false
            }
            engine = created
            // createView 也可能抛（mpv 初始化失败）：同样不往外抛，走启动失败回退。
            cachedView = runCatching { engine!!.createView(context) }.getOrElse {
                onEngineError("播放器画面创建失败：${it::class.java.simpleName}: ${it.message}")
                engine = null
                return false
            }
        }
        return true
    }

    fun currentView(context: Context): View {
        // 引擎建不起来（mpv native 初始化失败）：触发启动失败回退，先给一个空 View
        // 顶住，别让 Compose 工厂抛错闪退；回退切到 Media3 后 key 变化会重建 AndroidView。
        if (!ensureEngine()) {
            clearSwitchGuardForStartupFailure()
            onMpvStartupTimeout?.invoke()
            return cachedView ?: View(context)
        }
        return cachedView!!
    }

    /** 切引擎：正在切换初始化时新的切引擎请求直接拒绝（返回 false），等这次切完再说，
     * 否则在 mpv 还没搭好时又切一次，native 层容易闪退。接受返回 true。 */
    fun switchEngine(kind: EngineKind): Boolean {
        // 先判拒绝再动 zap：被拒的切引擎（同引擎重复调用/正在切）
        // 不能把已排队的换台取消掉，否则状态卡 LOADING 没人 load。
        if (engineSwitching) return false
        if (kind == currentKind && engine != null) return false
        zapJob?.cancel()
        stateBeforeZap = null
        // 切引擎期间用户换过的台优先（2026-12-20 失败换台修复）：
        // pendingUrl 是用户最后选的台，currentUrl 是正在失败的旧台；
        // 旧写法优先 currentUrl，mpv 首帧超时回退 Media3 时会把用户
        // 已换走的旧台又播回来、遥控像没反应。没排队才用 currentUrl。
        val url = pendingUrl ?: zapTargetUrl ?: currentUrl
        pendingUrl = null
        zapTargetUrl = null
        // 切引擎：旧引擎的首帧看门狗作废，新引擎的 doPlay 会重起一个（只对 mpv）。
        cancelFirstFrameWatchdog()
        // 只有真正要播（url != null）且目标是 mpv 才上 guard + 起 15 秒超时。
        // 启动时没频道可播（url == null）只切引擎、不上锁，后面频道加载好直接播，
        // 不用等 15 秒黑屏。切到 Media3 也不上锁——Media3 播得快，不用锁。
        if (url != null && kind == EngineKind.MPV) {
            engineSwitching = true
            // 15 秒还没出画面也没报错：当这次切换卡住了，放开 guard，别一直拦着。
            switchTimeoutJob?.cancel()
            switchTimeoutJob = scope.launch {
                delay(15_000)
                if (engineSwitching) finishEngineSwitch()
            }
        }
        // 切离 mpv：直接丢掉 mpv 实例，不 pause 它。
        // 再进 App 时新建的 mpv 实例可能底子就是坏的（花屏），pause 是调 native 的，
        // 坏实例上调 pause 会 native 闪退，runCatching 拦不住。丢掉它，下次切回 mpv
        // 再新建一个干净的。切离 Media3 还是 pause（Media3 pause 安全，留着复用）。
        if (currentKind == EngineKind.MPV) {
            resetMpvEngine()
        } else {
            // 切离 Media3：停播清缓冲（实例留着复用），不让 64MB 缓冲常驻。
            runCatching { engine?.suspendForSwitch() }
        }
        engine = null
        cachedView = null
        currentKind = kind
        currentUrl = null
        if (url != null) doPlay(url)
        return true
    }

    /** 启动失败：这次切引擎已经失败（不是“正在切”），先放开 guard，
     *  不然回退切 Media3 会被 switchEngine 拦住，黑屏回不来。
     *  注意不用 finishEngineSwitch（它会播 pendingUrl，坏引擎上播没意义）。 */
    private fun clearSwitchGuardForStartupFailure() {
        switchTimeoutJob?.cancel()
        switchTimeoutJob = null
        engineSwitching = false
    }

    /** 切引擎完成：清掉 guard；切的过程中用户换过台，就加载最后选的那个台。 */
    private fun finishEngineSwitch() {
        switchTimeoutJob?.cancel()
        switchTimeoutJob = null
        engineSwitching = false
        val pending = pendingUrl
        pendingUrl = null
        if (pending != null && pending != currentUrl) doPlay(pending)
    }

    /** 丢掉 mpv 实例（连同它的 view），下次播自动建个新的。
     * 切离 mpv 时调用：坏实例（花屏）上调 pause 会 native 闪退，直接丢掉最安全。
     * mpv 卡死、报错换台时也走这里。 */
    fun resetMpvEngine() {
        if (currentKind != EngineKind.MPV) return
        val old = mpvEngine
        mpvEngine = null
        engine = null
        cachedView = null
        mpvStuck = false
        // 先换 view 世代：Compose 先把旧 AndroidView 从窗口摘掉，
        // 再 release 销毁 native（引擎内还会等 onDetachedFromWindow
        // 才真销毁），绝不在 View 还挂着时销毁 native（闪退暴露面）。
        _viewEpoch.value += 1
        runCatching { old?.release() }
    }

    /** 换台：切引擎初始化还没好时不直接加载，先记下最后选的台，等切好再播；
     * 这样黑屏时连按换台不会打断初始化，选的台也不会丢。 */
    fun play(url: String) {
        if (engineSwitching) {
            pendingUrl = url
            return
        }
        // 同台正在播/加载：不重复（按下即连的按下+松手双调用）。
        if (url == currentUrl && zapJob?.isActive != true &&
            _state.value != PlayerState.IDLE && _state.value != PlayerState.ERROR
        ) return
        // 连按窗口内又按回正在播/加载的台：取消合并、恢复原状态，
        // 引擎根本没换过台；不恢复的话 doPlay 同台守卫返回后
        // 状态卡在 LOADING（只靠信息轮询 1 秒后才可能纠正）。
        if (url == currentUrl && zapJob?.isActive == true &&
            stateBeforeZap != null && stateBeforeZap != PlayerState.IDLE &&
            stateBeforeZap != PlayerState.ERROR
        ) {
            zapJob?.cancel()
            zapJob = null
            zapTargetUrl = null
            _state.value = stateBeforeZap!!
            stateBeforeZap = null
            return
        }
        // 连按合并：取消上一台未执行的 load，只加载最后一台；
        // 同时掐断其它预取，单连接/带宽让给这次换台。
        if (zapJob?.isActive != true) stateBeforeZap = _state.value
        zapJob?.cancel()
        zapTargetUrl = url
        ZapPrefetch.cancelPrefetchExcept(url)
        _state.value = PlayerState.LOADING
        zapJob = scope.launch {
            delay(ZAP_DEBOUNCE_MS)
            // 焦点/冷启动预取正在下这一台：最多等 350ms 命中代理直喂，
            // 等不到就原始地址直连，绝不为预取无限等。
            if (ZapPrefetch.isInFlight(url)) ZapPrefetch.awaitReady(url, 350L)
            zapTargetUrl = null
            stateBeforeZap = null
            doPlay(url)
        }
    }

    private fun doPlay(url: String) {
        zapTargetUrl = null
        stateBeforeZap = null
        // 同一个地址正在播/正在加载：别重复加载（按下即连时按下和松手会各调一次）。
        if (url == currentUrl && _state.value != PlayerState.IDLE && _state.value != PlayerState.ERROR) {
            return
        }
        // mpv 卡死 / 加载失败后手动换台：先丢掉坏掉的实例再播新台，
        // 否则拿坏掉的实例去 loadfile，多点几次就闪退。
        if (currentKind == EngineKind.MPV &&
            (mpvStuck || _state.value == PlayerState.ERROR)
        ) {
            resetMpvEngine()
        }
        // 引擎建不起来（mpv native 初始化失败）：走启动失败回退，不继续 load。
        if (!ensureEngine()) {
            clearSwitchGuardForStartupFailure()
            onMpvStartupTimeout?.invoke()
            return
        }
        reconnectJob?.cancel()
        reconnectTries = 0
        _lastError.value = null
        currentUrl = url
        _state.value = PlayerState.LOADING
        // 预取命中走本地代理直喂（清单+首片头部已在内存）；
        // 未命中原始地址直连。currentUrl 保持原始地址，
        // 失败回退 Media3 时 invalidate 后用原始地址重播。
        val playUrl = ZapPrefetch.proxyUrlFor(url) ?: url
        currentPlayUrl = playUrl
        // 这一台的预取若还在下（等 350ms 没等到/切引擎直达）：
        // 播放已经开始，掐断它，单连接全让给播放本身，
        // 不跟正在播的同一台抢带宽最长 8 秒。
        ZapPrefetch.cancelInFlight(url)
        safeEngine { load(playUrl) }
        safeEngine { play() }
        startInfoTicker()
        // 首帧看门狗只对 mpv：8 秒还没出画面（没进 PLAYING）就当启动失败，回退 Media3。
        if (currentKind == EngineKind.MPV) startFirstFrameWatchdog(url)
    }

    /** 首帧看门狗（2026-12-12）：mpv 加载后 FIRST_FRAME_TIMEOUT_MS 内还没进
     *  PLAYING（首帧没出），就回调 onMpvStartupTimeout 走启动失败回退。
     *  出画面（onPlaying）或报错（onEngineError）或换台/切引擎时取消。 */
    private fun startFirstFrameWatchdog(url: String) {
        firstFrameWatchdogJob?.cancel()
        firstFrameWatchdogJob = scope.launch {
            delay(FIRST_FRAME_TIMEOUT_MS)
            if (currentUrl == url && currentKind == EngineKind.MPV &&
                _state.value == PlayerState.LOADING
            ) {
                // 首帧超时 = 这次切引擎已经失败，先放开 guard 再回调回退，
                // 不然 setEngine 切 Media3 会被 switchEngine 拦住。
                clearSwitchGuardForStartupFailure()
                // 代理路径首帧超时：作废预取缓存，回退 Media3 用原始地址。
                if (currentPlayUrl != null && currentPlayUrl != url) {
                    ZapPrefetch.invalidate(url)
                }
                onMpvStartupTimeout?.invoke()
            }
        }
    }

    private fun cancelFirstFrameWatchdog() {
        firstFrameWatchdogJob?.cancel()
        firstFrameWatchdogJob = null
    }

    fun pause() {
        zapJob?.cancel()
        zapTargetUrl = null
        stateBeforeZap = null
        safeEngine { pause() }
        paused = true
        _state.value = PlayerState.IDLE
    }

    /** 直播暂停 / 继续（继续就是重播同一条线路）。 */
    private var paused = false
    fun togglePause() {
        if (paused) {
            paused = false
            currentUrl?.let { doPlay(it) }
        } else {
            pause()
        }
    }

    fun setAspect(mode: AspectMode) {
        // 比例切失败不影响播：吞掉异常，不走重连。
        runCatching { engine?.setAspect(mode) }
    }

    /** 画质增强设置转给当前引擎（Media3 忽略，mpv 应用）；同时存一份在
     *  控制器，下次建引擎时 ensureEngine 播种，切引擎/重置不丢手动选择。 */
    fun applyPictureSettings(settings: PictureSettings) {
        lastPictureSettings = settings
        runCatching { engine?.applyPictureSettings(settings) }
    }

    /** 只播种不应用（MainActivity 切引擎/viewEpoch 变化时补喂一遍，双保险）：
     *  存控制器 + 喂当前引擎实例内部，不挂链、不顶画质后置。 */
    fun seedPictureSettings(settings: PictureSettings) {
        lastPictureSettings = settings
        runCatching { engine?.seedPictureSettings(settings) }
    }

    /** 信息条/菜单/面板可见性（MainActivity 告知）：变可见时立刻采样一次
     *  流信息（信息条打开就有最新码率/帧率，不用等下一个 5 秒周期）；
     *  变不可见只改标志，轮询循环下一轮自己降到 5 秒。 */
    fun setInfoUiVisible(visible: Boolean) {
        if (infoUiVisible == visible) return
        infoUiVisible = visible
        if (visible && infoJob?.isActive == true) startInfoTicker()
    }

    /** 音效设置转给当前引擎（Media3 忽略，mpv 应用）；切引擎后要重新调一次。 */
    fun applyAudioSettings(settings: AudioSettings) {
        runCatching { engine?.applyAudioSettings(settings) }
    }

    /** V1.2 音效转给当前引擎：设置 + 已解析层级 + 直播/点播分类。
     *  只改音频属性（af/audio-delay），不重载视频；Media3 忽略。 */
    fun applyAudioSettings(settings: AudioSettings, tier: AudioTier, streamKind: AudioStreamKind) {
        runCatching { engine?.applyAudioSettings(settings, tier, streamKind) }
    }

    /** 同版本缓存的 Tier1 并联探测结论转给当前引擎（殿堂级 Phase 2）：
     *  先存控制器（引擎后建时 ensureEngine 补喂），引擎已建则立刻转发；
     *  Media3 忽略。缓存读出前引擎可能已下发并联图，喂到 false 时引擎
     *  自己串行重下发（只改 af/audio-delay，不重载视频）。 */
    fun setAudioTier1ParallelProbeCached(passed: Boolean?) {
        audioTier1ParallelProbeCached = passed
        runCatching { engine?.setAudioTier1ParallelProbeCached(passed) }
    }

    /** 手动选极客：转给当前引擎清闩锁重探（Media3 忽略，只存偏好）。 */
    fun requestAudioReprobe() {
        runCatching { engine?.requestAudioReprobe() }
    }

    /** 当前流是否直播（只读，分类器输入）；引擎没实现/读不到返回 null。 */
    fun currentStreamIsLive(): Boolean? =
        runCatching { engine?.currentStreamIsLive() }.getOrNull()

    /** 按住对比：原片 / 增强切换，转给当前引擎。 */
    fun setCompareOriginal(showOriginal: Boolean) {
        runCatching { engine?.setCompareOriginal(showOriginal) }
    }

    fun onPlaying() {
        _state.value = PlayerState.PLAYING
        reconnectTries = 0
        // 出画面后才预取相邻台（单连接、延迟 1.2 秒），
        // 首帧前不跟起播抢带宽；上下键换台时命中直喂。
        if (currentKind == EngineKind.MPV) ZapPrefetch.prefetchNeighbors()
        // 出画面了：首帧看门狗完成使命，取消。
        cancelFirstFrameWatchdog()
        // 出画面了：切引擎完成，清掉 guard；切的过程中换过台就播最后选的那个。
        if (engineSwitching) finishEngineSwitch()
    }

    fun onBuffering() {
        if (_state.value == PlayerState.PLAYING) _state.value = PlayerState.BUFFERING
    }

    private fun onEngineError(msg: String) {
        _lastError.value = msg
        // 代理路径报错：作废该台预取缓存，随后回退 Media3 用原始地址，
        // 不让坏代理/过期清单把兜底也拖死。
        val orig = currentUrl
        if (orig != null && currentPlayUrl != null && currentPlayUrl != orig) {
            ZapPrefetch.invalidate(orig)
        }
        // 出错了：首帧看门狗不用再等，取消（ERROR 会走 MainActivity 的回退路径）。
        cancelFirstFrameWatchdog()
        // 看门狗报“换台超时”= mpv 解复用器卡死，新台的 loadfile 会被挡住：记下来，
        // 下次手动换台时先重置 mpv（丢掉卡住的实例）再播。
        if (msg.contains("换台超时")) mpvStuck = true
        // 2026-12-10 用户定：取消自动重试（原来 5 次），出错直接报 ERROR、
        // 下面出提示，让用户自己手动切台，不用等自动重试，节约时间。
        _state.value = PlayerState.ERROR
        // 彻底播不了：切引擎也算完了，清掉 guard；换过台就播最后选的那个。
        if (engineSwitching) finishEngineSwitch()
    }

    /** 流信息量化（2026-12-13）：码率按 100kbps（信息条显示 0.1Mbps 步进）、
     *  帧率按整数（信息条只显示整数 FPS）取整，抖动不再每秒产出新值
     *  唤醒根 Compose；显示精度和原来一致。 */
    private fun quantizeInfo(info: StreamInfo?): StreamInfo? = info?.copy(
        bitrateKbps = info.bitrateKbps?.let { (it / 100) * 100 },
        fps = info.fps?.let { kotlin.math.round(it) },
    )

    private fun startInfoTicker() {
        infoJob?.cancel()
        infoJob = scope.launch {
            while (true) {
                // 读信息失败（引擎刚销毁等）就当没信息，别让轮询协程崩掉。
                val info = quantizeInfo(runCatching { engine?.streamInfo() }.getOrNull())
                // 量化后没变就不写状态，根 Compose 不被无谓唤醒。
                if (_info.value != info) _info.value = info
                // 出画面的信号：引擎没有直接报“播上了”的回调，onPlaying() 一直没人调，
                // 状态就一直卡在 LOADING，连带错误重置也不跑。这里用实际播出来的视频
                // 信息当信号——有分辨率/帧率/码率就是真在播了，转成 PLAYING。
                if (_state.value == PlayerState.LOADING && info != null &&
                    (info.quality != null || info.fps != null || info.bitrateKbps != null)
                ) {
                    onPlaying()
                }
                // 周期隔离（2026-12-13）：界面不可见且正在播时 5 秒一采样，
                // 不再每秒唤醒根 Compose；可见时照旧 1 秒（信息条码率/帧率
                // 实时）。LOADING/BUFFERING/ERROR 保持 1 秒——出画面判定和
                // 报错强制显示信息条都靠它，不能降。界面变可见时
                // setInfoUiVisible 会重启轮询立刻采样，不用等满 5 秒。
                delay(
                    if (!infoUiVisible && _state.value == PlayerState.PLAYING) 5_000L else 1_000L
                )
            }
        }
    }

    fun release() {
        zapJob?.cancel()
        ZapPrefetch.cancelPrefetchExcept(null)
        reconnectJob?.cancel()
        infoJob?.cancel()
        switchTimeoutJob?.cancel()
        switchTimeoutJob = null
        cancelFirstFrameWatchdog()
        // App 退出才真正销毁两个引擎（mpv 的 native 实例只在这里销毁一次）。
        runCatching { media3Engine?.release() }
        runCatching { mpvEngine?.release() }
        media3Engine = null
        mpvEngine = null
        engine = null
        cachedView = null
    }
}
