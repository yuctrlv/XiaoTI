package com.xiaoti.auto.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

object AppSettings {

    private const val PREFS = "xiaoti_settings"

    const val KEY_DEBUG = "debug_mode"
    const val KEY_RUN_LOG = "run_log"
    const val KEY_THRESHOLD = "match_threshold"
    const val KEY_MAX_RETRY = "max_retry"
    const val KEY_OVERLAY = "control_overlay"
    const val DEFAULT_FRAME_TIMEOUT = 15

    // 兼容历史的不限时、45 秒等档位；更短的自定义时限仍然有效。
    fun resolveFrameTimeout(seconds: Int): Int =
        if (seconds <= 0) DEFAULT_FRAME_TIMEOUT else seconds.coerceIn(5, DEFAULT_FRAME_TIMEOUT)

    const val KEY_FRAME_TIMEOUT = "frame_timeout"
    const val KEY_CROP_MAIN_SCREEN = "crop_main_screen"
    const val KEY_UI_STYLE = "ui_style"
    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_ACCENT_COLOR = "accent_color"
    const val KEY_AUTO_OPEN_PREVIEW = "auto_open_preview"
    const val KEY_KILL_ON_CLOSE = "kill_on_close"
    const val KEY_AUTO_CLOSE_DISPLAY = "auto_close_display_on_finish"
    private const val KEY_CLOSE_SESSION = "close_session_on_success"
    const val KEY_HUMANIZE_LEVEL = "humanize_level"
    const val KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted_v2"
    const val KEY_ONBOARDING_DONE = "onboarding_done_v2"
    const val KEY_SCHEDULE_ENABLED = "schedule_enabled"
    const val KEY_SCHEDULE_NEXT_MS = "schedule_next_ms"
    const val KEY_QUIET_ENABLED = "quiet_hours_enabled"
    const val KEY_QUIET_START = "quiet_start_hour"
    const val KEY_QUIET_END = "quiet_end_hour"
    const val KEY_MUTE_DURING_RUN = "mute_during_run"
    const val KEY_AUTO_BUY_MATERIALS = "auto_buy_materials"
    const val KEY_DRY_RUN_MODE = "dry_run_mode"
    const val KEY_DFM_STATIONS = "dfm_stations_json"
    const val KEY_RUN_DISPLAY_MODE = "run_display_mode"
    const val KEY_QQ_MAIN_RELAY = "qq_main_screen_relay"

    /** 运行画面模式：默认虚拟副屏不打扰主屏；主屏直跑作为副屏不兼容机型的通用兼容模式 */
    enum class RunDisplayMode(val label: String, val desc: String) {
        VIRTUAL("虚拟副屏", "在后台虚拟副屏运行，不打扰主屏正常使用（推荐）"),
        MAIN("主屏直跑", "直接在手机主屏启动游戏并识别，完成后自动退出；适合虚拟副屏不兼容的机型"),
    }

    /** 三角洲特勤处单个制造台配置（autoProfit=true 跟随利润第1名；否则按 selectedItem；为空表示只收菜不续造） */
    data class DfmStationConfig(
        val id: String,
        val name: String,
        val enabled: Boolean = true,
        val selectedItem: String = "",
        val items: List<String> = emptyList(),
        /** true = 自动跟随当前每小时利润最高道具；false = 使用手动指定的 selectedItem */
        val autoProfit: Boolean = false,
        /** 制造台等级上限（1 / 2 / 3，用于过滤高阶未解锁配方） */
        val level: Int = 3,
        /** 已拉黑/未解锁的道具名列表（自动利润推荐时跳过） */
        val excludedItems: List<String> = emptyList(),
        /** 最近拉取或内置兜底的利润 Top 推荐名列表（按每小时利润降序） */
        val recommendedItems: List<String> = emptyList(),
        /** 预计制造完成时间戳（毫秒，0 = 未在制造/未知；>0 且已过时提示可领取） */
        val finishAtMs: Long = 0L,
    ) {
        /** 实际生效的首选续造道具（空串 = 仅收菜不续造） */
        fun effectiveSelectedItem(): String {
            if (!autoProfit) return selectedItem.trim()
            val excl = excludedItems.map { it.trim().lowercase() }.toSet()
            return recommendedItems.firstOrNull { it.isNotBlank() && it.trim().lowercase() !in excl }
                ?: selectedItem.trim()
        }

        /** 自动利润模式下的第 2 名备选续造道具（首选滑到底未找到时柔性顺延） */
        fun effectiveFallbackItem(): String {
            if (!autoProfit) return ""
            val primary = effectiveSelectedItem()
            val excl = excludedItems.map { it.trim().lowercase() }.toSet()
            return recommendedItems.firstOrNull {
                it.isNotBlank() &&
                    !it.equals(primary, ignoreCase = true) &&
                    it.trim().lowercase() !in excl
            }.orEmpty()
        }
    }

    /** 预留给后续物价比价推荐接入的数据源接口 */
    interface CraftRecommendationSource {
        suspend fun recommendItems(stationId: String): List<String>
    }

    fun defaultDfmStations(): List<DfmStationConfig> = listOf(
        DfmStationConfig("tech", "技术中心", true, "", emptyList()),
        DfmStationConfig("workbench", "工作台", true, "", emptyList()),
        DfmStationConfig("pharmacy", "制药台", true, "", emptyList()),
        DfmStationConfig("armor", "防具台", true, "", emptyList()),
    )

    /**
     * 界面视觉风格：支持在设置里一键切换两套 LSPosed 风格（零假阴影厚边）。
     */
    enum class UiStyle(val label: String, val desc: String) {
        MATERIAL_YOU("Material You（MD3）", "LSPosed 经典柔和色调卡片与圆角分层"),
        HYPEROS("澎湃极简风", "纯平无描边分组卡片、深色纯黑 AMOLED 质感"),
    }

    enum class ThemeMode(val label: String) {
        SYSTEM("跟随系统"),
        LIGHT("浅色"),
        DARK("深色"),
    }

    /** 用户自选主题色：只替换主色与高亮容器，背景、警告色与错误色保持高对比度 */
    enum class AccentColor(val label: String, val previewHex: Long) {
        TACTICAL_GREEN("战术绿", 0xFF34C759),
        OCEAN_BLUE("海蓝", 0xFF4FA3FF),
        HACHIWARE_BLUE("小八蓝", 0xFF7EB6E6),
        AMBER("琥珀", 0xFFFFB020),
        SAKURA_PINK("樱粉", 0xFFFF7EB3),
        GRAPE_PURPLE("葡萄紫", 0xFFB69CFF),
        SYSTEM_WALLPAPER("跟随壁纸", 0xFF34C759),
    }

    /** 拟人化防风控强度：随机偏移 + 随机按压时长 + 随机步骤间隔 */
    enum class HumanizeLevel(val label: String, val desc: String) {
        OFF("关闭", "点击正中心、固定间隔，仅推荐开发调试使用"),
        STANDARD("标准", "框内小范围随机偏移、45~110ms 按压与自然停顿"),
        STRONG("强", "更宽随机偏移与更长随机停顿，模拟真人慢速操作"),
    }

    /**
     * 悬浮窗显示模式（关闭 / 仅运行时 / 始终显示）。
     * 保留原有枚举名 IN_APP / OVERLAY，100% 兼容老用户存盘数据。
     */
    enum class Panel(val label: String, val desc: String) {
        IN_APP("关闭", "不显示悬浮球，只在 App 内操作"),
        OVERLAY("仅运行时", "开始自动运行时弹出，结束后自动收起"),
        ALWAYS("始终显示", "启动小替时显示，选择「全部关闭」后会一起关闭"),
    }

    enum class Completion(val label: String, val description: String) {
        KEEP("保持原样", "保留副屏和游戏，方便继续操作"),
        DISPLAY("关闭副屏", "仅关闭副屏，游戏可能回到主屏"),
        EXIT("全部关闭", "关闭悬浮窗和副屏，同时退出游戏"),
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
        /** 普通识别步骤的等待上限（秒） */
        val frameTimeout: Int = DEFAULT_FRAME_TIMEOUT,
        /** 悬浮球「框选截模板」默认截取来源：true=当前主屏，false=虚拟副屏 */
        val cropMainScreen: Boolean = true,
        /** 界面视觉风格（MD3 / 澎湃极简） */
        val uiStyle: UiStyle = UiStyle.MATERIAL_YOU,
        /** 深浅色主题模式 */
        val themeMode: ThemeMode = ThemeMode.SYSTEM,
        /** 用户自选主题色 */
        val accentColor: AccentColor = AccentColor.TACTICAL_GREEN,
        /** 展开悬浮窗/启动运行时自动打开副屏实时画面（默认开，方便随时查看与人工接管） */
        val autoOpenPreview: Boolean = true,
        /** 结束副屏时彻底关闭目标应用进程（removeTask + force-stop，防弹回前台或挂后台耗电） */
        val killOnClose: Boolean = true,
        val completion: Completion = Completion.EXIT,
        /** 拟人化点击防风控强度 */
        val humanizeLevel: HumanizeLevel = HumanizeLevel.STANDARD,
        /** 首次进入风险告知与免责声明是否已勾选同意 */
        val disclaimerAccepted: Boolean = false,
        /** 首次进入新手引导是否已完成 */
        val onboardingDone: Boolean = false,
        /** 定时自动收菜总开关 */
        val scheduleEnabled: Boolean = false,
        /** 下一次预计触发时间戳（毫秒，0 = 未预约） */
        val scheduleNextTriggerMs: Long = 0L,
        /** 免打扰时段开关 */
        val quietHoursEnabled: Boolean = false,
        val quietStartHour: Int = 1,
        val quietEndHour: Int = 8,
        /** 运行期间自动静音游戏媒体音量，结束后恢复 */
        val muteDuringRun: Boolean = true,
        /** 材料不足时自动购买补齐（默认关，保护哈夫币） */
        val autoBuyMaterials: Boolean = false,
        /** 旧版兼容，仅保留已启用用户的购买和生产拦截。 */
        val dryRunMode: Boolean = false,
        /** 特勤处 4 个制造台配置 */
        val dfmStations: List<DfmStationConfig> = defaultDfmStations(),
        /** 运行画面模式（虚拟副屏 / 主屏直跑） */
        val runDisplayMode: RunDisplayMode = RunDisplayMode.VIRTUAL,
        /** 虚拟副屏模式下，若 QQ 授权页被系统（如澎湃 HyperOS）弹回主屏，临时在主屏接力完成授权 */
        val qqMainScreenRelay: Boolean = true,
    ) {
        val isMainDisplayMode: Boolean get() = runDisplayMode == RunDisplayMode.MAIN
    }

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
            frameTimeout = resolveFrameTimeout(p.getInt(KEY_FRAME_TIMEOUT, DEFAULT_FRAME_TIMEOUT)),
            cropMainScreen = p.getBoolean(KEY_CROP_MAIN_SCREEN, true),
            uiStyle = runCatching { UiStyle.valueOf(p.getString(KEY_UI_STYLE, UiStyle.MATERIAL_YOU.name)!!) }
                .getOrDefault(UiStyle.MATERIAL_YOU),
            themeMode = runCatching { ThemeMode.valueOf(p.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name)!!) }
                .getOrDefault(ThemeMode.SYSTEM),
            accentColor = runCatching { AccentColor.valueOf(p.getString(KEY_ACCENT_COLOR, AccentColor.TACTICAL_GREEN.name)!!) }
                .getOrDefault(AccentColor.TACTICAL_GREEN),
            autoOpenPreview = p.getBoolean(KEY_AUTO_OPEN_PREVIEW, true),
            killOnClose = p.getBoolean(KEY_KILL_ON_CLOSE, true),
            completion = Completion.entries.find { it.name == p.getString("completion_action", null) } ?: when {
                p.getBoolean(KEY_CLOSE_SESSION, false) -> Completion.EXIT
                !p.getBoolean(KEY_AUTO_CLOSE_DISPLAY, true) -> Completion.KEEP
                p.getBoolean(KEY_KILL_ON_CLOSE, true) -> Completion.EXIT
                else -> Completion.DISPLAY
            },
            humanizeLevel = runCatching { HumanizeLevel.valueOf(p.getString(KEY_HUMANIZE_LEVEL, HumanizeLevel.STANDARD.name)!!) }
                .getOrDefault(HumanizeLevel.STANDARD),
            disclaimerAccepted = p.getBoolean(KEY_DISCLAIMER_ACCEPTED, false),
            onboardingDone = p.getBoolean(KEY_ONBOARDING_DONE, false),
            scheduleEnabled = p.getBoolean(KEY_SCHEDULE_ENABLED, false),
            scheduleNextTriggerMs = p.getLong(KEY_SCHEDULE_NEXT_MS, 0L).coerceAtLeast(0L),
            quietHoursEnabled = p.getBoolean(KEY_QUIET_ENABLED, false),
            quietStartHour = p.getInt(KEY_QUIET_START, 1).coerceIn(0, 23),
            quietEndHour = p.getInt(KEY_QUIET_END, 8).coerceIn(0, 23),
            muteDuringRun = p.getBoolean(KEY_MUTE_DURING_RUN, true),
            autoBuyMaterials = p.getBoolean(KEY_AUTO_BUY_MATERIALS, false),
            dryRunMode = p.getBoolean(KEY_DRY_RUN_MODE, false),
            dfmStations = parseStations(p.getString(KEY_DFM_STATIONS, null)),
            runDisplayMode = runCatching { RunDisplayMode.valueOf(p.getString(KEY_RUN_DISPLAY_MODE, RunDisplayMode.VIRTUAL.name)!!) }
                .getOrDefault(RunDisplayMode.VIRTUAL),
            qqMainScreenRelay = p.getBoolean(KEY_QQ_MAIN_RELAY, true),
        )
    }

    internal fun parseStations(raw: String?): List<DfmStationConfig> {
        if (raw.isNullOrBlank()) return defaultDfmStations()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val list = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id", "").trim()
                val name = o.optString("name", "").trim()
                if (id.isBlank() || name.isBlank()) return@mapNotNull null
                val itemsArr = o.optJSONArray("items")
                val items = if (itemsArr != null) {
                    (0 until itemsArr.length()).mapNotNull { j ->
                        itemsArr.optString(j, "").trim().takeIf { it.isNotBlank() }
                    }
                } else emptyList()
                val exclArr = o.optJSONArray("excludedItems")
                val excluded = if (exclArr != null) {
                    (0 until exclArr.length()).mapNotNull { j ->
                        exclArr.optString(j, "").trim().takeIf { it.isNotBlank() }
                    }
                } else emptyList()
                val recArr = o.optJSONArray("recommendedItems")
                val recommended = if (recArr != null) {
                    (0 until recArr.length()).mapNotNull { j ->
                        recArr.optString(j, "").trim().takeIf { it.isNotBlank() }
                    }
                } else emptyList()
                val rawSelected = o.optString("selectedItem", "").trim()
                val fixedSelected = when (rawSelected) {
                    "灵眼3/7测距狙击瞄准镜" -> "灵眼3/7弹道计算狙击镜"
                    "SCARH战斗步枪" -> "SCAR-H战斗步枪"
                    else -> rawSelected
                }
                val fixedRecommended = recommended.map {
                    when (it) {
                        "灵眼3/7测距狙击瞄准镜" -> "灵眼3/7弹道计算狙击镜"
                        "SCARH战斗步枪" -> "SCAR-H战斗步枪"
                        else -> it
                    }
                }
                DfmStationConfig(
                    id = id,
                    name = name,
                    enabled = o.optBoolean("enabled", true),
                    selectedItem = fixedSelected,
                    items = items,
                    autoProfit = o.optBoolean("autoProfit", false),
                    level = o.optInt("level", 3).coerceIn(1, 3),
                    excludedItems = excluded,
                    recommendedItems = fixedRecommended,
                    finishAtMs = o.optLong("finishAtMs", 0L).coerceAtLeast(0L),
                )
            }
            list.ifEmpty { defaultDfmStations() }
        }.getOrDefault(defaultDfmStations())
    }

    internal fun encodeStations(list: List<DfmStationConfig>): String {
        val arr = org.json.JSONArray()
        list.forEach { st ->
            val itemsArr = org.json.JSONArray()
            st.items.forEach { itemsArr.put(it) }
            val exclArr = org.json.JSONArray()
            st.excludedItems.forEach { exclArr.put(it) }
            val recArr = org.json.JSONArray()
            st.recommendedItems.forEach { recArr.put(it) }
            arr.put(
                org.json.JSONObject()
                    .put("id", st.id)
                    .put("name", st.name)
                    .put("enabled", st.enabled)
                    .put("selectedItem", st.selectedItem)
                    .put("items", itemsArr)
                    .put("autoProfit", st.autoProfit)
                    .put("level", st.level)
                    .put("excludedItems", exclArr)
                    .put("recommendedItems", recArr)
                    .put("finishAtMs", st.finishAtMs),
            )
        }
        return arr.toString()
    }

    fun saveSchedule(context: Context, next: Long, enabled: Boolean = true) {
        prefs(context).edit {
            remove("schedule_interval_hours")
            putBoolean(KEY_SCHEDULE_ENABLED, enabled)
            putLong(KEY_SCHEDULE_NEXT_MS, next)
        }
    }

    fun observeSchedule(context: Context, changed: () -> Unit): () -> Unit {
        val p = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_SCHEDULE_NEXT_MS || key == KEY_SCHEDULE_ENABLED) changed()
        }
        p.registerOnSharedPreferenceChangeListener(listener)
        return { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // 预约由 HarvestScheduler 独立保存，避免旧界面快照覆盖后台预约。

    fun save(context: Context, s: Snapshot) {
        prefs(context).edit {
            putBoolean(KEY_DEBUG, s.debugMode)
                .putBoolean(KEY_RUN_LOG, s.runLog)
                .putFloat(KEY_THRESHOLD, s.threshold)
                .putInt(KEY_MAX_RETRY, s.maxRetry)
                .putString(KEY_OVERLAY, s.panel.name)
                .putInt(KEY_FRAME_TIMEOUT, s.frameTimeout)
                .putBoolean(KEY_CROP_MAIN_SCREEN, s.cropMainScreen)
                .putString(KEY_UI_STYLE, s.uiStyle.name)
                .putString(KEY_THEME_MODE, s.themeMode.name)
                .putString(KEY_ACCENT_COLOR, s.accentColor.name)
                .putBoolean(KEY_AUTO_OPEN_PREVIEW, s.autoOpenPreview)
                .putBoolean(KEY_KILL_ON_CLOSE, s.killOnClose)
                .putString("completion_action", s.completion.name)
                .putBoolean(KEY_AUTO_CLOSE_DISPLAY, s.completion != Completion.KEEP)
                .putBoolean(KEY_CLOSE_SESSION, s.completion == Completion.EXIT)
                .putString(KEY_HUMANIZE_LEVEL, s.humanizeLevel.name)
                .putBoolean(KEY_DISCLAIMER_ACCEPTED, s.disclaimerAccepted)
                .putBoolean(KEY_ONBOARDING_DONE, s.onboardingDone)
                .putBoolean(KEY_QUIET_ENABLED, s.quietHoursEnabled)
                .putInt(KEY_QUIET_START, s.quietStartHour)
                .putInt(KEY_QUIET_END, s.quietEndHour)
                .putBoolean(KEY_MUTE_DURING_RUN, s.muteDuringRun)
                .putBoolean(KEY_AUTO_BUY_MATERIALS, s.autoBuyMaterials)
                .putBoolean(KEY_DRY_RUN_MODE, s.dryRunMode)
                .putString(KEY_DFM_STATIONS, encodeStations(s.dfmStations))
                .putString(KEY_RUN_DISPLAY_MODE, s.runDisplayMode.name)
                .putBoolean(KEY_QQ_MAIN_RELAY, s.qqMainScreenRelay)
        }
    }
}
