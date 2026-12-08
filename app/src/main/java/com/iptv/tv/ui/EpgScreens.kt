package com.iptv.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import kotlinx.coroutines.delay
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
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
import com.iptv.tv.theme.sheerPanel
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
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .dSlashFocus(focused)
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
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val isNow = nowMillis in programme.startMillis until programme.endMillis
    val progress = programme.progressAt(nowMillis)
    // 正在播的那一条，打开就拿焦点，不然节目单里键全没反应。
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(isNow) {
        if (isNow) {
            // 重试拿焦点：行布局有先后，单次请求常因行还没画好而失败。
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
            .clickable { onClick() }
            .dSlashFocus(focused)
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

/** 平行四边形白色磨砂填充：跟 dSlashFocus 同一个斜切形状（skew 14dp），填白 20% 磨砂。 */
private fun Modifier.parallelogramFrost(enabled: Boolean): Modifier = this.drawBehind {
    if (!enabled) return@drawBehind
    val skew = 14.dp.toPx()
    val w = size.width
    val h = size.height
    val path = Path().apply {
        moveTo(-skew, 0f); lineTo(w, 0f); lineTo(w + skew, h); lineTo(0f, h); close()
    }
    drawPath(path, color = Color.White.copy(alpha = 0.20f))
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
    val weekPart = if (isToday) "今天" else label.getOrElse(1) { "" }
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .parallelogramFrost(isSelected)
            .dSlashFocus(focused || isSelected)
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
    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(Modifier.fillMaxSize()) {
            PageHeader("节目指南", "· EPG 时间轴", nowMillis)
            DateSwitcher(vm)
            Spacer(Modifier.height(16.dp))
            if (programmes.isEmpty()) {
                Spacer(Modifier.weight(1f))
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 40.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(programmes, key = { it.startMillis }) { p ->
                        ProgrammeRow(p, nowMillis, null) { vm.openProgrammeDetail(p) }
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
    // 打开就把正在播的那一条顶到最上面；没在播就回顶部。
    val listState = rememberLazyListState()
    LaunchedEffect(programmes) {
        if (programmes.isEmpty()) return@LaunchedEffect
        val idx = programmes.indexOfFirst { nowMillis in it.startMillis until it.endMillis }.coerceAtLeast(0)
        listState.scrollToItem(idx)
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
                Spacer(Modifier.weight(1f))
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 40.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(programmes, key = { it.startMillis }) { p ->
                        val tag = when {
                            nowMillis in p.startMillis until p.endMillis -> "● 正在播"
                            p.endMillis <= nowMillis ->
                                if (channel?.catchupSource != null) "可回看" else "已播"
                            else -> "可预约"
                        }
                        ProgrammeRow(p, nowMillis, tag) { vm.openProgrammeDetail(p) }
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
            // 详情页打开就让第一个按钮拿焦点，不然键全没反应。
            val detailFocusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                repeat(10) {
                    delay(100)
                    if (detailFocusRequester.requestFocus()) return@LaunchedEffect
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (canReplay) {
                    DetailButton("▶  从头回看", detailFocusRequester) { vm.replay(p) }
                }
                if (p.startMillis > nowMillis) {
                    if (reserved) {
                        DetailButton(
                            "✓  已预约（点一下取消）",
                            if (!canReplay) detailFocusRequester else null,
                        ) { vm.cancelReservation(p) }
                    } else {
                        DetailButton(
                            "预约提醒",
                            if (!canReplay) detailFocusRequester else null,
                        ) { vm.addReservation(p) }
                    }
                }
                DetailButton(
                    "☆  收藏本频道",
                    if (!canReplay && p.startMillis <= nowMillis) detailFocusRequester else null,
                ) {
                    channel?.let { vm.toggleFavorite(it) }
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
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val mod = Modifier
        .focusable()
        .onFocusChanged { focused = it.isFocused }
        .clickable { onClick() }
        .dSlashFocus(focused)
        .background(
            if (focused) IptvColors.Cyan.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.12f),
            RoundedCornerShape(14.dp),
        )
        .padding(horizontal = 22.dp, vertical = 12.dp)
    val mod2 = if (focusRequester != null) mod.focusRequester(focusRequester) else mod
    Box(
        mod2,
    ) {
        Text(
            text = label,
            color = if (focused) Color(6, 12, 18) else Color.White,
            fontSize = 19.sp,
        )
    }
}
