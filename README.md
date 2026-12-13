<p align="center">
  <img src="docs/mascot.jpg" width="180" style="border-radius: 28px;" alt="XiaoTi Mascot" />
</p>

<h1 align="center">小替（XiaoTi Auto）</h1>

<p align="center">
  <b>基于 Android 原生后台虚拟副屏的《三角洲行动》特勤处智能收菜与续造助手</b><br/>
  <sub>无需电脑 · 免 Root · 不占主屏 · 纯本地离线视觉识别</sub>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Shizuku-免Root后台副屏-4FA3FF?style=flat-square" alt="Shizuku" />
  <img src="https://img.shields.io/badge/Vision-OpenCV%20%2B%20MLKit%20OCR-FFB020?style=flat-square" alt="OpenCV + OCR" />
  <img src="https://img.shields.io/badge/Privacy-100%25%20本地离线-34C759?style=flat-square" alt="Local Offline" />
  <img src="https://img.shields.io/badge/License-MIT-B69CFF?style=flat-square" alt="MIT License" />
</p>

---

## ✨ 核心特性

| 能力 | 说明 |
|---|---|
| 🖥️ **后台隐身虚拟副屏** | 通过 Shizuku 创建 16:9 横屏虚拟副屏与 Direct Surface 抓帧，**主屏照常刷视频聊天**，游戏在后台静默运行，结束自动清理进程。 |
| 🧩 **分阶段合集隔离** | 每个「规则合集」作为独立执行沙盒，进入本阶段后**只匹配当前合集内的规则**，彻底杜绝跨界面置信度误判。 |
| 🔗 **前台选项真联动** | 首页勾选制造台（技术中心 / 工作台 / 制药台 / 防具台）、选「仅收菜」或指定续造弹药方案、开启「缺材料提醒」，执行时严格按选择走对应合集与分支。 |
| 🎯 **模板滑动 + 3 档力度** | 支持 OpenCV 模板图与文字双模自动滑动查找（轻柔微移 / 标准翻屏 / 大幅快翻），带框内安全点击子区、位置记忆与画面无变化到底检测。 |
| ⏱️ **倒计时识别定时闭环** | 支持「仅读倒计时不点击」步骤，巡检后自动取最短剩余时间 + 缓冲预约系统精确闹钟；若因锁屏漏跑，解锁桌面后自动弹出 5 秒可取消补跑。 |
| 📸 **未知位置报错留图** | 必经步骤超时未命中时，自动保存现场截图（环形保留最近 20 张）并在日志页直接点开查看大图，精准定位卡点与最高候选置信度。 |
| 🎨 **双风格 + 7 种主题色** | 支持 Material You / 澎湃极简风、深浅色模式及 7 种自选主题色，支持运行时自动静音游戏媒体音。 |

---

## 🚀 快速上手

1. **准备环境**：Android 8.0+ 手机，安装并启动 [Shizuku](https://shizuku.rikka.app/)（无线调试 / USB 调试 / Root 均可）。
2. **开启后台权限**：按引导开启 **悬浮窗权限**、**忽略电池优化**、**精确闹钟**；如需定时挂机，请在系统设置开启 **「后台弹出界面」「自启动」** 并在最近任务界面给小替 **加锁 🔒**。
3. **录制与绑定规则**：在「设置 → 开发者选项 → 规则步骤编辑器」中使用悬浮小窗录制或框选模板图，长按合集即可绑定到对应制造台与道具方案。
4. **一键启动 / 定时**：回到首页勾选要巡检的制造台与续造道具，点击 **开始运行** 或开启定时循环。

---

## 🛠️ 本地编译构建

需要 **JDK 17 / 21** 与 Android SDK：

```bash
git clone https://github.com/yuctrlv/XiaoTI.git
cd XiaoTI
./gradlew :app:assembleRelease
```

---

## 🛡️ 隐私与免责声明

- 🔒 **100% 本地离线运行**：无后端服务器、无埋点统计、不修改游戏内存与封包、不上传任何截图。
- ⚠️ **合规风险提示**：游戏厂商仍可能将自动化模拟点击行为判定为违规，存在封号风险，请斟酌使用，后果自负。

---

## 🙏 致谢

- 悬浮窗 Compose 生命周期宿主与虚拟副屏视口设计参考了 [Mika](https://github.com/wangzan101/Mika)（Apache License 2.0）。
- 感谢 [Shizuku](https://github.com/RikkaApps/Shizuku)、[OpenCV](https://opencv.org/)、[Google ML Kit](https://developers.google.com/ml-kit) 与 [Miuix](https://github.com/compose-miuix-ui/miuix) 开源生态。
