# 🤖 XiaoTi Auto (小替)

[简体中文](README.md) | **English** | [⬇️ Direct Download Beta APK (`v1.2.0-beta.1`)](https://github.com/yuctrlv/XiaoTI/releases/download/v1.2.0-beta.1/XiaoTi-v1.2.0-beta.1.apk) | [All Releases](https://github.com/yuctrlv/XiaoTI/releases)

> ⚠️ **Pre-release / Beta Notice**: All current releases are **beta test builds** and still have known/unknown rough edges across different Android ROMs (virtual display compatibility, QQ OAuth cross-display routing, background keep-alive, and occasional OCR variations). If you run into any issues or have suggestions, please report them on [GitHub Issues](https://github.com/yuctrlv/XiaoTI/issues) (device model, ROM version, and redacted logs/screenshots help a lot!).

> A local Android automation assistant powered by **Shizuku Hidden Virtual Display + OpenCV Multi-Scale Template Matching + ML Kit Offline OCR** ✨  
> 🔒 **100% Offline & Local** · Zero network requests · Zero screenshot uploads · Keep using your main screen normally while target apps run silently in the background 🚀

---

## ✨ Key Highlights

- 🖥️ **Hidden Background Virtual Display (Rootless · Shizuku ADB / Root)**
  - Creates virtual displays on demand without wasting resources on app launch; supports 1-tap **Portrait / Landscape** presets with automatic safe DPI calculation.
  - **Direct Surface Streaming (~18 FPS)**: Zero disk I/O for frame capture, with automatic orientation detection and upright rotation for landscape apps.
  - **True Background Touch Injection**: Injects taps, swipes, and key events directly to the virtual display via `InputManagerGlobal`, and cleanly destroys the app on stop so it **never pops back to your main screen**.

- 🧠 **Dual-Engine Vision Recognition (OpenCV + Offline OCR)**
  - **Two-Stage Precision Matching**: Verifies the "Scene Anchor" first, then searches inside a locked **ROI (Region of Interest)** for the target button—eliminating false taps across screens 🎯
  - **OpenCV Multi-Scale Template Matching**: Dense `0.28x ~ 2.60x` scale pyramid + local fine-scan for reliable hits across different screen resolutions.
  - **ML Kit Offline Chinese/English OCR**: Ideal for text buttons, dynamic themes, and auto-scrolling long lists to locate text on demand.

- 🎬 **Three Effortless Ways to Create Steps**
  1. **🔴 Vision Teaching Recorder**: Start recording and tap through the flow once in the floating mini-window—XiaoTi automatically crops each tapped button using OpenCV edge detection and lets you merge action chains or wrap loops in one click!
  2. **✂️ Floating One-Stop Cropper**: Summon from the floating ball anytime to capture the screen and crop both the "Scene Anchor" and "Target Button" on one canvas.
  3. **🛠️ Pro Step Editor**: Fine-tune individual thresholds, multi-template rotation, single-card action chains, and step verification.

- 📂 **Clean & Flexible Workflow Orchestration**
  - **📁 Collapsible Rule Collections**: Group long lists of steps into named collapsible folders (e.g., `Setup`, `Daily Claim`) with group toggles, renaming, and ungrouping.
  - **🔁 Flexible Repeats & Loops**: Supports **per-step re-recognition repeats** (N times / Tap until gone / Infinite), **multi-step loop blocks**, and **post-finish resume / loop mode**.
  - **📦 Full JSON Backup & Restore**: Export or import your entire rule library in one tap.

- 🎨 **Minimal Dual-Style UI & Floating Mini-Window**
  - Switch between **Material You (MD3)** and **HyperOS Minimal** styles, with System / Light / Dark themes.
  - Draggable, auto-docking floating ball that expands into an interactive live virtual-screen controller.

---

## 🗂️ Project Structure

```text
app/src/main/
├── aidl/com/xiaoti/auto/IXiaotiService.aidl   # App ↔ Shizuku IPC interface
└── java/com/xiaoti/auto/
    ├── MainActivity.kt                        # Entry point & keep-alive bottom navigation
    ├── service/XiaotiUserService.kt           # Privileged UserService running in Shizuku
    ├── virtual/                               # Virtual display lifecycle, DPI & Direct Surface pump
    ├── vision/                                # OpenCV multi-scale matching, auto-crop & teaching recorder
    ├── ocr/OcrEngine.kt                       # ML Kit offline OCR engine
    ├── rules/                                 # App profiles, rule collections, chains & progress store
    ├── analyze/Analyzer.kt                    # On-demand OpenCV / OCR frame analyzer
    ├── automation/                            # State-machine runner, policy, logs & alerts
    ├── settings/                              # Preferences, UI themes & legacy storage migration
    └── ui/                                    # Jetpack Compose UI, floating panel & cropper
```

See [Architecture Docs](docs/ARCHITECTURE.md) for more details.

---

## 🚀 Quick Start & Build

> **Frame rate reminder** — After using the virtual display, you may find that the in-game frame rate setting has changed when you next launch the game on your main screen. The cause is unconfirmed. Check the graphics settings before starting a match and restore your preferred setting if needed.

### 📱 Requirements
- Android 8.0+ (`minSdk 26`, `targetSdk 36`)
- [Shizuku](https://shizuku.rikka.app/) installed and running (Wireless Debugging / USB Debugging / Root)

### 🛠️ Build from Source
Requires **JDK 17 or JDK 21** and Android SDK:

```bash
git clone https://github.com/yuctrlv/XiaoTI.git
cd XiaoTI
./gradlew :app:assembleDebug
```

Windows PowerShell:

```powershell
.\gradlew.bat :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

See [Build Guide](docs/BUILD.md) for troubleshooting.

---

## 🛡️ Privacy & Disclaimer

- 🔒 **100% Local & Offline**: No backend servers, no analytics, and no screen frames or rules ever leave your device.
- ⚠️ Intended strictly for personal study, accessibility, and general everyday automation research. Please comply with applicable laws and the Terms of Service of target applications.

---

## 🙏 Acknowledgments

- Floating Compose lifecycle host and virtual display viewport design inspired by [Mika](https://github.com/wangzan101/Mika) (Apache License 2.0).
- Built with [Shizuku](https://github.com/RikkaApps/Shizuku), [OpenCV](https://opencv.org/), [Google ML Kit](https://developers.google.com/ml-kit), and [Miuix](https://github.com/compose-miuix-ui/miuix).
