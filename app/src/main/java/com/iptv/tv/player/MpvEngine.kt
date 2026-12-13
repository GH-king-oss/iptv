package com.iptv.tv.player

import android.app.ActivityManager
import android.content.Context
import android.util.AttributeSet
import android.util.Log
import android.view.View
import com.iptv.tv.audio.AudioChainBuilder
import com.iptv.tv.audio.AudioStreamClassifier
import com.iptv.tv.audio.AudioStreamKind
import com.iptv.tv.audio.AudioTier
import com.iptv.tv.audio.EmbeddedIr
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.data.PictureSettings
// 注意：mpv 的包名以 Kotlin 关键字 is 开头，import 必须加反引号，否则 7:8 报语法错。
import `is`.xyz.mpv.BaseMPVView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * mpv 引擎（可切换）：libmpv 0.1.12（io.github.abdallahmehiz:mpv-android-lib），
 * AAR 已在 Maven Central 核实（67MB，含 4 个 ABI 的 libmpv.so；
 * app 只打包 arm64-v8a / armeabi-v7a / x86_64）。
 *
 * API 以 0.1.12 的 classes.jar 实测为准（2026-12-04 解包核对）：
 * - 单例 MPV：create(context)、command(Array<String>)、set/getPropertyString、
 *   attachSurface/detachSurface、destroy()；属性走 MPV.property（getPropertyString 等）。
 * - BaseMPVView：initialize(configDir, cacheDir)、initOptions()、getMpv()。
 * 若以后升级 mpv-android-lib 版本，只改这一个文件；Media3 仍是默认引擎，
 * mpv 出问题不影响 App 正常播。
 *
 * 画质增强（2026-12-06）：vo=gpu-next（glsl-shader-opts 只有 gpu-next 才认），
 * 老电视盒驱动建不起 gpu-next 时自动退回 vo=gpu + 预烘焙 CAS 文件，不用用户动手。
 * 着色器链固定：降噪 nlmeans → 超分 FSRCNNX/Anime4K → 锐化 CAS。
 * Anime4K 开自动关 AI 超分和降噪（Restore 自带降噪）；关 Anime4K 不自动恢复。
 * 4K 源（w>=3840 或 h>=2160）自动识别且不加载画质滤镜：超分/Anime4K、
 * CAS、去色带、S 形放大和 vf 全部不挂，插帧关；只保留色彩预设均衡器。
 * 面板手动改设置仍立即生效（本条流内用户意图优先），换台后重新按分辨率判定；
 * 存盘设置不被改写，面板仍显示用户保存值。回到非 4K 后按原后置流程恢复。
 */
class MpvEngine(private val appContext: Context) : PlayerEngine {
    override val name: String = "mpv"

    private var view: MpvView? = null
    private var onError: ((String) -> Unit)? = null
    private var aspect: AspectMode = AspectMode.ORIGINAL
    private var eofJob: Job? = null
    private var speedJob: Job? = null
    /** 换台看门狗：10 秒还不出画面就当播失败，报给 Controller 走自动试下一条线路。 */
    private var stallJob: Job? = null
    private var currentSpeed = 1.0
    /** 缓冲倍速看门狗决策（与 Media3 共用 BufferSpeedWatchdog，阈值见那边）。 */
    private val speedWatchdog = BufferSpeedWatchdog()
    /** 画质后置稳定看门狗（2026-12-12）：首帧出后等播放稳定再挂完整滤镜链。
     *  稳定 = 首帧已出 + 连续出帧约 3 秒 + 音频 time-pos 在走 + 丢帧少。
     *  只对 mpv 的新流加载起作用，手动改设置（面板）直接应用，不走这里。 */
    private var stabilityJob: Job? = null
    /** 这条流已经挂过完整滤镜链（看门狗已应用 / 面板手动改过），不再重复挂。 */
    private var filtersAppliedForUrl: String? = null
    /** 用户在本条流内手动改过画质：4K 自动不加载规则让位于当下手动选择，
     *  换台（load 新 url）时清空，下一条流重新自动判定。 */
    private var manualPictureOverrideUrl: String? = null
    /** 上次自动应用时是否为 4K：流中途分辨率跨过 4K 门槛时据此纠正滤镜状态。 */
    private var lastAutoPicture4k: Boolean? = null
    /** 4K 自动不加载滤镜的日志节流：每条流只记一次。 */
    private var logged4kNoFilterUrl: String? = null
    /** 默认 mpv 启动失败回调：首帧看门狗在控制器那层，引擎创建/加载抛错时
     *  这里不直接回调（控制器包住了 ensureEngine），只留接口给控制器转发。 */
    private var onMpvStartupTimeout: (() -> Unit)? = null
    private var eofReportedFor: String? = null
    private var currentUrl: String? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** 画质增强当前设置（面板改动即生效、AppStore 自动保存）。 */
    private var picSettings: PictureSettings = PictureSettings()
    /** 音效当前设置（面板改动即生效、AppStore 自动保存）。 */
    private var audioSettings: AudioSettings = AudioSettings()
    /** 环绕输出探测：输出设备能不能真正出多声道（5.1 回音壁/音响），null=还没探出来。
     * 第一次开环绕时先按能上混假定（pan 5.1），1.5 秒后读 audio-out-params/channel-count：
     * >2 真出多声道，保持上混；=2 是立体声设备（上混会被混回立体声、白费），改成立体声加宽。
     * 读不到（还没在播）就不改，下次重应用时再探。按实例缓存，换台不重探；
     * 新建实例（切引擎/重置）重新探，换输出设备能被拾到。 */
    private var surroundMultichannel: Boolean? = null
    private var surroundProbeJob: Job? = null
    /** 按住对比：true 时临时显示原片（全部增强关闭），松开恢复 picSettings。 */
    private var compareOriginal: Boolean = false
    /** vo 兜底标记：gpu-next 建不起来时退回 vo=gpu，CAS 改用预烘焙文件。 */
    private var voFallback: Boolean = false
    /** 上次链里实际用的 CAS 文件：诊断里显示，vo=gpu 时是预烘焙文件。 */
    private var lastCasFile: String = "?"
    /** HDR 条件配置是否已生效：切回 SDR 频道时要把参数复位回 auto。 */
    private var hdrProfileActive: Boolean = false
    private var shadersCopied: Boolean = false

    /** D 斜杠焦点款同款思路：mpv 画面层就是一个 SurfaceView，选项在 initOptions 里定死。 */
    private inner class MpvView(context: Context, private val fallback: Boolean = false) :
        BaseMPVView(context, null as AttributeSet?) {
        override fun initOptions() {
            // setOptionString 是 MPV 的方法（0.1.12 javap 实测），不在 BaseMPVView 上。
            // vo=gpu-next：glsl-shader-opts（CAS 锐度可调）只有 gpu-next 才认，
            // vo=gpu 下调了也没用。老盒子驱动建不起 gpu-next 时走 fallback=vo=gpu。
            mpv.setOptionString("vo", if (fallback) "gpu" else "gpu-next")
            mpv.setOptionString("gpu-api", "opengl")
            mpv.setOptionString("gpu-context", "android")
            // mpv 日志：着色器编译失败只写日志不报错，靠日志定位“挂上了但没执行”。
            // 写到 files/mpv/mpv.log，vo 模块详细级；诊断里读尾巴。
            appContext.filesDir.resolve("mpv").mkdirs()
            mpv.setOptionString("log-file", appContext.filesDir.resolve("mpv/mpv.log").absolutePath)
            mpv.setOptionString("msg-level", "vo=v")
            // 硬解换成 mediacodec-copy：直接 mediacodec 在切台重配解码器时
            // 容易在部分机型上崩（native 层，Kotlin 抓不住），copy 模式多一次拷
            // 贝但稳得多，切台不闪退；解不了的自动回落软解。
            mpv.setOptionString("hwdec", "mediacodec-copy")
            // 0.41 新的无 JNI AAudio 后端优先，个别设备不支持时自动往后试。
            mpv.setOptionString("ao", "aaudio,audiotrack,opensles")
            mpv.setOptionString("cache", "yes")
            // 直播默认 display-vdrop（不插帧、不改速）；运动补偿是另外的手动开关。
            mpv.setOptionString("video-sync", "display-vdrop")
            // 缩放器：弱设备/手机用 spline36（省电不糊），dscale 固定 mitchell，
            // cscale 固定 spline36；antiring 0.6 压振铃。
            mpv.setOptionString("scale", "spline36")
            mpv.setOptionString("dscale", "mitchell")
            mpv.setOptionString("cscale", "spline36")
            mpv.setOptionString("scale-antiring", "0.7")
            mpv.setOptionString("dither-depth", "auto")
            mpv.setOptionString("temporal-dither", "yes")
            mpv.setOptionString("video-latency-hacks", "yes")
            mpv.setOptionString("blend-subtitles", "video")
            mpv.setOptionString("audio-pitch-correction", "yes") // 变速时声音不变调
            // 缓冲（2026-12-06 定稿）：cache-secs=10、demuxer-max-bytes=64MiB、
            // readahead=10 秒、network-timeout=10 秒；demuxer-max-back-bytes
            // 保持默认——用户要暂停/时移，置 0 会断了回看。
            mpv.setOptionString("demuxer-max-bytes", "67108864")
            mpv.setOptionString("cache-secs", "10")
            mpv.setOptionString("demuxer-readahead-secs", "10")
            mpv.setOptionString("network-timeout", "10")
            mpv.setOptionString("keep-open", "no")
            // 无后缀 HLS（如凤凰卫视 fhzw）：分片地址也没有后缀，ffmpeg 的 HLS 解复用
            // 默认挑格式，无后缀分片直接拒掉。只关 extension_picky 即可（ffprobe
            // 实测单用它就能播）；别加 allowed_segment_extensions，那是 ffmpeg 7.0
            // 才有的新选项，mpv 0.1.12 带的老 ffmpeg 不认，整个设置会失效。
            mpv.setOptionString("demuxer-lavf-o", "extension_picky=0")
        }

        // BaseMPVView 的另外两个抽象方法：初始化后选项、属性观察。
        // 本引擎不需要（播完检测用轮询 getPropertyString），空实现即可。
        override fun postInitOptions() {}
        override fun observeProperties() {}
    }

    private var surfaceReady = false
    private var pendingUrl: String? = null
    private var waiterJob: Job? = null

    /** surface 没好之前不 loadfile（mpv 没 surface 时 loadfile 会失败）。
     * 注意：这里故意不用重写 surfaceCreated（BaseMPVView 没把它标 open），
     * 改用贴上窗口监听 + holder.surface.isValid 判断。 */
    private fun flushPending() {
        val url = pendingUrl ?: return
        val v = view ?: return
        if (!surfaceReady) return
        if (v.holder.surface?.isValid != true) return
        pendingUrl = null
        waiterJob?.cancel()
        // command 是 String 变参（0.1.12 javap 实测），直接传多个字符串，别包 arrayOf。
        // 防崩溃：mpv 调用抛异常不闪退，报给控制器走重连/切引擎。
        // 画质后置（2026-12-12）：先只上轻量设置（色彩 + 插帧），重滤镜
        // （去色带/锐化/S 形/超分着色器）等播放稳定了再挂，首帧不被 shader 编译拖死。
        runCatching {
            loadfile(v, url)
            v.mpv.setPropertyString("pause", "no")
            v.mpv.setPropertyString("speed", "1")
            applyPlainPictureSettings()
            applyAudioSettingsNow()
            scheduleStreamKindRecheck()
        }.onFailure { e ->
            onError?.invoke("mpv 调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
        currentSpeed = 1.0
        startEofWatch()
        startSpeedWatch()
        startStallWatch(url)
        startStabilityWatch(url)
    }

    /**
     * 无后缀的直播地址（如 http://cc.123.rr.kg/163189/fhzw，凤凰卫视）：
     * mpv 靠后缀和 Content-Type 猜格式，没后缀 + text/plain 就认不出是 HLS。
     * 这类地址基本都是 HLS，直接指定 demuxer=hls；有后缀的走默认探测。
     */
    private fun loadfile(v: MpvView, url: String) {
        // 先 stop：把上一个卡死的拉流强制断开，否则新的 loadfile 可能排在它后面一直等不到执行。
        runCatching { v.mpv.command("stop") }
        val path = url.substringBefore("?").substringAfterLast("/")
        val hasKnownSuffix = path.contains(".") &&
            KNOWN_SUFFIXES.any { path.endsWith(it, ignoreCase = true) }
        if (hasKnownSuffix) {
            v.mpv.command("loadfile", url, "replace")
        } else {
            // 无后缀 HLS：loadfile 时直接带参数，强制 lavf 用 HLS 解复用并关掉
            // 后缀检查。参数跟着这次播放走，不依赖全局 demuxer-lavf-o 有没有生效。
            v.mpv.command("loadfile", url, "replace", "demuxer-lavf-format=hls,demuxer-lavf-o=extension_picky=0")
        }
    }

    private fun waitForSurface() {
        waiterJob?.cancel()
        waiterJob = scope.launch {
            repeat(50) { // 最多等 5 秒
                delay(100)
                flushPending()
                if (pendingUrl == null) return@launch
            }
        }
    }

    override fun createView(context: Context): View {
        if (view == null) {
            // 每次建 view 清空旧 mpv 日志，诊断读到的就是这次启动的记录。
            runCatching { context.filesDir.resolve("mpv/mpv.log").delete() }
            // gpu-next 建不起来（老电视盒驱动）就自动退回 vo=gpu + 预烘焙 CAS，
            // 不用用户动手；重试前把失败的 view 丢掉。
            val created = runCatching {
                MpvView(context).also {
                    it.initialize(
                        context.filesDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                        context.cacheDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                    )
                }
            }.getOrElse {
                voFallback = true
                MpvView(context, fallback = true).also {
                    it.initialize(
                        context.filesDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                        context.cacheDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                    )
                }
            }
            view = created.also {
                it.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        surfaceReady = true
                        flushPending()
                    }

                    override fun onViewDetachedFromWindow(v: View) {
                        surfaceReady = false
                    }
                })
                applyAspect()
            }
        }
        return view!!
    }

    override fun load(url: String) {
        currentUrl = url
        eofReportedFor = null
        // 新流：完整滤镜链还没挂过，稳定看门狗要重起；旧的取消，免得对新台误触发。
        // 上一条流的手动覆盖与 4K 判定一并清空，本条流重新自动识别分辨率。
        filtersAppliedForUrl = null
        manualPictureOverrideUrl = null
        lastAutoPicture4k = null
        logged4kNoFilterUrl = null
        stabilityJob?.cancel()
        // 手动换台优先：立刻取消上一个台的看门狗，旧的定时器不会再对新台误报。
        stallJob?.cancel()
        val v = view
        if (v == null || !surfaceReady || v.holder.surface?.isValid != true) {
            // View 还没贴上窗口或 surface 还没好：先记下来，等好再播
            pendingUrl = url
            waitForSurface()
            return
        }
        // 防崩溃：mpv 调用抛异常不闪退，报给控制器走重连/切引擎。
        // 画质后置（2026-12-12）：先只上轻量设置（色彩 + 插帧），重滤镜
        // 等播放稳定了再挂，首帧不被 shader 编译拖死。
        runCatching {
            loadfile(v, url)
            v.mpv.setPropertyString("pause", "no")
            v.mpv.setPropertyString("speed", "1")
            applyPlainPictureSettings()
            applyAudioSettingsNow()
            scheduleStreamKindRecheck()
        }.onFailure { e ->
            onError?.invoke("mpv 调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
        currentSpeed = 1.0
        startEofWatch()
        startSpeedWatch()
        startStallWatch(url)
        startStabilityWatch(url)
    }

    override fun play() {
        runCatching { view?.mpv?.setPropertyString("pause", "no") }
    }

    override fun pause() {
        runCatching { view?.mpv?.setPropertyString("pause", "yes") }
    }

    override fun seekTo(positionMs: Long) {
        // 回看：时移源上按绝对时间跳（单位秒）
        runCatching { view?.mpv?.command("seek", (positionMs / 1000.0).toString(), "absolute") }
    }

    override fun setAspect(mode: AspectMode) {
        aspect = mode
        applyAspect()
    }

    private fun applyAspect() {
        // 读不到 mpv（刚销毁）就跳过，别崩。
        // 原始：不改比例、不裁切；16:9/4:3：强制指定比例；铺满：原比例 + panscan=1
        // 充满屏幕（裁掉溢出）；拉伸：比例改成屏幕比例，忽略原比例直接拉满。
        runCatching {
            val mpv = view?.mpv ?: return@runCatching
            when (aspect) {
                AspectMode.ORIGINAL -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyString("panscan", "0")
                }
                AspectMode.FILL_16_9 -> {
                    mpv.setPropertyString("video-aspect-override", "16:9")
                    mpv.setPropertyString("panscan", "0")
                }
                AspectMode.RATIO_4_3 -> {
                    mpv.setPropertyString("video-aspect-override", "4:3")
                    mpv.setPropertyString("panscan", "0")
                }
                AspectMode.FILL -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyString("panscan", "1")
                }
                AspectMode.STRETCH -> {
                    mpv.setPropertyString("video-aspect-override", displayAspectRatio())
                    mpv.setPropertyString("panscan", "0")
                }
            }
        }
    }

    /** 屏幕比例（宽/高，小数）：拉伸模式用它把画面直接拉满屏。 */
    private fun displayAspectRatio(): String {
        val dm = appContext.resources.displayMetrics
        val ratio = dm.widthPixels.toFloat() / dm.heightPixels.coerceAtLeast(1).toFloat()
        return "%.4f".format(ratio)
    }

    // ---------- 画质增强 ----------

    /** APK 里 assets/shaders 下的着色器文件（首次用时拷到 mpv 配置目录）。 */
    private val SHADER_ASSETS = listOf(
        "shaders/FSRCNNX_x2_8-0-4-1.glsl",
        "shaders/FSRCNNX_x2_16-0-4-1.glsl",
        "shaders/KrigBilateral.glsl",
        "shaders/ravu-lite-ar-r4.glsl",
        "shaders/ArtCNN_C4F16_DS.glsl",
        "shaders/nlmeans_weak.glsl",
        "shaders/nlmeans_medium.glsl",
        "shaders/nlmeans_strong.glsl",
        "shaders/CAS.glsl",
        "shaders/CAS_0.3.glsl",
        "shaders/CAS_0.5.glsl",
        "shaders/CAS_0.8.glsl",
        "shaders/CAS_1.0.glsl",
        "shaders/anime4k/Anime4K_Clamp_Highlights.glsl",
        "shaders/anime4k/Anime4K_Restore_CNN_M.glsl",
        "shaders/anime4k/Anime4K_Restore_CNN_Soft_M.glsl",
        "shaders/anime4k/Anime4K_Upscale_CNN_x2_M.glsl",
        "shaders/anime4k/Anime4K_Upscale_CNN_x2_S.glsl",
        "shaders/anime4k/Anime4K_AutoDownscalePre_x2.glsl",
        "shaders/anime4k/Anime4K_AutoDownscalePre_x4.glsl",
        "shaders/anime4k/Anime4K_Upscale_Denoise_CNN_x2_M.glsl",
    )

    private fun shaderDir() = appContext.filesDir.resolve("mpv/shaders").apply { mkdirs() }

    private fun ensureShadersCopied() {
        if (shadersCopied) return
        shadersCopied = true
        val dir = shaderDir()
        // 版本文件：着色器更新后改这个号，App 下次启动会重新拷一遍。
        val versionFile = dir.resolve("version.txt")
        if (versionFile.exists() && versionFile.readText().trim() == SHADER_VERSION) return
        for (asset in SHADER_ASSETS) {
            val dest = dir.resolve(asset.substringAfterLast("/"))
            runCatching {
                appContext.assets.open(asset).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
        runCatching { versionFile.writeText(SHADER_VERSION) }
    }

    private fun shaderPath(name: String): String = shaderDir().resolve(name).absolutePath

    /** 面板手动改设置：立刻应用，不走画质后置的等待（用户点了就要马上看到效果）。
     * 同时取消还没跑完的稳定看门狗（新设置已经上了，不用它再挂一遍），
     * 并记下这条流已挂过完整链，免得看门狗稍后又重复应用。 */
    override fun applyPictureSettings(settings: PictureSettings) {
        // 只有设置值真的变了才算面板手动改动。设置流初次发射、打开面板、
        // 刷新诊断都会同值重走这个入口，不能误记成手动覆盖而绕过 4K 规则。
        val changed = settings != picSettings
        picSettings = settings
        stabilityJob?.cancel()
        filtersAppliedForUrl = currentUrl
        // 面板手动改动是用户当下意图：即使当前是 4K，也按旧行为立即应用
        // （超分仍按原 4K 规则旁路，CAS/去色带/S 形可手动加载）；
        // 只在本条流内有效，换台后自动 4K 不加载规则重新生效。
        if (changed) manualPictureOverrideUrl = currentUrl
        applyPictureSettingsNow(
            manualOverride = changed ||
                (currentUrl != null && manualPictureOverrideUrl == currentUrl)
        )
    }

    /** 只播种不应用（2026-12-13）：控制器建好新实例后、load 之前喂当前
     *  设置。只换内部 picSettings，不挂链、不取消稳定看门狗、不标记
     *  已挂链——load 的轻量先行和稳定后完整链自然读到这份设置，
     *  画质后置时序一字不变，手动关掉的重链不会复活。 */
    override fun seedPictureSettings(settings: PictureSettings) {
        picSettings = settings
    }

    // ---------- 音效 V1.2 ----------

    /** V1.2 音效下发状态：已解析层级（ViewModel 按渲染模式+探测+内存解析）、
     *  直播/点播分类、上次实际生效层级（判断要不要走静音切换序列）、
     *  Tier2 本实例探测状态（null=没测过，测过就不再测，结果回调 ViewModel 缓存）。 */
    private var audioTier: AudioTier = AudioTier.TIER1
    private var audioStreamKind: AudioStreamKind = AudioStreamKind.LIVE
    private var lastAudioTierUsed: AudioTier? = null
    private var tier2ProbePassedLocal: Boolean? = null
    private var tier2ProbeJob: Job? = null
    /** 殿堂级 Phase 1/2：Tier1 并联图（asplit/amix）探测状态
     *  （null=没测过，true=已确认接受，false=已被拒、改串行回退链）。
     *  Phase 2 起跨实例/版本持久化：同版本缓存结论由 ViewModel 经
     *  setAudioTier1ParallelProbeCached 喂入（false 直接串行、不重探），
     *  现场探测结果经 onAudioTier1ParallelProbe 回调 ViewModel 存盘。 */
    private var tier1ParallelPassedLocal: Boolean? = null
    private var tier1ParallelProbeJob: Job? = null
    /** 老设备标志缓存（总内存 <2GB）：首次构建时读一次，之后复用。 */
    private var lowEndDeviceCached: Boolean? = null
    private var audioUnmuteJob: Job? = null
    private var audioMutedBySwitch = false
    private var onAudioStreamKind: ((AudioStreamKind) -> Unit)? = null
    private var onAudioTier2Probe: ((Boolean) -> Unit)? = null
    private var onAudioTier1ParallelProbe: ((Boolean) -> Unit)? = null
    private var irAssetsCopied = false

    override fun setOnAudioStreamKind(cb: ((AudioStreamKind) -> Unit)?) {
        onAudioStreamKind = cb
    }

    override fun setOnAudioTier2Probe(cb: ((Boolean) -> Unit)?) {
        onAudioTier2Probe = cb
    }

    override fun setOnAudioTier1ParallelProbe(cb: ((Boolean) -> Unit)?) {
        onAudioTier1ParallelProbe = cb
    }

    /** 同版本缓存结论喂入（殿堂级 Phase 2）：只在还没测过时采纳，绝不覆盖
     *  本实例现场探测结论。缓存读出晚于首次下发时（已按并联图下发），
     *  喂到 false 立刻串行重下发（只改 af/audio-delay，不重载视频），
     *  并取消在跑的现场探测（结论已有，不必再测）。 */
    override fun setAudioTier1ParallelProbeCached(passed: Boolean?) {
        if (passed == null || tier1ParallelPassedLocal != null) return
        tier1ParallelPassedLocal = passed
        tier1ParallelProbeJob?.cancel()
        Log.d("MpvEngine", "tier1 parallel probe cached=$passed (same version, no re-probe)")
        if (!passed && view?.mpv != null) applyAudioSettingsNow()
    }

    override fun applyAudioSettings(settings: AudioSettings) {
        // 旧入口（无层级/分类）：按 Tier1 + 直播安全下发，保证旧调用方行为不变。
        audioSettings = settings
        audioTier = AudioTier.TIER1
        applyAudioSettingsNow()
    }

    override fun applyAudioSettings(
        settings: AudioSettings,
        tier: AudioTier,
        streamKind: AudioStreamKind,
    ) {
        audioSettings = settings
        audioTier = tier
        audioStreamKind = streamKind
        applyAudioSettingsNow()
    }

    /**
     * 把当前音效设置应用到 mpv（V1.2）：AudioChainBuilder 构建完整链，
     * af 与 audio-delay 同步下发（链非空 -0.01s 补偿限幅器延迟，直通 0）。
     * 硬规则：只改 af / audio-delay（+层级切换时的 mute），绝不 loadfile、
     * 不重建 vo、不重贴 surface——改音效不重载视频。
     * 换台、切引擎新建实例后也要重应用（mpv 新实例不保留旧滤镜，见 load/flushPending）。
     * 环绕按输出声道数走：已探出多声道才真上混 5.1；立体声（或还没探出来）先按上混上，
     * 探出来是立体声再改加宽——见 scheduleSurroundProbe（原有行为保留）。
     *
     * 静音切换序列（规格 §二 5 步，适配版）：只有实际层级在 Tier1↔Tier2 之间
     * 真切换时才 mute=yes → 下发 af/audio-delay → 等 200ms → mute=no，防卷积图
     * 重建的爆音。滑杆/选项的日常改动层级不变，直接下发不静音，保证跟手；
     * 全关↔Tier1 也不静音（单链增删无爆音风险，静音反而像卡顿）。
     */
    private fun applyAudioSettingsNow() {
        val mpv = view?.mpv ?: return
        // 下发前先用 mpv 当前 duration/seekable 刷新分类（读不到就保留上次分类，
        // 默认 LIVE 直播安全）；分类变了上报 ViewModel（面板远场提示靠它）。
        refreshStreamKind()
        runCatching {
            val outChannels = when (surroundMultichannel) {
                true -> 6   // 已探出多声道：真上混
                false -> 2  // 已探出立体声：加宽
                null -> 6   // 还没探出来：先上混，让探测读输出来定
            }
            // Tier2 本实例已确认失败：直接按 Tier1 构建，绝不再下发 afir 链。
            val wantTier = if (audioTier == AudioTier.TIER2 && tier2ProbePassedLocal == false) {
                AudioTier.TIER1
            } else audioTier
            val irPath = if (wantTier == AudioTier.TIER2) resolveIrPath() else null
            val result = AudioChainBuilder.build(
                audioSettings, audioStreamKind, wantTier, irPath, outChannels,
                lowEndDevice = isLowEndDevice(),
                tier1ParallelFallback = tier1ParallelPassedLocal == false,
            )
            val tierSwitch = (lastAudioTierUsed == AudioTier.TIER1 && result.tierUsed == AudioTier.TIER2) ||
                (lastAudioTierUsed == AudioTier.TIER2 && result.tierUsed == AudioTier.TIER1)
            if (tierSwitch) {
                audioUnmuteJob?.cancel()
                runCatching { mpv.setPropertyString("mute", "yes") }
                audioMutedBySwitch = true
            }
            mpv.setPropertyString("af", result.afString)
            mpv.setPropertyString("audio-delay", result.audioDelaySec.toString())
            if (tierSwitch) {
                audioUnmuteJob = scope.launch {
                    delay(200)
                    runCatching { view?.mpv?.setPropertyString("mute", "no") }
                    audioMutedBySwitch = false
                }
            }
            lastAudioTierUsed = result.tierUsed
            // 音频只改 af/audio-delay 属性：不 loadfile、不重建 vo、不重贴 surface、不碰视频层。
            // 这行日志供 logcat 验证——切音频/改音效时视频层没有重建。
            Log.d(
                "MpvEngine",
                "applyAudio: tier=${result.tierUsed} kind=$audioStreamKind " +
                    "gain=${result.finalGainDb}dB delay=${result.audioDelaySec} notes=${result.notes} " +
                    "af chain updated, video layer untouched (no loadfile, no vo rebuild, no surface re-attach)",
            )
            // Tier2 链已下发且本实例还没测过：现场探测 mpv 是否真接受了 afir 图。
            if (result.tierUsed == AudioTier.TIER2 && tier2ProbePassedLocal == null) {
                scheduleTier2Probe()
            }
            // Tier1 并联图已下发且本实例还没测过：现场探测 asplit/amix 是否被接受；
            // 被拒则置回退标志重建串行链（见 scheduleTier1ParallelProbe）。
            if (result.tierUsed == AudioTier.TIER1 && result.afString.contains("asplit") &&
                tier1ParallelPassedLocal == null
            ) {
                scheduleTier1ParallelProbe()
            }
            surroundProbeJob?.cancel()
            if (audioSettings.surroundLevel != "OFF" && surroundMultichannel == null) {
                scheduleSurroundProbe()
            }
        }
    }

    /**
     * Tier2 现场探测（规格 §二的工程化落地，诚实版）：
     * 下发 afir 链后等 300ms 读回 af 属性，读回里含 afir = mpv 接受了卷积图；
     * 读回为空/不含 afir/读不到 = 被拒，立刻按 Tier1 重建下发（绝不留静音链），
     * 结果回调 ViewModel 缓存（同版本不再测）。IR 缺失时核心已自动降 Tier1，
     * 根本走不到这里，也不会误记探测失败。
     * 局限（必须真机验证）：这只能证明图被接受，不能证明输出非静音——规格 §二
     * 的 RMS 非静音实测在这里做不到（没有音频电平回读通道）。若 afir 被接受
     * 但实际静音（amovie 读 IR 失败等），本探测发现不了，靠用户真机听感确认；
     * 有任何怀疑（读回异常）一律按失败降 Tier1，宁可没卷积不可没声音。
     */
    private fun scheduleTier2Probe() {
        tier2ProbeJob?.cancel()
        tier2ProbeJob = scope.launch {
            delay(300)
            if (tier2ProbePassedLocal != null) return@launch
            val mpv = view?.mpv ?: return@launch
            val readback = runCatching { mpv.getPropertyString("af") }.getOrNull()
            if (readback != null && readback.contains("afir")) {
                tier2ProbePassedLocal = true
                Log.d("MpvEngine", "tier2 probe PASS: af readback contains afir")
                onAudioTier2Probe?.invoke(true)
            } else {
                tier2ProbePassedLocal = false
                Log.d("MpvEngine", "tier2 probe FAIL: af readback='$readback', falling back to Tier1")
                onAudioTier2Probe?.invoke(false)
                // 立刻降 Tier1 重下发：applyAudioSettingsNow 里 wantTier 已被本地
                // 失败标记压到 Tier1，且层级 Tier2→Tier1 会走静音切换序列防爆音。
                applyAudioSettingsNow()
            }
        }
    }

    /**
     * Tier1 并联图现场探测（殿堂级 Phase 1，与 Tier2 探测同构）：
     * 下发 asplit/amix 并联链后等 300ms 读回 af 属性，读回含 asplit 且含
     * amix = mpv 接受了并联图；读回为空/缺任一/读不到 = 被拒，置
     * tier1ParallelPassedLocal=false 并立刻按串行回退链重建下发
     * （applyAudioSettingsNow 读该标志传 tier1ParallelFallback=true），
     * 绝不留被拒的图。局限同 Tier2 探测：只能证明图被接受，不能证明
     * 输出电平正常，靠用户真机听感确认；有怀疑一律按失败回退串行。
     */
    private fun scheduleTier1ParallelProbe() {
        tier1ParallelProbeJob?.cancel()
        tier1ParallelProbeJob = scope.launch {
            delay(300)
            if (tier1ParallelPassedLocal != null) return@launch
            val mpv = view?.mpv ?: return@launch
            val readback = runCatching { mpv.getPropertyString("af") }.getOrNull()
            if (readback != null && readback.contains("asplit") && readback.contains("amix")) {
                tier1ParallelPassedLocal = true
                Log.d("MpvEngine", "tier1 parallel probe PASS: af readback contains asplit/amix")
                onAudioTier1ParallelProbe?.invoke(true)
            } else {
                tier1ParallelPassedLocal = false
                Log.d(
                    "MpvEngine",
                    "tier1 parallel probe FAIL: af readback='$readback', falling back to serial chain",
                )
                onAudioTier1ParallelProbe?.invoke(false)
                applyAudioSettingsNow()
            }
        }
    }

    /**
     * 老设备判定（殿堂级 Phase 1）：总内存 <2GB 视为低配，通用 EQ 缩减为
     * 6 段。与 ViewModel 的 AUTO Tier2 内存门槛（>=2GB）同一信号、同一界线；
     * 读不到内存信息时按低配处理（宁可少两段 EQ，不冒老盒子卡顿风险）。
     * 结果缓存，本实例只读一次。
     */
    private fun isLowEndDevice(): Boolean {
        val cached = lowEndDeviceCached
        if (cached != null) return cached
        val totalMem = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(0L)
        val lowEnd = totalMem < 2L * 1024 * 1024 * 1024
        lowEndDeviceCached = lowEnd
        Log.d("MpvEngine", "lowEndDevice=$lowEnd (totalMem=${totalMem / (1024 * 1024)}MB)")
        return lowEnd
    }

    /**
     * IR 文件选择（规格 §四）：供给顺序 ① assets/audio-ir/ 或用户自放的
     * 真实 IR（filesDir/audio-ir/ 下按空间感选近场 short_early.wav /
     * 中场 hall_mid.wav / 远场 hall_long.wav，选中的缺失退 hall_mid.wav）；
     * ② 内嵌真实 IR（EmbeddedIr：维也纳金色大厅 FLAC 一份服务三档，
     * 运行时 atrim 按预设裁剪尾音，首次 Tier2 需要时懒提取到
     * hall_mid.flac，71KB 毫秒级，不挡起播）；③ 都没有/提取失败返回 null，核心自动降 Tier1，
     * 绝不静音。旧版运行时合成的粉红噪声 IR 已移除：桌面实测其卷积
     * 输出比真实 IR 低约 50dB（afir 增益模型对噪声型 IR 压制极重），
     * 作兜底等于近乎静音的 Tier2，比降 Tier1 更危险；残留的合成文件
     * 由 cleanupLegacySyntheticIr 清掉，防其遮挡内嵌真实 IR。
     */
    private fun resolveIrPath(): String? {
        ensureIrAssetsCopied()
        val dir = appContext.filesDir.resolve("audio-ir")
        cleanupLegacySyntheticIr(dir)
        val preferred = when (audioSettings.spaceLevel) {
            "NEAR" -> "short_early.wav"
            "FAR" -> "hall_long.wav"
            else -> "hall_mid.wav"
        }
        for (name in listOf(preferred, "hall_mid.wav").distinct()) {
            val f = dir.resolve(name)
            if (isUsableIr(f)) return f.absolutePath
        }
        if (ensureEmbeddedIrExtracted(dir)) {
            return dir.resolve(EmbeddedIr.FILE_NAME).absolutePath
        }
        return null
    }

    /**
     * IR 文件可用性：存在、可读、非半截（>1KB），且文件头是 WAV（RIFF）、
     * FLAC（fLaC）或 MP3（ID3 标签 / 帧同步字）。amovie 按内容探测格式，
     * 扩展名只是标注；文件头检查防半截文件被误判可用后让 amovie
     * 解码失败静音。
     */
    private fun isUsableIr(f: java.io.File): Boolean {
        if (!f.isFile || !f.canRead() || f.length() <= 1024L) return false
        val header = ByteArray(4)
        val read = runCatching { f.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (read < 3) return false
        val isWav = read == 4 && header.contentEquals("RIFF".toByteArray())
        val isFlac = read == 4 && header.contentEquals("fLaC".toByteArray())
        val isMp3 = (header[0] == 'I'.code.toByte() &&
            header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) ||
            (header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0)
        return isWav || isFlac || isMp3
    }

    /**
     * 把内嵌真实 IR 解码写到 filesDir/audio-ir/hall_mid.flac（缺失/损坏才写，
     * 已提取且可用直接返回）。先写临时文件再改名，避免中途被杀留半截文件。
     * 解码/写盘失败返回 false，调用方降 Tier1，绝不静音、绝不崩。
     */
    private fun ensureEmbeddedIrExtracted(dir: java.io.File): Boolean {
        val dest = dir.resolve(EmbeddedIr.FILE_NAME)
        if (isUsableIr(dest)) return true
        return runCatching {
            dir.mkdirs()
            val tmp = dir.resolve("${EmbeddedIr.FILE_NAME}.tmp")
            tmp.writeBytes(EmbeddedIr.irBytes())
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            val ok = isUsableIr(dest)
            if (ok) {
                Log.d(
                    "MpvEngine",
                    "embedded IR extracted: ${EmbeddedIr.FILE_NAME} (${EmbeddedIr.BYTE_COUNT} bytes)",
                )
            }
            ok
        }.getOrDefault(false)
    }

    /**
     * 清理旧版运行时合成 IR 的残留（标记文件 + 被标记的合成 wav）：
     * 合成 IR 卷积输出近乎静音（见 resolveIrPath 注释），且同名
     * hall_mid.wav 会遮挡内嵌真实 IR，必须清掉。无标记时直接返回，
     * 每次 resolveIrPath 调用的开销只是一次 isFile 检查。
     */
    private fun cleanupLegacySyntheticIr(dir: java.io.File) {
        val marker = dir.resolve(IR_SYNTHETIC_MARKER)
        if (!marker.isFile) return
        runCatching {
            marker.readLines().forEach { name ->
                val trimmed = name.trim()
                if (trimmed.isNotEmpty()) dir.resolve(trimmed).delete()
            }
            marker.delete()
            Log.d("MpvEngine", "legacy synthetic IR cleaned up (superseded by embedded real IR)")
        }
    }

    /**
     * APK assets/audio-ir/ 里的真实 IR 拷到 filesDir（将来供给立体声
     * 48kHz WAV IR 时走这里，优先级高于内嵌 IR）。只补缺失/损坏的，
     * 绝不覆盖已有可用文件（用户自放的同名文件优先）。原子写防半截。
     */
    private fun ensureIrAssetsCopied() {
        if (irAssetsCopied) return
        irAssetsCopied = true
        val dir = appContext.filesDir.resolve("audio-ir").apply { mkdirs() }
        val names = runCatching { appContext.assets.list("audio-ir") }.getOrNull() ?: return
        for (name in names) {
            val dest = dir.resolve(name)
            if (isUsableIr(dest)) continue
            runCatching {
                val tmp = dir.resolve("$name.tmp")
                appContext.assets.open("audio-ir/$name").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    /**
     * 读 mpv duration/seekable 刷新直播/点播分类：isLiveFlag 传 null
     * （mpv 没有可靠的直播标志，Media3 的 isCurrentMediaItemLive 本次未接，
     * 见 PlayerEngine.currentStreamIsLive 注释），只靠时长+可 seek 判断，
     * 证据不足分类器给 LIVE/UNKNOWN，都按直播安全档。属性读不到/解析不了
     * 就保留上次分类不乱跳。换台后 duration 可能晚到：load 后 2 秒再补读一次，
     * 分类变了就重下发链（IR 裁剪上限跟着变）并上报。
     */
    private fun refreshStreamKind() {
        val mpv = view?.mpv ?: return
        val duration = runCatching {
            mpv.getPropertyString("duration")?.toDoubleOrNull()
        }.getOrNull()
        val seekable = runCatching {
            when (mpv.getPropertyString("seekable")) {
                "yes" -> true
                "no" -> false
                else -> null
            }
        }.getOrNull()
        if (duration == null && seekable == null) return
        val kind = AudioStreamClassifier.classify(null, duration, seekable)
        if (kind != audioStreamKind) {
            audioStreamKind = kind
            onAudioStreamKind?.invoke(kind)
        }
    }

    /** 换台后补读分类：duration/seekable 常在 loadfile 后才有值，2 秒后补一次；
     *  分类变了重下发音效链（只改 af/audio-delay，不碰视频）。 */
    private fun scheduleStreamKindRecheck() {
        scope.launch {
            delay(2_000)
            val mpv = view?.mpv ?: return@launch
            val before = audioStreamKind
            refreshStreamKind()
            if (audioStreamKind != before) applyAudioSettingsNow()
        }
    }

    /** 探一次输出声道数：上混已上，输出仍是 2 声道就是立体声设备，改加宽。
     * 探的时候环绕必须还开着、且还没探出结果，否则这次探测作废（环绕已关时
     * 输出本来就是立体声，读了会误判成立体声设备）。读不到（还没在播）就不改，
     * 下次重应用时再探。 */
    private fun scheduleSurroundProbe() {
        surroundProbeJob?.cancel()
        surroundProbeJob = scope.launch {
            delay(1500)
            if (audioSettings.surroundLevel == "OFF" || surroundMultichannel != null) return@launch
            val mpv = view?.mpv ?: return@launch
            val outChannels = runCatching {
                mpv.getPropertyString("audio-out-params/channel-count")?.toIntOrNull()
            }.getOrNull() ?: 0
            if (outChannels > 2) {
                surroundMultichannel = true
            } else if (outChannels == 2) {
                surroundMultichannel = false
                applyAudioSettingsNow()
            }
            // 读不到（0/空）：不改，下次重应用时再探。
        }
    }

    override fun setCompareOriginal(showOriginal: Boolean) {
        compareOriginal = showOriginal
        // 松开对比时恢复到进入对比前的语义：本条流手动改过就恢复手动链，
        // 否则恢复自动判定（4K 仍不加载滤镜），不借对比开关绕过 4K 规则。
        applyPictureSettingsNow(
            manualOverride = currentUrl != null && manualPictureOverrideUrl == currentUrl
        )
    }

    /** 画质诊断：读回 mpv 实际持有的值 + 磁盘着色器文件，定位“设置写了但没效果”。
     * 着色器写失败时 mpv 只记日志不报错，面板上看不到，只能靠读回来确认。 */
    override fun pictureDiagnostics(): String {
        val mpv = view?.mpv
        val sb = StringBuilder()
        sb.append("引擎=mpv voFallback=$voFallback 对比原片=$compareOriginal\n")
        if (mpv == null) {
            sb.append("mpv view 为空（未建好）\n")
        } else {
            fun get(key: String) = runCatching { mpv.getPropertyString(key) }.getOrNull() ?: "?"
            sb.append("vo=${get("vo")} 分辨率=${get("video-params/w")}x${get("video-params/h")}\n")
            sb.append("亮度=${get("brightness")} 对比=${get("contrast")} 饱和=${get("saturation")} 伽马=${get("gamma")}\n")
            val shaders = get("glsl-shaders")
            sb.append("glsl-shaders=${if (shaders.length > 220) shaders.take(220) + "…" else shaders}\n")
            sb.append("glsl-shader-opts=${get("glsl-shader-opts")}\n")
            sb.append("CAS文件=$lastCasFile\n")
            sb.append("插帧=${get("interpolation")} 去色带=${get("deband")} S型=${get("sigmoid-upscaling")}\n")
            sb.append("缩放器=${get("scale")} vf=${get("vf")}\n")
        }
        val dir = shaderDir()
        val files = runCatching { dir.listFiles()?.toList().orEmpty() }.getOrNull().orEmpty()
        val names = files.map { it.name }.toSet()
        sb.append("着色器目录=${dir.absolutePath}\n")
        sb.append("文件数=${files.size} FSRCNNX8=${names.contains("FSRCNNX_x2_8-0-4-1.glsl")} FSRCNNX16=${names.contains("FSRCNNX_x2_16-0-4-1.glsl")} CAS=${names.contains("CAS.glsl")} nlmeans中=${names.contains("nlmeans_medium.glsl")}\n")
        sb.append("当前设置：超分=${picSettings.aiUpscale}/${picSettings.upscaleLevel} Anime4K=${picSettings.anime4k} 锐度=${picSettings.sharpness} 降噪=${picSettings.denoise} 色彩=${picSettings.colorPreset}\n")
        // mpv 日志尾巴：着色器编译失败只写日志，面板上看不到，靠这个定位。
        val logFile = appContext.filesDir.resolve("mpv/mpv.log")
        val logLines = runCatching {
            logFile.bufferedReader().lineSequence()
                .filter { l ->
                    l.contains("shader", ignoreCase = true) || l.contains("glsl", ignoreCase = true) ||
                    l.contains("error", ignoreCase = true) || l.contains("failed", ignoreCase = true)
                }.toList().takeLast(6)
        }.getOrNull().orEmpty()
        sb.append("mpv日志：\n")
        if (logLines.isEmpty()) sb.append("（无着色器相关行）")
        else logLines.forEach { sb.append(it.take(140)).append("\n") }
        return sb.toString()
    }

    /**
     * 画质后置的轻量先行版（2026-12-12）：只上不编译 shader 的设置——
     * 色彩预设（均衡器四项）和运动补偿开关。去色带 / 锐化 CAS / S 形放大 /
     * 超分着色器都不碰，vf 和 glsl-shaders 保持空，首帧最快出来。
     * 完整链等稳定看门狗确认播放稳定后再由 applyPictureSettingsNow() 一次挂上。
     */
    private fun applyPlainPictureSettings() {
        val mpv = view?.mpv ?: return
        val s = if (compareOriginal) PictureSettings() else picSettings
        // 色彩预设：mpv 原生均衡器，不编译 shader，随时可上。
        runCatching {
            val p = PictureSettings.COLOR_PRESETS[s.colorPreset] ?: PictureSettings.COLOR_PRESETS["ORIGINAL"]!!
            mpv.setPropertyString("brightness", p[0].toString())
            mpv.setPropertyString("contrast", p[1].toString())
            mpv.setPropertyString("saturation", p[2].toString())
            mpv.setPropertyString("gamma", p[3].toString())
        }
        // 运动补偿开关：只是 interpolation 属性，不编译 shader。
        runCatching {
            val w = runCatching { mpv.getPropertyString("video-params/w")?.toIntOrNull() }.getOrNull() ?: 0
            val h = runCatching { mpv.getPropertyString("video-params/h")?.toIntOrNull() }.getOrNull() ?: 0
            val is4K = w >= 3840 || h >= 2160
            mpv.setPropertyString("interpolation", if (s.memc && !is4K && !compareOriginal) "yes" else "no")
        }
        // 确保重滤镜是关的：新流 / 新实例上 vf 和着色器本来就是空的，
        // 这里显式清一遍，防止旧实例残留（切引擎复用实例时）。
        runCatching { mpv.setPropertyString("vf", "") }
        runCatching { mpv.setPropertyString("glsl-shaders", "") }
        // glsl-shader-opts 也清掉（CAS 强度参数），免得残留影响以后挂上的着色器。
        runCatching { mpv.setPropertyString("glsl-shader-opts", "") }
        runCatching { mpv.setPropertyString("deband", "no") }
        runCatching { mpv.setPropertyString("sigmoid-upscaling", "no") }
    }

    /**
     * 画质后置稳定看门狗（2026-12-12）：首帧出后等播放稳定，再一次性挂完整滤镜链。
     * 稳定判定（只用能稳定读到的信号）：
     *  1. 首帧已出：video-params/w > 0；
     *  2. 首帧后连续 5 秒（STABILITY_WINDOW_MS）；
     *  3. 音频在走：窗口前后 time-pos 增大了；
     *  4. 丢帧少：vo-drop-frame-count 在窗口内增长不超过 10 帧；读不到这个属性
     *     时跳过这一项（老设备 / vo=gpu 下可能没有），不因为读不到就不挂滤镜。
     * 稳定后静默挂一次完整链，不弹任何提示（2026-12-12：画质提示全去掉）。
     * 挂链抛错 → 清链退回普通 mpv，同样不弹提示，不回 Media3。
     * 每条流只挂一次（filtersAppliedForUrl）；换台 / 手动改设置会重置或取消它。
     */
    private fun startStabilityWatch(url: String) {
        stabilityJob?.cancel()
        stabilityJob = scope.launch {
            val mpv = view?.mpv ?: return@launch
            // 等首帧：video-params/w 出来才算有画面；最长等 8 秒（和控制器首帧看门狗
            // 同步），等不到就收手——控制器会走启动失败回退，这里不用重复报。
            var firstFrameAt = -1L
            var startTimePos: Double? = null
            var startDropCount: Long? = null
            val deadline = System.currentTimeMillis() + FIRST_FRAME_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                if (currentUrl != url) return@launch
                val w = runCatching { mpv.getPropertyString("video-params/w")?.toIntOrNull() }.getOrNull() ?: 0
                if (w > 0) {
                    firstFrameAt = System.currentTimeMillis()
                    startTimePos = runCatching { mpv.getPropertyString("time-pos")?.toDoubleOrNull() }.getOrNull()
                    startDropCount = runCatching { mpv.getPropertyString("vo-drop-frame-count")?.toLongOrNull() }.getOrNull()
                    break
                }
                delay(500)
            }
            if (firstFrameAt < 0) return@launch
            // 首帧后等一个稳定窗口，期间继续确认流没断（换台了就收手）。
            delay(STABILITY_WINDOW_MS)
            if (currentUrl != url) return@launch
            if (filtersAppliedForUrl == url) return@launch
            // 音频在走：窗口后 time-pos 比窗口前大了。
            val endTimePos = runCatching { mpv.getPropertyString("time-pos")?.toDoubleOrNull() }.getOrNull()
            val audioAdvancing = startTimePos != null && endTimePos != null && endTimePos > startTimePos
            // 丢帧少：窗口内 vo-drop-frame-count 增长不超过 10；读不到就跳过这一项。
            val endDropCount = runCatching { mpv.getPropertyString("vo-drop-frame-count")?.toLongOrNull() }.getOrNull()
            val dropsOk = if (startDropCount != null && endDropCount != null) {
                (endDropCount - startDropCount) <= MAX_DROPS_IN_WINDOW
            } else true
            // 音频没在走（暂停 / 死流）就不挂滤镜：留着普通 mpv，别在卡住的流上再折腾。
            if (!audioAdvancing || !dropsOk) return@launch
            if (currentUrl != url) return@launch
            if (filtersAppliedForUrl == url) return@launch
            // 稳定了：静默挂一次完整链，不弹提示。
            val applied = runCatching { applyPictureSettingsNow(manualOverride = false) }.isSuccess
            if (!applied) {
                clearFilterChain()
                return@launch
            }
            filtersAppliedForUrl = url
        }
    }

    /** 挂滤镜链失败的退路：把重滤镜全清掉，回到普通 mpv 继续播，不碰流、不回 Media3。
     * 色彩和插帧是轻量设置，留着不动（它们在 applyPlainPictureSettings 里已上好）。
     * glsl-shader-opts 也清掉（CAS 强度参数随链一起走）。 */
    private fun clearFilterChain() {
        val mpv = view?.mpv ?: return
        runCatching { mpv.setPropertyString("vf", "") }
        runCatching { mpv.setPropertyString("glsl-shaders", "") }
        runCatching { mpv.setPropertyString("glsl-shader-opts", "") }
        runCatching { mpv.setPropertyString("deband", "no") }
        runCatching { mpv.setPropertyString("sigmoid-upscaling", "no") }
        runCatching { mpv.setPropertyString("scale", "spline36") }
    }

    /** Anime4K v4.0.1 各模式的着色器链（文件名，按挂载顺序）。
     *  固定 Clamp_Highlights → Restore → Upscale，Clamp 在先。
     *  A·老动画：Restore_CNN_M（去模糊更强）；B·720p：Restore_CNN_Soft_M（线条更柔）；
     *  C·干净高清：源已经干净，不经过 Restore，只 Clamp + Upscale。
     *  Upscale 用 x2_M（v3.2 版——Anime4K v4.0.1 里 Upscale 本来就还是 v3.2，
     *  v4.0 只改了 Clamp 和 Restore）。没有 Deblur 文件，绝不上 v3.x Deblur_DoG。
     *  AutoDownscalePre / Upscale_Denoise 不在链里：直播源一般是 720p/1080i，
     *  不需要预降采样；Restore 自带降噪，不用 Denoise 版 Upscale。
     *  注意 ensureShadersCopied() 是按文件名平铺拷到 files/mpv/shaders/ 的，
     *  这里只给文件名即可。 */
    private fun anime4kShaderNames(mode: String): List<String> = when (mode) {
        "A" -> listOf(
            "Anime4K_Clamp_Highlights.glsl",
            "Anime4K_Restore_CNN_M.glsl",
            "Anime4K_Upscale_CNN_x2_M.glsl",
        )
        "B" -> listOf(
            "Anime4K_Clamp_Highlights.glsl",
            "Anime4K_Restore_CNN_Soft_M.glsl",
            "Anime4K_Upscale_CNN_x2_M.glsl",
        )
        "C" -> listOf(
            "Anime4K_Clamp_Highlights.glsl",
            "Anime4K_Upscale_CNN_x2_M.glsl",
        )
        else -> emptyList()
    }

    /** 诊断里显示的 Anime4K 链说明（配合 lastCasFile）。 */
    private fun anime4kChainLabel(mode: String): String = when (mode) {
        "A" -> "Clamp+Restore+Upscale"
        "B" -> "Clamp+RestoreSoft+Upscale"
        "C" -> "Clamp+Upscale"
        else -> ""
    }

    /**
     * 把当前画质设置应用到 mpv。链顺序固定：降噪 → 超分 → 锐化 CAS。
     * 按住对比时临时用全关设置。自动应用（manualOverride=false）识别到
     * 4K（w>=3840 或 h>=2160）时不加载任何画质滤镜：glsl-shaders、
     * glsl-shader-opts、vf 清空，去色带/S 形/插帧关；色彩预设均衡器保留。
     * 面板手动应用（manualOverride=true）保持旧行为并立即生效，只覆盖本条流。
     * video-params 刚换台时还读不到：轻量先行已清链，稳定看门狗在播放
     * 稳定后按实际分辨率自动判定（隔行/HDR/4K）。
     */
    private fun applyPictureSettingsNow(manualOverride: Boolean = false) {
        val mpv = view?.mpv ?: return
        ensureShadersCopied()
        // mpv 内部可能悄悄退回 vo=gpu（gpu-next 建不起来），app 的 voFallback
        // 只在建 view 失败时才置 true，察觉不到。每次应用设置前读回真实 vo 校准。
        if (!voFallback) {
            val actualVo = runCatching { mpv.getPropertyString("vo") }.getOrNull()
            if (actualVo == "gpu") voFallback = true
        }
        val s = if (compareOriginal) PictureSettings() else picSettings
        // 4K 判定：读不到分辨率（还没出画面）先按非 4K 处理，延时刷新会纠正。
        val w = runCatching { mpv.getPropertyString("video-params/w")?.toIntOrNull() }.getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyString("video-params/h")?.toIntOrNull() }.getOrNull() ?: 0
        val is4K = w >= 3840 || h >= 2160
        // 4K 自动不加载滤镜（2026-12-13 用户要求）：自动路径下 CAS/去色带/
        // S 形也不挂，不再只旁路超分。手动路径不走这里，用户当下选择优先；
        // 存盘设置与面板显示均不改写，换台后重新判定。
        val skipAllFiltersFor4k = is4K && !manualOverride && !compareOriginal
        if (!manualOverride && !compareOriginal) lastAutoPicture4k = is4K

        // 2026-12-07 #183：ArtCNN C4F16 DS 在 720x576 低分台闪退（compute shaders=0，
        // mpv vo=gpu 不支持计算着色器，一放大就崩）。改回 RAVU Lite + KrigBilateral
        //（#181 已验证在 720x576 稳定、不闪退、画面清楚）。ArtCNN 文件留在包里备用。
        // 2026-12-12：Anime4K 终于真的挂上了（之前面板能选 A/B/C，但这里从来没把
        // 着色器写进 glsl-shaders，选了等于没选）。Anime4K 优先于 AI 超分：面板选
        // A/B/C 时已自动关 aiUpscale，这里再强制一次，两个超分链绝不同时挂。
        // 链固定 Clamp_Highlights → Restore → Upscale（Clamp 在先），v4.0.1；
        // 没有 Deblur 文件，绝不上 v3.x Deblur_DoG。4K 照旧旁路整条超分链。
        // Anime4K 着色器是 //!HOOK 片段着色器（不是 //!COMPUTE），vo=gpu 下也能跑。
        // 2026-12-12：锐度改用 CAS 着色器，替代内置 unsharp（vf 不再挂锐化）。
        // 链顺序：超分（Anime4K 或 RAVU Lite + KrigBilateral）→ 锐化 CAS。
        // CAS 强度：vo=gpu-next 时用 CAS.glsl + glsl-shader-opts 调 Sharpness
        //（CAS 参数上限 1.0，面板最高就是 1.0）；vo=gpu 兜底时
        // glsl-shader-opts 不认，改用预烘焙文件（强度写死在文件里，取最近一档）。
        // 超分关且锐度关：glsl-shaders 清空。按住对比（原片）时都不挂。
        val anime4kOn = s.anime4k != "OFF" && !is4K && !compareOriginal
        val upscaleOn = s.aiUpscale && !is4K && !compareOriginal
        val sharpAmount = if (compareOriginal || skipAllFiltersFor4k) null
            else s.sharpness.toFloatOrNull()?.takeIf { it > 0f }
        val casStrength = sharpAmount?.coerceIn(0f, 1f)
        // CAS 着色器文件：gpu-next 用可调的 CAS.glsl，vo=gpu 兜底用预烘焙文件。
        val casShader: String? = when {
            sharpAmount == null -> null
            voFallback -> listOf(
                "CAS_0.3.glsl" to 0.3f,
                "CAS_0.5.glsl" to 0.5f,
                "CAS_0.8.glsl" to 0.8f,
                "CAS_1.0.glsl" to 1.0f,
            ).minByOrNull { kotlin.math.abs(it.second - sharpAmount) }!!.first
            else -> "CAS.glsl"
        }
        val casDesc = when {
            casShader == null -> ""
            voFallback -> "CAS $casShader"
            else -> "CAS Sharpness=$casStrength"
        }
        val shaderList = buildList {
            if (anime4kOn) {
                addAll(anime4kShaderNames(s.anime4k).map { shaderPath(it) })
            } else if (upscaleOn) {
                add(shaderPath("ravu-lite-ar-r4.glsl"))
                add(shaderPath("KrigBilateral.glsl"))
            }
            if (casShader != null) add(shaderPath(casShader))
        }
        runCatching {
            // 先写 opts 再挂着色器，首编译就用对参数；不用 CAS.glsl 时清空，
            // 免得残留参数影响以后挂上的着色器。vf 不再挂锐化，显式清掉
            // （旧版本 unsharp 的残留也一并清掉）。
            if (casShader == "CAS.glsl") {
                mpv.setPropertyString("glsl-shader-opts", "Sharpness=$casStrength")
            } else {
                mpv.setPropertyString("glsl-shader-opts", "")
            }
            mpv.setPropertyString("vf", "")
            if (shaderList.isEmpty()) {
                mpv.setPropertyString("glsl-shaders", "")
            } else {
                mpv.setPropertyString("glsl-shaders", shaderList[0])
                for (extra in shaderList.drop(1)) {
                    mpv.command("change-list", "glsl-shaders", "append", extra)
                }
            }
            mpv.setPropertyString("scale", "spline36")
        }
        lastCasFile = buildList {
            if (anime4kOn) add("Anime4K ${s.anime4k}（${anime4kChainLabel(s.anime4k)}）")
            else if (upscaleOn) add("RAVU Lite + KrigBilateral")
            if (casDesc.isNotEmpty()) add(casDesc)
        }.joinToString(" + ").ifEmpty { "无" }

        // 去色带（关=deband=no，其余按实际生效的 debandParams 给参数；解析失败
        // 回退到档位默认值）。
        runCatching {
            if (s.deband == "OFF" || compareOriginal || skipAllFiltersFor4k) {
                mpv.setPropertyString("deband", "no")
            } else {
                val p = PictureSettings.parseDebandParams(s.debandParams)
                    ?: PictureSettings.DEBAND_PARAMS[s.deband]
                    ?: PictureSettings.DEBAND_PARAMS["MEDIUM"]!!
                mpv.setPropertyString("deband", "yes")
                mpv.setPropertyString("deband-iterations", p[0].toString())
                mpv.setPropertyString("deband-threshold", p[1].toString())
                mpv.setPropertyString("deband-range", p[2].toString())
                mpv.setPropertyString("deband-grain", p[3].toString())
            }
        }
        // S 形放大（关=不改默认值，只在开时写死中心 0.75/斜率 6.5）。
        runCatching {
            if (s.sigmoid && !compareOriginal && !skipAllFiltersFor4k) {
                mpv.setPropertyString("sigmoid-upscaling", "yes")
                mpv.setPropertyString("sigmoid-center", "0.75")
                mpv.setPropertyString("sigmoid-slope", "6.5")
            } else {
                mpv.setPropertyString("sigmoid-upscaling", "no")
            }
        }
        // 色彩预设：mpv 原生均衡器（亮度/对比度/饱和度/伽马），不是 3D LUT。
        runCatching {
            val p = PictureSettings.COLOR_PRESETS[s.colorPreset] ?: PictureSettings.COLOR_PRESETS["ORIGINAL"]!!
            mpv.setPropertyString("brightness", p[0].toString())
            mpv.setPropertyString("contrast", p[1].toString())
            mpv.setPropertyString("saturation", p[2].toString())
            mpv.setPropertyString("gamma", p[3].toString())
        }
        // 运动补偿：mpv interpolation=yes 只是 tscale 插帧，不是真 MEMC，
        // 只给 24/25fps 电影用；直播/球赛默认 display-vdrop + 不插帧。
        // 4K 自动关插帧。
        runCatching {
            mpv.setPropertyString("interpolation", if (s.memc && !is4K && !compareOriginal) "yes" else "no")
        }
        applyConditionalProfiles()
        if (skipAllFiltersFor4k) {
            // 显式再清一遍：上一条非 4K 流的完整链、条件配置可能写入的
            // deinterlace 都不能残留到 4K 流。HDR 色调映射不是画质滤镜链，
            // 保留条件配置结果；色彩预设均衡器也保留（上面已应用）。
            runCatching { mpv.setPropertyString("vf", "") }
            runCatching { mpv.setPropertyString("glsl-shaders", "") }
            runCatching { mpv.setPropertyString("glsl-shader-opts", "") }
            runCatching { mpv.setPropertyString("deband", "no") }
            runCatching { mpv.setPropertyString("sigmoid-upscaling", "no") }
            runCatching { mpv.setPropertyString("interpolation", "no") }
            runCatching { mpv.setPropertyString("deinterlace", "no") }
            lastCasFile = "无（4K自动不加载滤镜）"
            if (logged4kNoFilterUrl != currentUrl) {
                logged4kNoFilterUrl = currentUrl
                Log.i(
                    "MpvEngine",
                    "4K auto no-filter: ${w}x${h}, glsl/vf/deband/sigmoid off, " +
                        "color preset kept, MEMC off, stored settings unchanged"
                )
            }
        }
    }

    /** 条件配置：隔行自动去隔行，HDR 自动转 SDR；切回 SDR 时把参数复位。 */
    private fun applyConditionalProfiles() {
        val mpv = view?.mpv ?: return
        runCatching {
            val interlaced = mpv.getPropertyString("video-frame-info/interlaced")
            mpv.setPropertyString("deinterlace", if (interlaced == "yes") "yes" else "no")
        }
        runCatching {
            val gamma = mpv.getPropertyString("video-params/gamma")
            if (gamma == "pq" || gamma == "hlg") {
                hdrProfileActive = true
                mpv.setPropertyString("target-prim", "bt.709")
                mpv.setPropertyString("target-trc", "bt.1886")
                mpv.setPropertyString("tone-mapping", "bt.2446a")
                mpv.setPropertyString("target-peak", "100")
                mpv.setPropertyString("hdr-compute-peak", "yes")
                // HDR 专属：高光峰值统计分位数 + 局部对比度恢复，只在 HDR 条件块里，
                // 8 档 SDR 色彩预设只改均衡器，绝不碰这些参数。
                mpv.setPropertyString("hdr-peak-percentile", "99.995")
                mpv.setPropertyString("hdr-contrast-recovery", "0.30")
            } else if (hdrProfileActive) {
                hdrProfileActive = false
                mpv.setPropertyString("target-prim", "auto")
                mpv.setPropertyString("target-trc", "auto")
                mpv.setPropertyString("tone-mapping", "auto")
                mpv.setPropertyString("target-peak", "auto")
                mpv.setPropertyString("hdr-compute-peak", "no")
                // 回 SDR 时把 HDR 参数复位到 mpv 默认值（和上面 HDR 分支的值相同，
                // 写出来是为了隔离：HDR 参数只属于这个条件块）。
                mpv.setPropertyString("hdr-peak-percentile", "99.995")
                mpv.setPropertyString("hdr-contrast-recovery", "0.30")
            }
        }
    }

    override fun streamInfo(): StreamInfo? {
        val mpv = view?.mpv ?: return null
        // 读属性失败（mpv 刚销毁等）就当没信息，别崩。
        val w = runCatching { mpv.getPropertyString("video-params/w")?.toIntOrNull() }.getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyString("video-params/h")?.toIntOrNull() }.getOrNull() ?: 0
        // 流中途分辨率跨过 4K 门槛（ABR 切档等）：借现有信息轮询的分辨率
        // 读数纠正，不新增定时器。只在自动链已应用、且用户本条流没手动
        // 覆盖时处理：升到 4K 立即清滤镜；降回非 4K 不立刻挂重链，重置
        // 稳定看门狗，仍等播放稳定 5 秒后按原后置流程恢复。
        val is4KNow = w >= 3840 || h >= 2160
        val lastAuto4k = lastAutoPicture4k
        if ((w > 0 || h > 0) && lastAuto4k != null && is4KNow != lastAuto4k &&
            filtersAppliedForUrl != null && filtersAppliedForUrl == currentUrl &&
            manualPictureOverrideUrl != currentUrl && !compareOriginal
        ) {
            if (is4KNow) {
                runCatching { applyPictureSettingsNow(manualOverride = false) }
            } else {
                lastAutoPicture4k = false
                filtersAppliedForUrl = null
                currentUrl?.let { startStabilityWatch(it) }
            }
        }
        // 帧率：video-params/fps 读不到就换 container-fps / estimated-vf-fps 再试，
        // 保证播着就有 25/30/60 FPS 显示，不是一直空着。
        val fps = listOf("video-params/fps", "container-fps", "estimated-vf-fps")
            .firstNotNullOfOrNull { prop ->
                runCatching { mpv.getPropertyString(prop)?.toDoubleOrNull()?.toFloat() }
                    .getOrNull()?.takeIf { it > 0 }
            }
        val channels = runCatching { mpv.getPropertyString("audio-params/channel-count")?.toIntOrNull() }.getOrNull() ?: 0
        val bitrate = runCatching { mpv.getPropertyString("video-bitrate")?.toLongOrNull()?.div(1000) }.getOrNull()
        val videoCodec = runCatching { mpv.getPropertyString("video-codec") }.getOrNull()
        val audioCodec = runCatching { mpv.getPropertyString("audio-codec") }.getOrNull()
        if (w <= 0 && h <= 0 && channels == 0 && bitrate == null) return null
        return StreamInfo(
            quality = StreamInfo.qualityFor(w, h),
            audio = StreamInfo.audioFor(channels),
            bitrateKbps = bitrate,
            fps = fps,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            engineName = name,
        )
    }

    /** 换台看门狗：10 秒还不出画面就当播失败，报给 Controller 走自动试下一条线路。
     * mpv 只在异常/eof 时报错，连上但一直不给画面的死台不会触发任何错误，App 会
     * 一直停在加载中、换台也没反应——靠这个看门狗把“死等”变成“报错+自动换线”。
     * 手动换台会取消旧的看门狗（load() 里 cancel + 按 currentUrl 比对），用户操作优先。 */
    private fun startStallWatch(url: String) {
        stallJob?.cancel()
        stallJob = scope.launch {
            repeat(10) {
                delay(1_000)
                if (currentUrl != url) return@launch
                val mpv = view?.mpv ?: return@launch
                // 用户暂停了就不算卡（time-pos 不走是正常的）。
                val paused = runCatching { mpv.getPropertyString("pause") }.getOrNull()
                if (paused != "no") return@launch
                val pos = runCatching { mpv.getPropertyString("time-pos")?.toDoubleOrNull() }.getOrNull()
                if (pos != null) return@launch
                val eof = runCatching { mpv.getPropertyString("eof-reached") }.getOrNull()
                if (eof == "yes") return@launch
            }
            if (currentUrl == url) {
                onError?.invoke("mpv 换台超时：10 秒不出画面")
            }
        }
    }

    /** 播完/断流时 mpv 置 eof-reached=yes；每秒看一次，报给 Controller 做自动重连。 */
    private fun startEofWatch() {
        eofJob?.cancel()
        eofJob = scope.launch {
            while (true) {
                delay(1_000)
                val url = currentUrl ?: break
                if (eofReportedFor == url) continue
                // 读属性失败（mpv 已销毁等）就跳过这轮，不让协程崩掉。
                val eof = runCatching { view?.mpv?.getPropertyString("eof-reached") }.getOrNull()
                if (eof == "yes") {
                    eofReportedFor = url
                    onError?.invoke("mpv 播完了或断流了")
                }
            }
        }
    }

    /**
     * 缓冲不够时 0.92 倍速边播边攒（声音变速不变调），攒够了回到正常速度。
     * 决策走 BufferSpeedWatchdog（2026-12-13 加固）：8 秒启动宽限、恢复线
     * >3 秒、0.92 最长 12/20 秒、恢复后 8 秒冷却——直播缓冲悬在 2–5 秒
     * 也不会整场慢动作。每次 load/flush 后重起看门狗并重置宽限期。
     * 只在真正变速时打一条日志（引擎/缓冲/新速度），最小变速间隔限流。
     */
    private fun startSpeedWatch() {
        speedJob?.cancel()
        speedWatchdog.reset(android.os.SystemClock.elapsedRealtime())
        speedJob = scope.launch {
            while (true) {
                delay(500)
                // 读属性失败就跳过这轮，不让协程崩掉。
                val mpv = view?.mpv ?: continue
                val paused = runCatching { mpv.getPropertyString("pause") }.getOrNull()
                if (paused != "no") continue
                val cached = runCatching { mpv.getPropertyString("demuxer-cache-duration") }
                    .getOrNull()?.toDoubleOrNull() ?: continue
                val newSpeed = speedWatchdog.onSample(
                    android.os.SystemClock.elapsedRealtime(), cached
                )
                if (newSpeed != null) {
                    currentSpeed = newSpeed
                    Log.d("SpeedWatchdog", "mpv buffer=${cached}s speed->$newSpeed")
                    runCatching {
                        mpv.setPropertyString("speed", if (newSpeed == 0.92) "0.92" else "1")
                    }
                }
            }
        }
    }

    override fun release() {
        eofJob?.cancel()
        speedJob?.cancel()
        stallJob?.cancel()
        waiterJob?.cancel()
        stabilityJob?.cancel()
        // 必须用 view 自带的 destroy()：它先把 SurfaceHolder 回调摘掉、再销毁 mpv 实例。
        // 直接调 view.mpv.destroy() 会闪退：view 还贴在窗口上，之后 surfaceDestroyed
        // 会再调一次 detachSurface，native 层对着已销毁的句柄操作就崩了。
        runCatching { view?.mpv?.command("stop") }
        runCatching { view?.destroy() }
        view = null
        // 引擎丢弃后协程也一并取消，不留后台任务（连换 90 次也不涨）。
        scope.cancel()
    }

    override fun setOnError(onError: (String) -> Unit) {
        this.onError = onError
    }

    override fun setOnMpvStartupTimeout(cb: (() -> Unit)?) {
        onMpvStartupTimeout = cb
    }

    companion object {
        private const val SHADER_VERSION = "8"
        /** 旧版运行时合成 IR 的标记文件（仅供 cleanupLegacySyntheticIr 清理残留）。 */
        private const val IR_SYNTHETIC_MARKER = ".synthetic-ir"
        /** 稳定看门狗：等首帧最长 8 秒（和控制器首帧看门狗同步）。 */
        private const val FIRST_FRAME_WAIT_MS = 8_000L
        /** 稳定看门狗：首帧后连续出帧的稳定窗口，5 秒。 */
        private const val STABILITY_WINDOW_MS = 5_000L
        /** 稳定看门狗：稳定窗口内允许的丢帧数上限（vo-drop-frame-count 增长）。 */
        private const val MAX_DROPS_IN_WINDOW = 10L
        private val KNOWN_SUFFIXES = listOf(
            ".m3u8", ".mp4", ".mpd", ".ts", ".flv", ".mkv",
            ".webm", ".mov", ".m4v", ".avi", ".mp3", ".aac",
        )
    }
}
