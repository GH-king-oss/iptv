package com.iptv.tv.ui

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.lifecycle.viewModelScope
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.Channel
import com.iptv.tv.data.Programme
import com.iptv.tv.data.Engine
import com.iptv.tv.player.Media3Engine
import com.iptv.tv.player.MpvEngine
import com.iptv.tv.player.PlayerController
import com.iptv.tv.theme.IptvColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 单 Activity：视频永远在最底层播，菜单/节目单/设置都盖在上面。
 * 遥控：
 * - 菜单键 / OK：调出分类菜单（视频继续播）；菜单最下面是设置（齿轮）
 * - 返回：全屏先回菜单，再返回退出
 * - 数字键：按号跳台；上下键：顺序换台；长按 OK：收藏/取消收藏
 * - 频道列表里按右键：打开完整节目单页
 * - 齿轮键：直接进设置
 * - 全屏播放遥控分工（2026-12-07 #215）：OK 开主菜单；上/下键换台；
 *   右键进当前台节目单；左键出带按钮的信息栏。按钮排出来后方向键在按钮间
 *   移动、OK 点按钮；信息栏无淡入淡出、6 秒自动消失。
 * - 按键拦截在 dispatchKeyEvent（#216/#219）：DPAD_CENTER 和方向键会被获得焦点的
 *   clickable / 视频层先吃掉，到不了 onKeyDown；全屏、菜单关着、按钮排没出时，
 *   在 dispatchKeyEvent 先拦下来直接办，按钮排已出 / 菜单打开时放行。
 * - 信息栏显示规则（#218 纠正，#219 改回）：打开 App 第一个画面全屏直播不显示
 *   信息栏；换台时显示信息栏（switchChannel 默认 showInfo=true）。
 * （2026-12-07：曾加过根 Box 长按 OK 开菜单，用户反馈之后视频和菜单变卡，已撤掉，
 *   只保留方向键出信息条的做法，等查明卡的原因再定）
 */
class MainActivity : ComponentActivity() {

    private val vm: IptvViewModel by viewModels()

    private lateinit var controller: PlayerController

    /** 画质增强面板是否打开（Compose 状态放类里，onKeyDown 的返回键也要能关它）。 */
    private var picturePanelOpen by mutableStateOf(false)
    /** 音效面板是否打开：和画质面板共用右侧半边，开一个就关另一个。 */
    private var audioPanelOpen by mutableStateOf(false)
    /** 按住对比是否正在看原片。 */
    private var pictureComparing by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 播放时不让系统屏保弹：别的影视软件都加这行；没加的话电视放着没人按，
        // 屏保一弹就把视频 surface 销毁，回来画面接不回去就黑屏。
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // mpv 引擎并行预初始化（2026-12-15 启动优化）：后台线程先把
        // libmpv.so 加载进进程（最耗时的 native 加载），和界面创建
        // 并行；真正建引擎时只剩轻量初始化。加载失败静默，建引擎
        // 时会照常走原路径报错兜底。
        Thread {
            runCatching { System.loadLibrary("mpv") }
        }.apply { isDaemon = true; name = "mpv-preinit" }.start()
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
            // 正在切时控制器直接拒绝，不弹提示（2026-12-15 用户要求去掉）。
        }
        // ViewModel 切引擎前问一句控制器是不是正在切（正在切就这次不执行，状态不改）。
        // 切完立刻放开，没有 15 秒定时锁，随意切换。
        vm.isEngineSwitching = { controller.isSwitching }
        // 手动选极客：引擎清探测闩锁重新探测（Media3 忽略，只存偏好）。
        vm.onAudioReprobeRequest = { controller.requestAudioReprobe() }
        // 默认 mpv 兜底回调（2026-12-12）：首帧 8 秒超时或 mpv 创建失败时，
        // ViewModel 弹“mpv 启动失败，已切回 Media3”并切回 Media3。
        controller.onMpvStartupTimeout = { vm.onMpvStartupFailed() }
        // V1.2 音效回调：mpv 上报直播/点播分类与 Tier2 探测结果，ViewModel 存状态/缓存。
        // 只接线，不加任何根布局按键拦截（电视卡顿教训，遥控仍走 dispatchKeyEvent）。
        controller.onAudioStreamKind = { kind -> vm.onAudioStreamKind(kind) }
        controller.onAudioTier2Probe = { passed -> vm.onAudioTier2ProbeResult(passed) }
        controller.onAudioTier1ParallelProbe = { passed -> vm.onAudioTier1ParallelProbeResult(passed) }
        // 画质后置静默挂链（2026-12-12）：滤镜在稳定后自动挂上，不弹任何提示。
        vm.onAspectChange = { aspect -> controller.setAspect(aspect) }
        controller.setAspect(vm.aspect.value)

        intent.getStringExtra("jump_channel_id")?.let { id ->
            // 预约通知点进来：切到对应频道（频道加载完后在内容里处理）
            pendingJumpChannelId = id
        }

        setContent {
            val engine by vm.engine.collectAsState()
            val viewEpoch by controller.viewEpoch.collectAsState()
            val screen by vm.screen.collectAsState()
            val status by vm.status.collectAsState()
            val statusShownAt by vm.statusShownAt.collectAsState()
            val statusSeq by vm.statusSeq.collectAsState()
            val due by vm.dueReservation.collectAsState()
            val infoVisible by vm.infoBarVisible.collectAsState()
            val current by vm.current.collectAsState()
            val playerState by controller.state.collectAsState()
            val lastError by controller.lastError.collectAsState()
            // 1.2-test 时钟/info 隔离：根节点不再 collect nowMillis 与
            // controller.info（每秒一跳），只在 InfoBarLeaf 叶子内收集，
            // 全树（视频层/菜单/面板）不被每秒唤醒重组。
            val epgMap by vm.epg.collectAsState()
            val currentLine by vm.currentLine.collectAsState()
            val showChannelNumbers by vm.showChannelNumbers.collectAsState()
            val showLogo by vm.showLogo.collectAsState()
            val controlsVisible by vm.controlsVisible.collectAsState()
            val focusedButton by vm.focusedButton.collectAsState()
            val aspect by vm.aspect.collectAsState()
            val pictureSettings by vm.pictureSettings.collectAsState()
            val audioSettings by vm.audioSettings.collectAsState()
            val audioStreamKind by vm.audioStreamKind.collectAsState()
            val audioTier1ParallelProbePassed by vm.audioTier1ParallelProbePassed.collectAsState()
            val maskStrength by vm.maskStrength.collectAsState()
            val uiScalePercent by vm.uiScalePercent.collectAsState()

            // 画质设置变化时应用到当前引擎（Media3 忽略，mpv 应用着色器/均衡器）。
            // 注意：这里故意不跟 engine 立刻应用（切引擎时新引擎由 load() 走
            // 画质后置：先轻量设置、稳定后再挂完整链；跟 engine 应用会在切
            // 引擎重组时立刻挂完整链，把后置顶掉，首帧又被 shader 编译拖死）。
            // 面板手动改设置走这里，立刻应用，不等稳定看门狗。
            // 控制器同时存一份当前设置，建新引擎时播种（见下面 seed 补喂），
            // 手动关掉的重链不会在切回 mpv/重置后复活成代码默认。
            LaunchedEffect(pictureSettings) {
                controller.applyPictureSettings(pictureSettings)
            }
            // 切引擎 / mpv 重置（viewEpoch 变）时只播种不应用（2026-12-13）：
            // 把当前设置喂进新实例内部，load 的轻量先行和稳定后完整链读到的
            // 就是用户的选择；不挂链、不顶画质后置。控制器 ensureEngine
            // 建实例时也会播种，这里是双保险（同值重复播种无副作用）。
            LaunchedEffect(engine, viewEpoch) {
                controller.seedPictureSettings(pictureSettings)
            }
            // 存盘引擎偏好同步到控制器（启动时控制器写死 mpv，存的是
            // Media3 也要照存盘走；崩溃重启 ViewModel 已定初始 mpv，
            // 这里一并同步）。同引擎重复调用被控制器拒绝，无副作用；
            // 手动切引擎走 onEngineChange 先行，这里再调一次同样被拒。
            LaunchedEffect(engine) {
                controller.switchEngine(
                    if (engine == Engine.MEDIA3) PlayerController.EngineKind.MEDIA3
                    else PlayerController.EngineKind.MPV
                )
            }
            // 流信息轮询可见性（2026-12-13 周期隔离）：信息条/菜单/节目单/
            // 设置/画质音效面板任一可见时 1 秒采样；全屏干净播放时控制器
            // 降到 5 秒且量化去重，根 Compose 不再每秒被唤醒。报错时信息条
            // 被强制显示（infoVisible=true），自动回到 1 秒档。
            LaunchedEffect(infoVisible, screen, picturePanelOpen, audioPanelOpen) {
                controller.setInfoUiVisible(
                    infoVisible || screen != Screen.PLAYER || picturePanelOpen || audioPanelOpen
                )
            }
            // 音效设置变化、切引擎或直播/点播分类变化时应用到当前引擎
            // （Media3 忽略，mpv 只改 af/audio-delay，不重载视频）。
            // 层级由 ViewModel 按渲染模式+探测缓存+内存解析后一并下发。
            LaunchedEffect(audioSettings, engine, audioStreamKind) {
                controller.applyAudioSettings(
                    audioSettings,
                    vm.resolvedAudioTier(audioSettings),
                    audioStreamKind,
                )
            }
            // Tier1 并联图探测缓存（殿堂级 Phase 2）：同版本结论喂给引擎，
            // 已知失败就直接串行回退、不每次启动重探；版本变了变回 null 重探。
            LaunchedEffect(audioTier1ParallelProbePassed) {
                controller.setAudioTier1ParallelProbeCached(audioTier1ParallelProbePassed)
            }
            // 按住对比：原片 / 增强切换。
            LaunchedEffect(pictureComparing) {
                controller.setCompareOriginal(pictureComparing)
            }

            // 界面大小（2026-12-10）：设置里调，0.5–1.0 倍，默认 0.8 倍；改完立刻生效。
            // 只缩放覆盖层（信息条/菜单/节目单/设置），视频层全屏不动。
            val uiScale = (uiScalePercent / 100f).coerceIn(0.5f, 1f)
            val baseDensity = LocalDensity.current
            val scaledDensity = Density(baseDensity.density * uiScale, baseDensity.fontScale * uiScale)

            // 播出来了：清空“试线路”的起点。
            // 播不了：先自动试下一条线路（同引擎）；所有线路都试过，
            // 再换引擎试一圈（Media3↔mpv 本轮只换一次）；两个引擎都试过就停在错误提示，不来回切换。
            LaunchedEffect(playerState) {
                when (playerState) {
                    com.iptv.tv.player.PlayerState.PLAYING -> {
                        vm.onLinePlaying()
                        // 起稳判定：出首帧后持续 PLAYING 10 秒，连续崩溃
                        // 计数清零（状态一变 LaunchedEffect 取消重跑）。
                        kotlinx.coroutines.delay(10_000)
                        vm.onStablePlayback()
                    }
                    com.iptv.tv.player.PlayerState.ERROR -> {
                        // 2026-12-10 用户定：不要自动换线路，出错直接停，等用户自己手动切台，节约时间。
                        // 切引擎兜底（双播放器）先不动。
                        vm.tryFallbackEngineOnError()
                        // 卡住时下面出提示：信息条一直显示（不自动收），红字就是报错原因，
                        // 用户自己手动切台（2026-12-10 用户定）。
                        vm.showInfoBar(autoHide = false)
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

            // 点画面：手机没有遥控器，点一下开主菜单（和电视 OK 键一样），
            // 快速连点两下出带按钮的信息栏。单击要等约 300 毫秒确认不是双击，
            // 所以开菜单会比原来慢一点点。电视遥控和手机触摸分开走：电视用
            // OK/方向键，手机用点屏，点屏这条线不碰按键处理。
            val tapScope = rememberCoroutineScope()
            var pendingSingleTap by remember { mutableStateOf<Job?>(null) }
            Box(
                Modifier
                    .fillMaxSize()
                    // 手机点屏：关掉默认水波纹（全屏点按会闪一下，费眼睛），只保留点按动作；
                    // 只改手机触控这条线，电视遥控走 dispatchKeyEvent/onKeyDown，互不影响。
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                            val pending = pendingSingleTap
                            if (pending?.isActive == true) {
                                // 300 毫秒内又点了一下：双击，出带按钮的信息栏。
                                pending.cancel()
                                pendingSingleTap = null
                                vm.showInfoBar()
                                vm.showControls()
                            } else {
                                pendingSingleTap = tapScope.launch {
                                    delay(300)
                                    pendingSingleTap = null
                                    if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                                        vm.openMenu()
                                    }
                                }
                            }
                        }
                    },
            ) {
                // 视频层：引擎切换时整个 AndroidView 重建（全屏，不缩放）；
                // mpv 卡死重置时 viewEpoch +1，同样重建换新画面。
                key(engine, viewEpoch) {
                    AndroidView(
                        factory = { controller.currentView(it) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // 覆盖层 UI（信息条/菜单/节目单/设置/提示）：按手机屏缩放，视频层不动。
                CompositionLocalProvider(LocalDensity provides scaledDensity) {
                when (screen) {
                    Screen.PLAYER -> {
                        // 信息条秒进秒出：不带淡入淡出，电视遥控操作要干脆
                        // （2026-12-07：淡入 300ms + 淡出 500ms 在电视上看着拖、像卡，改成无动画）。
                        if (infoVisible) {
                            InfoBarLeaf(
                                channel = current,
                                epg = epgMap[current?.id].orEmpty(),
                                lastError = lastError,
                                engine = engine,
                                currentLine = currentLine,
                                showChannelNumbers = showChannelNumbers,
                                showLogo = showLogo,
                                controlsVisible = controlsVisible,
                                focusedButtonIndex = focusedButton,
                                aspect = aspect,
                                onOpenAudio = { vm.resetAudioSelection(); audioPanelOpen = true; picturePanelOpen = false },
                                onOpenPicture = { vm.resetPictureSelection(); picturePanelOpen = true; audioPanelOpen = false },
                            )
                        }
                        // 画质增强面板：右侧滑入，mpv 专属；返回键或点外面关闭。
                        AnimatedVisibility(
                            visible = picturePanelOpen,
                            enter = slideInHorizontally(animationSpec = tween(250)) { it } + fadeIn(animationSpec = tween(250)),
                            exit = slideOutHorizontally(animationSpec = tween(250)) { it } + fadeOut(animationSpec = tween(250)),
                        ) {
                            PicturePanel(
                                vm = vm,
                                settings = pictureSettings,
                                maskStrength = maskStrength,
                                comparing = pictureComparing,
                                onSettingChange = { vm.setPictureSettings(it) },
                                onHoldCompare = { pictureComparing = it },
                                onCompareToggle = { pictureComparing = !pictureComparing },
                                // 恢复默认按本机默认：低配恢复流畅优先，不会又变重链。
                                onResetDefaults = { vm.setPictureSettings(vm.defaultPictureSettings()); vm.flashResetButton() },
                                onClose = {
                                    picturePanelOpen = false
                                    pictureComparing = false
                                },
                            )
                        }
                        // 音效面板：右侧滑入，mpv 专属；和画质面板共用右半边，开一个关另一个。
                        // 返回键或点外面关闭。
                        AnimatedVisibility(
                            visible = audioPanelOpen,
                            enter = slideInHorizontally(animationSpec = tween(250)) { it } + fadeIn(animationSpec = tween(250)),
                            exit = slideOutHorizontally(animationSpec = tween(250)) { it } + fadeOut(animationSpec = tween(250)),
                        ) {
                            AudioPanel(
                                vm = vm,
                                settings = audioSettings,
                                maskStrength = maskStrength,
                                onSettingChange = { vm.setAudioSettings(it) },
                                onClose = { audioPanelOpen = false },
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

            // 所有提示统一用顶部毛玻璃条（和 mpv 提示同款）：
            // 预约/收藏等一般提示 3 秒自动消失；直播源加载失败用加宽的毛玻璃条，
            // 不自动消失、带“知道了”按钮，方便看清完整报错和截图反馈。
            CompositionLocalProvider(LocalDensity provides scaledDensity) {
            if (status != null && status!!.contains("直播源加载失败")) {
                FrostedErrorBar(text = status!!, onDismiss = { vm.clearStatus() })
            } else if (status != null && status!!.contains("节目单已更新")) {
                // 节目单更新不弹窗，静默清除（副作用放 LaunchedEffect，
                // 不在组合期直接写状态，避免重组竞态吞掉计时）。
                LaunchedEffect(statusSeq) { vm.clearStatus() }
            } else if (status != null) {
                // 一般提示 3 秒自动消失（ViewModel 计时器清状态 + 1 秒循环过期执行 + 下面时间条件兜底）。
                // 注意用实时时钟而不是 nowMillis 状态：nowMillis 靠 1 秒循环更新，
                // 电视上计时任务偶尔跑不完，nowMillis 一停，nowMillis - statusShownAt
                // 就永远小于 3 秒，提示挂住不消失；实时时钟在任何一次重组时都重新算，
                // 播流时信息条 1 秒轮询会带动重组，过期就藏。
                FrostedStatusToast(text = status!!)
                // 唯一消失机制（2026-12-15）：序号每变一次重启 3 秒倒计时，
                // 到期清状态。去掉实时时钟门控——无重组时门控不重算，
                // 提示会挂在屏上；现在显示与否只由 status 状态决定。
                LaunchedEffect(statusSeq) {
                    delay(3000L)
                    vm.clearStatus()
                }
            }
            }
        }
    }

    /**
     * 信息栏叶子（1.2-test 时钟隔离）：nowMillis（每秒）与 controller.info
     * （流信息轮询）只在这里收集，每秒重组范围只有信息栏本身；
     * 根 Compose/视频层/菜单面板不再被每秒唤醒。显示内容与按钮
     * 回调和原来完全一致，遥控映射不动。
     */
    @Composable
    private fun InfoBarLeaf(
        channel: Channel?,
        epg: List<Programme>,
        lastError: String?,
        engine: Engine,
        currentLine: Int,
        showChannelNumbers: Boolean,
        showLogo: Boolean,
        controlsVisible: Boolean,
        focusedButtonIndex: Int,
        aspect: AspectMode,
        onOpenAudio: () -> Unit,
        onOpenPicture: () -> Unit,
    ) {
        val nowMillis by vm.nowMillis.collectAsState()
        val info by controller.info.collectAsState()
        InfoBar(
            channel = channel,
            logo = channel?.let { vm.logoFor(it) },
            info = info,
            lastError = lastError,
            engine = engine,
            currentLine = currentLine,
            nowMillis = nowMillis,
            epg = epg,
            showChannelNumbers = showChannelNumbers,
            showLogo = showLogo,
            controlsVisible = controlsVisible,
            focusedButtonIndex = focusedButtonIndex,
            aspect = aspect,
            showPictureButton = engine == Engine.MPV,
            showAudioButton = engine == Engine.MPV,
            onProgrammeList = { channel?.let { vm.openProgramme(it) } },
            onCycleLine = { vm.cycleLine() },
            onTogglePlay = { controller.togglePause() },
            onCycleAspect = { cycleAspect() },
            onToggleEngine = {
                vm.setEngine(
                    if (vm.engine.value == Engine.MEDIA3) Engine.MPV else Engine.MEDIA3
                )
            },
            onOpenAudio = onOpenAudio,
            onOpenPicture = onOpenPicture,
            onOpenSettings = { vm.goTo(Screen.SETTINGS) },
        )
    }

    private var pendingJumpChannelId: String? = null

    /** 全屏退出防误触：干净全屏要连按 3 次返回才退出（用户定，2026-12-08；
     *  2026-12-10 起不再弹“按2次返回键退出”提示，3 次只计数不提示）。
     *  两次按压间隔超过 2 秒就重新计数。收信息栏、从别的界面回全屏那一下不算数。 */
    private var lastBackPressTime = 0L
    private var backPressCount = 0
    /** 菜单里 OK 长按收藏：按下时间戳。只在菜单已开时按下才记，开菜单那一下不算。 */
    private var menuOkDownAt = 0L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 返回键：所有界面统一在这里处理，一次到位，不经过焦点系统。
        // 只处理 ACTION_DOWN 首按（repeatCount==0），避免长按刷屏。
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            event.keyCode == KeyEvent.KEYCODE_BACK
        ) {
            // 音效面板开着时，返回先关面板。
            if (audioPanelOpen) {
                audioPanelOpen = false
                return true
            }
            // 画质面板开着时，返回先关面板。
            if (picturePanelOpen) {
                picturePanelOpen = false
                pictureComparing = false
                return true
            }
            // 设置里的弹窗（导入备份 / 添加地址）开着时，返回先关弹窗。
            if (vm.settingsDialogOpen.value) {
                vm.setSettingsDialogOpen(false)
                return true
            }
            // 设置右面板里按返回：先回左分类列，再按一次才回主菜单（一级一级走）。
            if (vm.screen.value == Screen.SETTINGS && vm.settingsPanelFocus.value) {
                vm.settingsBackToCategories()
                return true
            }
            // 全屏根界面：必须要连按 3 次返回才退出，防误操作（用户定，2026-12-08）。
            // 第 1 次：信息栏/按钮排出来就先收起来，只收，不计入退出的 3 次。
            // 干净全屏：连按 3 次（每次间隔 2 秒内）直接退出，不再弹提示。超时重新计数。
            if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                if (vm.controlsVisible.value || vm.infoBarVisible.value) {
                    vm.hideControls()
                    vm.hideInfoBar()
                    lastBackPressTime = 0L
                    backPressCount = 0
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressTime > 2000) backPressCount = 0
                backPressCount++
                lastBackPressTime = now
                if (backPressCount >= 3) {
                    finish()
                    return true
                }
                // 第 2 次不提醒，只计数。
                return true
            }
            // 其它界面：按返回栈走，一次到位（节目单→全屏、详情→节目单、菜单→全屏、设置→菜单）。
            // 回到全屏时退出计数清零，干净全屏永远要重新按 3 次才退，不吃之前那一下。
            if (vm.back()) {
                if (vm.screen.value == Screen.PLAYER) {
                    lastBackPressTime = 0L
                    backPressCount = 0
                }
                return true
            }
            // back() 返回 false（理论上只有全屏根界面），兜底退出。
            finish()
            return true
        }
        // 状态下标导航（2026-12-08）：主菜单、节目单、设置、画质面板的上下左右/OK
        // 全在这里按下标直接办，不经过 Compose 焦点系统。焦点落不上也不会死键。
        // 菜单里 OK 短按播台、长按收藏，要看抬起才定，单独处理 ACTION_UP。
        if (event.action == KeyEvent.ACTION_UP &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            if (menuOkDownAt != 0L && vm.screen.value == Screen.MENU) {
                val held = System.currentTimeMillis() - menuOkDownAt > 600
                menuOkDownAt = 0L
                if (held) vm.menuToggleFavoriteAtFocused() else vm.menuActivate()
                return true
            }
            menuOkDownAt = 0L
            return super.dispatchKeyEvent(event)
        }
        // 主菜单里长按上下连续翻（2026-12-10 用户定）：系统 repeat 事件（repeatCount>0）也处理，
        // 按住上一直往上翻、按住下一直往下翻，松开就停。只放上下键，OK/左右/返回还是只认首按，防误触。
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
            vm.screen.value == Screen.MENU &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
        ) {
            vm.menuMove(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
            return true
        }
        // 只处理 ACTION_DOWN 首按（repeatCount==0），避免长按刷屏。
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            // 音效面板开着：上下换行、左右改值、OK 执行。
            if (audioPanelOpen) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        vm.audioMoveRow(-1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        vm.audioMoveRow(1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        vm.audioCycleRow(-1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        vm.audioCycleRow(1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        vm.audioActivateRow()
                        return true
                    }
                }
                return super.dispatchKeyEvent(event)
            }
            // 画质面板开着：上下换行、左右改值/切标签、OK 执行。
            if (picturePanelOpen) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        vm.pictureMoveRow(-1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        vm.pictureMoveRow(1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        vm.pictureCycleRow(-1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        vm.pictureCycleRow(1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        vm.pictureActivateRow()
                        return true
                    }
                }
                return super.dispatchKeyEvent(event)
            }
            // 设置里的弹窗（导入备份 / 添加地址）开着时，方向键和 OK 不透传到
            // 底下的行（只留返回关弹窗，见上面）；弹窗里的文字框电视遥控输不进，
            // 手机上点按照常可用。
            if (vm.settingsDialogOpen.value) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> return true
                }
            }
            when (vm.screen.value) {
                Screen.MENU -> {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            vm.menuMove(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            vm.menuMove(1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (vm.menuColumn.value == IptvViewModel.MenuColumn.CHANNEL) vm.menuMoveColumn(true)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (vm.menuColumn.value == IptvViewModel.MenuColumn.CATEGORY) vm.menuMoveColumn(false)
                            else vm.menuOpenProgrammeAtFocused()
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            // 短按播台、长按收藏要看抬起：先记下时间，抬起时再办。
                            menuOkDownAt = System.currentTimeMillis()
                            return true
                        }
                    }
                }
                Screen.EPG, Screen.PROGRAMME -> {
                    val programmes = vm.epg.value[vm.epgChannel.value?.id].orEmpty().sortedBy { it.startMillis }
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            vm.epgMove(-1, programmes.size)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            vm.epgMove(1, programmes.size)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            vm.changeEpgDate(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            vm.changeEpgDate(1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            vm.epgActivate(programmes.size, programmes)
                            return true
                        }
                    }
                }
                Screen.DETAIL -> {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            vm.detailMoveButton(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            vm.detailMoveButton(1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            vm.detailMoveProgramme(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            vm.detailMoveProgramme(1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            vm.detailActivateButton()
                            return true
                        }
                    }
                }
                Screen.SETTINGS -> {
                    val categories = vm.settingsCategories
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (vm.settingsPanelFocus.value) vm.settingsMoveRow(-1)
                            else vm.settingsMoveCategory(-1, categories.size)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (vm.settingsPanelFocus.value) vm.settingsMoveRow(1)
                            else vm.settingsMoveCategory(1, categories.size)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            // 右面板里左右改值；左栏里左键没事做，只消费掉。
                            if (vm.settingsPanelFocus.value) vm.settingsCycleRow(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (vm.settingsPanelFocus.value) {
                                vm.settingsCycleRow(1)
                            } else {
                                val cat = categories.getOrElse(vm.settingsCategoryIndex.value) { categories[0] }
                                if (cat == "直播源&节目源管理") vm.goTo(Screen.SOURCES)
                                else if (cat == "EPG 管理") vm.goTo(Screen.EPG_SETTINGS)
                                else vm.settingsEnterPanel()
                            }
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            if (vm.settingsPanelFocus.value) {
                                vm.settingsActivateRow()
                            } else {
                                val cat = categories.getOrElse(vm.settingsCategoryIndex.value) { categories[0] }
                                if (cat == "直播源&节目源管理") vm.goTo(Screen.SOURCES)
                                else if (cat == "EPG 管理") vm.goTo(Screen.EPG_SETTINGS)
                                else vm.settingsEnterPanel()
                            }
                            return true
                        }
                    }
                }
                Screen.SOURCES, Screen.EPG_SETTINGS -> {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            vm.settingsMoveRow(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            vm.settingsMoveRow(1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            vm.settingsCycleRow(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            vm.settingsCycleRow(1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            vm.settingsActivateRow()
                            return true
                        }
                    }
                }
                Screen.PLAYER -> {
                    if (!vm.menuOpen.value) {
                        if (vm.controlsVisible.value) {
                            // 按钮排已出：按状态办。
                            when (event.keyCode) {
                                KeyEvent.KEYCODE_DPAD_UP -> {
                                    vm.prevChannel()
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_DOWN -> {
                                    vm.nextChannel()
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_LEFT -> {
                                    vm.moveFocusedButton(-1)
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                    vm.moveFocusedButton(1)
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                                    infoBarActions().getOrNull(vm.focusedButton.value)?.invoke()
                                    return true
                                }
                                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                                    vm.hideControls()
                                    vm.hideInfoBar()
                                    vm.openMenu()
                                    return true
                                }
                            }
                        } else {
                            // 全屏干净播放：左键出信息栏 + 按钮排，其余直达。
                            when (event.keyCode) {
                                KeyEvent.KEYCODE_DPAD_UP -> {
                                    vm.prevChannel()
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_DOWN -> {
                                    vm.nextChannel()
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                    vm.current.value?.let { vm.openProgramme(it) }
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_LEFT -> {
                                    vm.showInfoBar()
                                    vm.showControls()
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                                    vm.openMenu()
                                    return true
                                }
                            }
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // 信息栏按钮排的动作，顺序必须与 InfoBar.kt 按钮排一致：
    // 节目单、线路、暂停/继续、比例、切引擎、（mpv）音效、（mpv）画质增强、设置。
    // OK 按 focusedButton 的下标点这里对应的动作。
    private fun infoBarActions(): List<() -> Unit> {
        val actions = mutableListOf<() -> Unit>()
        actions += { vm.current.value?.let { vm.openProgramme(it) } }
        actions += { vm.cycleLine() }
        actions += { controller.togglePause() }
        actions += { cycleAspect() }
        actions += {
            vm.setEngine(
                if (vm.engine.value == Engine.MEDIA3) Engine.MPV else Engine.MEDIA3
            )
        }
        if (vm.engine.value == Engine.MPV) {
            actions += { vm.resetAudioSelection(); audioPanelOpen = true; picturePanelOpen = false }
            actions += { vm.resetPictureSelection(); picturePanelOpen = true; audioPanelOpen = false }
        }
        actions += { vm.goTo(Screen.SETTINGS) }
        return actions
    }

    // 比例循环：原始 → 16:9 → 4:3 → 铺满 → 拉伸 → 原始。
    private fun cycleAspect() {
        val next = when (vm.aspect.value) {
            AspectMode.ORIGINAL -> AspectMode.FILL_16_9
            AspectMode.FILL_16_9 -> AspectMode.RATIO_4_3
            AspectMode.RATIO_4_3 -> AspectMode.FILL
            AspectMode.FILL -> AspectMode.STRETCH
            AspectMode.STRETCH -> AspectMode.ORIGINAL
        }
        vm.setAspect(next)
    }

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
            // 返回键不在这里处理：dispatchKeyEvent 是唯一的返回入口（首按、3 次退出都在那），
            // 这里再留一份，同一按压会被两处计数、重复 showStatus，3 秒定时器永远走不完。
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                vm.nextChannel()
                true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                vm.prevChannel()
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                // 全屏播放（菜单关着、按钮排没出）：下键换到下一个台；
                // 按钮排已出时，方向键交给焦点系统在按钮之间移动。
                if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                    if (vm.controlsVisible.value) {
                        super.onKeyDown(keyCode, event)
                    } else {
                        vm.nextChannel()
                        true
                    }
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                // 全屏播放：上键换到上一个台；按钮排已出时交给焦点系统导航。
                if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                    if (vm.controlsVisible.value) {
                        super.onKeyDown(keyCode, event)
                    } else {
                        vm.prevChannel()
                        true
                    }
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                // 全屏播放：右键进当前台的节目单；按钮排已出时交给焦点系统右移。
                if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                    if (vm.controlsVisible.value) {
                        super.onKeyDown(keyCode, event)
                    } else {
                        vm.current.value?.let { vm.openProgramme(it) }
                        true
                    }
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // 全屏播放：左键弹出带按钮的信息栏；按钮排已出时交给焦点系统左移。
                // （首按走 dispatchKeyEvent 按状态办，这里只接长按重复和兜底；不调 requestFocus。）
                if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                    if (!vm.infoBarVisible.value) {
                        vm.showInfoBar()
                        vm.showControls()
                    } else if (!vm.controlsVisible.value) {
                        vm.showControls()
                    } else {
                        super.onKeyDown(keyCode, event)
                    }
                    true
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // OK：全屏播放直接开主菜单；按钮排已出时，把确认交给获得焦点的按钮。
                // 菜单里按 OK 选台、设置里确认，都走 super，不在这里拦。
                if (vm.screen.value == Screen.PLAYER && !vm.menuOpen.value) {
                    if (vm.controlsVisible.value) {
                        super.onKeyDown(keyCode, event)
                    } else {
                        vm.openMenu()
                        true
                    }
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

    override fun onStop() {
        // 退到后台也清 mpv 崩溃标记：Home、切别的 App、锁屏、返回退出都算正常退出，
        // 人已经离开播放界面了，之后进程被系统杀掉不是 mpv 崩了，下次进来不该说“异常退出”。
        // 真在前台播的时候崩，onStop 没机会跑，标记还在，下次照样回退到 Media3。
        // 启动崩溃计数也清零：正常退出来不算启动失败，别攒着次数误触强制 Media3。
        vm.onCleanExit()
        vm.resetLaunchCrashCount()
        super.onStop()
    }

    override fun onDestroy() {
        // 正常退出才清 mpv 崩溃标记（isFinishing 区分“真退出”和“转屏重建”）。
        // 崩了不会走这里，标记留着，下次启动就知道回退到 Media3。
        if (isFinishing) vm.onCleanExit()
        controller.release()
        super.onDestroy()
    }
}

/** 通用磨砂玻璃状态提示：顶部小横条，青色播放三角 + 白字 + 右侧“刚刚”。
 *  只负责显示，3 秒自动消失由 ViewModel 的 showStatus 计时器管（Job 每次重计时），
 *  不再自己 LaunchedEffect 计时，避免同样文字不重启定时器、提示挂住。 */
@androidx.compose.runtime.Composable
private fun FrostedStatusToast(text: String) {
    Box(
        Modifier
            .fillMaxSize()
            .padding(top = 48.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            Modifier
                .fillMaxWidth(0.5f)
                .background(Color.White.copy(alpha = 0.28f), RoundedCornerShape(20.dp))
                .border(1.dp, Color.White.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 青色播放三角（按参考图：直接是青色三角，不带底色方块）
            Box(
                Modifier.size(40.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "▶", color = IptvColors.Cyan, fontSize = 28.sp)
            }
            Spacer(Modifier.width(12.dp))
            Text(text = text, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            Text(text = "刚刚", color = Color.White, fontSize = 18.sp)
        }
    }
}

/** 报错毛玻璃条：和 FrostedStatusToast 同款样式，但更宽、不自动消失，带“知道了”按钮，方便看清完整报错和截图。 */
@androidx.compose.runtime.Composable
private fun FrostedErrorBar(text: String, onDismiss: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .padding(top = 48.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.8f)
                .background(Color.White.copy(alpha = 0.28f), RoundedCornerShape(20.dp))
                .border(1.dp, Color.White.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                .padding(horizontal = 20.dp, vertical = 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = "▶", color = IptvColors.Cyan, fontSize = 28.sp)
                Spacer(Modifier.width(12.dp))
                Text(text = "出错了", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(12.dp))
            Text(text = text, color = Color.White, fontSize = 18.sp)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onDismiss) { Text("知道了") }
        }
    }
}
