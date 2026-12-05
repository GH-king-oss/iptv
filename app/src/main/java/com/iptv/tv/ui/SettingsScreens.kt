package com.iptv.tv.ui

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.documentfile.provider.DocumentFile
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.iptv.tv.BuildConfig
import com.iptv.tv.data.AspectMode
import com.iptv.tv.data.Engine
import com.iptv.tv.data.EpgApiSource
import com.iptv.tv.data.SourceEntry
import com.iptv.tv.data.SourceKind
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.theme.MenuScrim
import com.iptv.tv.theme.dSlashFocus
import com.iptv.tv.theme.sheerPanel
import com.iptv.tv.util.fmtClock
import com.iptv.tv.util.fmtDateLabel
import java.io.File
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

private fun copyLogosFromTree(context: Context, treeUri: Uri): Int {
    return runCatching {
        val dir = File(context.filesDir, "logos").apply { mkdirs() }
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return 0
        var count = 0
        for (file in root.listFiles()) {
            if (!file.isFile) continue
            val name = file.name ?: continue
            val lower = name.lowercase()
            if (!(lower.endsWith(".png") || lower.endsWith(".jpg") ||
                    lower.endsWith(".jpeg") || lower.endsWith(".webp"))
            ) continue
            val out = File(dir, name)
            context.contentResolver.openInputStream(file.uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            count++
        }
        count
    }.getOrDefault(0)
}

@Composable
// 注意：onClick 必须放最后——Kotlin 的尾随 lambda 只认最后一个参数是函数，
// 之前 danger(Boolean) 放最后导致所有 RowButton("...") { } 调用都编不过。
private fun RowButton(label: String, danger: Boolean = false, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .dSlashFocus(focused)
            .background(
                if (danger) Color(255, 90, 90, 220)
                else if (focused) IptvColors.Cyan.copy(alpha = 0.85f)
                else Color.White.copy(alpha = 0.12f),
                RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = if (focused && !danger) Color(6, 12, 18) else Color.White,
            fontSize = 18.sp,
        )
    }
}

@Composable
private fun ToggleRow(name: String, desc: String, on: Boolean, onToggle: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onToggle() }
            .dSlashFocus(focused)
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
private fun CycleRow(name: String, desc: String, value: String, onCycle: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onCycle() }
            .dSlashFocus(focused)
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

private fun cacheSize(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0
    return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

/** 4. 设置页：左栏分类 + 右侧面板（与定稿图一致）。 */
@Composable
fun SettingsScreen(vm: IptvViewModel) {
    val categories = listOf("播放设置", "频道管理", "直播源管理", "EPG 管理", "清除缓存", "关于本机")
    var selected by remember { mutableStateOf("播放设置") }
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
                    categories.forEach { cat ->
                        var focused by remember { mutableStateOf(false) }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .focusable()
                                .onFocusChanged {
                                    focused = it.isFocused
                                    if (it.isFocused) selected = cat
                                }
                                .clickable {
                                    selected = cat
                                    if (cat == "直播源管理") vm.goTo(Screen.SOURCES)
                                    if (cat == "EPG 管理") vm.goTo(Screen.EPG_SETTINGS)
                                }
                                .dSlashFocus(focused)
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
                        "频道管理" -> ChannelManagePanel(vm)
                        "清除缓存" -> {
                            val size = remember { cacheSize(context.cacheDir) }
                            Text(text = "清除缓存", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(16.dp))
                            Text(text = "当前占用 ${formatSize(size)}", color = IptvColors.Muted, fontSize = 18.sp)
                            Spacer(Modifier.height(20.dp))
                            RowButton("一键清理") {
                                context.cacheDir?.deleteRecursively()
                                vm.clearEpgCache()
                            }
                        }
                        "关于本机" -> {
                            Text(text = "关于本机", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(16.dp))
                            AboutLine("App 版本", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                            AboutLine("播放器", "Media3 1.11.1（默认）/ mpv 0.1.12")
                            AboutLine("设备", "${Build.MANUFACTURER} ${Build.MODEL}")
                            AboutLine("系统", "Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
                            Spacer(Modifier.height(20.dp))
                            Text(text = "设置备份", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(8.dp))
                            val scope = androidx.compose.runtime.rememberCoroutineScope()
                            var showImport by remember { mutableStateOf(false) }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                RowButton("导出设置备份") {
                                    scope.launch {
                                        val json = vm.exportBackup()
                                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(android.content.Intent.EXTRA_TEXT, json)
                                        }
                                        context.startActivity(android.content.Intent.createChooser(send, "导出设置备份"))
                                    }
                                }
                                RowButton("导入设置备份") { showImport = true }
                            }
                            if (showImport) {
                                ImportBackupDialog(
                                    onImport = { json ->
                                        scope.launch {
                                            runCatching { vm.importBackup(json) }
                                            showImport = false
                                        }
                                    },
                                    onCancel = { showImport = false },
                                )
                            }
                            Spacer(Modifier.height(20.dp))
                            RowButton("退出 App", danger = true) {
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
    val aspect by vm.aspect.collectAsState()
    val engine by vm.engine.collectAsState()
    Text(text = "播放设置", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    ToggleRow("打开播上次频道", "不用每次重新找台", autoResume) { vm.setAutoResume(!autoResume) }
    ToggleRow("数字键换台", "按遥控器数字直接跳频道", digitSwitch) { vm.setDigitSwitch(!digitSwitch) }
    ToggleRow("断网自动重连", "网络闪断后自己恢复", autoReconnect) { vm.setAutoReconnect(!autoReconnect) }
    ToggleRow("返回键回上个频道", "两个台来回看", backToPrev) { vm.setBackToPrev(!backToPrev) }
    CycleRow("画面比例", "老节目 4:3 的可以拉满屏", aspect.label) {
        val next = when (aspect) {
            AspectMode.AUTO -> AspectMode.FILL_16_9
            AspectMode.FILL_16_9 -> AspectMode.RATIO_4_3
            AspectMode.RATIO_4_3 -> AspectMode.ORIGINAL
            AspectMode.ORIGINAL -> AspectMode.AUTO
        }
        vm.setAspect(next)
    }
    CycleRow("播放器", "Media3 默认，可切 mpv，都是最新版内核", if (engine == Engine.MEDIA3) "Media3" else "mpv") {
        vm.setEngine(if (engine == Engine.MEDIA3) Engine.MPV else Engine.MEDIA3)
    }
}

@Composable
private fun ChannelManagePanel(vm: IptvViewModel) {
    val favorites by vm.favorites.collectAsState()
    val channels by vm.channels.collectAsState()
    val logoDir by vm.logoDir.collectAsState()
    val favChannels = channels.filter { it.id in favorites }
    var logoInput by remember { mutableStateOf(logoDir ?: "") }
    // 台标文件夹选择器：点开系统文件夹，一步一步挑，选好把里面的 png/jpg 拷到 App 自己目录。
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var logoPickMsg by remember { mutableStateOf<String?>(null) }
    val logoFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val count = copyLogosFromTree(context, uri)
            withContext(Dispatchers.Main) {
                if (count > 0) {
                    val dir = File(context.filesDir, "logos").absolutePath
                    vm.setLogoDir(dir)
                    logoInput = dir
                    logoPickMsg = "已复制 $count 张台标"
                } else {
                    logoPickMsg = "这个文件夹里没有 png/jpg 台标图"
                }
            }
        }
    }
    Text(text = "频道管理", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text(text = "在频道列表长按 OK 可以收藏 / 取消收藏；收藏的台置顶在“我的收藏”", color = IptvColors.Muted, fontSize = 17.sp)
    Spacer(Modifier.height(16.dp))
    Text(text = "台标文件夹（没有 tvg-logo 的台，按名字在这里找 png/jpg）", color = Color.White, fontSize = 19.sp)
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicTextField(
            value = logoInput,
            onValueChange = { logoInput = it },
            modifier = Modifier
                .weight(1f)
                .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                .padding(12.dp),
        ) { inner ->
            if (logoInput.isEmpty()) Text("比如 /sdcard/logo", color = IptvColors.Dim, fontSize = 17.sp) else inner()
        }
        RowButton("选择文件夹") { logoFolderPicker.launch(null) }
        RowButton("保存") { vm.setLogoDir(logoInput.trim()) }
    }
    logoPickMsg?.let {
        Spacer(Modifier.height(8.dp))
        Text(text = it, color = IptvColors.Muted, fontSize = 17.sp)
    }
    Spacer(Modifier.height(16.dp))
    if (favChannels.isEmpty()) {
        Text(text = "还没有收藏的频道", color = IptvColors.Dim, fontSize = 18.sp)
    } else {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(favChannels, key = { it.id }) { ch ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = "★ ${ch.name}", color = Color.White, fontSize = 20.sp, modifier = Modifier.weight(1f))
                    RowButton("取消收藏") { vm.toggleFavorite(ch) }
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
    var showAdd by remember { mutableStateOf(false) }
    val nowMillis by vm.nowMillis.collectAsState()
    // 直播源本地文件选择器：点开系统文件，一步一步挑 TXT/M3U，选好拷到 App 自己目录当源。
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pickMsg by remember { mutableStateOf<String?>(null) }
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
                RowButton(if (tab == 0) "● 直播源" else "直播源") { tab = 0 }
                RowButton(if (tab == 1) "● EPG 源" else "EPG 源") { tab = 1 }
                Spacer(Modifier.weight(1f))
                if (tab == 0) RowButton("选择本地文件") { playlistPicker.launch(arrayOf("*/*")) }
                RowButton("＋  添加地址") { showAdd = true }
                RowButton("更新全部") { vm.loadPlaylist() }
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
            val list = if (tab == 0) playlistSources else epgSources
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
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(list, key = { it.id }) { src ->
                        SourceRow(
                            src = src,
                            isActive = list.firstOrNull()?.id == src.id,
                            onActivate = {
                                if (tab == 0) {
                                    val reordered = listOf(src) + list.filter { it.id != src.id }
                                    vm.savePlaylistSources(reordered)
                                    vm.loadPlaylist()
                                } else {
                                    val reordered = listOf(src) + list.filter { it.id != src.id }
                                    vm.saveEpgSources(reordered)
                                }
                            },
                            onDelete = {
                                if (tab == 0) vm.savePlaylistSources(list.filter { it.id != src.id })
                                else vm.saveEpgSources(list.filter { it.id != src.id })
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
                    showAdd = false
                },
                onCancel = { showAdd = false },
            )
        }
    }
}

@Composable
private fun SourceRow(src: SourceEntry, isActive: Boolean, onActivate: () -> Unit, onDelete: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onActivate() }
            .dSlashFocus(focused)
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

/** 7. EPG 设置：节目单来源、保存天数、更新、名字对数字 id 映射。 */@Composable
fun EpgSettingsScreen(vm: IptvViewModel) {
    val epgSources by vm.epgSources.collectAsState()
    val epgApis by vm.epgApis.collectAsState()
    val retention by vm.epgRetentionDays.collectAsState()
    val updateOnStart by vm.epgUpdateOnStart.collectAsState()
    val updateOnChange by vm.epgUpdateOnChange.collectAsState()
    val lastUpdate by vm.epgLastUpdate.collectAsState()
    val idMap by vm.epgIdMap.collectAsState()
    var refreshMsg by remember { mutableStateOf<String?>(null) }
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
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    Text(text = "节目单来源", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
                items(epgSources, key = { it.id }) { src ->
                    SourceRow(src, isActive = epgSources.firstOrNull()?.id == src.id, onActivate = {
                        vm.saveEpgSources(listOf(src) + epgSources.filter { it.id != src.id })
                    }, onDelete = { vm.saveEpgSources(epgSources.filter { it.id != src.id }) })
                }
                item {
                    Spacer(Modifier.height(8.dp))
                    Text(text = "按频道接口（当天节目单查不到时用）", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
                items(epgApis, key = { it.id }) { api: EpgApiSource ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .sheerPanel(16)
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(text = api.name, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                            Text(text = api.urlTemplate, color = IptvColors.Muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(text = "当前使用", color = IptvColors.Cyan, fontSize = 16.sp)
                    }
                }
                item {
                    Spacer(Modifier.height(16.dp))
                    ToggleRow("启动时更新节目单", "打开 App 时下载一次全量节目单", updateOnStart) { vm.setEpgUpdateOnStart(!updateOnStart) }
                    ToggleRow("换源时更新节目单", "切换 EPG 源后立即重新下载", updateOnChange) { vm.setEpgUpdateOnChange(!updateOnChange) }
                    CycleRow("保存天数", "节目单在本地留几天", "$retention 天") {
                        val next = when (retention) {
                            3L -> 7L
                            7L -> 14L
                            14L -> 30L
                            else -> 3L
                        }
                        vm.setEpgRetentionDays(next)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RowButton("手动更新") { vm.refreshXmltv { refreshMsg = it } }
                        RowButton("清除节目单") { vm.clearEpgCache() }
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
                    Spacer(Modifier.height(20.dp))
                    Text(text = "名字对数字 id 映射", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = "有些节目单源用数字 id 做频道（比如湖南卫视=39），名字对不上就按这里填 id",
                        color = IptvColors.Muted,
                        fontSize = 16.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                items(idMap.entries.toList(), key = { it.key }) { (name, id) ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(text = name, color = Color.White, fontSize = 19.sp, modifier = Modifier.weight(1f))
                        Text(text = "→ $id", color = IptvColors.Cyan, fontSize = 19.sp)
                        Spacer(Modifier.width(12.dp))
                        RowButton("删除") {
                            vm.saveEpgIdMap(idMap - name)
                        }
                    }
                }
                item {
                    Spacer(Modifier.height(12.dp))
                    AddIdMapRow { name, id ->
                        vm.saveEpgIdMap(idMap + (name to id))
                    }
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

@Composable
private fun AddIdMapRow(onAdd: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicTextField(
            value = name,
            onValueChange = { name = it },
            modifier = Modifier
                .weight(1f)
                .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                .padding(12.dp),
        ) { inner -> if (name.isEmpty()) Text("频道名，如 湖南卫视", color = IptvColors.Dim, fontSize = 17.sp) else inner() }
        BasicTextField(
            value = id,
            onValueChange = { id = it },
            modifier = Modifier
                .width(140.dp)
                .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                .padding(12.dp),
        ) { inner -> if (id.isEmpty()) Text("数字 id", color = IptvColors.Dim, fontSize = 17.sp) else inner() }
        RowButton("添加") {
            if (name.isNotBlank() && id.isNotBlank()) {
                onAdd(name.trim(), id.trim())
                name = ""
                id = ""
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
