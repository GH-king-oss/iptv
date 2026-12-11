package com.iptv.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.iptv.tv.data.AudioSettings
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.dSlashFocus

/**
 * 音效面板（mpv 专属）：右侧滑出，单页（无标签）。
 * 深色毛玻璃，背景跟着主菜单遮罩强度；选中项青色玻璃效果；开关都是滑动开关；
 * 改动即生效、自动保存，没有保存按钮；底部没有提示文字。
 * 遥控器：上下换行、左右改值、OK 确认/切换、返回退出。
 * 行：0 环绕（关/临境/磅礴/穹顶）、1 音乐厅氛围（关/小型室内/中型剧场/大型大厅）、
 * 2 混响延迟（关/咫尺/萦绕/浩瀚）、3 声音延迟（关/轻灵/悠远/空谷）、
 * 4 人声增强（关/清晰/透彻/极致）、5 音量均衡、6 通用预设（影院/原声/低音/清澈）、7 耳机预设。
 * 环绕和音乐厅互斥：开了环绕，音乐厅那行变灰点不了；打开音乐厅，环绕回关。
 * 混响延迟只在音乐厅开着时生效、可操作，音乐厅关着时整行变灰点不了。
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
    val concertHallOn = settings.concertHallLevel != "OFF"
    fun change(s: AudioSettings) = onSettingChange(s)
    fun cycleOption(options: List<Pair<String, String>>, current: String, delta: Int, onSelect: (String) -> Unit) {
        val idx = options.indexOfFirst { it.first == current }.takeIf { it >= 0 } ?: 0
        onSelect(options[(idx + delta + options.size) % options.size].first)
    }
    fun selectSurroundLevel(level: String) {
        // 选了某档环绕就关掉音乐厅（互斥）；选“关”不动音乐厅。
        change(settings.copy(surroundLevel = level, concertHallLevel = if (level == "OFF") settings.concertHallLevel else "OFF"))
    }
    fun selectConcertHallLevel(level: String) {
        // 选了某档音乐厅就把环绕回关（互斥）；选“关”不动环绕。
        change(settings.copy(concertHallLevel = level, surroundLevel = if (level == "OFF") settings.surroundLevel else "OFF"))
    }
    fun selectReverbDelayLevel(level: String) {
        // 混响延迟只在音乐厅开着时可操作；音乐厅关着时点不了。
        if (concertHallOn) change(settings.copy(reverbDelay = level))
    }
    fun selectEchoDelayLevel(level: String) {
        change(settings.copy(echoDelay = level))
    }
    fun selectVocalBoostLevel(level: String) {
        change(settings.copy(vocalBoost = level))
    }
    // 每行的动作（左右改值 / OK 执行）注册到 ViewModel，Activity 按下标调。
    SideEffect {
        vm.setAudioRows(
            listOf(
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
                    // 混响延迟行：音乐厅关着时点不了；左右在四档之间移，OK 往下一档。
                    onActivate = { if (concertHallOn) cycleOption(AudioSettings.REVERB_DELAY_LEVELS, settings.reverbDelay, 1, ::selectReverbDelayLevel) },
                    onCycle = { if (concertHallOn) cycleOption(AudioSettings.REVERB_DELAY_LEVELS, settings.reverbDelay, it, ::selectReverbDelayLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleOption(AudioSettings.ECHO_DELAY_LEVELS, settings.echoDelay, 1, ::selectEchoDelayLevel) },
                    onCycle = { cycleOption(AudioSettings.ECHO_DELAY_LEVELS, settings.echoDelay, it, ::selectEchoDelayLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleOption(AudioSettings.VOCAL_BOOST_LEVELS, settings.vocalBoost, 1, ::selectVocalBoostLevel) },
                    onCycle = { cycleOption(AudioSettings.VOCAL_BOOST_LEVELS, settings.vocalBoost, it, ::selectVocalBoostLevel) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { change(settings.copy(volumeLeveling = !settings.volumeLeveling)) },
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
            // 跟随焦点滚动（设置页 e95622d 同款）：遥控上下换行时列表滚到指到的行，
            // 不然下面几行永远看不见、翻不动。音频行号恒 >=0，不用额外判。
            val listState = rememberLazyListState()
            LaunchedEffect(rowIndex) { listState.scrollToItem(rowIndex) }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState) {
                item {
                    // 环绕：标签 + 注释同一行（注释跟在标签后面，不另起一行），
                    // 下面四个小开关：关 / 临境 / 磅礴 / 穹顶。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(0))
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
                            .dSlashFocus(hl(1))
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
                    // 混响延迟：预延迟，只在音乐厅开着时生效、可操作；音乐厅关着时整行变灰、点不了。
                    // 标签 + 注释同一行，下面四个小开关：关 / 咫尺 / 萦绕 / 浩瀚，
                    // 再下面一行灰色小字注释各档的毫秒数和听感。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(2))
                            .padding(vertical = 8.dp)
                            .alpha(if (concertHallOn) 1f else 0.4f),
                    ) {
                        LabelWithNote(label = "混响延迟", note = "混响越晚空间感越远")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.REVERB_DELAY_LEVELS,
                            selected = settings.reverbDelay,
                            enabled = concertHallOn,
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
                    // 声音延迟：独立单次空间回声，不依赖音乐厅；下面四个小开关：关 / 轻灵 / 悠远 / 空谷。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(3))
                            .padding(vertical = 8.dp),
                    ) {
                        LabelWithNote(label = "声音延迟", note = "独立回声")
                        Spacer(Modifier.height(10.dp))
                        CompactChipRow(
                            options = AudioSettings.ECHO_DELAY_LEVELS,
                            selected = settings.echoDelay,
                            enabled = true,
                            onSelect = ::selectEchoDelayLevel,
                        )
                    }
                }
                item {
                    // 人声增强：标签 + 注释同一行，下面四个小开关：关 / 清晰 / 透彻 / 极致。
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .dSlashFocus(hl(4))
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
                        highlighted = hl(5),
                        onToggle = { change(settings.copy(volumeLeveling = !settings.volumeLeveling)) },
                    )
                }
                item {
                    // 内置预设：上面是通用四个，下面是耳机三个；两个都是紧凑小片。
                    Text(
                        text = "内置预设",
                        color = Color.White,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                    )
                }
                item {
                    CompactChipRow(
                        options = AudioSettings.GENERIC_PRESET_LABELS,
                        selected = settings.preset,
                        enabled = true,
                        highlighted = hl(6),
                        onSelect = { change(settings.copy(preset = it)) },
                    )
                }
                item {
                    Spacer(Modifier.height(10.dp))
                    CompactChipRow(
                        options = AudioSettings.HEADPHONE_PRESET_LABELS,
                        selected = settings.preset,
                        enabled = true,
                        highlighted = hl(7),
                        onSelect = { change(settings.copy(preset = it)) },
                    )
                }
            }
        }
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
 *  触屏直接点选项，遥控左右在选项之间移。 */
@Composable
private fun CompactChipRow(
    options: List<Pair<String, String>>,
    selected: String,
    enabled: Boolean,
    highlighted: Boolean = false,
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
                    .clickable(enabled = enabled) { onSelect(value) }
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
