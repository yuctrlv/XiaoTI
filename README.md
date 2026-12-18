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
| 🖥️ **后台隐身虚拟副屏** | 通过 Shizuku 创建 16:9 横屏虚拟副屏与 Direct Surface 抓帧，**主屏照常刷视频聊天**，游戏在后台静默运行，**任务完成后可选择保持原样、关闭副屏或全部关闭**。 |
| 💰 **实时物价与智能选品** | 接入 `moligod.com` 特勤处实时制造利润排行，支持「自动造最赚（按各台实际 Lv.1~3 自动过滤）/ 锁定指定道具 / 仅收菜」三模式与长按拉黑。 |
| 🛡️ **慢推防甩飞 + 防买错铁闸** | 制造列表无惯性慢推查找 + OCR 重合率双保险判底；选中道具后**二次核对右侧详情标题**，核对不符绝不买材料下单。 |
| ⏱️ **倒计时识别定时闭环** | 自动识别 4 个制造台实时等级与剩余倒计时，开启自动续造后按最短剩余时间预约闹钟，首页实时展示各台预计完成时间；锁屏漏跑解锁后自动 5 秒可取消补跑。 |
| 📸 **带图日志一键排查** | 异常卡点自动保存现场截图，支持一键导出含 `run.log` 与现场截图的 `.zip` 诊断包。 |
| 🎨 **双风格 + 7 种主题色** | 支持 Material You / 澎湃极简风、深浅色模式及 7 种自选主题色，支持运行时自动静音与随时手动重开悬浮窗。 |

---

## 🚀 快速上手

> **游戏帧率提醒**：使用副屏后，下次从主屏进入游戏时，帧率档位可能与之前不同。原因尚未确认。建议开局前检查游戏内的画面设置，按需调回常用档位。

1. **准备环境**：Android 8.0+ 手机，安装并启动 [Shizuku](https://shizuku.rikka.app/)（无线调试 / USB 调试 / Root 均可）。
2. **开启后台权限**：按新手引导开启 **悬浮窗权限**、**忽略电池优化**、**精确闹钟**；如需定时收菜，请在系统设置开启 **「后台弹出界面」「自启动」** 并在最近任务界面给小替 **加锁 🔒**。
3. **配置制造台**：在首页勾选需要巡检的制造台，点开对应制造台选择「自动造最赚」「指定道具」或「仅收菜」，按需开启「材料不足时自动购买补齐」。
4. **一键启动 / 定时**：点击 **开始运行** 可执行一轮。需要连续运行时，在设置打开 **自动续造**。小替在最早制造完成时间之后 2 分钟执行。没有有效倒计时时不预约，可手动运行一次来识别制造时间。开启夜间免打扰后，01:00 至 08:00 的预约顺延到早上 8 点。

<details>
<summary><b>📱 各品牌手机 Shizuku & 后台保活 3 步速查表（点此展开）</b></summary>

| 品牌 / 系统 | Shizuku 启动注意 | 定时收菜后台保活必开项 |
|---|---|---|
| **小米 / 红米（HyperOS / MIUI）** | 开发者选项开启 **USB 调试** + **USB 调试（安全设置）** + **无线调试**，关闭「MIUI 优化」前先确认是否必需（通常无需关闭） | 应用详情 → **自启动** 开启 + **省电策略选「无限制」** + 其他权限开启 **「后台弹出界面」** + 最近任务下拉加锁 🔒 |
| **OPPO / 一加 / 真我（ColorOS）** | 开发者选项开启 **无线调试**，部分机型需开启 **「禁止权限监控」** | 应用详情 → 耗电管理开启 **「允许完全后台行为」** + **允许自启动** + 最近任务菜单点 **锁定** |
| **vivo / iQOO（OriginOS）** | 开发者选项开启 **USB 调试** + **无线调试** | 应用详情 → 耗电管理选 **「允许后台高耗电」** + 权限管理开启 **「后台弹出界面」「自启动」** + 最近任务下拉锁定 |
| **华为 / 荣耀（HarmonyOS / MagicOS）** | 开发者选项开启 **无线调试**（或电脑 ADB 激活 Shizuku） | 手机管家 → 应用启动管理 → 找到小替改为 **手动管理（全开允许自启动/关联启动/后台活动）** + 最近任务下拉加锁 |
| **三星（One UI）** | 开发者选项开启 **无线调试** 即可直接配对 Shizuku | 应用详情 → 电池选 **「不受限制」** + 开启「出现在顶部」悬浮窗权限 + 最近任务点击图标选 **「保持打开」** |

> 💡 **提示**：若手机处于深睡锁屏导致定时闹钟被系统推迟，解锁亮屏后小替会自动弹出 **5 秒可取消补跑通知**，不会漏收！

</details>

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

- 感谢 [MAA（MaaAssistantArknights）](https://github.com/MaaAssistantArknights/MaaAssistantArknights) 开源自动化框架理念，以及同类型开源项目 [MaaDeltaForce（MaaDFM）](https://github.com/MaaDeltaForce/MaaDeltaForce) 提供的特勤处状态机思路与实时物价接入参考。
- 感谢 [moligod.com](https://moligod.com/) 提供的《三角洲行动》特勤处实时制造利润快照数据。
- 悬浮窗 Compose 生命周期宿主与虚拟副屏视口设计参考了 [Mika](https://github.com/wangzan101/Mika)（Apache License 2.0）。
- 感谢 [Shizuku](https://github.com/RikkaApps/Shizuku)、[OpenCV](https://opencv.org/)、[Google ML Kit](https://developers.google.com/ml-kit) 与 [Miuix](https://github.com/compose-miuix-ui/miuix) 开源生态。
