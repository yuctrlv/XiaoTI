package com.xiaoti.auto.settings

import android.content.Context
import android.content.SharedPreferences

object AppSettings {

    private const val PREFS = "xiaoti_settings"

    const val KEY_DEBUG = "debug_mode"
    const val KEY_RUN_LOG = "run_log"
    const val KEY_THRESHOLD = "match_threshold"
    const val KEY_MAX_RETRY = "max_retry"
    const val KEY_OVERLAY = "control_overlay"
    const val KEY_FRAME_TIMEOUT = "frame_timeout"
    const val KEY_CROP_MAIN_SCREEN = "crop_main_screen"
    const val KEY_UI_STYLE = "ui_style"
    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_AUTO_OPEN_PREVIEW = "auto_open_preview"
    const val KEY_KILL_ON_CLOSE = "kill_on_close"

    /**
     * 界面视觉风格：支持在设置里一键切换两套 LSPosed 风格（零假阴影厚边）。
     */
    enum class UiStyle(val label: String, val desc: String) {
        MATERIAL_YOU("Material You（MD3）", "LSPosed 经典莫奈动态取色与柔和色调卡片"),
        HYPEROS("澎湃极简风", "纯平无描边分组卡片、深色纯黑 AMOLED 质感"),
    }

    enum class ThemeMode(val label: String) {
        SYSTEM("跟随系统"),
        LIGHT("浅色"),
        DARK("深色"),
    }

    /**
     * 悬浮窗显示模式（关闭 / 仅运行时 / 始终显示）。
     * 保留原有枚举名 IN_APP / OVERLAY，100% 兼容老用户存盘数据。
     */
    enum class Panel(val label: String, val desc: String) {
        IN_APP("关闭", "不显示悬浮球，只在 App 内操作"),
        OVERLAY("仅运行时", "开始自动运行时弹出，结束后自动收起"),
        ALWAYS("始终显示", "常驻屏幕边缘，随时看副屏或全局框选截模板"),
    }

    data class Snapshot(
        /** 开发者 / 调试模式，默认关。开启后在「步骤」与规则编辑器中显示即时验证、点击测试与历史测试记录 */
        val debugMode: Boolean = false,
        /** 运行日志，默认开。排查问题全靠它 */
        val runLog: Boolean = true,
        /** 匹配阈值，0~1。同时控制 OCR 与 OpenCV 默认达标线 */
        val threshold: Float = 0.7f,
        /** 一步最多试几次，超了就停 */
        val maxRetry: Int = 3,
        /** 悬浮窗显示模式 */
        val panel: Panel = Panel.IN_APP,
        /** 画面无变化等待多久后暂停提醒（秒）；0 = 一直等待不主动超时 */
        val frameTimeout: Int = 45,
        /** 悬浮球「框选截模板」默认截取来源：true=当前主屏，false=虚拟副屏 */
        val cropMainScreen: Boolean = true,
        /** 界面视觉风格（MD3 / 澎湃极简） */
        val uiStyle: UiStyle = UiStyle.MATERIAL_YOU,
        /** 深浅色主题模式 */
        val themeMode: ThemeMode = ThemeMode.SYSTEM,
        /** 展开悬浮窗/启动运行时自动打开副屏实时画面（默认开，方便随时查看与人工接管） */
        val autoOpenPreview: Boolean = true,
        /** 结束副屏时彻底关闭目标应用进程（removeTask + force-stop，防弹回前台或挂后台耗电） */
        val killOnClose: Boolean = true,
    )

    private fun prefs(context: Context): SharedPreferences =
        PrefsCompat.open(context, PREFS, "settings")

    fun load(context: Context): Snapshot {
        val p = prefs(context)
        return Snapshot(
            debugMode = p.getBoolean(KEY_DEBUG, false),
            runLog = p.getBoolean(KEY_RUN_LOG, true),
            threshold = p.getFloat(KEY_THRESHOLD, 0.7f).coerceIn(0.4f, 0.95f),
            maxRetry = p.getInt(KEY_MAX_RETRY, 3).coerceIn(1, 10),
            panel = runCatching { Panel.valueOf(p.getString(KEY_OVERLAY, Panel.IN_APP.name)!!) }
                .getOrDefault(Panel.IN_APP),
            frameTimeout = p.getInt(KEY_FRAME_TIMEOUT, 45).let { if (it <= 0) 0 else it.coerceIn(5, 300) },
            cropMainScreen = p.getBoolean(KEY_CROP_MAIN_SCREEN, true),
            uiStyle = runCatching { UiStyle.valueOf(p.getString(KEY_UI_STYLE, UiStyle.MATERIAL_YOU.name)!!) }
                .getOrDefault(UiStyle.MATERIAL_YOU),
            themeMode = runCatching { ThemeMode.valueOf(p.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name)!!) }
                .getOrDefault(ThemeMode.SYSTEM),
            autoOpenPreview = p.getBoolean(KEY_AUTO_OPEN_PREVIEW, true),
            killOnClose = p.getBoolean(KEY_KILL_ON_CLOSE, true),
        )
    }

    fun save(context: Context, s: Snapshot) {
        prefs(context).edit()
            .putBoolean(KEY_DEBUG, s.debugMode)
            .putBoolean(KEY_RUN_LOG, s.runLog)
            .putFloat(KEY_THRESHOLD, s.threshold)
            .putInt(KEY_MAX_RETRY, s.maxRetry)
            .putString(KEY_OVERLAY, s.panel.name)
            .putInt(KEY_FRAME_TIMEOUT, s.frameTimeout)
            .putBoolean(KEY_CROP_MAIN_SCREEN, s.cropMainScreen)
            .putString(KEY_UI_STYLE, s.uiStyle.name)
            .putString(KEY_THEME_MODE, s.themeMode.name)
            .putBoolean(KEY_AUTO_OPEN_PREVIEW, s.autoOpenPreview)
            .putBoolean(KEY_KILL_ON_CLOSE, s.killOnClose)
            .apply()
    }
}
