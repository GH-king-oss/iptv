package com.iptv.tv.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import com.iptv.tv.data.Engine
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.Channel
import com.iptv.tv.data.Programme
import com.iptv.tv.data.Reservation
import com.iptv.tv.player.StreamInfo
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.dSlashFocus
import com.iptv.tv.theme.sheerPanel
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

/** 台标按原图尺寸显示：不限制宽高，没有方块、底色、圆角和内边距；没图时只显示频道名首字。 */
@Composable
fun ChannelLogo(logo: String?, name: String) {
    if (!logo.isNullOrBlank()) {
        // 统一尺寸：不管原图多大，都按 300×180（5:3）的比例显示在 110×66dp 的框里，
        // ContentScale.Fit 保证不变形；原图太大/太小都不会再忽大忽小。
        AsyncImage(
            // 解码尺寸锁 300x180（与显示框一致）：内置台标本就是 300x180
            // 原图、风险低；网络台标原图再大也只解小图，2GB 电视防 OOM。
            model = ImageRequest.Builder(LocalContext.current)
                .data(logo).size(300, 180).build(),
            contentDescription = name,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(110.dp, 66.dp),
        )
    } else {
        Box(
            Modifier.size(56.dp),
            contentAlignment = Alignment.Center,
        ) {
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
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text = label, color = Color.White, fontSize = 15.sp)
    }
}

@Composable
private fun ControlButton(
    label: String,
    onClick: () -> Unit,
    isHighlighted: Boolean = false,
) {
    // 高亮由 MainActivity 记的按钮下标驱动，不靠 Compose 焦点：
    // 焦点落不上也不会丢高亮，遥控左右键一定能移、OK 一定能点。
    // 只用底色深浅区分高亮，不画平行四边形焦点框（信息栏里不要那个框）。
    val mod = Modifier
        .clickable { onClick() }
        .background(
            if (isHighlighted) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.10f),
            RoundedCornerShape(12.dp),
        )
        .padding(horizontal = 16.dp, vertical = 9.dp)
    Box(mod, contentAlignment = Alignment.Center) {
        Text(text = label, color = Color.White, fontSize = 18.sp)
    }
}

/** 四角星矢量图标（画质增强按钮用）：Canvas 手绘，不用 emoji、不引新依赖。 */
@Composable
private fun SparkleIcon() {
    Canvas(Modifier.size(18.dp)) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.5f, 0f)
            quadraticTo(w * 0.58f, h * 0.42f, w, h * 0.5f)
            quadraticTo(w * 0.58f, h * 0.58f, w * 0.5f, h)
            quadraticTo(w * 0.42f, h * 0.58f, 0f, h * 0.5f)
            quadraticTo(w * 0.42f, h * 0.42f, w * 0.5f, 0f)
            close()
        }
        drawPath(path, color = Color(0xFFB8ECFF))
    }
}

/** 画质增强入口按钮：青色描边 + 半透明青底 + 四角星图标，mpv 下才显示。 */
@Composable
private fun PictureControlButton(
    label: String,
    onClick: () -> Unit,
    isHighlighted: Boolean = false,
) {
    Row(
        Modifier
            .clickable { onClick() }
            .background(
                if (isHighlighted) IptvColors.Cyan.copy(alpha = 0.38f) else IptvColors.Cyan.copy(alpha = 0.28f),
                RoundedCornerShape(12.dp),
            )
            .border(1.5.dp, IptvColors.Cyan, RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SparkleIcon()
        Text(text = label, color = Color(0xFFB8ECFF), fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

/**
 * 信息条：分两层。
 * 换台时只弹极简信息（台标、频道号、频道名、FHD/帧率/声道/码率、当前节目、下个节目），
 * 没有大面板，信息直接浮在画面上；按确认/下键再展开下面一排控制按钮。
 * 频道号受“显示频道号”开关控制，关掉后数字号不显示。
 */
@Composable
fun InfoBar(
    channel: Channel?,
    logo: String?,
    info: StreamInfo?,
    lastError: String?,
    engine: Engine,
    currentLine: Int,
    nowMillis: Long,
    epg: List<Programme>,
    showChannelNumbers: Boolean,
    showLogo: Boolean,
    controlsVisible: Boolean,
    focusedButtonIndex: Int,
    aspect: AspectMode,
    showPictureButton: Boolean,
    showAudioButton: Boolean,
    onProgrammeList: () -> Unit,
    onCycleLine: () -> Unit,
    onTogglePlay: () -> Unit,
    onCycleAspect: () -> Unit,
    onToggleEngine: () -> Unit,
    onOpenAudio: () -> Unit,
    onOpenPicture: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (channel == null) return
    val now = epg.firstOrNull { nowMillis in it.startMillis until it.endMillis }
    val next = epg.firstOrNull { it.startMillis > nowMillis }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        // 底部渐隐罩：只为让字在画面上看得清，不用大面板。
        Box(
            Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .height(320.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.62f)),
                    ),
                ),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 48.dp, vertical = 28.dp),
        ) {
            // 湖南经视式排版：台标在左，右边一列是节目标题、节目行（时间+行内进度条+剩余分钟+频道号名+画质 chip）、下一个节目。
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showLogo) {
                    ChannelLogo(logo, channel.name)
                    Spacer(Modifier.width(18.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = now?.title ?: channel.name,
                        color = Color.White,
                        fontSize = 40.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (now != null) {
                            Text(
                                text = "${fmtHhMm(now.startMillis)} – ${fmtHhMm(now.endMillis)}",
                                color = Color.White,
                                fontSize = 24.sp,
                            )
                            ProgrammeProgress(now.progressAt(nowMillis), Modifier.width(120.dp))
                            Text(
                                text = "${((now.endMillis - nowMillis) / 60000).coerceAtLeast(0)} 分钟",
                                color = Color.White,
                                fontSize = 26.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Text(
                            text = (if (showChannelNumbers) "${channel.number} " else "") + channel.name,
                            color = Color.White,
                            fontSize = 24.sp,
                        )
                        info?.quality?.let { Chip(it) }
                        info?.fps?.let { Chip("${it.toInt()} FPS") }
                        info?.audio?.let { Chip(it) }
                        info?.bitrateKbps?.let { Chip("${it / 1000.0} Mbps") }
                        // 当前引擎：一眼看出在用 mpv 还是 Media3（画质增强只在 mpv 下有）。
                        Chip(if (engine == Engine.MPV) "mpv" else "Media3")
                    }
                    if (next != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "${fmtHhMm(next.startMillis)}–${fmtHhMm(next.endMillis)}  ${next.title}",
                            color = IptvColors.Muted,
                            fontSize = 22.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
            if (controlsVisible) {
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    // 按钮顺序与 MainActivity.infoBarActions() 一致，改一处要改两处。
                    // 高亮由 focusedButtonIndex 驱动（遥控左/右移、OK 点），不靠焦点。
                    val buttons = buildList {
                        add("节目单" to onProgrammeList)
                        add(
                            (if (channel.urls.size > 1) "线路 ${currentLine + 1}" else "线路") to onCycleLine
                        )
                        add("暂停 / 继续" to onTogglePlay)
                        // 比例按钮显示当前模式：原始 → 16:9 → 4:3 → 铺满 → 拉伸 → 原始。
                        add(aspect.label to onCycleAspect)
                        add(
                            (if (engine == Engine.MEDIA3) "切 mpv" else "切 Media3") to onToggleEngine
                        )
                        // 音效：只在 mpv 下显示，点开右侧音效面板（画质增强前面）。
                        if (showAudioButton) add("音效" to onOpenAudio)
                        // 画质增强：只在 mpv 下显示，点开右侧画质面板。
                        if (showPictureButton) add("画质增强" to onOpenPicture)
                        add("设置" to onOpenSettings)
                    }
                    buttons.forEachIndexed { index, (label, onClick) ->
                        val highlighted = focusedButtonIndex == index
                        if (label == "画质增强" || label == "音效") {
                            PictureControlButton(label, onClick, highlighted)
                        } else {
                            ControlButton(label, onClick, highlighted)
                        }
                    }
                }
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
