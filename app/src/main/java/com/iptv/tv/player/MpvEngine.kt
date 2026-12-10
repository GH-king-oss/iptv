package com.iptv.tv.player

import android.content.Context
import android.view.Surface
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.data.PictureSettings
// 注意：mpv 的包名以 Kotlin 关键字 is 开头，import 必须加反引号，否则 7:8 报语法错。
import `is`.xyz.mpv.MPV
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * mpv 引擎（v2.0 只用 mpv，不再切引擎）。
 * v2.0 Phase 2：引擎跑在 :player 进程的 PlayerService 里，不再用 BaseMPVView。
 * 画面 SurfaceView 归主进程，Surface 经 AIDL 传过来，这里直接用原生 MPV API
 * （create/init/attachSurface/detachSurface/destroy）复现 BaseMPVView 0.1.12 的
 * 初始化与 surface 生命周期（字节码核对过，见 GOAL.md）。
 *
 * libmpv 0.1.12（io.github.abdallahmehiz:mpv-android-lib），AAR 已在 Maven Central
 * 核实（67MB，含 4 个 ABI 的 libmpv.so；app 只打包 arm64-v8a / armeabi-v7a / x86_64）。
 * MPV 不是单例：每个 MPV() 实例独立，建新实例就是全新播放器。
 * 若以后升级 mpv-android-lib 版本，只改这一个文件；v2.0 只用 mpv 一个播放器，
 * 崩了靠重建实例 / 重启播放器进程兜底。
 *
 * 画质增强（2026-12-06）：vo=gpu-next（glsl-shader-opts 只有 gpu-next 才认），
 * 老电视盒驱动建不起 gpu-next 时自动退回 vo=gpu + 预烘焙 CAS 文件，不用用户动手。
 * 着色器链固定：降噪 nlmeans → 超分 FSRCNNX/Anime4K → 锐化 CAS。
 * Anime4K 开自动关 AI 超分和降噪（Restore 自带降噪）；关 Anime4K 不自动恢复。
 * 4K 源（w>=3840 或 h>=2160）自动旁路：跳过超分、降噪最高弱、插帧关，
 * 只留去色带/CAS/色彩预设；回到 1080p 以下自动恢复。
 */
class MpvEngine(private val appContext: Context) : PlayerEngine {
    override val name: String = "mpv"

    /** 原生 mpv 实例（create() 建，release() 销毁）；Surface 另见 currentSurface。 */
    private var mpv: MPV? = null
    private var onError: ((String) -> Unit)? = null
    private var aspect: AspectMode = AspectMode.ORIGINAL
    private var eofJob: Job? = null
    private var speedJob: Job? = null
    /** 换台看门狗：10 秒还不出画面就当播失败，报给 Controller 走自动试下一条线路。 */
    private var stallJob: Job? = null
    private var picRefreshJob: Job? = null
    private var currentSpeed = 1.0
    private var eofReportedFor: String? = null
    @Volatile private var currentUrl: String? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** 画质增强当前设置（面板改动即生效、AppStore 自动保存）。 */
    private var picSettings: PictureSettings = PictureSettings()
    /** 音效当前设置（面板改动即生效、AppStore 自动保存）。 */
    private var audioSettings: AudioSettings = AudioSettings()
    /** 环绕输出探测：输出设备能不能真正出多声道（5.1 回音壁/音响），null=还没探出来。
     * 第一次开环绕时先按能上混假定（pan 5.1），1.5 秒后读 audio-out-params/channel-count：
     * >2 真出多声道，保持上混；=2 是立体声设备（上混会被混回立体声、白费），改成立体声加宽。
     * 读不到（还没在播）就不改，下次重应用时再探。按实例缓存，换台不重探；
     * 新建实例（重置）重新探，换输出设备能被拾到。 */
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

    /** Surface 是否已挂上 mpv（attachSurface 成功后 true，detachSurface 后 false）。 */
    @Volatile private var surfaceAttached = false
    /** 主进程 SurfaceView 的 Surface（跨进程传过来）；销毁时清掉，别挂死 Surface。 */
    private var currentSurface: Surface? = null
    @Volatile private var pendingUrl: String? = null
    private var waiterJob: Job? = null

    /**
     * 建 mpv 实例。复现 BaseMPVView.initialize() 的顺序（0.1.12 字节码核对）：
     * mpv.create → config/config-dir/gpu-shader-cache-dir/icc-cache-dir →
     * initOptions（vo/hwdec 等，必须在 init() 之前）→ mpv.init() →
     * force-window=no → idle=once。
     * gpu-next 建不起来（老电视盒驱动）就自动退回 vo=gpu + 预烘焙 CAS，
     * 不用用户动手；两边都建不起来返回 false（不抛异常，服务报给主进程）。
     */
    fun create(): Boolean {
        // 每次建实例清空旧 mpv 日志，诊断读到的就是这次启动的记录。
        runCatching { appContext.filesDir.resolve("mpv/mpv.log").delete() }
        val configDir = appContext.filesDir.resolve("mpv").apply { mkdirs() }.absolutePath
        val cacheDir = appContext.cacheDir.resolve("mpv").apply { mkdirs() }.absolutePath
        return runCatching {
            createMpv(configDir, cacheDir, fallback = false)
            true
        }.getOrElse {
            voFallback = true
            runCatching { mpv?.destroy() }
            mpv = null
            runCatching {
                createMpv(configDir, cacheDir, fallback = true)
                true
            }.getOrElse {
                mpv = null
                false
            }
        }.also { ok ->
            if (ok) {
                applyAspect()
                // Surface 先到了（极少见）：建好立刻挂上。
                currentSurface?.let { attachSurface(it) }
            }
        }
    }

    private fun createMpv(configDir: String, cacheDir: String, fallback: Boolean) {
        val m = MPV()
        m.create(appContext)
        m.setOptionString("config", "yes")
        m.setOptionString("config-dir", configDir)
        m.setOptionString("gpu-shader-cache-dir", cacheDir)
        m.setOptionString("icc-cache-dir", cacheDir)
        applyInitOptions(m, fallback)
        m.init()
        m.setOptionString("force-window", "no")
        m.setOptionString("idle", "once")
        mpv = m
    }

    /** initOptions（原来 MpvView 里的）：vo/hwdec/缓冲/日志，必须在 mpv.init() 之前写。 */
    private fun applyInitOptions(mpv: MPV, fallback: Boolean) {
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

    /**
     * Surface 挂上 mpv。复现 BaseMPVView.surfaceCreated()（0.1.12 字节码核对）：
     * attachSurface → force-window=yes → filePath 恒为 null，走 else 分支
     * setPropertyString("vo", voInUse)，voInUse 默认 "gpu"。当前 App 的行为
     * 就是这样（gpu-next 正常工作），原样复制，别改成 gpu-next。
     * mpv 还没建好就先记着，create() 成功后立刻挂（create 里调）。
     */
    override fun attachSurface(surface: Surface) {
        currentSurface = surface
        val m = mpv ?: return
        surfaceAttached = true
        runCatching {
            m.attachSurface(surface)
            m.setOptionString("force-window", "yes")
            m.setPropertyString("vo", "gpu")
        }
        flushPending()
    }

    /**
     * Surface 销毁时调用。复现 BaseMPVView.surfaceDestroyed()：
     * vo=null → force-window=no → detachSurface()。
     */
    override fun detachSurface() {
        surfaceAttached = false
        currentSurface = null
        val m = mpv ?: return
        runCatching {
            m.setPropertyString("vo", "null")
            m.setPropertyString("force-window", "no")
            m.detachSurface()
        }
    }

    /** Surface 尺寸变化：复现 BaseMPVView.surfaceChanged()。 */
    override fun surfaceChanged(width: Int, height: Int) {
        runCatching { mpv?.setPropertyString("android-surface-size", "${width}x$height") }
    }

    /** surface 没好之前不 loadfile（mpv 没 surface 时 loadfile 会失败）。 */
    private fun flushPending() {
        val url = pendingUrl ?: return
        val m = mpv ?: return
        if (!surfaceAttached) return
        if (currentSurface?.isValid != true) return
        pendingUrl = null
        waiterJob?.cancel()
        // command 是 String 变参（0.1.12 javap 实测），直接传多个字符串，别包 arrayOf。
        // 防崩溃：mpv 调用抛异常不闪退，报给控制器走重连/重建。
        runCatching {
            loadfile(url)
            m.setPropertyString("pause", "no")
            m.setPropertyString("speed", "1")
            applyPictureSettingsNow()
            applyAudioSettingsNow()
            schedulePicRefresh()
        }.onFailure { e ->
            onError?.invoke("mpv 调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
        currentSpeed = 1.0
        startEofWatch()
        startSpeedWatch()
        startStallWatch(url)
    }

    /**
     * 无后缀的直播地址（如 http://cc.123.rr.kg/163189/fhzw，凤凰卫视）：
     * mpv 靠后缀和 Content-Type 猜格式，没后缀 + text/plain 就认不出是 HLS。
     * 这类地址基本都是 HLS，直接指定 demuxer=hls；有后缀的走默认探测。
     */
    private fun loadfile(url: String) {
        val m = mpv ?: return
        // 先 stop：把上一个卡死的拉流强制断开，否则新的 loadfile 可能排在它后面一直等不到执行。
        runCatching { m.command("stop") }
        val path = url.substringBefore("?").substringAfterLast("/")
        val hasKnownSuffix = path.contains(".") &&
            KNOWN_SUFFIXES.any { path.endsWith(it, ignoreCase = true) }
        if (hasKnownSuffix) {
            m.command("loadfile", url, "replace")
        } else {
            // 无后缀 HLS：loadfile 时直接带参数，强制 lavf 用 HLS 解复用并关掉
            // 后缀检查。参数跟着这次播放走，不依赖全局 demuxer-lavf-o 有没有生效。
            m.command("loadfile", url, "replace", "demuxer-lavf-format=hls,demuxer-lavf-o=extension_picky=0")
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

    override fun load(url: String) {
        currentUrl = url
        eofReportedFor = null
        // 手动换台优先：立刻取消上一个台的看门狗，旧的定时器不会再对新台误报。
        stallJob?.cancel()
        val m = mpv
        if (m == null || !surfaceAttached || currentSurface?.isValid != true) {
            // mpv 还没建好或 surface 还没好：先记下来，等好再播
            pendingUrl = url
            waitForSurface()
            return
        }
        // 防崩溃：mpv 调用抛异常不闪退，报给控制器走重连/重建。
        runCatching {
            loadfile(url)
            m.setPropertyString("pause", "no")
            m.setPropertyString("speed", "1")
            applyPictureSettingsNow()
            applyAudioSettingsNow()
            schedulePicRefresh()
        }.onFailure { e ->
            onError?.invoke("mpv 调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
        currentSpeed = 1.0
        startEofWatch()
        startSpeedWatch()
        startStallWatch(url)
    }

    override fun play() {
        runCatching { mpv?.setPropertyString("pause", "no") }
    }

    override fun pause() {
        runCatching { mpv?.setPropertyString("pause", "yes") }
    }

    override fun seekTo(positionMs: Long) {
        // 回看：时移源上按绝对时间跳（单位秒）
        runCatching { mpv?.command("seek", (positionMs / 1000.0).toString(), "absolute") }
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
            val mpv = mpv ?: return@runCatching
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

    override fun applyPictureSettings(settings: PictureSettings) {
        picSettings = settings
        applyPictureSettingsNow()
    }

    override fun applyAudioSettings(settings: AudioSettings) {
        audioSettings = settings
        applyAudioSettingsNow()
    }

    /** 把当前音效设置应用到 mpv：按 AudioSettings.buildAfChain 拼好的 af 链写进去。
     * 全关且预设原声时链是空字符串，af 清空（无滤镜）。
     * 换台、重置新建实例后也要重应用（mpv 新实例不保留旧滤镜，见 load/flushPending）。
     * 环绕按输出声道数走：已探出多声道才真上混 5.1；立体声（或还没探出来）先按上混上，
     * 探出来是立体声再改加宽——见 scheduleSurroundProbe。 */
    private fun applyAudioSettingsNow() {
        val mpv = mpv ?: return
        runCatching {
            val outChannels = when (surroundMultichannel) {
                true -> 6   // 已探出多声道：真上混
                false -> 2  // 已探出立体声：加宽
                null -> 6   // 还没探出来：先上混，让探测读输出来定
            }
            mpv.setPropertyString("af", AudioSettings.buildAfChain(audioSettings, outputChannels = outChannels))
            surroundProbeJob?.cancel()
            if (audioSettings.surroundLevel != "OFF" && surroundMultichannel == null) {
                scheduleSurroundProbe()
            }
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
            val mpv = mpv ?: return@launch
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
        applyPictureSettingsNow()
    }

    /** 画质诊断：读回 mpv 实际持有的值 + 磁盘着色器文件，定位“设置写了但没效果”。
     * 着色器写失败时 mpv 只记日志不报错，面板上看不到，只能靠读回来确认。 */
    override fun pictureDiagnostics(): String {
        val mpv = mpv
        val sb = StringBuilder()
        sb.append("引擎=mpv voFallback=$voFallback 对比原片=$compareOriginal\n")
        if (mpv == null) {
            sb.append("mpv 未建好\n")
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
        sb.append("当前设置：超分=${picSettings.aiUpscale}/${picSettings.upscaleLevel} 锐度=${picSettings.sharpness} 降噪=${picSettings.denoise} 色彩=${picSettings.colorPreset}\n")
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
     * 把当前画质设置应用到 mpv。链顺序固定：降噪 → 超分 → 锐化 CAS。
     * 按住对比时临时用全关设置；4K 源自动旁路超分、降噪封顶弱、插帧关。
     * video-params 刚换台时还读不到：立即应用一遍非条件部分，再由
     * schedulePicRefresh() 3 秒后重算一遍条件部分（隔行/HDR/4K）。
     */
    private fun applyPictureSettingsNow() {
        val mpv = mpv ?: return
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

        // 2026-12-07 #183：ArtCNN C4F16 DS 在 720x576 低分台闪退（compute shaders=0，
        // mpv vo=gpu 不支持计算着色器，一放大就崩）。改回 RAVU Lite + KrigBilateral
        //（#181 已验证在 720x576 稳定、不闪退、画面清楚）。ArtCNN 文件留在包里备用。
        // 超分开：链 = RAVU Lite + KrigBilateral，缩放器回 spline36。
        // 超分关：清空 glsl-shaders，缩放器 spline36。
        if (s.aiUpscale && !is4K && !compareOriginal) {
            val shaders = listOf(shaderPath("ravu-lite-ar-r4.glsl"), shaderPath("KrigBilateral.glsl"))
            runCatching { mpv.setPropertyString("glsl-shaders", shaders[0]) }
            runCatching { mpv.command("change-list", "glsl-shaders", "append", shaders[1]) }
            lastCasFile = "RAVU Lite + KrigBilateral（超分着色器）"
            runCatching { mpv.setPropertyString("scale", "spline36") }
        } else {
            runCatching { mpv.setPropertyString("glsl-shaders", "") }
            lastCasFile = "内置 unsharp（超分关）"
            runCatching { mpv.setPropertyString("scale", "spline36") }
        }
        // 锐度：内置 unsharp 滤镜。按住对比（原片）时不加，才是真原片。
        // 2026-12-08 #222：面板直接存 mpv 真实值，不再暗地换算；存的是多少就用多少。
        runCatching {
            if (compareOriginal) {
                mpv.setPropertyString("vf", "")
            } else {
                val amount = s.sharpness.toFloatOrNull()?.toString() ?: "0.8"
                mpv.setPropertyString("vf", "unsharp=5:5:$amount:5:5:0")
            }
        }

        // 去色带（关=deband=no，其余按实际生效的 debandParams 给参数；解析失败
        // 回退到档位默认值）。
        runCatching {
            if (s.deband == "OFF" || compareOriginal) {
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
            if (s.sigmoid && !compareOriginal) {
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
    }

    /** 条件配置：隔行自动去隔行，HDR 自动转 SDR；切回 SDR 时把参数复位。 */
    private fun applyConditionalProfiles() {
        val mpv = mpv ?: return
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

    /** 换台后 3 秒重算一遍画质设置：这时 video-params（分辨率/隔行/HDR）已就绪。 */
    private fun schedulePicRefresh() {
        picRefreshJob?.cancel()
        picRefreshJob = scope.launch {
            delay(3000)
            applyPictureSettingsNow()
        }
    }

    override fun streamInfo(): StreamInfo? {
        val mpv = mpv ?: return null
        // 读属性失败（mpv 刚销毁等）就当没信息，别崩。
        val w = runCatching { mpv.getPropertyString("video-params/w")?.toIntOrNull() }.getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyString("video-params/h")?.toIntOrNull() }.getOrNull() ?: 0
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
                val mpv = mpv ?: return@launch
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
                val eof = runCatching { mpv?.getPropertyString("eof-reached") }.getOrNull()
                if (eof == "yes") {
                    eofReportedFor = url
                    onError?.invoke("mpv 播完了或断流了")
                }
            }
        }
    }

    /** 缓冲不够时 0.92 倍速边播边攒（声音变速不变调），攒够了回到正常速度。 */
    private fun startSpeedWatch() {
        speedJob?.cancel()
        speedJob = scope.launch {
            while (true) {
                delay(500)
                // 读属性失败就跳过这轮，不让协程崩掉。
                val mpv = mpv ?: continue
                val paused = runCatching { mpv.getPropertyString("pause") }.getOrNull()
                if (paused != "no") continue
                val cached = runCatching { mpv.getPropertyString("demuxer-cache-duration") }
                    .getOrNull()?.toDoubleOrNull() ?: continue
                if (cached < 2.0 && currentSpeed == 1.0) {
                    currentSpeed = 0.92
                    runCatching { mpv.setPropertyString("speed", "0.92") }
                } else if (cached > 5.0 && currentSpeed == 0.92) {
                    currentSpeed = 1.0
                    runCatching { mpv.setPropertyString("speed", "1") }
                }
            }
        }
    }

    override fun release() {
        eofJob?.cancel()
        speedJob?.cancel()
        stallJob?.cancel()
        waiterJob?.cancel()
        picRefreshJob?.cancel()
        surroundProbeJob?.cancel()
        // 先 stop，再 detach，最后 destroy：直接 destroy 会让之后 surfaceDestroyed
        // 的 detach 对着已销毁的句柄操作而闪退（Phase 1 里 view.destroy() 就是
        // 先摘回调、再销毁 mpv 的顺序）。
        runCatching { mpv?.command("stop") }
        runCatching {
            mpv?.setPropertyString("vo", "null")
            mpv?.setPropertyString("force-window", "no")
            mpv?.detachSurface()
        }
        runCatching { mpv?.destroy() }
        mpv = null
        currentSurface = null
        surfaceAttached = false
        // 引擎丢弃后协程也一并取消，不留后台任务（连换 90 次也不涨）。
        scope.cancel()
    }

    override fun setOnError(onError: (String) -> Unit) {
        this.onError = onError
    }

    companion object {
        private const val SHADER_VERSION = "8"
        private val KNOWN_SUFFIXES = listOf(
            ".m3u8", ".mp4", ".mpd", ".ts", ".flv", ".mkv",
            ".webm", ".mov", ".m4v", ".avi", ".mp3", ".aac",
        )
    }
}
