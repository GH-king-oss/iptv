package com.iptv.tv.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.iptv.tv.data.PictureSettings
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.dSlashFocus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 画质增强面板（mpv 专属）：右侧滑出，两标签页（超分 / 色彩运动）。
 * 深色毛玻璃，背景跟着主菜单遮罩强度；选中项青色玻璃效果；开关都是滑动开关；
 * 改动即生效、自动保存，没有保存按钮；底部没有提示文字。
 * 遥控器：上下换行、左右改值/切标签、OK 确认/切换、返回退出。
 */
@Composable
fun PicturePanel(
    settings: PictureSettings,
    maskStrength: Int,
    comparing: Boolean,
    diagnostics: String,
    onRefreshDiagnostics: () -> Unit,
    onSettingChange: (PictureSettings) -> Unit,
    onHoldCompare: (Boolean) -> Unit,
    onCompareToggle: () -> Unit,
    onResetDefaults: () -> Unit,
    onClose: () -> Unit,
) {
    var tab by remember { mutableStateOf(0) }
    // Anime4K 开自动关 AI 超分和降噪（Restore 自带降噪）；关了不自动恢复。
    val animeOn = settings.anime4k != "OFF"
    fun change(s: PictureSettings) {
        if (s.anime4k != "OFF" && s.anime4k != settings.anime4k) {
            onSettingChange(s.copy(aiUpscale = false, denoise = "OFF"))
        } else {
            onSettingChange(s)
        }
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
                Text(text = "画质增强", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier
                        .focusable()
                        .clickable { onClose() }
                        .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "✕ 关闭", color = Color.White, fontSize = 17.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            // 标签栏：连在一起的分段控制器，左右切标签。
            SegmentedTabs(tab) { tab = it }
            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                if (tab == 0) {
                    item {
                        SwitchRow(
                            label = "AI 超分",
                            checked = settings.aiUpscale,
                            enabled = !animeOn,
                            onToggle = { change(settings.copy(aiUpscale = !settings.aiUpscale)) },
                        )
                    }
                    item {
                        OptionRow(
                            label = "超分强度",
                            options = listOf("LIGHT" to "轻量", "MEDIUM" to "增强", "EXTREME" to "极限"),
                            selected = settings.upscaleLevel,
                            enabled = settings.aiUpscale && !animeOn,
                            onSelect = { change(settings.copy(upscaleLevel = it)) },
                            hint = "轻量 FSRCNNX 8 · 增强 FSRCNNX 16 · 极限 16 + 色度超分",
                        )
                    }
                    item {
                        OptionRow(
                            label = "去色带",
                            options = listOf("OFF" to "关", "WEAK" to "弱", "MEDIUM" to "中", "STRONG" to "强"),
                            selected = settings.deband,
                            enabled = true,
                            onSelect = { change(settings.copy(deband = it)) },
                        )
                    }
                    item {
                        OptionRow(
                            label = "锐度（CAS）",
                            options = listOf("0.3" to "0.3", "0.5" to "0.5", "0.8" to "0.8", "1.0" to "1.0"),
                            selected = settings.sharpness,
                            enabled = true,
                            onSelect = { change(settings.copy(sharpness = it)) },
                        )
                    }
                    item {
                        OptionRow(
                            label = "降噪",
                            options = listOf("OFF" to "关", "WEAK" to "弱", "MEDIUM" to "中", "STRONG" to "强"),
                            selected = settings.denoise,
                            enabled = !animeOn,
                            onSelect = { change(settings.copy(denoise = it)) },
                            hint = "直播最高用中；强只给噪点很重的老片",
                        )
                    }
                    item {
                        SwitchRow(
                            label = "S 形放大",
                            checked = settings.sigmoid,
                            onToggle = { change(settings.copy(sigmoid = !settings.sigmoid)) },
                        )
                    }
                    item {
                        OptionRow(
                            label = "Anime4K 模式",
                            options = listOf("OFF" to "关", "A" to "A", "B" to "B", "C" to "C"),
                            selected = settings.anime4k,
                            enabled = true,
                            onSelect = { change(settings.copy(anime4k = it)) },
                            hint = "A·老动画 B·720p C·干净高清；开自动关 AI 超分和降噪",
                        )
                    }
                } else {
                    item {
                        OptionRow(
                            label = "色彩预设",
                            options = PictureSettings.COLOR_PRESET_LABELS,
                            selected = settings.colorPreset,
                            enabled = true,
                            onSelect = { change(settings.copy(colorPreset = it)) },
                        )
                    }
                    item {
                        SwitchRow(
                            label = "运动补偿",
                            checked = settings.memc,
                            onToggle = { change(settings.copy(memc = !settings.memc)) },
                            hint = "插帧，只给 24/25fps 电影用；直播/球赛不开",
                        )
                    }
                    item {
                        Spacer(Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            HoldCompareButton(
                                comparing = comparing,
                                onHoldChange = onHoldCompare,
                                onToggle = onCompareToggle,
                                modifier = Modifier.weight(1f),
                            )
                            ResetButton(
                                onClick = onResetDefaults,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            // 画质诊断：读回 mpv 实际状态，定位着色器没挂上的原因；点“刷新诊断”重读。
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = "诊断", color = Color.White.copy(alpha = 0.75f), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier
                        .clickable { onRefreshDiagnostics() }
                        .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(text = "刷新诊断", color = Color.White, fontSize = 14.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = diagnostics.ifBlank { "暂无诊断信息" },
                color = Color.White.copy(alpha = 0.65f),
                fontSize = 12.sp,
            )
        }
    }
}

/** 标签栏：超分 / 色彩运动连在一起的分段控制器，左右切标签。 */
@Composable
private fun SegmentedTabs(selectedTab: Int, onTabChange: (Int) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.DirectionLeft -> {
                        onTabChange(if (selectedTab == 0) 1 else 0); true
                    }
                    Key.DirectionRight -> {
                        onTabChange(if (selectedTab == 0) 1 else 0); true
                    }
                    else -> false
                }
            }
            .dSlashFocus(focused)
            .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
            .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .padding(4.dp),
    ) {
        listOf("超分", "色彩运动").forEachIndexed { idx, label ->
            Box(
                Modifier
                    .weight(1f)
                    .clickable { onTabChange(idx) }
                    .background(
                        if (selectedTab == idx) IptvColors.Cyan.copy(alpha = 0.28f) else Color.Transparent,
                        RoundedCornerShape(10.dp),
                    )
                    .border(
                        if (selectedTab == idx) 1.5.dp else 0.dp,
                        if (selectedTab == idx) IptvColors.Cyan else Color.Transparent,
                        RoundedCornerShape(10.dp),
                    )
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (selectedTab == idx) Color(0xFFB8ECFF) else Color.White,
                    fontSize = 20.sp,
                    fontWeight = if (selectedTab == idx) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
}

/** 滑动开关（PremiumSwitch 风格）：圆角轨道 + 白色滑块，带滑动和变色动画。 */
@Composable
private fun PremiumSwitch(checked: Boolean) {
    val trackColor by animateColorAsState(
        if (checked) IptvColors.Cyan else Color.White.copy(alpha = 0.25f),
        animationSpec = tween(150), label = "track",
    )
    val thumbOffset by animateDpAsState(
        if (checked) 28.dp else 0.dp,
        animationSpec = tween(150), label = "thumb",
    )
    Box(
        Modifier
            .size(width = 64.dp, height = 36.dp)
            .background(trackColor, RoundedCornerShape(18.dp))
            .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(18.dp)),
    ) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .offset(x = thumbOffset)
                .padding(start = 4.dp)
                .size(28.dp)
                .background(Color.White, CircleShape),
        )
    }
}

/** 开关行：整行可聚焦；左右/OK 切换，触屏点整行切换。 */
@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onToggle: () -> Unit,
    hint: String? = null,
) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .focusable(enabled)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.DirectionLeft, Key.DirectionRight -> {
                        onToggle(); true
                    }
                    else -> false
                }
            }
            .clickable(enabled = enabled) { onToggle() }
            .dSlashFocus(focused)
            .padding(vertical = 8.dp)
            .alpha(if (enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = label, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            hint?.let {
                Text(text = it, color = IptvColors.Muted, fontSize = 14.sp)
            }
        }
        PremiumSwitch(checked)
    }
}

/** 选项行：整行一个焦点，左右循环改值；触屏直接点选项。选项超过 4 个自动换行。 */
@Composable
private fun OptionRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    hint: String? = null,
) {
    var focused by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .focusable(enabled)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val idx = options.indexOfFirst { it.first == selected }.takeIf { it >= 0 } ?: 0
                when (event.key) {
                    Key.DirectionLeft -> {
                        onSelect(options[(idx - 1 + options.size) % options.size].first); true
                    }
                    Key.DirectionRight -> {
                        onSelect(options[(idx + 1) % options.size].first); true
                    }
                    else -> false
                }
            }
            .dSlashFocus(focused)
            .padding(vertical = 8.dp)
            .alpha(if (enabled) 1f else 0.4f),
    ) {
        Text(text = label, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        options.chunked(4).forEach { rowOptions ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                rowOptions.forEach { (value, display) ->
                    val isSelected = value == selected
                    Box(
                        Modifier
                            .weight(1f)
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
                            .padding(vertical = 12.dp),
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
                // 每行不满 4 个时补占位，保持选项等宽。
                repeat(4 - rowOptions.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        hint?.let {
            Text(text = it, color = IptvColors.Muted, fontSize = 14.sp)
        }
    }
}

/**
 * 按住对比：手机按住看原片、松开回增强；遥控器 OK 点按切换。
 * 长按（>250ms）后松开不触发点按切换，避免一次长按变成两次状态变化。
 */
@Composable
private fun HoldCompareButton(
    comparing: Boolean,
    onHoldChange: (Boolean) -> Unit,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    var suppressTap by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Box(
        modifier
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        val start = System.currentTimeMillis()
                        onHoldChange(true)
                        tryAwaitRelease()
                        onHoldChange(false)
                        if (System.currentTimeMillis() - start > 250) {
                            suppressTap = true
                            scope.launch { delay(200); suppressTap = false }
                        }
                    },
                )
            }
            .clickable { if (!suppressTap) onToggle() }
            .dSlashFocus(focused)
            .background(
                if (comparing) IptvColors.Cyan.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.10f),
                RoundedCornerShape(12.dp),
            )
            .border(
                if (comparing) 1.5.dp else 0.dp,
                if (comparing) IptvColors.Cyan else Color.Transparent,
                RoundedCornerShape(12.dp),
            )
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (comparing) "正在看原片" else "按住对比",
            color = if (comparing) Color(0xFFB8ECFF) else Color.White,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** 恢复默认：全部画质设置回到默认值。 */
@Composable
private fun ResetButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .dSlashFocus(focused)
            .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = "恢复默认", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
    }
}
