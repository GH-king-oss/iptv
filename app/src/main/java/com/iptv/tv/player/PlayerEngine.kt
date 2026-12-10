package com.iptv.tv.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcelable
import android.os.RemoteException
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.data.PictureSettings
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize

/**
 * 实时识别的播放信息：测不到的那一项就是 null，UI 上不显示那一项。
 * Parcelable：v2.0 Phase 2 跨进程（AIDL）从 :player 进程取回来。
 */
@Parcelize
data class StreamInfo(
    val quality: String? = null,   // 标清 / HD / FHD / 4K（按分辨率）
    val audio: String? = null,     // 立体声 / 单声道 / 5.1
    val bitrateKbps: Long? = null, // 实时测到的码率；测不到不显示
    val fps: Float? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val engineName: String = "",
) : Parcelable {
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
 * 播放器引擎边界：v2.0 只用 mpv 一个播放器，UI 不直接碰引擎。
 * Phase 2：引擎跑在 :player 进程的 PlayerService 里，这个接口是服务侧的
 * 引擎契约（MpvEngine 实现），主进程的 PlayerController 通过 AIDL 转发。
 * createView 已删：画面 SurfaceView 归主进程，Surface 跨进程传给服务。
 */
interface PlayerEngine {
    val name: String
    fun load(url: String)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun setAspect(mode: AspectMode)
    fun streamInfo(): StreamInfo?
    fun release()
    /** 画质增强设置：mpv 应用着色器/均衡器。 */
    fun applyPictureSettings(settings: PictureSettings) {}
    /** 音效设置：mpv 应用音频滤镜链。 */
    fun applyAudioSettings(settings: AudioSettings) {}
    /** 按住对比：true 显示原片（全部增强临时关闭），false 恢复当前增强设置。 */
    fun setCompareOriginal(showOriginal: Boolean) {}
    /** 画质诊断：读回 mpv 实际状态 + 磁盘着色器文件，供面板显示排查。 */
    fun pictureDiagnostics(): String = ""
    /** 引擎自己判断“播不下去”（如持续卡住、报错）时回调，由 Controller 决定重连。 */
    fun setOnError(onError: (String) -> Unit)
    /** mpv 挂上一个 Surface 渲染（Surface 来自主进程的 SurfaceView，跨进程传过来）。 */
    fun attachSurface(surface: Surface)
    /** Surface 销毁时调用，mpv 停止渲染。 */
    fun detachSurface()
    /** Surface 尺寸变化时调用（横竖屏/窗口大小变化）。 */
    fun surfaceChanged(width: Int, height: Int)
}

/**
 * 控制器（主进程）：管播放器服务、断网自动重连、播放状态。
 * v2.0 Phase 2：mpv 跑在独立 :player 进程的 PlayerService 里，Controller
 * 是个代理——所有播放操作都经 AIDL 转发给服务，画面 Surface 也经 AIDL 传过去。
 *
 * 重连策略：网闪断后 1s、2s、5s 退避重试，最多 5 次；再失败就停在 ERROR，
 * 由 MainActivity 决定换线路、重建 mpv 还是停在报错。不自动换线路（用户已定）：
 * 失败只重试同一条线路。
 *
 * 播放器进程死了（native 崩溃）：DeathRecipient / onServiceDisconnected 二选一
 * 触发都行（AtomicBoolean 防重复处理），自动重新绑定、重挂 Surface、重播当前台。
 * 连续死 3 次就不再自动重启，停在 ERROR 等用户点“重新加载”（防死循环）。
 * 10 秒 guard（用户定的重建超时）：服务 10 秒没连回来，放开 restarting、报 ERROR。
 */
class PlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private var currentUrl: String? = null
    private var reconnectJob: Job? = null
    private var infoJob: Job? = null
    private var reconnectTries = 0

    /** mpv 被看门狗确认卡死（10 秒不出画面）：下次手动换到别的台时先重置 mpv 再播，
     * 否则卡住的解复用器会挡住新台的 loadfile。平时不置位，不会反复重建。 */
    private var mpvStuck = false

    /**
     * 播放器进程重启 guard：进程死了正在重新绑定时，换台不直接加载，先记下来，
     * 等服务连回来、Surface 重挂好再加载最后选的那个台。服务 10 秒没连回来就
     * 放开 guard、报 ERROR，防止卡死一直拦着。
     * 10 秒是用户定的：老电视盒子 GPU 弱 + 画质增强加载慢，8 秒太紧，15 秒太长。
     */
    private var restarting = AtomicBoolean(false)
    private var pendingUrl: String? = null
    private var restartTimeoutJob: Job? = null
    /** 连续进程死亡次数：播出来（PLAYING）或用户手动换台就清零；到 3 次不再自动重启。 */
    private var restartStreak = 0

    /** view 世代：Phase 1 里 mpv 重置时 +1 换新画面；Phase 2 SurfaceView 常驻主进程，
     * 进程重启只重挂 Surface 不换 View，世代不再变化，留着字段是给 MainActivity 的
     * key(viewEpoch) 用的（接口不变）。 */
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

    // ---- 播放器服务绑定（主进程侧） ----

    private var service: IPlayerService? = null
    private var bound = false
    private var surfaceView: SurfaceView? = null
    private var currentSurface: Surface? = null
    private var pendingSurface: Surface? = null
    private var paused = false
    private var currentAspect: AspectMode = AspectMode.ORIGINAL
    private var currentPic: PictureSettings = PictureSettings()
    private var currentAudio: AudioSettings = AudioSettings()
    private var compareOriginal = false

    private val deathRecipient = IBinder.DeathRecipient { onPlayerProcessDied() }

    /** 服务推过来的错误回调（Binder 线程上跑，转回 Main 再处理）。 */
    private val playerCallback = object : IPlayerCallback.Stub() {
        override fun onError(msg: String) {
            scope.launch { onEngineError(msg) }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IPlayerService.Stub.asInterface(binder)
            service = svc
            try {
                binder?.linkToDeath(deathRecipient, 0)
            } catch (e: RemoteException) {
                // Binder 已经死了：当作进程死亡处理。
                onPlayerProcessDied()
                return
            }
            runCatching { svc.registerCallback(playerCallback) }
            onServiceReady(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // 服务进程崩了（不是正常解绑）：自动重启。
            onPlayerProcessDied()
        }
    }

    init {
        bindService()
    }

    private fun bindService() {
        if (bound) return
        val intent = Intent(context, PlayerService::class.java)
        bound = context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    /**
     * 服务连上了（首次绑定或进程重启后重连）：重挂 Surface、重发画质/音效/比例，
     * 再把待播的地址（换台时记下的 pendingUrl，或重启前正在播的 currentUrl）加载上。
     */
    private fun onServiceReady(svc: IPlayerService) {
        val wasRestarting = restarting.getAndSet(false)
        restartTimeoutJob?.cancel()
        restartTimeoutJob = null
        // Surface 重挂（SurfaceView 还在主进程，Surface 跨进程传过去）。
        currentSurface?.let { s ->
            runCatching { svc.attachSurface(s) }
        }
        pendingSurface = null
        // 设置重发：新 mpv 实例是干净的，画质/音效/比例都要重新调一次。
        runCatching {
            svc.setAspect(currentAspect.name)
            svc.applyPictureSettings(currentPic)
            svc.applyAudioSettings(currentAudio)
            svc.setCompareOriginal(compareOriginal)
        }
        val url = pendingUrl ?: if (wasRestarting) currentUrl else null
        pendingUrl = null
        if (url != null) loadUrl(url)
    }

    /**
     * 播放器进程死了：DeathRecipient 和 onServiceDisconnected 都可能触发，
     * AtomicBoolean 保证只处理一次。连续死 3 次就不再自动重启，停在 ERROR
     * 等用户点“重新加载”（那次手动播放会清零计数、重新绑定）。
     */
    private fun onPlayerProcessDied() {
        if (!restarting.compareAndSet(false, true)) return
        service = null
        restartStreak++
        _state.value = PlayerState.BUFFERING
        if (restartStreak >= 3) {
            restarting.set(false)
            _lastError.value = "播放器进程反复崩溃"
            _state.value = PlayerState.ERROR
            return
        }
        startRestartGuard()
        // 重新绑定：系统会拉起新的 :player 进程，连上后 onServiceReady 恢复播放。
        bound = false
        bindService()
    }

    /** 重启 guard 开始：10 秒服务还没连回来，当这次重启卡住了，放开 guard、报 ERROR。 */
    private fun startRestartGuard() {
        restartTimeoutJob?.cancel()
        restartTimeoutJob = scope.launch {
            delay(10_000)
            if (restarting.getAndSet(false)) {
                _lastError.value = "播放器进程重启超时"
                _state.value = PlayerState.ERROR
            }
        }
    }

    // ---- 画面 SurfaceView（主进程拥有） ----

    /**
     * 视频画面：SurfaceView 留在主进程，Surface 经 AIDL 传给 :player 进程的 mpv。
     * Surface 重建（旋转/界面重建）时重新传一次；销毁时通知服务停止渲染。
     */
    fun currentView(context: Context): View {
        if (surfaceView == null) {
            surfaceView = SurfaceView(context).also { sv ->
                sv.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        currentSurface = holder.surface
                        pendingSurface = holder.surface
                        flushSurface()
                    }

                    override fun surfaceChanged(
                        holder: SurfaceHolder, format: Int, width: Int, height: Int,
                    ) {
                        runCatching { service?.surfaceChanged(width, height) }
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        currentSurface = null
                        pendingSurface = null
                        runCatching { service?.detachSurface() }
                    }
                })
            }
        }
        return surfaceView!!
    }

    /** Surface 就绪且服务已连上：把 Surface 传给 mpv；服务还没连上就先记着。 */
    private fun flushSurface() {
        val svc = service ?: return
        val s = pendingSurface ?: return
        pendingSurface = null
        runCatching { svc.attachSurface(s) }
    }

    // ---- 播放控制（经 AIDL 转发给服务） ----

    /** 防崩溃：AIDL 调用出异常（服务死了等）不闪退，走统一报错/重连。 */
    private inline fun safeService(block: IPlayerService.() -> Unit) {
        runCatching { service?.block() }.onFailure { e ->
            onEngineError("播放器调用失败：${e::class.java.simpleName}: ${e.message}")
        }
    }

    /** 换台：播放器进程重启还没好时不直接加载，先记下最后选的台，等服务连回来再播；
     * 这样黑屏时连按换台不会打断重启，选的台也不会丢。 */
    fun play(url: String) {
        // 用户手动换台：连续崩溃计数清零（下次崩了重新自动重启）。
        restartStreak = 0
        if (restarting.get()) {
            pendingUrl = url
            return
        }
        doPlay(url)
    }

    private fun doPlay(url: String) {
        // 同一个地址正在播/正在加载：别重复加载（按下即连时按下和松手会各调一次）。
        if (url == currentUrl && _state.value != PlayerState.IDLE && _state.value != PlayerState.ERROR) {
            return
        }
        // mpv 卡死 / 加载失败后手动换台：先丢掉坏掉的实例再播新台，
        // 否则拿坏掉的实例去 loadfile，多点几次就闪退。
        if (mpvStuck || _state.value == PlayerState.ERROR) {
            resetMpvEngine()
        }
        val svc = service
        if (svc == null) {
            // 服务还没连上（首次绑定或进程刚死）：先记下来，连上后 onServiceReady 播。
            pendingUrl = url
            currentUrl = url
            _state.value = PlayerState.LOADING
            bindService()
            startInfoTicker()
            return
        }
        loadUrl(url)
    }

    /** 真正加载：状态、重连计数、信息轮询都在这里；服务没连上时不调这条。 */
    private fun loadUrl(url: String) {
        reconnectJob?.cancel()
        reconnectTries = 0
        _lastError.value = null
        currentUrl = url
        _state.value = PlayerState.LOADING
        safeService { load(url) }
        safeService { play() }
        startInfoTicker()
    }

    fun pause() {
        safeService { pause() }
        paused = true
        _state.value = PlayerState.IDLE
    }

    /** 直播暂停 / 继续（继续就是重播同一条线路）。 */
    fun togglePause() {
        if (paused) {
            paused = false
            currentUrl?.let { play(it) }
        } else {
            pause()
        }
    }

    fun setAspect(mode: AspectMode) {
        currentAspect = mode
        // 比例切失败不影响播：吞掉异常，不走重连。
        runCatching { service?.setAspect(mode.name) }
    }

    /** 画质增强设置转给 mpv；服务重建/进程重启后要重新调一次（onServiceReady 里重发）。 */
    fun applyPictureSettings(settings: PictureSettings) {
        currentPic = settings
        runCatching { service?.applyPictureSettings(settings) }
    }

    /** 音效设置转给 mpv；服务重建/进程重启后要重新调一次（onServiceReady 里重发）。 */
    fun applyAudioSettings(settings: AudioSettings) {
        currentAudio = settings
        runCatching { service?.applyAudioSettings(settings) }
    }

    /** 按住对比：原片 / 增强切换，转给 mpv。 */
    fun setCompareOriginal(showOriginal: Boolean) {
        compareOriginal = showOriginal
        runCatching { service?.setCompareOriginal(showOriginal) }
    }

    /** 画质诊断：读回 mpv 实际状态（跨进程取）。 */
    fun pictureDiagnostics(): String {
        return runCatching { service?.pictureDiagnostics() }.getOrNull() ?: ""
    }

    /**
     * 软重建（Phase 2）：让 :player 进程丢掉当前 mpv 实例、建个新的（不重启进程）。
     * 进程已经死了就改走重新绑定。Phase 1 的 resetMpvEngine 是进程内重建，
     * 现在这条只发一个 IPC，真正的重建在服务里做。
     */
    fun resetMpvEngine() {
        val svc = service
        if (svc == null) {
            // 服务已断：重新绑定，连上后 onServiceReady 恢复当前台。
            pendingUrl = currentUrl
            bindService()
            return
        }
        runCatching { svc.restartPlayer() }.onFailure { e ->
            onEngineError("播放器重建失败：${e.message}")
        }
        mpvStuck = false
        // 软重建后新 mpv 是干净的：设置要重新调一次。
        runCatching {
            svc.setAspect(currentAspect.name)
            svc.applyPictureSettings(currentPic)
            svc.applyAudioSettings(currentAudio)
            svc.setCompareOriginal(compareOriginal)
        }
    }

    fun onPlaying() {
        _state.value = PlayerState.PLAYING
        reconnectTries = 0
        restartStreak = 0
    }

    fun onBuffering() {
        if (_state.value == PlayerState.PLAYING) _state.value = PlayerState.BUFFERING
    }

    private fun onEngineError(msg: String) {
        _lastError.value = msg
        // 看门狗报“换台超时”= mpv 解复用器卡死，新台的 loadfile 会被挡住：记下来，
        // 下次手动换台时先重置 mpv（丢掉卡住的实例）再播。
        if (msg.contains("换台超时")) mpvStuck = true
        if (!autoReconnect || currentUrl == null) {
            _state.value = PlayerState.ERROR
            return
        }
        // 2026-12-10 用户定：只重试 1 次（原来 5 次），重试还不行就报 ERROR、
        // 下面出提示，让用户自己手动切台，不用等自动重试。
        if (reconnectTries >= 1) {
            _state.value = PlayerState.ERROR
            return
        }
        reconnectTries++
        val waitMs = when (reconnectTries) {
            1 -> 1_000L
            2 -> 2_000L
            else -> 5_000L
        }
        _state.value = PlayerState.BUFFERING
        reconnectJob = scope.launch {
            delay(waitMs)
            currentUrl?.let { url ->
                safeService { load(url) }
                safeService { play() }
            }
        }
    }

    private fun startInfoTicker() {
        infoJob?.cancel()
        infoJob = scope.launch {
            while (true) {
                // 读信息失败（服务刚断等）就当没信息，别让轮询协程崩掉。
                val info = runCatching { service?.getStreamInfo() }.getOrNull()
                _info.value = info
                // 出画面的信号：引擎没有直接报“播上了”的回调，onPlaying() 一直没人调，
                // 状态就一直卡在 LOADING，连带错误重置也不跑。这里用实际播出来的视频
                // 信息当信号——有分辨率/帧率/码率就是真在播了，转成 PLAYING。
                if (_state.value == PlayerState.LOADING && info != null &&
                    (info.quality != null || info.fps != null || info.bitrateKbps != null)
                ) {
                    onPlaying()
                }
                delay(1_000)
            }
        }
    }

    fun release() {
        reconnectJob?.cancel()
        infoJob?.cancel()
        restartTimeoutJob?.cancel()
        restartTimeoutJob = null
        // App 退出：解绑服务，:player 进程随服务销毁（mpv 在服务 onDestroy 里销毁）。
        // 只要 bindService 调过就要 unbind（不管服务连上没有），否则连接泄漏、
        // 服务连上后还会往已释放的 Controller 回调。
        if (bound) {
            runCatching { service?.unregisterCallback(playerCallback) }
            runCatching { context.unbindService(serviceConnection) }
            bound = false
        }
        service = null
        surfaceView = null
        currentSurface = null
        pendingSurface = null
    }
}
