# 构建说明

## 环境和底包

1. 从 [B 站官方安卓 64 位下载入口](https://dl.hdslb.com/mobile/latest/android64/iBiliPlayer-bili.apk) 获取适配的安卓 64 位 APK。该入口会随官方版本更新。本补丁支持版本 **9.21.0**、构建号 `9210300`，并校验下列 SHA-256。

   ```text
   7E42D4AC53C9DF36EDDF570EB610BE63BB089FE4E39B16970D2DF307E5F1991A
   ```

2. 在 Windows 准备 [PowerShell 7](https://learn.microsoft.com/powershell/scripting/install/installing-powershell-on-windows)、[JDK 25](https://jdk.java.net/25/)、[Node.js 24](https://nodejs.org/zh-cn/download) 和 [Android SDK](https://developer.android.com/studio/intro/update#sdk-manager)。安装 **Android SDK Platform 36** 和 **Android SDK Build-Tools 36.0.0**。让 `node` 在终端可用，并设置 `JAVA_HOME` 和 `ANDROID_HOME`。
3. 解压 [JADX 1.5.7](https://github.com/skylot/jadx/releases/tag/v1.5.7)，找到 `lib/jadx-1.5.7-all.jar`。

## 运行脚本

在项目目录打开 PowerShell 7，换成自己的文件路径运行下列命令。

```powershell
.\build.ps1 -Apk 'C:\下载\bilibili-9.21.0.apk' -JadxJar 'C:\工具\jadx-1.5.7\lib\jadx-1.5.7-all.jar'
```

默认产物是 `dist\bili-comment-sort-9.21.0.apk`。第一次构建会在 `.local-signing` 生成本地签名。保管这个目录，并在下一次构建时继续使用同一份签名，手机才能覆盖更新并保留自用版的数据。

工具或 SDK 在其他目录时，也可指定 `-JdkHome`、`-AndroidSdk`、`-Node`。用 `-OutputApk` 指定产物位置。
