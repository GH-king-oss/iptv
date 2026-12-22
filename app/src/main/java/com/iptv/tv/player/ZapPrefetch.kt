package com.iptv.tv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 换台秒播预取 + 本地代理直喂（2026-12-22）。
 *
 * 设计（简单可靠优先）：
 * - 单连接预取：所有预取下载经一把 Mutex 串行，同一时刻最多一条
 *   预取连接，绝不跟正在播的流抢带宽；焦点停留 250ms 才预取，
 *   菜单快速滚动不触发；相邻频道在出画面 1.2 秒后依次预取。
 * - 预取内容：HLS 先拉清单（主列表选最高码率子列表），再拉
 *   “裁剪后首片”的头部（上限 384KB）驻留内存；直连流拉头部。
 *   清单 + 头部一起缓存（最多 6 个频道、头部总量上限 2.5MB）。
 * - 命中直喂：换台命中缓存时不把原始地址给引擎，而是给一个
 *   127.0.0.1 本地代理地址。代理首份清单只给最后 3 个分片
 *   （序号正确），mpv 请求的首片正是预取过的那片：头部字节
 *   立刻发出，剩余部分用 Range 请求续拉（源站不支持 Range 就
 *   整片重拉后跳过头部字节，正确性不依赖源站支持 Range）。
 *   后续清单刷新代理回源拉新清单（序号不回退、最多给 8 片），
 *   分片经代理透传并复用预取的 OkHttp 连接池（TLS 会话复用，
 *   这就是连接预热的实际收益；mpv 自己的网络栈只受益于 DNS 缓存）。
 * - 任何一步失败都静默放弃：预取失败不缓存、代理起不来返回 null，
 *   控制器退回原始地址直连；代理播放报错时控制器 invalidate
 *   本条缓存并切 Media3 用原始地址，绝不因预取播坏。
 * - 带一次性令牌的地址（查询串含 token/auth/sign/expires 等）
 *   不预取：预取可能把令牌用掉、真播时失效。只做 DNS 预热。
 * - 单例常驻（App 生命周期）：ViewModel 发焦点/相邻/冷启动提示，
 *   PlayerController 换台时查命中，不需要 MainActivity 接线；
 *   线程全是守护线程，缓存有上限与 TTL，不泄漏增长。
 */
object ZapPrefetch {

    private const val HEAD_CAP_BYTES = 384 * 1024
    private const val MAX_ENTRIES = 6
    private const val MAX_HEAD_TOTAL_BYTES = 2_500_000
    private const val HLS_TTL_MS = 50_000L
    private const val DIRECT_TTL_MS = 30_000L
    private const val FOCUS_DWELL_MS = 250L
    private const val NEIGHBOR_DELAY_MS = 4_000L
    private const val WINDOW_SEGMENTS = 7
    private const val PLAYLIST_CAP_BYTES = 512 * 1024
    private const val MAX_SEGMENTS = 6_000
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private val MEDIA_SUFFIXES = listOf(
        ".ts", ".flv", ".mp4", ".mkv", ".webm", ".mov", ".m4v", ".aac", ".mp3",
    )

    // ---------- 数据 ----------
    private data class Seg(val url: String, val preTags: List<String>)
    private data class Playlist(
        val variantUrl: String,
        val headerTags: List<String>,
        val mediaSequence: Long,
        val segments: List<Seg>,
        val ended: Boolean,
    )
    /** playlist=null 表示直连流（headUrl 就是频道地址本身）。 */
    private data class Entry(
        val url: String,
        val fetchedAtMs: Long,
        val playlist: Playlist?,
        val headUrl: String,
        val head: ByteArray,
        val headTotalBytes: Long,
        val contentType: String?,
        val masterUrl: String? = null,
        val variants: List<Pair<Long, String>> = emptyList(),
    )
    private class Session(
        val id: String,
        val entryUrl: String,
        val snapshot: Playlist?,
        val minSeq: Long,
        val createdAtMs: Long,
        @Volatile var variantUrl: String? = null,
        val masterUrl: String? = null,
        val variants: List<Pair<Long, String>> = emptyList(),
    ) {
        @Volatile var cachedBody: String? = null
        @Volatile var cachedAtMs: Long = 0L
        val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)
        val upgraded = java.util.concurrent.atomic.AtomicBoolean(false)
        val servedCount = AtomicInteger(0)
        private val segIds = HashMap<String, Int>()
        private val segUrls = HashMap<Int, String>()
        private var nextSegId = 0
        @Synchronized fun segIdFor(url: String): Int =
            segIds.getOrPut(url) { nextSegId++.also { segUrls[it] = url } }
        @Synchronized fun segUrl(id: Int): String? = segUrls[id]
    }
    private data class HeadResult(
        val bytes: ByteArray,
        val totalBytes: Long,
        val contentType: String?,
        val rangeSupported: Boolean,
        val finiteLength: Boolean,
    )

    // ---------- 网络 ----------
    // 预取与代理共用一个连接池：预取拉清单/头部暖好的 TCP/TLS 连接，
    // 代理续拉分片剩余部分时直接复用，省一轮握手。
    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 6
            maxRequestsPerHost = 6
        })
        .retryOnConnectionFailure(true)
        .build()
    /** 预取专用：整调用 8 秒封顶，死源不长期占单连接预取位。 */
    private val prefetchClient = baseClient.newBuilder()
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadMutex = Mutex()
    private val cache = LinkedHashMap<String, Entry>()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val sessionSeq = AtomicLong(0)
    private val activeCall = AtomicReference<Call?>(null)
    @Volatile private var activePrefetchUrl: String? = null
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var neighborUrls: List<String> = emptyList()
    @Volatile private var focusJob: Job? = null
    @Volatile private var neighborJob: Job? = null
    @Volatile private var nowJob: Job? = null
    @Volatile private var menuOpen: Boolean = false

    /** 菜单打开时后台预取让路：相邻预取暂停，关菜单后由出画面/换台再触发。 */
    fun setMenuOpen(open: Boolean) {
        menuOpen = open
        if (open) neighborJob?.cancel()
    }

    // ---------- 对外提示入口（ViewModel 调） ----------

    /** 冷启动第一台：频道列表一解析出首播台就立刻预取，
     *  与引擎创建/surface 等待并行；控制器 play 时若还在下，
     *  最多等 350ms 命中代理，否则原始地址直连不等。 */
    fun prefetchNow(url: String?) {
        if (url.isNullOrBlank()) return
        nowJob?.cancel()
        nowJob = scope.launch { prefetch(url) }
    }

    /** 菜单焦点停留：250ms 防抖，快速滚动不触发、不抢带宽；
     *  停稳后预取焦点台（清单+首片头部），按 OK 时命中直喂。 */
    fun hintFocus(url: String?) {
        focusJob?.cancel()
        if (url.isNullOrBlank()) return
        focusJob = scope.launch {
            delay(FOCUS_DWELL_MS)
            // 焦点预取优先于相邻预取：取消相邻任务并掐断其连接，
            // 单连接立刻让给焦点台。
            neighborJob?.cancel()
            if (activePrefetchUrl != url) activeCall.get()?.cancel()
            prefetch(url)
        }
    }

    /** 相邻频道（上一台/下一台）登记 + DNS 预热；
     *  真正下载等出画面后 prefetchNeighbors 触发，首帧前不抢带宽。 */
    fun setNeighbors(urls: List<String>) {
        neighborUrls = urls.filter { it.isNotBlank() }.distinct()
        warmHosts(neighborUrls)
    }

    /** 出画面后由控制器调：1.2 秒后依次（单连接）预取相邻台，
     *  上下键换台时命中。换台会 cancelPrefetchExcept 掐断未完成项。 */
    fun prefetchNeighbors() {
        if (menuOpen) return
        neighborJob?.cancel()
        val targets = neighborUrls
        if (targets.isEmpty()) return
        neighborJob = scope.launch {
            delay(NEIGHBOR_DELAY_MS)
            for (url in targets) { if (menuOpen) break; prefetch(url) }
        }
    }

    /** 开始播某台时掐断其它预取：单连接与带宽全让给播放本身
     *  （代理续拉走连接池复用，不受影响）。 */
    fun cancelPrefetchExcept(url: String?) {
        focusJob?.cancel()
        neighborJob?.cancel()
        if (activePrefetchUrl != url) {
            nowJob?.cancel()
            activeCall.get()?.cancel()
        }
    }

    fun isInFlight(url: String): Boolean = url in inFlight

    /** 播放已开始时掐断这一台还在下的预取（等命中超时/直连）：
     *  单连接全让给播放，不跟同台播放抢带宽。只掐当前在下的
     *  那条连接，排队中的预取任务由 cancelPrefetchExcept 管。 */
    fun cancelInFlight(url: String) {
        if (activePrefetchUrl == url) activeCall.get()?.cancel()
    }

    /** 等在飞预取完成（控制器换台时用，上限由调用方给）：
     *  命中新鲜缓存返回 true；预取先结束/超时返回 false 走直连。 */
    suspend fun awaitReady(url: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (freshEntry(url) != null) return true
            if (!isInFlight(url)) return freshEntry(url) != null
            delay(25)
        }
        return freshEntry(url) != null
    }

    /** 命中缓存则返回本地代理地址，否则 null（调用方直连原始地址）。 */
    fun proxyUrlFor(url: String): String? {
        val entry = freshEntry(url) ?: return null
        val port = ensureServer() ?: return null
        val id = sessionSeq.incrementAndGet().toString(36)
        val playlist = entry.playlist
        val minSeq = if (playlist == null || playlist.ended) {
            playlist?.mediaSequence ?: 0L
        } else {
            playlist.mediaSequence + maxOf(0, playlist.segments.size - WINDOW_SEGMENTS)
        }
        val session = Session(id, url, playlist, minSeq, System.currentTimeMillis(),
            variantUrl = playlist?.variantUrl, masterUrl = entry.masterUrl,
            variants = entry.variants)
        sessions[id] = session
        // 会话封顶 4 个，旧会话（已换走的台）淘汰。
        if (sessions.size > 4) {
            sessions.values.sortedBy { it.createdAtMs }
                .take(sessions.size - 4)
                .forEach { if (it.id != id) sessions.remove(it.id) }
        }
        return if (playlist != null) {
            "http://127.0.0.1:$port/pl/$id.m3u8"
        } else {
            "http://127.0.0.1:$port/stream/$id${suffixOf(url).ifEmpty { ".ts" }}"
        }
    }

    /** 代理播放失败时作废缓存：回退引擎用原始地址，不再命中坏条目。 */
    fun invalidate(url: String) {
        synchronized(cache) { cache.remove(url) }
    }

    /** 连接预热（弱形式）：只做 DNS 解析暖系统缓存；
     *  真正的 TCP/TLS 预热靠预取本身进连接池（见类注释）。 */
    fun warmHosts(urls: List<String>) {
        for (url in urls) {
            val host = runCatching { URI(url).host }.getOrNull() ?: continue
            scope.launch { runCatching { InetAddress.getAllByName(host) } }
        }
    }

    // ---------- 预取实现（单连接串行） ----------

    private suspend fun prefetch(url: String) {
        if (!isEligible(url)) {
            warmHosts(listOf(url))
            return
        }
        // 刚预取过（10 秒内）不重复下头部；清单刷新靠代理回源。
        freshEntry(url)?.let {
            if (System.currentTimeMillis() - it.fetchedAtMs < 10_000L) return
        }
        downloadMutex.withLock {
            // 排队期间别的任务已预取好同一台：不重复下载。
            freshEntry(url)?.let {
                if (System.currentTimeMillis() - it.fetchedAtMs < 10_000L) return
            }
            activePrefetchUrl = url
            inFlight += url
            try {
                val entry = runCatching { fetchEntry(url) }.getOrNull()
                if (entry != null) putCache(entry)
            } finally {
                inFlight -= url
                if (activePrefetchUrl == url) activePrefetchUrl = null
            }
        }
    }

    private fun isEligible(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("127.0.0.1")) return false
        val q = url.substringAfter("?", "").lowercase()
        if (q.isEmpty()) return true
        return listOf("token", "auth", "sign", "expires", "key=", "hmac", "session")
            .none { it in q }
    }

    private fun fetchEntry(url: String): Entry? {
        val suffix = suffixOf(url)
        if (suffix in MEDIA_SUFFIXES) {
            // 直连流：Range 拉头部。直播 chunked 且不支持 Range 时
            // 头部与续拉字节不连续，代理直喂会花屏——直接放弃预取。
            val head = fetchHead(url) ?: return null
            if (!head.rangeSupported && !head.finiteLength) return null
            if (head.bytes.isEmpty()) return null
            return Entry(url, System.currentTimeMillis(), null, url,
                head.bytes, head.totalBytes, head.contentType)
        }
        // .m3u8 / 无后缀：先拉一遍看是不是清单。
        val first = fetchFirst(url) ?: return null
        if (first.playlistText == null) {
            // 无后缀直连流：头部已在手，但没发 Range 无法证明续拉
            // 连续性；有限长度（点播）才可代理，直播放弃。
            val head = first.head ?: return null
            if (!head.finiteLength || head.bytes.isEmpty()) return null
            return Entry(url, System.currentTimeMillis(), null, url,
                head.bytes, head.totalBytes, head.contentType)
        }
        var playlist = parsePlaylist(first.playlistText, url) ?: return null
        var masterUrl: String? = null
        var variants: List<Pair<Long, String>> = emptyList()
        if (first.isMaster) {
            variants = parseVariants(first.playlistText, url)
            val variant = pickStartVariant(variants) ?: return null
            masterUrl = url
            val variantText = fetchText(variant) ?: return null
            playlist = parsePlaylist(variantText, variant) ?: return null
        }
        // 分片数封顶（内存）：清单文本虽有 512KB 上限，解析成
        // Seg 对象后 6 条缓存可膨胀到十几 MB，低配电视不值当；
        // 超长点播清单放弃预取走直连（直播窗口远小于此数）。
        if (playlist.segments.size > MAX_SEGMENTS) return null
        // 首片 = 裁剪后清单的第一片（直播最后 3 片之首，点播第一片）。
        val headSeg = if (playlist.ended) playlist.segments.first()
            else playlist.segments[maxOf(0, playlist.segments.size - WINDOW_SEGMENTS)]
        // 首片带一次性令牌就不下头部（清单缓存本身仍有用，
        // 代理首份清单秒回、首片经代理透传复用连接池）。
        val head = if (isEligible(headSeg.url)) fetchHead(headSeg.url) else null
        return Entry(
            url, System.currentTimeMillis(), playlist, headSeg.url,
            head?.bytes ?: ByteArray(0), head?.totalBytes ?: 0L, head?.contentType,
            masterUrl, variants,
        )
    }

    private class FirstFetch(
        val playlistText: String?,
        val isMaster: Boolean,
        val head: HeadResult?,
    )

    /** 拉频道地址本身：是清单就读全文（上限 512KB），
     *  不是清单就把已读字节当直连流头部（上限 384KB）。 */
    private fun fetchFirst(url: String): FirstFetch? {
        val call = prefetchClient.newCall(request(url))
        activeCall.set(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val input = body.byteStream()
                val firstChunk = readUpTo(input, 8192)
                val headText = String(firstChunk, Charsets.UTF_8)
                    .trimStart('\uFEFF', ' ', '\r', '\n')
                val contentType = resp.header("Content-Type")
                val looksPlaylist = headText.startsWith("#EXTM3U") ||
                    contentType?.contains("mpegurl", ignoreCase = true) == true
                if (looksPlaylist) {
                    val rest = readUpTo(input, PLAYLIST_CAP_BYTES - firstChunk.size)
                    val text = String(firstChunk + rest, Charsets.UTF_8)
                    if (!text.contains("#EXTM3U")) return null
                    return FirstFetch(text, text.contains("#EXT-X-STREAM-INF"), null)
                }
                val rest = readUpTo(input, HEAD_CAP_BYTES - firstChunk.size)
                val bytes = firstChunk + rest
                val length = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                return FirstFetch(null, false, HeadResult(
                    bytes, if (length > 0) length else 0L, contentType,
                    rangeSupported = false, finiteLength = length > 0,
                ))
            }
        } catch (e: Exception) {
            return null
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    private fun fetchText(url: String): String? {
        val call = prefetchClient.newCall(request(url))
        activeCall.set(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val bytes = readUpTo(body.byteStream(), PLAYLIST_CAP_BYTES)
                return String(bytes, Charsets.UTF_8)
            }
        } catch (e: Exception) {
            return null
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    /** Range 拉头部（上限 384KB）：206 证明可续拉；
     *  200 则读满上限就断开（分片是不可变文件，续拉跳字节即可）。 */
    private fun fetchHead(url: String): HeadResult? {
        val req = request(url).newBuilder()
            .header("Range", "bytes=0-${HEAD_CAP_BYTES - 1}")
            .build()
        val call = prefetchClient.newCall(req)
        activeCall.set(call)
        try {
            call.execute().use { resp ->
                if (resp.code != 200 && resp.code != 206) return null
                val body = resp.body ?: return null
                val bytes = readUpTo(body.byteStream(), HEAD_CAP_BYTES)
                val total = resp.header("Content-Range")
                    ?.substringAfterLast("/")?.toLongOrNull()
                    ?: resp.header("Content-Length")?.toLongOrNull()?.takeIf { resp.code == 200 }
                    ?: 0L
                return HeadResult(
                    bytes, total, resp.header("Content-Type"),
                    rangeSupported = resp.code == 206,
                    finiteLength = total > 0,
                )
            }
        } catch (e: Exception) {
            return null
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    private fun request(url: String): Request = Request.Builder()
        .url(url)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "*/*")
        .build()

    private fun readUpTo(input: InputStream, limit: Int): ByteArray {
        if (limit <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(minOf(limit, 65536))
        val buf = ByteArray(16384)
        while (out.size() < limit) {
            val n = input.read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // ---------- 清单解析 / 重写 ----------

    private fun parsePlaylist(text: String, baseUrl: String): Playlist? {
        // 变量替换/字节范围/非 AES-128 加密：代理重写语义复杂，
        // 直接放弃预取走原始地址（正确性优先）。
        if (text.contains("{\$") || text.contains("#EXT-X-BYTERANGE") ||
            text.contains("#EXT-X-CONTENT-STEERING") || text.contains("#EXT-X-DEFINE")
        ) return null
        val header = mutableListOf<String>()
        val segments = mutableListOf<Seg>()
        var pendingTags = mutableListOf<String>()
        var mediaSequence = 0L
        var ended = false
        var seenSegment = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line == "#EXTM3U" -> Unit
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    mediaSequence = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-ENDLIST") -> ended = true
                line.startsWith("#EXTINF") || line.startsWith("#EXT-X-DISCONTINUITY") ||
                    line.startsWith("#EXT-X-PROGRAM-DATE-TIME") -> pendingTags += line
                line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-MAP:") -> {
                    if (line.startsWith("#EXT-X-KEY:") &&
                        !line.contains("METHOD=NONE") && !line.contains("METHOD=AES-128")
                    ) return null
                    val abs = absolutizeUriTag(line, baseUrl) ?: return null
                    if (seenSegment || pendingTags.isNotEmpty()) pendingTags += abs
                    else header += abs
                }
                line.startsWith("#EXT-X-VERSION") ||
                    line.startsWith("#EXT-X-TARGETDURATION") ||
                    line.startsWith("#EXT-X-PLAYLIST-TYPE") ||
                    line.startsWith("#EXT-X-ALLOW-CACHE") ||
                    line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") ||
                    line.startsWith("#EXT-X-MEDIA:") -> {
                    if (!seenSegment) {
                        header += if (line.contains("URI=\"")) {
                            absolutizeUriTag(line, baseUrl) ?: return null
                        } else line
                    }
                }
                line.startsWith("#") -> Unit // 其余标签丢弃（START 等不影响起播）
                else -> {
                    seenSegment = true
                    segments += Seg(resolveUrl(baseUrl, line), pendingTags.toList())
                    pendingTags = mutableListOf()
                }
            }
        }
        if (segments.isEmpty()) return null
        if (header.none { it.startsWith("#EXT-X-TARGETDURATION") }) {
            header += "#EXT-X-TARGETDURATION:6"
        }
        return Playlist(baseUrl, header, mediaSequence, segments, ended)
    }

    /** 主列表全部档位（按码率升序）。起播选中低档（下三分位），
     *  不锁最高码率：缓冲垫厚、出画面后不卡；刷新时再 ABR 升档。 */
    private fun parseVariants(text: String, baseUrl: String): List<Pair<Long, String>> {
        val out = mutableListOf<Pair<Long, String>>()
        var pendingBandwidth: Long? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingBandwidth = Regex("BANDWIDTH=(\\d+)")
                    .find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            } else if (line.isNotEmpty() && !line.startsWith("#") && pendingBandwidth != null) {
                out += (pendingBandwidth ?: 0L) to resolveUrl(baseUrl, line)
                pendingBandwidth = null
            }
        }
        return out.sortedBy { it.first }
    }

    private fun pickStartVariant(variants: List<Pair<Long, String>>): String? {
        if (variants.isEmpty()) return null
        return variants[(variants.size - 1) / 3].second
    }

    private fun renderPlaylist(
        session: Session,
        port: Int,
        playlist: Playlist,
        segments: List<Seg>,
        firstSeq: Long,
    ): String = buildString {
        append("#EXTM3U\n")
        for (tag in playlist.headerTags) append(tag).append('\n')
        append("#EXT-X-MEDIA-SEQUENCE:").append(firstSeq).append('\n')
        for (seg in segments) {
            for (tag in seg.preTags) append(tag).append('\n')
            append("http://127.0.0.1:").append(port)
                .append("/s/").append(session.id).append('/')
                .append(session.segIdFor(seg.url))
                .append(suffixOf(seg.url).ifEmpty { ".ts" })
                .append('\n')
        }
        if (playlist.ended) append("#EXT-X-ENDLIST\n")
    }

    private fun absolutizeUriTag(line: String, baseUrl: String): String? {
        val match = Regex("URI=\"([^\"]+)\"").find(line) ?: return line
        val abs = resolveUrl(baseUrl, match.groupValues[1])
        return line.replace(match.value, "URI=\"$abs\"")
    }

    private fun resolveUrl(baseUrl: String, ref: String): String =
        runCatching { URI(baseUrl).resolve(ref).toString() }.getOrDefault(ref)

    private fun suffixOf(url: String): String {
        val path = url.substringBefore("?").substringAfterLast("/").lowercase()
        val dot = path.lastIndexOf('.')
        return if (dot >= 0) path.substring(dot) else ""
    }

    // ---------- 缓存 ----------

    private fun putCache(entry: Entry) {
        synchronized(cache) {
            cache.remove(entry.url)
            cache[entry.url] = entry
            while (cache.size > MAX_ENTRIES ||
                cache.values.sumOf { it.head.size } > MAX_HEAD_TOTAL_BYTES
            ) {
                val eldest = cache.keys.firstOrNull { it != entry.url } ?: break
                cache.remove(eldest)
            }
        }
    }

    private fun freshEntry(url: String): Entry? {
        synchronized(cache) {
            val entry = cache[url] ?: return null
            val ttl = if (entry.playlist != null) HLS_TTL_MS else DIRECT_TTL_MS
            if (System.currentTimeMillis() - entry.fetchedAtMs > ttl) {
                cache.remove(url)
                return null
            }
            return entry
        }
    }

    private fun anyEntry(url: String): Entry? = synchronized(cache) { cache[url] }

    // ---------- 本地代理 ----------

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var serverPort: Int = -1

    private fun ensureServer(): Int? {
        serverSocket?.let { if (!it.isClosed) return serverPort }
        synchronized(this) {
            serverSocket?.let { if (!it.isClosed) return serverPort }
            val socket = runCatching {
                ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            }.getOrNull() ?: return null
            serverSocket = socket
            serverPort = socket.localPort
            Thread {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    Thread { handleClient(client) }
                        .apply { isDaemon = true; name = "zap-proxy-client" }.start()
                }
            }.apply { isDaemon = true; name = "zap-proxy" }.start()
            return serverPort
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            runCatching {
                socket.soTimeout = 10_000
                val input = socket.getInputStream()
                val headerBytes = readHeader(input) ?: return
                val headerText = String(headerBytes, Charsets.ISO_8859_1)
                val requestLine = headerText.lineSequence().firstOrNull() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore("?")
                val rangeOffset = Regex("(?i)range:\\s*bytes=(\\d+)-")
                    .find(headerText)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val out = BufferedOutputStream(socket.getOutputStream(), 65536)
                when {
                    path.startsWith("/pl/") -> servePlaylist(out, path, method)
                    path.startsWith("/s/") -> serveSegment(out, path, method, rangeOffset)
                    path.startsWith("/stream/") -> serveDirect(out, path, method, rangeOffset)
                    else -> sendSimple(out, 404, "not found")
                }
                out.flush()
            }
        }
    }

    private fun readHeader(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(),
            '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size() < 16384) {
            val b = input.read()
            if (b < 0) return if (out.size() > 0) out.toByteArray() else null
            out.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else 0
            if (matched == 4) return out.toByteArray()
        }
        return out.toByteArray()
    }

    private fun servePlaylist(out: OutputStream, path: String, method: String) {
        val id = path.removePrefix("/pl/").substringBefore(".")
        val session = sessions[id] ?: run { sendSimple(out, 404, "no session"); return }
        val snapshot = session.snapshot ?: run { sendSimple(out, 404, "no playlist"); return }
        val count = session.servedCount.getAndIncrement()
        val body: String = if (count == 0 || snapshot.ended) {
            val segs = if (snapshot.ended) snapshot.segments
                else snapshot.segments.takeLast(WINDOW_SEGMENTS)
            val firstSeq = snapshot.mediaSequence + (snapshot.segments.size - segs.size)
            // 预拉下一份清单：首份发出后后台刷新缓存，mpv 下一轮直接拿新清单
            if (!snapshot.ended) refreshSessionAsync(session)
            renderPlaylist(session, serverPort, snapshot, segs, firstSeq)
        } else {
            // 清单刷新异步先回缓存：绝不堵 mpv 等回源（旧版同步回源最长堵5秒）
            val cached = session.cachedBody
            refreshSessionAsync(session)
            if (cached != null) cached else {
                val segs = snapshot.segments.takeLast(WINDOW_SEGMENTS)
                val firstSeq = snapshot.mediaSequence + (snapshot.segments.size - segs.size)
                renderPlaylist(session, serverPort, snapshot, segs, firstSeq)
            }
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        sendHeaders(out, 200, "application/vnd.apple.mpegurl", bytes.size.toLong(), null)
        if (method != "HEAD") out.write(bytes)
    }

    /** 后台刷新清单缓存 + 预拉下一份；起播2轮后尝试 ABR 升一档
     *  （序号必须与当前窗口重叠才升，防跳片/花屏）。 */
    private fun refreshSessionAsync(session: Session) {
        if (!session.refreshing.compareAndSet(false, true)) return
        scope.launch {
            try {
                val snapshot = session.snapshot ?: return@launch
                var targetUrl = session.variantUrl ?: snapshot.variantUrl
                var upgradedNow = false
                if (session.servedCount.get() >= 2 && !session.upgraded.get() &&
                    session.variants.size > 1) {
                    val idx = session.variants.indexOfFirst { it.second == targetUrl }
                    if (idx in 0 until session.variants.size - 1) {
                        targetUrl = session.variants[idx + 1].second
                        upgradedNow = true
                    }
                }
                val text = fetchTextProxy(targetUrl) ?: return@launch
                val fresh = parsePlaylist(text, targetUrl) ?: return@launch
                val withSeq = fresh.segments.mapIndexed { i, seg ->
                    (fresh.mediaSequence + i) to seg
                }.filter { it.first >= session.minSeq }
                if (withSeq.isEmpty()) return@launch
                // 升档校验：新档首序号不能跳过当前已播窗口末尾+2
                val curLast = snapshot.mediaSequence + snapshot.segments.size - 1
                if (upgradedNow && withSeq.first().first > curLast + 2) return@launch
                val window = withSeq.takeLast(8)
                session.cachedBody = renderPlaylist(
                    session, serverPort, fresh, window.map { it.second }, window.first().first)
                session.cachedAtMs = System.currentTimeMillis()
                if (upgradedNow) {
                    session.variantUrl = targetUrl
                    session.upgraded.set(true)
                }
                anyEntry(session.entryUrl)?.let { old ->
                    putCache(old.copy(playlist = fresh, fetchedAtMs = System.currentTimeMillis()))
                }
            } catch (e: Exception) {
                // 刷新失败静默：mpv 下一轮再试，不报错断播
            } finally {
                session.refreshing.set(false)
            }
        }
    }

    private fun serveSegment(out: OutputStream, path: String, method: String, offset: Long) {
        val rest = path.removePrefix("/s/")
        val session = sessions[rest.substringBefore("/")]
            ?: run { sendSimple(out, 404, "no session"); return }
        val segId = rest.substringAfter("/").substringBefore(".").toIntOrNull()
            ?: run { sendSimple(out, 404, "bad segment"); return }
        val segUrl = session.segUrl(segId)
            ?: run { sendSimple(out, 404, "no segment"); return }
        val entry = anyEntry(session.entryUrl)
        val head = if (entry != null && entry.headUrl == segUrl) entry.head else ByteArray(0)
        val headTotal = if (entry != null && entry.headUrl == segUrl) entry.headTotalBytes else 0L
        serveWithHead(out, method, segUrl, head, headTotal, offset,
            entry?.contentType ?: "video/mp2t")
    }

    private fun serveDirect(out: OutputStream, path: String, method: String, offset: Long) {
        val id = path.removePrefix("/stream/").substringBefore(".")
        val session = sessions[id] ?: run { sendSimple(out, 404, "no session"); return }
        val entry = anyEntry(session.entryUrl)
            ?: run { sendSimple(out, 404, "no entry"); return }
        serveWithHead(out, method, entry.url, entry.head, entry.headTotalBytes, offset,
            entry.contentType ?: "video/mp2t")
    }

    /**
     * 头部直喂 + 剩余续拉：头部字节先发（mpv 立刻能探测/解码），
     * 剩余部分 Range 续拉；源站回 200 就整片重拉跳过已发字节。
     * 先拿到源站响应再发响应头，保证 Content-Length 准确；
     * 头部本身不等待源站——响应头一发头部立刻跟上。
     */
    private fun serveWithHead(
        out: OutputStream,
        method: String,
        url: String,
        head: ByteArray,
        headTotal: Long,
        offset: Long,
        contentType: String,
    ) {
        val headPart: ByteArray = when {
            offset >= head.size -> ByteArray(0)
            offset <= 0L -> head
            else -> head.copyOfRange(offset.toInt(), head.size)
        }
        // Range 起点已越过文件尾：回 416，别发 end<start 的
        // Content-Range 让 mpv 把整条流判死。
        if (headTotal > 0L && offset >= headTotal) {
            sendSimple(out, 416, "range not satisfiable")
            return
        }
        val remainderStart = maxOf(offset, head.size.toLong())
        val needRemainder = head.isEmpty() || headTotal <= 0L || remainderStart < headTotal
        if (!needRemainder) {
            sendHeaders(out, if (offset > 0) 206 else 200, contentType,
                headPart.size.toLong(),
                if (offset > 0) "bytes $offset-${offset + headPart.size - 1}/$headTotal" else null)
            if (method != "HEAD") out.write(headPart)
            return
        }
        // 头部真并行（1.3-test）：头部在手时先发响应头+头部（chunked），
        // 不等源站 TTFB；续拉在头部喂食期间并行建连，头部吃完续字节已到。
        if (headPart.isNotEmpty() && method != "HEAD") {
            sendChunkedHeaders(out, if (offset > 0) 206 else 200, contentType)
            writeChunk(out, headPart, 0, headPart.size)
            out.flush()
            val reqB = request(url).newBuilder()
            if (remainderStart > 0) reqB.header("Range", "bytes=$remainderStart-")
            val c = baseClient.newCall(reqB.build())
            val r = runCatching { c.execute() }.getOrNull()
            if (r != null && (r.code == 200 || r.code == 206)) {
                r.use { resp ->
                    val b = resp.body
                    if (b != null) copySkippingChunked(
                        b.byteStream(), out, if (resp.code == 200) remainderStart else 0L)
                }
            } else {
                r?.close()
            }
            runCatching { out.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush() }
            return
        }
        val reqBuilder = request(url).newBuilder()
        if (remainderStart > 0) reqBuilder.header("Range", "bytes=$remainderStart-")
        val call = baseClient.newCall(reqBuilder.build())
        val resp = runCatching { call.execute() }.getOrNull()
        if (resp == null || (resp.code != 200 && resp.code != 206)) {
            resp?.close()
            if (headPart.isNotEmpty()) {
                // 源站续拉失败但头部在手：先把头部发出去，
                // mpv 至少能出首帧，之后断流走既有报错/回退。
                sendHeaders(out, 200, contentType, headPart.size.toLong(), null)
                if (method != "HEAD") out.write(headPart)
            } else {
                sendSimple(out, 502, "origin error")
            }
            return
        }
        resp.use {
            val originLength = it.header("Content-Length")?.toLongOrNull() ?: -1L
            val remainderLength = when {
                originLength < 0 -> -1L
                it.code == 206 -> originLength
                remainderStart > 0 -> (originLength - remainderStart).coerceAtLeast(0)
                else -> originLength
            }
            val totalLength = if (remainderLength >= 0) {
                headPart.size + remainderLength
            } else -1L
            val totalForRange = when {
                headTotal > 0 -> headTotal
                totalLength >= 0 -> offset + totalLength
                else -> 0L
            }
            sendHeaders(
                out, if (offset > 0) 206 else 200,
                it.header("Content-Type") ?: contentType, totalLength,
                if (offset > 0 && totalLength > 0) {
                    "bytes $offset-${offset + totalLength - 1}/${if (totalForRange > 0) totalForRange else "*"}"
                } else null,
            )
            if (method == "HEAD") return
            if (headPart.isNotEmpty()) {
                out.write(headPart)
                out.flush() // 头部立刻到 mpv，不等续拉字节
            }
            val body = it.body ?: return
            copySkipping(body.byteStream(), out,
                if (it.code == 200) remainderStart else 0L)
        }
    }

    /** 代理回源拉清单：走 baseClient（不占预取单连接位，
     *  这是正在播的流的正常刷新），短超时防卡住 mpv。 */
    private fun fetchTextProxy(url: String): String? {
        val client = baseClient.newBuilder()
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        return runCatching {
            client.newCall(request(url)).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                String(readUpTo(body.byteStream(), PLAYLIST_CAP_BYTES), Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private fun copySkipping(input: InputStream, out: OutputStream, skip: Long) {
        var remainingSkip = skip
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (remainingSkip >= n) {
                remainingSkip -= n
                continue
            }
            val start = remainingSkip.toInt()
            remainingSkip = 0
            out.write(buf, start, n - start)
            out.flush()
        }
    }

    private fun sendChunkedHeaders(out: OutputStream, code: Int, contentType: String) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code)
            .append(if (code == 206) " Partial Content" else " OK").append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Transfer-Encoding: chunked\r\n")
        sb.append("Accept-Ranges: bytes\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun writeChunk(out: OutputStream, buf: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        out.write((len.toString(16) + "\r\n").toByteArray(Charsets.ISO_8859_1))
        out.write(buf, off, len)
        out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
    }

    private fun copySkippingChunked(input: InputStream, out: OutputStream, skip: Long) {
        var remainingSkip = skip
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (remainingSkip >= n) { remainingSkip -= n; continue }
            val start = remainingSkip.toInt()
            remainingSkip = 0
            writeChunk(out, buf, start, n - start)
            out.flush()
        }
    }

    private fun sendHeaders(
        out: OutputStream,
        code: Int,
        contentType: String,
        contentLength: Long,
        contentRange: String?,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code)
            .append(if (code == 206) " Partial Content" else " OK").append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        if (contentLength >= 0) sb.append("Content-Length: ").append(contentLength).append("\r\n")
        if (contentRange != null) sb.append("Content-Range: ").append(contentRange).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun sendSimple(out: OutputStream, code: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code Error\r\nContent-Type: text/plain\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        runCatching {
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        }
    }
}
