# 贡献指南

## 先看这里

这个项目的定位是**个人自用的半自动辅助工具**，不是外挂。

提交 PR 之前请确认你的改动不违反下面任何一条红线：

- 不代替用户登录
- 不保存任何账号信息（密码、Cookie、剪贴板）
- 不做过夜静默挂机
- 不绕系统锁屏
- 不修改目标 App 内存、不破解客户端

违反红线的 PR 会被直接关闭，不做讨论。

## 开发环境

| 项目 | 要求 |
|---|---|
| JDK | 21 |
| Android SDK | compileSdk 36 |
| Gradle | 8.14.x（工程自带 wrapper） |
| Kotlin | 2.2.x |

编译：

```bash
./gradlew :app:assembleDebug
```

## 代码风格

- Kotlin 官方风格，4 空格缩进
- 关键逻辑写中文注释，讲**为什么**而不是**做了什么**
- 新加的日志统一用 `Log.i(TAG, ...)`，TAG 用 `DFM-` 前缀（见 [ARCHITECTURE.md](ARCHITECTURE.md#日志标签)）
- 面向 UI 的状态用 `StateFlow`，别用 `LiveData`

## 改服务端代码要记得做的事

如果你改了 `service/` 或 `virtual/` 目录下的代码（也就是跑在 UserService 进程里的那部分），
**必须**把 `VirtualScreenClient.SERVICE_VERSION` 加一。

否则 Shizuku 会复用旧的 UserService 进程，你的改动不会生效，而且很难排查。

## 加一个规则动作

规则动作只有三种，定义在 `rules/ScreenRule.kt` 的 `RuleAct` 里：

```kotlin
enum class RuleAct { TAP, NOTIFY, NOTHING }
```

要加第四种（比如「滑动」「等待」），做三件事：

1. `RuleAct` 加枚举值
2. `automation/AutomationRunner.kt` 的 `actOn()` 加一个 `when` 分支
3. `ui/RulesPage.kt` 的 `RuleDialog` 加一个 `ActChip` 和对应的输入区

**不要在 `actOn()` 里加业务判断**（比如「如果界面像未登录就不点」）。
所有「什么情况做什么」都应该是用户写的规则，代码只负责执行。

## 不要写死任何业务规则

这是最容易犯的错。曾经有过 `builtin_not_logged_in` 这种内置安全线，
后来被删掉了 —— 因为它等于工具替用户做决定，和「规则驱动」的设计相反。

**判断标准**：如果这段代码里出现了某个特定游戏/App 的中文字符串，
那它大概率应该是一条规则，而不是一行 `if`。

## 改打分公式要谨慎

「现在最像哪一步」完全由 `rules/ScreenRule.kt` 里的 `Matcher.score` 决定：

```
coverage = 命中词数 / 总词数
score    = coverage * 0.8 + avg * 0.2
```

调这两个权重会直接改变所有用户已有规则的行为，属于破坏性改动。
真要调，请在 PR 里附上「改动前后同一批画面上的排序对比」。

`coverage` 之所以占大头：一个词像到 0.95 可能只是碰巧，
三个词里出现两个基本跑不掉。别把权重反过来。

## 兼容性

改动涉及这些部分时，请在不同 Android 版本/ROM 上测一下，或者在 PR 里说明没测：

- `VirtualDisplay` 的 flag 组合（不同 ROM 支持度差异大）
- `ShellContextFactory` 的反射（`ActivityThread` 内部结构随版本变）
- `input -d` 命令（不同版本参数位置可能不同）
- `ImageReader` 的并发访问（`VirtualDisplayHost.grabFrameJpegScaled` 上的
  `grabLock` 不能去掉，去掉会出现「画面正常但 OCR 返回 0 行」）

## 提交 PR

1. 一个 PR 只做一件事
2. 描述里说清楚：改了什么、为什么改、怎么验证的
3. 如果新增了用户可见的功能，同步更新 `docs/` 里对应的文档
4. 如果是 UI 改动，附一张截图
