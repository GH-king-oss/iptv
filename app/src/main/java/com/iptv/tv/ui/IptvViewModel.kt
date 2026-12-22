package com.iptv.tv.ui

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil.Coil
import coil.request.ImageRequest
import com.iptv.tv.data.AppStore
import com.iptv.tv.data.AspectMode
import com.iptv.tv.audio.AudioStreamKind
import com.iptv.tv.audio.AudioTier
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.data.PictureSettings
import com.iptv.tv.data.Channel
import com.iptv.tv.data.Engine
import com.iptv.tv.data.EpgApiSource
import com.iptv.tv.data.EpgRepository
import com.iptv.tv.data.Programme
import com.iptv.tv.data.Reservation
import com.iptv.tv.data.ReservationReceiver
import com.iptv.tv.data.SourceEntry
import com.iptv.tv.player.ZapPrefetch
import com.iptv.tv.util.dayOffset
import com.iptv.tv.util.fmtDateApi
import com.iptv.tv.util.startOfToday
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

enum class Screen {
    PLAYER, MENU, EPG, PROGRAMME, DETAIL, SETTINGS, SOURCES, EPG_SETTINGS,
}

/** 节目单新鲜度：12 小时内更新过且盘上有缓存，启动跳过下载。 */
private const val EPG_FRESH_MS = 12 * 60 * 60 * 1000L

/**
 * 界面状态与数据：频道、节目单、预约、设置。
 * 播放本身由 MainActivity 里的 PlayerController 管（引擎切换、断网重连），
 * 这里只发“播这个频道第几条线路”的请求，由 Activity 接过去。
 */
class IptvViewModel(app: Application) : AndroidViewModel(app) {

    private val store = AppStore(app)
    private val epgRepo = EpgRepository(app)
    private val http = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS) // 节目单源在手机网下常要 15 秒以上才连上，GitHub 直连更慢
        .readTimeout(60, TimeUnit.SECONDS)
        // 连接池复用（2026-12-20）：直播源/EPG 同主机多次请求复用
        // 连接，少握手；上限 6 条与播放侧对齐，后台任务本身仍受
        // 首帧门控（见 runAfterFirstFrame），不跟起播抢带宽。
        .connectionPool(okhttp3.ConnectionPool(6, 5, TimeUnit.MINUTES))
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 6
            maxRequestsPerHost = 6
        })
        .build()

    /**
     * mpv 崩溃标记（SharedPreferences，同步写，崩溃时来不及写 DataStore 也能留住）：
     * mpv 正常播放开始（换台/出画面）就置 true；正常退出/退后台才清掉。
     * 下次启动发现标记还在 = 上次异常退出：按用户定（2026-12-15）重启进
     * 初始 mpv 播放器（画质回初始全关），不强制 Media3；只有连续多次
     * 崩溃重启都没起稳（见 launch_crash_count）才兜底切 Media3 防死循环。
     * 存盘引擎偏好永不被崩溃/回退处理改写。
     */
    private val crashPrefs = app.getSharedPreferences("iptv_crash_guard", Context.MODE_PRIVATE)
    /** 崩溃标记内存镜像：值没变就不重复 commit 写盘。原来每次换台都
     *  在主线程同步 commit 一次，遥控连按换台时磁盘 IO 直接卡按键；
     *  现在只有真变（起播置位/正常退出清除）才写，崩溃识别不变。 */
    private var crashMarkerValue: Boolean? = null
    private fun isMpvCrashMarkerSet(): Boolean =
        runCatching { crashPrefs.getBoolean("mpv_active", false) }
            .getOrDefault(false).also { crashMarkerValue = it }
    private fun setMpvCrashMarker(active: Boolean) {
        if (crashMarkerValue == active) return
        crashMarkerValue = active
        runCatching { crashPrefs.edit().putBoolean("mpv_active", active).commit() }
    }

    // ---------- 首帧门控（2026-12-20 启动优化） ----------
    // 首帧先行：EPG 读盘/后台更新、台标预取等后台活儿等第一帧
    // 真播出来（onLinePlaying）再跑，不跟起播抢带宽/CPU。
    // 只是推迟启动、不加任何数量/速率限制（台标去限流的决定不变，
    // 门开后照常全量预取）。频道是死台、12 秒还没首帧也放行，
    // 免得 EPG/台标永远不加载。只门控一次，之后换台不再拦。
    @Volatile private var firstFrameSeen = false
    private val deferredAfterFirstFrame = mutableListOf<() -> Unit>()
    private var deferredTimeoutJob: Job? = null
    private fun runAfterFirstFrame(block: () -> Unit) {
        if (firstFrameSeen) {
            runCatching { block() }
            return
        }
        synchronized(deferredAfterFirstFrame) { deferredAfterFirstFrame += block }
        if (deferredTimeoutJob?.isActive != true) {
            deferredTimeoutJob = viewModelScope.launch {
                delay(12_000)
                flushDeferredAfterFirstFrame()
            }
        }
    }
    private fun flushDeferredAfterFirstFrame() {
        if (firstFrameSeen) return
        firstFrameSeen = true
        deferredTimeoutJob?.cancel()
        deferredTimeoutJob = null
        val pending = synchronized(deferredAfterFirstFrame) {
            deferredAfterFirstFrame.toList().also { deferredAfterFirstFrame.clear() }
        }
        pending.forEach { runCatching { it() } }
    }

    /**
     * 连续崩溃重启计数（防死循环的最后一道）：带崩溃标记启动一次 +1；
     * 起稳（出首帧后持续 PLAYING 10 秒，MainActivity 调 onStablePlayback）
     * 或正常退出/退后台就清零。连着 3 次崩溃重启都没起稳，这次启动才
     * 兜底切 Media3 并提示；正常崩溃重启走初始 mpv（画质全关）。
     */
    private fun getLaunchCrashCount(): Int =
        runCatching { crashPrefs.getInt("launch_crash_count", 0) }.getOrDefault(0)
    private fun setLaunchCrashCount(n: Int) =
        runCatching { crashPrefs.edit().putInt("launch_crash_count", n).commit() }
    fun resetLaunchCrashCount() = setLaunchCrashCount(0)

    /** 正常退出/退后台时调：mpv 没崩，清标记和连续崩溃计数。 */
    fun onCleanExit() {
        setMpvCrashMarker(false)
        resetLaunchCrashCount()
    }

    /** 起稳了（出首帧后持续播放 10 秒）：连续崩溃计数清零。
     *  崩溃标记不动——mpv 还在播，之后崩了仍要能识别异常退出。 */
    fun onStablePlayback() = resetLaunchCrashCount()

    /** Activity 注入：真的去播（channel, 线路下标）。 */
    var onPlayRequest: ((Channel, Int) -> Unit)? = null
    var onEngineChange: ((Engine) -> Unit)? = null
    /** Activity 注入：控制器是否正在切引擎（MainActivity 接 controller.isSwitching）。
     * setEngine 切之前问一句，正在切就这次不执行，状态不改；切完立刻放开，
     * 没有原来 15 秒定时锁。 */
    var isEngineSwitching: (() -> Boolean)? = null
    var onAspectChange: ((AspectMode) -> Unit)? = null
    /** Activity 注入：手动选极客时让引擎清探测闩锁重新探测。 */
    var onAudioReprobeRequest: (() -> Unit)? = null

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    private val _groups = MutableStateFlow<List<String>>(emptyList())
    val groups: StateFlow<List<String>> = _groups.asStateFlow()

    private val _selectedGroup = MutableStateFlow("我的收藏")
    val selectedGroup: StateFlow<String> = _selectedGroup.asStateFlow()

    private val _current = MutableStateFlow<Channel?>(null)
    val current: StateFlow<Channel?> = _current.asStateFlow()

    private val _currentLine = MutableStateFlow(0)
    val currentLine: StateFlow<Int> = _currentLine.asStateFlow()

    private val _favorites = MutableStateFlow<Set<String>>(emptySet())
    val favorites: StateFlow<Set<String>> = _favorites.asStateFlow()

    private val _screen = MutableStateFlow(Screen.PLAYER)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private val _menuOpen = MutableStateFlow(false)
    val menuOpen: StateFlow<Boolean> = _menuOpen.asStateFlow()

    private val _infoBarVisible = MutableStateFlow(false)
    val infoBarVisible: StateFlow<Boolean> = _infoBarVisible.asStateFlow()

    private val _nowMillis = MutableStateFlow(System.currentTimeMillis())
    val nowMillis: StateFlow<Long> = _nowMillis.asStateFlow()

    private val _epg = MutableStateFlow<Map<String, List<Programme>>>(emptyMap())
    val epg: StateFlow<Map<String, List<Programme>>> = _epg.asStateFlow()

    /** 菜单行预计算（1.2-test）：channelId -> 当前节目（标题+进度）。
     *  原来菜单每行每秒现查 EPG 列表（firstOrNull 两遍）；现在 EPG 变化
     *  或跨分钟时在 ViewModel 算一遍，菜单行只查 map。进度按分钟更新，
     *  和时钟显示精度一致，行内进度条不再每秒重组整列。 */
    data class NowProgramme(val title: String, val progress: Float)
    private val _nowProgrammes = MutableStateFlow<Map<String, NowProgramme>>(emptyMap())
    val nowProgrammes: StateFlow<Map<String, NowProgramme>> = _nowProgrammes.asStateFlow()

    /** 分组预计算（1.2-test）：分组名 -> 该组频道列表（含“我的收藏”）。
     *  频道表/收藏变化时算一遍；菜单分类列计数、频道列、遥控下标导航
     *  全部查 map，不再每行/每按键 filter 全频道表。 */
    private val _groupChannels = MutableStateFlow<Map<String, List<Channel>>>(emptyMap())
    val groupChannels: StateFlow<Map<String, List<Channel>>> = _groupChannels.asStateFlow()

    /** 节目单正在更新（下载/解析中）：节目单页空数据时显示“更新中…”，别误导成“没有节目单”。 */
    private val _epgLoading = MutableStateFlow(true)
    val epgLoading: StateFlow<Boolean> = _epgLoading.asStateFlow()

    /** 已解析进内存的日期（yyyy-MM-dd）：3 天快取 + 后台补全 + 按需解析都记在这里，
     * loadEpgFor 按日期查，不在里面才去本地文件现解析。 */
    private val parsedEpgDates = mutableSetOf<String>()

    private val _epgDate = MutableStateFlow(startOfToday())
    val epgDate: StateFlow<Long> = _epgDate.asStateFlow()

    private val _epgChannel = MutableStateFlow<Channel?>(null)
    val epgChannel: StateFlow<Channel?> = _epgChannel.asStateFlow()

    private val _selectedProgramme = MutableStateFlow<Programme?>(null)
    val selectedProgramme: StateFlow<Programme?> = _selectedProgramme.asStateFlow()

    private val _reservations = MutableStateFlow<List<Reservation>>(emptyList())
    val reservations: StateFlow<List<Reservation>> = _reservations.asStateFlow()

    private val _dueReservation = MutableStateFlow<Reservation?>(null)
    val dueReservation: StateFlow<Reservation?> = _dueReservation.asStateFlow()

    // 默认引擎 mpv（2026-12-12）：DataStore 没存过值时 AppStore 默认给 MPV，
    // 这里初始值也跟 MPV 对齐，界面启动即按 mpv 排布。已存过的偏好由
    // store.engine 的 collect 回填，_engine 会被覆盖，不会丢用户选择。
    private val _engine = MutableStateFlow(Engine.MPV)
    val engine: StateFlow<Engine> = _engine.asStateFlow()

    private val _aspect = MutableStateFlow(AspectMode.ORIGINAL)
    val aspect: StateFlow<AspectMode> = _aspect.asStateFlow()

    private val _autoResume = MutableStateFlow(true)
    val autoResume: StateFlow<Boolean> = _autoResume.asStateFlow()
    private val _digitSwitch = MutableStateFlow(true)
    val digitSwitch: StateFlow<Boolean> = _digitSwitch.asStateFlow()
    private val _autoReconnect = MutableStateFlow(true)
    val autoReconnect: StateFlow<Boolean> = _autoReconnect.asStateFlow()
    private val _backToPrev = MutableStateFlow(true)
    val backToPrev: StateFlow<Boolean> = _backToPrev.asStateFlow()

    private val _playlistSources = MutableStateFlow<List<SourceEntry>>(emptyList())
    val playlistSources: StateFlow<List<SourceEntry>> = _playlistSources.asStateFlow()
    private val _epgSources = MutableStateFlow<List<SourceEntry>>(emptyList())
    val epgSources: StateFlow<List<SourceEntry>> = _epgSources.asStateFlow()
    private val _epgApis = MutableStateFlow<List<EpgApiSource>>(emptyList())
    val epgApis: StateFlow<List<EpgApiSource>> = _epgApis.asStateFlow()
    private val _epgLastUpdate = MutableStateFlow(0L)
    val epgLastUpdate: StateFlow<Long> = _epgLastUpdate.asStateFlow()
    private val _epgRetentionDays = MutableStateFlow(7L)
    val epgRetentionDays: StateFlow<Long> = _epgRetentionDays.asStateFlow()
    private val _epgUpdateOnStart = MutableStateFlow(true)
    val epgUpdateOnStart: StateFlow<Boolean> = _epgUpdateOnStart.asStateFlow()
    private val _epgUpdateOnChange = MutableStateFlow(true)
    val epgUpdateOnChange: StateFlow<Boolean> = _epgUpdateOnChange.asStateFlow()
    private val _epgIdMap = MutableStateFlow<Map<String, String>>(emptyMap())
    val epgIdMap: StateFlow<Map<String, String>> = _epgIdMap.asStateFlow()

    /** 是否显示频道数字号：关掉后，频道列表的序号、信息栏大号、主菜单分组里的频道数都隐藏。 */
    private val _showChannelNumbers = MutableStateFlow(true)
    val showChannelNumbers: StateFlow<Boolean> = _showChannelNumbers.asStateFlow()
    fun setShowChannelNumbers(v: Boolean) = viewModelScope.launch { store.setShowChannelNumbers(v) }

    /** 是否显示台标：关掉后，信息栏和频道列表都不显示台标图，只留频道名。 */
    private val _showLogo = MutableStateFlow(true)
    val showLogo: StateFlow<Boolean> = _showLogo.asStateFlow()
    fun setShowLogo(v: Boolean) = viewModelScope.launch { store.setShowLogo(v) }

    /** 主菜单背景遮罩强度（百分比）：默认 70（亮客厅），夜间 45–55。 */
    private val _maskStrength = MutableStateFlow(70)
    val maskStrength: StateFlow<Int> = _maskStrength.asStateFlow()
    fun setMaskStrength(v: Int) = viewModelScope.launch { store.setMaskStrength(v) }

    /** 主菜单聚焦高亮滑动条（0–30，默认 8，即现在的值）：聚焦行底色 + 高亮都用这个 alpha。 */
    private val _focusHighlightAlpha = MutableStateFlow(8)
    val focusHighlightAlpha: StateFlow<Int> = _focusHighlightAlpha.asStateFlow()
    fun setFocusHighlightAlpha(v: Int) = viewModelScope.launch { store.setFocusHighlightAlpha(v) }

    /** 主菜单没聚焦高亮滑动条（×10：5–30，即 0.5×–3.0×，默认 10 = 1.0×，即现在的值）。 */
    private val _unfocusedHighlightScale = MutableStateFlow(10)
    val unfocusedHighlightScale: StateFlow<Int> = _unfocusedHighlightScale.asStateFlow()
    fun setUnfocusedHighlightScale(v: Int) = viewModelScope.launch { store.setUnfocusedHighlightScale(v) }

    /** 界面大小（百分比）：50–100，默认 75（0.75 倍）。 */
    private val _uiScalePercent = MutableStateFlow(75)
    val uiScalePercent: StateFlow<Int> = _uiScalePercent.asStateFlow()
    fun setUiScalePercent(v: Int) = viewModelScope.launch { store.setUiScalePercent(v) }

    /** 台标来源：folder = APK 里 assets/logos 文件夹（默认），source = 直播源自带 tvg-logo。 */
    private val _logoSource = MutableStateFlow("folder")
    val logoSource: StateFlow<String> = _logoSource.asStateFlow()
    fun setLogoSource(v: String) = viewModelScope.launch { store.setLogoSource(v) }

    /** 设备总内存（GB，ActivityManager 一次读出缓存）：只供音效 AUTO
     *  层级判定（>=2GB 才 Tier2）与 EQ 缩减用。画质已改纯手动、不再按
     *  设备自动识别（2026-12-15），这个读数与画质无关。读不到返回 0。 */
    private val deviceRamGb: Double = runCatching {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.totalMem / (1024.0 * 1024.0 * 1024.0)
    }.getOrDefault(0.0)

    /** 画质初始值（2026-12-15 用户定：纯手动，默认所有滤镜全关含 CAS，
     *  不做设备自动识别）：新装、恢复默认、崩溃重启都用这份全关初始值；
     *  要增强用户手动开，手动选择存盘保持、换台重启都在。 */
    fun defaultPictureSettings(): PictureSettings = PictureSettings()

    /** 画质重置完成信号：重置（更新清回全关 / 崩溃重启清回全关）落盘前
     *  不开始收画质存盘值，免得旧重链在重置完成前先挂上。初始值本身
     *  就是全关，门控期间画面是原始 mpv。 */
    private val pictureResetDone = CompletableDeferred<Unit>()
    /** 本次启动是否崩溃重启（init 里判定）：决定重置走一次性还是无条件。 */
    private var crashRestartPending = false

    /** 画质增强设置（mpv 专属）：面板改动即生效，写回 AppStore 自动保存。
     *  初始值全关，存盘的手动选择在重置门控放行后由收集器回填。 */
    private val _pictureSettings = MutableStateFlow(defaultPictureSettings())
    val pictureSettings: StateFlow<PictureSettings> = _pictureSettings.asStateFlow()
    fun setPictureSettings(s: PictureSettings) {
        _pictureSettings.value = s
        viewModelScope.launch {
            // Anime4K 开自动关 AI 超分和降噪（Restore 自带降噪）；关了不自动恢复，
            // 所以这里原样存 UI 传来的值，互斥逻辑在面板里做。
            // 整组一次原子 edit 落盘：连开多个滤镜时旧快照的写任务交错
            // 不再能把新开关覆盖回关（2026-12-15 手动开滤镜没效果根因之一）。
            store.setPictureSettings(s)
        }
    }

    /** 音效设置（mpv 专属）：面板改动即生效，写回 AppStore 自动保存。 */
    private val _audioSettings = MutableStateFlow(AudioSettings())
    val audioSettings: StateFlow<AudioSettings> = _audioSettings.asStateFlow()

    /** 当前流直播/点播分类（V1.2）：mpv 读 duration/seekable 分类后上报；
     *  默认 LIVE（直播安全档：证据确凿是点播才放宽，不确定一律按直播）。
     *  面板靠它决定远场提示，下发靠它决定 IR 裁剪上限。 */
    private val _audioStreamKind = MutableStateFlow(AudioStreamKind.LIVE)
    val audioStreamKind: StateFlow<AudioStreamKind> = _audioStreamKind.asStateFlow()
    fun onAudioStreamKind(kind: AudioStreamKind) {
        _audioStreamKind.value = kind
    }

    /** Tier2 探测缓存（AppStore）：结果 "PASS"/"FAIL" + 版本指纹（App versionName）。
     *  版本对不上（升级过）视为没测过，下次用到 Tier2 时重测。 */
    private val _audioTier2ProbeResult = MutableStateFlow<String?>(null)
    private val _audioTier2ProbeVersion = MutableStateFlow<String?>(null)
    /** 极客永远不变灰（2026-12-15 用户定）：此标志恒 false，仅保留兼容
     *  面板参数。探测 FAIL 只记会话级（tier2SessionFailed），不落盘、
     *  不锁极客，手动选极客随时重新探测。 */
    private val _audioTier2ProbeFailed = MutableStateFlow(false)
    val audioTier2ProbeFailed: StateFlow<Boolean> = _audioTier2ProbeFailed.asStateFlow()
    /** Tier1 并联图（asplit/amix）探测缓存（殿堂级 Phase 2，与 Tier2 同模式）：
     *  结果 "PASS"/"FAIL" + 版本指纹（App versionName），版本对不上视为没测过。 */
    private val _audioTier1ParallelProbeResult = MutableStateFlow<String?>(null)
    private val _audioTier1ParallelProbeVersion = MutableStateFlow<String?>(null)
    /** Tier1 并联探测结论：true=通过，false=失败（引擎直接串行回退、不再探），
     *  null=没测过/版本过期（引擎下发并联图后现场测）。MainActivity 把它喂给引擎。 */
    private val _audioTier1ParallelProbePassed = MutableStateFlow<Boolean?>(null)
    val audioTier1ParallelProbePassed: StateFlow<Boolean?> = _audioTier1ParallelProbePassed.asStateFlow()
    private val appVersionName: String = runCatching {
        @Suppress("DEPRECATION")
        app.packageManager.getPackageInfo(app.packageName, 0).versionName
    }.getOrNull() ?: "unknown"
    /** Tier2 本会话探测失败（不落盘）：AUTO 本会话不再重试防刷屏；
     *  手动选极客清掉它并重新探测。旧版本落盘的 FAIL 一律忽略——
     *  一次误判永久锁兼容就是这么来的（2026-12-15 修）。 */
    private var tier2SessionFailed = false
    private var tier1ParallelSessionFailed = false
    /** 探测结论：true=通过（落盘 PASS 或本会话通过），false=本会话失败，
     *  null=没测过（用到时现场测）。落盘 FAIL 不认。 */
    private fun tier2ProbePassed(): Boolean? {
        if (tier2SessionFailed) return false
        if (_audioTier2ProbeVersion.value != appVersionName) return null
        return if (_audioTier2ProbeResult.value == "PASS") true else null
    }
    private fun refreshTier2ProbeFailed() {
        _audioTier2ProbeFailed.value = false
    }
    /** Tier1 并联探测结论（规则同 Tier2：PASS 落盘，FAIL 只记会话）。 */
    private fun tier1ParallelProbePassed(): Boolean? {
        if (_audioTier1ParallelProbeVersion.value == appVersionName &&
            _audioTier1ParallelProbeResult.value == "PASS"
        ) return true
        return null
    }
    private fun refreshTier1ParallelProbePassed() {
        _audioTier1ParallelProbePassed.value = tier1ParallelProbePassed()
    }
    /** mpv Tier1 并联图探测完回调：PASS 落盘，FAIL 只记会话（引擎内
     *  闩锁本会话串行回退，下次启动/手动选极客重探）。不弹提示。 */
    fun onAudioTier1ParallelProbeResult(passed: Boolean) {
        if (passed) {
            tier1ParallelSessionFailed = false
            _audioTier1ParallelProbeResult.value = "PASS"
            _audioTier1ParallelProbeVersion.value = appVersionName
            refreshTier1ParallelProbePassed()
            viewModelScope.launch { store.setAudioTier1ParallelProbe("PASS", appVersionName) }
        } else {
            tier1ParallelSessionFailed = true
        }
    }
    /** mpv Tier2 探测完回调：PASS 落盘；FAIL 只记会话并提示一次，
     *  不落盘、不锁极客（手动再选极客重新探测）。用户选择不被改写。 */
    fun onAudioTier2ProbeResult(passed: Boolean) {
        if (passed) {
            tier2SessionFailed = false
            _audioTier2ProbeResult.value = "PASS"
            _audioTier2ProbeVersion.value = appVersionName
            refreshTier2ProbeFailed()
            viewModelScope.launch { store.setAudioTier2Probe("PASS", appVersionName) }
        } else {
            val firstFailThisSession = !tier2SessionFailed
            tier2SessionFailed = true
            if (firstFailThisSession && _audioSettings.value.renderMode != "COMPAT") {
                showStatus("当前设备不支持极客模式，已使用兼容模式")
            }
        }
    }

    /**
     * 渲染模式 → 实际层级（V1.2，ViewModel 只做解析，构建在 AudioEngine 核心）：
     * - 兼容（COMPAT）：锁 Tier1（aecho 轻量链，老电视稳）。
     * - 极客（GEEK）：锁 Tier2（afir 卷积），但探测已确认失败时降 Tier1
     *   （绝不下发会静音的链）；没测过先按 Tier2 下发，mpv 现场探测，
     *   被拒自动降 Tier1 并回调缓存。极客是用户明选，不看内存门槛。
     * - 自动（AUTO）：总内存 >=2GB 且探测未确认失败才 Tier2，否则 Tier1。
     *   没测过同样先试 Tier2 现场探测（一次，之后走缓存）。
     * 音乐厅关/环绕开时 Tier2 本就用不上，核心会自动走 Tier1 链并记 notes，
     * 这里不重复判断。用户存的 renderMode 永不被自动检测改写。
     */
    fun resolvedAudioTier(s: AudioSettings = _audioSettings.value): AudioTier {
        val probe = tier2ProbePassed()
        return when (s.renderMode) {
            "COMPAT" -> AudioTier.TIER1
            "GEEK" -> if (probe == false) AudioTier.TIER1 else AudioTier.TIER2
            else -> if (deviceRamGb >= 2.0 && probe != false) AudioTier.TIER2 else AudioTier.TIER1
        }
    }

    fun setAudioSettings(s: AudioSettings) {
        // 互斥兜底：环绕和音乐厅不同时开（面板选档时已保证，这里再拦一次防存盘状态不一致）；
        // 环绕优先，和 AudioChainBuilder 的顺序一致。
        val clamped = s.copy(volumeGainDb = s.volumeGainDb.coerceIn(0, 12))
        val norm = if (clamped.surroundLevel != "OFF" && clamped.concertHallLevel != "OFF") {
            clamped.copy(concertHallLevel = "OFF")
        } else clamped
        val prev = _audioSettings.value
        _audioSettings.value = norm
        // 手动选极客（2026-12-15）：永远可选、不变灰；清会话失败标记并
        // 让引擎清闩锁重新探测，真不支持才在探测结论出来时提示，
        // 选择当下不预先弹“不支持”。Media3 状态下引擎忽略重探，只存偏好。
        if (norm.renderMode == "GEEK" && prev.renderMode != "GEEK") {
            tier2SessionFailed = false
            tier1ParallelSessionFailed = false
            onAudioReprobeRequest?.invoke()
        }
        viewModelScope.launch {
            store.setAudioSurround(norm.surroundLevel)
            store.setAudioConcertHall(norm.concertHallLevel)
            store.setAudioReverbDelay(norm.reverbDelay)
            store.setAudioEchoDelay(norm.echoDelay)
            store.setAudioVocalBoost(norm.vocalBoost)
            store.setAudioVolumeLeveling(norm.volumeLeveling)
            store.setAudioPreset(norm.preset)
            store.setAudioRenderMode(norm.renderMode)
            store.setAudioSpaceLevel(norm.spaceLevel)
            store.setAudioVolumeGainDb(norm.volumeGainDb)
        }
    }

    /** 信息栏按钮排是否展开：换台时只显示极简信息，按确认/下键才展开按钮排。 */
    private val _controlsVisible = MutableStateFlow(false)
    val controlsVisible: StateFlow<Boolean> = _controlsVisible.asStateFlow()
    fun showControls() {
        _controlsVisible.value = true
        resetFocusedButton()
    }
    fun hideControls() { _controlsVisible.value = false }

    // 信息栏按钮排的“当前是第几个按钮”：按状态记，不靠 Compose 焦点。
    // 遥控左/右改这个值，OK 按这个值去点对应的按钮；焦点落不上也不会死键。
    // 按钮排顺序与 InfoBar.kt / MainActivity.infoBarActions() 一致：
    // 节目单、线路、暂停/继续、比例、切引擎、（mpv 才有）音效、（mpv 才有）画质增强、设置。
    // Media3 6 个，mpv 8 个。
    private val _focusedButton = MutableStateFlow(0)
    val focusedButton: StateFlow<Int> = _focusedButton.asStateFlow()
    fun infoBarButtonCount(): Int = if (_engine.value == Engine.MPV) 8 else 6
    fun resetFocusedButton() { _focusedButton.value = 0 }
    fun moveFocusedButton(delta: Int) {
        val count = infoBarButtonCount().coerceAtLeast(1)
        _focusedButton.value = (_focusedButton.value + delta).coerceIn(0, count - 1)
        pokeInfoBarTimer()
    }
    private fun clampFocusedButton() {
        val count = infoBarButtonCount().coerceAtLeast(1)
        _focusedButton.value = _focusedButton.value.coerceIn(0, count - 1)
    }

    /** 台标文件名规范化：去后缀（高清/HD/4K/标清/超清）、去空格、去横杠下划线、小写，方便模糊配对。 */
    private fun normLogoName(s: String): String {
        var t = s.lowercase()
        for (w in listOf("高清", "超清", "标清", "hd", "4k", "uhd", "fhd")) t = t.replace(w, "")
        t = t.replace(" ", "").replace("-", "").replace("_", "").replace("·", "")
        return t
    }

    /** APK 里 assets/logos 的台标：规范化文件名 -> file:///android_asset/... 地址。
     *  启动时同步建好（只是列文件名，很快），并且是 Compose state，建好界面自动刷新，
     *  台标秒显示；以前用普通变量存文件夹里的图，建好界面不知道，重开 App 台标就不显示。 */
    private var assetLogoMap by mutableStateOf<Map<String, String>>(emptyMap())
    /** 台标映射表持久化（2026-12-15 启动优化）：第一次扫 assets/logos
     *  建表后存 filesDir/logo-map-cache.txt（首行记 APK 更新时间），
     *  之后启动直接读表不再扫；APK 更新（往 APK 里加台标重装）后
     *  更新时间变了自动重扫。读表失败回退扫描，绝不因缓存没台标。 */
    private fun rebuildAssetLogoMap() {
        val app = getApplication<Application>()
        val stamp = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val cacheFile = File(app.filesDir, "logo-map-cache.txt")
        val cached = runCatching {
            val lines = cacheFile.readLines()
            if (lines.firstOrNull()?.toLongOrNull() != stamp) null
            else lines.drop(1).mapNotNull { line ->
                val i = line.indexOf('\t')
                if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
            }.toMap().takeIf { it.isNotEmpty() }
        }.getOrNull()
        if (cached != null) {
            assetLogoMap = cached
            // 1.2-test：只预取当前台可见+相邻（限并发 4、账本去重），
            // 不再全量入队和起播抢 CPU（#342 启动黑屏教训）。
            prefetchLogosAroundCurrent()
            return
        }
        val m = mutableMapOf<String, String>()
        runCatching {
            val names = app.assets.list("logos") ?: emptyArray()
            for (name in names) {
                val lower = name.lowercase()
                if (!(lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp"))) continue
                val base = name.substringBeforeLast(".")
                m[normLogoName(base)] = "file:///android_asset/logos/$name"
            }
        }
        assetLogoMap = m
        if (m.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    cacheFile.writeText(
                        stamp.toString() + "\n" +
                            m.entries.joinToString("\n") { "${it.key}\t${it.value}" }
                    )
                }
            }
            // 1.2-test：不再全量预取内置台标，只预取当前台可见+相邻。
            prefetchLogosAroundCurrent()
        }
    }

    // 台标预取限并发（1.2-test）：最多 4 张同时解码/下载，只预取菜单
    // 可见行 ±相邻一屏（见 prefetchLogosAround），不再全量几百张一起
    // 入队和起播/遥控抢 CPU 带宽。已预取过的 URL 记账不重复入队；
    // 真正显示的那张仍由 ChannelLogo 的 AsyncImage 按需加载，不受影响。
    private val logoPrefetchSemaphore = Semaphore(4)
    private val logoPrefetchSeen = mutableSetOf<String>()
    private val pendingLogoUrls = mutableSetOf<String>()

    private fun enqueueLogoPrefetch(urls: Collection<String>) {
        // 1.3-test：菜单打开时台标预取让路（滚动/合成优先），关菜单再跑
        if (_menuOpen.value) {
            synchronized(pendingLogoUrls) { pendingLogoUrls += urls }
            return
        }
        val fresh = synchronized(logoPrefetchSeen) {
            // 账本封顶：滚遍几千台后清空重记（最多重复预取一轮），
            // 不让 URL 集合在低配电视上无上限涨。
            if (logoPrefetchSeen.size > 3_000) logoPrefetchSeen.clear()
            urls.distinct().filter { logoPrefetchSeen.add(it) }
        }
        if (fresh.isEmpty()) return
        // 首帧后才预取（本地解码/下载抢资源会拖首帧），门控不变。
        runAfterFirstFrame {
            val app = getApplication<Application>()
            val loader = Coil.imageLoader(app)
            viewModelScope.launch(Dispatchers.IO) {
                coroutineScope {
                    fresh.map { url ->
                        async {
                            logoPrefetchSemaphore.withPermit {
                                runCatching {
                                    loader.execute(
                                        ImageRequest.Builder(app).data(url).size(300, 180).crossfade(false).memoryCacheKey(url + "|300x180").build()
                                    )
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        }
    }

    /** 只预取可见+相邻：以 centerIndex 为中心 ±8 行（约一屏可见行 +
     *  上下各一屏相邻），菜单滚动/换台时调用，账本去重所以连按不叠队。
     *  URL 选择放进首帧门内：启动时台标来源/开关设置可能还没读完，
     *  门开时再选不会误判（和原来全量预取的门控时机一致）。 */
    fun prefetchLogosAround(channels: List<Channel>, centerIndex: Int, radius: Int = 8) {
        if (channels.isEmpty()) return
        val center = centerIndex.coerceIn(0, channels.size - 1)
        val window = channels.subList(
            (center - radius).coerceAtLeast(0),
            (center + radius + 1).coerceAtMost(channels.size),
        )
        runAfterFirstFrame {
            if (!_showLogo.value) return@runAfterFirstFrame
            enqueueLogoPrefetch(window.mapNotNull { logoFor(it) })
        }
    }

    /** 当前台所在分组里预取可见+相邻（换台/台标表建好时调）。 */
    private fun prefetchLogosAroundCurrent() {
        val cur = _current.value ?: return
        val group = channelsInGroup(cur.group)
        val idx = group.indexOfFirst { it.id == cur.id }
        if (idx >= 0) prefetchLogosAround(group, idx)
    }

    /** 台标：按来源开关走。folder（默认）只用 APK 里 assets/logos 的图；source 只用直播源自带 tvg-logo。关掉显示开关就返回空。 */
    fun logoFor(channel: Channel): String? {
        if (!_showLogo.value) return null
        return when (_logoSource.value) {
            "source" -> channel.logo
            else -> assetLogoMap[normLogoName(channel.name)]
        }
    }

    /** 清除台标缓存：删掉以前拷到 App 目录的旧台标（filesDir/logos）和 Coil 的图片缓存。
     *  只清 App 自己的缓存，绝不碰你手机原文件夹里的图。清完下次打开会重新加载。 */
    fun clearLogoCache() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { File(getApplication<Application>().filesDir, "logos").deleteRecursively() }
            runCatching { File(getApplication<Application>().filesDir, "logo-map-cache.txt").delete() }
            runCatching { Coil.imageLoader(getApplication()).diskCache?.clear() }
            withContext(Dispatchers.Main) {
                showStatus("台标缓存已清除，下次打开重新加载")
            }
        }
    }

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()
    /** 提示条出现的时间戳（毫秒）：界面用现成的 1 秒时钟对表，超过 3 秒直接藏，
     *  不依赖协程计时器——电视上计时任务偶尔跑不完，提示会挂住不消失。 */
    private val _statusShownAt = MutableStateFlow(0L)
    val statusShownAt: StateFlow<Long> = _statusShownAt.asStateFlow()
    /** 提示序号：每次新提示 +1，界面计时以序号为键，保证每条提示
     *  都有自己独立的 3 秒计时，不被同文/重组吞掉。 */
    private val _statusSeq = MutableStateFlow(0)
    val statusSeq: StateFlow<Int> = _statusSeq.asStateFlow()
    /** 提示条 3 秒自动消失的计时器：showStatus 每次都取消上一个、重新计时，
     *  这样同样一句话连弹两次也不会卡住不消失（之前靠 FrostedStatusToast 里
     *  LaunchedEffect(text) 计时，同样文字不重启定时器，提示就挂住了，
     *  多按返回还撞上闪退）。报错条“直播源加载失败”不自动消失，不启动计时。 */
    private var statusJob: Job? = null

    private val _loadingPlaylist = MutableStateFlow(false)
    val loadingPlaylist: StateFlow<Boolean> = _loadingPlaylist.asStateFlow()

    private var digitJob: Job? = null
    private val _digitBuffer = MutableStateFlow("")
    val digitBuffer: StateFlow<String> = _digitBuffer.asStateFlow()

    private var previousChannel: Channel? = null
    private var xmltvCache: Map<String, List<Programme>> = emptyMap()

    init {
        // 台标表挪后台建（2026-12-20 首帧优先）：读映射缓存/扫 assets
        // 都在 IO 线程，不挡主线程首帧；建好是 Compose state，界面
        // 自动刷新补上台标（启动全屏本就不显示信息栏，无感知）。
        viewModelScope.launch(Dispatchers.IO) { rebuildAssetLogoMap() }
        // 崩溃重启判定（2026-12-15 用户定）：标记还在 = 上次异常退出。
        // 正常路径：进初始 mpv（画质清回全关，见下面重置门控），
        // 不强制 Media3、不改存盘引擎偏好、不弹提醒（用户 2026-12-15
        // 要求去掉异常退出提醒）。防死循环：连续崩溃重启计数
        // 到 3 次还没起稳（出首帧+持续播放 10 秒清零），这次才兜底
        // Media3。判定只在启动做一次，之后手动切引擎是正常操作。
        val crashedLastTime = isMpvCrashMarkerSet()
        val crashRestarts = if (crashedLastTime) getLaunchCrashCount() + 1 else 0
        val forceMedia3OnLaunch = crashedLastTime && crashRestarts >= 3
        crashRestartPending = crashedLastTime
        if (forceMedia3OnLaunch) {
            setLaunchCrashCount(0)
            setMpvCrashMarker(false)
        } else if (crashedLastTime) {
            setLaunchCrashCount(crashRestarts)
        }
        var firstEngineLoad = true
        viewModelScope.launch {
            store.engine.catch { }.collect { saved ->
                if (firstEngineLoad) {
                    firstEngineLoad = false
                    when {
                        forceMedia3OnLaunch -> {
                            _engine.value = Engine.MEDIA3
                            clampFocusedButton()
                            onEngineChange?.invoke(Engine.MEDIA3)
                            return@collect
                        }
                        crashedLastTime -> {
                            // 初始 mpv：不管存盘偏好是什么，这次先用 mpv 原始画面；
                            // 存盘偏好不改写，下次正常启动照旧尊重它。
                            _engine.value = Engine.MPV
                            clampFocusedButton()
                            onEngineChange?.invoke(Engine.MPV)
                            return@collect
                        }
                    }
                }
                _engine.value = saved
            }
        }
        viewModelScope.launch {
            store.aspect.catch { }.collect { _aspect.value = it }
        }
        viewModelScope.launch {
            store.autoResume.catch { }.collect { _autoResume.value = it }
        }
        viewModelScope.launch {
            store.digitSwitch.catch { }.collect { _digitSwitch.value = it }
        }
        viewModelScope.launch {
            store.autoReconnect.catch { }.collect { _autoReconnect.value = it }
        }
        viewModelScope.launch {
            store.backToPrev.catch { }.collect { _backToPrev.value = it }
        }
        viewModelScope.launch {
            store.favorites.catch { }.collect { fav ->
                _favorites.value = fav
                rebuildGroups()
            }
        }
        viewModelScope.launch {
            store.epgLastUpdate.catch { }.collect { _epgLastUpdate.value = it }
        }
        viewModelScope.launch {
            store.epgRetentionDays.catch { }.collect { _epgRetentionDays.value = it }
        }
        // 启动收集器合并（2026-12-15 启动优化）：界面类简单设置
        // 合成一个 combine 收集，少起几个协程、少几轮重组；
        // 每个值语义与原来逐个收集完全一致。
        viewModelScope.launch {
            combine(
                store.showLogo.catch { emit(true) },
                store.maskStrength.catch { emit(70) },
                store.focusHighlightAlpha.catch { emit(8) },
                store.unfocusedHighlightScale.catch { emit(10) },
                store.uiScalePercent.catch { emit(75) },
                store.logoSource.catch { emit("folder") },
            ) { v -> v }.collect { v ->
                _showLogo.value = v[0] as Boolean
                _maskStrength.value = v[1] as Int
                _focusHighlightAlpha.value = v[2] as Int
                _unfocusedHighlightScale.value = v[3] as Int
                _uiScalePercent.value = v[4] as Int
                _logoSource.value = v[5] as String
            }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picAiUpscale.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(aiUpscale = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picUpscaleLevel.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(upscaleLevel = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picDeband.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(deband = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picDebandParams.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(debandParams = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picSharpness.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(sharpness = it) }
        }
        // 画质重置（2026-12-15 纯手动）：崩溃重启无条件清回初始全关；
        // 否则一次性清回全关（旧存盘值是历次迁移写进去的，不是用户手动
        // 选择，更新后不要又是以前设置），标记置位后永不再清，手动选择
        // 保持。重置在 AppStore 一次原子 edit 里完成；完成前画质收集器
        // 被 pictureResetDone 门控，旧重链不会先挂上。收藏/源/音效不动。
        viewModelScope.launch {
            try {
                if (crashRestartPending) store.resetPictureToInitial()
                else store.resetPictureToInitialOnce()
            } catch (e: Exception) {
                // 1.2-test 日志全关（UI 侧）：重置失败静默走 finally 放行，
                // 画质收集器照常启动；崩溃日志由系统留，不在这里打 Log。
            } finally {
                if (!pictureResetDone.isCompleted) pictureResetDone.complete(Unit)
            }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picDenoise.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(denoise = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picSigmoid.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(sigmoid = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picSigmoidLevel.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(sigmoidLevel = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picAnime4k.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(anime4k = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picColorPreset.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(colorPreset = it) }
        }
        viewModelScope.launch {
            pictureResetDone.await()
            store.picMemc.distinctUntilChanged().catch { }.collect { _pictureSettings.value = _pictureSettings.value.copy(memc = it) }
        }
        // 音效设置：存盘值读回来（第一次打开全是默认值：全关、预设原声）。
        // 先跑一次音乐厅、人声增强的布尔→档位迁移，再开始收数。
        viewModelScope.launch { store.migrateAudioConcertHall() }
        viewModelScope.launch { store.migrateAudioVocalBoost() }
        viewModelScope.launch {
            store.audioSurround.catch { }.collect { _audioSettings.value = _audioSettings.value.copy(surroundLevel = it) }
        }
        viewModelScope.launch {
            store.audioConcertHall.catch { }.collect {
                val level = it.takeIf { v -> v in setOf("OFF", "LOW", "MEDIUM", "HIGH") } ?: "OFF"
                _audioSettings.value = _audioSettings.value.copy(concertHallLevel = level)
            }
        }
        viewModelScope.launch {
            store.audioReverbDelay.catch { }.collect {
                val level = it.takeIf { v -> v in setOf("OFF", "LOW", "MEDIUM", "HIGH") } ?: "OFF"
                _audioSettings.value = _audioSettings.value.copy(reverbDelay = level)
            }
        }
        viewModelScope.launch {
            store.audioEchoDelay.catch { }.collect {
                val level = it.takeIf { v -> v in setOf("OFF", "LOW", "MEDIUM", "HIGH") } ?: "OFF"
                _audioSettings.value = _audioSettings.value.copy(echoDelay = level)
            }
        }
        viewModelScope.launch {
            store.audioVocalBoost.catch { }.collect {
                val level = it.takeIf { v -> v in setOf("OFF", "LOW", "MEDIUM", "HIGH") } ?: "OFF"
                _audioSettings.value = _audioSettings.value.copy(vocalBoost = level)
            }
        }
        viewModelScope.launch {
            store.audioVolumeLeveling.catch { }.collect { _audioSettings.value = _audioSettings.value.copy(volumeLeveling = it) }
        }
        viewModelScope.launch {
            store.audioPreset.catch { }.collect { _audioSettings.value = _audioSettings.value.copy(preset = it) }
        }
        // V1.2 三个新字段：存盘值读回来（新装/老存档没存过就是自动/中场/+0dB，旧设置照常）。
        viewModelScope.launch {
            store.audioRenderMode.catch { }.collect {
                val level = it.takeIf { v -> v in setOf("AUTO", "COMPAT", "GEEK") } ?: "AUTO"
                _audioSettings.value = _audioSettings.value.copy(renderMode = level)
            }
        }
        viewModelScope.launch {
            store.audioSpaceLevel.catch { }.collect {
                val level = it.takeIf { v -> v in setOf("NEAR", "MID", "FAR") } ?: "MID"
                _audioSettings.value = _audioSettings.value.copy(spaceLevel = level)
            }
        }
        viewModelScope.launch {
            store.audioVolumeGainDb.catch { }.collect {
                _audioSettings.value = _audioSettings.value.copy(volumeGainDb = it.coerceIn(0, 12))
            }
        }
        viewModelScope.launch {
            store.audioTier2ProbeResult.catch { }.collect {
                _audioTier2ProbeResult.value = it
                refreshTier2ProbeFailed()
            }
        }
        viewModelScope.launch {
            store.audioTier2ProbeVersion.catch { }.collect {
                _audioTier2ProbeVersion.value = it
                refreshTier2ProbeFailed()
            }
        }
        viewModelScope.launch {
            store.audioTier1ParallelProbeResult.catch { }.collect {
                _audioTier1ParallelProbeResult.value = it
                refreshTier1ParallelProbePassed()
            }
        }
        viewModelScope.launch {
            store.audioTier1ParallelProbeVersion.catch { }.collect {
                _audioTier1ParallelProbeVersion.value = it
                refreshTier1ParallelProbePassed()
            }
        }
        viewModelScope.launch {
            store.showChannelNumbers.catch { }.collect { _showChannelNumbers.value = it }
        }
        viewModelScope.launch {
            store.epgUpdateOnStart.catch { }.collect { _epgUpdateOnStart.value = it }
        }
        viewModelScope.launch {
            store.epgUpdateOnChange.catch { }.collect { _epgUpdateOnChange.value = it }
        }
        viewModelScope.launch {
            // 预约持久化：记录存 DataStore，重启后读回；过期（节目已结束）才清理，
            // 未到点的重新登记闹钟（重启/关机后闹钟会丢，靠这里补登记）。
            val nowR = System.currentTimeMillis()
            val loadedR = store.reservations()
            val keptR = loadedR.filter { r ->
                if (r.endMillis > 0) r.endMillis > nowR else r.startMillis > nowR - 6 * 3600_000L
            }
            _reservations.value = keptR
            if (keptR.size != loadedR.size) store.saveReservations(keptR)
            keptR.filter { it.startMillis > nowR }
                .forEach { ReservationReceiver.schedule(getApplication(), it) }
            _playlistSources.value = store.playlistSources()
            _epgSources.value = store.epgSourcesWithDefaults()
            _epgApis.value = store.epgApiSources()
            _epgIdMap.value = store.epgIdMap()
            epgRepo.setIdMap(_epgIdMap.value)
            // 启动：先读盘里的解析缓存（秒开），12 小时内更新过就不下载；
            // 过期了也先显示旧数据，等播起来 8 秒后再后台更新，不跟启动抢资源。
            // 当前台的节目单来自读盘缓存 / 3 天快解析，不走接口。
            // EPG 读盘解析 + 后台更新都等首帧（2026-12-20）：解析大
            // XMLTV 抢 CPU、下载抢带宽，首帧前一律不跑；死台 12 秒
            // 门控超时也会放行。用户手动开节目单走 loadEpgFor 按需
            // 解析，不受门控影响。优先级分组发布逻辑不变。
            val epgUpdateOnStart = store.epgUpdateOnStart.first()
            runAfterFirstFrame {
                loadEpgDiskCache()
                if (epgUpdateOnStart) {
                    scheduleDelayedEpgUpdate()
                } else {
                    _epgLoading.value = false
                }
            }
        }
        // 时钟（2026-12-13 周期隔离）：只有界面真需要时才 1 秒一跳——
        // 信息条开着（进度条/剩余分钟）、不在全屏播放页（菜单/节目单/设置
        // 页眉时钟）、或有提示条在显示（过期清理）。全屏干净播放时不写
        // _nowMillis，根 Compose 不再每秒被唤醒重组；只留一个 5 秒一次的
        // 状态检查（提示过期兜底，正常情况下提示一出现就切回 1 秒档）。
        // 可见性一变 collectLatest 立刻切换并先写一拍当前时间，信息条/
        // 菜单打开那一刻时钟就是准的，不用等下一个周期。
        // 提示条 3 秒自动消失三重保障不变：restartStatusTimer 单次计时、
        // 这里 1 秒档的过期清理、MainActivity 用实时时钟的条件兜底。
        // 报错条（“直播源加载失败”）不自动消失，不动它。
        viewModelScope.launch {
            combine(_screen, _infoBarVisible, _menuOpen, _status) { screen, infoVisible, menuOpen, status ->
                screen != Screen.PLAYER || infoVisible || menuOpen || status != null
            }.distinctUntilChanged().collectLatest { clockNeeded ->
                if (clockNeeded) {
                    while (true) {
                        val now = System.currentTimeMillis()
                        _nowMillis.value = now
                        val text = _status.value
                        if (text != null && !text.contains("直播源加载失败") &&
                            now - _statusShownAt.value >= 3000L
                        ) {
                            clearStatus()
                        }
                        delay(1_000)
                    }
                } else {
                    while (true) {
                        delay(5_000)
                        val now = System.currentTimeMillis()
                        val text = _status.value
                        if (text != null && !text.contains("直播源加载失败") &&
                            now - _statusShownAt.value >= 3000L
                        ) {
                            clearStatus()
                        }
                    }
                }
            }
        }
        // 当前节目预计算（1.2-test）：EPG 变化或跨分钟时算一遍
        // channelId -> 当前节目/进度，菜单行只查 map。分钟信号借
        // _nowMillis 的分钟位去重——菜单/信息栏可见时它才 1 秒一跳，
        // 全屏干净播放时不跳、这里也不空转；打开菜单那一拍时钟
        // 立刻写当前时间，预计算随即刷新，不会显示上一分钟的节目。
        viewModelScope.launch {
            combine(
                _epg,
                _nowMillis.map { it / 60_000L }.distinctUntilChanged(),
            ) { epg, minute -> epg to minute }
                .collect { (epg, _) ->
                    // 用触发那一刻的真实时间查（分钟内开始的节目不迟到
                    // 一分钟才显示）；触发本身只在跨分钟/EPG 变化时发生。
                    // 全频道扫描放 Default 线程：EPG 大时不在主线程
                    // 每分钟卡一拍遥控；collect 内串行执行不乱序。
                    val now = System.currentTimeMillis()
                    _nowProgrammes.value = withContext(Dispatchers.Default) {
                        epg.mapNotNull { (channelId, programmes) ->
                            programmes.firstOrNull {
                                now in it.startMillis until it.endMillis
                            }?.let {
                                channelId to NowProgramme(it.title, it.progressAt(now))
                            }
                        }.toMap()
                    }
                }
        }
        // 预约到点检查（App 在前台时弹框确认）
        viewModelScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val due = _reservations.value.firstOrNull {
                    it.startMillis <= now && it.startMillis > now - 5 * 60_000
                }
                if (due != null && _dueReservation.value?.startMillis != due.startMillis) {
                    _dueReservation.value = due
                }
                delay(30_000)
            }
        }
        loadPlaylist()
    }

    /** 状态提示：多条失败不互相覆盖，换行拼在一起，弹窗一次看全。
     *  拼完重计时 3 秒（除非累积文字里有“直播源加载失败”——报错条不自动消失）。 */
    private fun reportStatus(msg: String) {
        // 已有提示在显示时只拼文字、不重置出现时间：反复拼条不能把
        // 3 秒消失期限一再往后推（异常退出提示挂住不消失的教训）。
        _statusShownAt.value = System.currentTimeMillis()
        _statusSeq.value++
        _status.value = _status.value?.let { "$it\n$msg" } ?: msg
        restartStatusTimer()
    }

    /** 提示条 3 秒自动消失的计时器：每次都取消上一个、重新计时。
     *  累积文字里有“直播源加载失败”就不计时（报错条带“知道了”按钮，不自动消失）。 */
    private fun restartStatusTimer() {
        statusJob?.cancel()
        val text = _status.value ?: return
        if (text.contains("直播源加载失败")) return
        val shownAt = _statusShownAt.value
        statusJob = viewModelScope.launch {
            val remain = 3000L - (System.currentTimeMillis() - shownAt)
            if (remain > 0) delay(remain)
            if (_statusShownAt.value == shownAt) clearStatus()
        }
    }

    // ---------- 频道 ----------

    /** 打开就播上次的频道；没有上次记录就播第一个台。 */
    fun loadPlaylist() {
        viewModelScope.launch {
            _loadingPlaylist.value = true
            try {
                val sources = _playlistSources.value
                val active = sources.firstOrNull { it.enabled }
                val list = if (active == null) {
                    // 内置默认源解析挪 IO 线程（2026-12-15 启动优化）：
                    // 主线程同步解析会卡首帧，解析完再回主线程上屏/起播。
                    withContext(Dispatchers.IO) {
                        getApplication<Application>().assets.open("default-playlist.txt").use {
                            com.iptv.tv.data.PlaylistParser.parse(it, "默认直播源")
                        }
                    }
                } else {
                    // 远程源是同步下载，必须放 IO 线程（主线程联网会抛 NetworkOnMainThreadException）。
                    withContext(Dispatchers.IO) { loadSource(active) }
                }
                _channels.value = list
                rebuildGroups()
                // 源台标只预取起始台可见+相邻（1.2-test 限并发），
                // 起始台在下面算出后由 switchChannel 触发相邻预取。
                // 上次频道从 DataStore 读：读失败也不影响列表展示，只是不自动续播。
                val lastId = runCatching { store.lastChannelId.first() }.getOrNull()
                val last = list.firstOrNull { it.id == lastId }
                val first = if (_autoResume.value) last ?: list.firstOrNull() else list.firstOrNull()
                if (first != null) {
                    // 源站预连接（2026-12-15 启动优化）：起播前后台先
                    // DNS+TCP 连一下上次频道主机，mpv 真正拉流时少等
                    // 一轮握手；连不上无所谓，绝不挡播放。
                    preconnectSource(first.urls.firstOrNull())
                    // 首播缓存进内存（2026-12-22）：与引擎创建并行预取
                    // 第一台清单+首片头部，play 时命中本地代理直喂。
                    ZapPrefetch.prefetchNow(first.urls.firstOrNull())
                    switchChannel(first, 0, showInfo = false)
                }
            } catch (e: Exception) {
                // 完整异常链（类名 + 消息 + 原因）：Toast 会截断，见 MainActivity 的错误弹窗。
                reportStatus("直播源加载失败：${e::class.java.name}: ${e.message} | cause: ${e.cause}")
            } finally {
                _loadingPlaylist.value = false
            }
        }
    }

    /** 源站预连接：后台对频道主机做一次 DNS 解析 + TCP 连接后立刻
     *  关掉，暖 DNS 缓存与路由；全程 runCatching、2 秒超时，
     *  失败静默，播放路径零等待。 */
    private fun preconnectSource(url: String?) {
        if (url.isNullOrBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val uri = android.net.Uri.parse(url)
                val host = uri.host ?: return@launch
                val port = when {
                    uri.port > 0 -> uri.port
                    uri.scheme == "https" -> 443
                    else -> 80
                }
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress(host, port), 2_000)
                }
            }
        }
    }

    private fun loadSource(source: SourceEntry): List<Channel> {
        val stream = if (source.url.startsWith("http")) {
            val req = Request.Builder().url(source.url).build()
            val resp = http.newCall(req).execute()
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.byteStream() ?: error("直播源内容为空")
        } else {
            FileInputStream(File(source.url))
        }
        return stream.use { com.iptv.tv.data.PlaylistParser.parse(it, source.name) }
    }

    private fun rebuildGroups() {
        // “全部”已去掉；“我的收藏”一直固定排第一（没收藏时里面是空的），后面是各分组。
        val all = _channels.value
        val base = all.map { it.group }.distinct().filter { it != "全部" }
        val groups = mutableListOf<String>()
        groups += "我的收藏"
        groups += base
        _groups.value = groups
        // 分组预计算（1.2-test）：一次 groupBy 建好每组列表 + 收藏组，
        // 之后菜单计数/频道列/遥控导航只查 map，不再反复 filter 全表。
        // 源里真有分组叫“我的收藏”时与旧行为一致：该名指收藏组。
        val byGroup = all.groupBy { it.group }.toMutableMap()
        byGroup["我的收藏"] = all.filter { it.id in _favorites.value }
        _groupChannels.value = byGroup
        if (_selectedGroup.value !in groups) _selectedGroup.value = groups.firstOrNull() ?: "我的收藏"
    }

    fun channelsInGroup(group: String): List<Channel> =
        _groupChannels.value[group] ?: when (group) {
            // 预计算还没建好（启动极早期）时回退现算，行为不变。
            "我的收藏" -> _channels.value.filter { it.id in _favorites.value }
            else -> _channels.value.filter { it.group == group }
        }

    fun selectGroup(group: String) {
        _selectedGroup.value = group
    }

    // 换台默认弹信息栏：启动那次是 showInfo=false（全屏干净），换台要显示台名/节目
    // （2026-12-07 用户纠正：#218 改成默认 false 是错的，换台也要显示信息栏）。
    fun switchChannel(channel: Channel, line: Int = 0, showInfo: Boolean = true, autoReturnEngine: Boolean = true) {
        // 手动换台 = 新一轮：出错换引擎的“只换一次”重新武装，提示不说谎。
        errorEngineSwitchDone = false
        // mpv 播放开始就立崩溃标记（正常启动路径也覆盖，不只手动切引擎）：
        // 之后真崩了，下次启动能识别异常退出进初始 mpv。
        if (_engine.value == Engine.MPV) setMpvCrashMarker(true)
        // 手动换台时切回 mpv：之前 mpv 播不了回退到 Media3 了，换个台就试回 mpv；
        // mpv 连着 3 次播不出来就不自动切了，留在 Media3，等用户手动点“切 mpv”。
        // 出错自动换线路（tryNextLineOnError）不走这里，免得错误处理里又切引擎。
        // 正在切引擎就不重复切，免得 guard 拦住还把“回退过”的标记清掉了。
        if (autoReturnEngine && _engine.value == Engine.MEDIA3 && fellBackFromMpv && mpvFailStreak < 3 && isEngineSwitching?.invoke() != true) {
            fellBackFromMpv = false
            setEngine(Engine.MPV, manual = false)
        }
        val prev = _current.value
        if (prev != null && prev.id != channel.id) previousChannel = prev
        _current.value = channel
        _currentLine.value = line.coerceIn(0, (channel.urls.size - 1).coerceAtLeast(0))
        // 相邻频道预取登记（2026-12-22 秒播）：上一台/下一台地址
        // 交给 ZapPrefetch，出画面后单连接依次预取；只登记不下载，
        // 不挡换台。遥控/菜单逻辑不动。
        run {
            val list = _channels.value
            val idx = list.indexOf(channel)
            if (idx >= 0 && list.size > 1) {
                ZapPrefetch.setNeighbors(listOf(
                    list[(idx + 1) % list.size].urls.firstOrNull(),
                    list[(idx - 1 + list.size) % list.size].urls.firstOrNull(),
                ).filterNotNull())
            }
        }
        viewModelScope.launch { store.setLastChannel(channel.id) }
        onPlayRequest?.invoke(channel, _currentLine.value)
        if (showInfo) showInfoBar()
        loadEpgFor(channel, _epgDate.value)
        // 台标只预取当前台可见+相邻（限并发 4、去重），下次开菜单秒显示。
        prefetchLogosAroundCurrent()
    }

    fun switchToPrevious() {
        previousChannel?.let { switchChannel(it, 0) }
    }

    fun nextChannel() {
        val list = _channels.value
        val idx = list.indexOf(_current.value)
        if (list.isNotEmpty()) switchChannel(list[(idx + 1).coerceAtLeast(0) % list.size])
    }

    fun prevChannel() {
        val list = _channels.value
        val idx = list.indexOf(_current.value)
        if (list.isNotEmpty()) switchChannel(list[(idx - 1 + list.size) % list.size])
    }

    /** 手动切线路：点一下切下一条，到头了回到第 1 条，循环切。
     * 用 ViewModel 自己的 _currentLine 算下一条（不靠界面传来的值，快速连点也不会算错）。 */
    fun cycleLine() {
        val ch = _current.value ?: return
        if (ch.urls.size <= 1) return
        errorLineStart = -1
        val next = (_currentLine.value + 1) % ch.urls.size
        switchChannel(ch, next)
    }

    fun switchLine(line: Int) {
        val ch = _current.value ?: return
        // 手动切线路：用户接手了，清空自动试线路的起点。
        errorLineStart = -1
        if (line in ch.urls.indices && line != _currentLine.value) switchChannel(ch, line)
    }

    /**
     * 播不了自动试下一条线路：从当前线路的下一条开始，试完一圈还没成返回 false。
     * 由 MainActivity 在播放器进入 ERROR 时调；同一引擎上所有线路都试过才返回 false，
     * 之后再由 MainActivity 决定换引擎（Media3→mpv）还是停在报错。
     */
    private var errorLineStart = -1
    /** 本轮出错里已经因为播不了换过一次引擎了（Media3↔mpv 只换一次，免得来回跳）。 */
    private var errorEngineSwitchDone = false
    /** mpv 连着播不出来的次数：回退到 Media3 一次就 +1，播出来或手动切回 mpv 就清零。
     *  到 3 次就不再自动切回 mpv（留在 Media3），直到用户手动点“切 mpv”，再按这个逻辑重算。 */
    private var mpvFailStreak = 0
    /** 现在是 Media3，是因为 mpv 播不了回退过来的。手动换台时要不要切回 mpv 就看它。 */
    private var fellBackFromMpv = false
    fun tryNextLineOnError(): Boolean {
        val ch = _current.value ?: return false
        if (ch.urls.size <= 1) return false
        if (errorLineStart == -1) errorLineStart = _currentLine.value
        val next = (_currentLine.value + 1) % ch.urls.size
        if (next == errorLineStart) {
            errorLineStart = -1
            return false
        }
        switchChannel(ch, next, autoReturnEngine = false)
        return true
    }

    /** 有一条线路播出来了，清空“试线路”的起点，下次出错重新从当前线路开始试。 */
    fun onLinePlaying() {
        // 首帧真播出来了：放行 EPG/台标等后台活儿（只放一次）。
        flushDeferredAfterFirstFrame()
        errorLineStart = -1
        errorEngineSwitchDone = false
        // mpv 出画面：崩溃标记立住（崩了下次进初始 mpv）。连续崩溃计数
        // 不在这里清——起稳要持续播放 10 秒（onStablePlayback），
        // 出一帧就崩的循环才能被计数抓住。
        if (_engine.value == Engine.MPV) setMpvCrashMarker(true)
        // mpv 播出来了：连败清零，也不是“从 mpv 回退过来”的状态了。
        if (_engine.value == Engine.MPV) {
            mpvFailStreak = 0
            fellBackFromMpv = false
        }
    }

    /**
     * 出错时换引擎兜底：Media3 播不了换 mpv，mpv 播不了换回 Media3。
     * 本轮出错只换一次，换过就返回 false，停在错误提示，不来回切换。
     */
    fun tryFallbackEngineOnError(): Boolean {
        if (errorEngineSwitchDone) return false
        errorEngineSwitchDone = true
        val target = if (_engine.value == Engine.MEDIA3) Engine.MPV else Engine.MEDIA3
        // mpv 播不了回退到 Media3：记下来（手动换台要切回 mpv 就看它），连败 +1。
        if (_engine.value == Engine.MPV) {
            fellBackFromMpv = true
            mpvFailStreak++
        } else {
            fellBackFromMpv = false
        }
        setEngine(target, manual = false)
        return true
    }

    /**
     * mpv 启动失败（默认 mpv 兜底，2026-12-12）：首帧看门狗 8 秒没出画面，
     * 或 mpv 创建/加载直接抛错，由控制器回调到这里。
     * 先弹提示让用户知道在回退，再走 tryFallbackEngineOnError 切回 Media3。
     * 提示先出，Media3 接管要一点时间，提示顶住这段空档，不让用户干看黑屏。
     * 注意：这里不重置 errorEngineSwitchDone——首帧超时本身就是一次出错，
     * tryFallbackEngineOnError 里会置位，本轮不再重复换引擎。
     */
    fun onMpvStartupFailed() {
        if (_engine.value != Engine.MPV) return
        showStatus("mpv 启动失败，已切回 Media3")
        tryFallbackEngineOnError()
    }


    fun toggleFavorite(channel: Channel) {
        viewModelScope.launch {
            // 先记下改之前的状态：_favorites 跟着 DataStore 走，改完马上就变成新状态，
            // 再读就反了，所以提示要按改之前的状态显示。
            val wasFavorite = channel.id in _favorites.value
            store.toggleFavorite(channel.id)
            showStatus(if (wasFavorite) "已取消收藏 ${channel.name}" else "已收藏 ${channel.name}")
        }
    }

    /** 数字键换台：按遥控器数字直接跳频道（1.5 秒内连按组成多位数）。 */
    fun digitPressed(digit: Int) {
        if (!_digitSwitch.value) return
        digitJob?.cancel()
        _digitBuffer.update { (it + digit).takeLast(4) }
        digitJob = viewModelScope.launch {
            delay(1_500)
            val num = _digitBuffer.value.toIntOrNull()
            _digitBuffer.value = ""
            val target = _channels.value.firstOrNull { it.number == num }
            if (target != null) switchChannel(target) else showStatus("没有 $num 号频道")
        }
    }

    // ---------- 界面 ----------

    fun openMenu() {
        // 菜单打开时如果当前分组是空的（比如“我的收藏”里一个台都没有），右边频道
        // 列表就是空的，没有任何一个台能拿到焦点，上下左右和 OK 全没反应。
        // 这时自动切到当前台所在的分组（没有就切第一个非空分组），保证菜单一打开
        // 就有台、当前台能拿到焦点。只在开菜单时跑一次，App 开机不跑，不影响开机速度。
        if (channelsInGroup(_selectedGroup.value).isEmpty()) {
            val currentGroup = _current.value?.group
            val target = if (currentGroup != null && channelsInGroup(currentGroup).isNotEmpty()) {
                currentGroup
            } else {
                _groups.value.firstOrNull { channelsInGroup(it).isNotEmpty() } ?: _selectedGroup.value
            }
            _selectedGroup.value = target
        }
        _menuOpen.value = true
        ZapPrefetch.setMenuOpen(true)
        _screen.value = Screen.MENU
        resetMenuSelection()
    }

    fun closeMenu() {
        _menuOpen.value = false
        ZapPrefetch.setMenuOpen(false)
        _screen.value = Screen.PLAYER
        val pending = synchronized(pendingLogoUrls) {
            pendingLogoUrls.toList().also { pendingLogoUrls.clear() }
        }
        if (pending.isNotEmpty()) enqueueLogoPrefetch(pending)
    }

    fun goTo(screen: Screen) {
        _screen.value = screen
        if (screen != Screen.MENU) { _menuOpen.value = false; ZapPrefetch.setMenuOpen(false) }
        // 进设置/源管理/EPG 设置时，行下标和右面板焦点归零，界面自己重新注册行。
        if (screen == Screen.SETTINGS || screen == Screen.SOURCES || screen == Screen.EPG_SETTINGS) {
            _settingsPanelFocus.value = false
            _settingsRowIndex.value = 0
        }
    }

    // ---------- 状态下标导航（2026-12-08）：电视按键不再靠 Compose 焦点 ----------
    // 主菜单、节目单、设置、画质面板的上下左右/OK 全由 Activity 的 dispatchKeyEvent
    // 按下标直接办，高亮按下标画。焦点落不上也不会死键。手机触摸照常用点击，不走这里。

    /** 主菜单焦点列：左分类 / 右频道。 */
    enum class MenuColumn { CATEGORY, CHANNEL }

    private val _menuColumn = MutableStateFlow(MenuColumn.CHANNEL)
    val menuColumn: StateFlow<MenuColumn> = _menuColumn.asStateFlow()
    private val _menuChannelIndex = MutableStateFlow(0)
    val menuChannelIndex: StateFlow<Int> = _menuChannelIndex.asStateFlow()
    private val _menuCategoryIndex = MutableStateFlow(0)
    val menuCategoryIndex: StateFlow<Int> = _menuCategoryIndex.asStateFlow()

    /** 打开菜单时把下标对到当前分组/当前台，焦点落在右边的频道列。 */
    fun resetMenuSelection() {
        val groups = _groups.value
        _menuCategoryIndex.value = groups.indexOf(_selectedGroup.value).coerceAtLeast(0)
        val channels = channelsInGroup(_selectedGroup.value)
        _menuChannelIndex.value = channels.indexOfFirst { it.id == _current.value?.id }.coerceAtLeast(0)
        _menuColumn.value = MenuColumn.CHANNEL
    }

    /** 菜单里上下移：频道列移台，分类列移分组（移分组就切分组，频道下标回到当前台）。 */
    fun menuMove(delta: Int) {
        if (_menuColumn.value == MenuColumn.CHANNEL) {
            val channels = channelsInGroup(_selectedGroup.value)
            if (channels.isEmpty()) return
            _menuChannelIndex.value = (_menuChannelIndex.value + delta).coerceIn(0, channels.size - 1)
            // 焦点停留预取（250ms 防抖在 ZapPrefetch 内）：停稳的
            // 焦点台清单+首片头部进内存，按 OK 命中直喂。
            ZapPrefetch.hintFocus(
                channels.getOrNull(_menuChannelIndex.value)?.urls?.firstOrNull())
        } else {
            val groups = _groups.value
            if (groups.isEmpty()) return
            val next = (_menuCategoryIndex.value + delta).coerceIn(0, groups.size - 1)
            _menuCategoryIndex.value = next
            selectGroup(groups[next])
            val channels = channelsInGroup(groups[next])
            _menuChannelIndex.value = channels.indexOfFirst { it.id == _current.value?.id }.coerceAtLeast(0)
        }
    }

    /** 菜单里左右移：频道列 ↔ 分类列。 */
    fun menuMoveColumn(toCategory: Boolean) {
        _menuColumn.value = if (toCategory) MenuColumn.CATEGORY else MenuColumn.CHANNEL
        if (!toCategory) {
            // 回到频道列时，下标对到当前台。
            val channels = channelsInGroup(_selectedGroup.value)
            _menuChannelIndex.value = channels.indexOfFirst { it.id == _current.value?.id }.coerceAtLeast(0)
        }
    }

    /** 菜单里按 OK：频道列就播这个台，分类列就进频道列。 */
    fun menuActivate() {
        if (_menuColumn.value == MenuColumn.CHANNEL) {
            val channels = channelsInGroup(_selectedGroup.value)
            channels.getOrNull(_menuChannelIndex.value)?.let {
                switchChannel(it)
                closeMenu()
            }
        } else {
            menuMoveColumn(false)
        }
    }

    /** 菜单里在频道上按右键：打开这个台的节目单。 */
    fun menuOpenProgrammeAtFocused() {
        if (_menuColumn.value != MenuColumn.CHANNEL) return
        val channels = channelsInGroup(_selectedGroup.value)
        channels.getOrNull(_menuChannelIndex.value)?.let { openProgramme(it) }
    }

    /** 菜单里长按 OK：收藏 / 取消收藏当前指到的台。 */
    fun menuToggleFavoriteAtFocused() {
        if (_menuColumn.value != MenuColumn.CHANNEL) return
        val channels = channelsInGroup(_selectedGroup.value)
        channels.getOrNull(_menuChannelIndex.value)?.let { toggleFavorite(it) }
    }

    /** 节目单（列表/时间轴）：当前指到的节目下标。打开节目单时对到正在播的那一条。 */
    private val _epgIndex = MutableStateFlow(0)
    val epgIndex: StateFlow<Int> = _epgIndex.asStateFlow()

    fun resetEpgSelection() {
        val programmes = _epg.value[_epgChannel.value?.id].orEmpty().sortedBy { it.startMillis }
        val now = System.currentTimeMillis()
        _epgIndex.value = programmes.indexOfFirst { now in it.startMillis until it.endMillis }.coerceAtLeast(0)
    }

    fun epgMove(delta: Int, count: Int) {
        if (count <= 0) return
        _epgIndex.value = (_epgIndex.value + delta).coerceIn(0, count - 1)
    }

    /** 节目单里按 OK：打开指到那条节目的详情。 */
    fun epgActivate(count: Int, programmes: List<Programme>) {
        if (count <= 0) return
        programmes.getOrNull(_epgIndex.value.coerceIn(0, count - 1))?.let { openProgrammeDetail(it) }
    }

    /** 节目详情：当前指到的按钮下标（回看 / 预约 / 收藏）。 */
    private val _detailButtonIndex = MutableStateFlow(0)
    val detailButtonIndex: StateFlow<Int> = _detailButtonIndex.asStateFlow()
    private val _detailRows = MutableStateFlow<List<PanelRowAction>>(emptyList())

    fun resetDetailSelection() {
        _detailButtonIndex.value = 0
    }

    fun setDetailRows(rows: List<PanelRowAction>) {
        _detailRows.value = rows
        _detailButtonIndex.value = _detailButtonIndex.value.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    fun detailMoveButton(delta: Int) {
        val rows = _detailRows.value
        if (rows.isEmpty()) return
        _detailButtonIndex.value = (_detailButtonIndex.value + delta).coerceIn(0, rows.size - 1)
    }

    fun detailActivateButton() {
        _detailRows.value.getOrNull(_detailButtonIndex.value)?.onActivate?.invoke()
    }

    /** 详情里上下切节目：下标移到上/下一条，详情跟着换。 */
    fun detailMoveProgramme(delta: Int) {
        val programmes = _epg.value[_epgChannel.value?.id].orEmpty().sortedBy { it.startMillis }
        if (programmes.isEmpty()) return
        val idx = programmes.indexOfFirst { it.startMillis == _selectedProgramme.value?.startMillis }
            .takeIf { it >= 0 } ?: _epgIndex.value
        val next = (idx + delta).coerceIn(0, programmes.size - 1)
        programmes.getOrNull(next)?.let {
            _epgIndex.value = next
            openProgrammeDetail(it)
        }
    }

    /** 设置/画质面板里的一行：由界面把每一行的动作注册上来，Activity 按下标调。
     * 这样动作只写在界面里一份，ViewModel 只管下标，不用把每个面板的逻辑抄一遍。 */
    data class PanelRowAction(
        val onActivate: () -> Unit,
        val onCycle: (Int) -> Unit = { onActivate() },
    )

    /** 设置左栏分类（固定顺序，和 SettingsScreen 里同一份，改一处两处都变）。 */
    val settingsCategories = listOf("播放设置", "台标管理", "直播源&节目源管理", "EPG 管理", "清除缓存", "关于本机")
    private val _settingsRows = MutableStateFlow<List<PanelRowAction>>(emptyList())
    private val _settingsRowIndex = MutableStateFlow(0)
    val settingsRowIndex: StateFlow<Int> = _settingsRowIndex.asStateFlow()
    private val _settingsCategoryIndex = MutableStateFlow(0)
    val settingsCategoryIndex: StateFlow<Int> = _settingsCategoryIndex.asStateFlow()
    /** 设置右面板是否拿到焦点：false = 左分类列，true = 右面板。 */
    private val _settingsPanelFocus = MutableStateFlow(false)
    val settingsPanelFocus: StateFlow<Boolean> = _settingsPanelFocus.asStateFlow()
    /** 设置里的弹窗（导入备份 / 添加地址）是否打开：放 ViewModel 里，
     *  Activity 才能在 dispatch 里拦住透传到底下行的方向键/OK。 */
    private val _settingsDialogOpen = MutableStateFlow(false)
    val settingsDialogOpen: StateFlow<Boolean> = _settingsDialogOpen.asStateFlow()

    fun setSettingsDialogOpen(open: Boolean) {
        _settingsDialogOpen.value = open
    }

    fun setSettingsRows(rows: List<PanelRowAction>) {
        _settingsRows.value = rows
        _settingsRowIndex.value = _settingsRowIndex.value.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    fun settingsMoveCategory(delta: Int, count: Int) {
        if (count <= 0) return
        _settingsCategoryIndex.value = (_settingsCategoryIndex.value + delta).coerceIn(0, count - 1)
        _settingsPanelFocus.value = false
        _settingsRowIndex.value = 0
    }

    fun settingsMoveRow(delta: Int) {
        val rows = _settingsRows.value
        if (rows.isEmpty()) return
        val next = _settingsRowIndex.value + delta
        if (next < 0 || next >= rows.size) {
            // 到头了：回左分类列，别卡在右面板里（1 行面板按上下永远到头，
            // 原来会 clamp 住不动，高亮看起来像冻住了）。
            // 只在右面板有焦点时才回（源管理/EPG 设置页没有左栏，panelFocus 是 false）。
            if (_settingsPanelFocus.value) {
                settingsBackToCategories()
            }
            return
        }
        _settingsRowIndex.value = next
    }

    fun settingsActivateRow() {
        _settingsRows.value.getOrNull(_settingsRowIndex.value)?.onActivate?.invoke()
    }

    fun settingsCycleRow(delta: Int) {
        _settingsRows.value.getOrNull(_settingsRowIndex.value)?.onCycle?.invoke(delta)
    }

    fun settingsEnterPanel() {
        if (_settingsRows.value.isNotEmpty()) {
            _settingsPanelFocus.value = true
            _settingsRowIndex.value = 0
        }
    }

    fun settingsBackToCategories() {
        _settingsPanelFocus.value = false
    }

    /** 画质面板：当前 tab（0 超分，1 色彩运动）和当前行下标，行动作由面板注册。
     * 行下标 -1 表示焦点在顶上的标签栏（左右切标签），0 起是内容行。 */
    private val _pictureTab = MutableStateFlow(0)
    val pictureTab: StateFlow<Int> = _pictureTab.asStateFlow()
    private val _pictureRows = MutableStateFlow<List<PanelRowAction>>(emptyList())
    private val _pictureRowIndex = MutableStateFlow(0)
    val pictureRowIndex: StateFlow<Int> = _pictureRowIndex.asStateFlow()

    fun setPictureRows(rows: List<PanelRowAction>) {
        _pictureRows.value = rows
        _pictureRowIndex.value = _pictureRowIndex.value.coerceIn(-1, (rows.size - 1).coerceAtLeast(-1))
    }

    fun setPictureTab(tab: Int) {
        _pictureTab.value = tab.coerceIn(0, 1)
        _pictureRowIndex.value = -1
    }

    fun pictureMoveRow(delta: Int) {
        val rows = _pictureRows.value
        _pictureRowIndex.value = (_pictureRowIndex.value + delta).coerceIn(-1, (rows.size - 1).coerceAtLeast(-1))
    }

    fun pictureActivateRow() {
        if (_pictureRowIndex.value < 0) return
        _pictureRows.value.getOrNull(_pictureRowIndex.value)?.onActivate?.invoke()
    }

    fun pictureCycleRow(delta: Int) {
        if (_pictureRowIndex.value < 0) {
            // 焦点在标签栏：左右切标签。
            setPictureTab(if (delta > 0) 1 else 0)
            return
        }
        _pictureRows.value.getOrNull(_pictureRowIndex.value)?.onCycle?.invoke(delta)
    }

    fun resetPictureSelection() {
        _pictureTab.value = 0
        _pictureRowIndex.value = 0
    }

    /** 恢复默认按钮闪光：遥控 OK 按下时亮一下（约 400ms 后熄）。触摸有按下态、遥控没有，
     *  不加这个遥控按恢复默认就完全看不出反应。 */
    private val _resetFlash = MutableStateFlow(false)
    val resetFlash: StateFlow<Boolean> = _resetFlash.asStateFlow()
    fun flashResetButton() {
        viewModelScope.launch {
            _resetFlash.value = true
            delay(400)
            _resetFlash.value = false
        }
    }

    /** 音效面板：行下标与行动作由面板注册（V1.2 共 11 行，行数以注册列表为准，
     *  这里不写死行数：move/activate/cycle 都按列表大小 clamp）。
     *  行：0 音效渲染模式、1 环绕、2 音乐厅氛围、3 空间感、4 混响延迟、
     *  5 声音延迟、6 人声增强、7 音量均衡、8 音量增益滑杆、9 内置预设、10 耳机预设。
     *  上下换行，左右在行内改值（开关行左右/OK 都切换，选项行左右移选项，
     *  滑杆行左右 ±1dB 钳住两端不循环）。 */
    private val _audioRows = MutableStateFlow<List<PanelRowAction>>(emptyList())
    private val _audioRowIndex = MutableStateFlow(0)
    val audioRowIndex: StateFlow<Int> = _audioRowIndex.asStateFlow()

    fun setAudioRows(rows: List<PanelRowAction>) {
        _audioRows.value = rows
        _audioRowIndex.value = _audioRowIndex.value.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    fun audioMoveRow(delta: Int) {
        val rows = _audioRows.value
        _audioRowIndex.value = (_audioRowIndex.value + delta).coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    fun audioActivateRow() {
        _audioRows.value.getOrNull(_audioRowIndex.value)?.onActivate?.invoke()
    }

    fun audioCycleRow(delta: Int) {
        _audioRows.value.getOrNull(_audioRowIndex.value)?.onCycle?.invoke(delta)
    }

    fun resetAudioSelection() {
        _audioRowIndex.value = 0
    }

    fun back(): Boolean {
        // 返回一级一级走：真正的返回，不是动不动跳主菜单。
        // 全屏干净播放时按返回 = 退出 App（交给 Activity），菜单用 OK / 菜单键开。
        return when (_screen.value) {
            Screen.PLAYER -> {
                // 全屏就是主界面，没上一级了：返回 false，让 Activity 退出。
                false
            }
            Screen.MENU -> {
                closeMenu()
                true
            }
            Screen.SOURCES, Screen.EPG_SETTINGS -> {
                goTo(Screen.SETTINGS)
                true
            }
            Screen.DETAIL -> {
                // 节目详情 → 回节目单列表。
                goTo(Screen.PROGRAMME)
                true
            }
            Screen.PROGRAMME -> {
                // 节目单 → 回全屏播放。
                goTo(Screen.PLAYER)
                true
            }
            else -> {
                goTo(Screen.MENU)
                _menuOpen.value = true
                ZapPrefetch.setMenuOpen(true)
                true
            }
        }
    }

    private var infoJob: Job? = null
    /**
     * 信息条：默认 6 秒自动收起。卡住报错时调 autoHide=false，不自动收，
     * 下面红字报错一直显示到用户手动换台（2026-12-10 用户定）。
     */
    fun showInfoBar(autoHide: Boolean = true) {
        _infoBarVisible.value = true
        _controlsVisible.value = false
        infoJob?.cancel()
        if (autoHide) {
            infoJob = viewModelScope.launch {
                delay(6_000)
                _infoBarVisible.value = false
                _controlsVisible.value = false
            }
        } else {
            infoJob = null
        }
    }

    fun hideInfoBar() {
        infoJob?.cancel()
        _infoBarVisible.value = false
        _controlsVisible.value = false
    }

    // 按钮排里按左/右移动时，把 6 秒自动收起的计时重算一次，免得正选着按钮栏就收了。
    fun pokeInfoBarTimer() {
        infoJob?.cancel()
        infoJob = viewModelScope.launch {
            delay(6_000)
            _infoBarVisible.value = false
            _controlsVisible.value = false
        }
    }

    fun clearStatus() {
        statusJob?.cancel()
        _status.value = null
        _statusShownAt.value = 0L
    }

    /** 顶部毛玻璃提示条（3 秒自动消失）：比如收藏成功之类的提示。
     *  报错“直播源加载失败”不自动消失（restartStatusTimer 里拦住了）。
     *  同一条文字在 3 秒内已经在显示时，不重计时：个别设备上一次操作会多次送达，
     *  每次都重计时会让提示永远不消失；保持第一次的 3 秒倒计时，
     *  3 秒后照常消失。若同文已过期（计时任务没跑完、状态残留），重新显示并重计时。
     *  退出计数（backPressCount）不受影响，仍由 Activity 另行维护。 */
    fun showStatus(msg: String) {
        // 每次都重新计时并递增序号（2026-12-15 提示不消失修复）：同文守卫
        // 会让界面 LaunchedEffect(statusSeq) 不重启、旧计时又可能已被取消，
        // 提示就挂住。标准行为：最后一次出现起 3 秒消失。
        _status.value = msg
        _statusShownAt.value = System.currentTimeMillis()
        _statusSeq.value++
        restartStatusTimer()
    }

    // ---------- 节目单 ----------

    fun openEpg(channel: Channel) {
        _epgChannel.value = channel
        _epgDate.value = startOfToday()
        loadEpgFor(channel, _epgDate.value)
        goTo(Screen.EPG)
    }

    fun openProgramme(channel: Channel) {
        _epgChannel.value = channel
        _epgDate.value = startOfToday()
        loadEpgFor(channel, _epgDate.value)
        goTo(Screen.PROGRAMME)
        resetEpgSelection()
    }

    fun changeEpgDate(days: Int) {
        val ch = _epgChannel.value ?: return
        _epgDate.update { dayOffset(it, days) }
        loadEpgFor(ch, _epgDate.value)
    }

    /** 节目单日期条点选某一天：直接跳到那天的 0 点并拉节目单。 */
    fun setEpgDate(dayStart: Long) {
        val ch = _epgChannel.value ?: return
        _epgDate.value = dayStart
        loadEpgFor(ch, dayStart)
    }

    fun openProgrammeDetail(programme: Programme) {
        _selectedProgramme.value = programme
        goTo(Screen.DETAIL)
        resetDetailSelection()
    }

    /** 只查 XMLTV：先查内存缓存，没有再从本地文件现解析这一天（不联网）。
     * 112114 接口已移除（用户侧被屏蔽），不走任何按频道接口；找不到就空着，
     * 等后台更新补齐，界面显示“节目单更新中…”。 */
    /** EPG 按需解析 single-flight：连按换台时只跑一个全文件解析，
     *  中间台的请求只记最新一个，解析完再补查；原来每按一次换台
     *  就叠一个 XMLTV 全文件解析，死台连按时 CPU 被解析占满、
     *  遥控和起播一起卡。只合并并发、不限制次数/数据量。 */
    private var epgParseInFlight = false
    private var pendingEpgRequest: Pair<Channel, Long>? = null

    fun loadEpgFor(channel: Channel, dateMillis: Long) {
        viewModelScope.launch {
            val key = epgRepo.epgKeyFor(channel)
            val date = fmtDateApi(dateMillis)
            val dayEnd = dateMillis + 24 * 60 * 60 * 1000L
            xmltvCache[key]?.let { list ->
                val day = list.filter { it.startMillis in dateMillis until dayEnd }
                if (day.isNotEmpty()) {
                    _epg.update { it + (channel.id to day) }
                    return@launch
                }
            }
            // 日期在 parsedEpgDates 里也不能跳过：优先频道先发布时
            // 日期已被标记，非优先频道那天的数据可能还没补齐，
            // 跳过解析明天就永远空着（2026-12-15 用户报明天为空）。
            if (epgRepo.hasXmltvFile()) {
                if (epgParseInFlight) {
                    // 已有解析在跑：只记最新请求，跑完补查，不叠解析。
                    pendingEpgRequest = channel to dateMillis
                    return@launch
                }
                epgParseInFlight = true
                try {
                    val parsed = withContext(Dispatchers.IO) {
                        runCatching { epgRepo.parseSavedXmltv(setOf(date)) }.getOrNull()
                    }
                    if (parsed != null) {
                        mergeXmltv(parsed, setOf(date))
                        xmltvCache[key]?.let { list ->
                            val day = list.filter { it.startMillis in dateMillis until dayEnd }
                            if (day.isNotEmpty()) {
                                _epg.update { it + (channel.id to day) }
                                return@launch
                            }
                        }
                    }
                } finally {
                    epgParseInFlight = false
                    val pending = pendingEpgRequest
                    pendingEpgRequest = null
                    if (pending != null &&
                        (pending.first.id != channel.id || pending.second != dateMillis)
                    ) {
                        loadEpgFor(pending.first, pending.second)
                    }
                }
            }
            // 这天没数据就把列表清空，别偷偷留着上一天的节目单误导人：
            // 界面会显示“这天没有节目单”（更新中则显示“节目单更新中…”）。
            // 这里没找到就不发任何网络请求：只等 XMLTV 后台更新补齐。
            _epg.update { it + (channel.id to emptyList()) }
        }
    }

    /** 3 天快取的日期：今天 + 明天 + 后天（yyyy-MM-dd）。 */
    private fun fastEpgDates(): Set<String> {
        val today = startOfToday()
        return (0..2).map { fmtDateApi(dayOffset(today, it)) }.toSet()
    }

    /** 把新解析的节目单并进内存缓存（按 startMillis+标题去重），并记下已解析的日期。 */
    private fun mergeXmltv(map: Map<String, List<Programme>>, dates: Set<String>) {
        val merged = xmltvCache.toMutableMap()
        for ((k, v) in map) {
            merged[k] = (merged[k].orEmpty() + v).distinctBy { it.startMillis to it.title }
        }
        xmltvCache = merged
        parsedEpgDates.addAll(dates)
    }

    /** 启动读盘：解析缓存还在，直接进内存秒开；没有也不报错，等后台更新。 */
    private fun loadEpgDiskCache() {
        viewModelScope.launch(Dispatchers.IO) {
            // 优先频道（央视/卫视/湖南/NewTV）先发布，其余读完再全量发布。
            val cached = runCatching {
                epgRepo.loadParsedCache { priority ->
                    viewModelScope.launch(Dispatchers.Main) {
                        if (xmltvCache.isEmpty()) {
                            xmltvCache = priority.map
                            parsedEpgDates.addAll(priority.dates)
                            _epgLoading.value = false
                        }
                    }
                }
            }.getOrNull() ?: return@launch
            withContext(Dispatchers.Main) {
                xmltvCache = cached.map
                parsedEpgDates.clear()
                parsedEpgDates.addAll(cached.dates)
                _epgLoading.value = false
            }
        }
    }

    /** 启动更新推迟 8 秒：等视频播起来再跑，不跟启动抢资源。
     * 12 小时内更新过且盘上有缓存就跳过下载。失败给一句提示，不再静默。 */
    private fun scheduleDelayedEpgUpdate() {
        viewModelScope.launch {
            delay(8_000)
            var waited = 0
            while (_current.value == null && waited < 20) {
                delay(1_000)
                waited++
            }
            val lastUpdate = runCatching { store.epgLastUpdate.first() }.getOrNull() ?: 0L
            if (epgRepo.hasParsedCache() && System.currentTimeMillis() - lastUpdate < EPG_FRESH_MS) {
                _epgLoading.value = false
                return@launch
            }
            refreshXmltv { msg ->
                if (msg.startsWith("节目单已更新")) reportStatus(msg)
                else reportStatus("节目单更新失败，可稍后手动更新")
            }
        }
    }

    /** EPG 设置页：手动更新全量 XMLTV（带大小核对，过期文件不入库）。
     * 分两步：先下载存盘、解析 3 天秒出节目单；再后台解析剩下 4 天合并入库。
     * 3 天只是先上的快餐，7 天一根毛都不少。
     * 下载按启用的源顺序逐个尝试：主源失败自动换备源，全部失败才报错。 */
    fun refreshXmltv(onDone: (String) -> Unit) {
        viewModelScope.launch {
            _epgLoading.value = true
            val sources = _epgSources.value.filter { it.enabled }
            if (sources.isEmpty()) {
                _epgLoading.value = false
                onDone("先在 EPG 设置里加一个 XMLTV 地址")
                return@launch
            }
            // 1. 按顺序逐个下载，成功一个就用它，全部失败才报错（每个源只试一次）
            var usedSrc: SourceEntry? = null
            var bytes: ByteArray? = null
            var lastError: Throwable? = null
            for (src in sources) {
                val result = withContext(Dispatchers.IO) {
                    runCatching { epgRepo.downloadXmltv(src.url) }
                }
                if (result.isSuccess) {
                    usedSrc = src
                    bytes = result.getOrNull()
                    break
                }
                lastError = result.exceptionOrNull()
            }
            if (bytes == null || usedSrc == null) {
                _epgLoading.value = false
                onDone("节目单更新失败：已试 ${sources.size} 个源均失败（${lastError?.message ?: "下载出错"}），请检查网络或换个节目单地址")
                return@launch
            }
            val data = bytes
            // 下载并存盘（IO）
            withContext(Dispatchers.IO) { epgRepo.saveXmltvFile(data) }
            viewModelScope.launch { store.setEpgLastUpdate(System.currentTimeMillis()) }
            // 2. 先只解析优先频道（央视/卫视/湖南/NewTV）3 天，立刻出节目单；
            // 其余频道随后后台全量解析补齐，一根毛都不少。
            val fastDates = fastEpgDates()
            val priorityMap = withContext(Dispatchers.IO) {
                runCatching { epgRepo.parseXmltvBytes(data, fastDates, priorityOnly = true) }.getOrNull()
            }
            if (priorityMap != null && priorityMap.isNotEmpty()) {
                xmltvCache = priorityMap
                parsedEpgDates.clear()
                parsedEpgDates.addAll(fastDates)
                _epgLoading.value = false
            }
            val fastMap = withContext(Dispatchers.IO) {
                runCatching { epgRepo.parseXmltvBytes(data, fastDates) }.getOrNull()
            }
            if (fastMap == null) {
                _epgLoading.value = false
                onDone("节目单更新失败：解析出错，请检查网络或换个节目单地址")
                return@launch
            }
            xmltvCache = fastMap
            parsedEpgDates.clear()
            parsedEpgDates.addAll(fastDates)
            withContext(Dispatchers.IO) {
                epgRepo.saveParsedCache(fastMap, fastDates, System.currentTimeMillis())
            }
            _epgLoading.value = false
            onDone("节目单已更新：${fastMap.size} 个频道（${usedSrc.name}）")
            // 3. 后台继续解析剩下 4 天（本地文件，不联网），解析完合并入库并存盘
            viewModelScope.launch(Dispatchers.IO) {
                val fullMap = runCatching { epgRepo.parseSavedXmltv(null) }.getOrNull() ?: return@launch
                val today = startOfToday()
                val allDates = (0..6).map { fmtDateApi(dayOffset(today, it)) }.toSet()
                withContext(Dispatchers.Main) {
                    xmltvCache = fullMap
                    parsedEpgDates.clear()
                    parsedEpgDates.addAll(allDates)
                }
                epgRepo.saveParsedCache(fullMap, allDates, System.currentTimeMillis())
            }
        }
    }

    fun clearEpgCache() {
        xmltvCache = emptyMap()
        parsedEpgDates.clear()
        epgRepo.clearDiskCache()
        _epg.value = emptyMap()
        viewModelScope.launch { store.setEpgLastUpdate(0L) }
        showStatus("缓存已清除")
    }

    // ---------- 预约 / 回看 ----------

    fun addReservation(programme: Programme) {
        val ch = _current.value ?: _epgChannel.value ?: return
        val r = Reservation(ch.id, ch.name, programme.title, programme.startMillis, programme.endMillis)
        viewModelScope.launch {
            val list = (_reservations.value + r).distinctBy { it.channelId to it.startMillis }
            _reservations.value = list
            store.saveReservations(list)
            ReservationReceiver.schedule(getApplication(), r)
            showStatus("已预约《${programme.title}》，到点提醒你")
        }
    }

    fun cancelReservation(programme: Programme) {
        viewModelScope.launch {
            _reservations.value.filter {
                it.title == programme.title && it.startMillis == programme.startMillis
            }.forEach { ReservationReceiver.cancel(getApplication(), it) }
            val list = _reservations.value.filterNot {
                it.title == programme.title && it.startMillis == programme.startMillis
            }
            _reservations.value = list
            store.saveReservations(list)
            showStatus("已取消预约")
        }
    }

    fun isReserved(programme: Programme): Boolean =
        _reservations.value.any { it.title == programme.title && it.startMillis == programme.startMillis }

    fun jumpToReservation(r: Reservation) {
        _dueReservation.value = null
        _channels.value.firstOrNull { it.id == r.channelId }?.let { switchChannel(it) }
    }

    fun dismissDueReservation() {
        _dueReservation.value = null
    }

    /** 回看：只在源支持时移（catchup-source）时才有入口；播已播过的节目。 */
    fun replay(programme: Programme) {
        val ch = _epgChannel.value ?: _current.value ?: return
        val template = ch.catchupSource ?: run {
            showStatus("这个源不支持回看")
            return
        }
        val url = template
            .replace("\${start}", (programme.startMillis / 1000).toString())
            .replace("\${end}", (programme.endMillis / 1000).toString())
            .replace("{start}", (programme.startMillis / 1000).toString())
            .replace("{end}", (programme.endMillis / 1000).toString())
        viewModelScope.launch { store.setLastChannel(ch.id) }
        _current.value = ch
        onPlayRequest?.invoke(ch.copy(urls = listOf(url)), 0)
        showInfoBar()
    }

    // ---------- 设置 ----------

    fun setEngine(engine: Engine, manual: Boolean = true) {
        // 已经是这个引擎：不用切，直接返回。
        if (engine == _engine.value) return
        // 控制器正在切引擎：这次先不执行，状态不改，等这次切完再点。
        // 只拦切的那一两秒（出画面/报错就放开），没有原来 15 秒定时锁，
        // 切完立刻能再切。回退（manual=false）走到这里时控制器 guard
        // 已经由 onEngineError / 首帧看门狗先放开了，不会被拦住。
        if (isEngineSwitching?.invoke() == true) return
        // 手动切引擎：不管切到哪边，“从 mpv 回退过来”的标记都清掉——人自己选的，
        // 下次换台别再自动切回 mpv。手动切回 mpv 时连败也清零，再按 3 次逻辑重算。
        if (manual) {
            fellBackFromMpv = false
            errorEngineSwitchDone = false
            if (engine == Engine.MPV) mpvFailStreak = 0
            // 只有手动选择才落盘；出错回退/自动切回不改写存盘偏好，
            // 下次启动仍尊重用户存的引擎。
            viewModelScope.launch { store.setEngine(engine) }
        }
        // 切到 mpv 就立标记；切回 Media3 就清掉。崩了没机会清，下次启动就知道回退。
        setMpvCrashMarker(engine == Engine.MPV)
        // 换引擎后在新引擎上从头试线路。
        errorLineStart = -1
        _engine.value = engine
        clampFocusedButton()
        onEngineChange?.invoke(engine)
    }

    fun setAspect(aspect: AspectMode) {
        viewModelScope.launch { store.setAspect(aspect) }
        _aspect.value = aspect
        onAspectChange?.invoke(aspect)
    }

    fun setAutoResume(v: Boolean) = viewModelScope.launch { store.setAutoResume(v) }
    fun setDigitSwitch(v: Boolean) = viewModelScope.launch { store.setDigitSwitch(v) }
    fun setAutoReconnect(v: Boolean) = viewModelScope.launch { store.setAutoReconnect(v) }
    fun setBackToPrev(v: Boolean) = viewModelScope.launch { store.setBackToPrev(v) }
    fun setEpgRetentionDays(v: Long) = viewModelScope.launch { store.setEpgRetentionDays(v) }
    fun setEpgUpdateOnStart(v: Boolean) = viewModelScope.launch { store.setEpgUpdateOnStart(v) }
    fun setEpgUpdateOnChange(v: Boolean) = viewModelScope.launch { store.setEpgUpdateOnChange(v) }

    fun savePlaylistSources(list: List<SourceEntry>) {
        _playlistSources.value = list
        viewModelScope.launch { store.savePlaylistSources(list) }
    }

    fun saveEpgSources(list: List<SourceEntry>) {
        _epgSources.value = list
        viewModelScope.launch { store.saveEpgSources(list) }
        // 切源就把旧节目单缓存清掉，不然下载失败时还显示旧源的数据，看着像没换源。
        xmltvCache = emptyMap()
        parsedEpgDates.clear()
        epgRepo.clearDiskCache()
        _epg.value = emptyMap()
        if (_epgUpdateOnChange.value) refreshXmltv { showStatus(it) }
    }

    fun saveEpgApis(list: List<EpgApiSource>) {
        _epgApis.value = list
        viewModelScope.launch { store.saveEpgApiSources(list) }
    }

    fun saveEpgIdMap(map: Map<String, String>) {
        _epgIdMap.value = map
        epgRepo.setIdMap(map)
        viewModelScope.launch { store.saveEpgIdMap(map) }
    }

    suspend fun exportBackup(): String = store.exportBackup()

    suspend fun importBackup(json: String) = store.importBackup(json)
}
