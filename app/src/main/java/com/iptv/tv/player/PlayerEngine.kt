package com.iptv.tv.player

import android.content.Context
import android.view.View
import com.iptv.tv.data.AspectMode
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

        fun audioFor(channelCount: Int): String? = when (channelCount: Int) {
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
}

/**
 * 控制器：管 mpv 引擎、断网自动重连、播放状态。
 * 重连策略：网闪断后 1s、2s、5s 退避重试，最多 5 次；再失败就停在 ERROR，
 * 由 MainActivity 决定换线路、重建 mpv 还是停在报错。不自动换线路（用户已定）：
 * 失败只重试同一条线路。
 * v2.0：只用 mpv，不再切引擎。重建 mpv 有 guard（防重叠重建，10 秒超时放开）。
 */
class PlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val engineFactory: () -> PlayerEngine,
) {
    private var engine: PlayerEngine? = null
    private var cachedView: View? = null
    private var currentUrl: String? = null
    private var reconnectJob: Job? = null
    private var infoJob: Job? = null
    private var reconnectTries = 0

    /** mpv 实例：只留一个，复用；只有 App 退出（release）时才真正销毁。 */
    private var mpvEngine: PlayerEngine? = null

    /** mpv 被看门狗确认卡死（10 秒不出画面）：下次手动换到别的台时先重置 mpv 再播，
     * 否则卡住的解复用器会挡住新台的 loadfile。平时不置位，不会反复重建。 */
    private var mpvStuck = false
    /** 重建 guard（v2.0）：mpv 正在重建时，新的重建请求先拦住，
     * 换台不拦但先记下来，等这次重建好再加载最后选的那个台。重建好 = 出画面（PLAYING）
     * 或彻底报错（ERROR），10 秒超时也放开，防止卡死一直拦着。
     * 10 秒是用户定的：老电视盒子 GPU 弱 + 画质增强加载慢，8 秒太紧，15 秒太长。 */
    private var rebuilding = false
    private var pendingUrl: String? = null
    private var rebuildTimeoutJob: Job? = null
    /** view 世代：mpv 重置时 +1，界面靠 key(viewEpoch) 重建 AndroidView 换新画面。 */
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

    /** 建 mpv 引擎并立刻建好画面 View（还没贴上窗口也行）；贴上窗口时画面再接管。
     * 引擎只建一次、留着复用：重建时才丢掉旧实例。 */
    private fun ensureEngine() {
        if (engine == null) {
            engine = (mpvEngine ?: engineFactory().also { mpvEngine = it }).also {
                it.setOnError { msg -> onEngineError(msg) }
            }
            cachedView = engine!!.createView(context)
        }
    }

    fun currentView(context: Context): View {
        ensureEngine()
        return cachedView!!
    }

    /** 重建 guard 开始：10 秒还没出画面也没报错，当这次重建卡住了，放开 guard，别一直拦着。 */
    private fun startRebuildGuard() {
        rebuilding = true
        rebuildTimeoutJob?.cancel()
        rebuildTimeoutJob = scope.launch {
            delay(10_000)
            if (rebuilding) finishRebuild()
        }
    }

    /** 重建完成：清掉 guard；重建的过程中用户换过台，就加载最后选的那个台。 */
    private fun finishRebuild() {
        rebuildTimeoutJob?.cancel()
        rebuildTimeoutJob = null
        rebuilding = false
        val pending = pendingUrl
        pendingUrl = null
        if (pending != null && pending != currentUrl) play(pending)
    }

    /** 丢掉 mpv 实例（连同它的 view），下次播自动建个新的。
     * 坏实例（花屏）上调 pause 会 native 闪退，直接丢掉最安全。
     * mpv 卡死、报错换台时也走这里。正在重建时再调直接返回，防重叠重建。 */
    fun resetMpvEngine() {
        if (rebuilding) return
        runCatching { mpvEngine?.release() }
        mpvEngine = null
        engine = null
        cachedView = null
        mpvStuck = false
        _viewEpoch.value += 1
        startRebuildGuard()
    }

    /** 换台：mpv 重建还没好时不直接加载，先记下最后选的台，等重建好再播；
     * 这样黑屏时连按换台不会打断重建，选的台也不会丢。 */
    fun play(url: String) {
        if (rebuilding) {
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
        ensureEngine()
        reconnectJob?.cancel()
        reconnectTries = 0
        _lastError.value = null
        currentUrl = url
        _state.value = PlayerState.LOADING
        safeEngine { load(url) }
        safeEngine { play() }
        startInfoTicker()
    }

    fun pause() {
        safeEngine { pause() }
        paused = true
        _state.value = PlayerState.IDLE
    }

    /** 直播暂停 / 继续（继续就是重播同一条线路）。 */
    private var paused = false
    fun togglePause() {
        if (paused) {
            paused = false
            currentUrl?.let { play(it) }
        } else {
            pause()
        }
    }

    fun setAspect(mode: AspectMode) {
        // 比例切失败不影响播：吞掉异常，不走重连。
        runCatching { engine?.setAspect(mode) }
    }

    /** 画质增强设置转给 mpv；重建后要重新调一次。 */
    fun applyPictureSettings(settings: PictureSettings) {
        runCatching { engine?.applyPictureSettings(settings) }
    }

    /** 音效设置转给 mpv；重建后要重新调一次。 */
    fun applyAudioSettings(settings: AudioSettings) {
        runCatching { engine?.applyAudioSettings(settings) }
    }

    /** 按住对比：原片 / 增强切换，转给 mpv。 */
    fun setCompareOriginal(showOriginal: Boolean) {
        runCatching { engine?.setCompareOriginal(showOriginal) }
    }

    /** 画质诊断：读回 mpv 实际状态。 */
    fun pictureDiagnostics(): String {
        return runCatching { engine?.pictureDiagnostics() }.getOrNull() ?: ""
    }

    fun onPlaying() {
        _state.value = PlayerState.PLAYING
        reconnectTries = 0
        // 出画面了：重建完成，清掉 guard；重建的过程中换过台就播最后选的那个。
        if (rebuilding) finishRebuild()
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
            // 彻底播不了：重建也算完了，清掉 guard。
            if (rebuilding) finishRebuild()
            return
        }
        if (reconnectTries >= 5) {
            _state.value = PlayerState.ERROR
            if (rebuilding) finishRebuild()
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
                safeEngine { load(url) }
                safeEngine { play() }
            }
        }
    }

    private fun startInfoTicker() {
        infoJob?.cancel()
        infoJob = scope.launch {
            while (true) {
                // 读信息失败（引擎刚销毁等）就当没信息，别让轮询协程崩掉。
                val info = runCatching { engine?.streamInfo() }.getOrNull()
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
        rebuildTimeoutJob?.cancel()
        rebuildTimeoutJob = null
        // App 退出才真正销毁 mpv 引擎（mpv 的 native 实例只在这里销毁一次）。
        runCatching { mpvEngine?.release() }
        mpvEngine = null
        engine = null
        cachedView = null
    }
}
