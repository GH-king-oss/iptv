package com.iptv.tv.ui

import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.lifecycle.viewModelScope
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.iptv.tv.data.Engine
import com.iptv.tv.player.Media3Engine
import com.iptv.tv.player.MpvEngine
import com.iptv.tv.player.PlayerController
import com.iptv.tv.theme.IptvColors
import kotlinx.coroutines.delay

/**
 * 单 Activity：视频永远在最底层播，菜单/节目单/设置都盖在上面。
 * 遥控：
 * - 菜单键 / OK：调出分类菜单（视频继续播）；菜单最下面是设置（齿轮）
 * - 返回：全屏先回菜单，再返回退出
 * - 数字键：按号跳台；上下键：顺序换台；长按 OK：收藏/取消收藏
 * - 频道列表里按右键：打开完整节目单页
 * - 齿轮键：直接进设置
 */
class MainActivity : ComponentActivity() {

    private val vm: IptvViewModel by viewModels()

    private lateinit var controller: PlayerController
    private val stripFocusRequester = androidx.compose.ui.focus.FocusRequester()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = PlayerController(
            applicationContext,
            vm.viewModelScope,
            engineFactory = { kind ->
                when (kind) {
                    PlayerController.EngineKind.MEDIA3 -> Media3Engine(applicationContext)
                    PlayerController.EngineKind.MPV -> MpvEngine(applicationContext)
                }
            },
        )
        vm.onPlayRequest = { channel, line ->
            controller.autoReconnect = vm.autoReconnect.value
            controller.play(channel.urls.getOrNull(line) ?: channel.urls.first())
        }
        vm.onEngineChange = { engine ->
            controller.switchEngine(
                if (engine == Engine.MEDIA3) PlayerController.EngineKind.MEDIA3
                else PlayerController.EngineKind.MPV
            )
        }
        vm.onAspectChange = { aspect -> controller.setAspect(aspect) }
        controller.setAspect(vm.aspect.value)

        intent.getStringExtra("jump_channel_id")?.let { id ->
            // 预约通知点进来：切到对应频道（频道加载完后在内容里处理）
            pendingJumpChannelId = id
        }

        setContent {
            val engine by vm.engine.collectAsState()
            val screen by vm.screen.collectAsState()
            val status by vm.status.collectAsState()
            val due by vm.dueReservation.collectAsState()
            val infoVisible by vm.infoBarVisible.collectAsState()
            val current by vm.current.collectAsState()
            val info by controller.info.collectAsState()
            val playerState by controller.state.collectAsState()
            val lastError by controller.lastError.collectAsState()
            val nowMillis by vm.nowMillis.collectAsState()
            val epgMap by vm.epg.collectAsState()
            val currentLine by vm.currentLine.collectAsState()
            val showChannelNumbers by vm.showChannelNumbers.collectAsState()
            val showLogo by vm.showLogo.collectAsState()
            val controlsVisible by vm.controlsVisible.collectAsState()

            // 手机/电视自适应：UI 按电视 960×540dp 设计，字和间距都大；
            // 手机屏窄（短边 ~360dp）就把覆盖层 UI 整体缩小（电视保持 1 倍，
            // 手机约 0.8 倍），字和按钮变小、占地变少，触屏才好操作。
            // 只缩放覆盖层（信息条/菜单/节目单/设置），视频层全屏不动。
            val config = LocalConfiguration.current
            val smallestDp = minOf(config.screenWidthDp, config.screenHeightDp)
            val uiScale = (smallestDp / 450f).coerceIn(0.55f, 1f)
            val baseDensity = LocalDensity.current
            val scaledDensity = Density(baseDensity.density * uiScale, baseDensity.fontScale * uiScale)

            // 播出来了：清空“试线路”的起点。
            // 播不了：先自动试下一条线路（同引擎）；所有线路都试过，
            // Media3 再换 mpv 试一圈；mpv 也全试过就停在错误提示，不来回切换。
            LaunchedEffect(playerState) {
                when (playerState) {
                    com.iptv.tv.player.PlayerState.PLAYING -> vm.onLinePlaying()
                    com.iptv.tv.player.PlayerState.ERROR -> {
                        if (!vm.tryNextLineOnError() && vm.engine.value == Engine.MEDIA3) {
                            vm.setEngine(Engine.MPV)
                        }
                    }
                    else -> {}
                }
            }

            // 预约跳台：频道列表就绪后执行一次
            val channels by vm.channels.collectAsState()
            if (pendingJumpChannelId != null) {
                channels.firstOrNull { it.id == pendingJumpChannelId }?.let {
                    pendingJumpChannelId = null
                    vm.switchChannel(it)
                }
            }

            // 点画面随时调出信息条（手机上没有遥控器，信息条 5 秒就自动消失，不加这个控制条基本点不到）。
            // 点一下出极简信息条，再点一下展开按钮排。
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable {
                        if (!vm.infoBarVisible.value) vm.showInfoBar()
                        else if (!vm.controlsVisible.value) vm.showControls()
                    },
            ) {
                // 视频层：引擎切换时整个 AndroidView 重建（全屏，不缩放）
                key(engine) {
                    AndroidView(
                        factory = { controller.currentView(it) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // 覆盖层 UI（信息条/菜单/节目单/设置/提示）：按手机屏缩放，视频层不动。
                CompositionLocalProvider(LocalDensity provides scaledDensity) {
                when (screen) {
                    Screen.PLAYER -> {
                        AnimatedVisibility(
                            visible = infoVisible,
                            enter = fadeIn(animationSpec = tween(300)),
                            exit = fadeOut(animationSpec = tween(500)),
                        ) {
                            InfoBar(
                                channel = current,
                                logo = current?.let { vm.logoFor(it) },
                                info = info,
                                lastError = lastError,
                                engine = engine,
                                currentLine = currentLine,
                                nowMillis = nowMillis,
                                epg = epgMap[current?.id].orEmpty(),
                                showChannelNumbers = showChannelNumbers,
                                showLogo = showLogo,
                                controlsVisible = controlsVisible,
                                stripFocusRequester = stripFocusRequester,
                                onProgrammeList = { current?.let { vm.openProgramme(it) } },
                                onCycleLine = { vm.cycleLine() },
                                onTogglePlay = { controller.togglePause() },
                                onCycleAspect = {
                                    val next = when (vm.aspect.value) {
                                        com.iptv.tv.data.AspectMode.AUTO -> com.iptv.tv.data.AspectMode.FILL_16_9
                                        com.iptv.tv.data.AspectMode.FILL_16_9 -> com.iptv.tv.data.AspectMode.RATIO_4_3
                                        com.iptv.tv.data.AspectMode.RATIO_4_3 -> com.iptv.tv.data.AspectMode.ORIGINAL
                                        com.iptv.tv.data.AspectMode.ORIGINAL -> com.iptv.tv.data.AspectMode.AUTO
                                    }
                                    vm.setAspect(next)
                                },
                                onToggleEngine = {
                                    vm.setEngine(
                                        if (vm.engine.value == Engine.MEDIA3) Engine.MPV else Engine.MEDIA3
                                    )
                                },
                                onOpenSettings = { vm.goTo(Screen.SETTINGS) },
                                onOpenMenu = { vm.openMenu() },
                            )
                        }
                        if (playerState == com.iptv.tv.player.PlayerState.ERROR) {
                            ErrorHint(
                                onRetry = { current?.let { vm.switchChannel(it, currentLine) } },
                                onOpenSources = { vm.goTo(Screen.SOURCES) },
                            )
                        }
                    }
                    Screen.MENU -> HomeScreen(vm = vm)
                    Screen.EPG -> EpgTimelineScreen(vm = vm)
                    Screen.PROGRAMME -> ProgrammeListScreen(vm = vm)
                    Screen.DETAIL -> ProgrammeDetailScreen(vm = vm)
                    Screen.SETTINGS -> SettingsScreen(vm = vm)
                    Screen.SOURCES -> SourcesScreen(vm = vm)
                    Screen.EPG_SETTINGS -> EpgSettingsScreen(vm = vm)
                }

                val digit by vm.digitBuffer.collectAsState()
                if (digit.isNotEmpty()) {
                    DigitHint(number = digit)
                }

                if (due != null) {
                    ReservationDialog(
                        reservation = due!!,
                        onJump = { vm.jumpToReservation(due!!) },
                        onDismiss = { vm.dismissDueReservation() },
                    )
                }
                }
            }

            // 失败要完整显示（Toast 会截断还一闪而过）：居中弹窗常驻，截图就能反馈。
            // 只有直播源失败才弹窗（没频道就没法看）；节目单更新失败不致命（按频道接口仍可用），
            // 用 Toast 提示就行，别每次打开都挡住画面。
            CompositionLocalProvider(LocalDensity provides scaledDensity) {
            if (status != null && status!!.contains("直播源加载失败")) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.88f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth(0.82f)
                            .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                            .padding(24.dp),
                    ) {
                        Text("出错了", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(12.dp))
                        Text(status!!, color = Color.White, fontSize = 17.sp)
                        Spacer(Modifier.height(20.dp))
                        Button(onClick = { vm.clearStatus() }) { Text("知道了") }
                    }
                }
            } else if (status != null && status!!.contains("节目单已更新")) {
                FrostedUpdateToast(status = status!!, onDismiss = { vm.clearStatus() })
            } else if (status != null) {
                Toast.makeText(this@MainActivity, status, Toast.LENGTH_SHORT).show()
                vm.clearStatus()
            }
            }
        }
    }

    private var pendingJumpChannelId: String? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                if (vm.screen.value == Screen.PLAYER) vm.openMenu() else vm.closeMenu()
                true
            }
            KeyEvent.KEYCODE_SETTINGS -> {
                vm.goTo(Screen.SETTINGS)
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (vm.back()) true else super.onKeyDown(keyCode, event)
            }
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                vm.nextChannel()
                true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                vm.prevChannel()
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                // 播放画面按“下”：信息条在就展开按钮排，把焦点落到第一个按钮上
                if (vm.screen.value == Screen.PLAYER && vm.infoBarVisible.value) {
                    if (!vm.controlsVisible.value) vm.showControls()
                    stripFocusRequester.requestFocus()
                    true
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // OK：播放画面调出带按钮的信息条；按钮已展开时，把确认交给获得焦点的按钮。
                // 主菜单改由菜单键和信息栏里的“主界面”按钮进。
                if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                    if (!vm.infoBarVisible.value) {
                        vm.showInfoBar()
                        vm.showControls()
                        stripFocusRequester.requestFocus()
                    } else if (!vm.controlsVisible.value) {
                        vm.showControls()
                        stripFocusRequester.requestFocus()
                    } else {
                        super.onKeyDown(keyCode, event)
                    }
                    true
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2,
            KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_5,
            KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_8,
            KeyEvent.KEYCODE_9 -> {
                vm.digitPressed(keyCode - KeyEvent.KEYCODE_0)
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onDestroy() {
        // 正常退出才清 mpv 崩溃标记（isFinishing 区分“真退出”和“转屏重建”）。
        // 崩了不会走这里，标记留着，下次启动就知道回退到 Media3。
        if (isFinishing) vm.onCleanExit()
        controller.release()
        super.onDestroy()
    }
}

/** 节目单更新完成后的磨砂玻璃提示：蓝播放图标 + 白字标题 + 青色频道数 + 右侧“刚刚”，3 秒自动消失。 */
@androidx.compose.runtime.Composable
private fun FrostedUpdateToast(status: String, onDismiss: () -> Unit) {
    val count = Regex("\\d+").find(status)?.value ?: ""
    LaunchedEffect(status) {
        delay(3000)
        onDismiss()
    }
    Box(
        Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .fillMaxWidth(0.72f)
                .background(Color.White.copy(alpha = 0.28f), RoundedCornerShape(28.dp))
                .border(1.dp, Color.White.copy(alpha = 0.45f), RoundedCornerShape(28.dp))
                .padding(horizontal = 28.dp, vertical = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 蓝色播放图标
            Box(
                Modifier
                    .size(64.dp)
                    .background(Color(0xFF2D9CDB), RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "▶", color = Color.White, fontSize = 30.sp)
            }
            Spacer(Modifier.width(20.dp))
            Column {
                Text(text = "节目单已更新", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = count, color = IptvColors.Cyan, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(8.dp))
                    Text(text = "个频道", color = Color.White, fontSize = 26.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            Text(text = "刚刚", color = Color.White, fontSize = 24.sp)
        }
    }
}
