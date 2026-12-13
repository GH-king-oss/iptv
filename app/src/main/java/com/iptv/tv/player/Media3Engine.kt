package com.iptv.tv.player

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.iptv.tv.data.AspectMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Media3 引擎（默认）：ExoPlayer 1.11.1，4K 硬解（设备支持时自动用 MediaCodec 硬解）。
 * 码率用 DefaultBandwidthMeter 实测；分辨率/帧率/声道从当前轨道里读。
 */
class Media3Engine(context: Context) : PlayerEngine {
    override val name: String = "Media3"

    private val bandwidthMeter = DefaultBandwidthMeter.Builder(context).build()
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val dataSourceFactory = DefaultDataSource.Factory(
        context,
        // 注意：Factory 没有 (Call.Factory, TransferListener) 双参构造，
        // 码率表要走 setTransferListener（1.11.1 实测 AAR 核对过）
        OkHttpDataSource.Factory(okHttpClient)
            // 运营商 CDN 常按 UA 拦请求：ExoPlayer 的默认 UA 会被当成未知客户端，
            // 分片下不来就报 Source error；mpv 能播就是它用的另一个 UA。
            // 这里改成常见手机浏览器 UA，并把超时放宽（这路源有时很慢）。
            .setUserAgent("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
            .setTransferListener(bandwidthMeter),
    )
    // 没有 IDR 的直播流：允许从非 IDR 的 I 帧起播（带参数集的 I 帧），
    // 开放 GOP 的前导帧由渲染器丢掉，不花屏、不黑屏；有 IDR 的源不受影响。
    private val extractorsFactory = DefaultExtractorsFactory()
        .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
    private val player: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory))
        .setBandwidthMeter(bandwidthMeter)
        // 起播快：只等 0.5 秒缓冲就上屏（默认 2.5 秒），之后再慢慢攒到 10 秒。
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(10_000, 30_000, 500, 1_000)
                // 异常流缓冲硬上限 32MB：再高的码率也涨不上去，内存不会被拖垮。
                .setTargetBufferBytes(32 * 1024 * 1024)
                .build(),
        )
        .build()

    private var playerView: PlayerView? = null
    /** PlayerView 内部的画面框：强制 16:9/4:3 要改它的比例，resizeMode 做不到。 */
    private var contentFrame: AspectRatioFrameLayout? = null
    private var onError: ((String) -> Unit)? = null
    private var lastVideoSize: VideoSize? = null
    private var aspect: AspectMode = AspectMode.ORIGINAL
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var speedJob: Job? = null
    private var currentSpeed = 1.0f
    /** 缓冲倍速看门狗决策（与 mpv 共用 BufferSpeedWatchdog，阈值见那边）。 */
    private val speedWatchdog = BufferSpeedWatchdog()

    private val listener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            lastVideoSize = videoSize
            // PlayerView 内部监听器在视频尺寸变化时会把画面框比例改回视频原比例，
            // 它在我们之后跑：post 到下一帧再重算，强制比例才不会被盖掉。
            playerView?.post { playerView?.let { applyAspect(it) } }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // 只报 "Source error" 没法定位：把底层原因和错误码也带上。
            val cause = error.cause
            val detail = if (cause != null) "${cause::class.java.simpleName}: ${cause.message}" else ""
            onError?.invoke("${error.message ?: "播放错误"}: $detail (code=${error.errorCode})")
        }
    }

    init {
        player.addListener(listener)
        player.playWhenReady = true
    }

    override fun createView(context: Context): View {
        // 用布局里的 PlayerView（TextureView 做画面层）：切台时留住上一台最后一帧，
        // 新台第一帧到了再换，中间不黑屏。直接 new PlayerView 默认是 SurfaceView，
        // 切台重配解码器时会清成黑屏，setKeepContentOnPlayerReset 也拦不住。
        val view = android.view.LayoutInflater.from(context)
            .inflate(com.iptv.tv.R.layout.media3_player_view, null) as PlayerView
        view.player = player
        view.useController = false // 遥控 UI 由 App 自己的信息条/控制条负责
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER) // 不要转圈图标：拿到关键帧就直接出画面
        view.setKeepContentOnPlayerReset(true)
        contentFrame = view.findViewById(androidx.media3.ui.R.id.exo_content_frame)
        applyAspect(view)
        playerView = view
        return view
    }

    override fun load(url: String) {
        // 换台先回到正常速度，再重新按缓冲情况调；看门狗宽限期重新计时。
        // 防崩溃：播放器调用抛异常不闪退，走统一报错/重连。
        currentSpeed = 1.0f
        speedWatchdog.reset(SystemClock.elapsedRealtime())
        runCatching {
            player.setPlaybackParameters(PlaybackParameters(1.0f, 1.0f))
            player.setMediaItem(buildMediaItem(url))
            player.prepare()
            player.play()
        }.onFailure { e ->
            onError?.invoke("播放器调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
        startSpeedWatch()
    }

    /**
     * 无后缀的直播地址（如 http://cc.123.rr.kg/163189/fhzw，凤凰卫视）：
     * Media3 靠后缀判断类型，没后缀就认不出来，报 UnrecognizedInputFormatException。
     * 这类地址基本都是 HLS（m3u8 列表），直接指定 HLS 类型；万一不是 HLS，
     * 播失败会走现有的切线路 / 切 mpv 兜底。
     */
    private fun buildMediaItem(url: String): MediaItem {
        val path = url.substringBefore("?").substringAfterLast("/")
        val hasKnownSuffix = path.contains(".") &&
            KNOWN_SUFFIXES.any { path.endsWith(it, ignoreCase = true) }
        return if (hasKnownSuffix) {
            MediaItem.fromUri(url)
        } else {
            MediaItem.Builder()
                .setUri(url)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
        }
    }

    /**
     * 缓冲不够时 0.92 倍速边播边攒（声音变速不变调），攒够了回到正常速度。
     * 决策走 BufferSpeedWatchdog（2026-12-13 加固）：8 秒启动宽限、恢复线
     * >3 秒、0.92 最长 12/20 秒、恢复后 8 秒冷却——直播缓冲悬在 2–5 秒
     * 也不会整场慢动作。缓冲/解码配置本身一字未动，只改变速决策。
     * 只在真正变速时打一条日志（引擎/缓冲/新速度），最小变速间隔限流。
     */
    private fun startSpeedWatch() {
        speedJob?.cancel()
        speedJob = scope.launch {
            while (true) {
                delay(500)
                // 播放器释放后读状态会抛异常：直接结束循环，不让协程崩掉。
                val ready = runCatching {
                    player.playWhenReady && player.playbackState == Player.STATE_READY
                }.getOrElse { break }
                if (!ready) continue
                // 缓冲时长 = 已缓冲到的位置 - 当前播放位置（都是毫秒）；
                // 还没缓冲到东西时 bufferedPosition 是 TIME_UNSET，按 0 算。
                val bufferedMs = runCatching {
                    if (player.bufferedPosition == C.TIME_UNSET) 0L
                    else (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
                }.getOrElse { break }
                val newSpeed = speedWatchdog.onSample(
                    SystemClock.elapsedRealtime(), bufferedMs / 1000.0
                )
                if (newSpeed != null) {
                    currentSpeed = newSpeed.toFloat()
                    Log.d("SpeedWatchdog", "Media3 buffer=${bufferedMs}ms speed->$newSpeed")
                    runCatching {
                        player.setPlaybackParameters(PlaybackParameters(currentSpeed, 1.0f))
                    }
                }
            }
        }
    }

    override fun play() {
        runCatching { player.play() }
    }

    override fun pause() {
        runCatching { player.pause() }
    }

    override fun seekTo(positionMs: Long) {
        runCatching { player.seekTo(positionMs) }
    }

    override fun setAspect(mode: AspectMode) {
        aspect = mode
        playerView?.let { applyAspect(it) }
    }

    private fun applyAspect(view: PlayerView) {
        // 原始：原比例适配；16:9/4:3：强制画面框比例（resizeMode 做不到）；
        // 铺满：原比例放大裁切；拉伸：直接拉满屏忽略比例。
        // 强制比例后 resizeMode 用 FIT，让画面框按指定比例显示。
        when (aspect) {
            AspectMode.ORIGINAL -> {
                contentFrame?.setAspectRatio(0f)
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            AspectMode.FILL_16_9 -> {
                contentFrame?.setAspectRatio(16f / 9f)
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            AspectMode.RATIO_4_3 -> {
                contentFrame?.setAspectRatio(4f / 3f)
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            AspectMode.FILL -> {
                contentFrame?.setAspectRatio(0f)
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            }
            AspectMode.STRETCH -> {
                contentFrame?.setAspectRatio(0f)
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
        }
    }

    override fun streamInfo(): StreamInfo? {
        // 优先从当前轨道读（有声明的码率/帧率/声道），再用实测码率与画面尺寸补。
        var width = lastVideoSize?.width ?: 0
        var height = lastVideoSize?.height ?: 0
        var fps: Float? = null
        var channels = 0
        var declaredBitrate = 0
        var videoCodec: String? = null
        var audioCodec: String? = null
        for (group in player.currentTracks.groups) {
            if (!group.isSelected) continue
            val format = group.getTrackFormat(0)
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    if (format.width > 0) width = format.width
                    if (format.height > 0) height = format.height
                    if (format.frameRate > 0) fps = format.frameRate
                    if (format.bitrate > 0) declaredBitrate = format.bitrate
                    videoCodec = format.sampleMimeType?.substringAfterLast("/")
                }
                C.TRACK_TYPE_AUDIO -> {
                    channels = format.channelCount
                    audioCodec = format.sampleMimeType?.substringAfterLast("/")
                }
            }
        }
        // 码率显示：优先用流里声明的码率（视频本身的编码码率）。
        // bandwidthMeter.bitrateEstimate 是下载速度，刚开播猛冲缓冲时会虚高几十 Mbps，
        // 不是真实码率，只能在拿不到声明码率时兜底。
        val bitrate = declaredBitrate.takeIf { it > 0 }?.div(1000)?.toLong()
            ?: bandwidthMeter.bitrateEstimate.takeIf { it > 0 }?.div(1000)
        if (width <= 0 && height <= 0 && channels == 0 && bitrate == null) return null
        return StreamInfo(
            quality = StreamInfo.qualityFor(width, height),
            audio = StreamInfo.audioFor(channels),
            bitrateKbps = bitrate,
            fps = fps,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            engineName = name,
        )
    }

    override fun release() {
        speedJob?.cancel()
        runCatching { player.removeListener(listener) }
        runCatching { player.release() }
        // 引擎丢弃后协程也一并取消，不留后台任务（连换 90 次也不涨）。
        scope.cancel()
    }

    override fun setOnError(onError: (String) -> Unit) {
        this.onError = onError
    }

    companion object {
        private val KNOWN_SUFFIXES = listOf(
            ".m3u8", ".mp4", ".mpd", ".ts", ".flv", ".mkv",
            ".webm", ".mov", ".m4v", ".avi", ".mp3", ".aac",
        )
    }
}
