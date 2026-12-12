package com.iptv.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.dSlashFocus
import kotlin.math.roundToInt

/**
 * 音效面板（mpv 专属，V1.2）：右侧滑出，单页（无标签），共 11 行。
 * 深色毛玻璃，背景跟着主菜单遮罩强度；选中项青色玻璃效果；开关都是滑动开关；
 * 改动即生效、自动保存，没有保存按钮；底部没有提示文字。
 * 遥控器：上下换行（列表跟随焦点滚动）、左右改值、OK 确认/切换、返回退出。
 * 行：0 音效渲染模式（自动/兼容/极客）、1 环绕（关/临境/磅礴/穹顶）、
 * 2 音乐厅氛围（关/小型室内/中型剧场/大型大厅）、3 空间感（近场/中场/远场）、
 * 4 混响延迟（关/咫尺/萦绕/浩瀚）、5 声音延迟（关/轻灵/悠远/空谷）、
 * 6 人声增强（关/清晰/透彻/极致）、7 音量均衡、8 音量增益滑杆（0~+12dB）、
 * 9 内置预设（影院/原声/低音/清澈/音乐/新闻/体育/游戏，八片两行）、10 耳机预设。
 * 环绕和音乐厅互斥：开了环绕，音乐厅那行变灰点不了；打开音乐厅，环绕回关。
 * 殿堂级互斥：音乐厅=中型剧场/大型大厅时，混响延迟与声音延迟两行变灰
 * （大厅自带充裕空间反射，不再叠加延迟；核心同样忽略存量值），遥控左右/OK
 * 或触屏点灰行只弹提示、不改值，存量档位保留不清零；小型室内/关时两行可操作
 * （关时选混响延迟是预存档位，切到小型室内即生效）。
 * Tier2 探测已确认失败时“极客”小片变灰：点它/遥控移到它只弹
 * “当前设备不支持极客模式，已使用兼容模式”，不改存量渲染模式。
 * 空间感远场在直播时也允许选（不灰锁）：核心限制混响尾音，ViewModel 弹提示。
 * 增益滑杆：左右 ±1dB 钳住两端不循环，手机点/拖轨道跳到所点位置，改完即生效。
 */
@Composable
fun AudioPanel(
    vm: IptvViewModel,
    settings: AudioSettings,
    maskStrength: Int,
    onSettingChange: (AudioSettings) -> Unit,
    onClose: () -> Unit,
) {
    // 状态下标导航（和画质面板一样）：行下标全在 ViewModel 里，遥控由 Activity 按下标办。
    val rowIndex by vm.audioRowIndex.collectAsState()
    fun hl(i: Int) = rowIndex == i
    val surroundOn = settings.surroundLevel != "OFF"
    // 殿堂级互斥：中型剧场/大型大厅自带充裕空间反射，混响延迟+声音延迟灰锁。
    val hallBlocksDelays = settings.concertHallLevel == "MEDIUM" || settings.concertHallLevel == "HIGH"
    // Tier2 探测已确认失败（同版本缓存）：极客小片变灰，尝试选只弹提示。
    val geekBlocked by vm.audioTier2ProbeFailed.collectAsState()
    fun promptHallBlocksDelays() {
        vm.showStatus("大厅自带充裕空间反射，无需额外叠加延迟")
    }
    fun promptGeekBlocked() {
        vm.showStatus("当前设备不支持极客模式，已使用兼容模式")
    }
    fun change(s: AudioSettings) = onSettingChange(s)
    fun cycleOption(options: List<Pair<String, String>>, current: String, delta: Int, onSelect: (String) -> Unit) {
        val idx = options.indexOfFirst { it.first == current }.takeIf { it >= 0 } ?: 0
        onSelect(options[(idx + delta + options.size) % options.size].first)
    }
    fun selectRenderMode(level: String) {
        // 极客已确认不支持：触屏点/遥控移到都只弹提示，不改存量渲染模式
        // （之前存的极客也保留，实际层级由 ViewModel 解析降 Tier1）。
        if (level == "GEEK" && geekBlocked) promptGeekBlocked()
        else change(settings.copy(renderMode = level))
    }
    fun selectSurroundLevel(level: String) {
        // 选了某档环绕就关掉音乐厅（互斥）；选“关”不动音乐厅。
        change(settings.copy(surroundLevel = level, concertHallLevel = if (level == "OFF") settings.concertHallLevel else "OFF"))
    }
    fun selectConcertHallLevel(level: String) {
        // 环绕开着时整行灰锁（互斥）：触屏点灰片也不改（小片可点是为了灰行提示，
        // 这里静默拦住，和原来点不了的行为一致）。
        if (surroundOn) return
        // 选了某档音乐厅就把环绕回关（互斥）；选“关”不动环绕。
        // 选到中/大档不清混响/声音延迟存量档位，只是灰锁+核心忽略。
        change(settings.copy(concertHallLevel = level, surroundLevel = if (level == "OFF") settings.surroundLevel else "OFF"))
    }
    fun selectSpaceLevel(level: String) {
        // 空间感不灰锁：直播选远场也放行（核心限制尾音 + ViewModel 提示），
        // 存下的 FAR 必须能选、能显示，不能因为当前是直播就点不回去。
        change(settings.copy(spaceLevel = level))
    }
    fun selectReverbDelayLevel(level: String) {
        // 中/大厅灰锁：只弹提示，存量档位保留；小型室内/关可操作。
        if (hallBlocksDelays) promptHallBlocksDelays()
        else change(settings.copy(reverbDelay = level))
    }
    fun selectEchoDelayLevel(level: String) {
        // 同混响延迟：中/大厅灰锁只弹提示，存量档位保留。
        if (hallBlocksDelays) promptHallBlocksDelays()
        else change(settings.copy(echoDelay = level))
    }
    fun selectVocalBoostLevel(level: String) {
        change(settings.copy(vocalBoost = level))
    }
    fun setVolumeGainDb(db: Int) {
        change(settings.copy(volumeGainDb = db.coerceIn(0, 12)))
    }
    // 每行的动作（左右改值 / OK 执行）注册到 ViewModel，Activity 按下标调。
    // 共 11 行，与下面 LazyColumn 的 11 个 item 一一对应（滚动跟随靠这个对应）。
    SideEffect {
        vm.setAudioRows(
            listOf(
                IptvViewModel.PanelRowAction(
                    // 渲染模式行：左右/OK 移到极客且探测已失败时，selectRenderMode
                    // 拦下只弹提示、停在当前档（反方向仍可移开，不会卡死）。
                    onActivate = { cycleOption(AudioSettings.RENDER_MODE_LEVELS, settings.renderMode, 1, ::selectRenderMode) },
                    onCycle = { cycleOption(AudioSettings.RENDER_MODE_LEVELS, settings.renderMode, it, ::selectRenderMode) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleOption(AudioSettings.SURROUND_LEVELS, settings.surroundLevel, 1, ::selectSurroundLevel) },
                    onCycle = { cycleOption(AudioSettings.SURROUND_LEVELS, settings.surroundLevel, it, ::selectSurroundLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    // 音乐厅行：环绕开着时点不了（互斥）；左右在四档之间移，OK 往下一档。
                    onActivate = { if (!surroundOn) cycleOption(AudioSettings.CONCERT_HALL_LEVELS, settings.concertHallLevel, 1, ::selectConcertHallLevel) },
                    onCycle = { if (!surroundOn) cycleOption(AudioSettings.CONCERT_HALL_LEVELS, settings.concertHallLevel, it, ::selectConcertHallLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleOption(AudioSettings.SPACE_LEVELS, settings.spaceLevel, 1, ::selectSpaceLevel) },
                    onCycle = { cycleOption(AudioSettings.SPACE_LEVELS, settings.spaceLevel, it, ::selectSpaceLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    // 混响延迟行：焦点可落上；中/大厅灰锁时左右/OK 只弹提示不改值，
                    // 小型室内/关时左右在四档之间移，OK 往下一档。
                    onActivate = { if (hallBlocksDelays) promptHallBlocksDelays() else cycleOption(AudioSettings.REVERB_DELAY_LEVELS, settings.reverbDelay, 1, ::selectReverbDelayLevel) },
                    onCycle = { if (hallBlocksDelays) promptHallBlocksDelays() else cycleOption(AudioSettings.REVERB_DELAY_LEVELS, settings.reverbDelay, it, ::selectReverbDelayLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    // 声音延迟行：同混响延迟，中/大厅灰锁只弹提示。
                    onActivate = { if (hallBlocksDelays) promptHallBlocksDelays() else cycleOption(AudioSettings.ECHO_DELAY_LEVELS, settings.echoDelay, 1, ::selectEchoDelayLevel) },
                    onCycle = { if (hallBlocksDelays) promptHallBlocksDelays() else cycleOption(AudioSettings.ECHO_DELAY_LEVELS, settings.echoDelay, it, ::selectEchoDelayLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleOption(AudioSettings.VOCAL_BOOST_LEVELS, settings.vocalBoost, 1, ::selectVocalBoostLevel) },
                    onCycle = { cycleOption(AudioSettings.VOCAL_BOOST_LEVELS, settings.vocalBoost, it, ::selectVocalBoostLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { change(settings.copy(volumeLeveling = !settings.volumeLeveling)) },
                ),
                IptvViewModel.PanelRowAction(
                    // 增益滑杆：左右 ±1dB，钳住 0/+12 两端不循环；OK 往 +1（到顶停住）。
                    onActivate = { setVolumeGainDb(settings.volumeGainDb + 1) },
                    onCycle = { setVolumeGainDb(settings.volumeGainDb + it) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleOption(AudioSettings.GENERIC_PRESET_LABELS, settings.preset, 1) { change(settings.copy(preset = it)) } },
                    onCycle = { cycleOption(AudioSettings.GENERIC_PRESET_LABELS, settings.preset, it) { change(settings.copy(preset = it)) } },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleOption(AudioSettings.HEADPHONE_PRESET_LABELS, settings.preset, 1) { change(settings.copy(preset = it)) } },
                    onCycle = { cycleOption(AudioSettings.HEADPHONE_PRESET_LABELS, settings.preset, it) { change(settings.copy(preset = it)) } },
                ),
            )
        )
    }

    // 列表跟随焦点滚动：遥控上下换行时把焦点行滚进可视区（11 行一屏放不下）。
    val listState = rememberLazyListState()
    LaunchedEffect(rowIndex) {
        listState.animateScrollToItem(rowIndex.coerceIn(0, 10))
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
        // 点面板外面关闭：不加黑罩，左边视频保持原亮度不受影响。
        Box(
            Modifier
                .fillMaxSize()
                .clickable { onClose() },
        )
        Column(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(0.5f)
                .widthIn(max = 560.dp)
                .background(
                    Color.Black.copy(alpha = (maskStrength / 100f).coerceIn(0.45f, 0.85f)),
                    RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                )
                .border(
                    1.dp,
                    Color.White.copy(alpha = 0.45f),
                    RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                )
                .padding(horizontal = 20.dp, vertical = 16.dp),
        ) {
            // 标题 + 关闭
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = "音效", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier
                        .clickable { onClose() }
                        .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "✕ 关闭", color = Color.White, fontSize = 17.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().weight(1f)) {
                item {
                    // 音效渲染模式：自动按设备性能+探测选层级，兼容锁轻量链，极客锁卷积。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(0))
                            .padding(vertical = 8.dp),
                    ) {
                        LabelWithNote(label = "音效渲染模式", note = "自动按设备性能选择")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.RENDER_MODE_LEVELS,
                            selected = settings.renderMode,
                            enabled = true,
                            // 探测失败只灰极客一片，自动/兼容照常；点灰片走提示。
                            disabledValues = if (geekBlocked) setOf("GEEK") else emptySet(),
                            onSelect = ::selectRenderMode,
                        )
                    }
                }
                item {
                    // 环绕：标签 + 注释同一行（注释跟在标签后面，不另起一行），
                    // 下面四个小开关：关 / 临境 / 磅礴 / 穹顶。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(1))
                            .padding(vertical = 8.dp),
                    ) {
                        LabelWithNote(label = "环绕", note = "立体声上混 5.1")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.SURROUND_LEVELS,
                            selected = settings.surroundLevel,
                            enabled = true,
                            onSelect = ::selectSurroundLevel,
                        )
                    }
                }
                item {
                    // 音乐厅氛围：和环绕一样，标签 + 注释同一行，下面四个小开关：
                    // 关 / 小型室内 / 中型剧场 / 大型大厅。
                    // 环绕开着时整行变灰、点不了（互斥）。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(2))
                            .padding(vertical = 8.dp)
                            .alpha(if (surroundOn) 0.4f else 1f),
                    ) {
                        LabelWithNote(label = "音乐厅氛围", note = "混响声场")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.CONCERT_HALL_LEVELS,
                            selected = settings.concertHallLevel,
                            enabled = !surroundOn,
                            onSelect = ::selectConcertHallLevel,
                        )
                    }
                }
                item {
                    // 空间感：近场贴耳 / 中场（默认）/ 远场深邃，与音乐厅档位组成矩阵。
                    // 直播选远场不灰锁：核心限制混响尾音，ViewModel 弹提示。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(3))
                            .padding(vertical = 8.dp),
                    ) {
                        LabelWithNote(label = "空间感", note = "近场贴耳 · 远场深邃")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.SPACE_LEVELS,
                            selected = settings.spaceLevel,
                            enabled = true,
                            onSelect = ::selectSpaceLevel,
                        )
                    }
                }
                item {
                    // 混响延迟：预延迟；中/大厅灰锁（整行变灰，点/遥控只弹提示），
                    // 小型室内生效、关时可预存档位。
                    // 标签 + 注释同一行，下面四个小开关：关 / 咫尺 / 萦绕 / 浩瀚，
                    // 再下面一行灰色小字注释各档的毫秒数和听感。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(4))
                            .padding(vertical = 8.dp)
                            .alpha(if (hallBlocksDelays) 0.4f else 1f),
                    ) {
                        LabelWithNote(label = "混响延迟", note = "混响越晚空间感越远")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.REVERB_DELAY_LEVELS,
                            selected = settings.reverbDelay,
                            enabled = !hallBlocksDelays,
                            onSelect = ::selectReverbDelayLevel,
                        )
                        Text(
                            text = "20ms 贴耳亲切 · 60ms 环绕包裹 · 120ms 深远辽阔",
                            color = IptvColors.Muted,
                            fontSize = 15.sp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                item {
                    // 声音延迟：独立单次空间回声；中/大厅灰锁（整行变灰，只弹提示），
                    // 小型室内/关可操作。下面四个小开关：关 / 轻灵 / 悠远 / 空谷。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(5))
                            .padding(vertical = 8.dp)
                            .alpha(if (hallBlocksDelays) 0.4f else 1f),
                    ) {
                        LabelWithNote(label = "声音延迟", note = "独立回声")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.ECHO_DELAY_LEVELS,
                            selected = settings.echoDelay,
                            enabled = !hallBlocksDelays,
                            onSelect = ::selectEchoDelayLevel,
                        )
                    }
                }
                item {
                    // 人声增强：标签 + 注释同一行，下面四个小开关：关 / 清晰 / 透彻 / 极致。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(6))
                            .padding(vertical = 8.dp),
                    ) {
                        LabelWithNote(label = "人声增强", note = "对白更清晰")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.VOCAL_BOOST_LEVELS,
                            selected = settings.vocalBoost,
                            enabled = true,
                            onSelect = ::selectVocalBoostLevel,
                        )
                    }
                }
                item {
                    AudioSwitchRow(
                        label = "音量均衡",
                        note = "大小声自动拉平",
                        checked = settings.volumeLeveling,
                        highlighted = hl(7),
                        onToggle = { change(settings.copy(volumeLeveling = !settings.volumeLeveling)) },
                    )
                }
                item {
                    // 音量增益滑杆：0~+12dB，1dB 一档，当前值显示在标签行右侧；
                    // 遥控左右 ±1dB（钳住两端），手机点/拖轨道跳到所点位置。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(8))
                            .padding(vertical = 8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            LabelWithNote(label = "音量增益", note = "推高音量，限幅防破音")
                            Spacer(Modifier.weight(1f))
                            Text(
                                text = "+${settings.volumeGainDb}dB",
                                color = Color(0xFFB8ECFF),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        GainSlider(
                            valueDb = settings.volumeGainDb,
                            onValueChange = ::setVolumeGainDb,
                        )
                    }
                }
                item {
                    // 内置预设：标题 + 通用八个小片（影院/原声/低音/清澈/音乐/新闻/
                    // 体育/游戏，来源 GENERIC_PRESET_LABELS）。右半面板一行放不下八片，
                    // 拆两行每行四片（片宽不变）；整组一个焦点高亮，遥控左右在八档
                    // 之间循环（行动作不变），滚动跟随仍按 11 行 item 对应。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(9))
                            .padding(vertical = 8.dp),
                    ) {
                        Text(
                            text = "内置预设",
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                        AudioSettings.GENERIC_PRESET_LABELS.chunked(4).forEach { chunk ->
                            CompactChipRow(
                                options = chunk,
                                selected = settings.preset,
                                enabled = true,
                                onSelect = { change(settings.copy(preset = it)) },
                            )
                        }
                    }
                }
                item {
                    // 耳机预设：三个 AutoEq 小片。
                    Column(Modifier.fillMaxWidth()) {
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.HEADPHONE_PRESET_LABELS,
                            selected = settings.preset,
                            enabled = true,
                            highlighted = hl(10),
                            onSelect = { change(settings.copy(preset = it)) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 增益滑杆（0~+12dB）：青色已选段 + 白色滑块；手机点轨道跳到所点位置、
 * 按住横拖连续改（和设置滑动条同样的手感），遥控走行动作左右 ±1dB。
 * 值变化即回调、即生效，不等松手。
 */
@Composable
private fun GainSlider(valueDb: Int, onValueChange: (Int) -> Unit) {
    val fraction = valueDb.coerceIn(0, 12) / 12f
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(36.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val f = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                    onValueChange((f * 12f).roundToInt())
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    val f = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                    onValueChange((f * 12f).roundToInt())
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val trackWidth = maxWidth
        // 轨道底
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .background(Color.White.copy(alpha = 0.18f), RoundedCornerShape(3.dp)),
        )
        // 已选段（青色）
        Box(
            Modifier
                .width(trackWidth * fraction)
                .height(6.dp)
                .background(IptvColors.Cyan, RoundedCornerShape(3.dp)),
        )
        // 滑块
        val thumbOffset = with(LocalDensity.current) {
            ((trackWidth - 22.dp) * fraction).coerceAtLeast(0.dp)
        }
        Box(
            Modifier
                .offset(x = thumbOffset)
                .width(22.dp)
                .height(22.dp)
                .background(Color.White, CircleShape)
                .border(2.dp, IptvColors.Cyan, CircleShape),
        )
    }
}

/** 标签 + 注释：注释跟在标签后面，同一行（不另起一行放下面）。 */
@Composable
private fun LabelWithNote(label: String, note: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text = label, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(10.dp))
        Text(text = note, color = IptvColors.Muted, fontSize = 16.sp)
    }
}

/** 开关行：标签 + 注释同一行，右边是滑动开关；整行可聚焦，左右/OK 切换，触屏点整行切换。 */
@Composable
private fun AudioSwitchRow(
    label: String,
    note: String,
    checked: Boolean,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onToggle: () -> Unit,
) {
    // 状态下标高亮（和画质面板一样）：不再靠 Compose 焦点，按下标画；遥控由 Activity 按下标办。
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onToggle() }
            .dSlashFocus(highlighted)
            .padding(vertical = 8.dp)
            .alpha(if (enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(text = label, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(10.dp))
            Text(text = note, color = IptvColors.Muted, fontSize = 16.sp)
        }
        PremiumSwitch(checked)
    }
}

/** 紧凑选项行：小片贴着文字、不拉宽（和画质面板 OptionRow 的等宽拉伸不一样）；
 *  触屏直接点选项，遥控左右在选项之间移。
 *  enabled=false 是整行灰显（alpha）；disabledValues 是单片灰显（如极客）。
 *  小片始终可点：灰行/灰片的点按交给 onSelect 守卫处理（弹提示或静默拦住），
 *  这样触屏点灰项也有反馈，和遥控左右/OK 的提示行为一致。 */
@Composable
private fun CompactChipRow(
    options: List<Pair<String, String>>,
    selected: String,
    enabled: Boolean,
    highlighted: Boolean = false,
    disabledValues: Set<String> = emptySet(),
    onSelect: (String) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .dSlashFocus(highlighted)
            .padding(vertical = 8.dp)
            .alpha(if (enabled) 1f else 0.4f),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        options.forEach { (value, display) ->
            val isSelected = value == selected
            Box(
                Modifier
                    .alpha(if (value in disabledValues) 0.4f else 1f)
                    .clickable { onSelect(value) }
                    .background(
                        if (isSelected) IptvColors.Cyan.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.10f),
                        RoundedCornerShape(12.dp),
                    )
                    .border(
                        if (isSelected) 1.5.dp else 0.dp,
                        if (isSelected) IptvColors.Cyan else Color.Transparent,
                        RoundedCornerShape(12.dp),
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = display,
                    color = if (isSelected) Color(0xFFB8ECFF) else Color.White,
                    fontSize = 18.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
}
