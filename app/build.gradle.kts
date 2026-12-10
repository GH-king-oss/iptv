plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    // v2.0 Phase 2：PictureSettings / AudioSettings / StreamInfo 要跨进程（AIDL），用 @Parcelize。
    id("org.jetbrains.kotlin.plugin.parcelize")
}

android {
    namespace = "com.iptv.tv"
    // v2.0 只用 mpv 一个播放器（Media3 已删）。
    compileSdk = 36

    defaultConfig {
        applicationId = "com.iptv.tv"
        minSdk = 23 // Android TV 盒子/电视均满足
        targetSdk = 34
        versionCode = 2
        versionName = "2.0"

        // 电视以 arm64 为主，兼顾 32 位盒子与 x86_64 模拟器
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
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
        }
    }

    buildFeatures {
        compose = true
        // SettingsScreens 用 BuildConfig.VERSION_NAME 显示版本号；
        // AGP 8 默认不生成 BuildConfig，必须显式打开。
        buildConfig = true
        // v2.0 Phase 2：AIDL 接口（src/main/aidl）要编成 Binder 类，
        // 不开这行 AGP 不跑 compileDebugAidl，IPlayerService/IPlayerCallback
        // 就找不到（#271 就是这么失败的）。
        aidl = true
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

    // 播放器：只用 mpv——mpv-android-lib 0.1.12，Maven Central 有 AAR，
    // libmpv.so 已验证在合并后的 APK 里；API 见 player/MpvEngine.kt（唯一适配点）
    implementation("io.github.abdallahmehiz:mpv-android-lib:0.1.12")

    // 台标图片
    implementation("io.coil-kt:coil-compose:2.7.0")

    // 设置 / 收藏 / 上次频道等持久化
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // EPG / 直播源下载（带超时，避免常驻当年 curl 挂起 4 分钟的教训）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
