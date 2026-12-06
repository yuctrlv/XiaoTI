# 🛠️ 构建与运行指南

## 1. 环境要求

- **JDK**：推荐 JDK 17 或 JDK 21（Gradle 8.x 暂不兼容 JDK 25）。
- **Android SDK**：`compileSdk 36`、`minSdk 26`、`targetSdk 36`。
- **手机端**：Android 8.0+，已安装并激活 [Shizuku](https://shizuku.rikka.app/)。

## 2. 命令行编译 Debug APK

Linux / macOS：

```bash
./gradlew :app:assembleDebug
```

Windows PowerShell：

```powershell
.\gradlew.bat :app:assembleDebug
```

编译产物位于：`app/build/outputs/apk/debug/app-debug.apk`。

## 3. 安装到真机并运行

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

首次使用步骤：
1. 在手机上通过无线调试或 USB 调试启动 **Shizuku**。
2. 打开 **小替**，允许 Shizuku 授权（首页右上角变为「已就绪」）。
3. 在「步骤」页添加一个目标应用，使用「一站式截屏」或「录制示教」录入步骤，回到首页点击 **开始运行** 即可。

## 4. 常见问题排查

- **Gradle 报错不识别 JDK 版本**：请检查 `JAVA_HOME` 是否指向 JDK 17/21。
- **Windows 上 AAPT2 启动异常**：可在命令后追加本地 SDK 的 AAPT2 路径参数：
  `-Pandroid.aapt2FromMavenOverride=<AndroidSdkPath>/build-tools/36.0.0/aapt2.exe`
- **悬浮窗无法显示**：在系统设置中为「小替」授予「显示在其他应用上层」权限即可。
