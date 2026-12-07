package com.iptv.tv.data

/** 频道：一个频道可有多个线路（手动切换，不自动换——用户已定不要自动换线路）。 */
data class Channel(
    val id: String,               // 频道唯一 id：优先 tvg-id，否则按“分组+名字”生成
    val number: Int,              // 频道号（按源文件顺序）
    val name: String,
    val group: String,            // 来自 TXT 的 #genre# 分组 / M3U 的 group-title
    val urls: List<String>,       // 多条线路；urls[0] 为默认线路
    val logo: String? = null,     // tvg-logo；没有则按名字在 logo 文件夹里找
    val tvgId: String? = null,    // 对节目单用的 id；没有则用名字匹配
    val catchupSource: String? = null, // M3U catchup-source：有时移才有回看入口
    val catchupDays: Int = 0,
)

/** 节目单里的一条节目。 */
data class Programme(
    val channelKey: String,       // 匹配用的键：tvgId 或频道名
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val desc: String = "",
) {
    val durationMillis: Long get() = endMillis - startMillis
    /** 正在播的按已播时间算进度；还没开始的是空的。 */
    fun progressAt(now: Long): Float =
        if (now <= startMillis) 0f
        else if (now >= endMillis) 1f
        else (now - startMillis).toFloat() / durationMillis.coerceAtLeast(1)
}

/** 一条直播源 / 节目单源（都在 App 里添加、列表里切换）。 */
data class SourceEntry(
    val id: String,
    val name: String,
    val url: String,              // http(s) 地址或本地文件路径
    val kind: SourceKind,
    val channelCount: Int = 0,
    val enabled: Boolean = true,
)

enum class SourceKind { PLAYLIST, EPG_XMLTV, EPG_API }

/** EPG 按频道接口的一条配置（用户自填，默认无）。
 *  模板含 {name} 与 {date}（yyyy-MM-dd），返回 {"epg_data":[{"title","start":"HH:mm","end":"HH:mm","desc"}]}。
 *  112114 接口已移除：用户侧被屏蔽，只用默认 XMLTV 源。 */
data class EpgApiSource(
    val id: String,
    val name: String,
    val urlTemplate: String,      // 含 {name} 与 {date}（yyyy-MM-dd）
)

enum class Engine { MEDIA3, MPV }

enum class AspectMode(val label: String) {
    ORIGINAL("原始"),
    FILL_16_9("16:9"),
    RATIO_4_3("4:3"),
    FILL("铺满"),
    STRETCH("拉伸"),
}

/**
 * 画面增强设置（画质增强面板，mpv 专属；Media3 忽略）。
 * 值全部用字符串存 DataStore，改动即生效、自动保存。
 * 超分类别 LIGHT=真人、MEDIUM=动漫、EXTREME=怀旧（2026-12-08 #222 改名）；
 * 超分实际是 RAVU Lite + KrigBilateral（FSRCNNX 链已停用）。
 * 去色带/降噪 OFF/WEAK/MEDIUM/STRONG；Anime4K OFF/A/B/C；色彩预设见 COLOR_PRESETS。
 */
data class PictureSettings(
    val aiUpscale: Boolean = true,
    val upscaleLevel: String = "MEDIUM",
    val deband: String = "MEDIUM",
    /** 去色带实际生效的 4 个参数，格式 "it/th/range/grain"（2026-12-08 #222：超分组各自带一套，手动点弱/中/强用 DEBAND_PARAMS；面板按 threshold 匹配显示）。 */
    val debandParams: String = "4/48/16/16",
    val sharpness: String = "0.8",
    val denoise: String = "MEDIUM",
    val sigmoid: Boolean = true,
    val anime4k: String = "OFF",
    val colorPreset: String = "ORIGINAL",
    val memc: Boolean = false,
) {
    companion object {
        /** mpv 均衡器：亮度/对比度/饱和度/伽马。 */
        val COLOR_PRESETS: Map<String, List<Int>> = mapOf(
            "ORIGINAL" to listOf(0, 0, 0, 0),
            "NATURAL" to listOf(0, 4, 6, 2),
            "VIVID" to listOf(0, 8, 14, 0),
            "CLEAR" to listOf(0, 8, 4, -3),
            "CINEMA" to listOf(0, 5, -5, 5),
            "EYE" to listOf(0, -5, -10, 4),
            "ANIME" to listOf(0, 6, 16, 2),
            "SPORT" to listOf(0, 9, 10, -2),
        )
        val COLOR_PRESET_LABELS: List<Pair<String, String>> = listOf(
            "ORIGINAL" to "原始", "NATURAL" to "自然", "VIVID" to "艳丽", "CLEAR" to "清晰",
            "CINEMA" to "影院", "EYE" to "护眼", "ANIME" to "动漫", "SPORT" to "运动",
        )
        /** 去色带：迭代次数/阈值/范围/颗粒（2026-12-08 #222 手动点选默认值）。 */
        val DEBAND_PARAMS: Map<String, List<Int>> = mapOf(
            "WEAK" to listOf(2, 40, 16, 16),
            "MEDIUM" to listOf(4, 48, 16, 16),
            "STRONG" to listOf(4, 64, 16, 12),
        )
        /** 超分类别预设：选分组自动用它自带的去色带 + 锐度（2026-12-08 #222，用户定）。 */
        val UPSCALE_GROUP_PRESETS: Map<String, Pair<List<Int>, String>> = mapOf(
            "LIGHT" to (listOf(4, 52, 16, 14) to "0.85"),   // 真人
            "MEDIUM" to (listOf(4, 45, 16, 16) to "1.0"),   // 动漫
            "EXTREME" to (listOf(4, 58, 16, 12) to "0.75"), // 怀旧
        )
        /** 锐度选项：面板显示的就是 mpv 真实 unsharp 数值，不再暗地换算（2026-12-08 #222）。 */
        val SHARPNESS_OPTIONS: List<String> = listOf("0.5", "0.8", "1.2", "1.5")

        /** 把 "it/th/range/grain" 解析成 4 个数，解析失败返回 null。 */
        fun parseDebandParams(s: String): List<Int>? {
            val parts = s.split("/").mapNotNull { it.toIntOrNull() }
            return if (parts.size == 4) parts else null
        }

        /** 按 threshold 找最接近的去色带档位（52→中，45→中，58→强）。 */
        fun matchDebandKey(threshold: Int): String {
            val dist = mapOf(
                "WEAK" to kotlin.math.abs(threshold - 40),
                "MEDIUM" to kotlin.math.abs(threshold - 48),
                "STRONG" to kotlin.math.abs(threshold - 64),
            )
            return dist.minByOrNull { it.value }?.key ?: "MEDIUM"
        }

        /** 锐度找最接近的选项（0.85→0.8，1.0→0.8 或 1.2 取其一，0.75→0.8）。 */
        fun closestSharpnessOption(value: String): String {
            val v = value.toFloatOrNull() ?: return "0.8"
            return SHARPNESS_OPTIONS.minByOrNull { kotlin.math.abs(it.toFloat() - v) } ?: "0.8"
        }
    }
}

/** 预约：到点提醒，点一下切过去看。 */
data class Reservation(
    val channelId: String,
    val channelName: String,
    val title: String,
    val startMillis: Long,
)
