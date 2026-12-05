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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import com.iptv.tv.player.PlayerState
import com.iptv.tv.data.Engine
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.iptv.tv.data.Channel
import com.iptv.tv.data.Programme
import com.iptv.tv.data.Reservation
import com.iptv.tv.player.StreamInfo
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.dSlashFocus
import com.iptv.tv.theme.sheerPanel
import com.iptv.tv.util.fmtClock
import com.iptv.tv.util.fmtHhMm

/** 节目进度条：正在播的按已播时间算，还没开始的是空的。 */
@Composable
fun ProgrammeProgress(progress: Float, modifier: Modifier = Modifier) {
    Box(
        modifier
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Color.White.copy(alpha = 0.25f))
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Transparent)
        )
        Box(
            Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(IptvColors.Cyan)
        )
    }
}

/** 台标：M3U 自带 tvg-logo 直接用；没有就显示频道名首字。 */
@Composable
fun ChannelLogo(logo: String?, name: String, sizeDp: Int = 56) {
    Box(
        Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.18f)),
        contentAlignment = Alignment.Center,
    ) {
        if (!logo.isNullOrBlank()) {
            AsyncImage(
                model = logo,
                contentDescription = name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text(
                text = name.firstOrNull()?.toString() ?: "?",
                color = Color.White,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun Chip(label: String) {
    Box(
        Modifier
            .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text = label, color = Color.White, fontSize = 15.sp)
    }
}

@Composable
private fun ControlButton(
    label: String,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    onFocused: () -> Unit = {},
) {
    var focused = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val mod = Modifier
        .focusable()
        .onFocusChanged { focused.value = it.isFocused }
        // 注意：没加 clickable 时触屏点按和遥控 OK 都触发不了 onClick，
        // 控制条会变成只能看不能点的摆设。
        .clickable { onClick() }
        .dSlashFocus(focused.value)
        .background(
            if (focused.value) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.10f),
            RoundedCornerShape(12.dp),
        )
        .padding(horizontal = 18.dp, vertical = 10.dp)
    val mod2 = if (focusRequester != null) mod.focusRequester(focusRequester) else mod
    Box(mod2, contentAlignment = Alignment.Center) {
        Text(text = label, color = Color.White, fontSize = 17.sp)
    }
}

/**
 * 信息条：换台/打开时弹出，几秒后消失。
 * 内容：频道号、台标+频道名、清晰度/声道/码率/FPS（测不到的不显示）、
 * 当前节目+进度条、下一个节目；时钟只在信息条打开时显示。
 * 下面一排是播放器控制条：节目单、线路、播放控制、比例、播放器、视频/音频信息。
 */
@Composable
fun InfoBar(
    channel: Channel?,
    logo: String?,
    info: StreamInfo?,
    playerState: PlayerState,
    lastError: String?,
    engine: Engine,
    currentLine: Int,
    nowMillis: Long,
    epg: List<Programme>,
    stripFocusRequester: FocusRequester,
    onProgrammeList: () -> Unit,
    onCycleLine: () -> Unit,
    onTogglePlay: () -> Unit,
    onCycleAspect: () -> Unit,
    onToggleEngine: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (channel == null) return
    val now = epg.firstOrNull { nowMillis in it.startMillis until it.endMillis }
    val next = epg.firstOrNull { it.startMillis > nowMillis }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(48.dp)
                .sheerPanel(22)
                .padding(28.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${channel.number}",
                    color = Color.White,
                    fontSize = 44.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(16.dp))
                ChannelLogo(logo, channel.name, 64)
                Spacer(Modifier.width(16.dp))
                Text(
                    text = channel.name,
                    color = Color.White,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                // 时钟只在信息条打开时显示
                Text(text = fmtClock(nowMillis), color = Color.White, fontSize = 26.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // 播放状态常驻显示：卡在哪一步一眼能看到（加载中 / 缓冲中 / 播放中 / 错误）。
                Chip(
                    when (playerState) {
                        PlayerState.IDLE -> "空闲"
                        PlayerState.LOADING -> "加载中"
                        PlayerState.PLAYING -> "播放中"
                        PlayerState.BUFFERING -> "缓冲中"
                        PlayerState.ERROR -> "错误"
                    },
                )
                info?.quality?.let { Chip(it) }
                info?.audio?.let { Chip(it) }
                info?.bitrateKbps?.let { Chip("${it / 1000.0} Mbps") }
                info?.fps?.let { Chip("${it.toInt()} FPS") }
                info?.videoCodec?.let { Chip(it.uppercase()) }
                info?.engineName?.let { Chip(it) }
                if (channel.urls.size > 1) Chip("线路 ${currentLine + 1}/${channel.urls.size}")
            }
            // 最近一次播放器报错原文：没画面没声音时，这里就是原因。
            lastError?.let {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = it,
                    color = Color(0xFFFF8A80),
                    fontSize = 17.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (now != null) {
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = now.title,
                        color = Color.White,
                        fontSize = 20.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${fmtHhMm(now.startMillis)}–${fmtHhMm(now.endMillis)}",
                        color = IptvColors.Muted,
                        fontSize = 17.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                ProgrammeProgress(now.progressAt(nowMillis), Modifier.fillMaxWidth())
            }
            if (next != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "下一个：${next.title}  ${fmtHhMm(next.startMillis)}",
                    color = IptvColors.Muted,
                    fontSize = 17.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ControlButton("节目单", onProgrammeList, stripFocusRequester)
                ControlButton("线路", onCycleLine)
                ControlButton("暂停 / 继续", onTogglePlay)
                ControlButton("比例", onCycleAspect)
                ControlButton(if (engine == Engine.MEDIA3) "切 mpv" else "切 Media3", onToggleEngine)
                ControlButton("设置", onOpenSettings)
            }
        }
    }
}

/** 播不出来时的提示（断网重连 5 次失败后才出现）。 */
@Composable
fun ErrorHint(onRetry: () -> Unit, onOpenSources: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .sheerPanel(22)
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(text = "这个台暂时播不出来", color = Color.White, fontSize = 24.sp)
            Spacer(Modifier.height(8.dp))
            Text(text = "可以重试，或换条线路、检查直播源", color = IptvColors.Muted, fontSize = 17.sp)
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ControlButton("重试", onRetry)
                ControlButton("源管理", onOpenSources)
            }
        }
    }
}

/** 数字键换台时右上角显示已按的号码。 */
@Composable
fun DigitHint(number: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
        Text(
            text = number,
            color = Color.White,
            fontSize = 56.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .padding(48.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                .padding(horizontal = 24.dp, vertical = 8.dp),
        )
    }
}

/** 预约到了：点一下切过去看。 */
@Composable
fun ReservationDialog(
    reservation: Reservation,
    onJump: () -> Unit,
    onDismiss: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .sheerPanel(22)
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(text = "《${reservation.title}》开始了", color = Color.White, fontSize = 26.sp)
            Spacer(Modifier.height(8.dp))
            Text(
                text = "${reservation.channelName} 正在播，点击切换过去看",
                color = IptvColors.Muted,
                fontSize = 18.sp,
            )
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ControlButton("切过去看", onJump)
                ControlButton("稍后", onDismiss)
            }
        }
    }
}
