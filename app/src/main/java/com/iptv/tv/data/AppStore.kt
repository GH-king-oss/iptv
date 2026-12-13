package com.iptv.tv.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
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

private val Context.dataStore by preferencesDataStore(name = "iptv_settings")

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
        // #292 默认值一次性迁移标记（2026-12-12）：旧两个迁移标记已不再使用，留着只为备份兼容。
        private val PIC_DEFAULTS_V292_MIGRATED = booleanPreferencesKey("pic_defaults_v292_migrated")
        // 低配流畅优先一次性迁移标记（2026-12-13）：跑过就永不再改画质，
        // 之后手动改动永远优先。备份导出会带上它但导入不认（和 v292 标记同待遇），
        // 换设备导入后按新设备重新判定一次，不把别的设备的结论带过来。
        private val PIC_LOWEND_SMOOTH_MIGRATED = booleanPreferencesKey("pic_lowend_smooth_migrated")
        // 低配流畅优先迁移 v2 标记（2026-12-13 判定修正）：#298 用总内存
        // <2GB 判定低配，2GB 档电视（如 MiTV3S）totalMem 上报 ≥2.0GiB
        // 被误判高配，旧标记已置位但轻量值没写。v2 配合放宽到 <3GB 的
        // 画质判定换新标记重跑一次；旧标记保留只为备份兼容（同 v292
        // 待遇：导出带上、导入不认，换设备按新设备重新判定）。
        private val PIC_LOWEND_SMOOTH_V2_MIGRATED = booleanPreferencesKey("pic_lowend_smooth_v2_migrated")
        private val PIC_DENOISE = stringPreferencesKey("pic_denoise")
        private val PIC_SIGMOID = booleanPreferencesKey("pic_sigmoid")
        private val PIC_ANIME4K = stringPreferencesKey("pic_anime4k")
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
        // 避免每次启动重复跑非静音实机测试。探测缓存不进备份导入（换设备必须重测）。
        private val AUDIO_TIER2_PROBE_RESULT = stringPreferencesKey("audio_tier2_probe_result")
        private val AUDIO_TIER2_PROBE_VERSION = stringPreferencesKey("audio_tier2_probe_version")
        // Tier1 并联图（asplit/amix）探测缓存（殿堂级 Phase 2）：与 Tier2 同模式，
        // 结果 + 版本指纹（App versionName）；版本对不上就重测。同样不进备份导入。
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

    // 画质增强设置（mpv 专属）。2026-12-12：兜底默认值与 Models.kt 代码默认值同步，
    // 新装机与“恢复默认”一致：AI 超分开、S 形放大开、去色带中（真人参数 4/52/16/14）、锐度 1.0。
    val picAiUpscale: Flow<Boolean> = context.dataStore.data.map { it[PIC_AI_UPSCALE] ?: true }
    val picUpscaleLevel: Flow<String> = context.dataStore.data.map { it[PIC_UPSCALE_LEVEL] ?: "LIGHT" }
    val picDeband: Flow<String> = context.dataStore.data.map { it[PIC_DEBAND] ?: "MEDIUM" }
    val picDebandParams: Flow<String> = context.dataStore.data.map { it[PIC_DEBAND_PARAMS] ?: "4/52/16/14" }
    // 锐度默认 1.0（2026-12-12：去掉 "0" 关选项；真人组默认值 0.85，取最近的可选项 0.8）；老存档里的 "0" 读出来也按 1.0，
    // 读时迁移，不用等一次性迁移标记（那次迁移早跑完了，改它没用）。
    val picSharpness: Flow<String> = context.dataStore.data.map {
        val v = it[PIC_SHARPNESS]
        if (v == null || v == "0") "1.0" else v
    }
    val picDenoise: Flow<String> = context.dataStore.data.map { it[PIC_DENOISE] ?: "MEDIUM" }
    val picSigmoid: Flow<Boolean> = context.dataStore.data.map { it[PIC_SIGMOID] ?: true }
    val picAnime4k: Flow<String> = context.dataStore.data.map { it[PIC_ANIME4K] ?: "OFF" }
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
        val arr = JSONArray(json)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            EpgApiSource(o.getString("id"), o.getString("name"), o.getString("url"))
        }
    }

    suspend fun epgIdMap(): Map<String, String> {
        val json = context.dataStore.data.first()[EPG_ID_MAP] ?: return mapOf("湖南卫视" to "39")
        val o = JSONObject(json)
        return o.keys().asSequence().associateWith { o.getString(it) }
    }

    suspend fun reservations(): List<Reservation> {
        val json = context.dataStore.data.first()[RESERVATIONS] ?: return emptyList()
        val arr = JSONArray(json)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Reservation(o.getString("channelId"), o.getString("channelName"), o.getString("title"), o.getLong("start"))
        }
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
    suspend fun setPicDefaultsV292Migrated() = context.dataStore.edit { it[PIC_DEFAULTS_V292_MIGRATED] = true }
    val picDefaultsV292Migrated: Flow<Boolean> = context.dataStore.data.map { it[PIC_DEFAULTS_V292_MIGRATED] ?: false }
    suspend fun setPicSharpness(v: String) = context.dataStore.edit { it[PIC_SHARPNESS] = v }
    suspend fun setPicDenoise(v: String) = context.dataStore.edit { it[PIC_DENOISE] = v }
    suspend fun setPicSigmoid(v: Boolean) = context.dataStore.edit { it[PIC_SIGMOID] = v }
    suspend fun setPicAnime4k(v: String) = context.dataStore.edit { it[PIC_ANIME4K] = v }
    suspend fun setPicColorPreset(v: String) = context.dataStore.edit { it[PIC_COLOR_PRESET] = v }
    suspend fun setPicMemc(v: Boolean) = context.dataStore.edit { it[PIC_MEMC] = v }

    /**
     * 画质默认一次性迁移（2026-12-13，低配流畅优先；v2 判定修正）：
     * 设备是否画质低配由 ViewModel 判定后传入（总内存 <3GB，与音效
     * AUTO 的 <2GB 判定故意解耦，见 IptvViewModel.isPictureLowEndDevice），
     * 本类不读 ActivityManager。全部判断+写入在一次 edit 里原子完成，
     * 和 #292 迁移合并成一条路，迁移之间不会打架：
     * - v2 已跑过（pic_lowend_smooth_v2_migrated=true）：什么都不写，
     *   手动改动永远优先。注意门控只看 v2 标记：#298 误判高配时置的
     *   旧标记 pic_lowend_smooth_migrated 不再挡路，修正后的迁移能在
     *   那些设备上真正跑一次。
     * - 低配（新装或老装都一样）：写流畅优先值——超分关/去色带关/S 形关/
     *   Anime4K 关/锐度 1.0；色彩/运动补偿/超分类别/去色带参数/降噪保留原值
     *   （没存过就走读时兜底）。同时把 v292 与旧低配标记置 true，#292 的
     *   重默认永不再把低配设备写回去（新装低配也不会先重后轻）。
     * - 高配且 v292 没跑过（新装或 #292 之前的老装）：照旧写 #292 重默认，
     *   行为和原来一字不差。
     * - 高配且 v292 已跑过：画质一个字不写，只补标记。
     */
    suspend fun migratePictureDefaultsForDevice(lowEndDevice: Boolean) {
        context.dataStore.edit { prefs ->
            if (prefs[PIC_LOWEND_SMOOTH_V2_MIGRATED] == true) return@edit
            if (lowEndDevice) {
                prefs[PIC_AI_UPSCALE] = false
                prefs[PIC_DEBAND] = "OFF"
                prefs[PIC_SIGMOID] = false
                prefs[PIC_ANIME4K] = "OFF"
                prefs[PIC_SHARPNESS] = "1.0"
            } else if (prefs[PIC_DEFAULTS_V292_MIGRATED] != true) {
                prefs[PIC_AI_UPSCALE] = true
                prefs[PIC_UPSCALE_LEVEL] = "LIGHT"
                prefs[PIC_DEBAND] = "MEDIUM"
                prefs[PIC_DEBAND_PARAMS] = "4/52/16/14"
                prefs[PIC_SHARPNESS] = "1.0"
                prefs[PIC_SIGMOID] = true
            }
            prefs[PIC_DEFAULTS_V292_MIGRATED] = true
            prefs[PIC_LOWEND_SMOOTH_MIGRATED] = true
            prefs[PIC_LOWEND_SMOOTH_V2_MIGRATED] = true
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

    /** 设置备份：导出全部设置为一个 JSON 文本；导入时按原样恢复。 */
    suspend fun exportBackup(): String {
        val prefs = context.dataStore.data.first()
        val o = JSONObject()
        prefs.asMap().forEach { (k, v) ->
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
        context.dataStore.edit { prefs ->
            o.keys().forEach { key ->
                val v = o.getString(key)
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
                    "mask_strength" -> prefs[MASK_STRENGTH] = v.toIntOrNull() ?: 70
                    "focus_highlight_alpha" -> prefs[FOCUS_HIGHLIGHT_ALPHA] = v.toIntOrNull() ?: 8
                    "unfocused_highlight_scale" -> prefs[UNFOCUSED_HIGHLIGHT_SCALE] = v.toIntOrNull() ?: 10
                    "ui_scale_percent" -> prefs[UI_SCALE_PERCENT] = v.toIntOrNull() ?: 75
                    "logo_source" -> prefs[LOGO_SOURCE] = v
                    "epg_last_update" -> prefs[EPG_LAST_UPDATE] = v.toLongOrNull() ?: 0L
                    "pic_deband_params" -> prefs[PIC_DEBAND_PARAMS] = v
                    "pic_sharpness_migrated" -> prefs[PIC_SHARPNESS_MIGRATED] = v.toBoolean()
                    "pic_ai_default_migrated" -> prefs[PIC_AI_DEFAULT_MIGRATED] = v.toBoolean()
                    "audio_concert_hall_migrated" -> prefs[AUDIO_CONCERT_HALL_MIGRATED] = v.toBoolean()
                    "audio_vocal_migrated" -> prefs[AUDIO_VOCAL_MIGRATED] = v.toBoolean()
                    "pic_ai_upscale" -> prefs[PIC_AI_UPSCALE] = v.toBoolean()
                    "pic_upscale_level" -> prefs[PIC_UPSCALE_LEVEL] = v
                    "pic_deband" -> prefs[PIC_DEBAND] = v
                    "pic_sharpness" -> prefs[PIC_SHARPNESS] = v
                    "pic_denoise" -> prefs[PIC_DENOISE] = v
                    "pic_sigmoid" -> prefs[PIC_SIGMOID] = v.toBoolean()
                    "pic_anime4k" -> prefs[PIC_ANIME4K] = v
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
                    // V1.2 三个新 key。Tier2/Tier1 并联探测缓存故意不导入：备份可能来自
                    // 另一台设备，探测结论不能跨设备复用，导入后必须重测。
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

    private fun decodeSources(json: String): List<SourceEntry> {
        val arr = JSONArray(json)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            SourceEntry(
                o.getString("id"), o.getString("name"), o.getString("url"),
                SourceKind.valueOf(o.optString("kind", "PLAYLIST")),
                o.optInt("channelCount", 0), o.optBoolean("enabled", true),
            )
        }
    }
}
