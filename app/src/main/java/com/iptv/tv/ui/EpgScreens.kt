package com.iptv.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.tv.material3.Text
import com.iptv.tv.data.Programme
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.MenuScrim
import com.iptv.tv.theme.dSlashFocus
import com.iptv.tv.util.dayOffset
import com.iptv.tv.util.fmtClock
import com.iptv.tv.util.fmtDateLabel
import com.iptv.tv.util.fmtHhMm
import com.iptv.tv.util.startOfToday

@Composable
private fun PageHeader(title: String, sub: String, nowMillis: Long) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = title, color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        if (sub.isNotEmpty()) {
            Spacer(Modifier.width(12.dp))
            Text(text = sub, color = IptvColors.Muted, fontSize = 20.sp)
        }
        Spacer(Modifier.weight(1f))
        Text(text = fmtDateLabel(nowMillis), color = IptvColors.Muted, fontSize = 20.sp)
        Spacer(Modifier.width(12.dp))
        Text(text = fmtClock(nowMillis), color = Color.White, fontSize = 26.sp)
    }
}

@Composable
private fun DateSwitcher(vm: IptvViewModel) {
    val date by vm.epgDate.collectAsState()
    Row(
        Modifier.padding(horizontal = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SmallButton("‹ 前一天") { vm.changeEpgDate(-1) }
        Text(text = fmtDateLabel(date), color = Color.White, fontSize = 22.sp)
        SmallButton("后一天 ›") { vm.changeEpgDate(1) }
    }
}

@Composable
private fun SmallButton(label: String, onClick: () -> Unit) {
    // 状态下标导航下，小按钮只留点按（触摸）；遥控左右切日期由 Activity 按下标办，不靠焦点。
    Box(
        Modifier
            .clickable { onClick() }
            .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
            .padding(horizontal = 18.dp, vertical = 8.dp),
    ) {
        Text(text = label, color = Color.White, fontSize = 18.sp)
    }
}

@Composable
private fun HintBar(vararg hints: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        hints.forEach { Text(text = it, color = IptvColors.Dim, fontSize = 15.sp) }
    }
}

@Composable
private fun ProgrammeRow(
    programme: Programme,
    nowMillis: Long,
    tag: String?,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val isNow = nowMillis in programme.startMillis until programme.endMillis
    val progress = programme.progressAt(nowMillis)
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，D 斜杠框按下标画；
    // 遥控上下选节目、OK 看详情由 Activity 按下标办。点按（触摸）照常用。
    Box(
        Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .dSlashFocus(highlighted)
            .background(
                if (isNow) Color.White.copy(alpha = 0.10f) else Color.Transparent,
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 18.dp, vertical = 14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${fmtHhMm(programme.startMillis)}–${fmtHhMm(programme.endMillis)}",
                    color = IptvColors.Cyan,
                    fontSize = 26.sp,
                    modifier = Modifier.width(230.dp),
                )
                Text(
                    text = programme.title,
                    color = Color.White,
                    fontSize = 28.sp,
                    fontWeight = if (isNow) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (tag != null) {
                    Spacer(Modifier.width(12.dp))
                    Text(text = tag, color = IptvColors.Cyan, fontSize = 24.sp)
                }
            }
            // 进度条只给正在播的节目，下面留一条分隔线。
            if (isNow) {
                Spacer(Modifier.height(10.dp))
                ProgrammeProgress(progress, Modifier.fillMaxWidth())
            }
        }
    }
}

/** 节目单 7 天日期条：今天 + 往后 6 天，点一下直接跳到那天。 */
@Composable
private fun DateStrip(vm: IptvViewModel) {
    val selected by vm.epgDate.collectAsState()
    val today = startOfToday()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp)
            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        for (i in 0..6) {
            val day = dayOffset(today, i)
            DateStripItem(
                modifier = Modifier.weight(1f),
                day = day,
                isToday = day == today,
                isSelected = day == selected,
                onClick = { vm.setEpgDate(day) },
            )
        }
    }
}

@Composable
private fun DateStripItem(modifier: Modifier, day: Long, isToday: Boolean, isSelected: Boolean, onClick: () -> Unit) {
    val label = fmtDateLabel(day).split(" ")
    val datePart = label.getOrElse(0) { "" }
    val weekPart = when { isToday -> "今天"; day == dayOffset(startOfToday(), 1) -> "明天"; else -> label.getOrElse(1) { "" } }
    // 只留点按（触摸）；遥控左右切日期由 Activity 按下标办，不靠焦点。
    Box(
        modifier
            .clickable { onClick() }
            .dSlashFocus(isSelected)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = datePart, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(text = weekPart, color = Color.White.copy(alpha = 0.75f), fontSize = 20.sp)
        }
    }
}

/** 2. EPG 时间轴：按时间排的节目单，正在播的高亮、带进度条。 */
@Composable
fun EpgTimelineScreen(vm: IptvViewModel) {
    val channel by vm.epgChannel.collectAsState()
    val nowMillis by vm.nowMillis.collectAsState()
    val epgMap by vm.epg.collectAsState()
    val programmes = epgMap[channel?.id].orEmpty().sortedBy { it.startMillis }
    // 状态下标导航（2026-12-08）：指到的节目下标在 ViewModel 里，打开对到正在播的那一条。
    val epgIndex by vm.epgIndex.collectAsState()
    val listState = rememberLazyListState()
    val date by vm.epgDate.collectAsState()
    var selectionSet by remember(channel?.id, date) { mutableStateOf(false) }
    LaunchedEffect(programmes) {
        if (!selectionSet && programmes.isNotEmpty()) {
            vm.resetEpgSelection()
            selectionSet = true
        }
    }
    LaunchedEffect(epgIndex) {
        if (programmes.isNotEmpty()) listState.scrollToItem(epgIndex.coerceIn(0, programmes.size - 1))
    }
    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(Modifier.fillMaxSize()) {
            PageHeader("节目指南", "· EPG 时间轴", nowMillis)
            DateSwitcher(vm)
            Spacer(Modifier.height(16.dp))
            if (programmes.isEmpty()) {
                // 空状态明示（2026-12-15）：EPG 源只含过去 7 天+今天，
                // 明天源站暂无数据时不再一片空白让人以为坏了。
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("这天没有节目单（源站暂无数据）", color = Color(0xFF9FB3C8), fontSize = 20.sp)
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 40.dp),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // 复合 key：同频道同开始时间会有多条节目（EPG 数据重复/重叠），
                    // 只用 startMillis 作 key 会重复 key 崩溃；带频道键+标题+下标保证唯一。
                    items(programmes.size, key = { "${programmes[it].channelKey}_${programmes[it].startMillis}_${programmes[it].title}_$it" }) { index ->
                        val p = programmes[index]
                        ProgrammeRow(p, nowMillis, null, highlighted = index == epgIndex) { vm.openProgrammeDetail(p) }
                    }
                }
            }
            if (programmes.isNotEmpty()) HintBar("←→ 切换日期", "↑↓ 选节目", "OK 看详情", "返回 退出")
        }
    }
}

/** 3. 完整节目单：可按日期翻、看全天节目；每行带回看/预约入口。 */
@Composable
fun ProgrammeListScreen(vm: IptvViewModel) {
    val channel by vm.epgChannel.collectAsState()
    val nowMillis by vm.nowMillis.collectAsState()
    val epgMap by vm.epg.collectAsState()
    val programmes = epgMap[channel?.id].orEmpty().sortedBy { it.startMillis }
    // 状态下标导航（2026-12-08）：指到的节目下标在 ViewModel 里，打开对到正在播的那一条。
    val epgIndex by vm.epgIndex.collectAsState()
    val date by vm.epgDate.collectAsState()
    var selectionSet by remember(channel?.id, date) { mutableStateOf(false) }
    LaunchedEffect(programmes) {
        if (!selectionSet && programmes.isNotEmpty()) {
            vm.resetEpgSelection()
            selectionSet = true
        }
    }
    // 打开就把正在播的那一条顶到最上面；没在播就回顶部。指到的行滚进视野。
    val listState = rememberLazyListState()
    LaunchedEffect(epgIndex) {
        if (programmes.isNotEmpty()) listState.scrollToItem(epgIndex.coerceIn(0, programmes.size - 1))
    }
    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(Modifier.fillMaxSize()) {
            // 顶栏：左上台标 + 台名，右上青色大时钟。
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 22.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (channel != null) {
                    ChannelLogo(vm.logoFor(channel!!), channel!!.name)
                    Spacer(Modifier.width(16.dp))
                    Text(
                        text = channel!!.name,
                        color = Color.White,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                    )
                } else {
                    Text(text = "节目单", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.weight(1f))
                Text(text = fmtClock(nowMillis), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            }
            DateStrip(vm)
            Spacer(Modifier.height(16.dp))
            if (programmes.isEmpty()) {
                // 空状态明示（2026-12-15）：EPG 源只含过去 7 天+今天，
                // 明天源站暂无数据时不再一片空白让人以为坏了。
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("这天没有节目单（源站暂无数据）", color = Color(0xFF9FB3C8), fontSize = 20.sp)
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 40.dp),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    // 复合 key：同频道同开始时间会有多条节目，只用 startMillis
                    // 作 key 会重复 key 崩溃；带频道键+标题+下标保证唯一（同时间轴页）。
                    items(programmes.size, key = { "${programmes[it].channelKey}_${programmes[it].startMillis}_${programmes[it].title}_$it" }) { index ->
                        val p = programmes[index]
                        val tag = when {
                            nowMillis in p.startMillis until p.endMillis -> "● 正在播"
                            p.endMillis <= nowMillis ->
                                if (channel?.catchupSource != null) "可回看" else "已播"
                            vm.isReserved(p) -> "✓ 已预约"
                            else -> "可预约"
                        }
                        ProgrammeRow(p, nowMillis, tag, highlighted = index == epgIndex) { vm.openProgrammeDetail(p) }
                    }
                }
            }
            if (programmes.isNotEmpty()) HintBar("左右 切日期", "上下 选节目", "OK 回看 / 预约", "返回 退出")
        }
    }
}

/** 6. 节目详情：回看（仅支持时移的源）/ 预约 / 收藏。 */
@Composable
fun ProgrammeDetailScreen(vm: IptvViewModel) {
    val programme by vm.selectedProgramme.collectAsState()
    val channel by vm.epgChannel.collectAsState()
    val nowMillis by vm.nowMillis.collectAsState()
    val p = programme ?: return
    val canReplay = channel?.catchupSource != null && p.endMillis <= nowMillis
    val reserved = vm.isReserved(p)
    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 64.dp, vertical = 48.dp)
        ) {
            Text(text = p.title, color = Color.White, fontSize = 36.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text(
                text = "${channel?.name ?: ""}  ·  ${fmtDateLabel(p.startMillis)}  ${fmtHhMm(p.startMillis)}–${fmtHhMm(p.endMillis)}",
                color = IptvColors.Muted,
                fontSize = 20.sp,
            )
            if (p.desc.isNotBlank()) {
                Spacer(Modifier.height(16.dp))
                Text(text = p.desc, color = Color.White, fontSize = 19.sp)
            }
            Spacer(Modifier.height(24.dp))
            ProgrammeProgress(p.progressAt(nowMillis), Modifier.fillMaxWidth())
            Spacer(Modifier.height(32.dp))
            // 详情按钮：状态下标导航（2026-12-08），动作注册到 ViewModel，Activity 按下标调。
            val detailButtonIndex by vm.detailButtonIndex.collectAsState()
            val buttons = buildList {
                if (canReplay) add("▶  从头回看" to { vm.replay(p) })
                if (p.startMillis > nowMillis) {
                    if (reserved) add("✓  已预约（点一下取消）" to { vm.cancelReservation(p) })
                    else add("预约提醒" to { vm.addReservation(p) })
                }
                add("☆  收藏本频道" to { channel?.let { vm.toggleFavorite(it) } ?: Unit })
            }
            LaunchedEffect(buttons.map { it.first }) {
                vm.setDetailRows(buttons.map { (_, action) -> IptvViewModel.PanelRowAction(onActivate = action) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                buttons.forEachIndexed { index, (label, action) ->
                    DetailButton(label, highlighted = index == detailButtonIndex) { action() }
                }
            }
            if (!canReplay && p.endMillis <= nowMillis) {
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "这个源不支持回看（没有时移），只有支持时移的源才有回看入口",
                    color = IptvColors.Dim,
                    fontSize = 16.sp,
                )
            }
            Spacer(Modifier.weight(1f))
            HintBar("OK 回看 / 预约", "↑↓ 切换节目", "返回 退出")
        }
    }
}

@Composable
private fun DetailButton(
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，按下标画；遥控左右选按钮、OK 执行由 Activity 办。
    Box(
        Modifier
            .clickable { onClick() }
            .dSlashFocus(highlighted)
            .background(
                if (highlighted) IptvColors.Cyan.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.12f),
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 22.dp, vertical = 12.dp),
    ) {
        Text(
            text = label,
            color = if (highlighted) Color(6, 12, 18) else Color.White,
            fontSize = 19.sp,
        )
    }
}
