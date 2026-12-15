package com.iptv.tv.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.graphics.Point
import android.util.DisplayMetrics
import android.view.WindowManager
import android.net.Uri
import android.content.ActivityNotFoundException
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.iptv.tv.BuildConfig
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.Engine
import com.iptv.tv.data.SourceEntry
import com.iptv.tv.data.SourceKind
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.MenuScrim
import com.iptv.tv.theme.dSlashFocus
import com.iptv.tv.theme.sheerPanel
import com.iptv.tv.util.fmtClock
import com.iptv.tv.util.fmtDateLabel
import java.io.File
import kotlin.math.roundToInt
import java.io.FileOutputStream
import java.util.UUID

/**
 * 本地文件/文件夹选择器回来的文件处理（都在 IO 线程调）：
 * 选中的文件/台标图拷一份到 App 自己的 filesDir 里，之后不依赖原文件、不用再要权限。
 */
private fun copyPlaylistFromUri(context: Context, uri: Uri): Pair<String, String>? {
    return runCatching {
        val name = context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            ?: "本地直播源.txt"
        val lower = name.lowercase()
        if (!(lower.endsWith(".txt") || lower.endsWith(".m3u") || lower.endsWith(".m3u8"))) return null
        val dir = File(context.filesDir, "playlists").apply { mkdirs() }
        val out = File(dir, name)
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        }
        // 源名用文件名去掉扩展名
        val displayName = name.substringBeforeLast(".").ifBlank { "本地直播源" }
        displayName to out.absolutePath
    }.getOrNull()
}

private fun backupFileName(): String {
    val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
        .format(java.util.Date())
    return "iptv-backup-$ts.json"
}

/** 电视没有系统文件选择器（DocumentsUI）时的导出兜底：写到 App 外部目录
 *  Android/data/<包名>/files/backup/，免权限（任何 API 级别都不需要存储
 *  权限），用户可用文件管理器/U盘拷走。返回写好的文件，失败返回 null。 */
private fun writeBackupFallback(context: Context, json: String): File? =
    runCatching {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "backup").apply { mkdirs() }
        File(dir, backupFileName()).apply { writeText(json) }
    }.getOrNull()

/** 导入兜底：找已知位置里最新的备份 json（App 外部 backup 目录优先，
 *  其次 Download 目录——无权限时读不到就跳过，不报错）。 */
private fun newestBackupFile(context: Context): File? {
    val dirs = listOfNotNull(
        context.getExternalFilesDir(null)?.let { File(it, "backup") },
        runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }.getOrNull(),
    )
    return dirs.flatMap { dir ->
        runCatching {
            dir.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".json") }
                ?.toList() ?: emptyList()
        }.getOrElse { emptyList() }
    }.maxByOrNull { it.lastModified() }
}

@Composable
// 注意：onClick 必须放最后——Kotlin 的尾随 lambda 只认最后一个参数是函数，
// 之前 danger(Boolean) 放最后导致所有 RowButton("...") { } 调用都编不过。
private fun RowButton(
    label: String,
    danger: Boolean = false,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，按下标画；遥控由 Activity 按下标办。
    Box(
        Modifier
            .clickable { onClick() }
            .dSlashFocus(highlighted)
            .background(
                if (danger) Color(255, 90, 90, 220)
                else if (highlighted) IptvColors.Cyan.copy(alpha = 0.85f)
                else Color.White.copy(alpha = 0.12f),
                RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = if (highlighted && !danger) Color(6, 12, 18) else Color.White,
            fontSize = 18.sp,
        )
    }
}

@Composable
private fun ToggleRow(
    name: String,
    desc: String,
    on: Boolean,
    highlighted: Boolean = false,
    onToggle: () -> Unit,
) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，按下标画；遥控由 Activity 按下标办。
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onToggle() }
            .dSlashFocus(highlighted)
            .padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(text = desc, color = IptvColors.Muted, fontSize = 16.sp)
        }
        PremiumSwitch(on = on, onToggle = onToggle)
    }
}

/**
 * 高档开关：磨砂轨道 + 打开时青色渐变 + 白色圆滑块（弹簧动画）。
 * 不放“开/关”字，颜色和滑块位置就是状态。
 */
@Composable
private fun PremiumSwitch(on: Boolean, onToggle: () -> Unit) {
    // 滑块位置：关在左（4dp），开在右（32dp），弹簧动画滑过去。
    val thumbX by animateDpAsState(
        targetValue = if (on) 32.dp else 4.dp,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 500f),
        label = "switchThumb",
    )
    Box(
        Modifier
            .width(62.dp)
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(
                if (on) {
                    Brush.horizontalGradient(
                        listOf(Color(0xFF22D3EE), Color(0xFF06B6D4)),
                    )
                } else {
                    Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = 0.14f),
                            Color.White.copy(alpha = 0.14f),
                        ),
                    )
                },
            )
            .border(
                1.dp,
                if (on) Color(0xFF22D3EE).copy(alpha = 0.55f) else Color.White.copy(alpha = 0.22f),
                RoundedCornerShape(17.dp),
            )
            .clickable { onToggle() },
    ) {
        Box(
            Modifier
                .offset(x = thumbX, y = 4.dp)
                .size(26.dp)
                .shadow(4.dp, CircleShape)
                .background(Color.White, CircleShape),
        )
    }
}

@Composable
private fun CycleRow(name: String, desc: String, value: String, highlighted: Boolean = false, onCycle: () -> Unit) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，按下标画；遥控由 Activity 按下标办。
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onCycle() }
            .dSlashFocus(highlighted)
            .padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(text = desc, color = IptvColors.Muted, fontSize = 16.sp)
        }
        Text(text = "$value  ›", color = Color.White, fontSize = 19.sp)
    }
}

@Composable
private fun SliderRow(name: String, desc: String, valueText: String, fraction: Float, highlighted: Boolean = false, onFractionChange: (Float) -> Unit = {}) {
    // 滑动条行（2026-12-10）：遥控器左右调值，数值实时变、改完即生效；当前值显示在滑动条下面。
    // 只画轨道和滑块，不接 Compose 焦点，按键走 Activity 的下标 onCycle。
    // 手机点按轨道 = 跳到点的那个位置（点左边就往左调，点右边就往右调），不再是只能往右跳一档。
    Column(
        Modifier
            .fillMaxWidth()
            .dSlashFocus(highlighted)
            .padding(vertical = 12.dp, horizontal = 8.dp),
    ) {
        Text(text = name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(text = desc, color = IptvColors.Muted, fontSize = 16.sp)
        Spacer(Modifier.height(10.dp))
        val f = fraction.coerceIn(0f, 1f)
        BoxWithConstraints(
            Modifier.fillMaxWidth().height(24.dp)
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        onFractionChange((offset.x / size.width).coerceIn(0f, 1f))
                    }
                }
        ) {
            val w = maxWidth
            // 轨道
            Box(
                Modifier.fillMaxWidth().height(8.dp).align(Alignment.CenterStart)
                    .background(Color.White.copy(alpha = 0.18f), RoundedCornerShape(4.dp))
            )
            // 已填部分
            Box(
                Modifier.fillMaxWidth(f).height(8.dp).align(Alignment.CenterStart)
                    .background(IptvColors.Cyan, RoundedCornerShape(4.dp))
            )
            // 滑块：圆心落在 f 处，夹在轨道两端内。
            Box(
                Modifier.size(20.dp)
                    .align(Alignment.CenterStart)
                    .offset(x = (w * f - 10.dp).coerceIn(0.dp, (w - 20.dp).coerceAtLeast(0.dp)))
                    .background(Color.White, CircleShape)
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(text = valueText, color = IptvColors.Cyan, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

private fun cacheSize(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0
    return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

/** 内存/存储容量：GB 一位小数，太小退 MB。 */
private fun formatCapacity(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
    bytes >= 1024 * 1024 -> "%.0f MB".format(bytes / 1024.0 / 1024.0)
    else -> formatSize(bytes)
}

/** Build 字段经常是 "unknown"/空，拼串时剔掉，全剔完显示未知。 */
private fun joinKnown(parts: List<String?>, sep: String = " · "): String =
    parts.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() && s != "unknown" } }
        .joinToString(sep)
        .ifBlank { "未知" }

/** 关于本机静态行（GPU 除外，异步读）：打开页面时算一次，不进重组。
 *  全部免权限，安卓 6（API 23）可读；读不到的项显示未知。 */
private fun deviceInfoLines(context: Context): List<Pair<String, String>> {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
    val ram = if (mem.totalMem > 0) {
        "总 ${formatCapacity(mem.totalMem)} · 可用 ${formatCapacity(mem.availMem)}"
    } else "未知"
    val storage = runCatching {
        val stat = StatFs(Environment.getDataDirectory().path)
        "总 ${formatCapacity(stat.totalBytes)} · 可用 ${formatCapacity(stat.availableBytes)}"
    }.getOrDefault("未知")
    val soc = if (Build.VERSION.SDK_INT >= 31) {
        joinKnown(listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL), " ")
    } else null
    val cpu = joinKnown(
        listOf(
            soc?.takeIf { it != "未知" } ?: Build.HARDWARE,
            "${Runtime.getRuntime().availableProcessors()} 核",
            Build.SUPPORTED_ABIS.firstOrNull(),
        ),
    )
    val board = joinKnown(
        listOf(
            Build.BOARD,
            Build.HARDWARE?.takeIf { it != Build.BOARD },
        ),
    )
    return listOf(
        "型号" to joinKnown(listOf(Build.MANUFACTURER, Build.MODEL), " "),
        "主板" to board,
        "CPU" to cpu,
        // GPU 行在界面层异步插入 CPU 之后（离屏 EGL 后台读）。
        "安卓版本" to "Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）",
        "内存" to ram,
        "储存" to storage,
    )
}

/** 显示屏信息：分辨率/刷新率/尺寸估算/HDR，全部系统读回，读不到显示未知。
 *  面板厂商/代码只在系统属性里真有值时才显示一行，绝不编。 */
private fun displayInfoLines(context: Context): List<Pair<String, String>> {
    val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    @Suppress("DEPRECATION")
    val display = wm?.defaultDisplay
    val metrics = DisplayMetrics()
    @Suppress("DEPRECATION")
    display?.getRealMetrics(metrics)
    val realSize = Point().also { display?.getRealSize(it) }
    val mode = runCatching { display?.mode }.getOrNull()
    val physW = mode?.physicalWidth?.takeIf { it > 0 } ?: realSize.x
    val physH = mode?.physicalHeight?.takeIf { it > 0 } ?: realSize.y
    val resolution = if (physW > 0 && physH > 0) "${physW}×${physH}" else "未知"
    val currentHz = (mode?.refreshRate ?: display?.refreshRate ?: 0f)
    val supportedHz = runCatching {
        display?.supportedModes?.map { kotlin.math.round(it.refreshRate).toInt() }
            ?.filter { it > 0 }?.distinct()?.sorted().orEmpty()
    }.getOrDefault(emptyList())
    val refresh = when {
        currentHz > 0 && supportedHz.isNotEmpty() ->
            "当前 ${kotlin.math.round(currentHz)}Hz · 支持 ${supportedHz.joinToString("/") { "${it}Hz" }}"
        currentHz > 0 -> "当前 ${kotlin.math.round(currentHz)}Hz"
        else -> "未知"
    }
    val sizeInch = if (metrics.xdpi > 0 && metrics.ydpi > 0 && physW > 0 && physH > 0) {
        val wIn = physW / metrics.xdpi
        val hIn = physH / metrics.ydpi
        kotlin.math.sqrt(wIn * wIn + hIn * hIn)
    } else 0f
    val screenSize = if (sizeInch in 5f..120f) {
        "约 ${kotlin.math.round(sizeInch)} 英寸（估算）"
    } else "未知"
    val hdr = if (Build.VERSION.SDK_INT >= 24) {
        runCatching {
            val types = display?.hdrCapabilities?.supportedHdrTypes?.toList().orEmpty()
            val names = types.map {
                when (it) {
                    1 -> "Dolby Vision"
                    2 -> "HDR10"
                    3 -> "HLG"
                    4 -> "HDR10+"
                    else -> "类型$it"
                }
            }
            if (names.isEmpty()) "SDR（不支持HDR）" else names.joinToString(" / ")
        }.getOrDefault("未知（读取失败）")
    } else "未知（安卓6无法读取）"
    val lines = mutableListOf(
        "分辨率" to resolution,
        "刷新率" to refresh,
        "屏幕尺寸" to screenSize,
        "显示类型" to hdr,
    )
    panelProperty()?.let { lines += "面板" to it }
    return lines
}

/** 试读面板相关系统属性（厂商偶尔写入）；无真实值返回 null 不显示。 */
private fun panelProperty(): String? {
    val keys = listOf(
        "ro.panel.name", "ro.vendor.panel.name", "ro.boot.panel",
        "ro.lcd.panel", "ro.vendor.lcd.panel", "persist.vendor.lcd.panel",
        "ro.display.panel", "ro.vendor.display.panel",
    )
    val get = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("get", String::class.java)
    }.getOrNull() ?: return null
    for (k in keys) {
        val v = runCatching { get.invoke(null, k) as? String }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() && it != "unknown" }
        if (v != null) return v
    }
    return null
}

/** GPU 渲染器/厂商字符串缓存：进程内只读一次。 */
private object GpuInfoCache {
    @Volatile var value: String? = null
}

/** 离屏 EGL 上下文读 GL_RENDERER/VENDOR（1×1 pbuffer，不碰窗口和
 *  mpv/Media3 的渲染）。在后台线程调；任何一步失败返回带 OpenGL ES
 *  版本的兜底串，绝不抛。 */
private fun readGpuInfo(context: Context): String {
    GpuInfoCache.value?.let { return it }
    val esVersion = runCatching {
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.deviceConfigurationInfo?.glEsVersion
    }.getOrNull()
    val result = runCatching {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1))
        try {
            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    display, configAttribs, 0, configs, 0, 1, numConfigs, 0,
                ) && numConfigs[0] > 0,
            )
            val config = configs[0] ?: error("no EGL config")
            val surface = EGL14.eglCreatePbufferSurface(
                display, config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
            )
            check(surface != EGL14.EGL_NO_SURFACE)
            try {
                val eglContext = EGL14.eglCreateContext(
                    display, config, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
                )
                check(eglContext != EGL14.EGL_NO_CONTEXT)
                try {
                    check(EGL14.eglMakeCurrent(display, surface, surface, eglContext))
                    val renderer = GLES20.glGetString(GLES20.GL_RENDERER)
                    val vendor = GLES20.glGetString(GLES20.GL_VENDOR)
                    joinKnown(
                        listOf(
                            renderer,
                            vendor?.takeIf { renderer == null || !renderer.contains(it) },
                            esVersion?.let { "OpenGL ES $it" },
                        ),
                    )
                } finally {
                    EGL14.eglMakeCurrent(
                        display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT,
                    )
                    EGL14.eglDestroyContext(display, eglContext)
                }
            } finally {
                EGL14.eglDestroySurface(display, surface)
            }
        } finally {
            EGL14.eglTerminate(display)
        }
    }.getOrElse {
        esVersion?.let { v -> "未知 · OpenGL ES $v" } ?: "未知"
    }
    GpuInfoCache.value = result
    return result
}

/** 4. 设置页：左栏分类 + 右侧面板（与定稿图一致）。 */
@Composable
fun SettingsScreen(vm: IptvViewModel) {
    val categories = vm.settingsCategories
    // 状态下标导航（2026-12-08）：分类下标和右面板焦点全在 ViewModel 里，
    // 左栏上下选分类、OK 进入；右面板上下选行、OK/左右执行。不再靠 Compose 焦点。
    val categoryIndex by vm.settingsCategoryIndex.collectAsState()
    val panelFocused by vm.settingsPanelFocus.collectAsState()
    val selected = categories.getOrElse(categoryIndex) { categories[0] }
    val context = LocalContext.current
    val nowMillis by vm.nowMillis.collectAsState()

    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "设置", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Text(text = fmtDateLabel(nowMillis), color = IptvColors.Muted, fontSize = 20.sp)
                Spacer(Modifier.width(12.dp))
                Text(text = fmtClock(nowMillis), color = Color.White, fontSize = 26.sp)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 48.dp),
            ) {
                // 左栏
                Column(Modifier.width(420.dp)) {
                    categories.forEachIndexed { index, cat ->
                        val highlighted = !panelFocused && index == categoryIndex
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    vm.settingsMoveCategory(index - categoryIndex, categories.size)
                                    if (cat == "直播源&节目源管理") vm.goTo(Screen.SOURCES)
                                    if (cat == "EPG 管理") vm.goTo(Screen.EPG_SETTINGS)
                                }
                                .dSlashFocus(highlighted)
                                .background(
                                    if (selected == cat) Color.White.copy(alpha = 0.20f)
                                    else Color.White.copy(alpha = 0.07f),
                                    RoundedCornerShape(14.dp),
                                )
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = cat,
                                    color = Color.White,
                                    fontSize = 22.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(text = "›", color = IptvColors.Cyan, fontSize = 22.sp)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                }
                Spacer(Modifier.width(32.dp))
                // 关于本机遥控滚动：信息行也进遥控行列，下键逐段滑到
                // 显示屏/备份/退出，上键滑回；触控滑动不变。
                val aboutScrollState = rememberScrollState()
                // 右侧面板
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .sheerPanel(22)
                        .padding(28.dp)
                ) {
                    when (selected) {
                        "播放设置" -> PlaybackSettingsPanel(vm)
                        "台标管理" -> ChannelManagePanel(vm)
                        "清除缓存" -> {
                            // “当前占用”算缓存目录 + 节目单文件（all.xml.gz + cache.json），
                            // 清完要重算，不然界面上的数字一直不变。
                            val epgDir = File(context.filesDir, "epg")
                            var size by remember { mutableStateOf(cacheSize(context.cacheDir) + cacheSize(epgDir)) }
                            Text(text = "清除缓存", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(16.dp))
                            Text(text = "当前占用 ${formatSize(size)}", color = IptvColors.Muted, fontSize = 18.sp)
                            Spacer(Modifier.height(20.dp))
                            // 右面板只有一行：下标 0，焦点在右面板时高亮。
                            val rowIndex by vm.settingsRowIndex.collectAsState()
                            SideEffect {
                                vm.setSettingsRows(
                                    listOf(
                                        IptvViewModel.PanelRowAction(
                                            onActivate = {
                                                context.cacheDir?.deleteRecursively()
                                                vm.clearEpgCache()
                                                size = cacheSize(context.cacheDir) + cacheSize(epgDir)
                                            },
                                            // 一键清理是操作行：左右不重复触发，只有 OK 才执行。
                                            onCycle = {},
                                        )
                                    )
                                )
                            }
                            RowButton("一键清理", highlighted = panelFocused && rowIndex == 0) {
                                context.cacheDir?.deleteRecursively()
                                vm.clearEpgCache()
                                size = cacheSize(context.cacheDir) + cacheSize(epgDir)
                            }
                        }
                        "关于本机" -> Column(
                            Modifier.fillMaxSize().verticalScroll(aboutScrollState),
                        ) {
                            Text(text = "关于本机", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(12.dp))
                            // 顺序：型号/主板/CPU/GPU/安卓版本/内存/储存，
                            // 下面显示屏：分辨率/刷新率/屏幕尺寸/HDR。
                            // 设备信息打开页面算一次；GPU 离屏 EGL 后台读。
                            val deviceLines = remember(context) { deviceInfoLines(context) }
                            var gpuInfo by remember { mutableStateOf(GpuInfoCache.value ?: "读取中…") }
                            LaunchedEffect(Unit) {
                                if (GpuInfoCache.value == null) {
                                    gpuInfo = withContext(Dispatchers.Default) {
                                        readGpuInfo(context)
                                    }
                                }
                            }
                            deviceLines.forEach { (k, v) ->
                                AboutLine(k, v)
                                if (k == "CPU") AboutLine("GPU", gpuInfo)
                            }
                            Spacer(Modifier.height(14.dp))
                            Text(text = "显示屏", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(8.dp))
                            val displayLines = remember(context) { displayInfoLines(context) }
                            displayLines.forEach { (k, v) -> AboutLine(k, v) }
                            Spacer(Modifier.height(14.dp))
                            AboutLine("App 版本", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                            AboutLine("播放器", "mpv 0.1.12（默认）/ Media3 1.11.1")
                            Spacer(Modifier.height(14.dp))
                            Text(text = "设置备份", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(8.dp))
                            val scope = androidx.compose.runtime.rememberCoroutineScope()
                            // 导入弹窗开关放 ViewModel（settingsDialogOpen），Activity 才能在
                            // dispatch 里拦住透传到底下行的方向键/OK。
                            val showImport by vm.settingsDialogOpen.collectAsState()
                            val rowIndex by vm.settingsRowIndex.collectAsState()
                            // 备份导出/导入走文件（SAF），不再用分享文本/粘贴 JSON：
                            // 电视上分享面板没有接收 App、遥控也粘贴不了，等于
                            // 备份还原都用不了。SAF 免存储权限；电视没有系统
                            // 文件选择器时兜底写/读 App 外部 backup 目录。
                            var pendingExportJson by remember { mutableStateOf<String?>(null) }
                            val exportLauncher = rememberLauncherForActivityResult(
                                ActivityResultContracts.CreateDocument("application/json"),
                            ) { uri ->
                                val json = pendingExportJson
                                pendingExportJson = null
                                if (uri == null || json == null) {
                                    if (json != null) vm.showStatus("已取消导出")
                                    return@rememberLauncherForActivityResult
                                }
                                scope.launch(Dispatchers.IO) {
                                    val ok = runCatching {
                                        context.contentResolver.openOutputStream(uri)
                                            ?.use { it.write(json.toByteArray()) }
                                            ?: error("打不开目标文件")
                                    }.isSuccess
                                    withContext(Dispatchers.Main) {
                                        vm.showStatus(
                                            if (ok) "备份已导出" else "导出失败，换个位置再试",
                                        )
                                    }
                                }
                            }
                            fun doExport() {
                                scope.launch {
                                    val json = runCatching { vm.exportBackup() }.getOrElse {
                                        vm.showStatus("导出失败：${it.message ?: "未知错误"}")
                                        return@launch
                                    }
                                    pendingExportJson = json
                                    try {
                                        exportLauncher.launch(backupFileName())
                                    } catch (e: ActivityNotFoundException) {
                                        // 电视无 DocumentsUI：写兜底目录并报路径。
                                        pendingExportJson = null
                                        val file = withContext(Dispatchers.IO) {
                                            writeBackupFallback(context, json)
                                        }
                                        vm.showStatus(
                                            if (file != null) "备份已导出到 ${file.absolutePath}"
                                            else "导出失败：写不了文件",
                                        )
                                    }
                                }
                            }
                            fun doImportJson(json: String, sourceName: String) {
                                scope.launch {
                                    val ok = runCatching { vm.importBackup(json) }.isSuccess
                                    vm.showStatus(
                                        if (ok) "备份已还原（$sourceName）"
                                        else "导入失败，备份格式不正确",
                                    )
                                }
                            }
                            val importLauncher = rememberLauncherForActivityResult(
                                ActivityResultContracts.OpenDocument(),
                            ) { uri ->
                                if (uri == null) return@rememberLauncherForActivityResult
                                scope.launch(Dispatchers.IO) {
                                    val json = runCatching {
                                        context.contentResolver.openInputStream(uri)
                                            ?.bufferedReader()?.use { r ->
                                                val s = r.readText()
                                                if (s.length > 10 * 1024 * 1024) null else s
                                            }
                                    }.getOrNull()
                                    withContext(Dispatchers.Main) {
                                        if (json.isNullOrBlank()) {
                                            vm.showStatus("导入失败：读不到这个文件")
                                        } else {
                                            doImportJson(json, "所选文件")
                                        }
                                    }
                                }
                            }
                            fun doImport() {
                                try {
                                    importLauncher.launch(
                                        arrayOf("application/json", "text/plain", "*/*"),
                                    )
                                } catch (e: ActivityNotFoundException) {
                                    // 电视无 DocumentsUI：自动找已知位置最新备份；
                                    // 找不到才开粘贴弹窗（手机可用）。
                                    scope.launch(Dispatchers.IO) {
                                        val file = newestBackupFile(context)
                                        val json = file?.let {
                                            runCatching {
                                                if (it.length() > 10L * 1024 * 1024) null else it.readText()
                                            }.getOrNull()
                                        }
                                        withContext(Dispatchers.Main) {
                                            if (file != null && !json.isNullOrBlank()) {
                                                doImportJson(json, file.name)
                                            } else {
                                                vm.showStatus("没找到备份文件，把备份 json 放到 Download 或 App 的 backup 目录再试")
                                                vm.setSettingsDialogOpen(true)
                                            }
                                        }
                                    }
                                }
                            }
                            // 遥控行：0 设备信息、1 显示屏（只滚动不操作），
                            // 2 导出、3 导入、4 退出。滚动跟随行号。
                            LaunchedEffect(panelFocused, rowIndex) {
                                if (panelFocused) {
                                    val max = aboutScrollState.maxValue
                                    val target = when (rowIndex) {
                                        0 -> 0
                                        1 -> max / 2
                                        else -> max
                                    }
                                    aboutScrollState.animateScrollTo(target)
                                }
                            }
                            SideEffect {
                                vm.setSettingsRows(
                                    listOf(
                                        IptvViewModel.PanelRowAction(onActivate = {}, onCycle = {}),
                                        IptvViewModel.PanelRowAction(onActivate = {}, onCycle = {}),
                                        IptvViewModel.PanelRowAction(
                                            onActivate = { doExport() },
                                            // 导出是操作行：左右不重复触发，只有 OK 才执行。
                                            onCycle = {},
                                        ),
                                        IptvViewModel.PanelRowAction(
                                            onActivate = { doImport() },
                                            // 导入是操作行：左右不重复打开弹窗，只有 OK 才执行。
                                            onCycle = {},
                                        ),
                                        IptvViewModel.PanelRowAction(
                                            // 退出 App 是危险操作：左右不触发，只有 OK 才执行。
                                            onActivate = { (context as? Activity)?.finish() },
                                            onCycle = {},
                                        ),
                                    )
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                RowButton("导出设置备份", highlighted = panelFocused && rowIndex == 2) { doExport() }
                                RowButton("导入设置备份", highlighted = panelFocused && rowIndex == 3) { doImport() }
                            }
                            if (showImport) {
                                ImportBackupDialog(
                                    onImport = { json ->
                                        scope.launch {
                                            // 导入失败不要静默关弹窗：弹一句错误提示，弹窗留着让用户改了再试。
                                            val ok = runCatching { vm.importBackup(json) }.isSuccess
                                            if (ok) vm.setSettingsDialogOpen(false)
                                            else vm.showStatus("导入失败，备份格式不正确")
                                        }
                                    },
                                    onCancel = { vm.setSettingsDialogOpen(false) },
                                )
                            }
                            Spacer(Modifier.height(20.dp))
                            RowButton("退出 App", danger = true, highlighted = panelFocused && rowIndex == 4) {
                                (context as? Activity)?.finish()
                            }
                        }
                        else -> {
                            Text(text = selected, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(16.dp))
                            Text(text = "点一下打开对应页面", color = IptvColors.Muted, fontSize = 18.sp)
                        }
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(text = "↑↓ 选设置项", color = IptvColors.Dim, fontSize = 15.sp)
                Text(text = "OK 切换 / 进入", color = IptvColors.Dim, fontSize = 15.sp)
                Text(text = "返回 退出", color = IptvColors.Dim, fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun AboutLine(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(text = k, color = IptvColors.Muted, fontSize = 18.sp, modifier = Modifier.width(140.dp))
        Text(text = v, color = Color.White, fontSize = 18.sp)
    }
}

@Composable
private fun PlaybackSettingsPanel(vm: IptvViewModel) {
    val autoResume by vm.autoResume.collectAsState()
    val digitSwitch by vm.digitSwitch.collectAsState()
    val autoReconnect by vm.autoReconnect.collectAsState()
    val backToPrev by vm.backToPrev.collectAsState()
    val showChannelNumbers by vm.showChannelNumbers.collectAsState()
    val showLogo by vm.showLogo.collectAsState()
    val maskStrength by vm.maskStrength.collectAsState()
    val focusHighlightAlpha by vm.focusHighlightAlpha.collectAsState()
    val unfocusedHighlightScale by vm.unfocusedHighlightScale.collectAsState()
    val uiScalePercent by vm.uiScalePercent.collectAsState()
    val aspect by vm.aspect.collectAsState()
    val engine by vm.engine.collectAsState()
    // 状态下标导航（2026-12-08）：9 行动作注册到 ViewModel，Activity 按下标调；
    // 高亮按下标画，不再靠 Compose 焦点。
    val rowIndex by vm.settingsRowIndex.collectAsState()
    val panelFocused by vm.settingsPanelFocus.collectAsState()
    fun hl(i: Int) = panelFocused && rowIndex == i
    val maskOptions = listOf(45, 55, 70, 85, 100)
    val maskIdx = maskOptions.indexOf(maskStrength).takeIf { it >= 0 } ?: 2
    fun cycleMask(delta: Int) {
        vm.setMaskStrength(maskOptions[(maskIdx + delta + maskOptions.size) % maskOptions.size])
    }
    // 高亮滑动条（2026-12-10）：聚焦 alpha 0–30（2% 一档，默认 8，即现在的值），
    // 非聚焦倍率 ×10：5–30（0.5×–3.0×，0.1× 一档，默认 10 = 1.0×，即现在的值）。
    // 滑动条不循环，到头就停住，不像档位那样绕回。
    fun cycleFocusHighlight(delta: Int) {
        vm.setFocusHighlightAlpha((focusHighlightAlpha + delta * 2).coerceIn(0, 30))
    }
    fun cycleUnfocusedHighlight(delta: Int) {
        vm.setUnfocusedHighlightScale((unfocusedHighlightScale + delta).coerceIn(5, 30))
    }
    // 界面大小滑动条（2026-12-10）：50–100（0.5–1.0 倍，5% 一档，默认 75 = 0.75 倍）。
    fun cycleUiScale(delta: Int) {
        vm.setUiScalePercent((uiScalePercent + delta * 5).coerceIn(50, 100))
    }
    // 滑动条下面显示的当前值：界面大小 "0.75倍"，非聚焦倍率 "1.0×"。
    fun uiScaleText(p: Int): String {
        if (p == 100) return "1.0倍"
        val f = (p % 100).toString().padStart(2, '0').trimEnd('0')
        return "0.${f}倍"
    }
    fun multText(s10: Int): String = "${s10 / 10}.${s10 % 10}×"
    // 手机点按轨道 = 跳到点的那个位置（点左边往左调，点右边往右调），按档位取整。
    fun setFocusHighlightByFraction(f: Float) {
        val v = ((f * 30f) / 2).roundToInt() * 2
        vm.setFocusHighlightAlpha(v.coerceIn(0, 30))
    }
    fun setUnfocusedHighlightByFraction(f: Float) {
        val v = (f * 25f + 5).roundToInt()
        vm.setUnfocusedHighlightScale(v.coerceIn(5, 30))
    }
    fun setUiScaleByFraction(f: Float) {
        val v = ((f * 50f + 50) / 5).roundToInt() * 5
        vm.setUiScalePercent(v.coerceIn(50, 100))
    }
    val aspectOrder = listOf(
        AspectMode.ORIGINAL, AspectMode.FILL_16_9, AspectMode.RATIO_4_3, AspectMode.FILL, AspectMode.STRETCH,
    )
    val aspectIdx = aspectOrder.indexOf(aspect).takeIf { it >= 0 } ?: 0
    fun cycleAspect(delta: Int) {
        vm.setAspect(aspectOrder[(aspectIdx + delta + aspectOrder.size) % aspectOrder.size])
    }
    fun toggleEngine() {
        vm.setEngine(if (engine == Engine.MEDIA3) Engine.MPV else Engine.MEDIA3)
    }
    SideEffect {
        vm.setSettingsRows(
            listOf(
                IptvViewModel.PanelRowAction(onActivate = { vm.setAutoResume(!autoResume) }),
                IptvViewModel.PanelRowAction(onActivate = { vm.setDigitSwitch(!digitSwitch) }),
                IptvViewModel.PanelRowAction(onActivate = { vm.setAutoReconnect(!autoReconnect) }),
                IptvViewModel.PanelRowAction(onActivate = { vm.setBackToPrev(!backToPrev) }),
                IptvViewModel.PanelRowAction(onActivate = { vm.setShowChannelNumbers(!showChannelNumbers) }),
                IptvViewModel.PanelRowAction(onActivate = { vm.setShowLogo(!showLogo) }),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleMask(1) },
                    onCycle = { cycleMask(it) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleFocusHighlight(1) },
                    onCycle = { cycleFocusHighlight(it) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleUnfocusedHighlight(1) },
                    onCycle = { cycleUnfocusedHighlight(it) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleUiScale(1) },
                    onCycle = { cycleUiScale(it) },
                ),
                IptvViewModel.PanelRowAction(
                    onActivate = { cycleAspect(1) },
                    onCycle = { cycleAspect(it) },
                ),
                IptvViewModel.PanelRowAction(onActivate = { toggleEngine() }),
            )
        )
    }
    // 设置列表跟随焦点滚动（2026-12-10）：原来 Column + verticalScroll 只能靠手指拖，
    // 电视遥控按上下只改序号、不带动滚动，下面几行看不见；改成 LazyColumn，焦点到哪行就滚到哪行。
    val listState = rememberLazyListState()
    LaunchedEffect(rowIndex) {
        listState.scrollToItem(rowIndex)
    }
    Column(Modifier.fillMaxSize()) {
        Text(text = "播放设置", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            item { ToggleRow("打开播上次频道", "不用每次重新找台", autoResume, hl(0)) { vm.setAutoResume(!autoResume) } }
            item { ToggleRow("数字键换台", "按遥控器数字直接跳频道", digitSwitch, hl(1)) { vm.setDigitSwitch(!digitSwitch) } }
            item { ToggleRow("断网自动重连", "网络闪断后自己恢复", autoReconnect, hl(2)) { vm.setAutoReconnect(!autoReconnect) } }
            item { ToggleRow("返回键回上个频道", "两个台来回看", backToPrev, hl(3)) { vm.setBackToPrev(!backToPrev) } }
            item { ToggleRow("显示频道号", "关掉后，频道列表的序号、信息栏大号、主菜单分组里的频道数都隐藏", showChannelNumbers, hl(4)) { vm.setShowChannelNumbers(!showChannelNumbers) } }
            item { ToggleRow("显示台标", "关掉后，信息栏和频道列表都不显示台标图，只留频道名", showLogo, hl(5)) { vm.setShowLogo(!showLogo) } }
            item {
                CycleRow("遮罩强度", "主菜单背景遮罩，客厅亮环境用 70%，夜间用 45%–55%", "$maskStrength%", hl(6)) {
                    cycleMask(1)
                }
            }
            item {
                SliderRow(
                    "聚焦高亮", "主菜单选中的那行，电视上看着浅就往上加，默认 8%",
                    "当前 $focusHighlightAlpha%", focusHighlightAlpha / 30f, hl(7),
                ) { setFocusHighlightByFraction(it) }
            }
            item {
                SliderRow(
                    "非聚焦高亮", "主菜单没选中的行：当前分组、正在播的台，默认 1.0×",
                    "当前 ${multText(unfocusedHighlightScale)}", (unfocusedHighlightScale - 5) / 25f, hl(8),
                ) { setUnfocusedHighlightByFraction(it) }
            }
            item {
                SliderRow(
                    "界面大小", "界面整体大小，默认 0.75 倍，左右微调",
                    "当前 ${uiScaleText(uiScalePercent)}", (uiScalePercent - 50) / 50f, hl(9),
                ) { setUiScaleByFraction(it) }
            }
            item {
                CycleRow("画面比例", "老节目 4:3 的可以拉满屏；铺满裁掉黑边，拉伸直接拉满", aspect.label, hl(10)) {
                    cycleAspect(1)
                }
            }
            item {
                CycleRow("播放器", "默认 mpv，可切 Media3，都是最新版内核", if (engine == Engine.MEDIA3) "Media3" else "mpv", hl(11)) {
                    toggleEngine()
                }
            }
        }
    }
}

@Composable
private fun ChannelManagePanel(vm: IptvViewModel) {
    val favorites by vm.favorites.collectAsState()
    val channels by vm.channels.collectAsState()
    val logoSource by vm.logoSource.collectAsState()
    val favChannels = channels.filter { it.id in favorites }
    val status by vm.status.collectAsState()
    // 状态下标导航（2026-12-08）：行动作注册到 ViewModel，Activity 按下标调。
    val rowIndex by vm.settingsRowIndex.collectAsState()
    val panelFocused by vm.settingsPanelFocus.collectAsState()
    fun hl(i: Int) = panelFocused && rowIndex == i
    fun cycleLogoSource(delta: Int) {
        vm.setLogoSource(if (logoSource == "source") "folder" else "source")
    }
    // 收藏列表跟随焦点滚动（和播放设置面板一样），行多了高亮不会滚出可视区。
    // 行下标：0 台标来源、1 清除台标缓存、2 起是收藏频道。
    val listState = rememberLazyListState()
    LaunchedEffect(rowIndex) {
        if (rowIndex >= 2 && favChannels.isNotEmpty()) {
            listState.scrollToItem((rowIndex - 2).coerceIn(0, favChannels.size - 1))
        }
    }
    SideEffect {
        val rows = mutableListOf<IptvViewModel.PanelRowAction>()
        rows.add(
            IptvViewModel.PanelRowAction(
                onActivate = { cycleLogoSource(1) },
                onCycle = { cycleLogoSource(it) },
            )
        )
        rows.add(
            IptvViewModel.PanelRowAction(
                onActivate = { vm.clearLogoCache() },
                // 清缓存是操作行：左右不重复触发，只有 OK 才执行。
                onCycle = {},
            )
        )
        favChannels.forEach { ch ->
            rows.add(
                IptvViewModel.PanelRowAction(
                    onActivate = { vm.toggleFavorite(ch) },
                    // 取消收藏是破坏性操作：左右不触发，只有 OK 才执行。
                    onCycle = {},
                )
            )
        }
        vm.setSettingsRows(rows)
    }
    Text(text = "台标管理", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text(text = "在频道列表长按可以收藏 / 取消收藏；收藏的台置顶在“我的收藏”", color = IptvColors.Muted, fontSize = 17.sp)
    Spacer(Modifier.height(16.dp))
    // 台标来源：默认走 APK 里 assets/logos 文件夹（你往 APK 里加图，打开就显示）；
    // 切到“直播源台标”就只用源自带的 tvg-logo，节目单加载完后台预取进缓存。
    CycleRow(
        "台标来源",
        "自定义文件夹 = APK 里 assets/logos 的图（默认）；直播源台标 = 源自带的 tvg-logo",
        if (logoSource == "source") "直播源台标" else "自定义文件夹",
        hl(0),
    ) {
        cycleLogoSource(1)
    }
    Spacer(Modifier.height(8.dp))
    Text(
        text = "自定义文件夹位置：APK 里的 assets/logos。用文件管理器打开 APK，把台标图（湖南卫视.png 这种，按频道名命名）放进这个文件夹，装好就显示，不用在 App 里选。",
        color = IptvColors.Muted, fontSize = 17.sp,
    )
    Spacer(Modifier.height(12.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RowButton("清除台标缓存", highlighted = hl(1)) { vm.clearLogoCache() }
        Text(text = "只清 App 自己的缓存，不删你手机原文件夹里的图", color = IptvColors.Muted, fontSize = 16.sp, modifier = Modifier.weight(1f))
    }
    status?.let {
        Spacer(Modifier.height(8.dp))
        Text(text = it, color = IptvColors.Muted, fontSize = 17.sp)
    }
    Spacer(Modifier.height(16.dp))
    if (favChannels.isEmpty()) {
        Text(text = "还没有收藏的频道", color = IptvColors.Dim, fontSize = 18.sp)
    } else {
        // 列表必须给高度约束：直接放在 Column 里不给高度，
        // 有收藏时量测会抛 IllegalStateException 直接闪退。
        // 这里不用 weight（1f）——本面板没有自己的 Column 包裹，
        // weight 是 ColumnScope 的方法，在这里解析不到；用 fillMaxHeight
        // 拿父 Column 剩下的有限高度，效果一样。
        LazyColumn(state = listState, modifier = Modifier.fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(favChannels.size, key = { favChannels[it].id }) { index ->
                val ch = favChannels[index]
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = "❤️ ${ch.name}", color = Color.White, fontSize = 20.sp, modifier = Modifier.weight(1f))
                    RowButton("取消收藏", highlighted = hl(2 + index)) { vm.toggleFavorite(ch) }
                }
            }
        }
    }
}

/** 5. 源管理页：直播源 / EPG 源两个列表，都可以切换、添加。 */
@Composable
fun SourcesScreen(vm: IptvViewModel) {
    var tab by remember { mutableStateOf(0) } // 0 直播源，1 EPG 源
    val playlistSources by vm.playlistSources.collectAsState()
    val epgSources by vm.epgSources.collectAsState()
    // 添加地址弹窗开关放 ViewModel（settingsDialogOpen），Activity 才能在
    // dispatch 里拦住透传到底下行的方向键/OK。
    val showAdd by vm.settingsDialogOpen.collectAsState()
    val nowMillis by vm.nowMillis.collectAsState()
    // 直播源本地文件选择器：点开系统文件，一步一步挑 TXT/M3U，选好拷到 App 自己目录当源。
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pickMsg by remember { mutableStateOf<String?>(null) }
    var isRefreshingEpg by remember { mutableStateOf(false) }
    val playlistPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val result = copyPlaylistFromUri(context, uri)
            withContext(Dispatchers.Main) {
                if (result != null) {
                    val (name, path) = result
                    val entry = SourceEntry(
                        UUID.randomUUID().toString(), name, path, SourceKind.PLAYLIST,
                    )
                    vm.savePlaylistSources(listOf(entry) + playlistSources)
                    vm.loadPlaylist()
                    pickMsg = "已添加本地直播源：$name"
                } else {
                    pickMsg = "只认 .txt / .m3u / .m3u8 直播源文件，换一个试试"
                }
            }
        }
    }

    // 状态下标导航（2026-12-08）：上排按钮 + 源列表按下标排成一行，上下选、OK 执行。
    val rowIndex by vm.settingsRowIndex.collectAsState()
    val list = if (tab == 0) playlistSources else epgSources
    // 上排按钮数：tab0 有“选择本地文件”，tab1 没有。
    val topCount = if (tab == 0) 5 else 4
    fun hl(i: Int) = rowIndex == i
    fun activateSource(src: SourceEntry) {
        if (tab == 0) {
            val reordered = listOf(src) + list.filter { it.id != src.id }
            vm.savePlaylistSources(reordered)
            vm.loadPlaylist()
        } else {
            val reordered = listOf(src) + list.filter { it.id != src.id }
            vm.saveEpgSources(reordered)
        }
    }
    // “更新全部”：直播源页重载直播源；EPG 源页刷新节目单（原来两页都只调
    // loadPlaylist，EPG 页点了节目单一点没动）。刷新结果走 pickMsg 显示，
    // 不走 showStatus（成功文案含“节目单已更新”，状态条会静默清掉不显示）。
    fun updateAll() {
        if (tab == 0) {
            vm.loadPlaylist()
            return
        }
        if (isRefreshingEpg) return
        isRefreshingEpg = true
        pickMsg = "正在更新节目单…"
        vm.refreshXmltv { msg ->
            pickMsg = msg
            isRefreshingEpg = false
        }
    }
    SideEffect {
        val rows = mutableListOf<IptvViewModel.PanelRowAction>()
        // 上排按钮都是操作行：左右不重复触发，只有 OK 才执行。
        rows.add(IptvViewModel.PanelRowAction(onActivate = { tab = 0 }, onCycle = {}))
        rows.add(IptvViewModel.PanelRowAction(onActivate = { tab = 1 }, onCycle = {}))
        if (tab == 0) {
            rows.add(IptvViewModel.PanelRowAction(onActivate = { playlistPicker.launch(arrayOf("*/*")) }, onCycle = {}))
        }
        rows.add(IptvViewModel.PanelRowAction(onActivate = { vm.setSettingsDialogOpen(true) }, onCycle = {}))
        rows.add(IptvViewModel.PanelRowAction(onActivate = { updateAll() }, onCycle = {}))
        list.forEach { src ->
            rows.add(
                IptvViewModel.PanelRowAction(
                    // 源列表左右不切换，只有 OK 才切换当前源，免得左右误触换源。
                    onActivate = { activateSource(src) },
                    onCycle = {},
                )
            )
        }
        vm.setSettingsRows(rows)
    }
    val listState = rememberLazyListState()
    LaunchedEffect(rowIndex) {
        if (rowIndex >= topCount && list.isNotEmpty()) {
            listState.scrollToItem((rowIndex - topCount).coerceIn(0, list.size - 1))
        }
    }

    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "源管理", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(12.dp))
                Text(text = "· 直播源 / EPG 切换", color = IptvColors.Muted, fontSize = 20.sp)
                Spacer(Modifier.weight(1f))
                Text(text = fmtClock(nowMillis), color = Color.White, fontSize = 26.sp)
            }
            Row(
                Modifier.padding(horizontal = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                RowButton(if (tab == 0) "● 直播源" else "直播源", highlighted = hl(0)) { tab = 0 }
                RowButton(if (tab == 1) "● EPG 源" else "EPG 源", highlighted = hl(1)) { tab = 1 }
                Spacer(Modifier.weight(1f))
                if (tab == 0) RowButton("选择本地文件", highlighted = hl(2)) { playlistPicker.launch(arrayOf("*/*")) }
                RowButton("＋  添加地址", highlighted = hl(if (tab == 0) 3 else 2)) { vm.setSettingsDialogOpen(true) }
                RowButton("更新全部", highlighted = hl(if (tab == 0) 4 else 3)) { updateAll() }
            }
            pickMsg?.let {
                Text(
                    text = it,
                    color = IptvColors.Muted,
                    fontSize = 17.sp,
                    modifier = Modifier.padding(horizontal = 48.dp),
                )
                Spacer(Modifier.height(8.dp))
            }
            Spacer(Modifier.height(16.dp))
            if (list.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (tab == 0) "还没加直播源：点“添加地址”，支持 URL 或本地 TXT/M3U 文件" else "还没加 EPG 源",
                        color = IptvColors.Muted,
                        fontSize = 18.sp,
                    )
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 48.dp),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // 复合 key：导入备份会带进重复的源 id，只用 id 作 key 会
                    // 重复 key 崩溃；带 url+下标保证唯一，显示和操作不变。
                    items(list.size, key = { "${list[it].id}_${list[it].url}_$it" }) { index ->
                        val src = list[index]
                        SourceRow(
                            src = src,
                            isActive = list.firstOrNull()?.id == src.id,
                            highlighted = hl(topCount + index),
                            onActivate = { activateSource(src) },
                            onDelete = {
                                if (tab == 0) {
                                    vm.savePlaylistSources(list.filter { it.id != src.id })
                                    // 删掉正在用的源也要立刻重载，不然列表还停在已删的源上。
                                    vm.loadPlaylist()
                                } else vm.saveEpgSources(list.filter { it.id != src.id })
                            },
                        )
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(text = "↑↓ 选源", color = IptvColors.Dim, fontSize = 15.sp)
                Text(text = "OK 切换当前源", color = IptvColors.Dim, fontSize = 15.sp)
                Text(text = "返回 退出", color = IptvColors.Dim, fontSize = 15.sp)
            }
        }
        if (showAdd) {
            AddSourceDialog(
                kind = if (tab == 0) SourceKind.PLAYLIST else SourceKind.EPG_XMLTV,
                onSave = { name, url ->
                    val entry = SourceEntry(UUID.randomUUID().toString(), name, url, if (tab == 0) SourceKind.PLAYLIST else SourceKind.EPG_XMLTV)
                    if (tab == 0) {
                        vm.savePlaylistSources(listOf(entry) + playlistSources)
                        vm.loadPlaylist()
                    } else {
                        vm.saveEpgSources(listOf(entry) + epgSources)
                    }
                    vm.setSettingsDialogOpen(false)
                },
                onCancel = { vm.setSettingsDialogOpen(false) },
            )
        }
    }
}

@Composable
private fun SourceRow(src: SourceEntry, isActive: Boolean, highlighted: Boolean = false, onActivate: () -> Unit, onDelete: () -> Unit) {
    // 状态下标高亮（2026-12-08）：不再靠 Compose 焦点，按下标画；遥控由 Activity 按下标办。
    // 删除只留给点按（触摸），遥控 OK 只做切换当前源。
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onActivate() }
            .dSlashFocus(highlighted)
            .sheerPanel(16)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = src.name, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                if (isActive) {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "当前使用",
                        color = Color(6, 12, 18),
                        fontSize = 15.sp,
                        modifier = Modifier
                            .background(IptvColors.Cyan, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                text = src.url,
                color = IptvColors.Muted,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (src.channelCount > 0) {
                Text(text = "${src.channelCount} 个频道", color = IptvColors.Dim, fontSize = 15.sp)
            }
        }
        RowButton("删除") { onDelete() }
    }
}

@Composable
private fun AddSourceDialog(kind: SourceKind, onSave: (String, String) -> Unit, onCancel: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.7f)
                .sheerPanel(22)
                .padding(32.dp)
        ) {
            Text(
                text = if (kind == SourceKind.PLAYLIST) "添加直播源" else "添加 EPG 源",
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(16.dp))
            Text(text = "名字", color = IptvColors.Muted, fontSize = 17.sp)
            BasicTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                    .padding(14.dp),
            ) { inner -> if (name.isEmpty()) Text("比如：默认直播源", color = IptvColors.Dim, fontSize = 18.sp) else inner() }
            Spacer(Modifier.height(12.dp))
            Text(text = "地址（URL 或本地文件路径）", color = IptvColors.Muted, fontSize = 17.sp)
            BasicTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                    .padding(14.dp),
            ) { inner -> if (url.isEmpty()) Text("https://… 或 /sdcard/xxx.txt", color = IptvColors.Dim, fontSize = 18.sp) else inner() }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RowButton("保存") { if (name.isNotBlank() && url.isNotBlank()) onSave(name.trim(), url.trim()) }
                RowButton("取消") { onCancel() }
            }
        }
    }
}

/** 7. EPG 设置：节目单来源、保存天数、更新。数字 id 不用手填，节目单文件里的频道名自动对上。 */@Composable
fun EpgSettingsScreen(vm: IptvViewModel) {
    val epgSources by vm.epgSources.collectAsState()
    val retention by vm.epgRetentionDays.collectAsState()
    val updateOnStart by vm.epgUpdateOnStart.collectAsState()
    val updateOnChange by vm.epgUpdateOnChange.collectAsState()
    val lastUpdate by vm.epgLastUpdate.collectAsState()
    var refreshMsg by remember { mutableStateOf<String?>(null) }
    var isRefreshing by remember { mutableStateOf(false) }
    val nowMillis by vm.nowMillis.collectAsState()

    // 状态下标导航（2026-12-08）：源列表 + 开关 + 按钮按下标排成一行，上下选、OK 执行。
    val rowIndex by vm.settingsRowIndex.collectAsState()
    fun hl(i: Int) = rowIndex == i
    fun cycleRetention(delta: Int) {
        val next = if (delta > 0) (if (retention >= 7L) 1L else retention + 1L)
        else (if (retention <= 1L) 7L else retention - 1L)
        vm.setEpgRetentionDays(next)
    }
    fun manualRefresh() {
        if (isRefreshing) return
        isRefreshing = true
        refreshMsg = "正在更新节目单，请稍候…"
        vm.refreshXmltv {
            refreshMsg = it
            isRefreshing = false
        }
    }
    SideEffect {
        val rows = mutableListOf<IptvViewModel.PanelRowAction>()
        epgSources.forEach { src ->
            rows.add(
                IptvViewModel.PanelRowAction(
                    // 源列表左右不切换，只有 OK 才切换当前源，免得左右误触换源。
                    onActivate = {
                        vm.saveEpgSources(listOf(src) + epgSources.filter { it.id != src.id })
                    },
                    onCycle = {},
                )
            )
        }
        rows.add(IptvViewModel.PanelRowAction(onActivate = { vm.setEpgUpdateOnStart(!updateOnStart) }))
        rows.add(IptvViewModel.PanelRowAction(onActivate = { vm.setEpgUpdateOnChange(!updateOnChange) }))
        rows.add(
            IptvViewModel.PanelRowAction(
                onActivate = { cycleRetention(1) },
                onCycle = { cycleRetention(it) },
            )
        )
        rows.add(
            IptvViewModel.PanelRowAction(
                onActivate = { manualRefresh() },
                // 手动更新是操作行：左右不重复触发，只有 OK 才执行。
                onCycle = {},
            )
        )
        rows.add(
            IptvViewModel.PanelRowAction(
                onActivate = { vm.clearEpgCache() },
                // 清除节目单是操作行：左右不重复触发，只有 OK 才执行。
                onCycle = {},
            )
        )
        vm.setSettingsRows(rows)
    }
    val listState = rememberLazyListState()
    LaunchedEffect(rowIndex) {
        // 源列表在上面，行下标超过源数就滚到对应位置；底下开关/按钮是最后
        // 一项（下标 = 源数 + 1），行下标到那儿也要滚过去，不然高亮在屏外。
        if (rowIndex < epgSources.size && epgSources.isNotEmpty()) {
            listState.scrollToItem(rowIndex.coerceIn(0, epgSources.size - 1))
        } else if (rowIndex >= epgSources.size) {
            listState.scrollToItem((epgSources.size + 1).coerceAtLeast(0))
        }
    }

    Box(Modifier.fillMaxSize()) {
        MenuScrim()
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "EPG 设置", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(12.dp))
                Text(text = "· 节目单来源", color = IptvColors.Muted, fontSize = 20.sp)
                Spacer(Modifier.weight(1f))
                Text(text = fmtClock(nowMillis), color = Color.White, fontSize = 26.sp)
            }
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 48.dp),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    Text(text = "节目单来源", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
                // 复合 key：同源管理页，导入的重复源 id 只用 id 作 key 会崩溃，
                // 带 url+下标保证唯一。
                items(epgSources.size, key = { "${epgSources[it].id}_${epgSources[it].url}_$it" }) { index ->
                    val src = epgSources[index]
                    SourceRow(src, isActive = epgSources.firstOrNull()?.id == src.id, highlighted = hl(index), onActivate = {
                        vm.saveEpgSources(listOf(src) + epgSources.filter { it.id != src.id })
                    }, onDelete = { vm.saveEpgSources(epgSources.filter { it.id != src.id }) })
                }
                item {
                    val base = epgSources.size
                    Spacer(Modifier.height(16.dp))
                    ToggleRow("启动时更新节目单", "打开 App 时下载一次全量节目单", updateOnStart, hl(base + 0)) { vm.setEpgUpdateOnStart(!updateOnStart) }
                    ToggleRow("换源时更新节目单", "切换 EPG 源后立即重新下载", updateOnChange, hl(base + 1)) { vm.setEpgUpdateOnChange(!updateOnChange) }
                    CycleRow("保存天数", "节目单在本地留几天", "$retention 天", hl(base + 2)) {
                        cycleRetention(1)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RowButton(if (isRefreshing) "正在更新…" else "手动更新", highlighted = hl(base + 3)) {
                            manualRefresh()
                        }
                        RowButton("清除节目单", highlighted = hl(base + 4)) { vm.clearEpgCache() }
                    }
                    if (refreshMsg != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(text = refreshMsg!!, color = IptvColors.Cyan, fontSize = 17.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = if (lastUpdate > 0) "上次更新：${fmtDateLabel(lastUpdate)} ${fmtClock(lastUpdate)}" else "还没更新过全量节目单",
                        color = IptvColors.Muted,
                        fontSize = 17.sp,
                    )
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(text = "↑↓ 选频道", color = IptvColors.Dim, fontSize = 15.sp)
                Text(text = "OK 绑定 / 切换来源", color = IptvColors.Dim, fontSize = 15.sp)
                Text(text = "返回 退出", color = IptvColors.Dim, fontSize = 15.sp)
            }
        }
    }
}

/** 导入设置备份：把之前导出的 JSON 文本粘贴进来恢复。 */
@Composable
private fun ImportBackupDialog(onImport: (String) -> Unit, onCancel: () -> Unit) {
    var json by remember { mutableStateOf("") }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.7f)
                .sheerPanel(22)
                .padding(32.dp)
        ) {
            Text(
                text = "导入设置备份",
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(16.dp))
            BasicTextField(
                value = json,
                onValueChange = { json = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                    .padding(14.dp),
            ) { inner ->
                if (json.isEmpty()) Text("粘贴之前导出的 JSON", color = IptvColors.Dim, fontSize = 18.sp) else inner()
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RowButton("导入") { if (json.isNotBlank()) onImport(json.trim()) }
                RowButton("取消") { onCancel() }
            }
        }
    }
}
