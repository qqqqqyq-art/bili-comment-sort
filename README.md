# B站评论增强补丁

给 B 站安卓 9.21.0 加上三种评论排序和自动展开。使用官方底包在自己的电脑上打包，生成可以和官方版同时安装的自用版。

## 功能

- 主评论区右上角可以循环切换 **按回复数、按点赞数、按时间**。新打开的视频默认按回复数，左侧标题会同步更新。
- 两种排行会读到一级评论的末页后再排序。读取时显示进度，短时间内切换两种排行可复用数据。
- 自动读取原本能手动点开的折叠评论。主评论区按当前模式展示，楼中楼按原时间方向将展开的回复合并回时间线。
- 屏蔽普通视频播放页下方的广告位，以及暂停后出现的广告。具体效果受客户端版本、播放场景和服务端下发影响。

## 适配范围

| 项目 | 首发范围 |
| --- | --- |
| 官方底包 | B 站安卓 64 位版 **9.21.0**，构建号 `9210300` |
| 手机安装条件 | Android 7.0 及以上，CPU 架构 `arm64-v8a` |
| 真机实测 | 三星手机，Android 16 |
| 电脑打包环境 | Windows，PowerShell 7 |
| 生成的包名 | `tv.danmaku.bili.local`，桌面显示「哔哩哔哩 · 自用版」 |

手机安装条件取自底包。不同机型和系统的兼容性以实际安装为准。真机样本曾读取 82 页、1,633 条一级评论，用时约 20 秒。页面显示的评论总数可能包含楼中楼，进度统计的是排行榜已经读取的一级评论。

## 本地打包

1. 从 [B 站官方客户端下载页](https://www.bilibili.com/download) 获取支持的安卓 64 位 APK。也可以使用 [B 站官方安卓 64 位下载入口](https://dl.hdslb.com/mobile/latest/android64/iBiliPlayer-bili.apk)。这个入口会随官方版本更新，本补丁用以下 SHA-256 确认适配的底包。

   ```text
   7E42D4AC53C9DF36EDDF570EB610BE63BB089FE4E39B16970D2DF307E5F1991A
   ```

2. 准备 [PowerShell 7](https://learn.microsoft.com/powershell/scripting/install/installing-powershell-on-windows)、[JDK 25](https://jdk.java.net/25/)、[Node.js 24](https://nodejs.org/zh-cn/download) 和 [Android SDK](https://developer.android.com/studio/intro/update#sdk-manager)。在 SDK 管理器中安装 **Android SDK Platform 36** 和 **Android SDK Build-Tools 36.0.0**。让 `node` 在终端可用，并设置 `JAVA_HOME` 和 `ANDROID_HOME`。
3. 解压 [JADX 1.5.7](https://github.com/skylot/jadx/releases/tag/v1.5.7)，找到其中的 `lib/jadx-1.5.7-all.jar`。在项目目录打开 PowerShell 7，运行下面的命令，换成自己的路径。

   ```powershell
   .\build.ps1 -Apk 'C:\下载\bilibili-9.21.0.apk' -JadxJar 'C:\工具\jadx-1.5.7\lib\jadx-1.5.7-all.jar'
   ```

4. 把 `dist\bili-comment-sort-9.21.0.apk` 传到手机安装。这个版本有自己的设置和登录数据。后续覆盖更新要沿用同一份本地签名。第一次打包会在 `.local-signing` 生成密钥及密码文件，请把这个目录保存在自己的电脑上。

工具所在路径、SDK 安装路径或环境变量不同时，也可通过 `-JdkHome`、`-AndroidSdk`、`-Node` 指定。`-OutputApk` 控制生成的位置。

## 开发记录与致谢

[开发记录](docs/development.md) 记录了共存、闪退排查、排序、加载提速和折叠回复归位的过程，附有参考项目及作者链接。

如果需要反馈问题，可以在 GitHub Issues 中附上手机型号、Android 版本、公开 BV 号、当时选择的排序和复现步骤。楼中楼问题可以再附上能定位到那一楼的说明。

## 许可证

本仓库自行编写的补丁和脚本使用 [MIT 许可证](LICENSE)。构建时使用独立下载的 JADX，其中的 DEX 读写由 [Google Smali/dexlib2](https://github.com/google/smali) 提供。Android SDK 与 B 站官方底包各自适用原始条款。使用本项目时请遵守适用的 [哔哩哔哩用户使用协议](https://www.bilibili.com/blackboard/protocal/licence.html)。
