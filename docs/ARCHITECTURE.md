# 🏗️ 架构说明（Architecture）

小替（XiaoTi Auto）采用 **双进程（App 进程 + Shizuku UserService 进程）+ 本地视觉分析 + 状态机执行** 的分层架构，所有识别与决策均在设备本地完成。

## 1. 核心数据流

```mermaid
flowchart LR
    UI["Compose UI / 悬浮小窗"] <--> Client["VirtualScreenClient"]
    Client <-- "AIDL + Direct Surface" --> Service["XiaotiUserService (Shizuku)"]
    Service --> Host["VirtualDisplayHost (虚拟副屏 + InputManagerGlobal)"]
    Client -- "扶正后的实时帧" --> Analyzer["Analyzer (OpenCV + ML Kit OCR)"]
    Analyzer -- "命中坐标 / 置信度" --> Runner["AutomationRunner + RunnerPolicy"]
    Runner -- "tap / swipe / keyevent" --> Client
```

## 2. 模块职责

| 目录 | 核心职责 |
|---|---|
| `aidl/com/xiaoti/auto/` | `IXiaotiService.aidl`，定义 App 进程与 Shizuku 服务端之间的跨进程接口。 |
| `service/` | `XiaotiUserService`，运行在 Shizuku Shell/Root 权限进程中，托管虚拟副屏与输入注入。 |
| `virtual/` | `VirtualDisplayHost`、`VirtualDisplayConfig`、`VirtualScreenClient`，负责虚拟副屏创建、安全 DPI 计算、Direct Surface 帧流泵与横屏自动扶正。 |
| `vision/` | `LocalVision`（OpenCV 多尺度模板匹配 + 自动边缘抠图）、`TeachRecorder`（视觉示教录制）、`CaptureBridge`（全屏框选截屏桥）。 |
| `ocr/` | `OcrEngine`，基于 ML Kit 的离线中文文字识别。 |
| `rules/` | `AppProfile`、`ScreenRule`、`TemplateStore`、`TemplateMatcher`，管理应用配置、规则合集、连续动作链、循环块与模板文件。 |
| `analyze/` | `Analyzer`，根据步骤类型按需调度 OpenCV 或 OCR，避免无效计算。 |
| `automation/` | `AutomationRunner`、`RunnerPolicy`、`RuleVerifier`、`RunLog`、`AlertNotifier`，顺序/循环状态机执行引擎与运行日志。 |
| `settings/` | `AppSettings`、`PrefsCompat`，管理运行阈值、悬浮窗模式、界面风格与兼容本地存储。 |
| `ui/` | Jetpack Compose 页面（首页、步骤与规则合集、日志、设置）、悬浮小窗 `OverlayPanel` 与框选裁剪页 `CaptureCropActivity`。 |

## 3. 本地数据存储

所有数据均保存在应用私有目录，卸载即清除：
- `SharedPreferences`：`xiaoti_settings`、`xiaoti_apps`、`xiaoti_progress`、`xiaoti_run_target`、`xiaoti_virtual_display`
- 私有文件目录：`filesDir/templates/`（模板 PNG）、`filesDir/run.log`（运行日志）、`filesDir/lab_records/`（调试测试记录）
