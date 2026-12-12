package com.iptv.tv.audio

import com.iptv.tv.data.AudioSettings
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 音效系统可移植核心（V1.2 架构 + “殿堂级”优化 Phase 1：并联干/湿 + makeup 增益）。
 *
 * 殿堂级 Phase 1 解决的真机问题（#295，小米 MiTV3S 实测三档音乐厅都明显偏小）：
 * ① 常驻 acompressor 无 makeup，大声段被压掉数 dB 不补回；
 * ② Tier2 afir 的 dry/wet 不是干/湿混合比——桌面 FFmpeg 8.1.2 用真实
 *    Musikverein IR 实测（50ms 粉噪爆发）：afir 输出只有卷积声、没有干声直通，
 *    且 dry 与 wet 只是两个相乘的总增益（dry=2,wet=0.5 与 dry=1,wet=1 输出逐
 *    采样等电平；任一为 0 即全静音）。旧矩阵 dry=0.75/wet=0.25 等效总增益
 *    0.1875（-14.5dB）且对白全被卷积涂抹，这是偏小的主因。
 * 修法：两层都改真并联图（asplit 干/湿支路 + amix normalize=0 求和），干声
 * 恒为 1.0 直通，湿声只是叠加的 send；压缩器带 makeup；矩阵补偿改为小量
 * 找平（干声不再衰减、湿声叠加能量，补偿随档位增大反而减小，见 MATRIX）。
 * 桌面模拟（粉噪 1s+静音尾巴 / 大声持续粉噪，真实 IR）数值见提交报告。
 *
 * 可移植性：本文件只依赖 [AudioSettings]（含其 companion 里的预设常量表），
 * 不依赖 Compose / ViewModel / DataStore / Android Context。移植到另一个 App 时
 * 拷贝 AudioSettings + 本文件 + EmbeddedIr（内嵌真实 IR）即可
 * （改包名后把 import 一并改掉）。
 *
 * 职责边界（调用方 Phase 2 负责，本文件不做）：
 * - 渲染模式解析：AUTO 按设备+探测结果选 Tier1/Tier2，COMPAT 锁 Tier1，
 *   GEEK 锁 Tier2（探测未通过时调用方必须先降到 Tier1 再调本文件；
 *   本文件只在 IR 路径缺失时再兜底降 Tier1，绝不下发会静音的链）。
 * - Tier2 可用性探测（afir/amovie 存在性 + amovie+afir 非静音实机测试，规格 §二）。
 * - 多声道直通（Passthrough）判定：源为 5.1/7.1 直通时调用方应直接传
 *   [AudioTier.TIER0] 或不下发 af，并把 audio-delay 重置为 0（规格 §六.1）。
 *   本文件构建的链一律以 aformat 锁立体声输入，环绕多声道输出靠 pan 上混。
 * - 把 [AudioChainResult.afString] 与 [AudioChainResult.audioDelaySec] 同步
 *   下发给 mpv（af 属性 + audio-delay 属性，规格 §二切换 5 步）。
 *
 * af 字符串格式：统一用 mpv 的 lavfi 图形式 `lavfi=[<graph>]` 下发。
 * 音乐厅开时两层都是并联图：公共链（EQ/人声/highpass/压缩）→ extrastereo
 * → asplit=2[dry][wet]；湿支路 Tier1=highpass150+volume+aecho、
 * Tier2=highpass150 后进 afir（IR 支路 amovie 单独一段）；[dry][wetout]
 * amix=inputs=2:duration=first:normalize=0 求和 → 去浑浊/去齿音 EQ →
 * [声音延迟] → volume(final) → alimiter。环绕/无音乐厅仍是单条逗号链。
 * 空字符串 "" 表示清空 af（直通/无效果），与旧行为一致。
 *
 * 功能落位（殿堂级 Phase 1 钉死）：
 * - 预设 EQ / 人声增强 / 环绕加宽或上混：公共/干声路径（分流之前），
 *   干湿两路同享，听感与旧版一致；
 * - 音乐厅：湿支路（Tier1 aecho / Tier2 afir），干声不衰减；
 * - 去浑浊/去齿音 EQ：求和之后、限幅之前，仅音乐厅开时（两层相同）；
 * - 声音延迟：求和之后的独立单抽头回声（旧位置不变）；
 * - 混响延迟：湿支路预延迟（Tier1 折进 aecho 节点 / Tier2 叠加 IR adelay）；
 * - 防御性互斥：音乐厅中型剧场/大型大厅时，核心直接忽略存量混响延迟与
 *   声音延迟值（记 notes），不靠面板灰显兜底；小型室内/音乐厅关时照常生效。
 *   环绕与音乐厅互斥规则不变（环绕优先，此时音乐厅不生效、延迟照常）。
 *
 * 增益模型（规格 §五 final_gain_db，含与现有 UI 的钉死调和）：
 * - final = clamp(matrixComp + fallbackBonus + appliedUserGain, -12, +12)，
 *   只在链尾 volume 下发一次（fallbackBonus 仅 Tier1 串行回退链 +3dB，
 *   见 build 的 tier1ParallelFallback 说明）。耳机预设的 preamp 是预设校正
 *   （负增益防 EQ 削波），
 *   位于链头，不计入 final_gain——这是对规格“只允许一处 volume”的唯一例外，
 *   因为 AutoEq 曲线必须带它自己的 preamp 才是原曲线。
 * - 用户增益滑杆是 0..+12dB（比规格 §五的 0..+6 宽）：空间化开（音乐厅或
 *   环绕）时实际生效上限收紧为均衡开 +3 / 均衡关 +6（规格硬限制原样）；
 *   空间化关时（纯增益兜底链，规格 §一）放宽到 +12。被收紧时记 notes。
 * - matrixComp 只在音乐厅开时按 MATRIX 取，Tier1/Tier2 同值。并联化后
 *   干声不再衰减、湿声叠加能量随档位增大而增多，所以补偿与旧表反向：
 *   小型/近场湿声能量少、压缩器增益衰减没被湿声补回，补偿最大（+1.6dB）；
 *   大型/远场湿声能量足，补偿最小（+0.3dB）。数值由桌面模拟定（见 MATRIX）。
 *
 * 音量均衡：常驻 acompressor 带 makeup（殿堂级 Phase 1，模拟定值）：
 * 音乐厅开 threshold=0.1/ratio=4/attack=15/release=200/makeup=1.8
 * （≈+5.1dB，补回强压缩的增益衰减，空间化时绝不移除）；
 * 音乐厅关、均衡开 0.25/3/20/250/makeup=1.4；均衡关 0.5/3/20/250/
 * makeup=1.3（峰值兜底 + 小量补回 highpass/压缩的电平损失）。
 * 只要链非空就必有 acompressor + alimiter=limit=0.95:level=false 两道防线；
 * alimiter 只做最后一道保险。
 * level=false 是对规格字面字符串的刻意偏离：FFmpeg alimiter 的 level 默认开
 * （自动电平归一化），会把响度泵来泵去；关掉后只做峰值限幅，与 App 旧链一致，
 * 也是规格的本意（限幅防破音，不做响度处理）。
 */

/** 直播/点播分类。UNKNOWN 按直播安全档处理（宁可保守，不冒口型延迟风险）。 */
enum class AudioStreamKind { LIVE, VOD, UNKNOWN }

/** 已解析的渲染层级。TIER0 = 直通/无效果；TIER1 = aecho 轻量链；TIER2 = afir 卷积链。 */
enum class AudioTier { TIER0, TIER1, TIER2 }

/**
 * 一次构建的结果。调用方必须把 [afString] 与 [audioDelaySec] 同步下发：
 * 链非空（含 alimiter）时 audioDelaySec=-0.01 补偿限幅器 5~10ms 延迟；
 * 直通（afString=""）时为 0.0，避免反向提前 10ms。
 * [notes] 记录本次构建实际发生的 clamp/降级，供日志与 UI 提示。
 */
data class AudioChainResult(
    val afString: String,
    val audioDelaySec: Double,
    val tierUsed: AudioTier,
    val finalGainDb: Double,
    val appliedUserGainDb: Double,
    val notes: List<String>,
)

/**
 * 直播/点播纯决策助手：调用方喂手头有的信号，本文件不做 I/O、不联网。
 * 规则（只在证据确凿时才放宽到 VOD，不确定一律直播安全）：
 * - isLiveFlag==true → LIVE
 * - isLiveFlag==false 且时长已知 >0 → VOD
 * - 时长未知（null/<=0/NaN/无穷）→ LIVE（哪怕 isLiveFlag==false 也不放宽）
 * - 时长已知、seekable==true、isLiveFlag==null → UNKNOWN（调用方按直播安全处理）
 * - 其余（时长已知但不可 seek 且无 live 标志）→ LIVE（直播 DVR/时长增长流常见形态）
 */
object AudioStreamClassifier {
    fun classify(
        isLiveFlag: Boolean?,
        durationSec: Double?,
        seekable: Boolean?,
    ): AudioStreamKind {
        val durationKnown = durationSec != null && durationSec.isFinite() && durationSec > 0.0
        return when {
            isLiveFlag == true -> AudioStreamKind.LIVE
            isLiveFlag == false && durationKnown -> AudioStreamKind.VOD
            !durationKnown -> AudioStreamKind.LIVE
            seekable == true -> AudioStreamKind.UNKNOWN
            else -> AudioStreamKind.LIVE
        }
    }
}

object AudioChainBuilder {

    /** Tier1 音乐厅基础档（殿堂级密抽头 aecho，节点数 ≤7）：in/out gain、延迟、衰减。
     *  并联图里 aecho 输出是纯湿声（干声走干支路），in/out gain 决定湿声电平：
     *  模拟定湿支路再串 volume=1.15 找平（见 buildTier1Graph），抽头数值原样保留。 */
    private data class HallBase(
        val inGain: Double,
        val outGain: Double,
        val delaysMs: List<Int>,
        val decays: List<Double>,
    )

    private val HALL_BASE: Map<String, HallBase> = mapOf(
        "LOW" to HallBase(0.9, 0.5, listOf(17, 31, 47, 73, 109), listOf(0.15, 0.12, 0.10, 0.07, 0.04)),
        "MEDIUM" to HallBase(0.85, 0.65, listOf(29, 53, 89, 137, 211, 307), listOf(0.25, 0.20, 0.15, 0.11, 0.07, 0.04)),
        "HIGH" to HallBase(0.8, 0.75, listOf(37, 71, 127, 199, 307, 449, 631), listOf(0.32, 0.26, 0.20, 0.15, 0.10, 0.06, 0.03)),
    )

    /** 空间感对 Tier1 基础档的缩放（近 x0.8/x0.7、中 x1.0、远 x1.2/x1.3，decays 封顶 0.95）。
     *  空间感只缩放抽头延迟/衰减，不再叠加湿声电平缩放——湿声电平由 in/out gain
     *  与固定 volume=1.15 决定，避免远场湿声过载泵动（模拟：远场尾巴已足够强）。 */
    private val SPACE_SCALE: Map<String, Pair<Double, Double>> = mapOf(
        "NEAR" to (0.8 to 0.7),
        "MID" to (1.0 to 1.0),
        "FAR" to (1.2 to 1.3),
    )

    /** 参数融合矩阵的一格：Tier2 湿声 send、预延迟、IR 裁剪上限、响度补偿。
     *  send 由旧 dry/wet 推导：send ≈ wet/dry（中型/中场 0.25/0.75≈0.33 原样），
     *  大档位压缩封顶（中型/远场 0.67→0.38、大型/中场 0.54→0.36、大型/远场
     *  1.0→0.43）——模拟证实 send=1.0 时持续大声粉噪均值高出干声 +5dB 以上、
     *  限幅器常驻饱和泵动；send=0.43 时远场仍是最强档但限幅只在峰值介入。
     *  小档位微抬（小型/近场 0.02→0.03、小型/中场 0.11→0.14、中型/近场
     *  0.05→0.06、大型/近场 0.11→0.12）保湿声可闻。comp 见文件头增益模型。 */
    private data class MatrixCell(
        val send: Double,
        val predelayMs: Int,
        val trimSec: Double,
        val compDb: Double,
    )

    /** 行=音乐厅 LOW/MEDIUM/HIGH（小型室内/中型剧场/大型大厅），列=空间感 NEAR/MID/FAR。 */
    private val MATRIX: Map<String, Map<String, MatrixCell>> = mapOf(
        "LOW" to mapOf(
            "NEAR" to MatrixCell(0.03, 5, 0.30, 1.6),
            "MID" to MatrixCell(0.14, 15, 0.40, 1.2),
            "FAR" to MatrixCell(0.25, 25, 0.60, 0.9),
        ),
        "MEDIUM" to mapOf(
            "NEAR" to MatrixCell(0.06, 15, 0.50, 1.2),
            "MID" to MatrixCell(0.33, 30, 0.80, 0.6),
            "FAR" to MatrixCell(0.38, 45, 1.00, 0.4),
        ),
        "HIGH" to mapOf(
            "NEAR" to MatrixCell(0.12, 20, 0.80, 0.9),
            "MID" to MatrixCell(0.36, 40, 1.20, 0.5),
            "FAR" to MatrixCell(0.43, 60, 1.50, 0.3),
        ),
    )

    /** 去浑浊/去齿音 EQ（音乐厅开、求和后、限幅前，两层相同）：800Hz 宽凹陷
     *  压箱体浑浊，7kHz 凹陷压湿声齿音；干声低频不碰（湿支路另有 150Hz 低切）。 */
    private const val DEMUD_EQ =
        "equalizer=f=800:t=q:w=1.5:g=-3,equalizer=f=7000:t=q:w=1:g=-4"

    /** 老设备 6 段 EQ 保留频点（通用预设 10 段的子集）：62/125/1k/2k/4k/8k。 */
    private val LOW_END_BAND_FREQS: Set<Int> = setOf(62, 125, 1000, 2000, 4000, 8000)

    /**
     * 按设置构建完整 af 链，一次下发（规格 §六.4：禁止多次挂载 af）。
     *
     * @param tier 已解析层级（渲染模式+探测由调用方决定）。传 TIER0 = 强制直通。
     * @param irPath Tier2 的 IR 文件绝对路径（wav/flac/mp3 均可，amovie 按内容
     *   探测格式）；null/空时自动降 Tier1 并记 notes，
     *   绝不下发缺 IR 的 afir 链（会静音）。建议调用方把 IR 放在无空格/特殊字符的
     *   App 私有目录路径下；含特殊字符的路径本文件会做 lavfi 转义，但仍须经
     *   规格 §二的非静音实机测试验证后才可启用 Tier2。
     * @param outputChannels mpv 实际输出声道数：>2 环绕走 pan 5.1 上混，<=2 走 extrastereo 加宽。
     * @param lowEndDevice 老设备能力标志（调用方按总内存等信号判定，如 <2GB）：
     *   true 时通用预设 EQ 只下发 62/125/1k/2k/4k/8k 六段（省滤波器开销）；
     *   耳机 AutoEq 预设不缩减（曲线完整性优先，其段数本就固定）。
     *   核心保持可移植：只收布尔标志，不读任何 Android API。
     * @param tier1ParallelFallback Tier1 并联图（asplit/amix）已被调用方探测
     *   确认不被设备接受时传 true：改下发串行链（extrastereo → volume=+3dB →
     *   aecho，无湿支路 150Hz 低切以免削干声低频），且链尾补偿额外 +3dB
     *   （模拟：串行 aecho 的 in/out gain 乘积使干声掉约 5dB，只加 +3dB
     *   预增益仍比干声小；+3dB 尾补偿后节目电平与并联链基本找平）。
     *   触发方式与 Tier2 探测同构：调用方下发并联链后读回 af，读回不含
     *   asplit/amix 即置 true 重建下发（见 MpvEngine.scheduleTier1ParallelProbe）。
     *   仅音乐厅 Tier1 时有意义；Tier2/环绕/无音乐厅时忽略。
     */
    fun build(
        settings: AudioSettings,
        streamKind: AudioStreamKind,
        tier: AudioTier,
        irPath: String?,
        outputChannels: Int = 2,
        lowEndDevice: Boolean = false,
        tier1ParallelFallback: Boolean = false,
    ): AudioChainResult {
        val notes = mutableListOf<String>()
        val s = settings

        // ---- 档位归一化：未知值一律按关/默认处理并记 notes，绝不拼出坏链 ----
        val surroundOn = AudioSettings.SURROUND_REAR_GAIN.containsKey(s.surroundLevel)
        if (!surroundOn && s.surroundLevel != "OFF") {
            notes += "invalid surroundLevel '${s.surroundLevel}' treated as OFF"
        }
        val hallOn = HALL_BASE.containsKey(s.concertHallLevel)
        if (!hallOn && s.concertHallLevel != "OFF") {
            notes += "invalid concertHallLevel '${s.concertHallLevel}' treated as OFF"
        }
        // 环绕与音乐厅互斥（现有规则）：面板保证不同时开；万一同时开，环绕优先、音乐厅忽略。
        val effectiveHall = hallOn && !surroundOn
        if (hallOn && surroundOn) {
            notes += "surround and concert hall both on: surround wins, hall ignored (mutual exclusion)"
        }
        val rawEchoAecho = AudioSettings.ECHO_DELAY_AECHO[s.echoDelay]
        if (rawEchoAecho == null && s.echoDelay != "OFF") {
            notes += "invalid echoDelay '${s.echoDelay}' treated as OFF"
        }
        // 防御性互斥（殿堂级）：中型剧场/大型大厅时忽略存量混响延迟+声音延迟，
        // 防旧存量值与大厅湿声叠加成一团；面板 Phase 2 同步灰显这两行。
        // 小型室内/音乐厅关（含环绕优先使音乐厅不生效）时两者照常。
        val hallBlocksDelays = effectiveHall &&
            (s.concertHallLevel == "MEDIUM" || s.concertHallLevel == "HIGH")
        val echoAecho = if (hallBlocksDelays) null else rawEchoAecho
        if (hallBlocksDelays && rawEchoAecho != null) {
            notes += "echoDelay '${s.echoDelay}' ignored: concert hall ${s.concertHallLevel} blocks sound delay"
        }
        val reverbDelayMs = if (hallBlocksDelays) {
            if (s.reverbDelay != "OFF") {
                notes += "reverbDelay '${s.reverbDelay}' ignored: concert hall ${s.concertHallLevel} blocks reverb delay"
            }
            0
        } else {
            AudioSettings.REVERB_DELAY_MS[s.reverbDelay] ?: 0
        }
        val vocalGain = AudioSettings.VOCAL_BOOST_GAIN[s.vocalBoost]
        if (vocalGain == null && s.vocalBoost != "OFF") {
            notes += "invalid vocalBoost '${s.vocalBoost}' treated as OFF"
        }
        val headphone = AudioSettings.HEADPHONE_PRESETS[s.preset]
        val genericGains = AudioSettings.GENERIC_PRESET_GAINS[s.preset]
        val presetActive = headphone != null ||
            (genericGains != null && genericGains.any { it != 0.0 })
        if (headphone == null && genericGains == null) {
            notes += "invalid preset '${s.preset}' treated as ORIGINAL"
        }
        // 空间感只在音乐厅生效时才有意义；未知值回落中场（用户定的默认）。
        val space = if (SPACE_SCALE.containsKey(s.spaceLevel)) s.spaceLevel else "MID"
        if (effectiveHall && space != s.spaceLevel) {
            notes += "invalid spaceLevel '${s.spaceLevel}' treated as MID"
        }
        val userGainRaw = s.volumeGainDb.coerceIn(0, 12)
        if (userGainRaw != s.volumeGainDb) {
            notes += "volumeGainDb ${s.volumeGainDb} clamped to $userGainRaw (slider range 0..12)"
        }

        // ---- 全关直通：af 清空、audio-delay 归零（混响延迟单独开不起作用，不算效果）----
        val anyEffect = surroundOn || effectiveHall || echoAecho != null ||
            vocalGain != null || presetActive || s.volumeLeveling || userGainRaw > 0
        if (!anyEffect) {
            return AudioChainResult("", 0.0, AudioTier.TIER0, 0.0, 0.0, notes)
        }
        // 调用方显式要求 Tier0（直通/降级到底）：强制直通，不偷偷上效果。
        if (tier == AudioTier.TIER0) {
            notes += "TIER0 requested: passthrough, all effects bypassed"
            return AudioChainResult("", 0.0, AudioTier.TIER0, 0.0, 0.0, notes)
        }

        // ---- 增益（规格 §五 + 滑杆 0..12 调和，见文件头注释）----
        val cell = if (effectiveHall) MATRIX.getValue(s.concertHallLevel).getValue(space) else null
        val matrixComp = cell?.compDb ?: 0.0
        val spatialOn = surroundOn || effectiveHall
        val userCap = when {
            !spatialOn -> 12
            s.volumeLeveling -> 3
            else -> 6
        }
        val appliedUser = min(userGainRaw, userCap).toDouble()
        if (appliedUser < userGainRaw) {
            notes += "user gain +${userGainRaw}dB clamped to +${fmt(appliedUser)}dB " +
                "(spatial on, leveling ${if (s.volumeLeveling) "on: cap +3dB" else "off: cap +6dB"})"
        }

        // ---- 决定实际层级：Tier2 只服务音乐厅卷积；其余情况 Tier1 链即完整链 ----
        val irMissing = irPath.isNullOrBlank()
        val useTier2 = when {
            tier != AudioTier.TIER2 -> false
            !effectiveHall -> {
                notes += if (surroundOn) {
                    "surround is Tier1 (pan/extrastereo); Tier2 convolution not used"
                } else {
                    "Tier2 not needed without concert hall; Tier1 chain used"
                }
                false
            }
            irMissing -> {
                notes += "IR missing, Tier1 fallback"
                false
            }
            else -> true
        }
        // Tier1 串行回退链的额外尾补偿（见 tier1ParallelFallback 参数说明）。
        val fallbackBonus = if (tier1ParallelFallback && effectiveHall && !useTier2) 3.0 else 0.0
        if (fallbackBonus != 0.0) {
            notes += "Tier1 serial fallback chain: +3dB pre-aecho and +3dB tail compensation"
        }
        val finalGainRaw = matrixComp + fallbackBonus + appliedUser
        val finalGain = finalGainRaw.coerceIn(-12.0, 12.0)
        if (finalGain != finalGainRaw) {
            notes += "final gain ${fmt(finalGainRaw)}dB clamped to ${fmt(finalGain)}dB (range -12..+12)"
        }

        // ---- 公共链头（分流前，干湿同享）：aformat → preamp → EQ → 人声 → highpass80 → acompressor ----
        // 顺序钉死（规格 §三/四）：highpass 必须在 acompressor 之前（放后面人声发薄）；
        // EQ/人声在 highpass 之前，保住预设曲线原貌；acompressor 常驻带 makeup，
        // 音乐厅开时用强压缩档（覆盖均衡开关），关时均衡只切 threshold/makeup。
        val head = mutableListOf<String>()
        head += "aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo"
        if (headphone != null && headphone.preampDb != 0.0) {
            head += "volume=${fmt(headphone.preampDb)}dB"
        }
        if (headphone != null) {
            // AutoEq 十段：LS→lowshelf、HS→highshelf、PK→equalizer，原顺序不重排。
            for (f in headphone.filters) {
                if (f.gain == 0.0) continue
                head += when (f.type) {
                    "LS" -> "lowshelf=f=${f.freq}:width_type=q:width=${fmt(f.q)}:g=${fmt(f.gain)}"
                    "HS" -> "highshelf=f=${f.freq}:width_type=q:width=${fmt(f.q)}:g=${fmt(f.gain)}"
                    else -> "equalizer=f=${f.freq}:width_type=q:width=${fmt(f.q)}:g=${fmt(f.gain)}"
                }
            }
        } else if (genericGains != null) {
            for ((i, g) in genericGains.withIndex()) {
                if (g == 0.0) continue
                val freq = AudioSettings.GENERIC_BAND_FREQS[i]
                if (lowEndDevice && freq !in LOW_END_BAND_FREQS) continue
                head += "equalizer=f=$freq:width_type=q:width=1:g=${fmt(g)}"
            }
            if (lowEndDevice) {
                notes += "low-end device: generic EQ reduced to 6 bands (62/125/1k/2k/4k/8k)"
            }
        }
        if (vocalGain != null) {
            head += "equalizer=f=3000:width_type=q:width=1.2:g=${fmt(vocalGain)}"
        }
        // 全局高切只此一处 f=80（殿堂级，替代旧 f=90）；湿支路另有 150Hz 低切。
        head += "highpass=f=80"
        head += when {
            effectiveHall ->
                "acompressor=threshold=0.1:ratio=4:attack=15:release=200:makeup=1.8"
            s.volumeLeveling ->
                "acompressor=threshold=0.25:ratio=3:attack=20:release=250:makeup=1.4"
            else ->
                "acompressor=threshold=0.5:ratio=3:attack=20:release=250:makeup=1.3"
        }

        // 求和后链尾（两层共用）：[去浑浊/去齿音 EQ（音乐厅）] → [声音延迟] →
        // volume(final) → alimiter。声音延迟在求和后做独立回声，干湿一起回声
        // （小型室内/无音乐厅时才可能出现，中/大厅已被防御性互斥忽略）。
        val post = mutableListOf<String>()
        if (effectiveHall) post += DEMUD_EQ
        if (echoAecho != null) post += echoAecho
        if (finalGain != 0.0) post += "volume=${fmt(finalGain)}dB"
        post += "alimiter=limit=0.95:level=false"

        val af = if (useTier2) {
            buildTier2Graph(head, post, cell!!, streamKind, irPath!!, reverbDelayMs, notes)
        } else {
            buildTier1Chain(
                head, post, s, surroundOn, effectiveHall, space,
                outputChannels, reverbDelayMs, tier1ParallelFallback,
            )
        }
        return AudioChainResult(
            afString = af,
            audioDelaySec = -0.01,
            tierUsed = if (useTier2) AudioTier.TIER2 else AudioTier.TIER1,
            finalGainDb = finalGain,
            appliedUserGainDb = appliedUser,
            notes = notes,
        )
    }

    /**
     * Tier1 构建：
     * - 环绕：单链 head → pan 5.1 上混（LFE=0*c0，裸 0 会被 pan 拒掉）或
     *   extrastereo 加宽 → post。环绕加宽 m 值是用户现有档位手感，保留原值。
     * - 音乐厅（默认并联图）：head+extrastereo(m=1.15) → asplit 干/湿；
     *   湿支路 highpass=f=150（只切湿声低频，干声低频完整）→ volume=1.15
     *   （模拟找平湿声电平）→ 密抽头 aecho；amix normalize=0 求和 → post。
     * - 音乐厅串行回退（tier1ParallelFallback）：head+extrastereo →
     *   volume=+3dB → aecho → post。串行时 aecho 的 in/out gain 乘积会衰减
     *   干声，靠 +3dB 预增益与链尾 +3dB 补偿（fallbackBonus）找平；
     *   不加 150Hz 低切（串行加了会削干声低频、人声发薄）。
     * - 无音乐厅无环绕：head → post 单链。
     */
    private fun buildTier1Chain(
        head: List<String>,
        post: List<String>,
        s: AudioSettings,
        surroundOn: Boolean,
        effectiveHall: Boolean,
        space: String,
        outputChannels: Int,
        reverbDelayMs: Int,
        tier1ParallelFallback: Boolean,
    ): String {
        if (surroundOn) {
            val stages = head.toMutableList()
            if (outputChannels > 2) {
                val rear = AudioSettings.SURROUND_REAR_GAIN.getValue(s.surroundLevel)
                stages += "pan=5.1|FL=c0|FR=c1|FC=0.5*c0+0.5*c1|LFE=0*c0|BL=${fmt(rear)}*c0|BR=${fmt(rear)}*c1"
            } else {
                val m = AudioSettings.SURROUND_WIDEN_M[s.surroundLevel] ?: 2.5
                stages += "extrastereo=m=${fmt(m)}"
            }
            stages += post
            return "lavfi=[" + stages.joinToString(",") + "]"
        }
        if (!effectiveHall) {
            return "lavfi=[" + (head + post).joinToString(",") + "]"
        }
        val aecho = hallAecho(s, space, reverbDelayMs)
        if (tier1ParallelFallback) {
            val stages = head + listOf("extrastereo=m=1.15", "volume=3dB", aecho) + post
            return "lavfi=[" + stages.joinToString(",") + "]"
        }
        val main = (head + "extrastereo=m=1.15").joinToString(",") + ",asplit=2[dry][wet]"
        val wet = "[wet]highpass=f=150,volume=1.15,$aecho[wetout]"
        val out = (listOf("[dry][wetout]amix=inputs=2:duration=first:normalize=0") + post)
            .joinToString(",")
        return "lavfi=[$main;$wet;$out]"
    }

    /**
     * Tier2 卷积并联图（殿堂级 Phase 1 重构）：
     * head+extrastereo → asplit=2[dry][wetsig]；湿支路 highpass=f=150 后进
     * afir（dry=1 恒定、wet=矩阵 send，纯叠加发送量）；IR 支路 amovie→
     * aresample→aformat 立体声→atrim→asetpts→adelay；[dry][wetout] amix
     * normalize=0 求和 → post。干声恒 1.0 直通，不再被 afir 增益模型衰减。
     *
     * 为什么必须图级并联（实测，勿改回单 afir 混合）：FFmpeg afir 没有干声
     * 直通，输出 = dry×wet×卷积声（见文件头）。旧图 [main][ir]afir=dry/wet
     * 实际是 100% 湿声且总增益被 dry×wet 乘积压低，是 #295 偏小主因。
     *
     * 湿声低切位置（实测，勿挪到 IR 支路）：highpass=f=150 放在湿支路信号侧
     * （进 afir 之前），尾巴电平只掉约 0.2dB、干声低频完整；若放在 IR 支路
     * （amovie 之后过滤 IR 本身），桌面 FFmpeg 实测输出爆炸到限幅器常驻饱和
     * （均值 -9.5dB、尾巴比直达声还响），绝对禁止。
     *
     * IR 支路显式锁立体声：内嵌真实 IR（维也纳金色大厅，见 EmbeddedIr）是
     * 单声道 FLAC，锁立体声后 adelay=ms|ms 双值假设恒成立，单声道上混复制
     * 到双声道；立体声 IR 时为无操作。amovie 按内容探测格式。
     * 预延迟只作用湿声侧（IR 支路 adelay），绝不延迟干声（会滞后口型）；
     * 矩阵预延迟叠加用户混响延迟（仅小型室内可达此处，中/大厅已被防御性
     * 互斥清零）。直播/未知：IR 裁剪 clamp 到 1.0s、minp/maxp=256/512；
     * 点播：按矩阵裁剪（上限 1.5s）、512/1024。atrim 只能截短，实际尾音
     * 取 min（裁剪上限, IR 长度）。
     *
     * irnorm 刻意用 0，不用规格模板字面的 1（实测偏离，必须保留此注释）：
     * 桌面 FFmpeg 8.1.2 用真实 IR 实测，irnorm=1 时整链输出均值 -72dB
     * （近乎静音）；irnorm=0 时矩阵 send 才按设计比例生效。内嵌金色大厅 IR
     * 峰值 -2.1dB，无需再归一化。改回 1 前必须在目标设备 FFmpeg 上重测非静音。
     */
    private fun buildTier2Graph(
        head: List<String>,
        post: List<String>,
        cell: MatrixCell,
        streamKind: AudioStreamKind,
        irPath: String,
        reverbDelayMs: Int,
        notes: MutableList<String>,
    ): String {
        val liveSafe = streamKind != AudioStreamKind.VOD
        var trimSec = cell.trimSec
        if (liveSafe && trimSec > 1.0) {
            notes += "live-safe IR trim clamped ${fmt2(trimSec)}s -> 1.00s (streamKind=$streamKind)"
            trimSec = 1.0
        }
        val minp = if (liveSafe) 256 else 512
        val maxp = if (liveSafe) 512 else 1024
        val predelayMs = cell.predelayMs + reverbDelayMs
        if (reverbDelayMs > 0) {
            notes += "reverb pre-delay +${reverbDelayMs}ms added to matrix predelay: adelay=${predelayMs}ms"
        }
        val main = (head + "extrastereo=m=1.15").joinToString(",") + ",asplit=2[dry][wetsig]"
        val ir = "amovie=${escapeLavfiPath(irPath)},aresample=48000," +
            "aformat=channel_layouts=stereo,atrim=0:${fmt2(trimSec)}," +
            "asetpts=N/SR/TB,adelay=$predelayMs|$predelayMs[ir]"
        val wet = "[wetsig]highpass=f=150[wetsig2];" +
            "[wetsig2][ir]afir=dry=1:wet=${fmt(cell.send)}:irnorm=0:minp=$minp:maxp=$maxp[wetout]"
        val out = (listOf("[dry][wetout]amix=inputs=2:duration=first:normalize=0") + post)
            .joinToString(",")
        return "lavfi=[$main;$ir;$wet;$out]"
    }

    /**
     * Tier1 音乐厅密抽头 aecho：音乐厅基础档 × 空间感缩放，再把混响延迟
     * （预延迟 +20/+60/+120ms，仅小型室内可非零）折进每个延迟节点。
     * delays 四舍五入到整数 ms，decays 封顶 0.95（现参数最大 0.32x1.3=0.416）。
     * 并联图里 aecho 输出是纯湿声；串行回退时同一参数串行使用（靠预增益找平）。
     */
    private fun hallAecho(s: AudioSettings, space: String, reverbDelayMs: Int): String {
        val base = HALL_BASE.getValue(s.concertHallLevel)
        val (delayScale, decayScale) = SPACE_SCALE.getValue(space)
        val delays = base.delaysMs.map { (it * delayScale).roundToInt() + reverbDelayMs }
        val decays = base.decays.map { min(it * decayScale, 0.95) }
        return "aecho=in_gain=${fmt2(base.inGain)}:out_gain=${fmt2(base.outGain)}" +
            ":delays=${delays.joinToString("|")}" +
            ":decays=${decays.joinToString("|") { fmt(it) }}"
    }

    /**
     * IR 路径进 lavfi 图的转义：只含安全字符（字母数字 / . _ -）时原样输出
     * （与规格模板 amovie=hall.wav 一致）；含空格/冒号/逗号等特殊字符时用
     * 单引号包裹并转义反斜杠与单引号（FFmpeg filtergraph 引用规则）。
     * 即便转义正确，含特殊字符的路径也必须经非静音实机测试验证（规格 §二）。
     */
    private fun escapeLavfiPath(path: String): String {
        val safe = path.all { it.isLetterOrDigit() || it == '/' || it == '.' || it == '_' || it == '-' }
        if (safe) return path
        return "'" + path.replace("\\", "\\\\").replace("'", "\\'") + "'"
    }

    /** 小数格式化（Locale.US，防逗号小数点打坏 FFmpeg 解析）：最多 3 位小数、去尾零。 */
    private fun fmt(v: Double): String {
        var text = String.format(Locale.US, "%.3f", v)
        if (text.contains('.')) {
            text = text.trimEnd('0').trimEnd('.')
        }
        return if (text == "-0") "0" else text
    }

    /** 固定 2 位小数（in/out gain、IR 裁剪秒数，与规格表格写法一致）。 */
    private fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
}

