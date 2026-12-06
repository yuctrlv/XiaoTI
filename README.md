# 🤖 小替（XiaoTi Auto）

**简体中文** | [English](README_EN.md)

> 基于 **Shizuku 后台虚拟副屏 + OpenCV 多尺度找图 + ML Kit 离线 OCR** 的 Android 本地自动化助手 ✨  
> 🔒 **纯本地运行** · 不联网 · 不上传截图 · 不收集数据 · 主屏照常刷视频，目标应用在后台隐藏副屏里自己跑 🚀

---

## ✨ 核心亮点

- 🖥️ **后台隐藏虚拟副屏（免 Root · Shizuku ADB / Root 双模式）**
  - 按需创建虚拟副屏，启动 App 不占资源；支持一键切换 **竖屏 / 横屏** 预设并自动计算安全 DPI。
  - **Direct Surface 直连抓帧（~18 FPS）**：零临时文件落盘，遇到横屏应用自动识别旋转角并扶正画面。
  - **真后台静默点击**：通过 `InputManagerGlobal` 直接向副屏注入点击、滑动与返回键，停止销毁副屏时彻底清理，**绝不弹回主屏前台**。

- 🧠 **双引擎视觉识别（OpenCV + 离线 OCR）**
  - **两段式精准识别**：先确认「页面特征图」，再锁定「ROI 搜索区域」精准查找「目标按钮」，彻底告别跨页面误点 🎯
  - **OpenCV 多尺度模板匹配**：覆盖 `0.28x ~ 2.60x` 致密尺度 + 局部精扫，不同分辨率截屏也能稳定命中。
  - **ML Kit 离线中文 OCR**：适合纯文字按钮、换肤页面与长列表自动上滑找字，按需调度互不拖慢。

- 🎬 **三种超省心录入姿势**
  1. **🔴 视觉示教录制**：点开录制后在悬浮小窗里像平时一样正常点一遍，小替自动对每次点击位置做 OpenCV 边缘检测抠出按钮图，录完一键合并动作链或套循环！
  2. **✂️ 悬浮小窗一站式框选**：悬浮球随时呼出，一键抓屏并在同一张图上框选「页面特征 + 目标按钮」，秒建识别步骤。
  3. **🛠️ 专业步骤编辑器**：支持单步规则精调、多模板轮换、单卡连续动作链与独立阈值配置。

- 📂 **清爽强大的流程编排**
  - **📁 规则合集折叠**：把一长串零散步骤合并成可折叠的命名合集（如「前置准备」「日常领取」），支持整组开关、重命名与拆散。
  - **🔁 灵活重复与循环**：支持**单步重识别重复**（指定遍数 / 点到消失 / 一直重复）、**多步循环块**（指定轮数或见到某步骤停止）以及**跑完续跑 / 循环运行**。
  - **📦 完整备份迁移**：规则库支持一键导出 / 导入 JSON，换机或分享配置轻松搞定。

- 🎨 **双风格极简界面 & 悬浮小窗**
  - 内置 **Material You（MD3）** 与 **澎湃极简风** 双视觉风格，支持跟随系统 / 浅色 / 深色主题。
  - 悬浮球支持自由拖拽、自动吸边与展开实时副屏操控，人工接管随时暂停或继续。

---

## 🗂️ 项目结构

```text
app/src/main/
├── aidl/com/xiaoti/auto/IXiaotiService.aidl   # App ↔ Shizuku 服务端跨进程接口
└── java/com/xiaoti/auto/
    ├── MainActivity.kt                        # 主入口与保活底部导航容器
    ├── service/XiaotiUserService.kt           # 运行在 Shizuku Shell/Root 进程的服务端
    ├── virtual/                               # 虚拟副屏生命周期、DPI 计算与 Direct Surface 帧流
    ├── vision/                                # OpenCV 多尺度模板匹配、自动抠图与视觉示教录制
    ├── ocr/OcrEngine.kt                       # ML Kit 离线中文文字识别
    ├── rules/                                 # 应用配置、规则合集、动作链与断点进度持久化
    ├── analyze/Analyzer.kt                    # 按需调度 OpenCV / OCR 的单帧分析器
    ├── automation/                            # 状态机执行引擎、策略调度、运行日志与通知提醒
    ├── settings/                              # 运行参数、界面风格与兼容存储层
    └── ui/                                    # Jetpack Compose 界面、悬浮小窗与框选裁剪器
```

更多架构细节请参阅 [架构说明文档](docs/ARCHITECTURE.md)。

---

## 🚀 快速上手与构建

### 📱 运行环境要求
- Android 8.0 及以上（`minSdk 26`，`targetSdk 36`）
- 手机已安装并启动 [Shizuku](https://shizuku.rikka.app/)（无线调试 / USB 调试 / Root 均可）

### 🛠️ 本地编译构建
需要 **JDK 17 或 JDK 21** 与 Android SDK：

```bash
git clone https://github.com/yuctrlv/XiaoTI.git
cd XiaoTI
./gradlew :app:assembleDebug
```

Windows PowerShell：

```powershell
.\gradlew.bat :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

详细编译排错说明请参阅 [构建指南](docs/BUILD.md)。

---

## 🛡️ 隐私与合规声明

- 🔒 本项目 **100% 本地离线运行**，无后端服务器、无埋点统计、不上传任何屏幕画面或规则数据。
- ⚠️ 本项目仅面向个人学习、无障碍辅助及通用日常自动化研究，请严格遵守相关法律法规及目标软件的服务条款，切勿用于任何违规用途。

---

## 🙏 致谢

- 悬浮窗 Compose 生命周期宿主与虚拟副屏视口设计参考了 [Mika](https://github.com/wangzan101/Mika)（Apache License 2.0）。
- 感谢 [Shizuku](https://github.com/RikkaApps/Shizuku)、[OpenCV](https://opencv.org/)、[Google ML Kit](https://developers.google.com/ml-kit) 与 [Miuix](https://github.com/compose-miuix-ui/miuix) 开源生态。
