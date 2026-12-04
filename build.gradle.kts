// 工具链版本（2026-12-04 实测可从 Google Maven / Maven Central 拉到）：
// AGP 8.7.3、Kotlin 2.0.21、Gradle 8.9、Compose BOM 2024.10.01、
// Media3 1.11.1（2026-11-25 稳定版）、tv-foundation / tv-material 1.0.0、
// mpv-android-lib 0.1.12（Maven Central 有 AAR，见 README 说明）。
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}
