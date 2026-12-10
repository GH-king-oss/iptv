package com.iptv.tv.player

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.view.Surface
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.data.PictureSettings

/**
 * 播放器服务（v2.0 Phase 2）：跑在独立 :player 进程里，独占 mpv 实例。
 * mpv 的 native 崩溃只会杀掉这个进程，主进程（界面）不受影响，Controller
 * 检测到 Binder 死亡后自动重新绑定、重挂 Surface、重播当前台。
 *
 * 线程：AIDL 方法在 Binder 线程上跑，mpv 调用本身是线程安全的；看门狗等
 * 协程在 MpvEngine 自己的 Main 作用域里跑。跨线程读的状态用 @Volatile。
 *
 * 设置重发：服务重建 mpv（软重建/进程重启）后新实例是干净的，画质/音效/
 * 比例/对比都要重新调一次——服务把最近收到的那份记下来，重建时重发。
 * DataStore/AppStore 不在 :player 进程碰（两个进程各有一份文件句柄会打架），
 * 设置只由主进程经 IPC 送过来。
 */
class PlayerService : Service() {

    private var engine: MpvEngine? = null
    /** mpv 建起来没有（两边 fallback 都失败就是 false，load 时报给主进程）。 */
    private var engineReady = false
    private var currentSurface: Surface? = null
    private var currentAspect: AspectMode = AspectMode.ORIGINAL
    private var currentPic: PictureSettings = PictureSettings()
    private var currentAudio: AudioSettings = AudioSettings()
    private var compareOriginal = false

    /** 主进程的错误回调（可能有多个 Binder 引用，RemoteCallbackList 管生死）。 */
    private val callbacks = RemoteCallbackList<IPlayerCallback>()

    private fun reportError(msg: String) {
        val n = callbacks.beginBroadcast()
        try {
            for (i in 0 until n) {
                runCatching { callbacks.getBroadcastItem(i)?.onError(msg) }
            }
        } finally {
            callbacks.finishBroadcast()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val eng = MpvEngine(applicationContext)
        eng.setOnError { msg -> reportError(msg) }
        engineReady = runCatching { eng.create() }.getOrDefault(false)
        engine = eng
        if (!engineReady) {
            reportError("mpv 初始化失败")
        }
    }

    /**
     * 软重建：丢掉当前 mpv 实例、建个新的、重挂 Surface、重发设置。
     * 不重启进程（进程重启是 Controller 在 Binder 死亡时做的）。
     * 同步调用：Controller 在主线程调，mpv 初始化要几百毫秒，和 Phase 1
     * 建 view 时阻塞主线程一样，能接受。
     */
    private fun rebuildEngine() {
        runCatching { engine?.release() }
        engine = null
        engineReady = false
        val eng = MpvEngine(applicationContext)
        eng.setOnError { msg -> reportError(msg) }
        engineReady = runCatching { eng.create() }.getOrDefault(false)
        engine = eng
        if (!engineReady) {
            reportError("mpv 初始化失败")
            return
        }
        currentSurface?.let { eng.attachSurface(it) }
        reapplySettings(eng)
    }

    /** 把最近收到的设置重发给（新）mpv 实例。 */
    private fun reapplySettings(eng: MpvEngine) {
        runCatching {
            eng.setAspect(currentAspect)
            eng.applyPictureSettings(currentPic)
            eng.applyAudioSettings(currentAudio)
            eng.setCompareOriginal(compareOriginal)
        }
    }

    private val binder = object : IPlayerService.Stub() {
        override fun load(url: String) {
            val eng = engine
            if (eng == null || !engineReady) {
                reportError("mpv 初始化失败")
                return
            }
            eng.load(url)
        }

        override fun play() {
            runCatching { engine?.play() }
        }

        override fun pause() {
            runCatching { engine?.pause() }
        }

        override fun seekTo(positionMs: Long) {
            runCatching { engine?.seekTo(positionMs) }
        }

        override fun setAspect(mode: String) {
            currentAspect = runCatching { AspectMode.valueOf(mode) }
                .getOrDefault(AspectMode.ORIGINAL)
            runCatching { engine?.setAspect(currentAspect) }
        }

        override fun applyPictureSettings(settings: PictureSettings) {
            currentPic = settings
            runCatching { engine?.applyPictureSettings(settings) }
        }

        override fun applyAudioSettings(settings: AudioSettings) {
            currentAudio = settings
            runCatching { engine?.applyAudioSettings(settings) }
        }

        override fun setCompareOriginal(showOriginal: Boolean) {
            compareOriginal = showOriginal
            runCatching { engine?.setCompareOriginal(showOriginal) }
        }

        override fun pictureDiagnostics(): String {
            return runCatching { engine?.pictureDiagnostics() }.getOrNull() ?: ""
        }

        override fun getStreamInfo(): StreamInfo? {
            return runCatching { engine?.streamInfo() }.getOrNull()
        }

        override fun attachSurface(surface: Surface) {
            currentSurface = surface
            runCatching { engine?.attachSurface(surface) }
        }

        override fun detachSurface() {
            currentSurface = null
            runCatching { engine?.detachSurface() }
        }

        override fun surfaceChanged(width: Int, height: Int) {
            runCatching { engine?.surfaceChanged(width, height) }
        }

        override fun restartPlayer() {
            rebuildEngine()
        }

        override fun registerCallback(cb: IPlayerCallback) {
            runCatching { callbacks.register(cb) }
        }

        override fun unregisterCallback(cb: IPlayerCallback) {
            runCatching { callbacks.unregister(cb) }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runCatching { callbacks.kill() }
        runCatching { engine?.release() }
        engine = null
        currentSurface = null
        super.onDestroy()
    }
}
