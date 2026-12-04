// IPTV 电视端 App —— Kotlin + Compose（TV）
// 功能与 UI 以 ~/workspace/iptv-features.md 为准；
// 2026-12-04 09:21 用户在微信确认：开始写代码，写好后教他用 GitHub 打包 APK。
// 打包方式：把本工程推到 GitHub 空仓库，Actions 自动出 APK（见 .github/workflows/build-apk.yml）。

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "iptv-tv"
include(":app")
