# B站下载器（Android APK 版）

一个真正的安卓 App：Kotlin + 原生 Views 界面，不需要 Termux，也不需要电脑。

v1.2 起解析/下载走 B 站公开 JSON 接口（`api.bilibili.com` 的
view / playurl），下载 DASH 音视频流后用内置 FFmpeg 合并；
因为 yt-dlp 抓视频网页会被 B 站反爬返回 HTTP 412。v1.3 起可扫码登录
自己的 B 站账号拿更高画质，并修复了 CDN 流下载的 HTTP 567 防盗链
（完整浏览器请求头、镜像节点切换、html5 整段 MP4 兜底）。yt-dlp
（[yausername/youtubedl-android](https://github.com/yausername/youtubedl-android)
0.18.1）只作为接口失败时的备用路径，FFmpeg 也来自该库。

> 仅下载你自己投稿或已获授权保存的内容。本 App 不绕过大会员/付费/DRM；
> 未登录状态下可获得的画质可能受平台限制（常见上限 480p），
> 会员/付费内容请使用 B 站官方缓存。可选的扫码登录使用你自己的账号，
> 登录信息只保存在这台手机的 App 私有空间里，退出登录即清除；
> 未登录请求最多带一个本地生成的匿名 buvid3 设备标识。

## 下载

APK 安装包发布在
[Releases](https://github.com/mollycami31267-jpg/Bilibili-Termux-Downloader/releases/latest)
页面，下载其中的 `.apk` 文件即可（arm64 设备）。

## 安装

1. 把下载的 APK 文件存到手机（arm64 设备，如华为 LYA-AL00）。
2. 点开 APK 安装；系统提示「未知来源/外部来源应用」时，
   按提示允许当前文件管理器/浏览器安装应用，再继续安装。
3. 这是 debug 签名的 APK，仅供自用；不要把它当正式发布包分发。

## 使用

- 打开 App，粘贴 bilibili.com 或 b23.tv 链接（或点「粘贴链接」）。
- 也可以在 B 站 App 里点「分享 → B站下载器」，链接会自动填进来；
  用浏览器打开 B 站链接时也可以选择用本 App 打开。
- 点「解析视频」可先看标题、UP主、时长和可用画质。
- 选画质：最高画质 / 1080p / 720p / 480p / 只要音频（MP3），点「开始下载」。
- 想要更高画质：点「扫码登录 B 站」，用 B 站 App 扫码确认。登录后
  通常可达 1080p（大会员账号和视频本身支持时，「最高画质」可能更高）；
  登录状态会显示在 App 里，点「退出登录」清除本地登录信息。
- 进度条会显示百分比、速度和预计剩余时间；点「取消」可中断。
- 下载完成后，视频会发布到公共目录 `Movies/Bilibili`（音频到
  `Music/Bilibili`），相册和文件管理里都能看到；状态栏会写明实际保存位置。
- 遇到解析/下载失败（比如 B 站接口变化），状态栏会显示接口错误码；
  可以换个网络重试，或点「更新 yt-dlp 引擎」后用备用路径再试。

## 已知限制

- 只打包了 arm64-v8a，x86 模拟器和 32 位设备装不了。
- 下载时请保持 App 在前台：本 App 用了唤醒锁和屏幕常亮，
  但华为等厂商的后台管理仍可能杀掉长时间后台任务。
- 未登录时画质上限取决于平台愿意给的流（常见 480p/360p）；
  选 1080p 不等于能突破限制，扫码登录后以账号实际权限为准。
- 多 P 视频默认只下载当前 P（`--no-playlist`）。

## 从源码构建

需要 JDK 17 和 Android SDK（platform 35、build-tools 35.0.0）：

```bash
./gradlew assembleDebug
# APK 在 app/build/outputs/apk/debug/app-debug.apk
```

也可以把本工程推到 GitHub，在仓库的 Actions 页手动运行
`Build debug APK` 工作流，构建完成后在 Artifacts 里下载
`BiliDownloader-debug`，全程只用手机浏览器就能完成。

## 技术说明

- Kotlin + 原生 Android Views（无 Compose），构建较轻。
- AGP 8.7.3 / Kotlin 2.0.21 / Gradle 8.9 / compileSdk 35 / minSdk 26。
- yt-dlp 参数与之前的 Termux 网页版一致：`--no-playlist`、
  `bv*[height<=H][vcodec^=avc1]+ba/bv*[height<=H]+ba/b[height<=H]/b`、
  `--merge-output-format mp4`，音频 `-x --audio-format mp3`，
  文件名 `%(title).100B [%(id)s].%(ext)s`。
- 下载先写入 App 专属外部 Movies 目录，完成后用 MediaStore
  发布到公共 `Movies/Bilibili`（Android 10+），旧系统走公共目录 + 媒体扫描。
- youtubedl-android 为 GPL-3.0 许可；如要分发本 App，请遵守其许可条款。
