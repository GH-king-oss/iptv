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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.foundation.lazy.list.TvLazyColumn
import androidx.tv.foundation.lazy.list.items
import androidx.tv.material3.Text
import com.iptv.tv.data.Programme
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.MenuScrim
import com.iptv.tv.theme.dSlashFocus
import com.iptv.tv.theme.sheerPanel
import com.iptv.tv.util.fmtClock
import com.iptv.tv.util.fmtDateLabel
import com.iptv.tv.util.fmtHhMm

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
    Box(
        Modifier
            .fillMaxWidth()
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .dSlashFocus(focused)
            .background(
                if (isNow) Color.White.copy(alpha = 0.16f) else Color.Transparent,
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 18.dp, vertical = 12.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${fmtHhMm(programme.startMillis)}–${fmtHhMm(programme.endMillis)}",
                    color = IptvColors.Cyan,
                    fontSize = 18.sp,
                    modifier = Modifier.width(190.dp),
                )
                Text(
                    text = programme.title,
                    color = Color.White,
                    fontSize = 21.sp,
                    fontWeight = if (isNow) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (tag != null) {
                    Spacer(Modifier.width(12.dp))
                    Text(text = tag, color = IptvColors.Cyan, fontSize = 16.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            ProgrammeProgress(progress, Modifier.fillMaxWidth())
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
                EmptyEpgHint(channel?.name)
            } else {
                TvLazyColumn(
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
            HintBar("←→ 切换日期", "↑↓ 选节目", "OK 看详情", "返回 退出")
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
    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(Modifier.fillMaxSize()) {
            PageHeader(channel?.name ?: "节目单", "· 完整节目单", nowMillis)
            DateSwitcher(vm)
            Spacer(Modifier.height(16.dp))
            if (programmes.isEmpty()) {
                EmptyEpgHint(channel?.name)
            } else {
                TvLazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 40.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(programmes, key = { it.startMillis }) { p ->
                        val tag = when {
                            nowMillis in p.startMillis until p.endMillis -> "正在播"
                            p.endMillis <= nowMillis ->
                                if (channel?.catchupSource != null) "已播 · 可回看" else "已播"
                            else -> "未播 · 可预约"
                        }
                        ProgrammeRow(p, nowMillis, tag) { vm.openProgrammeDetail(p) }
                    }
                }
            }
            HintBar("←→ 切换日期", "↑↓ 选节目", "OK 回看 / 预约", "返回 退出")
        }
    }
}

@Composable
private fun EmptyEpgHint(channelName: String?) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "${channelName ?: "这个台"}今天没有节目单——免费源里可能本来就没有（比如湖南都市只有占位时段）",
            color = IptvColors.Muted,
            fontSize = 18.sp,
        )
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
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (canReplay) {
                    DetailButton("▶  从头回看") { vm.replay(p) }
                }
                if (p.startMillis > nowMillis) {
                    if (reserved) {
                        DetailButton("✓  已预约（点一下取消）") { vm.cancelReservation(p) }
                    } else {
                        DetailButton("预约提醒") { vm.addReservation(p) }
                    }
                }
                DetailButton("☆  收藏本频道") {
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
private fun DetailButton(label: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .dSlashFocus(focused)
            .background(
                if (focused) IptvColors.Cyan.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.12f),
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 22.dp, vertical = 12.dp),
    ) {
        Text(
            text = label,
            color = if (focused) Color(6, 12, 18) else Color.White,
            fontSize = 19.sp,
        )
    }
}
