# CleanMusic · 安卓音乐播放器

一款**本地优先**的安卓音乐播放器：既能整理播放手机里的本地音频，也能在线搜索歌曲、解析完整音频直链并缓存到本机离线播放。
界面采用「汽水黑」风格，背景与配色会跟随当前歌曲封面的主色调动态变化。

> 纯源码仓库（Java / Android 原生），不包含 APK 成品；仅供学习交流使用。

## 主要功能

- **本地音乐**：自动扫描手机中的音频文件（mp3 / flac / wav / m4a 等），支持按歌曲、歌手、专辑浏览与本地搜索
- **统一搜索**：搜索框一次查询三个来源 —— 本地音乐、网易云官方、在线聚合源，结果分批显示并带来源标签（[本地] / [网易云] / [歌曲海] / [主站]）
- **试听拦截**：网易云未登录常返回 30/45 秒试听片段，应用会自动探测音频真实大小并改走完整音源（官方 320K → 快捷完整源 → 无损镜像等），尽可能拿到整首歌
- **手动选音源**：每首歌可在「更多」里手动指定解析线路（自动 / 官方 320K / 无损优先 / 聚合主站 / 歌曲海备用）
- **播放体验**：后台播放、通知栏与锁屏控制、顺序 / 列表循环 / 单曲循环 / 随机播放、切歌即时刷新界面
- **歌词与封面**：自动匹配 LRC 歌词（支持翻译合并、时间偏移、歌词净化），加载歌曲封面并取色渲染背景
- **缓存下载**：在线歌曲可下载缓存到本地，已缓存的歌再次点播直接离线播放
- **动态主题**：封面主色驱动界面与状态栏配色，同时保留多套经典配色可选
- **电视 / 遥控器**：适配 Android TV、电视盒子与投影仪，支持方向键移动焦点（白色高亮框）、确认键选歌、菜单键打开更多功能，以及遥控器的播放暂停 / 上一首 / 下一首 / 快进快退键；电视模式下界面文字自动放大以便远距离观看，并提供 TV 桌面入口与横幅图标
- **手势操作**：上下滑调节亮度 / 音量、左右滑快进快退、双击跳转、长按倍速

## 技术栈

| 项目 | 说明 |
| --- | --- |
| 语言 | Java |
| 播放内核 | Android 原生 MediaPlayer + 前台 PlaybackService |
| 界面 | 原生 View / XML 布局，竖屏 + 横屏 + 平板布局适配 |
| 最低系统 | Android 5.0（minSdk 21） |
| 编译目标 | Android 14（targetSdk 34） |
| 构建 | Gradle 8.4 + Android Gradle Plugin + JDK 17 |
| 本地存储 | SharedPreferences + 本地缓存目录（专辑封面、在线音频缓存） |

## 目录结构

```
.
├── app
│   ├── build.gradle                  # 应用版本、SDK 与依赖配置
│   └── src/main
│       ├── AndroidManifest.xml
│       ├── java/com/example/musicplayer
│       │   ├── PlayerActivity.java   # 主界面：搜索、歌单、播放控制、歌词
│       │   ├── PlaybackService.java  # 播放服务：MediaPlayer、通知栏、缓存播放
│       │   ├── MusicApi.java         # 音源聚合与解析入口（网易云 / 主站 / 歌曲海）
│       │   ├── NeteaseApi.java       # 网易云搜索与完整音源解析
│       │   ├── GequhaiApi.java       # 歌曲海备用音源
│       │   ├── MusicScanner.java     # 本地音乐扫描
│       │   ├── CoverPalette.java     # 封面取色与色阶生成
│       │   ├── AmbientDrawable.java  # 随封面色变化的氛围背景
│       │   ├── ThemeManager.java     # 主题与状态栏配色
│       │   ├── AudioCache.java       # 本地音频缓存管理
│       │   └── Lrc.java / LyricApi.java / EmbeddedArt.java / Song.java / VinylView.java
│       └── res                         # 布局、图标、颜色与文案资源
├── build.gradle
├── settings.gradle
└── gradle.properties
```

## 本地构建

1. 安装 **JDK 17** 与 **Android SDK**（Platform 34、Build-Tools）
2. 在项目根目录创建 `local.properties`，写入 `sdk.dir=你的 Android SDK 路径`
3. 执行构建：

```bash
gradle assembleDebug      # 调试包
gradle assembleRelease    # 发布包（未签名）
```

生成的 APK 位于 `app/build/outputs/apk/` 下；发布包需自行用 `apksigner` 签名后安装。

## 说明

- 在线搜索与播放依赖第三方公开接口，接口可用性、音质与版权内容由对应平台决定，本应用不存储、不分发任何音频文件。
- 应用内所有在线播放均需联网；离线播放仅针对已缓存到本机的歌曲或本地文件。
- 本项目仅用于个人学习与技术交流。
