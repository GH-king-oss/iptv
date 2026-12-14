package com.iptv.tv.player

import android.app.ActivityManager
import android.content.Context
import android.util.AttributeSet
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import com.iptv.tv.audio.AudioChainBuilder
import com.iptv.tv.audio.AudioStreamClassifier
import com.iptv.tv.audio.AudioStreamKind
import com.iptv.tv.audio.AudioTier
import com.iptv.tv.audio.EmbeddedIr
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.data.PictureSettings
// 注意：mpv 的包名以 Kotlin 关键字 is 开头，import 必须加反引号，否则 7:8 报语法错。
import `is`.xyz.mpv.BaseMPVView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * mpv 引擎（可切换）：libmpv 0.1.12（io.github.abdallahmehiz:mpv-android-lib），
 * AAR 已在 Maven Central 核实（67MB，含 4 个 ABI 的 libmpv.so；
 * app 只打包 arm64-v8a / armeabi-v7a / x86_64）。
 *
 * API 以 0.1.12 的 classes.jar 实测为准（2026-12-04 解包核对）：
 * - 单例 MPV：create(context)、command(Array<String>)、set/getPropertyString、
 *   attachSurface/detachSurface、destroy()；属性走 MPV.property（getPropertyString 等）。
 * - BaseMPVView：initialize(configDir, cacheDir)、initOptions()、getMpv()。
 * 若以后升级 mpv-android-lib 版本，只改这一个文件；Media3 仍是默认引擎，
 * mpv 出问题不影响 App 正常播。
 *
 * 画质增强（2026-12-06）：vo=gpu-next（glsl-shader-opts 只有 gpu-next 才认），
 * 老电视盒驱动建不起 gpu-next 时自动退回 vo=gpu + 预烘焙 CAS 文件，不用用户动手。
 * 着色器链固定：超分（Anime4K 与 RAVU Lite+KrigBilateral 二选一）→ 锐化 CAS，
 * 一次性冒号拼接单次写入 glsl-shaders；降噪永不加载，锐度 "0"=CAS 关。
 * Anime4K 开自动关 AI 超分（Restore 自带降噪）；关 Anime4K 不自动恢复。
 * 画质只按用户手动存的设置走：换台先只上轻量设置（色彩均衡器 + 插帧），
 * 首帧已出且分辨率已知（首帧门控）立刻挂完整链，不再等稳定窗口。
 * 4K 源（w>=3840 或 h>=2160）自动识别且不加载画质滤镜：超分/Anime4K、
 * CAS、去色带、S 形放大和 vf 全部不挂，插帧关；只保留色彩预设均衡器。
 * 面板手动改设置仍立即生效（本条流内用户意图优先），换台后重新按分辨率判定；
 * 存盘设置不被改写，面板仍显示用户保存值。回到非 4K 后按原后置流程恢复。
 */
class MpvEngine(private val appContext: Context) : PlayerEngine {
    override val name: String = "mpv"

    private var view: MpvView? = null
    private var onError: ((String) -> Unit)? = null
    @Volatile private var aspect: AspectMode = AspectMode.ORIGINAL
    private var eofJob: Job? = null
    /** 换台看门狗：10 秒还不出画面就当播失败，报给 Controller 走自动试下一条线路。 */
    private var stallJob: Job? = null
    /** 引擎实例代次：同值短路签名的一部分，新实例绝不误判成已挂过链。 */
    private val engineInstanceGeneration: Long = nextEngineInstanceGeneration()
    /** 加载代次：每次 load 自增（同 URL 重载也算新流）；首帧门控、音频探测令牌以它为准；画质签名不含代次（换台保留链）。 */
    @Volatile private var loadGeneration: Long = 0L
    /** 首帧门控任务：等首帧已出 + 分辨率已知（w>0 且 h>0）就立刻挂完整链，
     *  不再等旧的 5 秒稳定窗口；gateGeneration 记录它服务的是哪一代加载。 */
    private var firstFrameGateJob: Job? = null
    private var firstFrameGateGeneration: Long = -1L
    /** 用户在本条流内手动改过画质（记加载代次）：4K 自动不加载规则让位于
     *  当下手动选择，换台（新一代 load）时清空，下一条流重新自动判定。 */
    @Volatile private var manualPictureOverrideGeneration: Long? = null
    /** 分辨率未知时面板先改了设置：轻量先行 + 记住手动意图，门控等分辨率
     *  已知后按手动覆盖挂完整链；完整链挂上后清掉。 */
    @Volatile private var pendingGateManualOverride: Boolean = false
    /** 换台保留链的黑场遮罩代次（2026-12-15 换台卡顿根治）：上一条
     *  非 4K 流的完整链已挂好、设置未变时，换台不再清链重挂（每 zap
     *  一轮 VO 重配/着色器编译 = 最初几秒卡）。新流分辨率未知期间若
     *  是 4K，保留的链会短暂作用于 4K 帧——用户规则 4K 不开滤镜，
     *  故保留链的同时 brightness=-100 黑场遮住，首帧门控判定后：
     *  非 4K 同档位直接恢复亮度（零改链），4K 先清链再恢复亮度，
     *  带滤镜的 4K 帧一帧都不露。门控超时也恢复亮度防永久黑屏。 */
    @Volatile private var zapBlackCoverGeneration: Long? = null
    /** 本代加载是否走了保留链路径（日志区分 kept vs re-applied）。 */
    @Volatile private var zapKeptChainGeneration: Long? = null
    /** 上次完整链判定是否强制2x往返（诊断真实显示用）。 */
    @Volatile private var lastForcedRoundtrip: Boolean = false
    /** 上次完整链的生效签名：同签名重复应用直接跳过（不重写 glsl-shaders，
     *  面板同值打开/刷新/换台同档位都不重编译着色器）。签名不含
     *  加载代次：换台保留已挂链，靠签名判定要不要改链。 */
    private var lastAppliedPictureSignature: PictureChainSignature? = null
    /** release 防重入：已释放（或已排队等 detach 销毁）后重复调用直接返回。 */
    @Volatile private var released: Boolean = false

    /** 完整链生效签名：设置 + 对比原片 + 是否 4K + 手动覆盖 + 加载/实例代次
     *  （再加 voFallback：vo 退回 gpu 时 CAS 文件不同，链实际内容不一样）。 */
    private data class PictureChainSignature(
        val settings: PictureSettings,
        val compareOriginal: Boolean,
        val is4K: Boolean,
        val manualOverride: Boolean,
        val engineInstanceGeneration: Long,
        val voFallback: Boolean,
        /** 1080p 同分辨率强制往返是否生效：分辨率中途变化（720↔1080）
         *  时该值翻转，签名随之失效、重新判定挂哪条链。 */
        val forcedRoundtrip: Boolean,
    )
    /** 上次自动应用时是否为 4K：流中途分辨率跨过 4K 门槛时据此纠正滤镜状态。 */
    private var lastAutoPicture4k: Boolean? = null
    /** 4K 自动不加载滤镜的日志节流：每条流只记一次。 */
    private var logged4kNoFilterUrl: String? = null
    /** 默认 mpv 启动失败回调：首帧看门狗在控制器那层，引擎创建/加载抛错时
     *  这里不直接回调（控制器包住了 ensureEngine），只留接口给控制器转发。 */
    private var onMpvStartupTimeout: (() -> Unit)? = null
    @Volatile private var eofReportedFor: String? = null
    @Volatile private var currentUrl: String? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // ---------- mpv-io 专用线程（B 包第 1 条，2026-12-15） ----------
    // 所有 mpv native 调用（属性读写/command/loadfile/画质与音效应用/
    // streamInfo 采样/诊断读回）都投递到单线程 executor "mpv-io"，
    // 主线程只发指令、收回调：着色器编译在 VO 线程持 core 锁卡住时，
    // 被堵的只是 mpv-io，按键/退出/信息栏（主线程）照常响应。
    // 仍留在主线程的只有 createView/initialize/initOptions 与
    // surface attach/detach 回调（SurfaceView 要求），它们不碰
    // 已运行实例的属性/command。优先级：load/stop/pause/play 与
    // destroy 插队到排队的画质应用之前；画质应用 latest-wins
    // （连点面板只执行最后一次，旧任务运行时自检令牌跳过）；
    // streamInfo 采样 single-flight。release 不等待 executor：
    // destroy 作为最后一条 native 任务入队，排队中的普通任务
    // 运行时见 released 直接跳过，绝不对已销毁实例调 native。
    private enum class IoPriority(val rank: Int) {
        URGENT(0),   // load / play / pause / seek / destroy
        NORMAL(1),   // 音效、比例、探测读回、看门狗检查
        PICTURE(2),  // 画质应用（latest-wins，可被 load 插队）
        SAMPLE(3),   // streamInfo 采样 / 诊断刷新
    }

    private class IoTask(
        val priority: IoPriority,
        val seq: Long,
        val isDestroy: Boolean,
        val body: () -> Unit,
    ) : Runnable, Comparable<IoTask> {
        override fun run() = body()
        override fun compareTo(other: IoTask): Int =
            if (priority.rank != other.priority.rank) priority.rank - other.priority.rank
            else seq.compareTo(other.seq)
    }

    private val ioSeq = AtomicLong(0L)
    private val ioExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        PriorityBlockingQueue<Runnable>(),
    ) { r ->
        Thread(r, "mpv-io-$engineInstanceGeneration").apply { isDaemon = true }
    }

    /** 投递 mpv 调用到 mpv-io。已 release 时普通任务直接丢弃
     *  （destroy 除外）；任务运行时再查一次 released/dead，
     *  排队期间被 release 的任务绝不碰 native。 */
    private fun postIo(priority: IoPriority, isDestroy: Boolean = false, body: () -> Unit) {
        if (released && !isDestroy) return
        runCatching {
            ioExecutor.execute(IoTask(priority, ioSeq.incrementAndGet(), isDestroy) {
                if (released && !isDestroy) return@IoTask
                body()
            })
        }
    }

    /** 在 mpv-io 上读一个属性并异步返回（探测判定用）：主线程/协程
     *  不阻塞等待，executor 卡住时只是这个 Future 不完成，
     *  调用方协程取消即可脱身。 */
    private fun mpvPropAsync(key: String): CompletableFuture<String?> {
        val future = CompletableFuture<String?>()
        postIo(IoPriority.NORMAL) {
            future.complete(
                runCatching { view?.mpv?.getPropertyString(key) }.getOrNull()
            )
        }
        if (released) future.complete(null)
        return future
    }

    /** 错误回调统一回主线程，且只认当前加载代次：旧台迟到的 error
     *  绝不触发新台回退（不自动重试/不换线路不变量）。 */
    private fun postErrorToMain(generation: Long, msg: String) {
        scope.launch {
            if (!released && generation == loadGeneration) onError?.invoke(msg)
        }
    }

    /** load 真正执行（mpv-io 上 loadfile 已发出）回调：控制器据此
     *  重起首帧看门狗，看门狗从实际执行时刻计时而非投递时刻。 */
    private var onLoadExecuted: (() -> Unit)? = null
    override fun setOnLoadExecuted(cb: (() -> Unit)?) {
        onLoadExecuted = cb
    }

    /** streamInfo 快照：mpv-io 采样写入、信息轮询只读快照，
     *  主线程永不读 mpv 属性。带加载代次+时间戳：换台即清空，
     *  旧台快照绝不让新台假 PLAYING；采样被卡住的画质应用
     *  挡住时快照变陈旧但代次仍对，轮询据时间戳可分辨。 */
    private data class StreamInfoSnapshot(
        val generation: Long,
        val sampledAtMs: Long,
        val info: StreamInfo?,
    )
    private val streamInfoSnapshot = AtomicReference<StreamInfoSnapshot?>(null)
    private val samplingInFlight = AtomicBoolean(false)
    /** 画质诊断缓存：面板打开先显示上次读回，mpv-io 刷新后更新。 */
    @Volatile private var cachedDiagnostics: String = "正在读取画质诊断…"
    private val diagnosticsInFlight = AtomicBoolean(false)
    /** 画质应用 latest-wins 令牌：只有最新一次应用真正执行。 */
    private val pictureApplyToken = AtomicLong(0L)

    /** 画质增强当前设置（面板改动即生效、AppStore 自动保存）。 */
    @Volatile private var picSettings: PictureSettings = PictureSettings()
    /** 音效当前设置（面板改动即生效、AppStore 自动保存）。 */
    @Volatile private var audioSettings: AudioSettings = AudioSettings()
    /** 环绕输出探测：输出设备能不能真正出多声道（5.1 回音壁/音响），null=还没探出来。
     * 第一次开环绕时先按能上混假定（pan 5.1），1.5 秒后读 audio-out-params/channel-count：
     * >2 真出多声道，保持上混；=2 是立体声设备（上混会被混回立体声、白费），改成立体声加宽。
     * 读不到（还没在播）就不改，下次重应用时再探。按实例缓存，换台不重探；
     * 新建实例（切引擎/重置）重新探，换输出设备能被拾到。 */
    @Volatile private var surroundMultichannel: Boolean? = null
    private var surroundProbeJob: Job? = null
    /** 按住对比：true 时临时显示原片（全部增强关闭），松开恢复 picSettings。 */
    @Volatile private var compareOriginal: Boolean = false
    /** vo 兜底标记：gpu-next 建不起来时退回 vo=gpu，CAS 改用预烘焙文件。 */
    @Volatile private var voFallback: Boolean = false
    /** 上次链里实际用的 CAS 文件：诊断里显示，vo=gpu 时是预烘焙文件。 */
    private var lastCasFile: String = "?"
    /** HDR 条件配置是否已生效：切回 SDR 频道时要把参数复位回 auto。 */
    private var hdrProfileActive: Boolean = false
    private var shadersCopied: Boolean = false

    /** D 斜杠焦点款同款思路：mpv 画面层就是一个 SurfaceView，选项在 initOptions 里定死。 */
    private inner class MpvView(context: Context, private val fallback: Boolean = false) :
        BaseMPVView(context, null as AttributeSet?) {
        override fun initOptions() {
            // setOptionString 是 MPV 的方法（0.1.12 javap 实测），不在 BaseMPVView 上。
            // vo=gpu-next：glsl-shader-opts（CAS 锐度可调）只有 gpu-next 才认，
            // vo=gpu 下调了也没用。老盒子驱动建不起 gpu-next 时走 fallback=vo=gpu。
            mpv.setOptionString("vo", if (fallback) "gpu" else "gpu-next")
            mpv.setOptionString("gpu-api", "opengl")
            mpv.setOptionString("gpu-context", "android")
            // mpv 日志：着色器编译失败只写日志不报错，靠日志定位“挂上了但没执行”。
            // 写到 files/mpv/mpv.log，vo 模块详细级；诊断里读尾巴。
            appContext.filesDir.resolve("mpv").mkdirs()
            mpv.setOptionString("log-file", appContext.filesDir.resolve("mpv/mpv.log").absolutePath)
            mpv.setOptionString("msg-level", "vo=v")
            // 硬解换成 mediacodec-copy：直接 mediacodec 在切台重配解码器时
            // 容易在部分机型上崩（native 层，Kotlin 抓不住），copy 模式多一次拷
            // 贝但稳得多，切台不闪退；解不了的自动回落软解。
            mpv.setOptionString("hwdec", "mediacodec-copy")
            // 0.41 新的无 JNI AAudio 后端优先，个别设备不支持时自动往后试。
            mpv.setOptionString("ao", "aaudio,audiotrack,opensles")
            mpv.setOptionString("cache", "yes")
            // 直播默认 display-vdrop（不插帧、不改速）；运动补偿是另外的手动开关。
            mpv.setOptionString("video-sync", "display-vdrop")
            // 缩放器：弱设备/手机用 spline36（省电不糊），dscale 固定 mitchell，
            // cscale 固定 spline36；antiring 0.6 压振铃。
            mpv.setOptionString("scale", "spline36")
            mpv.setOptionString("dscale", "mitchell")
            mpv.setOptionString("cscale", "spline36")
            mpv.setOptionString("scale-antiring", "0.7")
            mpv.setOptionString("dither-depth", "auto")
            mpv.setOptionString("temporal-dither", "yes")
            mpv.setOptionString("video-latency-hacks", "yes")
            mpv.setOptionString("blend-subtitles", "video")
            mpv.setOptionString("audio-pitch-correction", "yes") // 变速时声音不变调
            // 缓冲：cache-secs=20、demuxer-readahead-secs=20（与另一引擎对齐）、
            // demuxer-max-bytes=64MiB、network-timeout=10 秒；
            // demuxer-max-back-bytes 保持默认——用户要暂停/时移，绝不置 0。
            mpv.setOptionString("demuxer-max-bytes", "67108864")
            mpv.setOptionString("cache-secs", "20")
            mpv.setOptionString("demuxer-readahead-secs", "20")
            mpv.setOptionString("network-timeout", "10")
            mpv.setOptionString("keep-open", "no")
            // 无后缀 HLS（如凤凰卫视 fhzw）：分片地址也没有后缀，ffmpeg 的 HLS 解复用
            // 默认挑格式，无后缀分片直接拒掉。只关 extension_picky 即可（ffprobe
            // 实测单用它就能播）；别加 allowed_segment_extensions，那是 ffmpeg 7.0
            // 才有的新选项，mpv 0.1.12 带的老 ffmpeg 不认，整个设置会失效。
            mpv.setOptionString("demuxer-lavf-o", "extension_picky=0")
        }

        // BaseMPVView 的另外两个抽象方法：初始化后选项、属性观察。
        // 本引擎不需要（播完检测用轮询 getPropertyString），空实现即可。
        override fun postInitOptions() {}
        override fun observeProperties() {}
    }

    private var surfaceReady = false
    /** 本引擎的 attach 监听引用：release 时先摘掉，销毁排队期间不再 flush。 */
    private var attachListener: View.OnAttachStateChangeListener? = null
    private var pendingUrl: String? = null
    private var waiterJob: Job? = null

    /** surface 没好之前不 loadfile（mpv 没 surface 时 loadfile 会失败）。
     * 注意：这里故意不用重写 surfaceCreated（BaseMPVView 没把它标 open），
     * 改用贴上窗口监听 + holder.surface.isValid 判断。 */
    private fun flushPending() {
        val url = pendingUrl ?: return
        val v = view ?: return
        if (!surfaceReady) return
        if (v.holder.surface?.isValid != true) return
        pendingUrl = null
        waiterJob?.cancel()
        // command 是 String 变参（0.1.12 javap 实测），直接传多个字符串，别包 arrayOf。
        // 防崩溃：mpv 调用抛异常不闪退，报给控制器走重连/切引擎。
        // 首帧门控：先只上轻量设置（色彩 + 插帧）并清重链，完整链等首帧
        // 已出且分辨率已知再挂，着色器编译绝不挡首帧（控制器 8 秒首帧
        // 看门狗不会被编译误触发）。倍速看门狗已删除：load 时显式 speed=1，
        // 不留旧的 0.92 粘住。
        enqueueLoad(url, loadGeneration)
    }

    /**
     * 无后缀的直播地址（如 http://cc.123.rr.kg/163189/fhzw，凤凰卫视）：
     * mpv 靠后缀和 Content-Type 猜格式，没后缀 + text/plain 就认不出是 HLS。
     * 这类地址基本都是 HLS，直接指定 demuxer=hls；有后缀的走默认探测。
     */
    private fun loadfile(v: MpvView, url: String) {
        // 先 stop：把上一个卡死的拉流强制断开，否则新的 loadfile 可能排在它后面一直等不到执行。
        runCatching { v.mpv.command("stop") }
        val path = url.substringBefore("?").substringAfterLast("/")
        val hasKnownSuffix = path.contains(".") &&
            KNOWN_SUFFIXES.any { path.endsWith(it, ignoreCase = true) }
        if (hasKnownSuffix) {
            v.mpv.command("loadfile", url, "replace")
        } else {
            // 无后缀 HLS：loadfile 时直接带参数，强制 lavf 用 HLS 解复用并关掉
            // 后缀检查。参数跟着这次播放走，不依赖全局 demuxer-lavf-o 有没有生效。
            v.mpv.command("loadfile", url, "replace", "demuxer-lavf-format=hls,demuxer-lavf-o=extension_picky=0")
        }
    }

    /** load 原子任务（mpv-io，URGENT 插队到排队的画质应用之前）：
     *  loadfile + pause/speed + 轻量画质 + 音效一次做完，顺序不被
     *  其它任务打断。代次不符（已被更新的换台取代）直接跳过。
     *  首帧/换台/eof 看门狗从 load 真正执行后起算。 */
    private fun enqueueLoad(url: String, generation: Long) {
        postIo(IoPriority.URGENT) {
            if (generation != loadGeneration) return@postIo
            val v = view ?: return@postIo
            runCatching {
                loadfile(v, url)
                v.mpv.setPropertyString("pause", "no")
                v.mpv.setPropertyString("speed", "1")
                applyLightForLoad(generation)
                applyAudioSettingsOnIo()
                scheduleStreamKindRecheck()
            }.onFailure { e ->
                postErrorToMain(
                    generation,
                    "mpv 调用失败：${e::class.java.simpleName}: ${e.message}",
                )
                return@postIo
            }
            scope.launch {
                if (!released && generation == loadGeneration) onLoadExecuted?.invoke()
            }
            startEofWatch()
            startStallWatch(url, generation)
            startFirstFrameGate(url, generation)
        }
    }

    private fun waitForSurface() {
        waiterJob?.cancel()
        waiterJob = scope.launch {
            repeat(50) { // 最多等 5 秒
                delay(100)
                flushPending()
                if (pendingUrl == null) return@launch
            }
        }
    }

    override fun createView(context: Context): View {
        if (view == null) {
            // 每次建 view 清空旧 mpv 日志，诊断读到的就是这次启动的记录。
            runCatching { context.filesDir.resolve("mpv/mpv.log").delete() }
            // gpu-next 建不起来（老电视盒驱动）就自动退回 vo=gpu + 预烘焙 CAS，
            // 不用用户动手；重试前把失败的 view 丢掉。
            val created = runCatching {
                MpvView(context).also {
                    it.initialize(
                        context.filesDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                        context.cacheDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                    )
                }
            }.getOrElse {
                voFallback = true
                MpvView(context, fallback = true).also {
                    it.initialize(
                        context.filesDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                        context.cacheDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                    )
                }
            }
            view = created.also {
                val listener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        surfaceReady = true
                        flushPending()
                    }

                    override fun onViewDetachedFromWindow(v: View) {
                        surfaceReady = false
                    }
                }
                attachListener = listener
                it.addOnAttachStateChangeListener(listener)
                postIo(IoPriority.NORMAL) { applyAspect() }
            }
        }
        return view!!
    }

    override fun load(url: String) {
        currentUrl = url
        eofReportedFor = null
        // 新流（同 URL 重载也算）：加载代次自增，旧签名/手动覆盖/4K 判定/
        // 音频探测令牌全部失效，本条流重新走首帧门控挂链、重新探音频图。
        loadGeneration++
        // 换台清空 streamInfo 快照：旧台信息绝不让新台假 PLAYING。
        streamInfoSnapshot.set(null)
        manualPictureOverrideGeneration = null
        pendingGateManualOverride = false
        // 换台保留链：签名/lastAutoPicture4k 不清，enqueueLoad 按签名
        // 判定保留还是清链；手动覆盖按规则随换台失效（上面已清）。
        zapBlackCoverGeneration = null
        zapKeptChainGeneration = null
        logged4kNoFilterUrl = null
        firstFrameGateJob?.cancel()
        firstFrameGateGeneration = -1L
        // 换台作废在跑的音频探测：令牌代次不符，旧流绝不下结论。
        tier2ProbeJob?.cancel()
        tier1ParallelProbeJob?.cancel()
        // 手动换台优先：立刻取消上一个台的看门狗，旧的定时器不会再对新台误报。
        stallJob?.cancel()
        val v = view
        if (v == null || !surfaceReady || v.holder.surface?.isValid != true) {
            // View 还没贴上窗口或 surface 还没好：先记下来，等好再播
            pendingUrl = url
            waitForSurface()
            return
        }
        // 防崩溃：mpv 调用抛异常不闪退，报给控制器走重连/切引擎。
        // 首帧门控：先只上轻量设置（色彩 + 插帧）并清重链，完整链等首帧
        // 已出且分辨率已知再挂；倍速看门狗已删除，load 时显式 speed=1。
        enqueueLoad(url, loadGeneration)
    }

    override fun play() {
        postIo(IoPriority.URGENT) {
            runCatching { view?.mpv?.setPropertyString("pause", "no") }
        }
    }

    override fun pause() {
        postIo(IoPriority.URGENT) {
            runCatching { view?.mpv?.setPropertyString("pause", "yes") }
        }
    }

    override fun seekTo(positionMs: Long) {
        // 回看：时移源上按绝对时间跳（单位秒）
        postIo(IoPriority.URGENT) {
            runCatching {
                view?.mpv?.command("seek", (positionMs / 1000.0).toString(), "absolute")
            }
        }
    }

    override fun setAspect(mode: AspectMode) {
        aspect = mode
        postIo(IoPriority.NORMAL) { applyAspect() }
    }

    private fun applyAspect() {
        // 读不到 mpv（刚销毁）就跳过，别崩。
        // 原始：不改比例、不裁切；16:9/4:3：强制指定比例；铺满：原比例 + panscan=1
        // 充满屏幕（裁掉溢出）；拉伸：比例改成屏幕比例，忽略原比例直接拉满。
        runCatching {
            val mpv = view?.mpv ?: return@runCatching
            when (aspect) {
                AspectMode.ORIGINAL -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyString("panscan", "0")
                }
                AspectMode.FILL_16_9 -> {
                    mpv.setPropertyString("video-aspect-override", "16:9")
                    mpv.setPropertyString("panscan", "0")
                }
                AspectMode.RATIO_4_3 -> {
                    mpv.setPropertyString("video-aspect-override", "4:3")
                    mpv.setPropertyString("panscan", "0")
                }
                AspectMode.FILL -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyString("panscan", "1")
                }
                AspectMode.STRETCH -> {
                    mpv.setPropertyString("video-aspect-override", displayAspectRatio())
                    mpv.setPropertyString("panscan", "0")
                }
            }
        }
    }

    /** 屏幕比例（宽/高，小数）：拉伸模式用它把画面直接拉满屏。 */
    private fun displayAspectRatio(): String {
        val dm = appContext.resources.displayMetrics
        val ratio = dm.widthPixels.toFloat() / dm.heightPixels.coerceAtLeast(1).toFloat()
        return "%.4f".format(ratio)
    }

    // ---------- 画质增强 ----------

    /** APK 里 assets/shaders 下的着色器文件（首次用时拷到 mpv 配置目录）。 */
    private val SHADER_ASSETS = listOf(
        "shaders/FSRCNNX_x2_8-0-4-1.glsl",
        "shaders/FSRCNNX_x2_16-0-4-1.glsl",
        "shaders/KrigBilateral.glsl",
        "shaders/ravu-lite-ar-r4.glsl",
        "shaders/ravu-lite-ar-r4-force.glsl",
        "shaders/sigmoid.glsl",
        "shaders/ArtCNN_C4F16_DS.glsl",
        "shaders/nlmeans_weak.glsl",
        "shaders/nlmeans_medium.glsl",
        "shaders/nlmeans_strong.glsl",
        "shaders/CAS.glsl",
        "shaders/CAS_0.3.glsl",
        "shaders/CAS_0.5.glsl",
        "shaders/CAS_0.8.glsl",
        "shaders/CAS_1.0.glsl",
        "shaders/anime4k/Anime4K_Clamp_Highlights.glsl",
        "shaders/anime4k/Anime4K_Restore_CNN_M.glsl",
        "shaders/anime4k/Anime4K_Restore_CNN_Soft_M.glsl",
        "shaders/anime4k/Anime4K_Upscale_CNN_x2_M.glsl",
        "shaders/anime4k/Anime4K_Upscale_CNN_x2_S.glsl",
        "shaders/anime4k/Anime4K_AutoDownscalePre_x2.glsl",
        "shaders/anime4k/Anime4K_AutoDownscalePre_x4.glsl",
        "shaders/anime4k/Anime4K_Upscale_Denoise_CNN_x2_M.glsl",
    )

    private fun shaderDir() = appContext.filesDir.resolve("mpv/shaders").apply { mkdirs() }

    private fun ensureShadersCopied() {
        if (shadersCopied) return
        val dir = shaderDir()
        // 版本文件：着色器更新后改这个号，App 下次启动会重新拷一遍。
        // 2026-12-15 审计修复：旧写法先置 copied=true、拷贝失败被吞、
        // 无条件写版本文件——文件缺失/损坏后永不重拷，面板开着链却
        // 静默不挂。现在版本对上也要核文件齐全（存在且非空），缺哪
        // 个补拷哪个；全部齐全才置 copied 并写版本，补不齐下次应用
        // 再试，绝不把失败状态永久记死。
        val versionFile = dir.resolve("version.txt")
        val versionOk = versionFile.exists() &&
            runCatching { versionFile.readText().trim() }.getOrNull() == SHADER_VERSION
        var complete = true
        for (asset in SHADER_ASSETS) {
            val dest = dir.resolve(asset.substringAfterLast("/"))
            if (versionOk && dest.exists() && dest.length() > 0L) continue
            val copied = runCatching {
                appContext.assets.open(asset).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                dest.exists() && dest.length() > 0L
            }.getOrDefault(false)
            if (!copied) {
                complete = false
                Log.w("MpvEngine", "shader copy failed: $asset")
            }
        }
        if (complete) {
            shadersCopied = true
            runCatching { versionFile.writeText(SHADER_VERSION) }
        }
    }

    private fun shaderPath(name: String): String = shaderDir().resolve(name).absolutePath

    /** 面板手动改设置：立刻投递 mpv-io 应用（异步，不堵主线程），不走首帧门控的等待。
     *  分辨率已知的：取消本条流还没跑完的门控，完整链当场挂；
     *  分辨率还没知的：先上轻量设置并记住手动意图，门控等分辨率已知后
     *  按手动覆盖挂完整链（见 applyPictureSettingsNow 的未知分辨率分支）。
     *  同值重走入口（打开面板/设置流初次发射/刷新诊断）不是手动改动：
     *  不记覆盖、不绕过 4K 规则，且签名相同会被同值短路跳过、不重挂链。 */
    override fun applyPictureSettings(settings: PictureSettings) {
        val changed = settings != picSettings
        picSettings = settings
        // 面板手动改动是用户当下意图：即使当前是 4K 也立即应用（超分/
        // Anime4K 仍按 4K 规则旁路，CAS/去色带/S 形按手动加载）；
        // 只在本条流（本加载代次）内有效，换台后自动 4K 规则重新生效。
        if (changed) {
            manualPictureOverrideGeneration = loadGeneration
            pendingGateManualOverride = true
        }
        val manual = changed ||
            manualPictureOverrideGeneration == loadGeneration
        val generation = loadGeneration
        // mpv-io 异步应用（latest-wins）：主线程不等着色器编译，
        // 按键/退出/信息栏在编译卡住时照常响应。分辨率已知与否
        // 在 mpv-io 上判定：已知则完整链当场挂并取消门控；
        // 未知则轻量先行 + 门控收尾（applyPictureSettingsNow 内处理）。
        val token = pictureApplyToken.incrementAndGet()
        postIo(IoPriority.PICTURE) {
            if (token != pictureApplyToken.get()) return@postIo // 已被更新的应用取代
            if (generation != loadGeneration) return@postIo // 已换台，旧应用作废
            picSettings = settings
            val (w, h) = readVideoSize()
            if (w > 0 && h > 0) {
                firstFrameGateJob?.cancel()
                firstFrameGateGeneration = -1L
            }
            // 异常绝不杀死 mpv-io 线程：应用失败记日志并清签名，
            // 下次手动改动/轮询补挂还能重试。
            runCatching { applyPictureSettingsNow(manualOverride = manual) }
                .onFailure {
                    lastAppliedPictureSignature = null
                    Log.w("MpvEngine", "manual picture apply failed: $it")
                }
        }
    }

    /** 只播种不应用（2026-12-13）：控制器建好新实例后、load 之前喂当前
     *  设置。只换内部 picSettings，不挂链、不动门控——load 的轻量先行和
     *  首帧门控后的完整链自然读到这份设置，手动关掉的重链不会复活。 */
    override fun seedPictureSettings(settings: PictureSettings) {
        picSettings = settings
    }

    // ---------- 音效 V1.2 ----------

    /** V1.2 音效下发状态：已解析层级（ViewModel 按渲染模式+探测+内存解析）、
     *  直播/点播分类、上次实际生效层级（判断要不要走静音切换序列）、
     *  Tier2 本实例探测状态（null=没测过，测过就不再测，结果回调 ViewModel 缓存）。 */
    @Volatile private var audioTier: AudioTier = AudioTier.TIER1
    @Volatile private var audioStreamKind: AudioStreamKind = AudioStreamKind.LIVE
    private var lastAudioTierUsed: AudioTier? = null
    @Volatile private var tier2ProbePassedLocal: Boolean? = null
    private var tier2ProbeJob: Job? = null
    /** 殿堂级 Phase 1/2：Tier1 并联图（asplit/amix）探测状态
     *  （null=没测过，true=已确认接受，false=本会话内已被拒、改串行回退链）。
     *  缓存结论只是提示：true 跳过探测，false/null 都在下次下发时现场重探，
     *  绝不因一次缓存的 false 永久串行（见 setAudioTier1ParallelProbeCached）。
     *  现场探测结果经 onAudioTier1ParallelProbe 回调 ViewModel（PASS 才存盘）。 */
    @Volatile private var tier1ParallelPassedLocal: Boolean? = null
    private var tier1ParallelProbeJob: Job? = null
    /** 音频探测代次：requestAudioReprobe 自增作废在跑探测的令牌。 */
    @Volatile private var audioProbeGeneration: Long = 0L
    /** 上次 requestAudioReprobe 时刻（elapsedRealtime）：1 秒内重复调用忽略。 */
    private var lastAudioReprobeAtMs: Long = -1L
    /** 上次实际下发的 af 串：探测令牌与重探判定用。 */
    private var lastDispatchedAf: String = ""
    /** 老设备标志缓存（总内存 <2GB）：首次构建时读一次，之后复用。 */
    private var lowEndDeviceCached: Boolean? = null
    private var audioUnmuteJob: Job? = null
    private var audioMutedBySwitch = false
    private var onAudioStreamKind: ((AudioStreamKind) -> Unit)? = null
    private var onAudioTier2Probe: ((Boolean) -> Unit)? = null
    private var onAudioTier1ParallelProbe: ((Boolean) -> Unit)? = null
    private var irAssetsCopied = false

    override fun setOnAudioStreamKind(cb: ((AudioStreamKind) -> Unit)?) {
        onAudioStreamKind = cb
    }

    override fun setOnAudioTier2Probe(cb: ((Boolean) -> Unit)?) {
        onAudioTier2Probe = cb
    }

    override fun setOnAudioTier1ParallelProbe(cb: ((Boolean) -> Unit)?) {
        onAudioTier1ParallelProbe = cb
    }

    /** 缓存结论喂入：只当提示用。true=已知通过，跳过探测；false/null=
     *  没结论，下次下发并联图时现场重探——缓存的 false 绝不永久锁串行
     *  （旧行为会把一次误判钉死一整个版本）。本实例已现场测出结论时
     *  不覆盖。喂入 false 不重下发、不取消在跑探测，让现场探测定夺。 */
    override fun setAudioTier1ParallelProbeCached(passed: Boolean?) {
        if (passed != true || tier1ParallelPassedLocal != null) return
        tier1ParallelPassedLocal = true
        tier1ParallelProbeJob?.cancel()
        Log.d("MpvEngine", "tier1 parallel probe cached=true (hint: skip probe)")
    }

    /** 调用方要求重新探测音频图（接口默认空实现，mpv 重写）：清掉 Tier2/
     *  Tier1 并联两个本会话锁存、取消在跑探测；当前设置确实需要 Tier2
     *  卷积或 Tier1 并联图（音乐厅生效且环绕未抢占）时立刻重下发链并
     *  重新探测。1 秒内重复调用忽略（防面板连点/回调风暴）。只改
     *  af/audio-delay，绝不重载视频。 */
    override fun requestAudioReprobe() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastAudioReprobeAtMs >= 0 && now - lastAudioReprobeAtMs < 1_000L) return
        lastAudioReprobeAtMs = now
        audioProbeGeneration++
        tier2ProbeJob?.cancel()
        tier1ParallelProbeJob?.cancel()
        tier2ProbePassedLocal = null
        tier1ParallelPassedLocal = null
        val hallEffective = audioSettings.concertHallLevel != "OFF" &&
            audioSettings.surroundLevel == "OFF"
        val needsProbe = hallEffective &&
            (audioTier == AudioTier.TIER2 || audioTier == AudioTier.TIER1)
        Log.d("MpvEngine", "requestAudioReprobe: latches cleared, needsProbe=$needsProbe")
        if (needsProbe && view?.mpv != null) applyAudioSettingsNow()
    }

    override fun applyAudioSettings(settings: AudioSettings) {
        // 旧入口（无层级/分类）：按 Tier1 + 直播安全下发，保证旧调用方行为不变。
        audioSettings = settings
        audioTier = AudioTier.TIER1
        applyAudioSettingsNow()
    }

    override fun applyAudioSettings(
        settings: AudioSettings,
        tier: AudioTier,
        streamKind: AudioStreamKind,
    ) {
        audioSettings = settings
        audioTier = tier
        audioStreamKind = streamKind
        applyAudioSettingsNow()
    }

    /**
     * 把当前音效设置应用到 mpv（V1.2）：AudioChainBuilder 构建完整链，
     * af 与 audio-delay 同步下发（链非空 -0.01s 补偿限幅器延迟，直通 0）。
     * 硬规则：只改 af / audio-delay（+层级切换时的 mute），绝不 loadfile、
     * 不重建 vo、不重贴 surface——改音效不重载视频。
     * 换台、切引擎新建实例后也要重应用（mpv 新实例不保留旧滤镜，见 load/flushPending）。
     * 环绕按输出声道数走：已探出多声道才真上混 5.1；立体声（或还没探出来）先按上混上，
     * 探出来是立体声再改加宽——见 scheduleSurroundProbe（原有行为保留）。
     *
     * 静音切换序列（规格 §二 5 步，适配版）：只有实际层级在 Tier1↔Tier2 之间
     * 真切换时才 mute=yes → 下发 af/audio-delay → 等 200ms → mute=no，防卷积图
     * 重建的爆音。滑杆/选项的日常改动层级不变，直接下发不静音，保证跟手；
     * 全关↔Tier1 也不静音（单链增删无爆音风险，静音反而像卡顿）。
     */
    /** 音效应用投递 mpv-io（只改 af/audio-delay，绝不重载视频）。 */
    private fun applyAudioSettingsNow() {
        postIo(IoPriority.NORMAL) { applyAudioSettingsOnIo() }
    }

    private fun applyAudioSettingsOnIo() {
        val mpv = view?.mpv ?: return
        // 下发前先用 mpv 当前 duration/seekable 刷新分类（读不到就保留上次分类，
        // 默认 LIVE 直播安全）；分类变了上报 ViewModel（面板远场提示靠它）。
        refreshStreamKind()
        runCatching {
            val outChannels = when (surroundMultichannel) {
                true -> 6   // 已探出多声道：真上混
                false -> 2  // 已探出立体声：加宽
                null -> 6   // 还没探出来：先上混，让探测读输出来定
            }
            // Tier2 本实例已确认失败：直接按 Tier1 构建，绝不再下发 afir 链。
            val wantTier = if (audioTier == AudioTier.TIER2 && tier2ProbePassedLocal == false) {
                AudioTier.TIER1
            } else audioTier
            val irPath = if (wantTier == AudioTier.TIER2) resolveIrPath() else null
            val result = AudioChainBuilder.build(
                audioSettings, audioStreamKind, wantTier, irPath, outChannels,
                lowEndDevice = isLowEndDevice(),
                tier1ParallelFallback = tier1ParallelPassedLocal == false,
            )
            val tierSwitch = (lastAudioTierUsed == AudioTier.TIER1 && result.tierUsed == AudioTier.TIER2) ||
                (lastAudioTierUsed == AudioTier.TIER2 && result.tierUsed == AudioTier.TIER1)
            if (tierSwitch) {
                audioUnmuteJob?.cancel()
                runCatching { mpv.setPropertyString("mute", "yes") }
                audioMutedBySwitch = true
            }
            mpv.setPropertyString("af", result.afString)
            mpv.setPropertyString("audio-delay", result.audioDelaySec.toString())
            lastDispatchedAf = result.afString
            if (tierSwitch) {
                audioUnmuteJob = scope.launch {
                    delay(200)
                    postIo(IoPriority.NORMAL) {
                        runCatching { view?.mpv?.setPropertyString("mute", "no") }
                    }
                    audioMutedBySwitch = false
                }
            }
            lastAudioTierUsed = result.tierUsed
            // 音频只改 af/audio-delay 属性：不 loadfile、不重建 vo、不重贴 surface、不碰视频层。
            // 这行日志供 logcat 验证——切音频/改音效时视频层没有重建。
            Log.d(
                "MpvEngine",
                "applyAudio: tier=${result.tierUsed} kind=$audioStreamKind " +
                    "gain=${result.finalGainDb}dB delay=${result.audioDelaySec} notes=${result.notes} " +
                    "af chain updated, video layer untouched (no loadfile, no vo rebuild, no surface re-attach)",
            )
            // Tier2 链已下发且本实例还没测过：现场探测 mpv 是否真接受了 afir 图。
            if (result.tierUsed == AudioTier.TIER2 && tier2ProbePassedLocal == null) {
                scheduleTier2Probe(result.afString)
            }
            // Tier1 并联图已下发且本实例还没测过：现场探测 asplit/amix 是否被接受；
            // 被拒则置回退标志重建串行链（见 scheduleTier1ParallelProbe）。
            if (result.tierUsed == AudioTier.TIER1 && result.afString.contains("asplit") &&
                tier1ParallelPassedLocal == null
            ) {
                scheduleTier1ParallelProbe(result.afString)
            }
            surroundProbeJob?.cancel()
            if (audioSettings.surroundLevel != "OFF" && surroundMultichannel == null) {
                scheduleSurroundProbe()
            }
        }
    }

    /** 音频探测判定结果：PASS/FAIL 才锁存结论；NO_VERDICT 不锁存，
     *  下次下发或 requestAudioReprobe 时重探。 */
    private enum class AudioProbeVerdict { PASS, FAIL, NO_VERDICT }

    /**
     * 音频图探测的统一判定（Tier2 afir / Tier1 asplit+amix 共用）：
     * 下发后约 300ms 读回 af，读回含目标滤镜立刻 PASS；读不到不急着判
     * FAIL——约 800ms、1500ms 再读两次（慢设备上 af 属性回读会迟到，
     * 一次读空就降级是误判主因）。三次都读不到、且播放确实已开始
     * （time-pos 在走，或未暂停且已有 time-pos）、且判定当下设置仍需要
     * 这一层，才判 FAIL。播放还没开始就继续等（每秒复读，最长约 6.5 秒），
     * 等不到播放开始则 NO_VERDICT 不锁存，绝不在没播起来时误杀。
     * 令牌 = 下发时的加载代次 + 探测代次 + af 串：换台（load）或
     * requestAudioReprobe 后令牌失效，旧探测直接作废、不下任何结论。
     * 局限同旧版：只能证明图被 mpv 接受，不能证明输出非静音（无电平
     * 回读通道），靠用户真机听感确认。
     */
    private suspend fun awaitAudioProbeVerdict(
        dispatchedAf: String,
        tokenLoadGeneration: Long,
        tokenProbeGeneration: Long,
        accepted: (String?) -> Boolean,
        stillRequired: () -> Boolean,
    ): AudioProbeVerdict {
        fun tokenValid() = tokenLoadGeneration == loadGeneration &&
            tokenProbeGeneration == audioProbeGeneration
        // 属性读回走 mpv-io 异步 Future，协程不阻塞主线程等 native。
        suspend fun prop(key: String): String? = try {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                mpvPropAsync(key).get(3, TimeUnit.SECONDS)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
        val startPos = prop("time-pos")?.toDoubleOrNull()
        // 约 300 / 800 / 1500ms 三次读回，任一次读到目标滤镜立刻 PASS。
        for (waitMs in listOf(300L, 500L, 700L)) {
            delay(waitMs)
            if (!tokenValid()) return AudioProbeVerdict.NO_VERDICT
            val readback = prop("af")
            if (accepted(readback)) return AudioProbeVerdict.PASS
        }
        // 三次都读不到：播放没开始不判 FAIL，继续等播放开始后复读确认。
        repeat(5) {
            if (!tokenValid()) return AudioProbeVerdict.NO_VERDICT
            if (view?.mpv == null) return AudioProbeVerdict.NO_VERDICT
            val pos = prop("time-pos")?.toDoubleOrNull()
            val paused = prop("pause")
            val playbackStarted = (startPos != null && pos != null && pos > startPos) ||
                (paused == "no" && pos != null)
            if (playbackStarted) {
                val readback = prop("af")
                if (accepted(readback)) return AudioProbeVerdict.PASS
                // 已在播、多次读回都没有目标滤镜、设置仍需要这一层：真 FAIL。
                return if (stillRequired()) AudioProbeVerdict.FAIL
                else AudioProbeVerdict.NO_VERDICT
            }
            delay(1_000)
        }
        Log.d(
            "MpvEngine",
            "audio probe NO_VERDICT: playback not started, af='${dispatchedAf.take(60)}…'",
        )
        return AudioProbeVerdict.NO_VERDICT
    }

    /**
     * Tier2 现场探测：下发 afir 链后按 awaitAudioProbeVerdict 判定。
     * PASS 锁存本会话通过并回调（调用方可存盘）；FAIL 锁存本会话失败
     * （不存盘，下个会话/重探可再试）并立刻按 Tier1 重建下发，绝不留
     * 静音链；NO_VERDICT 不锁存。IR 缺失时核心已自动降 Tier1，走不到这里。
     */
    private fun scheduleTier2Probe(dispatchedAf: String) {
        tier2ProbeJob?.cancel()
        val tokenLoad = loadGeneration
        val tokenProbe = audioProbeGeneration
        tier2ProbeJob = scope.launch {
            val verdict = awaitAudioProbeVerdict(
                dispatchedAf, tokenLoad, tokenProbe,
                accepted = { it != null && it.contains("afir") },
                stillRequired = { audioTier == AudioTier.TIER2 },
            )
            if (tier2ProbePassedLocal != null) return@launch
            when (verdict) {
                AudioProbeVerdict.PASS -> {
                    tier2ProbePassedLocal = true
                    Log.d("MpvEngine", "tier2 probe PASS: af readback contains afir")
                    scope.launch { if (!released) onAudioTier2Probe?.invoke(true) }
                }
                AudioProbeVerdict.FAIL -> {
                    tier2ProbePassedLocal = false
                    Log.d("MpvEngine", "tier2 probe FAIL: no afir after re-reads, fallback Tier1")
                    scope.launch { if (!released) onAudioTier2Probe?.invoke(false) }
                    // 立刻降 Tier1 重下发：wantTier 已被本地失败标记压到
                    // Tier1，层级切换走静音序列防爆音；只改 af/audio-delay。
                    applyAudioSettingsNow()
                }
                AudioProbeVerdict.NO_VERDICT -> Unit // 不锁存，下次下发/重探再测
            }
        }
    }

    /**
     * Tier1 并联图现场探测（与 Tier2 同构）：读回含 asplit 且含 amix
     * 才算接受。FAIL 锁存本会话串行回退并立刻重建串行链下发
     * （applyAudioSettingsNow 传 tier1ParallelFallback=true），绝不留
     * 被拒的图；PASS/NO_VERDICT 语义同 Tier2。
     */
    private fun scheduleTier1ParallelProbe(dispatchedAf: String) {
        tier1ParallelProbeJob?.cancel()
        val tokenLoad = loadGeneration
        val tokenProbe = audioProbeGeneration
        tier1ParallelProbeJob = scope.launch {
            val verdict = awaitAudioProbeVerdict(
                dispatchedAf, tokenLoad, tokenProbe,
                accepted = {
                    it != null && it.contains("asplit") && it.contains("amix")
                },
                stillRequired = {
                    audioTier == AudioTier.TIER1 &&
                        lastDispatchedAf.contains("asplit")
                },
            )
            if (tier1ParallelPassedLocal != null) return@launch
            when (verdict) {
                AudioProbeVerdict.PASS -> {
                    tier1ParallelPassedLocal = true
                    Log.d("MpvEngine", "tier1 parallel probe PASS: asplit/amix readback ok")
                    scope.launch { if (!released) onAudioTier1ParallelProbe?.invoke(true) }
                }
                AudioProbeVerdict.FAIL -> {
                    tier1ParallelPassedLocal = false
                    Log.d(
                        "MpvEngine",
                        "tier1 parallel probe FAIL: no asplit/amix after re-reads, serial fallback",
                    )
                    scope.launch { if (!released) onAudioTier1ParallelProbe?.invoke(false) }
                    applyAudioSettingsNow()
                }
                AudioProbeVerdict.NO_VERDICT -> Unit // 不锁存，下次下发/重探再测
            }
        }
    }

    /**
     * 老设备判定（殿堂级 Phase 1）：总内存 <2GB 视为低配，通用 EQ 缩减为
     * 6 段。与 ViewModel 的 AUTO Tier2 内存门槛（>=2GB）同一信号、同一界线；
     * 读不到内存信息时按低配处理（宁可少两段 EQ，不冒老盒子卡顿风险）。
     * 结果缓存，本实例只读一次。
     */
    private fun isLowEndDevice(): Boolean {
        val cached = lowEndDeviceCached
        if (cached != null) return cached
        val totalMem = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(0L)
        val lowEnd = totalMem < 2L * 1024 * 1024 * 1024
        lowEndDeviceCached = lowEnd
        Log.d("MpvEngine", "lowEndDevice=$lowEnd (totalMem=${totalMem / (1024 * 1024)}MB)")
        return lowEnd
    }

    /**
     * IR 文件选择（规格 §四）：供给顺序 ① assets/audio-ir/ 或用户自放的
     * 真实 IR（filesDir/audio-ir/ 下按空间感选近场 short_early.wav /
     * 中场 hall_mid.wav / 远场 hall_long.wav，选中的缺失退 hall_mid.wav）；
     * ② 内嵌真实 IR（EmbeddedIr：维也纳金色大厅 FLAC 一份服务三档，
     * 运行时 atrim 按预设裁剪尾音，首次 Tier2 需要时懒提取到
     * hall_mid.flac，71KB 毫秒级，不挡起播）；③ 都没有/提取失败返回 null，核心自动降 Tier1，
     * 绝不静音。旧版运行时合成的粉红噪声 IR 已移除：桌面实测其卷积
     * 输出比真实 IR 低约 50dB（afir 增益模型对噪声型 IR 压制极重），
     * 作兜底等于近乎静音的 Tier2，比降 Tier1 更危险；残留的合成文件
     * 由 cleanupLegacySyntheticIr 清掉，防其遮挡内嵌真实 IR。
     */
    private fun resolveIrPath(): String? {
        ensureIrAssetsCopied()
        val dir = appContext.filesDir.resolve("audio-ir")
        cleanupLegacySyntheticIr(dir)
        val preferred = when (audioSettings.spaceLevel) {
            "NEAR" -> "short_early.wav"
            "FAR" -> "hall_long.wav"
            else -> "hall_mid.wav"
        }
        for (name in listOf(preferred, "hall_mid.wav").distinct()) {
            val f = dir.resolve(name)
            if (isUsableIr(f)) return f.absolutePath
        }
        if (ensureEmbeddedIrExtracted(dir)) {
            return dir.resolve(EmbeddedIr.FILE_NAME).absolutePath
        }
        return null
    }

    /**
     * IR 文件可用性：存在、可读、非半截（>1KB），且文件头是 WAV（RIFF）、
     * FLAC（fLaC）或 MP3（ID3 标签 / 帧同步字）。amovie 按内容探测格式，
     * 扩展名只是标注；文件头检查防半截文件被误判可用后让 amovie
     * 解码失败静音。
     */
    private fun isUsableIr(f: java.io.File): Boolean {
        if (!f.isFile || !f.canRead() || f.length() <= 1024L) return false
        val header = ByteArray(4)
        val read = runCatching { f.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (read < 3) return false
        val isWav = read == 4 && header.contentEquals("RIFF".toByteArray())
        val isFlac = read == 4 && header.contentEquals("fLaC".toByteArray())
        val isMp3 = (header[0] == 'I'.code.toByte() &&
            header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) ||
            (header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0)
        return isWav || isFlac || isMp3
    }

    /**
     * 把内嵌真实 IR 解码写到 filesDir/audio-ir/hall_mid.flac（缺失/损坏才写，
     * 已提取且可用直接返回）。先写临时文件再改名，避免中途被杀留半截文件。
     * 解码/写盘失败返回 false，调用方降 Tier1，绝不静音、绝不崩。
     */
    private fun ensureEmbeddedIrExtracted(dir: java.io.File): Boolean {
        val dest = dir.resolve(EmbeddedIr.FILE_NAME)
        if (isUsableIr(dest)) return true
        return runCatching {
            dir.mkdirs()
            val tmp = dir.resolve("${EmbeddedIr.FILE_NAME}.tmp")
            tmp.writeBytes(EmbeddedIr.irBytes())
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            val ok = isUsableIr(dest)
            if (ok) {
                Log.d(
                    "MpvEngine",
                    "embedded IR extracted: ${EmbeddedIr.FILE_NAME} (${EmbeddedIr.BYTE_COUNT} bytes)",
                )
            }
            ok
        }.getOrDefault(false)
    }

    /**
     * 清理旧版运行时合成 IR 的残留（标记文件 + 被标记的合成 wav）：
     * 合成 IR 卷积输出近乎静音（见 resolveIrPath 注释），且同名
     * hall_mid.wav 会遮挡内嵌真实 IR，必须清掉。无标记时直接返回，
     * 每次 resolveIrPath 调用的开销只是一次 isFile 检查。
     */
    private fun cleanupLegacySyntheticIr(dir: java.io.File) {
        val marker = dir.resolve(IR_SYNTHETIC_MARKER)
        if (!marker.isFile) return
        runCatching {
            marker.readLines().forEach { name ->
                val trimmed = name.trim()
                if (trimmed.isNotEmpty()) dir.resolve(trimmed).delete()
            }
            marker.delete()
            Log.d("MpvEngine", "legacy synthetic IR cleaned up (superseded by embedded real IR)")
        }
    }

    /**
     * APK assets/audio-ir/ 里的真实 IR 拷到 filesDir（将来供给立体声
     * 48kHz WAV IR 时走这里，优先级高于内嵌 IR）。只补缺失/损坏的，
     * 绝不覆盖已有可用文件（用户自放的同名文件优先）。原子写防半截。
     */
    private fun ensureIrAssetsCopied() {
        if (irAssetsCopied) return
        irAssetsCopied = true
        val dir = appContext.filesDir.resolve("audio-ir").apply { mkdirs() }
        val names = runCatching { appContext.assets.list("audio-ir") }.getOrNull() ?: return
        for (name in names) {
            val dest = dir.resolve(name)
            if (isUsableIr(dest)) continue
            runCatching {
                val tmp = dir.resolve("$name.tmp")
                appContext.assets.open("audio-ir/$name").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    /**
     * 读 mpv duration/seekable 刷新直播/点播分类：isLiveFlag 传 null
     * （mpv 没有可靠的直播标志，Media3 的 isCurrentMediaItemLive 本次未接，
     * 见 PlayerEngine.currentStreamIsLive 注释），只靠时长+可 seek 判断，
     * 证据不足分类器给 LIVE/UNKNOWN，都按直播安全档。属性读不到/解析不了
     * 就保留上次分类不乱跳。换台后 duration 可能晚到：load 后 2 秒再补读一次，
     * 分类变了就重下发链（IR 裁剪上限跟着变）并上报。
     */
    private fun refreshStreamKind() {
        val mpv = view?.mpv ?: return
        val duration = runCatching {
            mpv.getPropertyString("duration")?.toDoubleOrNull()
        }.getOrNull()
        val seekable = runCatching {
            when (mpv.getPropertyString("seekable")) {
                "yes" -> true
                "no" -> false
                else -> null
            }
        }.getOrNull()
        if (duration == null && seekable == null) return
        val kind = AudioStreamClassifier.classify(null, duration, seekable)
        if (kind != audioStreamKind) {
            audioStreamKind = kind
            scope.launch { if (!released) onAudioStreamKind?.invoke(kind) }
        }
    }

    /** 换台后补读分类：duration/seekable 常在 loadfile 后才有值，2 秒后补一次；
     *  分类变了重下发音效链（只改 af/audio-delay，不碰视频）。 */
    private fun scheduleStreamKindRecheck() {
        val generation = loadGeneration
        scope.launch {
            delay(2_000)
            if (generation != loadGeneration) return@launch
            postIo(IoPriority.NORMAL) {
                if (generation != loadGeneration) return@postIo
                val before = audioStreamKind
                refreshStreamKind()
                if (audioStreamKind != before) applyAudioSettingsOnIo()
            }
        }
    }

    /** 探一次输出声道数：上混已上，输出仍是 2 声道就是立体声设备，改加宽。
     * 探的时候环绕必须还开着、且还没探出结果，否则这次探测作废（环绕已关时
     * 输出本来就是立体声，读了会误判成立体声设备）。读不到（还没在播）就不改，
     * 下次重应用时再探。 */
    private fun scheduleSurroundProbe() {
        surroundProbeJob?.cancel()
        surroundProbeJob = scope.launch {
            delay(1500)
            if (audioSettings.surroundLevel == "OFF" || surroundMultichannel != null) return@launch
            postIo(IoPriority.NORMAL) {
                if (audioSettings.surroundLevel == "OFF" ||
                    surroundMultichannel != null
                ) return@postIo
                val outChannels = runCatching {
                    view?.mpv?.getPropertyString("audio-out-params/channel-count")
                        ?.toIntOrNull()
                }.getOrNull() ?: 0
                if (outChannels > 2) {
                    surroundMultichannel = true
                } else if (outChannels == 2) {
                    surroundMultichannel = false
                    applyAudioSettingsOnIo()
                }
            }
            // 读不到（0/空）：不改，下次重应用时再探。
        }
    }

    override fun setCompareOriginal(showOriginal: Boolean) {
        compareOriginal = showOriginal
        // 松开对比时恢复到进入对比前的语义：本条流手动改过就恢复手动链，
        // 否则恢复自动判定（4K 仍不加载滤镜），不借对比开关绕过 4K 规则。
        // 签名含 compareOriginal：按下切真原片、松开恢复手动链，互不短路。
        val manual = manualPictureOverrideGeneration == loadGeneration
        val generation = loadGeneration
        val token = pictureApplyToken.incrementAndGet()
        postIo(IoPriority.PICTURE) {
            if (token != pictureApplyToken.get()) return@postIo
            if (generation != loadGeneration) return@postIo
            applyPictureSettingsNow(manualOverride = manual)
        }
    }

    /** 画质诊断：读回 mpv 实际持有的值 + 磁盘着色器文件，定位“设置写了但没效果”。
     * 着色器写失败时 mpv 只记日志不报错，面板上看不到，只能靠读回来确认。 */
    override fun pictureDiagnostics(): String {
        // 主线程只读缓存并投递刷新：属性读回+日志文件读都在 mpv-io，
        // 面板打开绝不等 native。首次返回“正在读取”，下次打开即最新。
        if (diagnosticsInFlight.compareAndSet(false, true)) {
            postIo(IoPriority.SAMPLE) {
                try {
                    cachedDiagnostics = buildDiagnosticsOnIo()
                } finally {
                    diagnosticsInFlight.set(false)
                }
            }
            if (released) diagnosticsInFlight.set(false)
        }
        return cachedDiagnostics
    }

    private fun buildDiagnosticsOnIo(): String {
        // 全部为 mpv 属性真实读回（非面板意图值）：读不到显示读取失败，
        // 逐滤镜判定只由读回推导，用户据此确认滤镜到底生效没。
        val mpv = view?.mpv
        val sb = StringBuilder()
        sb.append("引擎=mpv voFallback=$voFallback 对比原片=$compareOriginal\n")
        if (mpv == null) {
            sb.append("mpv view 为空（未建好）\n")
        } else {
            fun get(key: String) = runCatching { mpv.getPropertyString(key) }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: "读取失败"
            val shadersRaw = runCatching { mpv.getPropertyString("glsl-shaders") }
                .getOrNull().orEmpty()
            val shaders = shadersRaw.replace(shaderDir().absolutePath + "/", "")
            val names = shaders.split(":", ",")
                .map { it.substringAfterLast("/").trim() }.filter { it.isNotEmpty() }
            fun mounted(name: String) = names.any { it == name }
            val deband = get("deband")
            val interp = get("interpolation")
            sb.append("vo=${get("vo")} 源分辨率=${get("video-params/w")}x${get("video-params/h")} 输出=${view?.width}x${view?.height} forced2x=$lastForcedRoundtrip\n")
            sb.append("glsl-shaders读回=${if (shaders.length > 300) shaders.take(300) + "…" else shaders.ifEmpty { "（空）" }}\n")
            sb.append("CAS文件=$lastCasFile glsl-shader-opts=${get("glsl-shader-opts")}\n")
            sb.append(
                "判定(读回): 超分=" + when {
                    mounted("ravu-lite-ar-r4-force.glsl") -> "挂载(强制2x)"
                    mounted("ravu-lite-ar-r4.glsl") -> "挂载"
                    else -> "未挂"
                } + " Krig=" + if (mounted("KrigBilateral.glsl")) "挂载" else "未挂" +
                " Anime4K=" + when {
                    mounted("Anime4K_Restore_CNN_M.glsl") -> "A挂载"
                    mounted("Anime4K_Restore_CNN_Soft_M.glsl") -> "B挂载"
                    mounted("Anime4K_Upscale_CNN_x2_M.glsl") -> "C挂载"
                    else -> "未挂"
                } + " CAS=" + when {
                    mounted("CAS_1.0.glsl") -> "1.0挂载"
                    mounted("CAS_0.8.glsl") -> "0.8挂载"
                    mounted("CAS_0.5.glsl") -> "0.5挂载"
                    mounted("CAS.glsl") -> "挂载"
                    else -> "未挂"
                } + " S型=" + if (mounted("sigmoid.glsl")) "挂载" else "未挂" +
                " 去色带=$deband 插帧=$interp\n"
            )
            sb.append("去色带读回: deband=$deband iterations=${get("deband-iterations")} threshold=${get("deband-threshold")} range=${get("deband-range")} grain=${get("deband-grain")}\n")
            sb.append("S型读回: 着色器=${mounted("sigmoid.glsl")} sigmoid-upscaling=${get("sigmoid-upscaling")}\n")
            sb.append("均衡器读回: 亮度=${get("brightness")} 对比=${get("contrast")} 饱和=${get("saturation")} 伽马=${get("gamma")}\n")
            sb.append("运动读回: interpolation=$interp video-sync=${get("video-sync")} tscale=${get("tscale")}\n")
            sb.append("帧统计读回: vo-drop=${get("vo-drop-frame-count")} mistimed=${get("mistimed-frame-count")} fps=${get("estimated-vf-fps")} container-fps=${get("container-fps")}\n")
            sb.append("缩放器=${get("scale")} cscale=${get("cscale")} dscale=${get("dscale")} vf=${get("vf")}\n")
        }
        val dir = shaderDir()
        val files = runCatching { dir.listFiles()?.toList().orEmpty() }.getOrNull().orEmpty()
        val fileNames = files.map { it.name }.toSet()
        sb.append("着色器目录=${dir.absolutePath} 文件数=${files.size} sigmoid=${fileNames.contains("sigmoid.glsl")} CAS=${fileNames.contains("CAS.glsl")}\n")
        sb.append("面板设置(意图): 超分=${picSettings.aiUpscale} Anime4K=${picSettings.anime4k} 锐度=${picSettings.sharpness} 去色带=${picSettings.deband} S型=${picSettings.sigmoid} 色彩=${picSettings.colorPreset} 插帧=${picSettings.memc}\n")
        val logFile = appContext.filesDir.resolve("mpv/mpv.log")
        val logLines = runCatching {
            logFile.bufferedReader().lineSequence()
                .filter { l ->
                    l.contains("shader", ignoreCase = true) || l.contains("glsl", ignoreCase = true) ||
                    l.contains("error", ignoreCase = true) || l.contains("failed", ignoreCase = true)
                }.toList().takeLast(6)
        }.getOrNull().orEmpty()
        sb.append("mpv日志(着色器/错误行):\n")
        if (logLines.isEmpty()) sb.append("（无着色器相关行）")
        else logLines.forEach { sb.append(it.take(140)).append("\n") }
        return sb.toString()
    }

    /** 真原片设置（按住对比用）：全部增强显式关死，不依赖 PictureSettings
     *  默认值将来怎么改——超分/Anime4K/去色带/降噪/S 形/插帧关、锐度 "0"
     *  （CAS 不挂）、色彩原始。松开对比按签名恢复手动链。 */
    private fun originalPictureSettings(): PictureSettings = PictureSettings(
        aiUpscale = false,
        deband = "OFF",
        sharpness = "0",
        denoise = "OFF",
        sigmoid = false,
        anime4k = "OFF",
        colorPreset = "ORIGINAL",
        memc = false,
    )

    /** 读当前分辨率：读不到给 0。w>0 且 h>0 才算分辨率已知（首帧已出）。 */
    private fun readVideoSize(): Pair<Int, Int> {
        val mpv = view?.mpv ?: return 0 to 0
        val w = runCatching { mpv.getPropertyString("video-params/w")?.toIntOrNull() }
            .getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyString("video-params/h")?.toIntOrNull() }
            .getOrNull() ?: 0
        return w to h
    }


    /** 色彩预设均衡器四项（轻量，不编译 shader）。 */
    private fun applyColorPreset(s: PictureSettings) {
        val mpv = view?.mpv ?: return
        runCatching {
            val p = PictureSettings.COLOR_PRESETS[s.colorPreset]
                ?: PictureSettings.COLOR_PRESETS["ORIGINAL"]!!
            mpv.setPropertyString("brightness", p[0].toString())
            mpv.setPropertyString("contrast", p[1].toString())
            mpv.setPropertyString("saturation", p[2].toString())
            mpv.setPropertyString("gamma", p[3].toString())
        }
    }

    /** load 时的轻量画质（mpv-io）：决定保留已挂链还是清链轻量先行。
     *  保留条件：上一条流完整链已验证挂上（签名在）、非 4K、非对比、
     *  设置未变、非手动覆盖残留（签名 manualOverride=false，换台后
     *  自动规则重新判定，同签名才算同档位）。保留时只下黑场遮罩
     *  （brightness=-100），glsl/deband/S 形/插帧一律不写——写任何
     *  一个都可能触发 VO 重配，保留就白保留了。首帧门控判定后由
     *  applyPictureSettingsNow 恢复亮度/清链。其它情况走原轻量先行
     *  （清重链，首帧后挂完整链）。 */
    private fun applyLightForLoad(generation: Long) {
        val mpv = view?.mpv ?: return
        val sig = lastAppliedPictureSignature
        val keepChain = sig != null && !sig.is4K && !sig.compareOriginal &&
            !sig.manualOverride && sig.settings == picSettings && !compareOriginal
        if (keepChain) {
            zapBlackCoverGeneration = generation
            zapKeptChainGeneration = generation
            runCatching { mpv.setPropertyString("brightness", "-100") }
            Log.i(
                "MpvEngine",
                "picture zap: kept chain across channel change " +
                    "(settings unchanged, prev non-4K), black cover until " +
                    "resolution known; gate will keep or clear for 4K",
            )
        } else {
            Log.i(
                "MpvEngine",
                "picture zap: plain light apply (reason=" +
                    when {
                        sig == null -> "no verified chain"
                        sig.is4K -> "prev 4K"
                        sig.compareOriginal || compareOriginal -> "compare"
                        sig.manualOverride -> "prev manual override"
                        else -> "settings changed"
                    } + "), full chain at first-frame gate",
            )
            applyPlainPictureSettings()
        }
    }

    /** 恢复黑场遮罩：写回色彩预设 + 正确插帧。只在分辨率已判定后调。 */
    private fun restoreZapBlackCover(is4K: Boolean) {
        if (zapBlackCoverGeneration != loadGeneration) return
        zapBlackCoverGeneration = null
        val s = if (compareOriginal) originalPictureSettings() else picSettings
        applyColorPreset(s)
        runCatching {
            view?.mpv?.setPropertyString(
                "interpolation",
                if (s.memc && !is4K && !compareOriginal) "yes" else "no",
            )
        }
    }

    /**
     * 首帧门控的轻量先行版：只上不编译 shader 的设置——色彩预设
     * （均衡器四项）和运动补偿开关，并显式清掉重链（vf/glsl-shaders/
     * opts/去色带/S 形）。完整链等首帧门控确认首帧已出且分辨率已知后
     * 由 applyPictureSettingsNow() 一次挂上，编译绝不挡首帧。
     */
    private fun applyPlainPictureSettings() {
        val mpv = view?.mpv ?: return
        val s = if (compareOriginal) originalPictureSettings() else picSettings
        // 色彩预设：mpv 原生均衡器，不编译 shader，随时可上。
        runCatching {
            val p = PictureSettings.COLOR_PRESETS[s.colorPreset] ?: PictureSettings.COLOR_PRESETS["ORIGINAL"]!!
            mpv.setPropertyString("brightness", p[0].toString())
            mpv.setPropertyString("contrast", p[1].toString())
            mpv.setPropertyString("saturation", p[2].toString())
            mpv.setPropertyString("gamma", p[3].toString())
        }
        // 运动补偿开关：只是 interpolation 属性，不编译 shader。
        runCatching {
            val (w, h) = readVideoSize()
            val is4K = w >= 3840 || h >= 2160
            mpv.setPropertyString("interpolation", if (s.memc && !is4K && !compareOriginal) "yes" else "no")
        }
        // 确保重滤镜是关的：新流 / 新实例上 vf 和着色器本来就是空的，
        // 这里显式清一遍，防止旧实例残留（切引擎复用实例时）。
        runCatching { mpv.setPropertyString("vf", "") }
        runCatching { mpv.setPropertyString("glsl-shaders", "") }
        // glsl-shader-opts 也清掉（CAS 强度参数），免得残留影响以后挂上的着色器。
        runCatching { mpv.setPropertyString("glsl-shader-opts", "") }
        runCatching { mpv.setPropertyString("deband", "no") }
        runCatching { mpv.setPropertyString("sigmoid-upscaling", "no") }
    }

    /**
     * 首帧门控（替代旧 5 秒稳定等待）：轮询 video-params，首帧已出且
     * 分辨率已知（w>0 且 h>0）立刻挂完整链——不再等稳定窗口、不看
     * time-pos/丢帧。自动路径在首帧前绝不挂链：着色器编译只在首帧后
     * 开始，控制器 8 秒首帧看门狗不会被编译拖住误触发。
     * 门控最长等 8 秒（与控制器首帧看门狗同步）：等不到就收手，控制器
     * 走启动失败回退；万一首帧更晚才出，streamInfo 轮询会补挂（见那边）。
     * 同一代加载已有门控在跑时不重启（手动改设置在分辨率未知时靠它收尾）。
     * 挂链抛错 → 清链退回普通 mpv 并清签名（可由手动/streamInfo 重试），
     * 不弹提示、不回 Media3。
     */
    private fun startFirstFrameGate(url: String, generation: Long) {
        if (firstFrameGateJob?.isActive == true &&
            firstFrameGateGeneration == generation
        ) return
        firstFrameGateJob?.cancel()
        firstFrameGateGeneration = generation
        val gateDone = AtomicBoolean(false)
        val checkInFlight = AtomicBoolean(false)
        firstFrameGateJob = scope.launch {
            val deadline = System.currentTimeMillis() + FIRST_FRAME_WAIT_MS
            while (System.currentTimeMillis() < deadline && !gateDone.get()) {
                if (currentUrl != url || loadGeneration != generation) return@launch
                // 分辨率读回+挂链都在 mpv-io；single-flight 防检查任务
                // 在卡住的应用后面排队堆积。
                if (checkInFlight.compareAndSet(false, true)) {
                    postIo(IoPriority.NORMAL) {
                        try {
                            if (currentUrl != url || loadGeneration != generation) {
                                gateDone.set(true)
                                return@postIo
                            }
                            val (w, h) = readVideoSize()
                            if (w > 0 && h > 0) {
                                val manual = pendingGateManualOverride ||
                                    manualPictureOverrideGeneration == generation
                                val applied = runCatching {
                                    applyPictureSettingsNow(manualOverride = manual)
                                }.isSuccess
                                if (!applied) {
                                    clearFilterChain()
                                    lastAppliedPictureSignature = null
                                    restoreZapBlackCover(is4K = false)
                                }
                                gateDone.set(true)
                            }
                        } finally {
                            checkInFlight.set(false)
                        }
                    }
                    if (released) checkInFlight.set(false)
                }
                delay(FIRST_FRAME_POLL_MS)
            }
            // 门控超时（8 秒分辨率未知）：恢复黑场防永久黑屏。此时多半
            // 还没出帧；若帧更晚才出，streamInfo 补挂会按 4K 判定清链。
            if (loadGeneration == generation && zapBlackCoverGeneration == generation) {
                postIo(IoPriority.NORMAL) {
                    if (loadGeneration == generation) {
                        Log.w("MpvEngine", "picture zap: gate timeout, black cover lifted")
                        restoreZapBlackCover(is4K = false)
                    }
                }
            }
        }
    }

    /** 挂滤镜链失败的退路：把重滤镜全清掉，回到普通 mpv 继续播，不碰流、不回 Media3。
     * 色彩和插帧是轻量设置，留着不动（它们在 applyPlainPictureSettings 里已上好）。
     * glsl-shader-opts 也清掉（CAS 强度参数随链一起走）。 */
    private fun clearFilterChain() {
        val mpv = view?.mpv ?: return
        runCatching { mpv.setPropertyString("vf", "") }
        runCatching { mpv.setPropertyString("glsl-shaders", "") }
        runCatching { mpv.setPropertyString("glsl-shader-opts", "") }
        runCatching { mpv.setPropertyString("deband", "no") }
        runCatching { mpv.setPropertyString("sigmoid-upscaling", "no") }
        runCatching { mpv.setPropertyString("scale", "spline36") }
    }

    /** Anime4K v4.0.1 各模式的着色器链（文件名，按挂载顺序）。
     *  固定 Clamp_Highlights → Restore → Upscale，Clamp 在先。
     *  A·老动画：Restore_CNN_M（去模糊更强）；B·720p：Restore_CNN_Soft_M（线条更柔）；
     *  C·干净高清：源已经干净，不经过 Restore，只 Clamp + Upscale。
     *  Upscale 用 x2_M（v3.2 版——Anime4K v4.0.1 里 Upscale 本来就还是 v3.2，
     *  v4.0 只改了 Clamp 和 Restore）。没有 Deblur 文件，绝不上 v3.x Deblur_DoG。
     *  AutoDownscalePre / Upscale_Denoise 不在链里：直播源一般是 720p/1080i，
     *  不需要预降采样；Restore 自带降噪，不用 Denoise 版 Upscale。
     *  注意 ensureShadersCopied() 是按文件名平铺拷到 files/mpv/shaders/ 的，
     *  这里只给文件名即可。 */
    private fun anime4kShaderNames(mode: String): List<String> = when (mode) {
        "A" -> listOf(
            "Anime4K_Clamp_Highlights.glsl",
            "Anime4K_Restore_CNN_M.glsl",
            "Anime4K_Upscale_CNN_x2_M.glsl",
        )
        "B" -> listOf(
            "Anime4K_Clamp_Highlights.glsl",
            "Anime4K_Restore_CNN_Soft_M.glsl",
            "Anime4K_Upscale_CNN_x2_M.glsl",
        )
        "C" -> listOf(
            "Anime4K_Clamp_Highlights.glsl",
            "Anime4K_Upscale_CNN_x2_M.glsl",
        )
        else -> emptyList()
    }

    /** 诊断里显示的 Anime4K 链说明（配合 lastCasFile）。 */
    private fun anime4kChainLabel(mode: String): String = when (mode) {
        "A" -> "Clamp+Restore+Upscale"
        "B" -> "Clamp+RestoreSoft+Upscale"
        "C" -> "Clamp+Upscale"
        else -> ""
    }

    /**
     * 把当前画质设置应用到 mpv（主线程同步）。链顺序固定：
     * 超分（Anime4K 与 RAVU Lite+KrigBilateral 二选一）→ 锐化 CAS，
     * 降噪永不加载。按住对比时临时用真原片全关设置。
     * 分辨率未知（首帧未出）时只上轻量设置并确保首帧门控在跑，完整链
     * 等门控在首帧+分辨率已知后挂——自动路径绝不在首帧前编译着色器。
     * 自动应用（manualOverride=false）识别到 4K（w>=3840 或 h>=2160）时
     * 不加载任何画质滤镜：glsl-shaders/opts/vf 清空，去色带/S 形/插帧/
     * 去隔行关；色彩预设与 HDR 条件配置保留。面板手动应用
     * （manualOverride=true）是本条流覆盖：CAS/去色带/S 形按手动加载，
     * 超分/Anime4K 在 4K 仍旁路；换台后覆盖失效、自动规则恢复。
     * 同值短路：生效签名与上次相同直接跳过，不重写 glsl-shaders。
     */
    private fun applyPictureSettingsNow(manualOverride: Boolean = false) {
        val mpv = view?.mpv ?: return
        val (knownW, knownH) = readVideoSize()
        if (knownW <= 0 || knownH <= 0) {
            // 首帧未出/分辨率未知：轻量先行 + 门控收尾（手动意图已由
            // pendingGateManualOverride 记住，门控挂链时按手动覆盖）。
            applyPlainPictureSettings()
            currentUrl?.let { startFirstFrameGate(it, loadGeneration) }
            return
        }
        ensureShadersCopied()
        // mpv 内部可能悄悄退回 vo=gpu（gpu-next 建不起来），app 的 voFallback
        // 只在建 view 失败时才置 true，察觉不到。每次应用设置前读回真实 vo 校准。
        if (!voFallback) {
            val actualVo = runCatching { mpv.getPropertyString("vo") }.getOrNull()
            if (actualVo == "gpu") voFallback = true
        }
        val s = if (compareOriginal) originalPictureSettings() else picSettings
        val w = knownW
        val h = knownH
        val is4K = w >= 3840 || h >= 2160
        // 4K 自动不加载滤镜（2026-12-13 用户要求）：自动路径下 CAS/去色带/
        // S 形也不挂，不再只旁路超分。手动路径不走这里，用户当下选择优先；
        // 存盘设置与面板显示均不改写，换台后重新判定。
        val skipAllFiltersFor4k = is4K && !manualOverride && !compareOriginal
        if (!manualOverride && !compareOriginal) lastAutoPicture4k = is4K
        val anime4kOn = s.anime4k != "OFF" && !is4K && !compareOriginal
        val upscaleOn = s.aiUpscale && !is4K && !compareOriginal
        val sigmoidOn = s.sigmoid && !compareOriginal && !skipAllFiltersFor4k
        // 1080p 同分辨率强制生效（2026-12-15 用户要求：手动开超分/
        // Anime4K/S 形，1080 下也要触发）。RAVU 原版带 WHEN 门控：
        // 输出/输入放大倍数 <=1.414 时整链被 mpv 跳过，1080→1080
        // 等于没开。强制版去掉 WHEN，LUMA 先超分到 2x 再由 dscale
        // 缩回输出（超采样往返），手动开就一定做工。Anime4K 的
        // Upscale 本来就无条件生成 2x MAIN 再缩回，不需要强制。
        // S 形改走真 GLSL 着色器（sigmoid.glsl，HOOK OUTPUT，排在
        // CAS 前）：内置 sigmoid-upscaling 只作用于内置放大环节，
        // 着色器超分/1x 时空转；着色器版手动开必生效，且单独开
        // S 形不再借 RAVU 往返链（省成本）。内置属性恒关防双重效果。
        // 只在 RAVU 本会跳过时强制（720→1080 自然放大已触发，不
        // 重复强制）；源上限 1920x1200，内部 2x 不超过约 3840x2400，
        // 更大的源（如 1440p）不强制，免得弱 GPU 被内部 5K 拖死。
        // 4K 旁路、按住对比时都不强制。vf 不动（CPU 缩放太贵且
        // 会动宽高比/HDR 元数据），全程在 GPU 着色器空间完成，
        // 画面比例模式（panscan/override）不受影响。
        val outW = view?.width?.takeIf { it > 0 }
            ?: appContext.resources.displayMetrics.widthPixels
        val outH = view?.height?.takeIf { it > 0 }
            ?: appContext.resources.displayMetrics.heightPixels
        val ravuWouldSkip = !(w.toFloat() / outW < 0.707106f &&
            h.toFloat() / outH < 0.707106f)
        val forceFileReady = shaderDir().resolve("ravu-lite-ar-r4-force.glsl")
            .let { it.exists() && it.length() > 0L }
        val forcedRoundtrip = !is4K && !compareOriginal && ravuWouldSkip &&
            w <= 1920 && h <= 1200 && forceFileReady &&
            upscaleOn
        lastForcedRoundtrip = forcedRoundtrip
        // 同值短路：签名（设置/对比/4K/手动覆盖/实例代次/vo 兜底/
        // 强制往返）与上次完整链相同就整段跳过——面板同值打开、诊断
        // 刷新、streamInfo 轮询都不重写 glsl-shaders、不重编译。
        // 分辨率中途变化使 forcedRoundtrip 翻转时签名失效、重新判定。
        val signature = PictureChainSignature(
            settings = picSettings,
            compareOriginal = compareOriginal,
            is4K = is4K,
            manualOverride = manualOverride,
            engineInstanceGeneration = engineInstanceGeneration,
            voFallback = voFallback,
            forcedRoundtrip = forcedRoundtrip,
        )
        if (signature == lastAppliedPictureSignature) {
            // 换台保留链命中：零改链，只恢复黑场遮罩（亮度+插帧）。
            if (zapKeptChainGeneration == loadGeneration) {
                Log.i(
                    "MpvEngine",
                    "picture apply: kept chain across zap, same class " +
                        "${w}x${h} is4K=$is4K forced2x=$forcedRoundtrip, " +
                        "no glsl rewrite/recompile",
                )
                zapKeptChainGeneration = null
            }
            restoreZapBlackCover(is4K)
            pendingGateManualOverride = false
            return
        }

        // 2026-12-07 #183：ArtCNN C4F16 DS 在 720x576 低分台闪退（compute shaders=0，
        // mpv vo=gpu 不支持计算着色器，一放大就崩）。改回 RAVU Lite + KrigBilateral
        //（#181 已验证在 720x576 稳定、不闪退、画面清楚）。ArtCNN 文件留在包里备用。
        // 2026-12-12：Anime4K 终于真的挂上了（之前面板能选 A/B/C，但这里从来没把
        // 着色器写进 glsl-shaders，选了等于没选）。Anime4K 优先于 AI 超分：面板选
        // A/B/C 时已自动关 aiUpscale，这里再强制一次，两个超分链绝不同时挂。
        // 链固定 Clamp_Highlights → Restore → Upscale（Clamp 在先），v4.0.1；
        // 没有 Deblur 文件，绝不上 v3.x Deblur_DoG。4K 照旧旁路整条超分链。
        // Anime4K 着色器是 //!HOOK 片段着色器（不是 //!COMPUTE），vo=gpu 下也能跑。
        // 2026-12-12：锐度改用 CAS 着色器，替代内置 unsharp（vf 不再挂锐化）。
        // 链顺序：超分（Anime4K 或 RAVU Lite + KrigBilateral）→ 锐化 CAS。
        // CAS 强度：vo=gpu-next 时用 CAS.glsl + glsl-shader-opts 调 Sharpness
        //（CAS 参数上限 1.0，面板最高就是 1.0），锐度 "0" 不挂 CAS、opts 清空；
        // vo=gpu 兜底时 opts 不认，改用预烘焙文件。超分关且锐度关：
        // glsl-shaders 清空。按住对比（原片）时都不挂。
        // 锐度 "0"=CAS 关：不挂任何 CAS 着色器（vo=gpu 兜底也绝不许
        // 把 0 就近选成 CAS_0.3 这类预烘焙文件，旧陷阱已堵死）。
        val sharpAmount = if (compareOriginal || skipAllFiltersFor4k ||
            s.sharpness.trim() == "0"
        ) null else s.sharpness.toFloatOrNull()?.takeIf { it > 0f }
        // CAS 着色器文件：gpu-next 用可调的 CAS.glsl + opts；vo=gpu 兜底
        // opts 不认，按档位选预烘焙文件（"0.5"/"0.8"/"1.0" 精确对应，
        // 旧存量中间值就近取这三档，永不选 0.3）。
        // CAS 兼容版（2026-12-15）：经典 agyild OUTPUT 版，硬编码 TRC、
        // 无 libplacebo linearize/PARAM，vo=gpu 与 gpu-next 都能编译；
        // HOOK OUTPUT 在缩回后的输出分辨率锐化，不被 2x 往返稀释。
        // 强度靠预烘焙文件，不再用 glsl-shader-opts。
        val casShader: String? = when {
            sharpAmount == null -> null
            else -> when (s.sharpness.trim()) {
                "0.5" -> "CAS_0.5.glsl"
                "0.8" -> "CAS_0.8.glsl"
                "1.0" -> "CAS_1.0.glsl"
                else -> listOf(
                    "CAS_0.5.glsl" to 0.5f,
                    "CAS_0.8.glsl" to 0.8f,
                    "CAS_1.0.glsl" to 1.0f,
                ).minByOrNull { kotlin.math.abs(it.second - sharpAmount) }!!.first
            }
        }
        val casDesc = if (casShader == null) "" else "CAS $casShader(OUTPUT)"
        val shaderList = buildList {
            if (anime4kOn) {
                addAll(anime4kShaderNames(s.anime4k).map { shaderPath(it) })
            } else if (upscaleOn || forcedRoundtrip) {
                // 强制往返用去 WHEN 版；自然放大时用原版。单独开
                // S 形时 forcedRoundtrip 也挂这条链作放大载体。
                add(shaderPath(
                    if (forcedRoundtrip) "ravu-lite-ar-r4-force.glsl"
                    else "ravu-lite-ar-r4.glsl"
                ))
                // 强制往返时跳过 Krig：它按 LUMA 宽放大色度，LUMA 已
                // 2x 时色度会被拉到 3840 宽再缩回，弱 GPU 白付成本；
                // 色度走 cscale 缩放即可。自然放大时照常挂。
                if (!forcedRoundtrip) add(shaderPath("KrigBilateral.glsl"))
            }
            if (sigmoidOn) add(shaderPath("sigmoid.glsl"))
            if (casShader != null) add(shaderPath(casShader))
        }
        val chainWrite = runCatching {
            // 先写 opts 再挂着色器，首编译就用对参数；不用 CAS.glsl 时清空，
            // 免得残留参数影响以后挂上的着色器。vf 不再挂锐化，显式清掉
            // （旧版本 unsharp 的残留也一并清掉）。
            // CAS 强度已烘焙进文件，opts 恒清空防残留。
            mpv.setPropertyString("glsl-shader-opts", "")
            mpv.setPropertyString("vf", "")
            // 写链恢复 #300 以前真机验证过的写法：先 set 第一个、其余
            // change-list append（2026-12-15 回退冒号拼接单次写入——
            // #301 手动开超分没效果，冒号拼接在 mpv 0.1.12 属性写入
            // 路径上未经真机验证，列表解析失败会静默整链不挂）。
            // opts 已在上面先写，首编译就用对 CAS 参数。
            if (shaderList.isEmpty()) {
                mpv.setPropertyString("glsl-shaders", "")
            } else {
                mpv.setPropertyString("glsl-shaders", shaderList[0])
                for (extra in shaderList.drop(1)) {
                    mpv.command("change-list", "glsl-shaders", "append", extra)
                }
            }
            mpv.setPropertyString("scale", "spline36")
        }
        lastCasFile = buildList {
            if (anime4kOn) add("Anime4K ${s.anime4k}（${anime4kChainLabel(s.anime4k)}）")
            else if (upscaleOn || forcedRoundtrip) add(
                if (forcedRoundtrip) "RAVU Lite强制2x往返（${w}x${h}→${outW}x${outH}，省Krig）"
                else "RAVU Lite + KrigBilateral"
            )
            if (sigmoidOn) add("S形着色器")
            if (casDesc.isNotEmpty()) add(casDesc)
        }.joinToString(" + ").ifEmpty { "无" }

        // 去色带（关=deband=no，其余按实际生效的 debandParams 给参数；解析失败
        // 回退到档位默认值）。
        runCatching {
            if (s.deband == "OFF" || compareOriginal || skipAllFiltersFor4k) {
                mpv.setPropertyString("deband", "no")
            } else {
                val p = PictureSettings.parseDebandParams(s.debandParams)
                    ?: PictureSettings.DEBAND_PARAMS[s.deband]
                    ?: PictureSettings.DEBAND_PARAMS["MEDIUM"]!!
                mpv.setPropertyString("deband", "yes")
                mpv.setPropertyString("deband-iterations", p[0].toString())
                mpv.setPropertyString("deband-threshold", p[1].toString())
                mpv.setPropertyString("deband-range", p[2].toString())
                mpv.setPropertyString("deband-grain", p[3].toString())
            }
        }
        // S 形走 sigmoid.glsl 着色器（见上）；内置 sigmoid-upscaling
        // 恒关，避免 720p 内置放大时双重效果。
        runCatching { mpv.setPropertyString("sigmoid-upscaling", "no") }
        // 色彩预设：mpv 原生均衡器（亮度/对比度/饱和度/伽马），不是 3D LUT。
        runCatching {
            val p = PictureSettings.COLOR_PRESETS[s.colorPreset] ?: PictureSettings.COLOR_PRESETS["ORIGINAL"]!!
            mpv.setPropertyString("brightness", p[0].toString())
            mpv.setPropertyString("contrast", p[1].toString())
            mpv.setPropertyString("saturation", p[2].toString())
            mpv.setPropertyString("gamma", p[3].toString())
        }
        // 运动补偿：mpv interpolation=yes 只是 tscale 插帧，不是真 MEMC，
        // 只给 24/25fps 电影用；直播/球赛默认 display-vdrop + 不插帧。
        // 4K 自动关插帧。
        runCatching {
            mpv.setPropertyString("interpolation", if (s.memc && !is4K && !compareOriginal) "yes" else "no")
        }
        applyConditionalProfiles()
        if (skipAllFiltersFor4k) {
            // 显式再清一遍：上一条非 4K 流的完整链、条件配置可能写入的
            // deinterlace 都不能残留到 4K 流。HDR 色调映射不是画质滤镜链，
            // 保留条件配置结果；色彩预设均衡器也保留（上面已应用）。
            runCatching { mpv.setPropertyString("vf", "") }
            runCatching { mpv.setPropertyString("glsl-shaders", "") }
            runCatching { mpv.setPropertyString("glsl-shader-opts", "") }
            runCatching { mpv.setPropertyString("deband", "no") }
            runCatching { mpv.setPropertyString("sigmoid-upscaling", "no") }
            runCatching { mpv.setPropertyString("interpolation", "no") }
            runCatching { mpv.setPropertyString("deinterlace", "no") }
            lastCasFile = "无（4K自动不加载滤镜）"
            if (logged4kNoFilterUrl != currentUrl) {
                logged4kNoFilterUrl = currentUrl
                Log.i(
                    "MpvEngine",
                    "4K auto no-filter: ${w}x${h}, glsl/vf/deband/sigmoid off, " +
                        "color preset kept, MEMC off, stored settings unchanged"
                )
            }
        }
        // 签名只在链写入成功后记：写入抛错还记签名，同值短路会把
        // 这次失败永久跳过、手动再开也挂不上（2026-12-15）。
        // mpv 写属性不抛错不等于挂上了（路径不对/列表解析失败都是
        // 静默的）：读回 glsl-shaders 核对每个期望文件名都在，缺一
        // 个就不记签名，下次手动/轮询补挂还能重试。
        val readbackShaders = runCatching { mpv.getPropertyString("glsl-shaders") }
            .getOrNull().orEmpty()
        val expectedNames = if (skipAllFiltersFor4k) emptyList()
            else shaderList.map { it.substringAfterLast("/") }
        val chainMounted = expectedNames.all { readbackShaders.contains(it) }
        if (chainWrite.isSuccess && chainMounted) {
            lastAppliedPictureSignature = signature
        } else {
            lastAppliedPictureSignature = null
            Log.w(
                "MpvEngine",
                "picture chain not mounted: write=${chainWrite.exceptionOrNull()} " +
                    "expected=$expectedNames readback=$readbackShaders",
            )
        }
        // 完整链已按新分辨率判定（4K 已清链/非 4K 已挂链）：恢复黑场。
        restoreZapBlackCover(is4K)
        if (zapKeptChainGeneration == loadGeneration) {
            Log.i(
                "MpvEngine",
                "picture apply: re-applied after zap (class/settings changed) " +
                    "${w}x${h} is4K=$is4K forced2x=$forcedRoundtrip manual=$manualOverride",
            )
            zapKeptChainGeneration = null
        }
        pendingGateManualOverride = false
        // 应用证据日志：设置/分辨率/手动与否 + mpv 实际读回，真机
        // “开了没效果”时看这一行就知道链到底挂没挂上。
        Log.i(
            "MpvEngine",
            "picture apply: upscale=${s.aiUpscale} deband=${s.deband} " +
                "sigmoid=${s.sigmoid} sharpness=${s.sharpness} anime4k=${s.anime4k} " +
                "${w}x${h} out=${outW}x${outH} forced2x=$forcedRoundtrip " +
                "is4K=$is4K manual=$manualOverride compare=$compareOriginal " +
                "readback glsl=${runCatching { mpv.getPropertyString("glsl-shaders") }.getOrNull()} " +
                "deband=${runCatching { mpv.getPropertyString("deband") }.getOrNull()}/" +
                "${runCatching { mpv.getPropertyString("deband-iterations") }.getOrNull()}/" +
                "${runCatching { mpv.getPropertyString("deband-threshold") }.getOrNull()}/" +
                "${runCatching { mpv.getPropertyString("deband-range") }.getOrNull()}/" +
                "${runCatching { mpv.getPropertyString("deband-grain") }.getOrNull()} " +
                "sigmoidShader=${readbackShaders.contains("sigmoid.glsl")} " +
                "sigmoidProp=${runCatching { mpv.getPropertyString("sigmoid-upscaling") }.getOrNull()} " +
                "eq=${runCatching { mpv.getPropertyString("brightness") }.getOrNull()}/" +
                "${runCatching { mpv.getPropertyString("contrast") }.getOrNull()}/" +
                "${runCatching { mpv.getPropertyString("saturation") }.getOrNull()}/" +
                "${runCatching { mpv.getPropertyString("gamma") }.getOrNull()} " +
                "interp=${runCatching { mpv.getPropertyString("interpolation") }.getOrNull()} " +
                "voDrop=${runCatching { mpv.getPropertyString("vo-drop-frame-count") }.getOrNull()}",
        )
    }

    /** 条件配置：隔行自动去隔行，HDR 自动转 SDR；切回 SDR 时把参数复位。 */
    private fun applyConditionalProfiles() {
        val mpv = view?.mpv ?: return
        runCatching {
            val interlaced = mpv.getPropertyString("video-frame-info/interlaced")
            mpv.setPropertyString("deinterlace", if (interlaced == "yes") "yes" else "no")
        }
        runCatching {
            val gamma = mpv.getPropertyString("video-params/gamma")
            if (gamma == "pq" || gamma == "hlg") {
                hdrProfileActive = true
                mpv.setPropertyString("target-prim", "bt.709")
                mpv.setPropertyString("target-trc", "bt.1886")
                mpv.setPropertyString("tone-mapping", "bt.2446a")
                mpv.setPropertyString("target-peak", "100")
                mpv.setPropertyString("hdr-compute-peak", "yes")
                // HDR 专属：高光峰值统计分位数 + 局部对比度恢复，只在 HDR 条件块里，
                // 8 档 SDR 色彩预设只改均衡器，绝不碰这些参数。
                mpv.setPropertyString("hdr-peak-percentile", "99.995")
                mpv.setPropertyString("hdr-contrast-recovery", "0.30")
            } else if (hdrProfileActive) {
                hdrProfileActive = false
                mpv.setPropertyString("target-prim", "auto")
                mpv.setPropertyString("target-trc", "auto")
                mpv.setPropertyString("tone-mapping", "auto")
                mpv.setPropertyString("target-peak", "auto")
                mpv.setPropertyString("hdr-compute-peak", "no")
                // 回 SDR 时把 HDR 参数复位到 mpv 默认值（和上面 HDR 分支的值相同，
                // 写出来是为了隔离：HDR 参数只属于这个条件块）。
                mpv.setPropertyString("hdr-peak-percentile", "99.995")
                mpv.setPropertyString("hdr-contrast-recovery", "0.30")
            }
        }
    }

    override fun streamInfo(): StreamInfo? {
        // 主线程只读快照（代次不符=旧台信息，直接当无信息），
        // 采样投递 mpv-io single-flight；采样里的 4K 跨槛重应用
        // 也在 mpv-io 上做，轮询永不堵主线程。
        val generation = loadGeneration
        if (samplingInFlight.compareAndSet(false, true)) {
            postIo(IoPriority.SAMPLE) {
                try {
                    if (generation == loadGeneration) {
                        streamInfoSnapshot.set(
                            StreamInfoSnapshot(
                                generation = generation,
                                sampledAtMs = System.currentTimeMillis(),
                                info = sampleStreamInfoOnIo(),
                            )
                        )
                    }
                } finally {
                    samplingInFlight.set(false)
                }
            }
            if (released) samplingInFlight.set(false)
        }
        val snap = streamInfoSnapshot.get() ?: return null
        return if (snap.generation == generation) snap.info else null
    }

    private fun sampleStreamInfoOnIo(): StreamInfo? {
        val mpv = view?.mpv ?: return null
        // 读属性失败（mpv 刚销毁等）就当没信息，别崩。
        val w = runCatching { mpv.getPropertyString("video-params/w")?.toIntOrNull() }.getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyString("video-params/h")?.toIntOrNull() }.getOrNull() ?: 0
        // 借现有信息轮询做两件事，不新增定时器：
        // 1) 首帧门控补挂：分辨率已知的但本代加载还没挂过完整链（门控
        //    8 秒内没等到首帧、首帧更晚才出），立刻按门控语义补挂；
        // 2) 流中途分辨率跨过 4K 门槛（ABR 切档等）：签名里的 is4K 与
        //    当前不符就重应用——自动路径升 4K 清链、降回非 4K 经门控
        //    语义立刻恢复手动链；手动覆盖时按手动链重应用（4K 仍旁路
        //    超分/Anime4K，CAS/去色带/S 形保持手动选择）。
        // 签名相同则什么都不做，轮询再频繁也不重挂链。
        if (w > 0 && h > 0) {
            val is4KNow = w >= 3840 || h >= 2160
            val applied = lastAppliedPictureSignature
            if (applied == null || applied.is4K != is4KNow ||
                applied.settings != picSettings
            ) {
                val manual = pendingGateManualOverride ||
                    manualPictureOverrideGeneration == loadGeneration
                runCatching { applyPictureSettingsNow(manualOverride = manual) }
            }
        }
        // 帧率：video-params/fps 读不到就换 container-fps / estimated-vf-fps 再试，
        // 保证播着就有 25/30/60 FPS 显示，不是一直空着。
        val fps = listOf("video-params/fps", "container-fps", "estimated-vf-fps")
            .firstNotNullOfOrNull { prop ->
                runCatching { mpv.getPropertyString(prop)?.toDoubleOrNull()?.toFloat() }
                    .getOrNull()?.takeIf { it > 0 }
            }
        val channels = runCatching { mpv.getPropertyString("audio-params/channel-count")?.toIntOrNull() }.getOrNull() ?: 0
        val bitrate = runCatching { mpv.getPropertyString("video-bitrate")?.toLongOrNull()?.div(1000) }.getOrNull()
        val videoCodec = runCatching { mpv.getPropertyString("video-codec") }.getOrNull()
        val audioCodec = runCatching { mpv.getPropertyString("audio-codec") }.getOrNull()
        if (w <= 0 && h <= 0 && channels == 0 && bitrate == null) return null
        return StreamInfo(
            quality = StreamInfo.qualityFor(w, h),
            audio = StreamInfo.audioFor(channels),
            bitrateKbps = bitrate,
            fps = fps,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            engineName = name,
        )
    }

    /** 换台看门狗：10 秒还不出画面就当播失败，报给 Controller 走自动试下一条线路。
     * mpv 只在异常/eof 时报错，连上但一直不给画面的死台不会触发任何错误，App 会
     * 一直停在加载中、换台也没反应——靠这个看门狗把“死等”变成“报错+自动换线”。
     * 手动换台会取消旧的看门狗（load() 里 cancel + 按 currentUrl 比对），用户操作优先。 */
    private fun startStallWatch(url: String, generation: Long) {
        stallJob?.cancel()
        val checkInFlight = AtomicBoolean(false)
        val pictureSeen = AtomicBoolean(false)
        stallJob = scope.launch {
            repeat(10) {
                delay(1_000)
                if (currentUrl != url || loadGeneration != generation) return@launch
                if (pictureSeen.get()) return@launch
                if (checkInFlight.compareAndSet(false, true)) {
                    postIo(IoPriority.NORMAL) {
                        try {
                            if (currentUrl != url || loadGeneration != generation) {
                                return@postIo
                            }
                            val mpv = view?.mpv ?: return@postIo
                            val paused = runCatching {
                                mpv.getPropertyString("pause")
                            }.getOrNull()
                            if (paused != "no") {
                                pictureSeen.set(true)
                                return@postIo
                            }
                            val pos = runCatching {
                                mpv.getPropertyString("time-pos")?.toDoubleOrNull()
                            }.getOrNull()
                            if (pos != null) {
                                pictureSeen.set(true)
                                return@postIo
                            }
                            val eof = runCatching {
                                mpv.getPropertyString("eof-reached")
                            }.getOrNull()
                            if (eof == "yes") pictureSeen.set(true)
                        } finally {
                            checkInFlight.set(false)
                        }
                    }
                    if (released) checkInFlight.set(false)
                }
            }
            // 给最后一次检查留一轮回读时间再下结论。
            delay(1_000)
            if (currentUrl == url && loadGeneration == generation &&
                !pictureSeen.get()
            ) {
                postErrorToMain(generation, "mpv 换台超时：10 秒不出画面")
            }
        }
    }

    /** 播完/断流时 mpv 置 eof-reached=yes；每秒看一次，报给 Controller 做自动重连。 */
    private fun startEofWatch() {
        eofJob?.cancel()
        val checkInFlight = AtomicBoolean(false)
        eofJob = scope.launch {
            while (true) {
                delay(1_000)
                val url = currentUrl ?: break
                val generation = loadGeneration
                if (eofReportedFor == url) continue
                if (checkInFlight.compareAndSet(false, true)) {
                    postIo(IoPriority.NORMAL) {
                        try {
                            if (currentUrl != url || loadGeneration != generation) {
                                return@postIo
                            }
                            val eof = runCatching {
                                view?.mpv?.getPropertyString("eof-reached")
                            }.getOrNull()
                            if (eof == "yes" && eofReportedFor != url) {
                                eofReportedFor = url
                                postErrorToMain(generation, "mpv 播完了或断流了")
                            }
                        } finally {
                            checkInFlight.set(false)
                        }
                    }
                    if (released) checkInFlight.set(false)
                }
            }
        }
    }

    /**
     * 释放引擎。native 销毁顺序（防切引擎/重置时 native 崩溃）：
     * 绝不在 View 还挂在窗口上时销毁 mpv native——旧 View 还贴着窗口时
     * 先 destroy，之后 surfaceDestroyed 再回调 detachSurface 就会对着
     * 已销毁句柄操作（native 层，Kotlin 抓不住）。
     * 顺序：先停全部看门狗/门控/探测并摘掉本引擎的 attach 监听；
     * View 已 detach 的立刻销毁；还 attached 的把销毁推迟到
     * onDetachedFromWindow（控制器先 bump viewEpoch 让 Compose 移除
     * AndroidView、再调 release，detach 随即发生），detach 后先摘
     * surface 回调再 stop + view.destroy()。重复 release 直接返回。
     * 注意：BaseMPVView 0.1.12 的 destroy() 内部是否先摘 SurfaceHolder
     * 回调，本机无 AAR 可核（沿用旧注释的说法）；这里能保证的是
     * 「attached 时不销毁、detach 后才销毁」这一层顺序。
     */
    override fun release() {
        if (released) return
        released = true
        eofJob?.cancel()
        stallJob?.cancel()
        waiterJob?.cancel()
        firstFrameGateJob?.cancel()
        tier2ProbeJob?.cancel()
        tier1ParallelProbeJob?.cancel()
        surroundProbeJob?.cancel()
        audioUnmuteJob?.cancel()
        val v = view
        view = null
        pendingUrl = null
        surfaceReady = false
        if (v == null) {
            ioExecutor.shutdown()
            scope.cancel()
            return
        }
        // 先摘本引擎的 attach 监听，销毁排队期间不再 flushPending。
        attachListener?.let { v.removeOnAttachStateChangeListener(it) }
        attachListener = null
        if (!v.isAttachedToWindow) {
            destroyMpvView(v)
            scope.cancel()
            return
        }
        // 还挂在窗口上：等 detach 后再销毁 native，绝不抢先。
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {}
            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                destroyMpvView(v)
                scope.cancel()
            }
        })
        // 兜底：若 detach 回调已错过（调用 release 时正 detach 中），
        // post 到下一帧复查，未 attached 就直接销毁，不让 native 泄漏。
        v.post {
            if (!v.isAttachedToWindow) {
                destroyMpvView(v)
                scope.cancel()
            }
        }
    }

    /** 真正销毁 mpv View（只在已 detach 时调用）：destroy 作为最后
     *  一条 native 任务投递 mpv-io（URGENT 插队到排队的画质应用
     *  之前，排队普通任务见 released 自行跳过），release 不等待——
     *  画质应用卡住时 destroy 排在其后，按键/退出不受影响。
     *  先摘 surface 回调，再 stop 拉流、view.destroy() 销毁 native，
     *  最后关 executor（本实例线程不泄漏）。防重复销毁。 */
    private var mpvViewDestroyed: Boolean = false
    private fun destroyMpvView(v: MpvView) {
        if (mpvViewDestroyed) return
        mpvViewDestroyed = true
        postIo(IoPriority.URGENT, isDestroy = true) {
            runCatching {
                (v as? SurfaceHolder.Callback)?.let { v.holder.removeCallback(it) }
            }
            runCatching { v.mpv.command("stop") }
            runCatching { v.destroy() }
            ioExecutor.shutdown()
        }
    }

    override fun setOnError(onError: (String) -> Unit) {
        this.onError = onError
    }

    override fun setOnMpvStartupTimeout(cb: (() -> Unit)?) {
        onMpvStartupTimeout = cb
    }

    companion object {
        private const val SHADER_VERSION = "11"
        /** 旧版运行时合成 IR 的标记文件（仅供 cleanupLegacySyntheticIr 清理残留）。 */
        private const val IR_SYNTHETIC_MARKER = ".synthetic-ir"
        /** 首帧门控：等首帧+分辨率最长 8 秒（和控制器首帧看门狗同步）。 */
        private const val FIRST_FRAME_WAIT_MS = 8_000L
        /** 首帧门控轮询间隔：首帧一出就挂链，不等稳定窗口。 */
        private const val FIRST_FRAME_POLL_MS = 150L
        /** 引擎实例代次计数（主线程创建实例，普通自增即可）。 */
        private var engineInstanceCounter: Long = 0L
        private fun nextEngineInstanceGeneration(): Long = ++engineInstanceCounter
        private val KNOWN_SUFFIXES = listOf(
            ".m3u8", ".mp4", ".mpd", ".ts", ".flv", ".mkv",
            ".webm", ".mov", ".m4v", ".avi", ".mp3", ".aac",
        )
    }
}
