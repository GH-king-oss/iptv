package com.iptv.tv.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.iptv.tv.data.AppStore
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.Channel
import com.iptv.tv.data.Engine
import com.iptv.tv.data.EpgApiSource
import com.iptv.tv.data.EpgRepository
import com.iptv.tv.data.Programme
import com.iptv.tv.data.Reservation
import com.iptv.tv.data.ReservationReceiver
import com.iptv.tv.data.SourceEntry
import com.iptv.tv.data.SourceKind
import com.iptv.tv.util.dayOffset
import com.iptv.tv.util.fmtDateApi
import com.iptv.tv.util.startOfToday
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

enum class Screen {
    PLAYER, MENU, EPG, PROGRAMME, DETAIL, SETTINGS, SOURCES, EPG_SETTINGS,
}

/**
 * 界面状态与数据：频道、节目单、预约、设置。
 * 播放本身由 MainActivity 里的 PlayerController 管（引擎切换、断网重连），
 * 这里只发“播这个频道第几条线路”的请求，由 Activity 接过去。
 */
class IptvViewModel(app: Application) : AndroidViewModel(app) {

    private val store = AppStore(app)
    private val epgRepo = EpgRepository(app)
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS) // 节目单源在手机网下常要 15 秒以上才连上
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * mpv 崩溃兜底标记（SharedPreferences，同步写，崩溃时来不及写 DataStore 也能留住）：
     * 切到 mpv 就置 true；正常退出（MainActivity.onDestroy 且 isFinishing）才清掉。
     * 下次启动发现“上次用 mpv 且没正常退出”= 上次在 mpv 上崩了，强制回 Media3，
     * 不然每次启动都拿 mpv 去撞同一块石头，App 永远启动不了。
     */
    private val crashPrefs = app.getSharedPreferences("iptv_crash_guard", Context.MODE_PRIVATE)
    private fun isMpvCrashMarkerSet(): Boolean =
        runCatching { crashPrefs.getBoolean("mpv_active", false) }.getOrDefault(false)
    private fun setMpvCrashMarker(active: Boolean) =
        runCatching { crashPrefs.edit().putBoolean("mpv_active", active).commit() }

    /** 正常退出时调：mpv 没崩，把标记清掉，下次启动照常用 mpv。 */
    fun onCleanExit() = setMpvCrashMarker(false)

    /** Activity 注入：真的去播（channel, 线路下标）。 */
    var onPlayRequest: ((Channel, Int) -> Unit)? = null
    var onEngineChange: ((Engine) -> Unit)? = null
    var onAspectChange: ((AspectMode) -> Unit)? = null

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    private val _groups = MutableStateFlow<List<String>>(emptyList())
    val groups: StateFlow<List<String>> = _groups.asStateFlow()

    private val _selectedGroup = MutableStateFlow("全部")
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

    private val _engine = MutableStateFlow(Engine.MEDIA3)
    val engine: StateFlow<Engine> = _engine.asStateFlow()

    private val _aspect = MutableStateFlow(AspectMode.AUTO)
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

    private val _logoDir = MutableStateFlow<String?>(null)
    val logoDir: StateFlow<String?> = _logoDir.asStateFlow()

    /** 是否显示频道数字号：关掉后，频道列表的序号、信息栏大号、主菜单分组里的频道数都隐藏。 */
    private val _showChannelNumbers = MutableStateFlow(true)
    val showChannelNumbers: StateFlow<Boolean> = _showChannelNumbers.asStateFlow()
    fun setShowChannelNumbers(v: Boolean) = viewModelScope.launch { store.setShowChannelNumbers(v) }

    /** 信息栏按钮排是否展开：换台时只显示极简信息，按确认/下键才展开按钮排。 */
    private val _controlsVisible = MutableStateFlow(false)
    val controlsVisible: StateFlow<Boolean> = _controlsVisible.asStateFlow()
    fun showControls() { _controlsVisible.value = true }
    fun hideControls() { _controlsVisible.value = false }

    /** 台标文件名规范化：去后缀（高清/HD/4K/标清/超清）、去空格、去横杠下划线、小写，方便模糊配对。 */
    private fun normLogoName(s: String): String {
        var t = s.lowercase()
        for (w in listOf("高清", "超清", "标清", "hd", "4k", "uhd", "fhd")) t = t.replace(w, "")
        t = t.replace(" ", "").replace("-", "").replace("_", "").replace("·", "")
        return t
    }

    /** logo 文件夹里的图：规范化文件名 -> 绝对路径。文件夹变了就重建，查台标不用每次扫盘。 */
    private var logoMap: Map<String, String> = emptyMap()
    private fun rebuildLogoMap() {
        val dir = _logoDir.value ?: run { logoMap = emptyMap(); return }
        val f = java.io.File(dir)
        if (!f.isDirectory) { logoMap = emptyMap(); return }
        val m = mutableMapOf<String, String>()
        for (file in f.listFiles() ?: emptyArray()) {
            if (!file.isFile) continue
            val name = file.name
            val lower = name.lowercase()
            if (!(lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp"))) continue
            val base = name.substringBeforeLast(".")
            m[normLogoName(base)] = file.absolutePath
        }
        logoMap = m
    }

    /** 台标：M3U 自带 tvg-logo 直接用；没有就按名字在 logo 文件夹里模糊找。 */
    fun logoFor(channel: Channel): String? {
        channel.logo?.let { return it }
        if (_logoDir.value == null) return null
        return logoMap[normLogoName(channel.name)]
    }

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    private val _loadingPlaylist = MutableStateFlow(false)
    val loadingPlaylist: StateFlow<Boolean> = _loadingPlaylist.asStateFlow()

    private var digitJob: Job? = null
    private val _digitBuffer = MutableStateFlow("")
    val digitBuffer: StateFlow<String> = _digitBuffer.asStateFlow()

    private var previousChannel: Channel? = null
    private var xmltvCache: Map<String, List<Programme>> = emptyMap()

    init {
        // 崩溃标记只在启动第一次读到引擎时检查；之后用户主动切 mpv 是正常操作，
        // 不能再触发回退——不然一点“切 mpv”就被当成“上次崩了”弹回去，永远切不过去。
        var firstEngineLoad = true
        viewModelScope.launch {
            store.engine.collect { saved ->
                if (firstEngineLoad) {
                    firstEngineLoad = false
                    // 上次在 mpv 上崩过：强制回 Media3，别让 App 启动就撞墙。
                    // setEngine 会清标记、写回 DataStore、通知 Activity 切引擎。
                    if (saved == Engine.MPV && isMpvCrashMarkerSet()) {
                        setEngine(Engine.MEDIA3)
                        _status.value = "mpv 上次异常退出，已切回 Media3（切台不黑屏、秒开都在）"
                        return@collect
                    }
                }
                _engine.value = saved
            }
        }
        viewModelScope.launch {
            store.aspect.collect { _aspect.value = it }
        }
        viewModelScope.launch {
            store.autoResume.collect { _autoResume.value = it }
        }
        viewModelScope.launch {
            store.digitSwitch.collect { _digitSwitch.value = it }
        }
        viewModelScope.launch {
            store.autoReconnect.collect { _autoReconnect.value = it }
        }
        viewModelScope.launch {
            store.backToPrev.collect { _backToPrev.value = it }
        }
        viewModelScope.launch {
            store.favorites.collect { fav ->
                _favorites.value = fav
                rebuildGroups()
            }
        }
        viewModelScope.launch {
            store.epgLastUpdate.collect { _epgLastUpdate.value = it }
        }
        viewModelScope.launch {
            store.epgRetentionDays.collect { _epgRetentionDays.value = it }
        }
        viewModelScope.launch {
            store.logoDir.collect {
                _logoDir.value = it
                rebuildLogoMap()
            }
        }
        viewModelScope.launch {
            store.showChannelNumbers.collect { _showChannelNumbers.value = it }
        }
        viewModelScope.launch {
            store.epgUpdateOnStart.collect { _epgUpdateOnStart.value = it }
        }
        viewModelScope.launch {
            store.epgUpdateOnChange.collect { _epgUpdateOnChange.value = it }
        }
        viewModelScope.launch {
            _reservations.value = store.reservations()
            _playlistSources.value = store.playlistSources()
            _epgSources.value = store.epgSources()
            _epgApis.value = store.epgApiSources()
            _epgIdMap.value = store.epgIdMap()
            epgRepo.setIdMap(_epgIdMap.value)
            // 启动时更新全量节目单（EPG 设置里可关）。失败不报：手机网连不上节目单
            // 服务器是常事（15~30 秒超时），按频道接口仍能看节目单，别每次打开都弹报错。
            // 只有成功才提示；手动更新失败才在设置里显示。
            if (store.epgUpdateOnStart.first()) {
                refreshXmltv { msg ->
                    if (msg.startsWith("节目单已更新")) reportStatus(msg)
                }
            }
        }
        // 时钟（只在菜单/节目单/信息条打开时显示，30 秒一跳够用了）
        viewModelScope.launch {
            while (true) {
                _nowMillis.value = System.currentTimeMillis()
                delay(30_000)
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

    /** 状态提示：多条失败不互相覆盖，换行拼在一起，弹窗一次看全。 */
    private fun reportStatus(msg: String) {
        _status.value = _status.value?.let { "$it\n$msg" } ?: msg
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
                    // 内置默认源：用户 2026-12-03 发的那份直播源（278 条，8 个分组）
                    getApplication<Application>().assets.open("default-playlist.txt").use {
                        com.iptv.tv.data.PlaylistParser.parse(it, "默认直播源")
                    }
                } else {
                    // 远程源是同步下载，必须放 IO 线程（主线程联网会抛 NetworkOnMainThreadException）。
                    withContext(Dispatchers.IO) { loadSource(active) }
                }
                _channels.value = list
                rebuildGroups()
                // 上次频道从 DataStore 读：读失败也不影响列表展示，只是不自动续播。
                val lastId = runCatching { store.lastChannelId.first() }.getOrNull()
                val last = list.firstOrNull { it.id == lastId }
                val first = if (_autoResume.value) last ?: list.firstOrNull() else list.firstOrNull()
                if (first != null) switchChannel(first, 0, showInfo = false)
            } catch (e: Exception) {
                // 完整异常链（类名 + 消息 + 原因）：Toast 会截断，见 MainActivity 的错误弹窗。
                reportStatus("直播源加载失败：${e::class.java.name}: ${e.message} | cause: ${e.cause}")
            } finally {
                _loadingPlaylist.value = false
            }
        }
    }

    private fun loadSource(source: SourceEntry): List<Channel> {
        val stream = if (source.url.startsWith("http")) {
            val req = Request.Builder().url(source.url).build()
            val resp = http.newCall(req).execute()
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body!!.byteStream()
        } else {
            FileInputStream(File(source.url))
        }
        return stream.use { com.iptv.tv.data.PlaylistParser.parse(it, source.name) }
    }

    private fun rebuildGroups() {
        val base = _channels.value.map { it.group }.distinct()
        val groups = mutableListOf<String>()
        if (_favorites.value.isNotEmpty()) groups += "我的收藏"
        groups += base
        if ("全部" !in groups) groups.add(0, "全部")
        _groups.value = groups
        if (_selectedGroup.value !in groups) _selectedGroup.value = groups.firstOrNull() ?: "全部"
    }

    fun channelsInGroup(group: String): List<Channel> = when (group) {
        "全部" -> _channels.value
        "我的收藏" -> _channels.value.filter { it.id in _favorites.value }
        else -> _channels.value.filter { it.group == group }
    }

    fun selectGroup(group: String) {
        _selectedGroup.value = group
    }

    fun switchChannel(channel: Channel, line: Int = 0, showInfo: Boolean = true) {
        val prev = _current.value
        if (prev != null && prev.id != channel.id) previousChannel = prev
        _current.value = channel
        _currentLine.value = line.coerceIn(0, (channel.urls.size - 1).coerceAtLeast(0))
        viewModelScope.launch { store.setLastChannel(channel.id) }
        onPlayRequest?.invoke(channel, _currentLine.value)
        if (showInfo) showInfoBar()
        loadEpgFor(channel, _epgDate.value)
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
    fun tryNextLineOnError(): Boolean {
        val ch = _current.value ?: return false
        if (ch.urls.size <= 1) return false
        if (errorLineStart == -1) errorLineStart = _currentLine.value
        val next = (_currentLine.value + 1) % ch.urls.size
        if (next == errorLineStart) {
            errorLineStart = -1
            return false
        }
        switchChannel(ch, next)
        return true
    }

    /** 有一条线路播出来了，清空“试线路”的起点，下次出错重新从当前线路开始试。 */
    fun onLinePlaying() {
        errorLineStart = -1
    }

    fun toggleFavorite(channel: Channel) {
        viewModelScope.launch {
            store.toggleFavorite(channel.id)
            _status.value = if (channel.id in _favorites.value) "已取消收藏 ${channel.name}" else "已收藏 ${channel.name}"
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
            if (target != null) switchChannel(target) else _status.value = "没有 $num 号频道"
        }
    }

    // ---------- 界面 ----------

    fun openMenu() {
        _menuOpen.value = true
        _screen.value = Screen.MENU
    }

    fun closeMenu() {
        _menuOpen.value = false
        _screen.value = Screen.PLAYER
    }

    fun goTo(screen: Screen) {
        _screen.value = screen
        if (screen != Screen.MENU) _menuOpen.value = false
    }

    fun back(): Boolean {
        // 全屏返回先回菜单、再返回退出；菜单内返回回到播放画面。
        return when (_screen.value) {
            Screen.PLAYER -> {
                if (!_menuOpen.value) {
                    openMenu()
                    true
                } else {
                    false // 交给 Activity 退出
                }
            }
            Screen.MENU -> {
                closeMenu()
                true
            }
            else -> {
                goTo(Screen.MENU)
                _menuOpen.value = true
                true
            }
        }
    }

    private var infoJob: Job? = null
    fun showInfoBar() {
        _infoBarVisible.value = true
        _controlsVisible.value = false
        infoJob?.cancel()
        infoJob = viewModelScope.launch {
            delay(10_000)
            _infoBarVisible.value = false
            _controlsVisible.value = false
        }
    }

    fun hideInfoBar() {
        infoJob?.cancel()
        _infoBarVisible.value = false
        _controlsVisible.value = false
    }

    fun clearStatus() {
        _status.value = null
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
    }

    fun changeEpgDate(days: Int) {
        val ch = _epgChannel.value ?: return
        _epgDate.update { dayOffset(it, days) }
        loadEpgFor(ch, _epgDate.value)
    }

    fun openProgrammeDetail(programme: Programme) {
        _selectedProgramme.value = programme
        goTo(Screen.DETAIL)
    }

    /** 先查已下载的 XMLTV 全量，没有再走 112114 按频道接口（当天）。 */
    fun loadEpgFor(channel: Channel, dateMillis: Long) {
        viewModelScope.launch {
            val key = epgRepo.epgKeyFor(channel)
            val date = fmtDateApi(dateMillis)
            xmltvCache[key]?.let { list ->
                val day = list.filter { fmtDateApi(it.startMillis) == date }
                if (day.isNotEmpty()) {
                    _epg.update { it + (channel.id to day) }
                    return@launch
                }
            }
            epgRepo.cached(channel.name, date)?.let { list ->
                _epg.update { it + (channel.id to list) }
                return@launch
            }
            val api = _epgApis.value.firstOrNull() ?: return@launch
            // 同步请求放 IO 线程（主线程联网会抛 NetworkOnMainThreadException）。
            withContext(Dispatchers.IO) { epgRepo.loadChannelDay(api, channel.name, date) }.onSuccess { list ->
                _epg.update { it + (channel.id to list) }
            }
        }
    }

    /** EPG 设置页：手动更新全量 XMLTV（带大小核对，过期文件不入库）。 */
    fun refreshXmltv(onDone: (String) -> Unit) {
        viewModelScope.launch {
            val src = _epgSources.value.firstOrNull { it.enabled } ?: run {
                onDone("先在 EPG 设置里加一个 XMLTV 地址")
                return@launch
            }
            // 同步下载必须放 IO 线程：在主线程联网会抛 NetworkOnMainThreadException。
            withContext(Dispatchers.IO) { epgRepo.loadXmltv(src.url) }.onSuccess { map ->
                xmltvCache = map
                viewModelScope.launch { store.setEpgLastUpdate(System.currentTimeMillis()) }
                onDone("节目单已更新：${map.size} 个频道")
            }.onFailure {
                onDone("节目单更新失败：${it.message ?: "下载出错"}，请检查网络或换个节目单地址")
            }
        }
    }

    fun clearEpgCache() {
        xmltvCache = emptyMap()
        _epg.value = emptyMap()
        viewModelScope.launch { store.setEpgLastUpdate(0L) }
        _status.value = "节目单缓存已清除"
    }

    // ---------- 预约 / 回看 ----------

    fun addReservation(programme: Programme) {
        val ch = _current.value ?: _epgChannel.value ?: return
        val r = Reservation(ch.id, ch.name, programme.title, programme.startMillis)
        viewModelScope.launch {
            val list = (_reservations.value + r).distinctBy { it.channelId to it.startMillis }
            _reservations.value = list
            store.saveReservations(list)
            ReservationReceiver.schedule(getApplication(), r)
            _status.value = "已预约《${programme.title}》，到点提醒你"
        }
    }

    fun cancelReservation(programme: Programme) {
        viewModelScope.launch {
            val list = _reservations.value.filterNot {
                it.title == programme.title && it.startMillis == programme.startMillis
            }
            _reservations.value = list
            store.saveReservations(list)
            _status.value = "已取消预约"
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
            _status.value = "这个源不支持回看"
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

    fun setEngine(engine: Engine) {
        viewModelScope.launch { store.setEngine(engine) }
        // 切到 mpv 就立标记；切回 Media3 就清掉。崩了没机会清，下次启动就知道回退。
        setMpvCrashMarker(engine == Engine.MPV)
        // 换引擎后在新引擎上从头试线路。
        errorLineStart = -1
        _engine.value = engine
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
    fun setLogoDir(v: String) = viewModelScope.launch { store.setLogoDir(v) }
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
        _epg.value = emptyMap()
        if (_epgUpdateOnChange.value) refreshXmltv { _status.value = it }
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
