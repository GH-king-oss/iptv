package com.iptv.tv.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.delay
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.tv.material3.Text
import com.iptv.tv.data.Channel
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.MenuScrim
import com.iptv.tv.theme.cardEnter
import com.iptv.tv.theme.dSlashFocus
import com.iptv.tv.theme.menuEnter
import com.iptv.tv.theme.sheerPanel

/**
 * 主菜单（dashboard）：左侧分类 + 频道列表，视频在后面继续播。
 * - 我的收藏置顶（有收藏时第一组就是它）
 * - 频道之间不要横线隔离；每行带当前节目 + 进度条
 * - 选中框是 D 斜杠焦点（白边上下 + 细青边左右），不是白色块
 * - 字体全白；菜单与分组切换都有入场动态特效
 * - 长按 OK：收藏 / 取消收藏；按右键：打开完整节目单
 * - 时钟只在菜单打开时显示
 */
@Composable
fun HomeScreen(vm: IptvViewModel) {
    val groups by vm.groups.collectAsState()
    val selectedGroup by vm.selectedGroup.collectAsState()
    val current by vm.current.collectAsState()
    val favorites by vm.favorites.collectAsState()
    // 1.2-test 时钟隔离：本屏不再 collect nowMillis（时钟在 MenuClock
    // 叶子、当前节目走按分钟预计算），每秒一跳不重组菜单整树。
    val nowProgrammes by vm.nowProgrammes.collectAsState()
    val groupChannels by vm.groupChannels.collectAsState()
    val showChannelNumbers by vm.showChannelNumbers.collectAsState()
    val showLogo by vm.showLogo.collectAsState()
    val maskStrength by vm.maskStrength.collectAsState()
    val focusHighlightAlpha by vm.focusHighlightAlpha.collectAsState()
    val unfocusedHighlightScale by vm.unfocusedHighlightScale.collectAsState()

    // 分组预计算查 map（频道表/收藏变化时 ViewModel 已算好）。
    val channels = groupChannels[selectedGroup].orEmpty()
    // 状态下标导航（2026-12-08）：焦点列 + 各自下标全在 ViewModel 里，按键由 Activity
    // 按下标直接办，不再靠 Compose 焦点。打开菜单就滚到指到的台。
    val menuColumn by vm.menuColumn.collectAsState()
    val menuChannelIndex by vm.menuChannelIndex.collectAsState()
    val menuCategoryIndex by vm.menuCategoryIndex.collectAsState()

    // 频道列表状态：菜单打开时滚到当前台，让当前台那一行露出来、拿到焦点。
    // 不滚的话当前台在下面没画出来，没人拿焦点，上下左右全没反应。
    val channelListState = rememberLazyListState()
    val categoryListState = rememberLazyListState()
    LaunchedEffect(selectedGroup, current?.id) {
        if (channels.isEmpty()) return@LaunchedEffect
        val idx = channels.indexOfFirst { it.id == current?.id }.coerceAtLeast(0).coerceIn(0, channels.size - 1)
        channelListState.scrollToItem(idx)
    }
    // 指到的行平滑跟随（1.2-test）：animateScrollToItem 动画滚动，
    // 遥控连按时新目标取消旧动画直接跟上，不再一格一跳的硬滚；
    // 打开菜单的初始定位仍用上面的 scrollToItem 瞬时落位。
    // 顺带只预取可见+相邻台标（限并发 4、去重），滚到哪备到哪。
    var firstChannelFollow by remember { mutableStateOf(true) }
    LaunchedEffect(menuChannelIndex) {
        if (channels.isEmpty()) return@LaunchedEffect
        // 滚动中暂停台标预取：停稳 500ms 才备（连按时本 effect 被取消重启）
        val target = menuChannelIndex.coerceIn(0, channels.size - 1)
        if (firstChannelFollow) {
            // 菜单刚打开：瞬时落位到当前台，不从列表头动画滚过去。
            firstChannelFollow = false
            channelListState.scrollToItem(target)
        } else {
            // 动画途中频道表被源更新换短时目标下标可能越界：
            // 吞掉这次滚动异常（取消异常照常抛），绝不闪退。
            try {
                channelListState.scrollToItem(target)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 列表已变，下一次按键跟随会重新定位。
            }
        }
    }
    LaunchedEffect(menuChannelIndex) {
        delay(500)
        if (channels.isNotEmpty()) vm.prefetchLogosAround(channels, menuChannelIndex)
    }
    // 分组列：只在选中的分组看不见时才滚，而且只滚到刚好露出来。
    // 之前 scrollToItem 是把选中的行直接顶到最上面，选央视频道就把上面的
    // 我的收藏、湖南频道、卫视全顶出去了。频道大窗口那列顶到最上面是实用的，
    // 分组这列不用顶，平时上面的分组还留着。
    LaunchedEffect(menuCategoryIndex) {
        if (groups.isEmpty()) return@LaunchedEffect
        val safeIndex = menuCategoryIndex.coerceIn(0, groups.size - 1)
        val visible = categoryListState.layoutInfo.visibleItemsInfo
        if (visible.isEmpty()) {
            categoryListState.scrollToItem(safeIndex)
            return@LaunchedEffect
        }
        val first = visible.first().index
        val last = visible.last().index
        // 平滑跟随（1.2-test）：目标位置与原来完全一致，只把硬滚换动画滚。
        // 同频道列：动画途中分组表变短时下标越界只吞滚动、不闪退。
        try {
            if (safeIndex < first) {
                // 选中的分组在上面看不见了，滚到它刚好露出来（顶到最上面）。
                categoryListState.scrollToItem(safeIndex)
            } else if (safeIndex > last) {
                // 选中的分组在下面看不见了，只滚到它刚好露出来（放到最下面），上面的分组还留着。
                categoryListState.scrollToItem((safeIndex - visible.size + 1).coerceAtLeast(0))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // 列表已变，下一次按键跟随会重新定位。
        }
        // 在视野里就不动，上面的分组留着。
    }

    // 切分组时，顺手把前 12 个台的节目单取回来（有缓存就不重复请求）
    LaunchedEffect(selectedGroup) {
        channels.take(12).forEach { vm.loadEpgFor(it, vm.epgDate.value) }
    }

    Box(Modifier.fillMaxSize()) {
        MenuScrim(alpha = maskStrength / 100f)
        // 时钟叶子：只在菜单打开时显示，每秒只重组这一行。
        MenuClock(
            vm = vm,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(40.dp),
            dateFontSize = 28.sp,
            clockFontSize = 40.sp,
        )

        AnimatedVisibility(visible = true, enter = menuEnter) {
            Row(
                Modifier
                    .fillMaxHeight()
                    .padding(top = 90.dp, bottom = 60.dp, start = 48.dp)
            ) {
                // ---- 左侧分类（开始的宽度）----
                Column(Modifier.width(230.dp)) {
                    LazyColumn(
                        state = categoryListState,
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // key 带下标：源里真有分组叫「我的收藏」时会和置顶的收藏组重名，
                        // 只用组名作 key 会重复 key 崩溃；带上下标保证唯一，显示不变。
                        items(groups.size, key = { "${it}_${groups[it]}" }) { index ->
                            val group = groups[index]
                            CategoryRow(
                                name = group,
                                selected = group == selectedGroup,
                                // 状态下标高亮：焦点在分类列、且下标指到这一行才画 D 斜杠框。
                                highlighted = menuColumn == IptvViewModel.MenuColumn.CATEGORY && index == menuCategoryIndex,
                                count = groupChannels[group]?.size ?: 0,
                                showChannelNumbers = showChannelNumbers,
                                focusAlpha = focusHighlightAlpha,
                                unfocusedScale = unfocusedHighlightScale,
                                onSelect = { vm.selectGroup(group) },
                            )
                        }
                    }
                }

                Spacer(Modifier.width(24.dp))

                // ---- 频道列表 ----
                AnimatedVisibility(visible = true, enter = cardEnter) {
                    Column(
                        Modifier
                            .width(430.dp)
                            .fillMaxHeight()
                            .sheerPanel(22)
                            .padding(vertical = 12.dp, horizontal = 8.dp)
                    ) {
                        LazyColumn(
                            state = channelListState,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(channels.size, key = { channels[it].id }) { index ->
                                val channel = channels[index]
                                ChannelRow(
                                    channel = channel,
                                    logo = vm.logoFor(channel),
                                    isCurrent = channel.id == current?.id,
                                    isFavorite = channel.id in favorites,
                                    // 状态下标高亮：焦点在频道列、且下标指到这一行才画 D 斜杠框。
                                    highlighted = menuColumn == IptvViewModel.MenuColumn.CHANNEL && index == menuChannelIndex,
                                    showLogo = showLogo,
                                    focusAlpha = focusHighlightAlpha,
                                    unfocusedScale = unfocusedHighlightScale,
                                    nowTitle = nowProgrammes[channel.id]?.title,
                                    progress = nowProgrammes[channel.id]?.progress ?: 0f,
                                    onSelect = {
                                        vm.switchChannel(channel)
                                        vm.closeMenu()
                                    },
                                    // 按下即连：手指按到频道上就开始加载，松手进播放页时数据已经在路上。
                                    // 只开始加载、不关菜单；松手确认时 onSelect 再关菜单。
                                    // 滚动时按下去也会触发一次加载（菜单不关），只浪费一次后台加载，不会乱切台。
                                    onPressChannel = { vm.switchChannel(channel) },
                                    onToggleFavorite = { vm.toggleFavorite(channel) },
                                    onOpenProgramme = { vm.openProgramme(channel) },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 底部按键提示
        Row(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = 48.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            HintText("↑↓ 选台")
            HintText("OK 播放")
            HintText("长按 OK 收藏")
            HintText("→ 节目单")
            HintText("返回键 退出")
        }
    }
}

@Composable
private fun HintText(text: String) {
    Text(text = text, color = IptvColors.Dim, fontSize = 15.sp)
}

// 主菜单高亮滑动条 → 透明度（2026-12-10）。聚焦 alpha 就是滑动条的值（0–30%），
// 底色 + 高亮同步用它；没聚焦行按倍率（×10：5–30，即 0.5×–3.0×）乘基准值。
private fun focusAlpha(alpha: Int): Float = (alpha / 100f).coerceIn(0f, 0.30f)
private fun curGroupAlpha(scale10: Int): Float = (0.20f * (scale10 / 10f)).coerceIn(0f, 1f)
private fun otherGroupAlpha(scale10: Int): Float = (0.07f * (scale10 / 10f)).coerceIn(0f, 1f)
private fun curChannelAlpha(scale10: Int): Float = (0.16f * (scale10 / 10f)).coerceIn(0f, 1f)

@Composable
private fun CategoryRow(
    name: String,
    selected: Boolean,
    highlighted: Boolean,
    count: Int,
    showChannelNumbers: Boolean,
    focusAlpha: Int,
    unfocusedScale: Int,
    onSelect: () -> Unit,
) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，D 斜杠框按下标画；
    // 点按（触摸）照常用，遥控上下左右/OK 由 Activity 按下标办。
    Box(
        Modifier
            .fillMaxWidth()
            .clickable { onSelect() }
            .dSlashFocus(highlighted, focusAlpha(focusAlpha))
            .background(
                // 选中（焦点）时底色 + 高亮同步按滑动条加，默认白 8%+8% 总约 15%，和电视台一样，协调；
                // 不选中时照常：当前分组、别的分组按没聚焦倍率。
                if (highlighted) Color.White.copy(alpha = focusAlpha(focusAlpha))
                else if (selected) Color.White.copy(alpha = curGroupAlpha(unfocusedScale))
                else Color.White.copy(alpha = otherGroupAlpha(unfocusedScale)),
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 18.dp, vertical = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (name == "我的收藏") "❤️ $name" else name,
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (showChannelNumbers) Text(text = "$count", color = IptvColors.Muted, fontSize = 18.sp)
        }
    }
}

@Composable
private fun ChannelRow(
    channel: Channel,
    logo: String?,
    isCurrent: Boolean,
    isFavorite: Boolean,
    highlighted: Boolean,
    showLogo: Boolean,
    focusAlpha: Int,
    unfocusedScale: Int,
    nowTitle: String?,
    progress: Float,
    onSelect: () -> Unit,
    onPressChannel: (Channel) -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenProgramme: () -> Unit,
) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，D 斜杠框按下标画；
    // 遥控上下左右/OK/长按收藏由 Activity 按下标办。点按（触摸）照常用。
    // 按下即连：用 clickable 自带的 InteractionSource 拿按下事件，和点击、遥控 OK 共用一套，
    // 不会和 clickable 抢手势；按下就开始加载，松手时 onSelect 只关菜单（重复加载会被拦下）。
    val interactionSource = remember { MutableInteractionSource() }
    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { interaction ->
            if (interaction is PressInteraction.Press) {
                onPressChannel(channel)
            }
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            // 触屏长按收藏：combinedClickable 的 onLongClick，手指长按就触发。
            // 遥控长按 OK 由 Activity 的 dispatchKeyEvent 按下标办，不走这里。
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onLongClick = { onToggleFavorite() },
                onClick = { onSelect() },
            )
            .dSlashFocus(highlighted, focusAlpha(focusAlpha))
            .background(
                // 选中（焦点）时底色 + 高亮同步按滑动条加，默认白 8%+8% 总约 15%，和分组一样，协调；
                // 不选中时照常：正在播的台按没聚焦倍率，别的台透明。
                if (highlighted) Color.White.copy(alpha = focusAlpha(focusAlpha))
                else if (isCurrent) Color.White.copy(alpha = curChannelAlpha(unfocusedScale)) else Color.Transparent,
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        // 台标最左边，右边是台名 + 节目 + 进度条，齐平排列；台标上下居中。
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showLogo) {
                ChannelLogo(logo, channel.name)
                Spacer(Modifier.width(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = (if (isFavorite) "❤️ " else "") + channel.name,
                        color = Color.White,
                        fontSize = 30.sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (channel.urls.size > 1) {
                        Text(text = "${channel.urls.size} 线路", color = IptvColors.Dim, fontSize = 16.sp)
                    }
                }
                if (nowTitle != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = nowTitle,
                        color = IptvColors.Muted,
                        fontSize = 22.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    ProgrammeProgress(progress, Modifier.fillMaxWidth())
                }
            }
        }
    }
}
