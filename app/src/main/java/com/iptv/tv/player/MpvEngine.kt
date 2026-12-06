package com.iptv.tv.player

import android.content.Context
import android.util.AttributeSet
import android.view.View
import com.iptv.tv.data.AspectMode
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
 */
class MpvEngine(private val appContext: Context) : PlayerEngine {
    override val name: String = "mpv"

    private var view: MpvView? = null
    private var onError: ((String) -> Unit)? = null
    private var aspect: AspectMode = AspectMode.AUTO
    private var eofJob: Job? = null
    private var speedJob: Job? = null
    private var currentSpeed = 1.0
    private var eofReportedFor: String? = null
    private var currentUrl: String? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** D 斜杠焦点款同款思路：mpv 画面层就是一个 SurfaceView，选项在 initOptions 里定死。 */
    private inner class MpvView(context: Context) : BaseMPVView(context, null as AttributeSet?) {
        override fun initOptions() {
            // setOptionString 是 MPV 的方法（0.1.12 javap 实测），不在 BaseMPVView 上。
            mpv.setOptionString("vo", "gpu")
            mpv.setOptionString("gpu-context", "android")
            // 硬解换成 mediacodec-copy：直接 mediacodec 在切台重配解码器时
            // 容易在部分机型上崩（native 层，Kotlin 抓不住），copy 模式多一次拷
            // 贝但稳得多，切台不闪退；解不了的自动回落软解。
            mpv.setOptionString("hwdec", "mediacodec-copy")
            mpv.setOptionString("ao", "audiotrack")
            mpv.setOptionString("cache", "yes")
            mpv.setOptionString("demuxer-readahead-secs", "0.5") // 起播快：少预读，拿到关键帧就上屏
            mpv.setOptionString("audio-pitch-correction", "yes") // 变速时声音不变调
            // 异常流缓冲硬上限：解复用缓存 32MB、缓存最多 30 秒，再烂的源也拖不垮内存。
            mpv.setOptionString("demuxer-max-bytes", "33554432")
            mpv.setOptionString("cache-secs", "30")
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
        runCatching {
            loadfile(v, url)
            v.mpv.setPropertyString("pause", "no")
            v.mpv.setPropertyString("speed", "1")
        }.onFailure { e ->
            onError?.invoke("mpv 调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
        currentSpeed = 1.0
        startEofWatch()
        startSpeedWatch()
    }

    /**
     * 无后缀的直播地址（如 http://cc.123.rr.kg/163189/fhzw，凤凰卫视）：
     * mpv 靠后缀和 Content-Type 猜格式，没后缀 + text/plain 就认不出是 HLS。
     * 这类地址基本都是 HLS，直接指定 demuxer=hls；有后缀的走默认探测。
     */
    private fun loadfile(v: MpvView, url: String) {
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
            view = MpvView(context).also {
                it.initialize(
                    context.filesDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                    context.cacheDir.resolve("mpv").apply { mkdirs() }.absolutePath,
                )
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
        val v = view
        if (v == null || !surfaceReady || v.holder.surface?.isValid != true) {
            // View 还没贴上窗口或 surface 还没好：先记下来，等好再播
            pendingUrl = url
            waitForSurface()
            return
        }
        // 防崩溃：mpv 调用抛异常不闪退，报给控制器走重连/切引擎。
        runCatching {
            loadfile(v, url)
            v.mpv.setPropertyString("pause", "no")
            v.mpv.setPropertyString("speed", "1")
        }.onFailure { e ->
            onError?.invoke("mpv 调用失败：${e::class.java.simpleName}: ${e.message}")
            return
        }
        currentSpeed = 1.0
        startEofWatch()
        startSpeedWatch()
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
        runCatching {
            view?.mpv?.setPropertyString(
                "video-aspect-override",
                when (aspect) {
                    AspectMode.AUTO, AspectMode.ORIGINAL -> "-1"
                    AspectMode.FILL_16_9 -> "16:9"
                    AspectMode.RATIO_4_3 -> "4:3"
                },
            )
        }
    }

    override fun streamInfo(): StreamInfo? {
        val mpv = view?.mpv ?: return null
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

    /** 缓冲不够时 0.92 倍速边播边攒（声音变速不变调），攒够了回到正常速度。 */
    private fun startSpeedWatch() {
        speedJob?.cancel()
        speedJob = scope.launch {
            while (true) {
                delay(500)
                // 读属性失败就跳过这轮，不让协程崩掉。
                val mpv = view?.mpv ?: continue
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
        waiterJob?.cancel()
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

    companion object {
        private val KNOWN_SUFFIXES = listOf(
            ".m3u8", ".mp4", ".mpd", ".ts", ".flv", ".mkv",
            ".webm", ".mov", ".m4v", ".avi", ".mp3", ".aac",
        )
    }
}
