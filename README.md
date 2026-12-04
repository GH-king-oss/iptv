# IPTV 电视端 App

给用户写的电视端 IPTV App：Kotlin + Compose（TV），Media3 默认、可切 mpv，都是最新版播放内核。
UI 是 2026-12-04 定稿的“原版 v2 超透薄纱 + D 斜杠焦点”风格，8 个界面加 dashboard。

## 状态（2026-12-04）

第一版代码已写好。**还没编译过**：写代码这台机器没装 JDK，本地编不了。
第一次编译在 GitHub Actions 上验证——按下面“打包”走，构建成功就是通过；
如果报编译错，先看 `player/MpvEngine.kt` 与 `player/Media3Engine.kt` 这两个文件
（mpv 的 API 是按 0.1.12 的 AAR 解包实测写的，Media3 的工厂调用也是按 1.11.1 的 AAR 核对过的，
但没经过真编译，仍有可能要微调一两行）。

## 打包 APK（GitHub 打包，用户跟着做）

1. GitHub 上新建一个**空仓库**（名字发给 Muse 就行，代码已经在这儿了）。
2. 把 `iptv-app/` 整个文件夹推到这个仓库。
3. 打开仓库的 **Actions** 页，等 `Build APK` 跑完（第一次约 3–5 分钟）。
4. 跑完后在页面下方 **Artifacts** 里下载 `iptv-tv-debug-apk`，解压得到 `.apk`。
5. 装到电视/盒子：U盘拷过去装，或电脑上 `adb install app-debug.apk`。

以后改代码也是同样流程：推代码 → Actions 自动出新 APK。

## 功能对照（2026-12-04 09:21 用户在微信确认“开始制作”）

| 已定功能 | 落点 |
|---|---|
| 打开就播上次的频道 | `AppStore.lastChannelId`，启动自动播 |
| 数字键换台 | 遥控器数字键，1.5 秒内连按组成多位数 |
| 断网自动重连 | `PlayerController`：1s/2s/5s 退避，最多 5 次；不自动换线路 |
| 我的收藏置顶 | “我的收藏”分组排在分类最前面；长按 OK 收藏/取消 |
| 频道分类 | TXT 的 `#genre#` 分组；M3U 的 `group-title` |
| EPG 和直播源都是列表、可切换，地址在 App 里加 | 源管理页（直播源/EPG 源两个 Tab） |
| 频道列表按右键开完整节目单 | 右键 → 完整节目单页，可按日期翻 |
| 每个节目带进度条 | 正在播的按已播时间算，没开始的是空的 |
| FHD/立体声/码率实时识别 | Media3 读当前轨道 + 实测码率；mpv 读 `video-params/*`；测不到的不显示 |
| 预约 | 到点通知 + App 内弹框，点一下切过去 |
| 回看 | 只有源带时移（`catchup-source`）才有入口 |
| 播放器信息条 | 节目单 / 线路 / 播放控制 / 比例 / 播放器 / 设置 |
| 画面比例切换 | 自适应 / 16:9 拉满 / 4:3 / 原始比例 |
| 播放器切换 | 设置里 Media3 ↔ mpv |
| 每频道换线路 | 手动切（信息条“线路”按钮）；不自动换 |
| 台标 | M3U 自带 `tvg-logo` 直接用；没有就按名字在 logo 文件夹找 |
| 设置备份/导入 | 设置 → 关于本机：导出（分享 JSON）/ 导入（粘贴 JSON） |
| 时钟 | 只在菜单/节目单/信息条打开时显示 |
| 退出 | 全屏返回先回菜单，再返回退出 |

**不要的（已定，不做）**：睡眠定时、一个频道多个源自动换线路、频道排序/隐藏、
画中画、开机自启、频道搜索、最近观看、换台加载提示、源测速、手动绑 EPG。

**8 个界面**：主菜单（dashboard）+ EPG 时间轴 + 完整节目单 + 信息条 +
设置页 + 源管理页 + 节目详情 + EPG 设置。

## 默认源（开箱就能看）

- **直播源**：内置了用户 2026-12-03 发的那份 TXT（278 行、238 个频道、8 个分组，
  湖南移动 CDN），放在 `app/src/main/assets/default-playlist.txt`。
  换源在 App 里“源管理”加地址就行。
- **节目单**：按频道接口 `https://epg.112114.xyz/?ch={name}&date={date}`
  （2026-11-30、12-01、12-04 三次实测可用；湖南卫视等是真节目名），
  外加全量 XMLTV 文件源（kuke31/evorit，EPG 设置里可换）。
  注意：**湖南都市在免费源里只有“精彩节目”占位时段**，没有真节目名——
  这是源本身的问题，不是 App 的问题；全量文件里也没有湖南都市。
- **名字对数字 id 映射**：有些节目单源用数字 id（如湖南卫视=39），
  在 EPG 设置里按名字填 id 才能对上，已预置这一条。

## 依赖版本（2026-12-04 实测能从官方仓库拉到）

| 依赖 | 版本 | 核实方式 |
|---|---|---|
| AGP / Kotlin / Gradle | 8.7.3 / 2.0.21 / 8.9 | Google Maven 有 8.7.3 的 POM |
| Media3 ExoPlayer | **1.11.1**（2026-11-25 稳定版） | dl.google.com 实测 200 |
| Compose BOM / tv-foundation / tv-material | 2024.10.01 / 1.0.0 / 1.0.0 | dl.google.com 实测 200 |
| mpv-android-lib | **0.1.12** | Maven Central AAR 实测 200；67MB，含 arm64-v8a/armeabi-v7a 的 libmpv.so；API 按解包后的 classes.jar 写的 |
| DataStore / OkHttp / Coil | 1.1.1 / 4.12.0 / 2.7.0 | Google Maven / Central 实测 200 |

minSdk 23（Media3 1.9+ 的要求），targetSdk 34，compileSdk 35。

## 文件结构

```
app/src/main/java/com/iptv/tv/
  data/       Models（频道/节目/源）· PlaylistParser（TXT/M3U）
              EpgRepository（XMLTV + 112114 接口）· AppStore（DataStore 设置）
              ReservationReceiver（预约闹钟）
  player/     PlayerEngine（引擎边界 + 自动重连）
              Media3Engine（ExoPlayer）· MpvEngine（libmpv）
  theme/      Theme.kt（超透薄纱 + D 斜杠焦点 + 入场动效）
  ui/         MainActivity（遥控按键）· IptvViewModel
              HomeScreen（主菜单）· EpgScreens（时间轴/节目单/详情）
              InfoBar（信息条 + 播放器控制条）· SettingsScreens（设置/源/EPG 设置）
  util/       Format.kt（上海时区日期时间）
```

## 真机要验的清单（装上 APK 后）

1. 打开就播上次的频道；数字键、上下键换台；长按 OK 收藏。
2. 菜单键/OK 调菜单、齿轮进设置；返回先回菜单再退出。
3. 信息条里的清晰度/声道/码率有没有正常显示（测不到的项应该直接不显示）。
4. 设置里切到 mpv，看同一条源能不能播、信息条对不对。
5. 完整节目单按日期翻；预约一个没开始的节目，到点看提醒。
6. 有时移的源点回看；不支持的源不应该出现回看入口。
