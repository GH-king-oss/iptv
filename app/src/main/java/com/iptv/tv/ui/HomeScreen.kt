package com.iptv.tv.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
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
import kotlinx.coroutines.delay
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collect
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
import com.iptv.tv.util.fmtClock
import com.iptv.tv.util.fmtDateLabel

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
    val nowMillis by vm.nowMillis.collectAsState()
    val epgMap by vm.epg.collectAsState()
    val allChannels by vm.channels.collectAsState()
    val showChannelNumbers by vm.showChannelNumbers.collectAsState()
    val showLogo by vm.showLogo.collectAsState()
    val maskStrength by vm.maskStrength.collectAsState()

    val channels = remember(selectedGroup, allChannels, favorites) {
        vm.channelsInGroup(selectedGroup)
    }

    // 频道列表状态：菜单打开时滚到当前台，让当前台那一行露出来、拿到焦点。
    // 不滚的话当前台在下面没画出来，没人拿焦点，上下左右全没反应。
    val channelListState = rememberLazyListState()
    LaunchedEffect(selectedGroup, current?.id) {
        val idx = channels.indexOfFirst { it.id == current?.id }.coerceAtLeast(0)
        channelListState.scrollToItem(idx)
    }

    // 切分组时，顺手把前 12 个台的节目单取回来（有缓存就不重复请求）
    LaunchedEffect(selectedGroup) {
        channels.take(12).forEach { vm.loadEpgFor(it, vm.epgDate.value) }
    }

    Box(Modifier.fillMaxSize()) {
        MenuScrim(alpha = maskStrength / 100f)
        // 时钟：只在菜单打开时显示
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = fmtDateLabel(nowMillis), color = IptvColors.Muted, fontSize = 28.sp)
            Spacer(Modifier.width(12.dp))
            Text(text = fmtClock(nowMillis), color = Color.White, fontSize = 40.sp)
        }

        AnimatedVisibility(visible = true, enter = menuEnter) {
            Row(
                Modifier
                    .fillMaxHeight()
                    .padding(top = 90.dp, bottom = 60.dp, start = 48.dp)
            ) {
                // ---- 左侧分类（开始的宽度）----
                Column(Modifier.width(230.dp)) {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(groups, key = { it }) { group ->
                            CategoryRow(
                                name = group,
                                selected = group == selectedGroup,
                                count = if (group == "我的收藏") favorites.size
                                else vm.channelsInGroup(group).size,
                                showChannelNumbers = showChannelNumbers,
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
                            items(channels, key = { it.id }) { channel ->
                                ChannelRow(
                                    channel = channel,
                                    logo = vm.logoFor(channel),
                                    isCurrent = channel.id == current?.id,
                                    isFavorite = channel.id in favorites,
                                    showLogo = showLogo,
                                    nowTitle = epgMap[channel.id]
                                        ?.firstOrNull { nowMillis in it.startMillis until it.endMillis }
                                        ?.title,
                                    progress = epgMap[channel.id]
                                        ?.firstOrNull { nowMillis in it.startMillis until it.endMillis }
                                        ?.progressAt(nowMillis) ?: 0f,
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
            HintText("菜单键 退出")
        }
    }
}

@Composable
private fun HintText(text: String) {
    Text(text = text, color = IptvColors.Dim, fontSize = 15.sp)
}

@Composable
private fun CategoryRow(
    name: String,
    selected: Boolean,
    count: Int,
    showChannelNumbers: Boolean,
    onSelect: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val isActive = selected || focused
    Box(
        Modifier
            .fillMaxWidth()
            .focusable()
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onSelect()
            }
            .clickable { onSelect() }
            .dSlashFocus(focused)
            .background(
                if (selected) Color.White.copy(alpha = 0.20f)
                else Color.White.copy(alpha = 0.07f),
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
    showLogo: Boolean,
    nowTitle: String?,
    progress: Float,
    onSelect: () -> Unit,
    onPressChannel: (Channel) -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenProgramme: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var downAt by remember { mutableStateOf(0L) }
    val focusRequester = remember { FocusRequester() }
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
    LaunchedEffect(isCurrent) {
        if (isCurrent) {
            // 重试拿焦点：列表滚动和行布局有先后，单次请求常因行还没画好而失败。
            // 每 100ms 试一次，最多 1 秒，拿到就停；拿不到菜单里键全没反应。
            repeat(10) {
                delay(100)
                if (focusRequester.requestFocus()) return@LaunchedEffect
            }
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .focusable()
            .focusRequester(focusRequester)
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { event ->
                when {
                    event.key == Key.DirectionCenter && event.type == KeyEventType.KeyDown -> {
                        downAt = System.currentTimeMillis()
                        false
                    }
                    event.key == Key.DirectionCenter && event.type == KeyEventType.KeyUp -> {
                        // 只有这行自己见过按下（downAt != 0）才算长按。
                        // OK 开菜单那一下，按下被 Activity 截走了，这行没见过，抬起时 downAt 还是 0，
                        // 不加这层判断会误当成长按把当前台收藏了。
                        val held = downAt != 0L && System.currentTimeMillis() - downAt > 600
                        downAt = 0L
                        if (held) {
                            onToggleFavorite()
                            true
                        } else {
                            false // 短按：交给点击处理（播放）
                        }
                    }
                    event.key == Key.DirectionRight && event.type == KeyEventType.KeyDown -> {
                        onOpenProgramme()
                        true
                    }
                    else -> false
                }
            }
            // 触屏长按收藏：combinedClickable 的 onLongClick，手指长按就触发（以前只有遥控长按 OK 才行）。
            // 遥控长按 OK 仍走上面 onPreviewKeyEvent，返回 true 消费掉，不会和这里重复触发。
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onLongClick = { onToggleFavorite() },
                onClick = { onSelect() },
            )
            .dSlashFocus(focused)
            .background(
                if (isCurrent) Color.White.copy(alpha = 0.16f) else Color.Transparent,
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
