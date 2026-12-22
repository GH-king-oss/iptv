import java.io.File
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.iptv.tv"
    // Media3 1.11.1 要求 compileSdk 36（checkDebugAarMetadata 会拦 35），
    // targetSdk 保持 34 不变——编译版本和运行行为是两回事。
    compileSdk = 36

    defaultConfig {
        applicationId = "com.iptv.tv"
        minSdk = 23 // Media3 1.9+ 要求 minSdk 23；Android TV 盒子/电视均满足
        targetSdk = 34
        versionCode = 4
        versionName = "1.3-test"

        // 只留 32 位与 64 位 ARM（用户 2026-12-15：去掉 x86），电视/手机均为 ARM。
        ndk { abiFilters += listOf("armeabi-v7a") } // 1.3-test 用户要求只生成32位包
    }

    buildTypes {
        release {
            // 1.2-test 丝滑优化包：release 优化（R8 全优化 + 资源压缩 +
            // 非 debuggable，Compose/ART 走优化路径），但包名后缀与签名
            // 必须和现装 debug 包完全一致（.debug + debug keystore），
            // 否则包名/签名变化无法覆盖安装、收藏与设置全丢。
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            // R8 代码压缩（2026-12-15 用户批准启动优化）：debug 包
            // 也走 minify+shrinkResources，包更小、启动更快。
            // keep 规则见 proguard-rules.pro（mpv/Media3/反射入口）。
            isMinifyEnabled = true
            isShrinkResources = true
            // 1.2-test：非 debuggable 走 ART/Compose 优化路径（等效 release 优化），
            // 构建命令仍 assembleDebug，无需改 workflow。
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
        // SettingsScreens 用 BuildConfig.VERSION_NAME 显示版本号；
        // AGP 8 默认不生成 BuildConfig，必须显式打开。
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    // 文件/文件夹选择器（OpenDocument / OpenDocumentTree）回来要枚举文件夹里的台标图
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    // Baseline Profile 安装器（1.2-test）：配合 src/main/baseline-prof.txt，
    // 首次启动/更新后把热点类预编译，菜单/信息栏首开少走解释执行。
    // 1.3.1 的 minSdk=21，不抬本 App 的 minSdk 23（安卓 6 电视照装；
    // profile 在 API 24+ 设备生效，安卓 6（API 23）全量 AOT 自动跳过、无副作用）。
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    // Compose for TV：电视端焦点、懒列表、Material3 TV 组件
    implementation("androidx.tv:tv-foundation:1.0.0")
    implementation("androidx.tv:tv-material:1.0.0")

    // 播放器：Media3（默认）——2026-11-25 稳定版 1.11.1
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-common:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    // 分片共用缓存 SimpleCache 的 StandaloneDatabaseProvider（2026-12-20 预取）
    implementation("androidx.media3:media3-database:1.11.1")
    // 直播源基本是 .m3u8（HLS）：DefaultMediaSourceFactory 靠反射找 HlsMediaSource$Factory，
    // 缺了这个模块一播就 ClassNotFoundException；DASH 同理，一并加上。
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")

    // 播放器：mpv（可切换）——mpv-android-lib 0.1.12，Maven Central 有 AAR，
    // libmpv.so 已验证在合并后的 APK 里；API 见 player/MpvEngine.kt（唯一适配点）
    implementation("io.github.abdallahmehiz:mpv-android-lib:0.1.12")

    // 台标图片
    implementation("io.coil-kt:coil-compose:2.7.0")

    // 设置 / 收藏 / 上次频道等持久化
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // EPG / 直播源下载（带超时，避免常驻当年 curl 挂起 4 分钟的教训）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

// ---------------------------------------------------------------------------
// AiTV 测试版：自编译 mpv 内核替换（fyt 已验证同批产物路线）
// API23/安卓6、arm64+armv7、关 Vulkan、新 ffmpeg+同批桥
// nativeCreate/nativeInit/nativeDestroy 与 AAR 0.1.12 Java 层一致。
// CI workflow 先编译内核收集到 .mpv-kernel/dist/{abi}/*.so，
// 本段在 merge*NativeLibs 后覆盖 merged jniLibs 并 SHA256 校验，
// CI 缺内核直接构建失败，绝不静默出旧内核包。删本段即回退 #348 旧内核。
// Media3/遥控/界面/包名/default-playlist.txt/EPG/画质音效均未动。
// ---------------------------------------------------------------------------
val mpvKernelDist = rootProject.file(".mpv-kernel/dist")
val mpvInCi = System.getenv("GITHUB_ACTIONS") == "true"
fun mpvSha256(f: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(8192)
        while (true) { val n = input.read(buf); if (n <= 0) break; md.update(buf, 0, n) }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
val mpvKernelLibs = mutableMapOf<String, Map<String, File>>()
for (abi in listOf("armeabi-v7a")) {
    val dir = File(mpvKernelDist, abi)
    if (dir.isDirectory) {
        mpvKernelLibs[abi] = dir.listFiles()!!.filter { it.isFile && it.name.endsWith(".so") }
            .associateBy { it.name }
        mpvKernelLibs[abi]!!.forEach { (name, f) ->
            println("mpv kernel: $abi/$name ${f.length()} bytes sha256=${mpvSha256(f)}")
        }
    }
}
if (mpvInCi && (mpvKernelLibs["armeabi-v7a"]?.containsKey("libmpv.so") != true ||
        mpvKernelLibs["armeabi-v7a"]?.containsKey("libplayer.so") != true)) {
    throw GradleException("mpv kernel: .mpv-kernel/dist missing libmpv/libplayer, refuse old-kernel package")
}
if (mpvKernelLibs.isNotEmpty()) {
    tasks.matching { it.name.contains("NativeLibs") && it.name.startsWith("merge") }.configureEach {
        doLast {
            val replaced = mutableListOf<String>()
            for ((abi, libs) in mpvKernelLibs) {
                val abiDirs = mutableSetOf<File>()
                outputs.files.forEach { root ->
                    if (root.isDirectory) {
                        if (root.name == abi) abiDirs.add(root)
                        root.walkTopDown().forEach { if (it.isDirectory && it.name == abi) abiDirs.add(it) }
                    }
                }
                for ((name, src) in libs) {
                    var done = false
                    for (dir in abiDirs) {
                        val dest = File(dir, name)
                        src.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
                        if (mpvSha256(dest) != mpvSha256(src)) {
                            throw GradleException("mpv kernel: merged $abi/$name sha mismatch")
                        }
                        done = true
                    }
                    if (done) replaced.add("$abi/$name")
                }
            }
            println("mpv kernel: merged new kernel libs ($name): $replaced")
            if (mpvInCi && (!replaced.contains("armeabi-v7a/libmpv.so") ||
                    !replaced.contains("armeabi-v7a/libplayer.so"))) {
                throw GradleException("mpv kernel: armeabi-v7a libmpv/libplayer not replaced in $name")
            }
        }
    }
}
