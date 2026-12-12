package com.iptv.tv.audio

import com.iptv.tv.data.AudioSettings
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * V1.2 音效系统可移植核心（Phase 1）。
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
 * af 字符串格式：统一用 mpv 的 lavfi 图形式 `lavfi=[<graph>]` 下发
 * （规格 §一/三/四的模板都是这个形式）。Tier1 是图内的单条逗号链；
 * Tier2 是带 [main]/[ir] 标签的三段图（分号分隔）。旧代码下发的是裸逗号链
 * （无 lavfi 包裹），mpv 两种都接受；统一成 lavfi 形式是为了 Tier1/Tier2
 * 切换时下发路径只有一种，且 Tier2 的多输入图只能用 lavfi 形式表达。
 * 空字符串 "" 表示清空 af（直通/无效果），与旧行为一致。
 *
 * 增益模型（规格 §五 final_gain_db，含与现有 UI 的钉死调和）：
 * - final = clamp(0 + matrixComp + appliedUserGain, -12, +12)，只在链尾
 *   volume 下发一次。耳机预设的 preamp 是预设校正（负增益防 EQ 削波），
 *   位于链头，不计入 final_gain——这是对规格“只允许一处 volume”的唯一例外，
 *   因为 AutoEq 曲线必须带它自己的 preamp 才是原曲线。
 * - 用户增益滑杆是 0..+12dB（比规格 §五的 0..+6 宽）：空间化开（音乐厅或
 *   环绕）时实际生效上限收紧为均衡开 +3 / 均衡关 +6（规格硬限制原样）；
 *   空间化关时（纯增益兜底链，规格 §一）放宽到 +12。被收紧时记 notes。
 * - matrixComp 只在音乐厅开时按 §五矩阵“响度补偿”列取，Tier1/Tier2 同值：
 *   它补偿的正是旧链“音乐厅一开声音变小”的问题（旧 aecho out_gain 低至
 *   0.4 且无任何补偿，叠加耳机 preamp 后可掉 ~13dB）。
 *
 * 音量均衡：旧 dynaudnorm 已移除（规格 §五），改为常驻 acompressor：
 * 均衡开 threshold=0.25（≈-12dB，真正做动态拉平），均衡关 threshold=0.5
 * （≈-6dB，只做峰值兜底、保留自然动态）。只要链非空就必有 acompressor +
 * alimiter=limit=0.95:level=false 两道防线；alimiter 只做最后一道保险。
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

    /** 空间感基础档（规格 §三 Tier1 aecho 映射表）：in/out gain、延迟节点、衰减。 */
    private data class SpaceBase(
        val inGain: Double,
        val outGain: Double,
        val delaysMs: List<Int>,
        val decays: List<Double>,
    )

    private val SPACE_BASE: Map<String, SpaceBase> = mapOf(
        "NEAR" to SpaceBase(0.92, 0.86, listOf(18, 32), listOf(0.18, 0.10)),
        "MID" to SpaceBase(0.86, 0.90, listOf(28, 46, 70), listOf(0.25, 0.16, 0.09)),
        "FAR" to SpaceBase(0.80, 0.92, listOf(40, 65, 95, 130), listOf(0.35, 0.24, 0.15, 0.08)),
    )

    /** 音乐厅档位对 Tier1 基础档的微调（规格 §三：轻盈 x0.8/x0.7、悠远原值、空谷 x1.2/x1.3）。
     *  现有档位名 小型室内/中型剧场/大型大厅 与 轻盈/悠远/空谷 一一对应，名字不改。 */
    private val HALL_SCALE: Map<String, Pair<Double, Double>> = mapOf(
        "LOW" to (0.8 to 0.7),
        "MEDIUM" to (1.0 to 1.0),
        "HIGH" to (1.2 to 1.3),
    )

    /** 规格 §五参数融合矩阵的一格：dry/wet（仅 Tier2 afir 直接用）、预延迟、IR 裁剪上限、响度补偿。 */
    private data class MatrixCell(
        val dry: Double,
        val wet: Double,
        val predelayMs: Int,
        val trimSec: Double,
        val compDb: Double,
    )

    /** 行=音乐厅 LOW/MEDIUM/HIGH（轻盈/悠远/空谷），列=空间感 NEAR/MID/FAR。 */
    private val MATRIX: Map<String, Map<String, MatrixCell>> = mapOf(
        "LOW" to mapOf(
            "NEAR" to MatrixCell(0.98, 0.02, 5, 0.30, 0.5),
            "MID" to MatrixCell(0.90, 0.10, 15, 0.40, 1.0),
            "FAR" to MatrixCell(0.80, 0.20, 25, 0.60, 1.5),
        ),
        "MEDIUM" to mapOf(
            "NEAR" to MatrixCell(0.95, 0.05, 15, 0.50, 1.5),
            "MID" to MatrixCell(0.75, 0.25, 30, 0.80, 2.5),
            "FAR" to MatrixCell(0.60, 0.40, 45, 1.00, 3.0),
        ),
        "HIGH" to mapOf(
            "NEAR" to MatrixCell(0.90, 0.10, 20, 0.80, 2.0),
            "MID" to MatrixCell(0.65, 0.35, 40, 1.20, 3.0),
            "FAR" to MatrixCell(0.50, 0.50, 60, 1.50, 4.0),
        ),
    )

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
     */
    fun build(
        settings: AudioSettings,
        streamKind: AudioStreamKind,
        tier: AudioTier,
        irPath: String?,
        outputChannels: Int = 2,
    ): AudioChainResult {
        val notes = mutableListOf<String>()
        val s = settings

        // ---- 档位归一化：未知值一律按关/默认处理并记 notes，绝不拼出坏链 ----
        val surroundOn = AudioSettings.SURROUND_REAR_GAIN.containsKey(s.surroundLevel)
        if (!surroundOn && s.surroundLevel != "OFF") {
            notes += "invalid surroundLevel '${s.surroundLevel}' treated as OFF"
        }
        val hallOn = HALL_SCALE.containsKey(s.concertHallLevel)
        if (!hallOn && s.concertHallLevel != "OFF") {
            notes += "invalid concertHallLevel '${s.concertHallLevel}' treated as OFF"
        }
        // 环绕与音乐厅互斥（现有规则）：面板保证不同时开；万一同时开，环绕优先、音乐厅忽略。
        val effectiveHall = hallOn && !surroundOn
        if (hallOn && surroundOn) {
            notes += "surround and concert hall both on: surround wins, hall ignored (mutual exclusion)"
        }
        val echoAecho = AudioSettings.ECHO_DELAY_AECHO[s.echoDelay]
        if (echoAecho == null && s.echoDelay != "OFF") {
            notes += "invalid echoDelay '${s.echoDelay}' treated as OFF"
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
        val space = if (SPACE_BASE.containsKey(s.spaceLevel)) s.spaceLevel else "MID"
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
        val finalGain = (matrixComp + appliedUser).coerceIn(-12.0, 12.0)
        if (finalGain != matrixComp + appliedUser) {
            notes += "final gain ${fmt(matrixComp + appliedUser)}dB clamped to ${fmt(finalGain)}dB (range -12..+12)"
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

        // ---- 链头（Tier1/Tier2 共用）：aformat → preamp → EQ → 人声 → highpass → acompressor ----
        // 顺序钉死（规格 §三/四）：highpass 必须在 acompressor 之前（放后面人声发薄）；
        // EQ/人声在 highpass 之前，保住预设曲线原貌；acompressor 常驻，均衡只切 threshold。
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
                head += "equalizer=f=${AudioSettings.GENERIC_BAND_FREQS[i]}:width_type=q:width=1:g=${fmt(g)}"
            }
        }
        if (vocalGain != null) {
            head += "equalizer=f=3000:width_type=q:width=1.2:g=${fmt(vocalGain)}"
        }
        head += "highpass=f=90"
        head += if (s.volumeLeveling) {
            "acompressor=threshold=0.25:ratio=3:attack=20:release=250:makeup=1"
        } else {
            "acompressor=threshold=0.5:ratio=3:attack=20:release=250:makeup=1"
        }

        // 链尾（Tier1/Tier2 共用）：[声音延迟回声] → volume(final) → alimiter。
        val tail = mutableListOf<String>()
        if (echoAecho != null) tail += echoAecho
        if (finalGain != 0.0) tail += "volume=${fmt(finalGain)}dB"
        tail += "alimiter=limit=0.95:level=false"

        val af = if (useTier2) {
            buildTier2Graph(head, tail, s, cell!!, streamKind, irPath!!, notes)
        } else {
            buildTier1Chain(head, tail, s, surroundOn, effectiveHall, space, outputChannels)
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
     * Tier1 单链：head → [extrastereo 或 pan] → [音乐厅 aecho] → tail。
     * 环绕立体声加宽 m=1.5/2.5/4.0 超过规格 §三的 1.25 上限——那是规格给
     * “混响前加宽”的上限；环绕加宽是用户现有功能、档位手感已定，保留原值。
     * 音乐厅前的加宽严格按规格 m=1.15。
     */
    private fun buildTier1Chain(
        head: List<String>,
        tail: List<String>,
        s: AudioSettings,
        surroundOn: Boolean,
        effectiveHall: Boolean,
        space: String,
        outputChannels: Int,
    ): String {
        val stages = head.toMutableList()
        if (surroundOn) {
            if (outputChannels > 2) {
                // pan 立体声→5.1：LFE 必须写 0*c0（裸 0 会被 pan 拒掉），后环增益按档位。
                val rear = AudioSettings.SURROUND_REAR_GAIN.getValue(s.surroundLevel)
                stages += "pan=5.1|FL=c0|FR=c1|FC=0.5*c0+0.5*c1|LFE=0*c0|BL=${fmt(rear)}*c0|BR=${fmt(rear)}*c1"
            } else {
                val m = AudioSettings.SURROUND_WIDEN_M[s.surroundLevel] ?: 2.5
                stages += "extrastereo=m=${fmt(m)}"
            }
        } else if (effectiveHall) {
            stages += "extrastereo=m=1.15"
            stages += hallAecho(s, space)
        }
        stages += tail
        return "lavfi=[" + stages.joinToString(",") + "]"
    }

    /**
     * Tier2 卷积图（规格 §四）：head+extrastereo 标 [main]；IR 支路
     * amovie→aresample→aformat 立体声→atrim→asetpts→adelay 标 [ir]；
     * [main][ir]afir 后接 tail。IR 支路显式锁立体声：内嵌真实 IR（维也纳
     * 金色大厅，见 EmbeddedIr）是单声道 FLAC，锁立体声后 adelay=ms|ms
     * 的双值假设恒成立，单声道 IR 上混复制到双声道（桌面 FFmpeg 实测
     * 电平中性）；立体声 IR 时为无操作。amovie 按内容探测格式，FLAC
     * 内容可直接解码。
     * 预延迟只作用在湿声侧（[ir] 支路 adelay），绝不延迟干声（会滞后口型）；
     * 矩阵预延迟之上再叠加用户混响延迟档位（+20/+60/+120ms，与 Tier1 折进
     * aecho 节点的行为一致）。直播/未知：IR 裁剪 clamp 到 1.0s、minp/maxp=256/512；
     * 点播：按矩阵裁剪、512/1024。atrim 只能截短，实际尾音取 min（裁剪上限, IR 长度）。
     *
     * irnorm 刻意用 0，不用规格模板字面的 1（实测偏离，必须保留此注释）：
     * 桌面 FFmpeg 8.1.2 用本图 + 真实 IR 实测，irnorm=1 时整链输出均值
     * -72dB（干声一并被压，近乎静音，过不了规格 §八 RMS>-60dBFS 验收）；
     * irnorm=0 时均值 -16.5dB、静音段混响尾巴 -20.9dB，矩阵 dry/wet
     * 分数才按设计比例生效。规格 §四亦留了“IR 已严格归一化时可改 0”
     * 的口子；内嵌金色大厅 IR 峰值 -2.1dB，无需再归一化。
     * 改回 1 前必须在目标设备 FFmpeg 上重测非静音。
     */
    private fun buildTier2Graph(
        head: List<String>,
        tail: List<String>,
        s: AudioSettings,
        cell: MatrixCell,
        streamKind: AudioStreamKind,
        irPath: String,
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
        val reverbMs = AudioSettings.REVERB_DELAY_MS[s.reverbDelay] ?: 0
        val predelayMs = cell.predelayMs + reverbMs
        if (reverbMs > 0) {
            notes += "reverb pre-delay +${reverbMs}ms added to matrix predelay: adelay=${predelayMs}ms"
        }
        val main = (head + "extrastereo=m=1.15").joinToString(",") + "[main]"
        val ir = "amovie=${escapeLavfiPath(irPath)},aresample=48000," +
            "aformat=channel_layouts=stereo,atrim=0:${fmt2(trimSec)}," +
            "asetpts=N/SR/TB,adelay=$predelayMs|$predelayMs[ir]"
        val wet = "[main][ir]afir=dry=${fmt2(cell.dry)}:wet=${fmt2(cell.wet)}" +
            ":irnorm=0:minp=$minp:maxp=$maxp"
        val out = (listOf(wet) + tail).joinToString(",")
        return "lavfi=[$main;$ir;$out]"
    }

    /**
     * Tier1 音乐厅 aecho：空间感基础档 × 音乐厅档位微调，再把混响延迟
     * （预延迟 +20/+60/+120ms）折进每个延迟节点。delays 四舍五入到整数 ms，
     * decays 封顶 0.95（现参数最大 0.35x1.3=0.455，封顶只是防未来改表爆掉）。
     * 注意：Tier2 的 dry/wet 数值绝不套到 aecho（不是同一物理量，规格 §三）。
     */
    private fun hallAecho(s: AudioSettings, space: String): String {
        val base = SPACE_BASE.getValue(space)
        val (delayScale, decayScale) = HALL_SCALE.getValue(s.concertHallLevel)
        val offsetMs = AudioSettings.REVERB_DELAY_MS[s.reverbDelay] ?: 0
        val delays = base.delaysMs.map { (it * delayScale).roundToInt() + offsetMs }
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

    /** 固定 2 位小数（dry/wet、in/out gain、IR 裁剪秒数，与规格表格写法一致）。 */
    private fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
}

