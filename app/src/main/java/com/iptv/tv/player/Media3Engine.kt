package com.iptv.tv.player

import android.content.Context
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        // 缓冲对齐（2026-12-15，与 mpv 同为 20 秒/64MB）：最小缓冲 20 秒、
        // 最大 30 秒；起播仍只等 0.5 秒就上屏（用户定，不变）；卡住再缓冲
        // 后攒 2.5 秒再续播（旧 1 秒太贴边，源稍慢就反复掉帧）。
        // 四参数写死：max 必须 >= min，否则 build 直接抛异常。
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(20_000, 30_000, 500, 2_500)
                // 缓冲硬上限 64MB（与 mpv demuxer-max-bytes 对齐）。
                .setTargetBufferBytes(64 * 1024 * 1024)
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
        // 复用同一个 PlayerView（2026-12-15 切回 Media3 黑屏修复）：每次新建
        // PlayerView 时，旧 View 从窗口摘除会调 player.clearVideoSurface，
        // 若摘除发生在新 View 挂上之后，新画面 surface 被清掉——声音在、
        // 画面黑。复用单例 View 就没有旧 View 摘除清 surface 这一步。
        playerView?.let { existing ->
            (existing.parent as? android.view.ViewGroup)?.removeView(existing)
            // 强制重绑：先摘 player 再挂回，PlayerView 重新把 TextureView
            // surface 交给 player（同 player 直接赋值是 no-op，不重绑）。
            existing.player = null
            existing.player = player
            return existing
        }
        // 用布局里的 PlayerView（TextureView 做画面层）：切台时留住上一台最后一帧，
        // 新台第一帧到了再换，中间不黑屏。直接 new PlayerView 默认是 SurfaceView，
        // 切台重配解码器时会清成黑屏，setKeepContentOnPlayerReset 也拦不住。
        val view = android.view.LayoutInflater.from(context)
            .inflate(com.iptv.tv.R.layout.media3_player_view, null) as PlayerView
        view.player = player
        // 挂上窗口后保险重绑一次 surface（切引擎时 load 可能先于挂载执行，
        // prepare 时还没有 surface，挂载后不重绑就一直黑屏）。
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.post {
                    if (playerView === v) {
                        (v as PlayerView).player = null
                        v.player = player
                    }
                }
            }
            override fun onViewDetachedFromWindow(v: View) {}
        })
        view.useController = false // 遥控 UI 由 App 自己的信息条/控制条负责
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER) // 不要转圈图标：拿到关键帧就直接出画面
        view.setKeepContentOnPlayerReset(true)
        contentFrame = view.findViewById(androidx.media3.ui.R.id.exo_content_frame)
        applyAspect(view)
        playerView = view
        return view
    }

    override fun load(url: String) {
        // 永远正常速度（2026-12-15 删倍速看门狗）：load 时显式写回 1.0，
        // 防旧版本/异常路径留下的 0.92 粘住。上一台的分辨率也清掉，
        // 免得死台靠残留尺寸被误判出画面。
        lastVideoSize = null
        runCatching {
            player.setPlaybackParameters(PlaybackParameters(1.0f, 1.0f))
            player.setMediaItem(buildMediaItem(url))
            player.prepare()
            player.play()
        }.onFailure { e ->
            onError?.invoke("播放器调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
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

    override fun play() {
        runCatching { player.play() }
    }

    override fun pause() {
        runCatching { player.pause() }
    }

    /** 切离 Media3：停播并清掉缓冲与媒体项（64MB 缓冲不常驻，2GB 电视
     *  双引擎合计不能超内存）；实例保留，下次 load 重新 prepare 即可。
     *  画面层 keepContentOnPlayerReset 保留最后一帧，不黑屏闪烁。 */
    override fun suspendForSwitch() {
        runCatching {
            player.pause()
            player.stop()
            player.clearMediaItems()
        }
        lastVideoSize = null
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
