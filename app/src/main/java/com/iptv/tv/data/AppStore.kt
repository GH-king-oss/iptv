package com.iptv.tv.data

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

// corruptionHandler：设置文件损坏时自愈为空设置（走各读时兜底），不再每次启动都崩、陷入崩溃循环。
private val Context.dataStore by preferencesDataStore(
    name = "iptv_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * 持久化：上次频道、收藏、源列表、EPG 设置、播放设置、预约。
 * 源列表与预约以 JSON 字符串存（DataStore Preferences 没有对象类型）。
 */
class AppStore(private val context: Context) {

    companion object {
        private val LAST_CHANNEL = stringPreferencesKey("last_channel_id")
        private val FAVORITES = stringSetPreferencesKey("favorites")
        private val PLAYLIST_SOURCES = stringPreferencesKey("playlist_sources_json")
        private val EPG_SOURCES = stringPreferencesKey("epg_sources_json")
        private val EPG_API_SOURCES = stringPreferencesKey("epg_api_sources_json")
        private val EPG_ID_MAP = stringPreferencesKey("epg_id_map_json")
        private val ENGINE = stringPreferencesKey("engine")
        private val ASPECT = stringPreferencesKey("aspect")
        private val AUTO_RESUME = booleanPreferencesKey("auto_resume_last")
        private val DIGIT_SWITCH = booleanPreferencesKey("digit_switch")
        private val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        private val BACK_TO_PREV = booleanPreferencesKey("back_to_prev")
        private val EPG_RETENTION_DAYS = longPreferencesKey("epg_retention_days")
        private val EPG_LAST_UPDATE = longPreferencesKey("epg_last_update")
        private val EPG_UPDATE_ON_START = booleanPreferencesKey("epg_update_on_start")
        private val EPG_UPDATE_ON_CHANGE = booleanPreferencesKey("epg_update_on_change")
        private val RESERVATIONS = stringPreferencesKey("reservations_json")
        private val ACTIVE_PLAYLIST_ID = stringPreferencesKey("active_playlist_id")
        private val ACTIVE_EPG_ID = stringPreferencesKey("active_epg_id")
        private val SHOW_CHANNEL_NUMBERS = booleanPreferencesKey("show_channel_numbers")
        private val SHOW_LOGO = booleanPreferencesKey("show_logo")
        private val MASK_STRENGTH = intPreferencesKey("mask_strength")
        // 主菜单高亮滑动条（2026-12-10）：聚焦 alpha 0–30（默认 8，即现在的值），
        // 非聚焦倍率 ×10：5–30（0.5×–3.0×，默认 10 = 1.0×，即现在的值）。
        private val FOCUS_HIGHLIGHT_ALPHA = intPreferencesKey("focus_highlight_alpha")
        private val UNFOCUSED_HIGHLIGHT_SCALE = intPreferencesKey("unfocused_highlight_scale")
        // 界面大小（2026-12-10）：百分比，50–100，默认 75（0.75 倍）。
        private val UI_SCALE_PERCENT = intPreferencesKey("ui_scale_percent")
        private val LOGO_SOURCE = stringPreferencesKey("logo_source")
        // 画质增强（mpv 专属）：改动即生效、自动保存。
        private val PIC_AI_UPSCALE = booleanPreferencesKey("pic_ai_upscale")
        private val PIC_UPSCALE_LEVEL = stringPreferencesKey("pic_upscale_level")
        private val PIC_DEBAND = stringPreferencesKey("pic_deband")
        private val PIC_DEBAND_PARAMS = stringPreferencesKey("pic_deband_params")
        private val PIC_SHARPNESS = stringPreferencesKey("pic_sharpness")
        private val PIC_SHARPNESS_MIGRATED = booleanPreferencesKey("pic_sharpness_migrated")
        private val PIC_AI_DEFAULT_MIGRATED = booleanPreferencesKey("pic_ai_default_migrated")
        // 画质纯手动一次性重置标记：跑过就永不再自动改画质，之后手动改动永远优先。
        // 不进备份导出、导入也不认（见 exportBackup/importBackup）：换设备/导入旧备份
        // 不能跳过或重触发重置，导入的画质值按手动选择直接生效。
        private val PIC_MANUAL_RESET_V1 = booleanPreferencesKey("pic_manual_reset_v1")
        private val PIC_DENOISE = stringPreferencesKey("pic_denoise")
        private val PIC_SIGMOID = booleanPreferencesKey("pic_sigmoid")
        private val PIC_SIGMOID_LEVEL = stringPreferencesKey("pic_sigmoid_level")
        private val PIC_ANIME4K = stringPreferencesKey("pic_anime4k")
        private val PIC_ANIME4K_MODEL = stringPreferencesKey("pic_anime4k_model")
        private val PIC_COLOR_PRESET = stringPreferencesKey("pic_color_preset")
        private val PIC_MEMC = booleanPreferencesKey("pic_memc")
        // 音效（mpv 专属）：改动即生效、自动保存；第一次打开默认全关、预设原声。
        private val AUDIO_SURROUND = stringPreferencesKey("audio_surround")
        private val AUDIO_CONCERT_HALL_LEVEL = stringPreferencesKey("audio_concert_hall_level")
        private val AUDIO_CONCERT_HALL_MIGRATED = booleanPreferencesKey("audio_concert_hall_migrated")
        // 旧版音乐厅是布尔开关（同名 key "audio_concert_hall"）：只在一次性迁移里读，读完删除。
        private val AUDIO_CONCERT_HALL_OLD = booleanPreferencesKey("audio_concert_hall")
        private val AUDIO_REVERB_DELAY = stringPreferencesKey("audio_reverb_delay")
        private val AUDIO_ECHO_DELAY = stringPreferencesKey("audio_echo_delay")
        // 人声增强 2026-12-09 由布尔开关改四档（OFF/LOW/MEDIUM/HIGH，存新 key
        // "audio_vocal_boost_level"）；旧布尔 key "audio_vocal_boost" 只在一次性迁移里读，读完删除。
        private val AUDIO_VOCAL_BOOST = stringPreferencesKey("audio_vocal_boost_level")
        private val AUDIO_VOCAL_BOOST_OLD = booleanPreferencesKey("audio_vocal_boost")
        private val AUDIO_VOCAL_MIGRATED = booleanPreferencesKey("audio_vocal_migrated")
        private val AUDIO_VOLUME_LEVELING = booleanPreferencesKey("audio_volume_leveling")
        private val AUDIO_PRESET = stringPreferencesKey("audio_preset")
        // V1.2 音效：渲染模式 AUTO/COMPAT/GEEK（默认自动）、空间感 NEAR/MID/FAR
        // （默认中场）、声音增益 0..+12dB（默认 0）。新 key 带默认值，无需迁移。
        private val AUDIO_RENDER_MODE = stringPreferencesKey("audio_render_mode")
        private val AUDIO_SPACE_LEVEL = stringPreferencesKey("audio_space_level")
        private val AUDIO_VOLUME_GAIN_DB = intPreferencesKey("audio_volume_gain_db")
        // Tier2 可用性探测缓存（规格 §二）：结果 + 版本指纹（设备型号/播放器版本/
        // FFmpeg 版本拼成的字符串，由 Phase 2 定义格式）；版本对不上就重测，
        // 避免每次启动重复跑非静音实机测试。探测缓存不进备份导出/导入（换设备必须重测）。
        private val AUDIO_TIER2_PROBE_RESULT = stringPreferencesKey("audio_tier2_probe_result")
        private val AUDIO_TIER2_PROBE_VERSION = stringPreferencesKey("audio_tier2_probe_version")
        // Tier1 并联图（asplit/amix）探测缓存（殿堂级 Phase 2）：与 Tier2 同模式，
        // 结果 + 版本指纹（App versionName）；版本对不上就重测。同样不进备份导出/导入。
        private val AUDIO_TIER1_PARALLEL_PROBE_RESULT = stringPreferencesKey("audio_tier1_parallel_probe_result")
        private val AUDIO_TIER1_PARALLEL_PROBE_VERSION = stringPreferencesKey("audio_tier1_parallel_probe_version")
    }

    // 默认按频道接口：无。112114 接口已移除（用户侧被屏蔽），只用默认 XMLTV 源（kuke31）。
    private fun defaultEpgApis(): List<EpgApiSource> = emptyList()

    // 默认 XMLTV 源：同一个 kuke31 文件，两条路拿。主源 gh-proxy 挂了就自动换 dpik 备源。
    // 注意：raw.githubusercontent.com 直连在用户侧也被屏蔽，不做备源。
    private fun defaultEpgSources() = listOf(
        SourceEntry(
            id = "kuke31", name = "kuke31 all.xml.gz",
            url = "https://gh-proxy.com/https://raw.githubusercontent.com/kuke31/xmlgz/main/all.xml.gz", kind = SourceKind.EPG_XMLTV,
        ),
        SourceEntry(
            id = "kuke31-dpik", name = "kuke31 all.xml.gz（备用·dpik）",
            url = "https://gh.dpik.top/https://raw.githubusercontent.com/kuke31/xmlgz/main/all.xml.gz", kind = SourceKind.EPG_XMLTV,
        )
    )

    val lastChannelId: Flow<String?> =
        context.dataStore.data.map { it[LAST_CHANNEL] }

    val favorites: Flow<Set<String>> =
        context.dataStore.data.map { it[FAVORITES] ?: emptySet() }

    // 默认引擎 mpv（2026-12-12）：新装机 / 没存过引擎偏好时默认 mpv，省掉“切到 mpv”
    // 那一下的黑屏和切换卡。已存过的用户偏好（之前手动选了 Media3）仍然尊重，
    // 只有没存过值时才落到 MPV。
    val engine: Flow<Engine> = context.dataStore.data.map {
        runCatching { Engine.valueOf(it[ENGINE] ?: "MPV") }.getOrDefault(Engine.MPV)
    }

    val aspect: Flow<AspectMode> = context.dataStore.data.map {
        // 旧版存的 "AUTO" 在新版枚举里已删掉：valueOf 抛异常就回落到原始。
        runCatching { AspectMode.valueOf(it[ASPECT] ?: "ORIGINAL") }.getOrDefault(AspectMode.ORIGINAL)
    }

    val autoResume: Flow<Boolean> = context.dataStore.data.map { it[AUTO_RESUME] ?: true }
    val digitSwitch: Flow<Boolean> = context.dataStore.data.map { it[DIGIT_SWITCH] ?: true }
    val autoReconnect: Flow<Boolean> = context.dataStore.data.map { it[AUTO_RECONNECT] ?: true }
    val backToPrev: Flow<Boolean> = context.dataStore.data.map { it[BACK_TO_PREV] ?: true }
    val epgRetentionDays: Flow<Long> = context.dataStore.data.map { it[EPG_RETENTION_DAYS] ?: 7L }
    val epgLastUpdate: Flow<Long> = context.dataStore.data.map { it[EPG_LAST_UPDATE] ?: 0L }
    val epgUpdateOnStart: Flow<Boolean> = context.dataStore.data.map { it[EPG_UPDATE_ON_START] ?: true }
    val epgUpdateOnChange: Flow<Boolean> = context.dataStore.data.map { it[EPG_UPDATE_ON_CHANGE] ?: true }
    val showChannelNumbers: Flow<Boolean> = context.dataStore.data.map { it[SHOW_CHANNEL_NUMBERS] ?: true }
    val showLogo: Flow<Boolean> = context.dataStore.data.map { it[SHOW_LOGO] ?: true }
    // 主菜单背景遮罩强度（百分比）：默认 70（亮客厅），夜间 45–55。
    val maskStrength: Flow<Int> = context.dataStore.data.map { it[MASK_STRENGTH] ?: 70 }
    // 主菜单高亮滑动条：聚焦 alpha 0–30（默认 8），非聚焦倍率 ×10：5–30（默认 10 = 1.0×）。
    val focusHighlightAlpha: Flow<Int> = context.dataStore.data.map { it[FOCUS_HIGHLIGHT_ALPHA] ?: 8 }
    val unfocusedHighlightScale: Flow<Int> = context.dataStore.data.map { it[UNFOCUSED_HIGHLIGHT_SCALE] ?: 10 }
    // 界面大小（百分比）：50–100，默认 75（0.75 倍）。
    val uiScalePercent: Flow<Int> = context.dataStore.data.map { it[UI_SCALE_PERCENT] ?: 75 }
    // 台标来源：folder = APK 里 assets/logos 文件夹（默认），source = 直播源自带 tvg-logo。
    val logoSource: Flow<String> = context.dataStore.data.map { it[LOGO_SOURCE] ?: "folder" }

    // 画质增强设置（mpv 专属，纯手动）：兜底与 Models.kt 初始值同步，全部关——
    // AI 超分关、去色带关（参数留真人那套 4/52/16/14）、锐度 "0"、降噪关、S 形关。
    val picAiUpscale: Flow<Boolean> = context.dataStore.data.map { it[PIC_AI_UPSCALE] ?: false }
    val picUpscaleLevel: Flow<String> = context.dataStore.data.map { it[PIC_UPSCALE_LEVEL] ?: "LIGHT" }
    val picDeband: Flow<String> = context.dataStore.data.map { it[PIC_DEBAND] ?: "OFF" }
    val picDebandParams: Flow<String> = context.dataStore.data.map { it[PIC_DEBAND_PARAMS] ?: "4/52/16/14" }
    // 锐度存什么读什么，没存过按 "0"（CAS 关）；旧的 "0"→"1.0" 读时迁移已删，
    // "0" 现在就是关，不再被改写成开启。
    val picSharpness: Flow<String> = context.dataStore.data.map { it[PIC_SHARPNESS] ?: "0" }
    val picDenoise: Flow<String> = context.dataStore.data.map { it[PIC_DENOISE] ?: "OFF" }
    val picSigmoid: Flow<Boolean> = context.dataStore.data.map { it[PIC_SIGMOID] ?: false }
    // S 形强度默认中（现有效果）；非法值兜底中。
    val picSigmoidLevel: Flow<String> = context.dataStore.data.map {
        it[PIC_SIGMOID_LEVEL]?.takeIf { v -> v == "WEAK" || v == "MEDIUM" || v == "STRONG" } ?: "MEDIUM"
    }
    val picAnime4k: Flow<String> = context.dataStore.data.map { it[PIC_ANIME4K] ?: "OFF" }
    // Anime4K 模型大小 M/L/VL，默认 M；存了非法值也兜底 M，防手改备份写坏。
    val picAnime4kModel: Flow<String> = context.dataStore.data.map {
        it[PIC_ANIME4K_MODEL]?.takeIf { v -> v == "M" || v == "L" || v == "VL" } ?: "M"
    }
    val picColorPreset: Flow<String> = context.dataStore.data.map { it[PIC_COLOR_PRESET] ?: "ORIGINAL" }
    val picMemc: Flow<Boolean> = context.dataStore.data.map { it[PIC_MEMC] ?: false }

    // 音效设置（mpv 专属）：环绕 OFF/LOW/MEDIUM/HIGH，默认 OFF；音乐厅同档位，默认 OFF；
    // 混响延迟/声音延迟/人声增强同档位制，默认 OFF；预设默认原声。
    val audioSurround: Flow<String> = context.dataStore.data.map { it[AUDIO_SURROUND] ?: "OFF" }
    val audioConcertHall: Flow<String> = context.dataStore.data.map { it[AUDIO_CONCERT_HALL_LEVEL] ?: "OFF" }
    val audioReverbDelay: Flow<String> = context.dataStore.data.map { it[AUDIO_REVERB_DELAY] ?: "OFF" }
    val audioEchoDelay: Flow<String> = context.dataStore.data.map { it[AUDIO_ECHO_DELAY] ?: "OFF" }
    val audioVocalBoost: Flow<String> = context.dataStore.data.map { it[AUDIO_VOCAL_BOOST] ?: "OFF" }
    val audioVolumeLeveling: Flow<Boolean> = context.dataStore.data.map { it[AUDIO_VOLUME_LEVELING] ?: false }
    val audioPreset: Flow<String> = context.dataStore.data.map { it[AUDIO_PRESET] ?: "ORIGINAL" }
    // V1.2：渲染模式默认自动、空间感默认中场、声音增益默认 0dB（读时 clamp 到滑杆范围 0..12）。
    val audioRenderMode: Flow<String> = context.dataStore.data.map { it[AUDIO_RENDER_MODE] ?: "AUTO" }
    val audioSpaceLevel: Flow<String> = context.dataStore.data.map { it[AUDIO_SPACE_LEVEL] ?: "MID" }
    val audioVolumeGainDb: Flow<Int> = context.dataStore.data.map { (it[AUDIO_VOLUME_GAIN_DB] ?: 0).coerceIn(0, 12) }
    // Tier2 探测缓存：没测过为 null；Phase 2 拿 version 与当前指纹比对，不一致就重测。
    val audioTier2ProbeResult: Flow<String?> = context.dataStore.data.map { it[AUDIO_TIER2_PROBE_RESULT] }
    val audioTier2ProbeVersion: Flow<String?> = context.dataStore.data.map { it[AUDIO_TIER2_PROBE_VERSION] }
    // Tier1 并联图探测缓存：没测过为 null；ViewModel 拿 version 与当前版本比对。
    val audioTier1ParallelProbeResult: Flow<String?> = context.dataStore.data.map { it[AUDIO_TIER1_PARALLEL_PROBE_RESULT] }
    val audioTier1ParallelProbeVersion: Flow<String?> = context.dataStore.data.map { it[AUDIO_TIER1_PARALLEL_PROBE_VERSION] }

    suspend fun playlistSources(): List<SourceEntry> {
        val json = context.dataStore.data.first()[PLAYLIST_SOURCES] ?: return emptyList()
        return decodeSources(json)
    }

    suspend fun epgSources(): List<SourceEntry> {
        val json = context.dataStore.data.first()[EPG_SOURCES] ?: return defaultEpgSources()
        return decodeSources(json)
    }

    /** 启动加载 EPG 源：已存列表里缺了哪个默认源就补上（老版本装机只存了主源，升级后备源自动补齐），补完存盘。 */
    suspend fun epgSourcesWithDefaults(): List<SourceEntry> {
        val stored = epgSources()
        val missing = defaultEpgSources().filter { d -> stored.none { it.id == d.id } }
        if (missing.isEmpty()) return stored
        val merged = stored + missing
        saveEpgSources(merged)
        return merged
    }

    suspend fun epgApiSources(): List<EpgApiSource> {
        val json = context.dataStore.data.first()[EPG_API_SOURCES] ?: return defaultEpgApis()
        // 存坏了就回默认（空），单条坏了只丢那条，不抛异常拖垮启动。
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { i -> arr.optJSONObject(i) }.mapNotNull { o ->
                o?.let { EpgApiSource(it.optString("id"), it.optString("name"), it.optString("url")) }
            }
        }.getOrElse { defaultEpgApis() }
    }

    suspend fun epgIdMap(): Map<String, String> {
        val json = context.dataStore.data.first()[EPG_ID_MAP] ?: return mapOf("湖南卫视" to "39")
        // 存坏了就回默认映射，不抛异常。
        return runCatching {
            val o = JSONObject(json)
            o.keys().asSequence().associateWith { o.optString(it) }
        }.getOrElse { mapOf("湖南卫视" to "39") }
    }

    suspend fun reservations(): List<Reservation> {
        val json = context.dataStore.data.first()[RESERVATIONS] ?: return emptyList()
        // 存坏了就回空，单条坏了只丢那条，不抛异常拖垮启动。
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { i -> arr.optJSONObject(i) }.mapNotNull { o ->
                o?.let {
                    Reservation(
                        it.optString("channelId"), it.optString("channelName"),
                        it.optString("title"), it.optLong("start"),
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    suspend fun setLastChannel(id: String) = context.dataStore.edit { it[LAST_CHANNEL] = id }
    suspend fun setEngine(e: Engine) = context.dataStore.edit { it[ENGINE] = e.name }
    suspend fun setAspect(a: AspectMode) = context.dataStore.edit { it[ASPECT] = a.name }
    suspend fun setAutoResume(v: Boolean) = context.dataStore.edit { it[AUTO_RESUME] = v }
    suspend fun setDigitSwitch(v: Boolean) = context.dataStore.edit { it[DIGIT_SWITCH] = v }
    suspend fun setAutoReconnect(v: Boolean) = context.dataStore.edit { it[AUTO_RECONNECT] = v }
    suspend fun setBackToPrev(v: Boolean) = context.dataStore.edit { it[BACK_TO_PREV] = v }
    suspend fun setEpgRetentionDays(v: Long) = context.dataStore.edit { it[EPG_RETENTION_DAYS] = v }
    suspend fun setEpgUpdateOnStart(v: Boolean) = context.dataStore.edit { it[EPG_UPDATE_ON_START] = v }
    suspend fun setEpgUpdateOnChange(v: Boolean) = context.dataStore.edit { it[EPG_UPDATE_ON_CHANGE] = v }
    suspend fun setEpgLastUpdate(v: Long) = context.dataStore.edit { it[EPG_LAST_UPDATE] = v }
    suspend fun setShowChannelNumbers(v: Boolean) = context.dataStore.edit { it[SHOW_CHANNEL_NUMBERS] = v }
    suspend fun setShowLogo(v: Boolean) = context.dataStore.edit { it[SHOW_LOGO] = v }
    suspend fun setMaskStrength(v: Int) = context.dataStore.edit { it[MASK_STRENGTH] = v }
    suspend fun setFocusHighlightAlpha(v: Int) = context.dataStore.edit { it[FOCUS_HIGHLIGHT_ALPHA] = v }
    suspend fun setUnfocusedHighlightScale(v: Int) = context.dataStore.edit { it[UNFOCUSED_HIGHLIGHT_SCALE] = v }
    suspend fun setUiScalePercent(v: Int) = context.dataStore.edit { it[UI_SCALE_PERCENT] = v }
    suspend fun setLogoSource(v: String) = context.dataStore.edit { it[LOGO_SOURCE] = v }
    suspend fun setPicAiUpscale(v: Boolean) = context.dataStore.edit { it[PIC_AI_UPSCALE] = v }
    suspend fun setPicUpscaleLevel(v: String) = context.dataStore.edit { it[PIC_UPSCALE_LEVEL] = v }
    suspend fun setPicDeband(v: String) = context.dataStore.edit { it[PIC_DEBAND] = v }
    suspend fun setPicDebandParams(v: String) = context.dataStore.edit { it[PIC_DEBAND_PARAMS] = v }
    suspend fun setPicSharpnessMigrated() = context.dataStore.edit { it[PIC_SHARPNESS_MIGRATED] = true }
    val picSharpnessMigrated: Flow<Boolean> = context.dataStore.data.map { it[PIC_SHARPNESS_MIGRATED] ?: false }
    suspend fun setPicAiDefaultMigrated() = context.dataStore.edit { it[PIC_AI_DEFAULT_MIGRATED] = true }
    val picAiDefaultMigrated: Flow<Boolean> = context.dataStore.data.map { it[PIC_AI_DEFAULT_MIGRATED] ?: false }
    suspend fun setPicSharpness(v: String) = context.dataStore.edit { it[PIC_SHARPNESS] = v }
    suspend fun setPicDenoise(v: String) = context.dataStore.edit { it[PIC_DENOISE] = v }
    suspend fun setPicSigmoid(v: Boolean) = context.dataStore.edit { it[PIC_SIGMOID] = v }
    suspend fun setPicAnime4k(v: String) = context.dataStore.edit { it[PIC_ANIME4K] = v }
    suspend fun setPicColorPreset(v: String) = context.dataStore.edit { it[PIC_COLOR_PRESET] = v }
    suspend fun setPicMemc(v: Boolean) = context.dataStore.edit { it[PIC_MEMC] = v }

    /** 画质整组原子落盘（2026-12-15 修手动开滤镜没效果）：以前面板改一次
     *  设置要连发 10 次独立 edit，连开超分/S形/去色带时多个写任务交错，
     *  旧快照的晚到 edit 能把新开关覆盖回关，收集器再把 UI 状态和
     *  已应用的链一起打回全关。一次 edit 写全部 key，整组值原子生效，
     *  收集器只会收到完整的新状态。 */
    suspend fun setPictureSettings(s: PictureSettings) = context.dataStore.edit { prefs ->
        prefs[PIC_AI_UPSCALE] = s.aiUpscale
        prefs[PIC_UPSCALE_LEVEL] = s.upscaleLevel
        prefs[PIC_DEBAND] = s.deband
        prefs[PIC_DEBAND_PARAMS] = s.debandParams
        prefs[PIC_SHARPNESS] = s.sharpness
        prefs[PIC_DENOISE] = s.denoise
        prefs[PIC_SIGMOID] = s.sigmoid
        prefs[PIC_SIGMOID_LEVEL] = s.sigmoidLevel
        prefs[PIC_ANIME4K] = s.anime4k
        prefs[PIC_ANIME4K_MODEL] = s.anime4kModel
        prefs[PIC_COLOR_PRESET] = s.colorPreset
        prefs[PIC_MEMC] = s.memc
    }

    /** 把全部画质 key 写成纯手动初始值（全关）。调用方必须在一次 edit 里调，
     *  保证整组值原子落盘，不会出现写一半的状态。 */
    private fun MutablePreferences.writePictureInitial() {
        this[PIC_AI_UPSCALE] = false
        this[PIC_UPSCALE_LEVEL] = "LIGHT"
        this[PIC_DEBAND] = "OFF"
        this[PIC_DEBAND_PARAMS] = "4/52/16/14"
        this[PIC_SHARPNESS] = "0"
        this[PIC_DENOISE] = "OFF"
        this[PIC_SIGMOID] = false
        this[PIC_SIGMOID_LEVEL] = "MEDIUM"
        this[PIC_ANIME4K] = "OFF"
        this[PIC_ANIME4K_MODEL] = "M"
        this[PIC_COLOR_PRESET] = "ORIGINAL"
        this[PIC_MEMC] = false
    }

    /**
     * 画质纯手动一次性重置：标记没置过才在同一次 edit 里把全部画质写回
     * 初始全关并置标记（原子完成，中途崩了下次启动会重跑），返回是否真重置了；
     * 标记已置过什么都不写、返回 false，之后手动改动永远优先。
     */
    suspend fun resetPictureToInitialOnce(): Boolean {
        var didReset = false
        context.dataStore.edit { prefs ->
            didReset = false
            if (prefs[PIC_MANUAL_RESET_V1] == true) return@edit
            prefs.writePictureInitial()
            prefs[PIC_MANUAL_RESET_V1] = true
            didReset = true
        }
        return didReset
    }

    /** 无条件重置画质为初始全关并置标记（崩溃重启路径用，不看标记）。 */
    suspend fun resetPictureToInitial() {
        context.dataStore.edit { prefs ->
            prefs.writePictureInitial()
            prefs[PIC_MANUAL_RESET_V1] = true
        }
    }

    suspend fun setAudioSurround(v: String) = context.dataStore.edit { it[AUDIO_SURROUND] = v }
    suspend fun setAudioConcertHall(v: String) = context.dataStore.edit { it[AUDIO_CONCERT_HALL_LEVEL] = v }
    /** 音乐厅布尔开关 → 档位一次性迁移：旧版 true 变成 "MEDIUM"（原来唯一的强度），
     *  false 变成 "OFF"；只跑一次，跑完删掉旧 key。ViewModel 启动时先调它再读数。 */
    suspend fun migrateAudioConcertHall() {
        val prefs = context.dataStore.data.first()
        if (prefs[AUDIO_CONCERT_HALL_MIGRATED] == true) return
        val old = prefs[AUDIO_CONCERT_HALL_OLD]
        context.dataStore.edit {
            if (old == true) it[AUDIO_CONCERT_HALL_LEVEL] = "MEDIUM"
            it.remove(AUDIO_CONCERT_HALL_OLD)
            it[AUDIO_CONCERT_HALL_MIGRATED] = true
        }
    }
    suspend fun setAudioReverbDelay(v: String) = context.dataStore.edit { it[AUDIO_REVERB_DELAY] = v }
    suspend fun setAudioEchoDelay(v: String) = context.dataStore.edit { it[AUDIO_ECHO_DELAY] = v }
    /** 人声增强布尔开关 → 四档一次性迁移：旧版 true 变成 "MEDIUM"（透彻，原来 +6dB 那档
     *  的近似强度），false 变成 "OFF"；只跑一次，跑完删掉旧 key。ViewModel 启动时先调它再读数。 */
    suspend fun migrateAudioVocalBoost() {
        val prefs = context.dataStore.data.first()
        if (prefs[AUDIO_VOCAL_MIGRATED] == true) return
        val old = prefs[AUDIO_VOCAL_BOOST_OLD]
        context.dataStore.edit {
            if (old == true) it[AUDIO_VOCAL_BOOST] = "MEDIUM"
            it.remove(AUDIO_VOCAL_BOOST_OLD)
            it[AUDIO_VOCAL_MIGRATED] = true
        }
    }
    suspend fun setAudioVocalBoost(v: String) = context.dataStore.edit { it[AUDIO_VOCAL_BOOST] = v }
    suspend fun setAudioVolumeLeveling(v: Boolean) = context.dataStore.edit { it[AUDIO_VOLUME_LEVELING] = v }
    suspend fun setAudioPreset(v: String) = context.dataStore.edit { it[AUDIO_PRESET] = v }
    suspend fun setAudioRenderMode(v: String) = context.dataStore.edit { it[AUDIO_RENDER_MODE] = v }
    suspend fun setAudioSpaceLevel(v: String) = context.dataStore.edit { it[AUDIO_SPACE_LEVEL] = v }
    suspend fun setAudioVolumeGainDb(v: Int) = context.dataStore.edit { it[AUDIO_VOLUME_GAIN_DB] = v.coerceIn(0, 12) }
    suspend fun setAudioTier2ProbeResult(v: String) = context.dataStore.edit { it[AUDIO_TIER2_PROBE_RESULT] = v }
    suspend fun setAudioTier2ProbeVersion(v: String) = context.dataStore.edit { it[AUDIO_TIER2_PROBE_VERSION] = v }
    /** 探测结果与版本指纹一次写完，避免只写一半时下次启动误读旧结果。 */
    suspend fun setAudioTier2Probe(result: String, version: String) = context.dataStore.edit {
        it[AUDIO_TIER2_PROBE_RESULT] = result
        it[AUDIO_TIER2_PROBE_VERSION] = version
    }
    /** Tier1 并联图探测结果与版本指纹一次写完（同 Tier2，避免只写一半误读）。 */
    suspend fun setAudioTier1ParallelProbe(result: String, version: String) = context.dataStore.edit {
        it[AUDIO_TIER1_PARALLEL_PROBE_RESULT] = result
        it[AUDIO_TIER1_PARALLEL_PROBE_VERSION] = version
    }
    suspend fun setActivePlaylistId(id: String) = context.dataStore.edit { it[ACTIVE_PLAYLIST_ID] = id }
    suspend fun setActiveEpgId(id: String) = context.dataStore.edit { it[ACTIVE_EPG_ID] = id }

    suspend fun toggleFavorite(channelId: String) {
        context.dataStore.edit { prefs ->
            val cur = (prefs[FAVORITES] ?: emptySet()).toMutableSet()
            if (channelId in cur) cur.remove(channelId) else cur.add(channelId)
            prefs[FAVORITES] = cur
        }
    }

    suspend fun savePlaylistSources(list: List<SourceEntry>) =
        context.dataStore.edit { it[PLAYLIST_SOURCES] = encodeSources(list) }

    suspend fun saveEpgSources(list: List<SourceEntry>) =
        context.dataStore.edit { it[EPG_SOURCES] = encodeSources(list) }

    suspend fun saveEpgApiSources(list: List<EpgApiSource>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.urlTemplate)) }
        context.dataStore.edit { it[EPG_API_SOURCES] = arr.toString() }
    }

    suspend fun saveEpgIdMap(map: Map<String, String>) {
        val o = JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        context.dataStore.edit { it[EPG_ID_MAP] = o.toString() }
    }

    suspend fun saveReservations(list: List<Reservation>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("channelId", it.channelId).put("channelName", it.channelName)
                    .put("title", it.title).put("start", it.startMillis)
            )
        }
        context.dataStore.edit { it[RESERVATIONS] = arr.toString() }
    }

    /** 设置备份：导出全部设置为一个 JSON 文本；导入时按原样恢复。
     *  不导出的：画质重置标记（换设备不能靠备份跳过重置）、音效探测缓存
     *  （换设备必须重测）、已删除的旧画质迁移标记（存量文件里可能还留着，
     *  不再往外传）。 */
    suspend fun exportBackup(): String {
        val prefs = context.dataStore.data.first()
        val excluded = setOf(
            PIC_MANUAL_RESET_V1.name,
            AUDIO_TIER2_PROBE_RESULT.name, AUDIO_TIER2_PROBE_VERSION.name,
            AUDIO_TIER1_PARALLEL_PROBE_RESULT.name, AUDIO_TIER1_PARALLEL_PROBE_VERSION.name,
            "pic_defaults_v292_migrated", "pic_lowend_smooth_migrated",
            "pic_lowend_smooth_v2_migrated",
        )
        val o = JSONObject()
        prefs.asMap().forEach { (k, v) ->
            if (k.name in excluded) return@forEach
            // 收藏是 Set<String>：写成真正的 JSON 数组，别用 toString() 的
            // "[id1, id2]" 形式，那个导入时解析不了。
            if (k.name == "favorites" && v is Set<*>) {
                val arr = JSONArray()
                v.forEach { arr.put(it.toString()) }
                o.put(k.name, arr)
            } else {
                o.put(k.name, v.toString())
            }
        }
        return o.toString(2)
    }

    suspend fun importBackup(json: String) {
        val o = JSONObject(json)
        // 先校验内部 JSON 字段的形状，校验不过直接抛、一个字都不写，
        // 由调用方提示用户；不能写一半才发现备份是坏的。
        validateBackupInternalJson(o)
        context.dataStore.edit { prefs ->
            o.keys().forEach { key ->
                // 不能用 o.getString(key)：favorites 导出的是 JSONArray，
                // getString 对数组/对象直接抛 JSONException，自己的备份
                // 导出来就导不回去（有收藏时必现）。统一转文本再分发。
                val v = when (val raw = o.opt(key)) {
                    is String -> raw
                    is JSONArray, is JSONObject -> raw.toString()
                    null, JSONObject.NULL -> return@forEach
                    else -> raw.toString()
                }
                when (key) {
                    "last_channel_id" -> prefs[LAST_CHANNEL] = v
                    "engine" -> prefs[ENGINE] = v
                    "aspect" -> prefs[ASPECT] = v
                    "auto_resume_last" -> prefs[AUTO_RESUME] = v.toBoolean()
                    "digit_switch" -> prefs[DIGIT_SWITCH] = v.toBoolean()
                    "auto_reconnect" -> prefs[AUTO_RECONNECT] = v.toBoolean()
                    "back_to_prev" -> prefs[BACK_TO_PREV] = v.toBoolean()
                    "epg_retention_days" -> prefs[EPG_RETENTION_DAYS] = v.toLongOrNull() ?: 7L
                    "epg_update_on_start" -> prefs[EPG_UPDATE_ON_START] = v.toBoolean()
                    "epg_update_on_change" -> prefs[EPG_UPDATE_ON_CHANGE] = v.toBoolean()
                    "playlist_sources_json" -> prefs[PLAYLIST_SOURCES] = v
                    "epg_sources_json" -> prefs[EPG_SOURCES] = v
                    "epg_api_sources_json" -> prefs[EPG_API_SOURCES] = v
                    "epg_id_map_json" -> prefs[EPG_ID_MAP] = v
                    "reservations_json" -> prefs[RESERVATIONS] = v
                    // 之前漏的：收藏、显示开关、遮罩、滑动条、台标来源、上次更新、
                    // 去色带参数、迁移标记——不补的话导入后这些悄悄变回默认值。
                    "favorites" -> {
                        val set = runCatching {
                            val arr = JSONArray(v)
                            List(arr.length()) { arr.getString(it) }.toSet()
                        }.getOrElse {
                            // 旧备份格式：Kotlin Set.toString() "[id1, id2]"。
                            v.trim().removePrefix("[").removeSuffix("]").split(",")
                                .map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        }
                        prefs[FAVORITES] = set
                    }
                    "active_playlist_id" -> prefs[ACTIVE_PLAYLIST_ID] = v
                    "active_epg_id" -> prefs[ACTIVE_EPG_ID] = v
                    "show_channel_numbers" -> prefs[SHOW_CHANNEL_NUMBERS] = v.toBoolean()
                    "show_logo" -> prefs[SHOW_LOGO] = v.toBoolean()
                    // 数值型导入一律 clamp 到各自滑杆范围，防手改备份写出越界值。
                    "mask_strength" -> prefs[MASK_STRENGTH] = (v.toIntOrNull() ?: 70).coerceIn(0, 100)
                    "focus_highlight_alpha" -> prefs[FOCUS_HIGHLIGHT_ALPHA] = (v.toIntOrNull() ?: 8).coerceIn(0, 30)
                    "unfocused_highlight_scale" -> prefs[UNFOCUSED_HIGHLIGHT_SCALE] = (v.toIntOrNull() ?: 10).coerceIn(5, 30)
                    "ui_scale_percent" -> prefs[UI_SCALE_PERCENT] = (v.toIntOrNull() ?: 75).coerceIn(50, 100)
                    "logo_source" -> prefs[LOGO_SOURCE] = v
                    "epg_last_update" -> prefs[EPG_LAST_UPDATE] = v.toLongOrNull() ?: 0L
                    "pic_deband_params" -> prefs[PIC_DEBAND_PARAMS] = v
                    "pic_sharpness_migrated" -> prefs[PIC_SHARPNESS_MIGRATED] = v.toBoolean()
                    "pic_ai_default_migrated" -> prefs[PIC_AI_DEFAULT_MIGRATED] = v.toBoolean()
                    "audio_concert_hall_migrated" -> prefs[AUDIO_CONCERT_HALL_MIGRATED] = v.toBoolean()
                    "audio_vocal_migrated" -> prefs[AUDIO_VOCAL_MIGRATED] = v.toBoolean()
                    // 画质重置标记与旧迁移标记导入一律不认：导入旧备份不能跳过
                    // 或重触发一次性重置；下面导入的画质值按手动选择直接生效。
                    "pic_manual_reset_v1",
                    "pic_defaults_v292_migrated",
                    "pic_lowend_smooth_migrated",
                    "pic_lowend_smooth_v2_migrated" -> Unit
                    "pic_ai_upscale" -> prefs[PIC_AI_UPSCALE] = v.toBoolean()
                    "pic_upscale_level" -> prefs[PIC_UPSCALE_LEVEL] = v
                    "pic_deband" -> prefs[PIC_DEBAND] = v
                    // "0" 就是 CAS 关，原样导入，不再改写成开启值。
                    "pic_sharpness" -> prefs[PIC_SHARPNESS] = v
                    "pic_denoise" -> prefs[PIC_DENOISE] = v
                    "pic_sigmoid" -> prefs[PIC_SIGMOID] = v.toBoolean()
                    // 旧备份无强度字段：不写、读时兜底中。
                    "pic_sigmoid_level" -> prefs[PIC_SIGMOID_LEVEL] =
                        v.takeIf { it == "WEAK" || it == "MEDIUM" || it == "STRONG" } ?: "MEDIUM"
                    "pic_anime4k" -> prefs[PIC_ANIME4K] = v
                    // 旧备份没有模型大小字段：不写、读时兜底 M；新备份原样恢复。
                    "pic_anime4k_model" -> prefs[PIC_ANIME4K_MODEL] =
                        v.takeIf { it == "M" || it == "L" || it == "VL" } ?: "M"
                    "pic_color_preset" -> prefs[PIC_COLOR_PRESET] = v
                    "pic_memc" -> prefs[PIC_MEMC] = v.toBoolean()
                    "audio_surround" -> prefs[AUDIO_SURROUND] = v
                    // 旧备份里的 "audio_concert_hall" 是布尔文本：true→MEDIUM，false→OFF。
                    "audio_concert_hall" -> prefs[AUDIO_CONCERT_HALL_LEVEL] = when (v) {
                        "true" -> "MEDIUM"
                        "false" -> "OFF"
                        else -> v
                    }
                    "audio_concert_hall_level" -> prefs[AUDIO_CONCERT_HALL_LEVEL] = v
                    "audio_reverb_delay" -> prefs[AUDIO_REVERB_DELAY] = v
                    "audio_echo_delay" -> prefs[AUDIO_ECHO_DELAY] = v
                    // 旧备份里的 "audio_vocal_boost" 是布尔文本：true→MEDIUM，false→OFF；
                    // 新备份用 "audio_vocal_boost_level" 直接存档位。
                    "audio_vocal_boost" -> prefs[AUDIO_VOCAL_BOOST] = when (v) {
                        "true" -> "MEDIUM"
                        "false" -> "OFF"
                        else -> v
                    }
                    "audio_vocal_boost_level" -> prefs[AUDIO_VOCAL_BOOST] = v
                    "audio_volume_leveling" -> prefs[AUDIO_VOLUME_LEVELING] = v.toBoolean()
                    "audio_preset" -> prefs[AUDIO_PRESET] = v
                    // Tier2/Tier1 并联探测缓存故意不导入：备份可能来自另一台设备，
                    // 探测结论不能跨设备复用，导入后必须重测。
                    "audio_tier2_probe_result", "audio_tier2_probe_version",
                    "audio_tier1_parallel_probe_result",
                    "audio_tier1_parallel_probe_version" -> Unit
                    // V1.2 三个新 key。
                    "audio_render_mode" -> prefs[AUDIO_RENDER_MODE] = v
                    "audio_space_level" -> prefs[AUDIO_SPACE_LEVEL] = v
                    "audio_volume_gain_db" -> prefs[AUDIO_VOLUME_GAIN_DB] =
                        (v.toIntOrNull() ?: 0).coerceIn(0, 12)
                }
            }
        }
    }

    private fun encodeSources(list: List<SourceEntry>): String {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("id", it.id).put("name", it.name).put("url", it.url)
                    .put("kind", it.kind.name).put("channelCount", it.channelCount)
                    .put("enabled", it.enabled)
            )
        }
        return arr.toString()
    }

    /**
     * 备份导入前校验：内部 JSON 字段（源列表/EPG 接口/ID 映射/预约）只要
     * 出现就必须能解析且形状对（数组里是对象、必填字符串字段齐、预约
     * start 是数字、源 kind 是合法枚举）；任一不对抛 IllegalArgumentException，
     * 调用方据此提示且不写任何设置。字段缺席不算错（旧备份可能没有）。
     */
    private fun validateBackupInternalJson(o: JSONObject) {
        fun bad(key: String): Nothing =
            throw IllegalArgumentException("备份里的 $key 格式不对，未导入任何设置")
        // 备份里这些字段是 JSON 文本字符串；手写备份也可能直接嵌数组/对象，
        // 两种都认，其余类型算坏。
        fun text(key: String): String? {
            if (!o.has(key) || o.isNull(key)) return null
            return when (val v = o.opt(key)) {
                is String -> v
                is JSONArray, is JSONObject -> v.toString()
                else -> bad(key)
            }
        }
        fun arrayOfObjects(key: String): List<JSONObject>? {
            val t = text(key) ?: return null
            val arr = runCatching { JSONArray(t) }.getOrElse { bad(key) }
            return List(arr.length()) { i -> arr.optJSONObject(i) ?: bad(key) }
        }
        fun requireStrings(key: String, obj: JSONObject, vararg fields: String) {
            for (f in fields) if (obj.opt(f) !is String) bad(key)
        }
        for (key in listOf("playlist_sources_json", "epg_sources_json")) {
            arrayOfObjects(key)?.forEach { src ->
                requireStrings(key, src, "id", "name", "url")
                val kind = src.opt("kind")
                if (kind != null && (kind !is String ||
                        runCatching { SourceKind.valueOf(kind) }.isFailure)) bad(key)
                val count = src.opt("channelCount")
                if (count != null && count !is Number) bad(key)
                val enabled = src.opt("enabled")
                if (enabled != null && enabled !is Boolean) bad(key)
            }
        }
        arrayOfObjects("epg_api_sources_json")?.forEach { api ->
            requireStrings("epg_api_sources_json", api, "id", "name", "url")
        }
        text("epg_id_map_json")?.let { t ->
            val map = runCatching { JSONObject(t) }.getOrElse { bad("epg_id_map_json") }
            map.keys().forEach { k -> if (map.opt(k) !is String) bad("epg_id_map_json") }
        }
        arrayOfObjects("reservations_json")?.forEach { r ->
            requireStrings("reservations_json", r, "channelId", "channelName", "title")
            if (r.opt("start") !is Number) bad("reservations_json")
        }
    }

    private fun decodeSources(json: String): List<SourceEntry> {
        // 存坏了就回空，单条坏了只丢那条；kind 不认识回落 PLAYLIST，不抛异常。
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { i -> arr.optJSONObject(i) }.mapNotNull { o ->
                o?.let {
                    SourceEntry(
                        it.optString("id"), it.optString("name"), it.optString("url"),
                        runCatching { SourceKind.valueOf(it.optString("kind", "PLAYLIST")) }
                            .getOrDefault(SourceKind.PLAYLIST),
                        it.optInt("channelCount", 0), it.optBoolean("enabled", true),
                    )
                }
            }
        }.getOrElse { emptyList() }
    }
}
