// 工具链版本（2026-12-05 因 Media3 1.11.1 要 compileSdk 36 而升级，
// 又因 Media3 1.11.1 自带 kotlin-stdlib 2.2.10、Kotlin 2.0 编译器读不了
// 2.2 的元数据，Kotlin 也升到 2.2.10）：
// AGP 8.10.0、Kotlin 2.2.10、Gradle 8.11.1、Compose BOM 2024.10.01、
// Media3 1.11.1（2026-11-25 稳定版）、tv-foundation / tv-material 1.0.0、
// mpv-android-lib 0.1.12（Maven Central 有 AAR，见 README 说明）。
plugins {
    id("com.android.application") version "8.10.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
