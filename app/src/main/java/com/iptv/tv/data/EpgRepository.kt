package com.iptv.tv.data

import android.content.Context
import android.util.Xml
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * 节目单（EPG）：
 * 1) XMLTV 文件源：evorit t.xml.gz（1410 个频道，2026-12-04 核实：有湖南卫视等 7 个湖南频道，
 *    没有湖南都市）、kuke31 等。支持 .gz。默认只用 kuke31 全量源。
 * 2) 112114 按频道接口已移除：用户侧被屏蔽。节目单只走 XMLTV（下载一次存盘，解析结果也存盘）。
 * 3) 名字对数字 id 映射：有些节目单源用数字 id 做频道（如用户那份源里湖南卫视=39），
 *    在 EPG 设置里按名字填 id 才能对上节目单；默认只预置这一条已知映射。
 *
 * 教训（2026-12-01）：下载必须加超时、下载后先核对大小/频道数再下结论，
 * 不要拿过期文件（Meroser 2025-03、GitHub pp.xml 镜像 2025-11-26）当节目单发给用户。
 */
class EpgRepository(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS) // 15 秒连不上就放弃，别让一次更新拖几分钟
        .readTimeout(30, TimeUnit.SECONDS) // 读超时按字节间隙算，30 秒没数据就断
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

    /** 只下载，不解析：下载一次存盘，下次打开直接读本地，不用重复下载。 */
    fun downloadXmltv(url: String): ByteArray {
        val fetchUrl = accelerateGithub(url)
        val req = Request.Builder().url(fetchUrl).header("User-Agent", "IPTV-TV/1.0").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("EPG 下载失败：HTTP ${resp.code}")
            val body = resp.body ?: error("EPG 内容为空")
            val bytes = body.bytes()
            return bytes
        }
    }

    /** 下载并解析一个 XMLTV 文件（.xml 或 .xml.gz），返回频道键 -> 节目列表。 */
    fun loadXmltv(url: String): Result<Map<String, List<Programme>>> = runCatching {
        val bytes = downloadXmltv(url)
        saveXmltvFile(bytes)
        parseXmltvBytes(bytes, null)
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    private fun openXmltv(bytes: ByteArray): InputStream =
        if (isGzip(bytes)) GZIPInputStream(ByteArrayInputStream(bytes)) else ByteArrayInputStream(bytes)

    fun parseXmltvBytes(
        bytes: ByteArray,
        keepDates: Set<String>? = null,
        priorityOnly: Boolean = false,
    ): Map<String, List<Programme>> =
        openXmltv(bytes).use { parseXmltv(it, keepDates, priorityOnly) }

    /** 优先频道（2026-12-15 用户定）：央视/卫视/湖南地区/NewTV 先出节目单，其余后台补。 */
    fun isPriorityEpgChannel(channelId: String, displayName: String? = null): Boolean {
        val text = (channelId + " " + (displayName ?: "")).uppercase()
        return "CCTV" in text || "央视" in text || "卫视" in text ||
            "湖南" in text || "NEWTV" in text
    }

    // ---------- 本地缓存（filesDir/epg/） ----------

    private val epgDir: File get() = File(context.filesDir, "epg").apply { mkdirs() }
    private fun xmltvFile(): File = File(epgDir, "all.xml.gz")
    private fun parsedCacheFile(): File = File(epgDir, "cache.json")
    private fun parsedBinFile(): File = File(epgDir, "cache.bin")

    fun hasXmltvFile(): Boolean = xmltvFile().exists()
    fun hasParsedCache(): Boolean = parsedBinFile().exists() || parsedCacheFile().exists()

    /** 下载的原始文件存盘：下次打开直接读本地解析，不用重新下载。 */
    fun saveXmltvFile(bytes: ByteArray) {
        runCatching { xmltvFile().writeBytes(bytes) }
    }

    /** 从已下载的本地文件解析（不联网）。keepDates 为空 = 全量 7 天；否则只留这些日期。
     * 按内容判断是否 gzip，不看文件名（存盘时文件名固定是 all.xml.gz，内容可能是纯 XML）。 */
    fun parseSavedXmltv(keepDates: Set<String>?): Map<String, List<Programme>> =
        parseXmltvBytes(xmltvFile().readBytes(), keepDates)

    /** 解析结果存盘：下次打开直接读解析好的数据，不用重新下载也不用重新解析。 */
    fun saveParsedCache(map: Map<String, List<Programme>>, dates: Set<String>, updated: Long) {
        runCatching {
            val root = JSONObject()
            root.put("updated", updated)
            val datesArr = JSONArray()
            dates.forEach { datesArr.put(it) }
            root.put("dates", datesArr)
            val namesObj = JSONObject()
            channelDisplayNames.forEach { (k, v) -> namesObj.put(k, v) }
            root.put("names", namesObj)
            val channelsObj = JSONObject()
            for ((key, list) in map) {
                val arr = JSONArray()
                for (p in list) {
                    val o = JSONObject()
                    o.put("t", p.title)
                    o.put("s", p.startMillis)
                    o.put("e", p.endMillis)
                    o.put("d", p.desc)
                    arr.put(o)
                }
                channelsObj.put(key, arr)
            }
            root.put("channels", channelsObj)
            parsedCacheFile().writeText(root.toString())
        }
        // 二进制快速缓存（2026-12-15 启动优化）：JSON 全量解析
        // 13 万条节目在弱电视上要几秒；二进制顺序读快一个量级，
        // 启动优先读它，JSON 留作兜底/兼容。
        runCatching {
            DataOutputStream(BufferedOutputStream(FileOutputStream(parsedBinFile()))).use { out ->
                out.writeInt(0x45504731) // "EPG1"
                out.writeLong(updated)
                out.writeInt(dates.size); dates.forEach { out.writeUTF(it) }
                out.writeInt(channelDisplayNames.size)
                channelDisplayNames.forEach { (k, v) -> out.writeUTF(k); out.writeUTF(v) }
                out.writeInt(map.size)
                for ((key, list) in map) {
                    out.writeUTF(key); out.writeInt(list.size)
                    for (p in list) {
                        out.writeUTF(p.title); out.writeLong(p.startMillis)
                        out.writeLong(p.endMillis); out.writeUTF(p.desc)
                    }
                }
            }
        }
    }

    private fun loadParsedBinCache(
        onPriority: ((ParsedCache) -> Unit)? = null,
    ): ParsedCache? {
        val file = parsedBinFile()
        if (!file.exists()) return null
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (inp.readInt() != 0x45504731) return@runCatching null
                val updated = inp.readLong()
                val dates = mutableSetOf<String>()
                repeat(inp.readInt()) { dates += inp.readUTF() }
                val names = mutableMapOf<String, String>()
                repeat(inp.readInt()) { names[inp.readUTF()] = inp.readUTF() }
                channelDisplayNames = names
                val idToName = names.entries.associate { (n, i) -> i to n }
                val map = mutableMapOf<String, List<Programme>>()
                var priorityPublished = 0
                repeat(inp.readInt()) {
                    val key = inp.readUTF()
                    val list = mutableListOf<Programme>()
                    repeat(inp.readInt()) {
                        val title = inp.readUTF(); val s = inp.readLong()
                        val e = inp.readLong(); val d = inp.readUTF()
                        if (s > 0 && e > s) list += Programme(key, title, s, e, d)
                    }
                    if (list.isNotEmpty()) {
                        map[key] = list
                        // 优先频道攒够一批就先发给界面，其余继续后台读。
                        if (onPriority != null && isPriorityEpgChannel(key, idToName[key])) {
                            priorityPublished++
                            if (priorityPublished % 20 == 0) {
                                onPriority(ParsedCache(HashMap(map), dates, updated))
                            }
                        }
                    }
                }
                ParsedCache(map, dates, updated)
            }
        }.getOrNull()
    }

    /** 读盘里的解析缓存：map = 频道键 -> 节目列表，dates = 缓存里包含的日期。 */
    data class ParsedCache(val map: Map<String, List<Programme>>, val dates: Set<String>, val updated: Long)

    fun loadParsedCache(onPriority: ((ParsedCache) -> Unit)? = null): ParsedCache? {
        loadParsedBinCache(onPriority)?.let { return it }
        val file = parsedCacheFile()
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val updated = root.optLong("updated", 0L)
            val dates = mutableSetOf<String>()
            val datesArr = root.optJSONArray("dates")
            if (datesArr != null) for (i in 0 until datesArr.length()) dates += datesArr.optString(i)
            val names = mutableMapOf<String, String>()
            val namesObj = root.optJSONObject("names")
            if (namesObj != null) {
                val keys = namesObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    names[k] = namesObj.optString(k)
                }
            }
            channelDisplayNames = names
            val map = mutableMapOf<String, List<Programme>>()
            val channelsObj = root.optJSONObject("channels") ?: return@runCatching null
            val keys = channelsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val arr = channelsObj.optJSONArray(key) ?: continue
                val list = mutableListOf<Programme>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val s = o.optLong("s", 0L)
                    val e = o.optLong("e", 0L)
                    if (s > 0 && e > s) list += Programme(key, o.optString("t"), s, e, o.optString("d"))
                }
                if (list.isNotEmpty()) map[key] = list
            }
            ParsedCache(map, dates, updated)
        }.getOrNull()
    }

    /** 清盘缓存：换源、清缓存时调，下次打开重新下载解析。 */
    fun clearDiskCache() {
        runCatching { xmltvFile().delete() }
        runCatching { parsedCacheFile().delete() }
        runCatching { parsedBinFile().delete() }
    }

    /** XMLTV：<programme channel="id" start="20261204000000 +0800" stop="..."><title>..</title>；
     * 顺手读 <channel id="39"><display-name>湖南卫视</display-name>，自动建名字->数字 id 表。
     * keepDates 为空 = 全量解析；否则只留 start 落在这些日期（yyyy-MM-dd）里的节目，
     * 频道定义照常全读。启动先解析 3 天秒出节目单，剩下 4 天后台再补。 */
    fun parseXmltv(
        stream: InputStream,
        keepDates: Set<String>? = null,
        priorityOnly: Boolean = false,
    ): Map<String, List<Programme>> {
        val out = mutableMapOf<String, MutableList<Programme>>()
        val names = mutableMapOf<String, String>()
        val idToName = mutableMapOf<String, String>()
        val parser: XmlPullParser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(stream, "UTF-8")
        }
        var event = parser.eventType
        var channel: String? = null
        var start = 0L
        var end = 0L
        var dateKey: String? = null
        var title = ""
        var desc = ""
        var curTag: String? = null
        var defChannelId: String? = null
        var defDisplayName = ""
        var skipProgramme = false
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
                        // 优先趟：非优先频道直接跳过时间解析和存储，先把
                        // 央视/卫视/湖南/NewTV 节目单发出去，其余后台全量补。
                        val display = idToName[channel]
                        skipProgramme = priorityOnly &&
                            !isPriorityEpgChannel(channel ?: "", display)
                        if (skipProgramme) {
                            start = 0; end = 0; dateKey = null
                        } else {
                            val rawStart = parser.getAttributeValue(null, "start")
                            start = parseXmltvTime(rawStart)
                            end = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                            dateKey = xmltvDateKey(rawStart)
                        }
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
                    if (parser.name == "programme" && !skipProgramme && channel != null && start > 0 && end > start &&
                        (keepDates == null || dateKey in keepDates)
                    ) {
                        out.getOrPut(channel!!) { mutableListOf() }.add(
                            Programme(channel!!, title.trim(), start, end, desc.trim())
                        )
                    }
                    if (parser.name == "channel" && defChannelId != null && defDisplayName.isNotBlank()) {
                        names[defDisplayName.trim()] = defChannelId!!
                        idToName[defChannelId!!] = defDisplayName.trim()
                    }
                    curTag = null
                }
            }
            event = parser.next()
        }
        channelDisplayNames = names
        return out
    }

    /** "20261204070000" 里前 8 位就是日期，直接拼成 yyyy-MM-dd，不用格式化。 */
    private fun xmltvDateKey(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.trim().take(8)
        if (digits.length < 8 || !digits.all { it.isDigit() }) return null
        return "${digits.substring(0, 4)}-${digits.substring(4, 6)}-${digits.substring(6, 8)}"
    }

    /** 手动解析 "20261204070000 +0800"：直接算数字，不 new SimpleDateFormat。
     * 原来每条节目 start/stop 各 new 一次，13 万条就是 26 万次实例化，手机上 15–60 秒；
     * 现在一行算术搞定，零分配。Asia/Shanghai 固定 UTC+8、无夏令时，直接减 8 小时。 */
    private fun parseXmltvTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0
        val digits = raw.trim().take(14)
        if (digits.length < 14 || !digits.all { it.isDigit() }) return 0
        val y = digits.substring(0, 4).toInt()
        val mo = digits.substring(4, 6).toInt()
        val d = digits.substring(6, 8).toInt()
        val h = digits.substring(8, 10).toInt()
        val mi = digits.substring(10, 12).toInt()
        val s = digits.substring(12, 14).toInt()
        if (mo !in 1..12 || d !in 1..31 || h > 23 || mi > 59 || s > 59) return 0
        val days = daysFromCivil(y, mo, d)
        return days * 86_400_000L + (h * 3_600_000L + mi * 60_000L + s * 1_000L) - 8 * 3_600_000L
    }

    /** Howard Hinnant days-from-civil：公历年月日 -> epoch 天数（1970-01-01 = 0）。 */
    private fun daysFromCivil(y: Int, m: Int, d: Int): Long {
        val yy = if (m <= 2) y - 1 else y
        val era = if (yy >= 0) yy / 400 else (yy - 399) / 400
        val yoe = yy - era * 400 // [0, 399]
        val mp = (m + 9) % 12 // [0, 11]
        val doy = (153 * mp + 2) / 5 + d - 1 // [0, 365]
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy // [0, 146096]
        return era * 146097L + doe - 719468L
    }
}
