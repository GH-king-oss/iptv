package com.iptv.tv.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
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
    vm: IptvViewModel,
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
    // 状态下标导航（2026-12-08）：tab 和行下标全在 ViewModel 里，遥控由 Activity 按下标办。
    val tab by vm.pictureTab.collectAsState()
    val rowIndex by vm.pictureRowIndex.collectAsState()
    val resetFlash by vm.resetFlash.collectAsState()
    fun hl(i: Int) = rowIndex == i
    // Anime4K 开自动关 AI 超分和降噪（Restore 自带降噪）；关了不自动恢复。
    // 反过来手动开 AI 超分也自动关 Anime4K（2026-12-15 审计修复：
    // 触控行在 Anime4K 开时置灰，但遥控行没拦，能把两个同时开着，
    // 面板都显示开、引擎只挂 Anime4K，看着像 AI 超分没生效）。
    val animeOn = settings.anime4k != "OFF"
    fun change(s: PictureSettings) {
        when {
            s.anime4k != "OFF" && s.anime4k != settings.anime4k ->
                onSettingChange(s.copy(aiUpscale = false, denoise = "OFF"))
            s.aiUpscale && !settings.aiUpscale && s.anime4k != "OFF" ->
                onSettingChange(s.copy(anime4k = "OFF"))
            else -> onSettingChange(s)
        }
    }
    // 每行的动作（左右改值 / OK 执行）注册到 ViewModel，Activity 按下标调。
    // tab0 超分 8 行（含 S 形强度、Anime4K 模型大小），tab1 色彩运动 4 行（按住对比、恢复默认各算一行）。
    val debandParts = PictureSettings.parseDebandParams(settings.debandParams)
    val actualThreshold = debandParts?.getOrNull(1)
    val debandOptions = listOf("OFF" to "关", "WEAK" to "40", "MEDIUM" to "48", "STRONG" to "64").map { (key, stdLabel) ->
        val display = if (key != "OFF" && key == settings.deband && actualThreshold != null) {
            val stdTh = PictureSettings.DEBAND_PARAMS[key]?.getOrNull(1)
            if (stdTh != null && actualThreshold != stdTh) actualThreshold.toString() else stdLabel
        } else stdLabel
        key to display
    }
    // 锐度选项含 "0"（关）：存量是 0 就勾「关」那片（"0"/"0.0" 都算关，
    // 不靠 closest 的就近匹配，避免 0 被就近勾到 0.5 上）；其余值照旧勾最接近的。
    val closest = if (settings.sharpness.toFloatOrNull() == 0f && "0" in PictureSettings.SHARPNESS_OPTIONS) {
        "0"
    } else {
        PictureSettings.closestSharpnessOption(settings.sharpness)
    }
    val sharpOptions = PictureSettings.SHARPNESS_OPTIONS.map { opt ->
        // "0" 显示「关」，其余显示数值本身；分组值（0.85 等）勾最接近的选项、
        // 显示真实数，和以前一样。存量恰为 0 时「关」片就显示「关」，不显示 "0"。
        val display = when {
            opt == "0" && !(opt == closest && (settings.sharpness.toFloatOrNull() ?: 0f) > 0f) -> "关"
            opt == closest && settings.sharpness != opt -> settings.sharpness
            else -> opt
        }
        opt to display
    }
    fun cycleOption(options: List<Pair<String, String>>, current: String, delta: Int, onSelect: (String) -> Unit) {
        val idx = options.indexOfFirst { it.first == current }.takeIf { it >= 0 } ?: 0
        onSelect(options[(idx + delta + options.size) % options.size].first)
    }
    fun selectUpscaleLevel(level: String) {
        val preset = PictureSettings.UPSCALE_GROUP_PRESETS[level]
        if (preset != null) {
            val (debandP, sharp) = preset
            change(
                settings.copy(
                    upscaleLevel = level,
                    deband = PictureSettings.matchDebandKey(debandP[1]),
                    debandParams = debandP.joinToString("/"),
                    sharpness = sharp,
                )
            )
        } else {
            change(settings.copy(upscaleLevel = level))
        }
    }
    fun selectDeband(key: String) {
        if (key == "OFF") {
            change(settings.copy(deband = "OFF"))
        } else {
            val p = PictureSettings.DEBAND_PARAMS[key]!!
            change(settings.copy(deband = key, debandParams = p.joinToString("/")))
        }
    }
    SideEffect {
        if (tab == 0) {
            vm.setPictureRows(
                listOf(
                    IptvViewModel.PanelRowAction(
                        onActivate = { change(settings.copy(aiUpscale = !settings.aiUpscale)) },
                    ),
                    IptvViewModel.PanelRowAction(
                        onActivate = {
                            cycleOption(
                                listOf("LIGHT" to "真人", "MEDIUM" to "动漫", "EXTREME" to "怀旧"),
                                settings.upscaleLevel, 1, ::selectUpscaleLevel,
                            )
                        },
                        onCycle = {
                            cycleOption(
                                listOf("LIGHT" to "真人", "MEDIUM" to "动漫", "EXTREME" to "怀旧"),
                                settings.upscaleLevel, it, ::selectUpscaleLevel,
                            )
                        },
                    ),
                    IptvViewModel.PanelRowAction(
                        onActivate = { cycleOption(debandOptions, settings.deband, 1, ::selectDeband) },
                        onCycle = { cycleOption(debandOptions, settings.deband, it, ::selectDeband) },
                    ),
                    IptvViewModel.PanelRowAction(
                        onActivate = { cycleOption(sharpOptions, closest, 1) { change(settings.copy(sharpness = it)) } },
                        onCycle = { cycleOption(sharpOptions, closest, it) { change(settings.copy(sharpness = it)) } },
                    ),
                    IptvViewModel.PanelRowAction(
                        onActivate = { change(settings.copy(sigmoid = !settings.sigmoid)) },
                    ),
                    // S 形强度弱/中/强（2026-12-15 用户加）：中=原有效果。
                    IptvViewModel.PanelRowAction(
                        onActivate = {
                            cycleOption(
                                listOf("WEAK" to "弱", "MEDIUM" to "中", "STRONG" to "强"),
                                settings.sigmoidLevel, 1,
                            ) { change(settings.copy(sigmoidLevel = it)) }
                        },
                        onCycle = {
                            cycleOption(
                                listOf("WEAK" to "弱", "MEDIUM" to "中", "STRONG" to "强"),
                                settings.sigmoidLevel, it,
                            ) { change(settings.copy(sigmoidLevel = it)) }
                        },
                    ),
                    IptvViewModel.PanelRowAction(
                        onActivate = {
                            cycleOption(
                                listOf("OFF" to "关", "A" to "A", "B" to "B", "C" to "C"),
                                settings.anime4k, 1,
                            ) { change(settings.copy(anime4k = it)) }
                        },
                        onCycle = {
                            cycleOption(
                                listOf("OFF" to "关", "A" to "A", "B" to "B", "C" to "C"),
                                settings.anime4k, it,
                            ) { change(settings.copy(anime4k = it)) }
                        },
                    ),
                    // Anime4K 模型大小 M/L/VL（2026-12-15 用户加）：与 A/B/C
                    // 模式正交，同链换 CNN 大小；每大一档计算量翻倍。
                    IptvViewModel.PanelRowAction(
                        onActivate = {
                            cycleOption(
                                listOf("M" to "M", "L" to "L", "VL" to "VL"),
                                settings.anime4kModel, 1,
                            ) { change(settings.copy(anime4kModel = it)) }
                        },
                        onCycle = {
                            cycleOption(
                                listOf("M" to "M", "L" to "L", "VL" to "VL"),
                                settings.anime4kModel, it,
                            ) { change(settings.copy(anime4kModel = it)) }
                        },
                    ),
                )
            )
        } else {
            vm.setPictureRows(
                listOf(
                    IptvViewModel.PanelRowAction(
                        onActivate = {
                            cycleOption(PictureSettings.COLOR_PRESET_LABELS, settings.colorPreset, 1) {
                                change(settings.copy(colorPreset = it))
                            }
                        },
                        onCycle = {
                            cycleOption(PictureSettings.COLOR_PRESET_LABELS, settings.colorPreset, it) {
                                change(settings.copy(colorPreset = it))
                            }
                        },
                    ),
                    IptvViewModel.PanelRowAction(
                        onActivate = { change(settings.copy(memc = !settings.memc)) },
                    ),
                    IptvViewModel.PanelRowAction(onActivate = { onCompareToggle() }),
                    IptvViewModel.PanelRowAction(onActivate = { onResetDefaults() }),
                )
            )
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
                        .clickable { onClose() }
                        .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "✕ 关闭", color = Color.White, fontSize = 17.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            // 标签栏：连在一起的分段控制器，左右切标签。焦点在标签栏（行下标 -1）时高亮。
            SegmentedTabs(tab, highlighted = rowIndex == -1) { vm.setPictureTab(it) }
            Spacer(Modifier.height(8.dp))
            // 跟随焦点滚动（设置页 e95622d 同款）：遥控上下换行时列表滚到指到的行。
            // 行号 -1 是标签栏焦点，不滚；按当前 tab 的行数夹一下，防切标签瞬间越界。
            // tab0 超分 8 行，tab1 色彩运动 4 行。
            val listState = rememberLazyListState()
            LaunchedEffect(rowIndex, tab) {
                if (rowIndex >= 0) {
                    val rowCount = if (tab == 0) 8 else 4
                    listState.scrollToItem(rowIndex.coerceIn(0, rowCount - 1))
                }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState) {
                if (tab == 0) {
                    item {
                        SwitchRow(
                            label = "AI 超分",
                            checked = settings.aiUpscale,
                            enabled = !animeOn,
                            highlighted = hl(0),
                            onToggle = { change(settings.copy(aiUpscale = !settings.aiUpscale)) },
                        )
                    }
                    item {
                        // 超分类别（2026-12-08 #222）：轻量→真人、增强→动漫、极限→怀旧；
                        // 选分组自动用它自带的去色带 + 锐度（可手动改，重选恢复默认）。
                        OptionRow(
                            label = "超分类别",
                            options = listOf("LIGHT" to "真人", "MEDIUM" to "动漫", "EXTREME" to "怀旧"),
                            selected = settings.upscaleLevel,
                            enabled = settings.aiUpscale && !animeOn,
                            highlighted = hl(1),
                            onSelect = { level -> selectUpscaleLevel(level) },
                        )
                    }
                    item {
                        // 去色带：选项只显示数字（关/40/48/64），弱/中/强三个字不出现在面板上；
                        // 勾中的是按 threshold 匹配的档位，显示的是实际生效的 threshold
                        //（分组值 52/45/58 勾中/强，显示 52/45/58）。
                        OptionRow(
                            label = "去色带",
                            options = debandOptions,
                            selected = settings.deband,
                            enabled = true,
                            highlighted = hl(2),
                            onSelect = { key -> selectDeband(key) },
                        )
                    }
                    item {
                        Text(
                            text = "40｜高码细节 48｜平衡日常 64｜低码噪多",
                            color = IptvColors.Muted,
                            fontSize = 14.sp,
                        )
                    }
                    item {
                        // 锐度：关/0.5/0.8/1.0，数值就是 CAS Sharpness，不再暗地换算；
                        // 分组值勾最接近的选项、显示真实数（0.85 勾 0.8、显示 0.85）。
                        OptionRow(
                            label = "锐度",
                            options = sharpOptions,
                            selected = closest,
                            enabled = true,
                            highlighted = hl(3),
                            onSelect = { change(settings.copy(sharpness = it)) },
                        )
                    }
                    // 降噪整行隐藏（2026-12-08 #222，用户要求）：降噪字段和引擎逻辑都保留，
                    // 以后想显示再把下面这行加回来。
                    item {
                        SwitchRow(
                            label = "S 形放大",
                            checked = settings.sigmoid,
                            highlighted = hl(4),
                            onToggle = { change(settings.copy(sigmoid = !settings.sigmoid)) },
                        )
                    }
                    item {
                        // 强度常显好找，S 形关时置灰（与超分类别同款）。
                        OptionRow(
                            label = "S 形强度",
                            options = listOf("WEAK" to "弱", "MEDIUM" to "中", "STRONG" to "强"),
                            selected = settings.sigmoidLevel,
                            enabled = settings.sigmoid,
                            highlighted = hl(5),
                            onSelect = { change(settings.copy(sigmoidLevel = it)) },
                        )
                    }
                    item {
                        OptionRow(
                            label = "Anime4K 模式",
                            options = listOf("OFF" to "关", "A" to "A", "B" to "B", "C" to "C"),
                            selected = settings.anime4k,
                            enabled = true,
                            highlighted = hl(6),
                            onSelect = { change(settings.copy(anime4k = it)) },
                            hint = "A·老动画 B·720p C·干净高清；开自动关 AI 超分和降噪",
                        )
                    }
                    item {
                        // 模型大小：常显好找，Anime4K 关时置灰（与超分类别同款）。
                        OptionRow(
                            label = "Anime4K 模型",
                            options = listOf("M" to "M", "L" to "L", "VL" to "VL"),
                            selected = settings.anime4kModel,
                            enabled = animeOn,
                            highlighted = hl(7),
                            onSelect = { change(settings.copy(anime4kModel = it)) },
                            hint = "M 标准 L 大 VL 超大；越大细节越强、越吃 GPU，电视慎开 VL",
                        )
                    }
                } else {
                    item {
                        OptionRow(
                            label = "色彩预设",
                            options = PictureSettings.COLOR_PRESET_LABELS,
                            selected = settings.colorPreset,
                            enabled = true,
                            highlighted = hl(0),
                            onSelect = { change(settings.copy(colorPreset = it)) },
                        )
                    }
                    item {
                        SwitchRow(
                            label = "运动补偿",
                            checked = settings.memc,
                            highlighted = hl(1),
                            onToggle = { change(settings.copy(memc = !settings.memc)) },
                            hint = "插帧，只给 24/25fps 电影用；直播/球赛不开",
                        )
                    }
                    item {
                        Spacer(Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            HoldCompareButton(
                                comparing = comparing,
                                highlighted = hl(2),
                                onHoldChange = onHoldCompare,
                                onToggle = onCompareToggle,
                                modifier = Modifier.weight(1f),
                            )
                            ResetButton(
                                highlighted = hl(3),
                                flashing = resetFlash,
                                onClick = onResetDefaults,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            // 诊断区（2026-12-15）：diagnostics 参数以前传进来却从没渲染，
            // 用户找不到诊断、没法核对滤镜挂没挂上。面板底部小字等宽显示
            // mpv 实际读回（glsl 文件名/CAS文件/去色带/S型/分辨率/日志尾巴），
            // 不可聚焦、不占遥控行（行数不变），内容长时触屏可滚。
            // 打开面板和每次改设置后延迟刷新一次读回（应用在 mpv-io 异步跑，
            // 等链写完再读；同值应用会被签名短路，不重挂链）。
            LaunchedEffect(settings) {
                delay(600)
                onRefreshDiagnostics()
            }
            Spacer(Modifier.height(10.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "诊断（mpv 实际读回）",
                    color = IptvColors.Muted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = diagnostics.ifBlank { "正在读取画质诊断…" },
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 168.dp)
                        .verticalScroll(rememberScrollState()),
                )
            }
        }
    }
}

/** 标签栏：超分 / 色彩运动连在一起的分段控制器，左右切标签。 */
@Composable
private fun SegmentedTabs(selectedTab: Int, highlighted: Boolean, onTabChange: (Int) -> Unit) {
    // 状态下标高亮（2026-12-08）：焦点在标签栏（行下标 -1）时画 D 斜杠框；点按照常用。
    Row(
        Modifier
            .fillMaxWidth()
            .dSlashFocus(highlighted)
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

/** 滑动开关（PremiumSwitch 风格）：圆角轨道 + 白色滑块，带滑动和变色动画。
 * 音效面板共用这一个开关（internal，不再各写一份）。 */
@Composable
internal fun PremiumSwitch(checked: Boolean) {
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
    highlighted: Boolean = false,
    onToggle: () -> Unit,
    hint: String? = null,
) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，按下标画；遥控由 Activity 按下标办。
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onToggle() }
            .dSlashFocus(highlighted)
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
    highlighted: Boolean = false,
    onSelect: (String) -> Unit,
    hint: String? = null,
) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，按下标画；遥控由 Activity 按下标办。
    Column(
        Modifier
            .fillMaxWidth()
            .dSlashFocus(highlighted)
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
    highlighted: Boolean = false,
    onHoldChange: (Boolean) -> Unit,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var suppressTap by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Box(
        modifier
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
            .dSlashFocus(highlighted)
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

/** 恢复默认：全部画质设置回到默认值。
 *  按下反馈：触摸按住时青色高亮、松开恢复原样（interactionSource 按下态）；
 *  遥控 OK 不走 clickable，靠 ViewModel 的 flashing 闪一下（约 400ms 后熄）。 */
@Composable
private fun ResetButton(
    highlighted: Boolean = false,
    flashing: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val active = pressed || flashing
    Box(
        modifier
            .clickable(interactionSource = interactionSource, indication = null) { onClick() }
            .dSlashFocus(highlighted)
            .background(
                if (active) IptvColors.Cyan.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.10f),
                RoundedCornerShape(12.dp),
            )
            .border(
                1.dp,
                if (active) IptvColors.Cyan else Color.Transparent,
                RoundedCornerShape(12.dp),
            )
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = "恢复默认", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
    }
}
