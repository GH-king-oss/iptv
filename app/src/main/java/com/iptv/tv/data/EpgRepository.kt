package com.iptv.tv.data

import android.content.Context
import android.util.Xml
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * 节目单（EPG）：
 * 1) XMLTV 文件源：evorit t.xml.gz（1410 个频道，2026-12-04 核实：有湖南卫视等 7 个湖南频道，
 *    没有湖南都市）、112114 pp.xml（频道 id 用中文名）、kuke31 等。支持 .gz。
 * 2) 按频道接口：https://epg.112114.xyz/?ch={name}&date={date}，2026-11-30 / 12-01 /
 *    2026-12-04 三次实测可用；湖南都市只有“精彩节目”占位时段，湖南卫视等是真节目名。
 *    erw.cc 同格式返回空，不要用。
 * 3) 名字对数字 id 映射：有些节目单源用数字 id 做频道（如用户那份源里湖南卫视=39），
 *    在 EPG 设置里按名字填 id 才能对上节目单；默认只预置这一条已知映射。
 *
 * 教训（2026-12-01）：下载必须加超时、下载后先核对大小/频道数再下结论，
 * 不要拿过期文件（Meroser 2025-03、GitHub pp.xml 镜像 2025-11-26）当节目单发给用户。
 */
class EpgRepository(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS) // 手机网下连节目单服务器常要 15 秒以上，GitHub 直连更慢
        .readTimeout(60, TimeUnit.SECONDS) // 当年一条 curl 挂起 4 分钟的教训：必须有上限
        .build()

    /** GitHub 原始文件在国内直连很慢，自动走 gh-proxy 国内加速；已经是加速地址的不动。 */
    fun accelerateGithub(url: String): String {
        if (url.contains("gh-proxy.com") || url.contains("ghproxy") || url.contains("cdn.jsdelivr.net")) return url
        return when {
            url.startsWith("https://raw.githubusercontent.com/") -> "https://gh-proxy.com/$url"
            url.startsWith("http://raw.githubusercontent.com/") -> "https://gh-proxy.com/$url"
            url.startsWith("https://github.com/") && url.contains("/raw/") -> "https://gh-proxy.com/$url"
            else -> url
        }
    }

    /** 内存缓存：频道键 -> 日期(yyyy-MM-dd) -> 节目列表。 */
    private val cache = mutableMapOf<String, MutableMap<String, List<Programme>>>()

    /** 名字 -> 节目单源里的频道 id（用户在 EPG 设置里维护，已停用，留着当兜底）。 */
    var idMap: Map<String, String> = mapOf("湖南卫视" to "39")
        private set

    fun setIdMap(map: Map<String, String>) {
        idMap = map
    }

    /** 节目单文件里的频道名 -> 数字 id：解析 <channel><display-name> 自动建表，不用手填。 */
    var channelDisplayNames: Map<String, String> = emptyMap()
        private set

    /** 频道在节目单里的键：先查节目单文件自动建的频道名表，再查手动映射，再用 tvgId，没有则用名字。 */
    fun epgKeyFor(channel: Channel): String =
        channelDisplayNames[channel.name] ?: idMap[channel.name] ?: channel.tvgId ?: channel.name

    // ---------- XMLTV 文件 ----------

    /** 下载并解析一个 XMLTV 文件（.xml 或 .xml.gz），返回频道键 -> 节目列表。 */
    fun loadXmltv(url: String): Result<Map<String, List<Programme>>> = runCatching {
        val fetchUrl = accelerateGithub(url)
        val req = Request.Builder().url(fetchUrl).header("User-Agent", "IPTV-TV/1.0").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("EPG 下载失败：HTTP ${resp.code}")
            val body = resp.body?.bytes() ?: error("EPG 内容为空")
            val stream: InputStream =
                if (url.endsWith(".gz") || isGzip(body)) GZIPInputStream(ByteArrayInputStream(body))
                else ByteArrayInputStream(body)
            parseXmltv(stream)
        }
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    /** XMLTV：<programme channel="id" start="20261204000000 +0800" stop="..."><title>..</title>；
     * 顺手读 <channel id="39"><display-name>湖南卫视</display-name>，自动建名字->数字 id 表。 */
    fun parseXmltv(stream: InputStream): Map<String, List<Programme>> {
        val out = mutableMapOf<String, MutableList<Programme>>()
        val names = mutableMapOf<String, String>()
        val parser: XmlPullParser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(stream, "UTF-8")
        }
        var event = parser.eventType
        var channel: String? = null
        var start = 0L
        var end = 0L
        var title = ""
        var desc = ""
        var curTag: String? = null
        var defChannelId: String? = null
        var defDisplayName = ""
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "channel" -> {
                        defChannelId = parser.getAttributeValue(null, "id")
                        defDisplayName = ""
                        curTag = null
                    }
                    "programme" -> {
                        channel = parser.getAttributeValue(null, "channel")
                        start = parseXmltvTime(parser.getAttributeValue(null, "start"))
                        end = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                        title = ""; desc = ""
                    }
                    "title", "desc", "display-name" -> curTag = parser.name
                    else -> curTag = null
                }
                XmlPullParser.TEXT -> when (curTag) {
                    "title" -> title += parser.text
                    "desc" -> desc += parser.text
                    "display-name" -> defDisplayName += parser.text
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "programme" && channel != null && start > 0 && end > start) {
                        out.getOrPut(channel!!) { mutableListOf() }.add(
                            Programme(channel!!, title.trim(), start, end, desc.trim())
                        )
                    }
                    if (parser.name == "channel" && defChannelId != null && defDisplayName.isNotBlank()) {
                        names[defDisplayName.trim()] = defChannelId!!
                    }
                    curTag = null
                }
            }
            event = parser.next()
        }
        channelDisplayNames = names
        return out
    }

    private fun parseXmltvTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0
        // "20261204070000 +0800" 或 "20261204070000"
        val digits = raw.trim().take(14)
        return try {
            val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            }
            sdf.parse(digits)?.time ?: 0
        } catch (_: Exception) {
            0
        }
    }

    // ---------- 按频道接口（112114） ----------

    /** 查某频道某天的节目单。date 形如 2026-12-04。 */
    fun loadChannelDay(
        api: EpgApiSource,
        channelName: String,
        date: String,
    ): Result<List<Programme>> = runCatching {
        val url = api.urlTemplate
            .replace("{name}", java.net.URLEncoder.encode(channelName, "UTF-8"))
            .replace("{date}", date)
        val req = Request.Builder().url(url).header("User-Agent", "IPTV-TV/1.0").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("节目单接口失败：HTTP ${resp.code}")
            val json = JSONObject(resp.body?.string() ?: "")
            val arr = json.optJSONArray("epg_data") ?: return@runCatching emptyList()
            val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
                val p = date.split("-")
                set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt(), 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val dayStart = cal.timeInMillis
            val list = mutableListOf<Programme>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val title = o.optString("title").ifEmpty { "精彩节目" }
                val desc = o.optString("desc")
                val s = parseHhMm(o.optString("start"), dayStart)
                var e = parseHhMm(o.optString("end"), dayStart)
                if (e <= s) e += 24 * 60 * 60 * 1000 // 跨午夜（如 22:00–23:59 正常，00:30 这种顺延）
                if (s > 0 && e > s) list += Programme(channelName, title, s, e, desc)
            }
            cache.getOrPut(channelName) { mutableMapOf() }[date] = list
            list
        }
    }

    private fun parseHhMm(hhmm: String, dayStart: Long): Long {
        val p = hhmm.split(":")
        if (p.size != 2) return 0
        val h = p[0].toIntOrNull() ?: return 0
        val m = p[1].toIntOrNull() ?: return 0
        return dayStart + (h * 60L + m) * 60_000L
    }

    fun cached(channelName: String, date: String): List<Programme>? = cache[channelName]?.get(date)
}
