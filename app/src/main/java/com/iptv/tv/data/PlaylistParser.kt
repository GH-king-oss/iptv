package com.iptv.tv.data

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * 直播源解析：TXT（#genre# 分组）与 M3U。
 * TXT 格式示例：
 *   央视频道,#genre#
 *   CCTV-1,http://xxx/xxx.m3u8
 * M3U 格式示例：
 *   #EXTINF:-1 tvg-id="cctv1" tvg-logo="http://x/logo.png"
 *     group-title="央视" catchup-source="http://x/?start=${start}&end=${end}",
 *   CCTV-1
 *   http://xxx/xxx.m3u8
 * 同名频道的多条 URL 会合并成一个频道的多线路（手动切换）。
 */
object PlaylistParser {

    fun parse(input: InputStream, sourceName: String): List<Channel> {
        // 大小上限：坏源/误填大文件不能把内存读爆（正常直播源远小于此）。
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        val sb = StringBuilder()
        val buf = CharArray(64 * 1024)
        while (true) {
            val n = reader.read(buf)
            if (n < 0) break
            sb.append(buf, 0, n)
            if (sb.length > 20 * 1024 * 1024) error("直播源文件过大")
        }
        val text = sb.toString()
        return if (text.trimStart().startsWith("#EXTM3U")) parseM3u(text) else parseTxt(text)
    }

    fun parseTxt(text: String): List<Channel> {
        val merged = linkedMapOf<String, MutableList<String>>()
        val meta = mutableMapOf<String, Channel>()
        var group = "全部"
        var number = 0
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.contains("#genre#")) {
                group = line.substringBefore(",").trim().ifEmpty { "全部" }
                continue
            }
            val parts = line.split(",", limit = 2)
            if (parts.size < 2) continue
            val name = parts[0].trim()
            val url = parts[1].trim()
            if (name.isEmpty() || url.isEmpty()) continue
            val key = "$group\u0001$name"
            if (key !in merged) {
                number += 1
                meta[key] = Channel(
                    id = key, number = number, name = name, group = group ?: "",
                    urls = emptyList(),
                )
                merged[key] = mutableListOf()
            }
            merged[key]!!.add(url)
        }
        return meta.values.map { it.copy(urls = merged[it.id]!!.distinct()) }
    }

    fun parseM3u(text: String): List<Channel> {
        val merged = linkedMapOf<String, Channel>()
        val urls = linkedMapOf<String, MutableList<String>>()
        var number = 0
        var pending: Triple<String, String?, String?>? = null // name, logo, group
        var pendingTvgId: String? = null
        var pendingCatchup: String? = null
        var pendingCatchupDays = 0
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF")) {
                val name = line.substringAfterLast(",").trim()
                pending = Triple(
                    name,
                    attr(line, "tvg-logo"),
                    attr(line, "group-title") ?: "全部",
                )
                pendingTvgId = attr(line, "tvg-id")
                pendingCatchup = attr(line, "catchup-source")
                pendingCatchupDays = attr(line, "catchup-days")?.toIntOrNull() ?: 0
                continue
            }
            if (line.startsWith("#")) continue
            val (name, logo, group) = pending ?: continue
            pending = null
            if (name.isEmpty()) continue
            val key = pendingTvgId?.let { "id:$it" } ?: "$group\u0001$name"
            if (key !in merged) {
                number += 1
                merged[key] = Channel(
                    id = key, number = number, name = name, group = group ?: "",
                    urls = emptyList(), logo = logo, tvgId = pendingTvgId,
                    catchupSource = pendingCatchup, catchupDays = pendingCatchupDays,
                )
                urls[key] = mutableListOf()
            }
            urls[key]!!.add(line)
        }
        return merged.values.map { it.copy(urls = urls[it.id]!!.distinct()) }
    }

    private fun attr(line: String, key: String): String? {
        // 匹配 key="..."（值里可含空格）
        val m = Regex("""$key="([^"]*)"""").find(line) ?: return null
        return m.groupValues[1].ifEmpty { null }
    }
}
