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
    val aiUpscale: Boolean = false,
    val upscaleLevel: String = "LIGHT",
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

/** 单只 AutoEq 滤波器：type=LS 低架 / HS 高架 / PK 峰值，freq Hz，gain dB，Q。 */
data class EqFilter(val type: String, val freq: Int, val gain: Double, val q: Double)

/** AutoEq 耳机预设：preamp（负增益，防 EQ 提升削波）+ 10 只滤波器。 */
data class HeadphonePreset(val preampDb: Double, val filters: List<EqFilter>)

/**
 * 音效设置（音效面板，mpv 专属；Media3 忽略）。
 * 值全部用字符串/布尔存 DataStore，改动即生效、自动保存。
 * 环绕档位 OFF=关、LOW=低、MEDIUM=中、HIGH=高；与音乐厅互斥（面板里保证不同时开）。
 * 预设 ORIGINAL=原声（平直）、CINEMA=影院、BASS=低音、CLEAR=清澈；
 * AKG/Sony/AirPods 是 AutoEq 十段实测曲线（见 HEADPHONE_PRESETS）。
 */
data class AudioSettings(
    val surroundLevel: String = "OFF",
    val concertHall: Boolean = false,
    val vocalBoost: Boolean = false,
    val volumeLeveling: Boolean = false,
    val preset: String = "ORIGINAL",
) {
    companion object {
        /** 环绕档位（面板第二行四个小开关的顺序）。 */
        val SURROUND_LEVELS: List<Pair<String, String>> = listOf(
            "OFF" to "关", "LOW" to "低", "MEDIUM" to "中", "HIGH" to "高",
        )
        /** 通用预设（面板第一行顺序：影院 / 原声 / 低音 / 清澈）。 */
        val GENERIC_PRESET_LABELS: List<Pair<String, String>> = listOf(
            "CINEMA" to "影院", "ORIGINAL" to "原声", "BASS" to "低音", "CLEAR" to "清澈",
        )
        val HEADPHONE_PRESET_LABELS: List<Pair<String, String>> = listOf(
            "AKG_K240" to "AKG K240 MKII", "SONY_XM5" to "Sony XM5", "AIRPODS_PRO" to "AirPods Pro",
        )
        /** 通用预设 10 段增益（频点 31/62/125/250/500/1k/2k/4k/8k/16k Hz）。 */
        val GENERIC_BAND_FREQS: List<Int> = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        val GENERIC_PRESET_GAINS: Map<String, List<Double>> = mapOf(
            "ORIGINAL" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            "CINEMA" to listOf(3.0, 3.0, 2.0, 0.0, 0.0, 0.0, 0.0, 1.0, 2.0, 2.0),
            "BASS" to listOf(5.0, 4.0, 3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            "CLEAR" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 2.0, 3.0, 2.0, 0.0),
        )
        /** 环绕后环声道增益：低/中/高（前声道保持原音量，只调后环）。 */
        val SURROUND_REAR_GAIN: Map<String, Double> = mapOf(
            "LOW" to 0.35, "MEDIUM" to 0.6, "HIGH" to 0.9,
        )
        /**
         * AutoEq 耳机预设（2026-12-09 核实，oratory1990 实测，Harman over-ear 2018 目标；
         * AirPods Pro 2 是 crinacle 实测，最新有 AutoEq 曲线的 AirPods Pro 型号）。
         * 滤波器按 AutoEq 原顺序（低架在前），不要重排。
         */
        val HEADPHONE_PRESETS: Map<String, HeadphonePreset> = mapOf(
            "AKG_K240" to HeadphonePreset(
                preampDb = -6.2,
                filters = listOf(
                    EqFilter("LS", 105, 6.2, 0.70),
                    EqFilter("PK", 180, -4.0, 0.56),
                    EqFilter("PK", 4180, 5.6, 3.17),
                    EqFilter("PK", 1605, 4.7, 3.06),
                    EqFilter("PK", 56, 1.5, 1.88),
                    EqFilter("HS", 10000, 1.2, 0.70),
                    EqFilter("PK", 2807, -2.7, 3.81),
                    EqFilter("PK", 6678, -2.4, 6.00),
                    EqFilter("PK", 3488, 2.5, 6.00),
                    EqFilter("PK", 558, 1.5, 6.00),
                ),
            ),
            "SONY_XM5" to HeadphonePreset(
                preampDb = -6.2,
                filters = listOf(
                    EqFilter("LS", 105, -3.2, 0.70),
                    EqFilter("PK", 2448, 6.9, 2.46),
                    EqFilter("PK", 173, -5.6, 0.96),
                    EqFilter("PK", 3028, -5.4, 2.03),
                    EqFilter("PK", 1327, 3.3, 0.58),
                    EqFilter("HS", 10000, 4.9, 0.70),
                    EqFilter("PK", 6100, -2.3, 5.81),
                    EqFilter("PK", 875, -1.2, 4.07),
                    EqFilter("PK", 1200, 1.0, 3.28),
                    EqFilter("PK", 63, 0.4, 2.13),
                ),
            ),
            "AIRPODS_PRO" to HeadphonePreset(
                preampDb = -3.0,
                filters = listOf(
                    EqFilter("LS", 105, 0.4, 0.70),
                    EqFilter("PK", 428, -2.6, 0.73),
                    EqFilter("PK", 3442, 2.1, 0.66),
                    EqFilter("PK", 9534, 2.8, 3.14),
                    EqFilter("PK", 76, 1.8, 1.34),
                    EqFilter("HS", 10000, -1.9, 0.70),
                    EqFilter("PK", 6065, 2.6, 1.35),
                    EqFilter("PK", 6487, -5.9, 5.95),
                    EqFilter("PK", 1149, 1.0, 4.85),
                    EqFilter("PK", 3243, -1.6, 4.39),
                ),
            ),
        )

        /**
         * 把音效设置拼成一条 mpv af 音频滤镜链。
         * 顺序：音量（preamp）→ 均衡器（预设）→ 人声增强 → 环绕上混或音乐厅混响
         * → 音量均衡 → 限幅器。关掉的环节直接跳过；全关且预设原声时返回 ""（af 清空）。
         *
         * 均衡器不用 FFmpeg 8.1 的 anequalizer：它在 8.1 里只有 params 一个选项，
         * 格式是 "c0 f=1000 w=200 g=3"（空格分隔、无宽窄类型），而且全部滤波器
         * 都是带通峰值设计，没有低架/高架——AutoEq 的 LS/HS 没法忠实表达。
         * 改用单段 biquad 滤波器直连：LS→lowshelf、HS→highshelf、PK→equalizer，
         * 频点/增益/Q 与 AutoEq 原值一一对应（2026-12-09 在 FFmpeg 8.1.2 上
         * 实测整条链能建起来、音量变化与预设一致：AKG 在 1kHz -6.1dB，
         * 低音预设在 60Hz +6.5dB）。
         * 环绕用 pan 立体声→5.1（LFE 必须写 0*c0，裸 0 会被 pan 拒掉）；
         * 音量均衡用 dynaudnorm（直播不用 loudnorm，会抽风）。
         */
        fun buildAfChain(s: AudioSettings): String {
            val stages = mutableListOf<String>()
            val hp = HEADPHONE_PRESETS[s.preset]
            val gains = GENERIC_PRESET_GAINS[s.preset]
            // 1. preamp：耳机预设自带负增益，先降音量，防 EQ 提升削波。
            val preamp = hp?.preampDb ?: 0.0
            if (preamp != 0.0) stages += "volume=${preamp}dB"
            // 2. 均衡器：耳机预设 10 只 AutoEq 滤波器；通用预设 10 个固定频点峰值；
            //    原声（全 0）跳过。增益为 0 的滤波器也跳过。
            if (hp != null) {
                for (f in hp.filters) {
                    if (f.gain == 0.0) continue
                    stages += when (f.type) {
                        "LS" -> "lowshelf=f=${f.freq}:width_type=q:width=${f.q}:g=${f.gain}"
                        "HS" -> "highshelf=f=${f.freq}:width_type=q:width=${f.q}:g=${f.gain}"
                        else -> "equalizer=f=${f.freq}:width_type=q:width=${f.q}:g=${f.gain}"
                    }
                }
            } else if (gains != null) {
                for ((i, g) in gains.withIndex()) {
                    if (g == 0.0) continue
                    stages += "equalizer=f=${GENERIC_BAND_FREQS[i]}:width_type=q:width=1:g=$g"
                }
            }
            // 3. 人声增强：2k/4k 各 +3dB，Q=1，对白更清晰。
            if (s.vocalBoost) {
                stages += "equalizer=f=2000:width_type=q:width=1:g=3"
                stages += "equalizer=f=4000:width_type=q:width=1:g=3"
            }
            // 4. 环绕上混（pan 立体声→5.1，后环声道按档位给增益）或音乐厅混响
            //    （aecho，中等混响）；二者互斥，环绕优先，音乐厅只在环绕关时才进链。
            val rear = SURROUND_REAR_GAIN[s.surroundLevel]
            if (rear != null) {
                stages += "pan=5.1|FL=c0|FR=c1|FC=0.5*c0+0.5*c1|LFE=0*c0|BL=${rear}*c0|BR=${rear}*c1"
            } else if (s.concertHall) {
                stages += "aecho=0.8:0.7:60|120|240:0.4|0.3|0.2"
            }
            // 5. 音量均衡：动态归一化，大小声自动拉平。
            if (s.volumeLeveling) stages += "dynaudnorm"
            // 6. 限幅器兜底：EQ 提升 + 多效果叠加也不爆音；只限峰，不自动抬音量。
            if (stages.isNotEmpty()) stages += "alimiter=limit=0.95:level=false"
            return stages.joinToString(",")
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
