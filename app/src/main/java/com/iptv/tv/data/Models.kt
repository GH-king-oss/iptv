package com.iptv.tv.data

import com.iptv.tv.audio.AudioChainBuilder
import com.iptv.tv.audio.AudioStreamKind
import com.iptv.tv.audio.AudioTier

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
 * 画质增强改为纯手动：初始值全部关（含 CAS 锐度 "0"），不按设备自动开任何
 * 滤镜；只有用户在面板里手动打开的才生效（一次性重置见 AppStore）。
 */
data class PictureSettings(
    // 纯手动初始值：全部关（与 AppStore 读时兜底同步，新装机、一次性重置与“恢复默认”一致）。
    val aiUpscale: Boolean = false,
    val upscaleLevel: String = "LIGHT",
    val deband: String = "OFF",
    /** 去色带实际生效的 4 个参数，格式 "it/th/range/grain"（2026-12-08 #222：超分组各自带一套，手动点弱/中/强用 DEBAND_PARAMS；面板按 threshold 匹配显示）。初始用真人那套 4/52/16/14（去色带关时不生效）。 */
    val debandParams: String = "4/52/16/14",
    val sharpness: String = "0",
    val denoise: String = "OFF",
    val sigmoid: Boolean = false,
    /** S 形强度 WEAK/MEDIUM/STRONG（2026-12-15 用户加）：斜率约
     *  2.5/4.2/6.5，中档即加档位前的现有效果，默认中。 */
    val sigmoidLevel: String = "MEDIUM",
    val anime4k: String = "OFF",
    /** Anime4K 模型大小 M/L/VL（2026-12-15 用户加）：与 A/B/C 模式正交，
     *  同一条链换 CNN 大小；每大一档计算量翻倍，L/VL 更吃 GPU。
     *  默认 M（与加开关前一致），旧备份无此字段时读时兜底 M。 */
    val anime4kModel: String = "M",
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
        /** 锐度选项：面板显示的就是 CAS Sharpness 数值，不再暗地换算（2026-12-08 #222；2026-12-12 起锐度走 CAS 着色器，不再是 unsharp；CAS 上限 1.0，选项最高就是 1.0）。
         *  纯手动后恢复 "0"（CAS 关，初始值），共四档：关/0.5/0.8/1.0；1.2/1.5 与 1.0 同效，不设更高档。 */
        val SHARPNESS_OPTIONS: List<String> = listOf("0", "0.5", "0.8", "1.0")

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

        /** 锐度找最接近的选项：解析失败或 ≤0 一律 "0"（CAS 关，绝不把 "0" 映射成 0.5）；
         *  正数只在 0.5/0.8/1.0 里找最近（0.85→0.8，0.75→0.8，>1→1.0）。 */
        fun closestSharpnessOption(value: String): String {
            val v = value.toFloatOrNull() ?: return "0"
            if (v.isNaN() || v <= 0f) return "0"
            if (v >= 1f) return "1.0"
            return SHARPNESS_OPTIONS.drop(1)
                .minByOrNull { kotlin.math.abs(it.toFloat() - v) } ?: "0"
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
 * 环绕档位 OFF=关、LOW=临境、MEDIUM=磅礴、HIGH=穹顶；音乐厅档位 OFF=关、LOW=小型室内、
 * MEDIUM=中型剧场、HIGH=大型大厅；二者互斥（面板里保证不同时开）。
 * 混响延迟 OFF=关、LOW=咫尺（+20ms）、MEDIUM=萦绕（+60ms）、HIGH=浩瀚（+120ms）：
 * 预延迟，只在音乐厅开着时生效（加到音乐厅 aecho 的每个延迟节点上）。
 * 声音延迟 OFF=关、LOW=轻灵（113ms）、MEDIUM=悠远（211ms）、HIGH=空谷（337ms）：
 * 独立单次回声，不依赖音乐厅。
 * 人声增强 OFF=关、LOW=清晰、MEDIUM=透彻、HIGH=极致：3000Hz 单峰，+2.5/+4.0/+5.5dB。
 * 预设 ORIGINAL=原声（平直）、CINEMA=影院、BASS=低音、CLEAR=清澈、
 * MUSIC=音乐、NEWS=新闻、SPORTS=体育、GAME=游戏（殿堂级新增四档，
 * 面板顺序 影院/原声/低音/清澈/音乐/新闻/体育/游戏）；
 * AKG/Sony/AirPods 是 AutoEq 十段实测曲线（见 HEADPHONE_PRESETS）。
 * V1.2 新增：渲染模式 renderMode AUTO=自动/COMPAT=兼容（锁 Tier1 aecho）/
 * GEEK=极客（锁 Tier2 afir 卷积，探测未过自动降 Tier1）；空间感 spaceLevel
 * NEAR=近场/MID=中场（默认）/FAR=远场，与音乐厅档位组成参数融合矩阵；
 * 声音增益 volumeGainDb 0..+12dB（空间化开时实际生效上限由 AudioEngine
 * 按均衡状态收紧到 +3/+6，见 AudioEngine.kt 文件头注释）。
 * 链的实际构建在 com.iptv.tv.audio.AudioChainBuilder（可移植核心），
 * 本类只存设置与预设常量表。
 */
data class AudioSettings(
    val surroundLevel: String = "OFF",
    val concertHallLevel: String = "OFF",
    val reverbDelay: String = "OFF",
    val echoDelay: String = "OFF",
    val vocalBoost: String = "OFF",
    val volumeLeveling: Boolean = false,
    val preset: String = "ORIGINAL",
    val renderMode: String = "AUTO",
    val spaceLevel: String = "MID",
    val volumeGainDb: Int = 0,
) {
    companion object {
        /** 音效渲染模式（V1.2）：自动按设备+探测选 Tier，兼容锁 Tier1，极客锁 Tier2。 */
        val RENDER_MODE_LEVELS: List<Pair<String, String>> = listOf(
            "AUTO" to "自动", "COMPAT" to "兼容", "GEEK" to "极客",
        )
        /** 空间感（V1.2）：近场贴耳 / 中场（默认）/ 远场深邃，与音乐厅档位组成矩阵。 */
        val SPACE_LEVELS: List<Pair<String, String>> = listOf(
            "NEAR" to "近场", "MID" to "中场", "FAR" to "远场",
        )
        /** 环绕档位（面板四个小开关的顺序；只改名，参数不动）。 */
        val SURROUND_LEVELS: List<Pair<String, String>> = listOf(
            "OFF" to "关", "LOW" to "临境", "MEDIUM" to "磅礴", "HIGH" to "穹顶",
        )
        /** 音乐厅档位（面板四个小开关的顺序；只改名）。 */
        val CONCERT_HALL_LEVELS: List<Pair<String, String>> = listOf(
            "OFF" to "关", "LOW" to "小型室内", "MEDIUM" to "中型剧场", "HIGH" to "大型大厅",
        )
        /** 混响延迟档位：预延迟偏移量（ms），加到音乐厅 aecho 的每个延迟节点上。 */
        val REVERB_DELAY_LEVELS: List<Pair<String, String>> = listOf(
            "OFF" to "关", "LOW" to "咫尺", "MEDIUM" to "萦绕", "HIGH" to "浩瀚",
        )
        val REVERB_DELAY_MS: Map<String, Int> = mapOf(
            "LOW" to 20, "MEDIUM" to 60, "HIGH" to 120,
        )
        /** 声音延迟档位：独立单次空间回声（单抽头 aecho，毫秒数取质数防共振）。 */
        val ECHO_DELAY_LEVELS: List<Pair<String, String>> = listOf(
            "OFF" to "关", "LOW" to "轻灵", "MEDIUM" to "悠远", "HIGH" to "空谷",
        )
        val ECHO_DELAY_AECHO: Map<String, String> = mapOf(
            "LOW" to "aecho=0.85:0.50:113:0.25",
            "MEDIUM" to "aecho=0.85:0.55:211:0.30",
            "HIGH" to "aecho=0.80:0.60:337:0.35",
        )
        /** 人声增强档位：3000Hz 单峰（Q=1.2）增益。 */
        val VOCAL_BOOST_LEVELS: List<Pair<String, String>> = listOf(
            "OFF" to "关", "LOW" to "清晰", "MEDIUM" to "透彻", "HIGH" to "极致",
        )
        val VOCAL_BOOST_GAIN: Map<String, Double> = mapOf(
            "LOW" to 2.5, "MEDIUM" to 4.0, "HIGH" to 5.5,
        )
        /** 音乐厅混响 aecho 参数（in_gain:out_gain:delays:decays）。
         * 2026-12-09 黄金值：Gemini 互质延迟（23/47/89、43/89/167/251、67/131/223/337，
         * 旧等比倍增 40/80/160 易梳状滤波金属感）+ DeepSeek 输出音量递进（0.4/0.6/0.75，
         * 大厅旧 0.9 易削波）；中/大档 4 抽头漫反射。
         * V1.2 起音乐厅参数改由 AudioEngine 按（音乐厅×空间感）矩阵生成，
         * 殿堂级 Phase 1 起 Tier1 密抽头参数在 AudioEngine.HALL_BASE，
         * 本表保留只为兼容旧引用，不再参与构建，数值已过期勿再引用。 */
        val CONCERT_HALL_AECHO: Map<String, String> = mapOf(
            "LOW" to "aecho=0.85:0.4:23|47|89:0.22|0.14|0.08",
            "MEDIUM" to "aecho=0.80:0.6:43|89|167|251:0.32|0.22|0.14|0.08",
            "HIGH" to "aecho=0.75:0.75:67|131|223|337:0.42|0.30|0.20|0.11",
        )
        /** 通用预设（面板顺序：影院 / 原声 / 低音 / 清澈 / 音乐 / 新闻 / 体育 / 游戏）。
         *  Phase 2 面板直接以本表为预设列表来源（顺序即展示顺序）。 */
        val GENERIC_PRESET_LABELS: List<Pair<String, String>> = listOf(
            "CINEMA" to "影院", "ORIGINAL" to "原声", "BASS" to "低音", "CLEAR" to "清澈",
            "MUSIC" to "音乐", "NEWS" to "新闻", "SPORTS" to "体育", "GAME" to "游戏",
        )
        val HEADPHONE_PRESET_LABELS: List<Pair<String, String>> = listOf(
            "AKG_K240" to "AKG K240 MKII", "SONY_XM5" to "Sony XM5", "AIRPODS_PRO" to "AirPods Pro",
        )
        /** 通用预设 10 段增益（频点 31/62/125/250/500/1k/2k/4k/8k/16k Hz，
         *  表示方式不变：频点表 + 每预设 10 个增益，存量 preset 字符串继续有效）。
         *  殿堂级 Phase 1：影院按新表更新（31Hz -4 深削防电视喇叭破音，62/125
         *  适度抬升，250 削箱体盒音，人声/细节段抬升，16k 回落防齿音），
         *  原声仍全 0；新增音乐/新闻/体育/游戏四档（新闻/体育/游戏 31Hz -6、
         *  低频大幅削减保人声清晰，1k/2k 人声段抬升）；低音/清澈保持原值不动。
         *  老设备 6 段缩减（62/125/1k/2k/4k/8k）由 AudioChainBuilder 的
         *  lowEndDevice 标志在构建时做，本表始终存完整 10 段。末端有限幅器兜底。 */
        val GENERIC_BAND_FREQS: List<Int> = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        val GENERIC_PRESET_GAINS: Map<String, List<Double>> = mapOf(
            "ORIGINAL" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            "CINEMA" to listOf(-4.0, 2.0, 2.5, -2.0, 0.0, 2.0, 3.0, 1.5, 0.0, -2.0),
            "BASS" to listOf(-3.0, 7.5, 8.0, 1.5, -2.0, -1.5, 1.0, 2.0, 2.5, 1.5),
            "CLEAR" to listOf(-4.0, -2.0, -1.0, -3.0, 1.0, 2.0, 4.0, 5.0, 5.0, 4.5),
            "MUSIC" to listOf(-4.0, 3.0, 3.0, -1.0, 0.0, 1.0, 2.0, 2.0, 1.0, 1.0),
            "NEWS" to listOf(-6.0, -6.0, -3.0, 1.0, 0.0, 3.0, 3.0, 1.0, -2.0, -2.0),
            "SPORTS" to listOf(-6.0, -4.0, -2.0, -2.0, 0.0, 3.0, 3.0, 2.0, -3.0, -2.0),
            "GAME" to listOf(-6.0, -4.0, -2.0, -1.0, 0.0, 2.0, 3.0, 2.0, -3.0, -2.0),
        )
        /** 环绕后环声道增益：低/中/高（前声道保持原音量，只调后环）。 */
        val SURROUND_REAR_GAIN: Map<String, Double> = mapOf(
            "LOW" to 0.35, "MEDIUM" to 0.6, "HIGH" to 0.9,
        )
        /** 立体声加宽（extrastereo 的 m，左右声道差值倍数）：输出是立体声时用它代替 5.1 上混。
         * 5.1 上混在立体声喇叭上会被混回立体声、听不出变化；加宽直接拉大左右差，立体声喇叭也听得出。
         * 实测（FFmpeg 8.1.2）：边带（L-R）声能随 m 单调上升，1.5→+3.5dB、2.5→+8.0dB、4.0→+12.1dB。 */
        val SURROUND_WIDEN_M: Map<String, Double> = mapOf(
            "LOW" to 1.5, "MEDIUM" to 2.5, "HIGH" to 4.0,
        )
        /**
         * AutoEq 耳机预设。AKG 是 Headphone.com 实测（AutoEq "Headphone.com Legacy"，
         * 2026-12-09 用户要椒盐/Headphone.com 那套曲线）；Sony 是 oratory1990 实测，
         * AirPods Pro 2 是 crinacle 实测（Sony 与 AirPods 没有已发布的 Headphone.com 版，
         * 保持原值不动）。Harman over-ear 2018 目标。
         * 滤波器按 AutoEq 原顺序（低架在前），不要重排。
         */
        val HEADPHONE_PRESETS: Map<String, HeadphonePreset> = mapOf(
            "AKG_K240" to HeadphonePreset(
                preampDb = -6.2,
                filters = listOf(
                    EqFilter("LS", 105, 6.5, 0.70),
                    EqFilter("PK", 111, -5.6, 0.48),
                    EqFilter("PK", 1260, 3.2, 0.51),
                    EqFilter("PK", 8992, -4.8, 2.72),
                    EqFilter("PK", 52, 2.3, 0.94),
                    EqFilter("HS", 10000, -2.7, 0.70),
                    EqFilter("PK", 5252, 2.3, 4.64),
                    EqFilter("PK", 2390, -1.4, 4.45),
                    EqFilter("PK", 1544, 0.5, 2.75),
                    EqFilter("PK", 447, -0.6, 5.34),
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
         * 把音效设置拼成一条 mpv af 音频滤镜链（兼容入口）。
         *
         * V1.2 起实际构建在 com.iptv.tv.audio.AudioChainBuilder（可移植核心）：
         * 这里只是薄委托，按直播安全档 + Tier1 构建并只取 afString，
         * 保证现有调用方（MpvEngine.applyAudioSettingsNow）不用改就能编译运行。
         * Phase 2 会让 MpvEngine 直接调 AudioChainBuilder.build，拿到
         * audioDelaySec / tierUsed / notes 一并下发与记录；届时本函数可删。
         * outputChannels 是 mpv 实际输出声道数：>2 环绕真上混 5.1，<=2 立体声加宽。
         * 全关且预设原声、增益 0 时返回 ""（af 清空）。
         */
        /** 混响延迟：把预延迟偏移量（ms）加到 aecho 的每个延迟节点上。
         * 例：中型剧场 43|89|167|251 +60ms → 103|149|227|311。 */
        fun shiftAechoDelays(aecho: String, offsetMs: Int): String {
            if (offsetMs == 0) return aecho
            val parts = aecho.split(":")
            if (parts.size < 4) return aecho
            // 不用 joinToString 的 lambda（lambda 里 return aecho 会被编译器禁掉），改用循环。
            val shifted = StringBuilder()
            for ((i, d) in parts[2].split("|").withIndex()) {
                val v = d.toIntOrNull() ?: return aecho
                if (i > 0) shifted.append("|")
                shifted.append(v + offsetMs)
            }
            return listOf(parts[0], parts[1], shifted.toString(), parts[3]).joinToString(":") +
                if (parts.size > 4) ":" + parts.drop(4).joinToString(":") else ""
        }
        fun buildAfChain(s: AudioSettings, outputChannels: Int = 2): String =
            AudioChainBuilder.build(s, AudioStreamKind.LIVE, AudioTier.TIER1, null, outputChannels).afString
    }
}

/** 预约：到点提醒，点一下切过去看。 */
data class Reservation(
    val channelId: String,
    val channelName: String,
    val title: String,
    val startMillis: Long,
)
