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
        versionCode = 1
        versionName = "1.0"

        // 只留 32 位与 64 位 ARM（用户 2026-12-15：去掉 x86），电视/手机均为 ARM。
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
