package com.iptv.tv.player

import android.content.Context
import android.net.Uri
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Media3 引擎（默认）：ExoPlayer 1.11.1，4K 硬解（设备支持时自动用 MediaCodec 硬解）。
 * 码率用 DefaultBandwidthMeter 实测；分辨率/帧率/声道从当前轨道里读。
 */
class Media3Engine(context: Context) : PlayerEngine {
    override val name: String = "Media3"

    private val appContext = context.applicationContext
    private val bandwidthMeter = DefaultBandwidthMeter.Builder(context).build()
    // 多连接 + 连接复用（2026-12-20 用户批准）：连接池/调度上限共 6 条，
    // 分片预取最多占 2 条（见 prefetchSemaphore），给播放本身留 4 条
    // （播放列表刷新、音视频分片、重定向都走这里）；空闲连接保活 5 分钟，
    // 换台/切线路回同一 CDN 时直接复用，少一轮 TCP/TLS 握手。
    // 说明：ExoPlayer 本身按顺序下分片，不会自己开 4 条并行下同一路流；
    // 并行来自预取那 2 条提前把后面分片下进共用缓存，播放读缓存命中。
    private val okHttpClient = OkHttpClient.Builder()
        // 死台快速失败（2026-12-22）：连接 6 秒/读间隔 10 秒封顶，
        // 不再让死源拖 15/30 秒；正常 CDN 分片间隔远小于 10 秒。
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 6
            maxRequestsPerHost = 6
        })
        .retryOnConnectionFailure(true)
        .build()
    // 预取专用客户端：与播放共用连接池/调度（总连接数仍封顶 6），
    // 只多一个整调用超时，死分片不长期占预取连接。
    private val prefetchHttpClient = okHttpClient.newBuilder()
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    // 分片共用磁盘缓存（2026-12-20）：预取下的分片和播放读的是同一份
    // SimpleCache，预取才真正帮上忙（不共用缓存的预取只是白占带宽）。
    // 上限 128MB、LRU 淘汰；建缓存失败（磁盘满/被占用）就退回纯网络
    // 单连接播放，绝不因缓存拖垮播放。FLAG_IGNORE_CACHE_ON_ERROR：
    // 缓存读写出错时自动绕过缓存走网络。
    private val segmentCache: SimpleCache? = runCatching {
        SimpleCache(
            File(appContext.cacheDir, "media3-segments"),
            LeastRecentlyUsedCacheEvictor(128L * 1024 * 1024),
            StandaloneDatabaseProvider(appContext),
        )
    }.getOrNull()
    private fun okHttpFactory(withBandwidthMeter: Boolean, client: OkHttpClient = okHttpClient) =
        // 注意：Factory 没有 (Call.Factory, TransferListener) 双参构造，
        // 码率表要走 setTransferListener（1.11.1 实测 AAR 核对过）
        OkHttpDataSource.Factory(client)
            // 运营商 CDN 常按 UA 拦请求：ExoPlayer 的默认 UA 会被当成未知客户端，
            // 分片下不来就报 Source error；mpv 能播就是它用的另一个 UA。
            // 这里改成常见手机浏览器 UA，并把超时放宽（这路源有时很慢）。
            .setUserAgent(USER_AGENT)
            .apply { if (withBandwidthMeter) setTransferListener(bandwidthMeter) }
    private val cacheDataSourceFactory: CacheDataSource.Factory? = segmentCache?.let { cache ->
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(okHttpFactory(withBandwidthMeter = true))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
    // 预取写入走同一缓存、但不计入码率表：预取速度算进带宽估计会让
    // ABR 误判网速虚高、选过高码率反而卡顿。
    private val prefetchCacheFactory: CacheDataSource.Factory? = segmentCache?.let { cache ->
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(okHttpFactory(withBandwidthMeter = false, client = prefetchHttpClient))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
    private val dataSourceFactory = DefaultDataSource.Factory(
        context,
        // 只让媒体分片进缓存，播放列表（.m3u8/无后缀）永远走网络：
        // 直播列表被缓存会读到旧列表、直播边缘不刷新，是大忌。
        // 无后缀分片同样绕过缓存（分不清是列表还是分片），退回单连接。
        if (cacheDataSourceFactory != null) {
            SegmentCacheRoutingFactory(
                cacheDataSourceFactory,
                okHttpFactory(withBandwidthMeter = true),
            )
        } else {
            okHttpFactory(withBandwidthMeter = true)
        },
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
    /** 当前播放地址（预取目标）；换台/停播即换/清，旧台预取立刻作废。 */
    @Volatile private var currentUrl: String? = null
    /** 播放已出画面（STATE_READY）才启动预取：首帧前不抢带宽。
     *  主线程监听器写、预取协程读，故 Volatile。 */
    @Volatile private var playbackReady = false
    @Volatile private var playbackBuffering = false
    private var prefetchJob: Job? = null
    /** 死台看门狗：load 后 7 秒没 READY 就报错（走既有 ERROR 路径），
     *  不让 ExoPlayer 在死源上无限 BUFFERING。 */
    private var stallJob: Job? = null
    /** 预取并发封顶 2 条连接（总池 6 条，播放留 4 条）。 */
    private val prefetchSemaphore = Semaphore(2)
    /** 在跑的 CacheWriter：换台/停播时逐个 cancel，阻塞下载立刻停，
     *  不等协程取消（阻塞 IO 不响应协程取消）。 */
    private val activeWriters = ConcurrentHashMap.newKeySet<CacheWriter>()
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

        override fun onPlaybackStateChanged(playbackState: Int) {
            playbackBuffering = playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_READY) {
                stallJob?.cancel()
                // 首帧已出：这时才开预取，不跟起播抢带宽。
                playbackReady = true
                currentUrl?.let { startPrefetch(it) }
            } else if (playbackState == Player.STATE_ENDED ||
                playbackState == Player.STATE_IDLE
            ) {
                playbackReady = false
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            stallJob?.cancel()
            // 播放失败：停预取，把连接和带宽全让给用户手动换台；
            // 不自动重试、不自动换线路（用户定），错误照常上报。
            playbackReady = false
            stopPrefetch()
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
        // 换台先停旧台预取（writer 立刻 cancel），新台首帧出后再开。
        stopPrefetch()
        playbackReady = false
        playbackBuffering = false
        currentUrl = url
        // 永远正常速度（2026-12-15 删倍速看门狗）：load 时显式写回 1.0，
        // 防旧版本/异常路径留下的 0.92 粘住。上一台的分辨率也清掉，
        // 免得死台靠残留尺寸被误判出画面。
        lastVideoSize = null
        // 冻最后一帧：TextureView + keepContentOnPlayerReset 已在
        // createView 定死，换台保留上一台最后一帧、首帧就绪切换。
        stallJob?.cancel()
        stallJob = scope.launch {
            delay(7_000)
            if (currentUrl == url && !playbackReady) {
                onError?.invoke("Media3 换台超时：7 秒不出画面（死台）")
            }
        }
        runCatching {
            player.setPlaybackParameters(PlaybackParameters(1.0f, 1.0f))
            player.setMediaItem(buildMediaItem(url))
            player.prepare()
            player.play()
        }.onFailure { e ->
            stallJob?.cancel()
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
        // 暂停期间死台看门狗必须停：否则 7 秒到点报错、自动切引擎
        // 把用户暂停的台又播起来。继续播放走控制器 doPlay 重载，
        // load 会重起看门狗。
        stallJob?.cancel()
        runCatching { player.pause() }
    }

    /** 切离 Media3：停播并清掉缓冲与媒体项（64MB 缓冲不常驻，2GB 电视
     *  双引擎合计不能超内存）；实例保留，下次 load 重新 prepare 即可。
     *  画面层 keepContentOnPlayerReset 保留最后一帧，不黑屏闪烁。 */
    override fun suspendForSwitch() {
        stallJob?.cancel()
        stopPrefetch()
        playbackReady = false
        currentUrl = null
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
        stallJob?.cancel()
        stopPrefetch()
        runCatching { player.removeListener(listener) }
        runCatching { player.release() }
        // 缓存最后释放：SimpleCache 同目录只能一个实例，不释放下次
        // 建引擎会建缓存失败退回纯网络（能播但没预取）。
        runCatching { segmentCache?.release() }
        // 引擎丢弃后协程也一并取消，不留后台任务（连换 90 次也不涨）。
        scope.cancel()
    }

    // ---------- HLS 分片预取（2 连接，写共用缓存） ----------
    // 只做锦上添花：任何一步失败都静默放弃、退回播放器自己的单连接
    // 拉流；不改播放列表、不碰播放器状态、不自动重试播放。
    // 带一次性令牌的分片地址不预取（预取可能把令牌用掉、真播时失效）：
    // 查询串含 token/auth/sign/expires 等字样就跳过该分片。
    private fun startPrefetch(url: String) {
        if (segmentCache == null || prefetchCacheFactory == null) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (prefetchJob?.isActive == true && currentUrl == url) return
        stopPrefetch()
        prefetchJob = scope.launch(Dispatchers.IO) { prefetchLoop(url) }
    }

    private fun stopPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
        activeWriters.forEach { runCatching { it.cancel() } }
        activeWriters.clear()
    }

    private suspend fun prefetchLoop(url: String) {
        var failures = 0
        while (kotlin.coroutines.coroutineContext.isActive &&
            currentUrl == url && playbackReady
        ) {
            // 播放正在缓冲（带宽吃紧）时暂停预取，不跟播放抢；
            // 缓冲恢复后下一轮自动继续。
            if (playbackBuffering) {
                delay(2_000)
                continue
            }
            val result = runCatching { prefetchOnce(url) }
            if (result.isFailure) {
                // 列表拉不到/解析不了：最多试 3 轮就停，播放不受影响。
                if (++failures >= 3) return
                delay(3_000)
                continue
            }
            failures = 0
            val (targetSecs, ended) = result.getOrThrow()
            if (ended) return // 点播列表预取一轮即可，不轮询
            delay((targetSecs * 500L).coerceIn(2_000L, 6_000L))
        }
    }

    /** 拉一次播放列表，把最新几个还没缓存的分片用 2 条连接下进缓存。
     *  返回 (目标分片时长秒, 是否点播结束列表)。 */
    private suspend fun prefetchOnce(url: String): Pair<Int, Boolean> {
        var playlistUrl = url
        var text = fetchPlaylist(playlistUrl)
        if (text.contains("#EXT-X-STREAM-INF")) {
            // 主列表：选码率最高的子列表预取（电视大屏 ABR 多半选高档；
            // 选错档只是预取没命中，播放照常走网络，不会播错）。
            val variant = parseVariant(text, playlistUrl)
                ?: error("no variant")
            playlistUrl = variant
            text = fetchPlaylist(playlistUrl)
        }
        if (!text.contains("#EXTM3U")) error("not hls")
        // 字节范围分片的缓存键与播放器请求不一致，预取命中不了，跳过。
        if (text.contains("#EXT-X-BYTERANGE")) return 6 to true
        val targetSecs = Regex("#EXT-X-TARGETDURATION:(\\d+)")
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 6
        val ended = text.contains("#EXT-X-ENDLIST")
        val segments = parseSegments(text, playlistUrl)
        if (segments.isEmpty()) error("no segments")
        // 直播：预取最新 6 个分片（约覆盖 20 秒缓冲前方）；
        // 点播：预取开头 8 个。已在缓存/正在被播放器下载的跳过。
        val wanted = (if (ended) segments.take(8) else segments.takeLast(6))
            .filter { isCacheableSegment(it) }
            .filterNot { hasOneTimeToken(it) }
            .filter { (segmentCache?.getCachedLength(it, 0, Long.MAX_VALUE) ?: 0L) == 0L }
        if (wanted.isEmpty()) return targetSecs to ended
        coroutineScope {
            wanted.map { seg ->
                async(Dispatchers.IO) {
                    prefetchSemaphore.withPermit {
                        if (currentUrl != url || !playbackReady) return@withPermit
                        val factory = prefetchCacheFactory ?: return@withPermit
                        val writer = CacheWriter(
                            factory.createDataSource(),
                            DataSpec(Uri.parse(seg)),
                            null,
                            null,
                        )
                        activeWriters += writer
                        try {
                            runCatching { writer.cache() }
                        } finally {
                            activeWriters -= writer
                        }
                    }
                }
            }.awaitAll()
        }
        return targetSecs to ended
    }

    private fun fetchPlaylist(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        prefetchHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("empty playlist")
            // 播放列表上限 2MB，防异常源把内存吃满。
            val bytes = body.byteStream().use { it.readNBytesCompat(2 * 1024 * 1024) }
            return String(bytes, Charsets.UTF_8)
        }
    }

    /** 主列表里选 BANDWIDTH 最高的子列表地址（相对地址按列表 URL 解析）。 */
    private fun parseVariant(text: String, baseUrl: String): String? {
        var best: Pair<Long, String>? = null
        var pendingBandwidth: Long? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingBandwidth = Regex("BANDWIDTH=(\\d+)")
                    .find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            } else if (line.isNotEmpty() && !line.startsWith("#") && pendingBandwidth != null) {
                val bw = pendingBandwidth ?: 0L
                if (best == null || bw > best!!.first) {
                    best = bw to resolveUrl(baseUrl, line)
                }
                pendingBandwidth = null
            }
        }
        return best?.second
    }

    /** 分片地址列表（含 #EXT-X-MAP 初始化分片），相对地址已解析为绝对。 */
    private fun parseSegments(text: String, baseUrl: String): List<String> {
        val out = mutableListOf<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MAP:") ->
                    Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                        ?.let { out += resolveUrl(baseUrl, it) }
                line.isNotEmpty() && !line.startsWith("#") ->
                    out += resolveUrl(baseUrl, line)
            }
        }
        return out.distinct()
    }

    private fun resolveUrl(baseUrl: String, ref: String): String =
        runCatching { java.net.URI(baseUrl).resolve(ref).toString() }
            .getOrDefault(ref)

    private fun hasOneTimeToken(url: String): Boolean {
        val q = url.substringAfter("?", "").lowercase()
        if (q.isEmpty()) return false
        return listOf("token", "auth", "sign", "expires", "key=")
            .any { it in q }
    }

    /** InputStream.readNBytes 是 API 33+，minSdk 23 不能用，手写限量读。 */
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (buf.size() < limit) {
            val n = read(chunk, 0, minOf(chunk.size, limit - buf.size()))
            if (n < 0) break
            buf.write(chunk, 0, n)
        }
        return buf.toByteArray()
    }

    override fun setOnError(onError: (String) -> Unit) {
        this.onError = onError
    }

    /** 分片才进缓存的路由数据源：按地址后缀分流，列表/密钥/无后缀
     *  一律直连网络（与改动前行为一致），媒体分片走共用缓存。 */
    private class SegmentCacheRoutingFactory(
        private val cacheFactory: CacheDataSource.Factory,
        private val networkFactory: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = object : DataSource {
            private var delegate: DataSource? = null
            private val listeners = mutableListOf<TransferListener>()
            override fun addTransferListener(transferListener: TransferListener) {
                listeners += transferListener
                delegate?.addTransferListener(transferListener)
            }
            override fun open(dataSpec: DataSpec): Long {
                val d = if (isCacheableSegment(dataSpec.uri.toString())) {
                    cacheFactory.createDataSource()
                } else {
                    networkFactory.createDataSource()
                }
                listeners.forEach { d.addTransferListener(it) }
                delegate = d
                return d.open(dataSpec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                delegate?.read(buffer, offset, length) ?: -1
            override fun getUri(): Uri? = delegate?.uri
            override fun getResponseHeaders(): Map<String, List<String>> =
                delegate?.responseHeaders ?: emptyMap()
            override fun close() {
                delegate?.close()
                delegate = null
            }
        }
    }

    companion object {
        /** 能进分片缓存的媒体后缀；列表/密钥/无后缀都不进。 */
        private val SEGMENT_SUFFIXES = listOf(
            ".ts", ".m4s", ".mp4", ".aac", ".mp3", ".webm", ".mkv",
            ".flv", ".mov", ".m4v", ".avi", ".opus", ".ogg", ".wav",
        )
        private fun isCacheableSegment(url: String): Boolean {
            val path = url.substringBefore("?").lowercase()
            return SEGMENT_SUFFIXES.any { path.endsWith(it) }
        }
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        private val KNOWN_SUFFIXES = listOf(
            ".m3u8", ".mp4", ".mpd", ".ts", ".flv", ".mkv",
            ".webm", ".mov", ".m4v", ".avi", ".mp3", ".aac",
        )
    }
}
