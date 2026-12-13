package com.xiaoti.auto.rules

import com.xiaoti.auto.settings.PrefsCompat
import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 流程内的循环块：把 [startRuleId] .. [endRuleId]（含两端）打包为重复执行区间。
 * - [times] == 0 表示无限循环，直到命中 [untilRuleId] 或手动停止；
 * - [untilRuleId] 可指向本流程任意规则（例如「材料不足」提示），命中即立刻跳出循环。
 */
data class LoopBlock(
    val id: String,
    val startRuleId: String,
    val endRuleId: String,
    val times: Int = 0,
    val untilRuleId: String = "",
)

/**
 * 一个任务 = 一组连续的自动化流程，比如「每日签到」或「领取奖励」。
 * 同一个 App 可以有多个任务，它们各自有一串规则，串行跑。
 */
data class Task(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val rules: List<ScreenRule> = emptyList(),
    /** 前置条件：这些词都出现，这个任务才值得跑。空 = 无条件 */
    val precondition: List<String> = emptyList(),
    /** 流程内的循环块列表（向后兼容，旧配置默认为空） */
    val loops: List<LoopBlock> = emptyList(),
) {
    val steps: List<ScreenRule> get() = rules.filter { it.enabled }
    val stepCount: Int get() = steps.size
}

/** 一个 App 的一整套配置：可以有好几个任务，跑的时候按顺序一个接一个来 */
data class AppProfile(
    val packageName: String,
    val appName: String = "",
    /** 这个 App 的默认匹配阈值 */
    val threshold: Float = DEFAULT_THRESHOLD,
    val tasks: List<Task> = emptyList(),
) {
    val enabledTasks: List<Task> get() = tasks.filter { it.enabled }
    val title: String get() = appName.ifBlank { packageName }
    val stepTotal: Int get() = tasks.sumOf { it.stepCount }

    fun taskOf(id: String): Task? = tasks.firstOrNull { it.id == id }

    /** 扫描规则库中已绑定的续造道具方案名（来自 craftItemTemplates 或 craft:<道具>） */
    fun discoverStationCraftItems(stationId: String): List<String> =
        tasks.flatMap { it.rules }
            .filter { it.bindStation == stationId }
            .flatMap { r ->
                val fromMap = if (r.bindRole == "craft_slot") r.craftItemTemplates.keys.toList() else emptyList()
                val fromLegacy = if (r.bindRole.startsWith("craft:")) listOf(r.bindRole.removePrefix("craft:").trim()) else emptyList()
                fromMap + fromLegacy
            }
            .filter { it.isNotBlank() }
            .distinct()

    companion object {
        fun empty(packageName: String = "", appName: String = ""): AppProfile =
            AppProfile(packageName = packageName, appName = appName)
    }
}

/** 规则库：多个 App 各自的配置，全存在一个 JSON 里 */
object AppStore {
    private const val TAG = "XiaoTi-Store"
    private const val PREFS = "xiaoti_apps"
    private const val KEY_APPS = "apps_json"
    private const val VERSION = 1

    /**
     * 解析结果缓存。
     *
     * 规则页每动一下（拖一下顺序、开关一个步骤）都是「读全库 → 改一条 → 写全库」，
     * 以前每次都把整份 JSON 重新丢给 org.json 解析一遍，几十条规则时会明显卡手。
     * 这里用「原始 JSON 字符串」当版本号：prefs 里的字符串没变就直接交出上次的结果，
     * 变了（别的进程/别的入口写的）就老实重解析，不会读到过期数据。
     */
    private val cacheLock = Any()
    private var cachedRaw: String? = null
    private var cachedApps: List<AppProfile>? = null

    fun loadAll(context: Context): List<AppProfile> {
        val json = prefs(context).getString(KEY_APPS, null)
        if (json.isNullOrBlank()) return emptyList()
        synchronized(cacheLock) {
            if (json == cachedRaw) cachedApps?.let { return it }
        }
        val parsed = runCatching { parseAll(json) }
            .onFailure { Log.w(TAG, "规则库解析失败，先当空的", it) }
            .getOrDefault(emptyList())
        synchronized(cacheLock) {
            cachedRaw = json
            cachedApps = parsed
        }
        return parsed
    }

    fun saveAll(context: Context, apps: List<AppProfile>) {
        val json = writeAll(apps)
        // 用 commit 而不是 apply：规则是用户一条条手工编的，丢了没法重建。
        // apply 只是把内存里的值改了、写盘排进后台队列，进程这时候被杀就没了 ——
        // 而「保存完马上从最近任务里划掉」正是常见的用户动作。
        // 整份 JSON 通常只有几十 KB，同步写一次的代价远小于丢规则。
        val started = System.currentTimeMillis()
        val ok = prefs(context).edit().putString(KEY_APPS, json).commit()
        val cost = System.currentTimeMillis() - started
        if (!ok) Log.w(TAG, "规则写盘失败（磁盘满或权限问题），这次的修改没落地")
        else if (cost > 50) Log.w(TAG, "规则写盘用了 ${cost}ms，规则库已经有点大了")
        synchronized(cacheLock) {
            cachedRaw = json
            cachedApps = apps
        }
        Log.i(TAG, "已保存 ${apps.size} 个 App 的规则")
    }

    fun upsert(context: Context, profile: AppProfile): List<AppProfile> {
        val all = loadAll(context).toMutableList()
        val i = all.indexOfFirst { it.packageName == profile.packageName }
        // 这里必须保持「整份替换」的语义：规则页保存走的就是它，
        // 用户删掉最后一条规则时就是要 tasks 变空，不能在这儿「保护」。
        // 要防止「选已有 App 把规则清掉」，得在调用点（MainActivity 选 App 处）挡。
        if (i >= 0) all[i] = profile else all.add(profile)
        saveAll(context, all)
        return all
    }

    fun remove(context: Context, packageName: String): List<AppProfile> {
        val all = loadAll(context).filterNot { it.packageName == packageName }
        saveAll(context, all)
        return all
    }

    /** 把一整份列表存下去并原样返回，给「批量导入」这种一次只写一次盘的调用方用 */
    fun saveAndReturn(context: Context, apps: List<AppProfile>): List<AppProfile> {
        saveAll(context, apps)
        return apps
    }

    /** 导出成一个 JSON 数组，方便贴到聊天软件里备份 */
    fun exportJson(apps: List<AppProfile>): String =
        JSONArray().apply { apps.forEach { put(profileToJson(it)) } }.toString(2)

    /** 导入：认顶层数组、单个对象、{"apps":[...]} 三种写法 */
    fun importJson(text: String): List<AppProfile> {
        val s = text.trim()
        if (s.isEmpty()) return emptyList()
        return runCatching {
            when {
                s.startsWith("[") -> JSONArray(s).let { arr ->
                    (0 until arr.length()).mapNotNull { runCatching { profileFromJson(arr.getJSONObject(it)) }.getOrNull() }
                }
                else -> {
                    val root = JSONObject(s)
                    val inner = root.optJSONArray("apps")
                    if (inner != null) {
                        (0 until inner.length()).mapNotNull { runCatching { profileFromJson(inner.getJSONObject(it)) }.getOrNull() }
                    } else {
                        listOf(profileFromJson(root))
                    }
                }
            }.filter { it.packageName.isNotBlank() }
        }.onFailure { Log.w(TAG, "导入失败", it) }.getOrDefault(emptyList())
    }

    private fun prefs(context: Context) = PrefsCompat.open(context, PREFS, "apps")

    private fun writeAll(apps: List<AppProfile>): String =
        JSONObject().put("version", VERSION).put("apps", JSONArray().apply { apps.forEach { put(profileToJson(it)) } }).toString()

    private fun parseAll(json: String): List<AppProfile> {
        val root = JSONObject(json)
        val arr = root.optJSONArray("apps") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { runCatching { profileFromJson(arr.getJSONObject(it)) }.getOrNull() }
    }

    fun profileToJson(p: AppProfile): JSONObject = JSONObject().apply {
        put("packageName", p.packageName)
        if (p.appName.isNotBlank()) put("appName", p.appName)
        put("threshold", round2(p.threshold))
        put("tasks", JSONArray().apply { p.tasks.forEach { put(taskToJson(it)) } })
    }

    fun profileFromJson(o: JSONObject): AppProfile {
        val tasks = mutableListOf<Task>()
        o.optJSONArray("tasks")?.let { arr ->
            for (i in 0 until arr.length()) {
                runCatching { taskFromJson(arr.getJSONObject(i)) }.getOrNull()?.let { tasks.add(it) }
            }
        }
        // 老版本把规则存在 globalRules 里（那个概念已经删了）。
        // 读到就搬进一个任务里，不能直接丢了 —— 用户是照着界面老老实实写的。
        if (o.has("globalRules")) {
            val legacy = mutableListOf<ScreenRule>()
            o.optJSONArray("globalRules")?.let { arr ->
                for (i in 0 until arr.length()) {
                    runCatching { ruleFromJson(arr.getJSONObject(i)) }.getOrNull()?.let { legacy.add(it) }
                }
            }
            if (legacy.isNotEmpty()) {
                val spot = tasks.indexOfFirst { it.rules.isEmpty() }
                if (spot >= 0) {
                    tasks[spot] = tasks[spot].copy(rules = legacy)
                } else {
                    tasks.add(Task(id = "task_legacy", name = "规则", rules = legacy))
                }
            }
        }
        return AppProfile(
            packageName = o.optString("packageName", "").trim(),
            appName = o.optString("appName", "").trim(),
            threshold = o.optDouble("threshold", DEFAULT_THRESHOLD.toDouble()).toFloat(),
            tasks = tasks,
        )
    }

    private fun taskToJson(t: Task): JSONObject = JSONObject().apply {
        put("id", t.id)
        put("name", t.name)
        if (!t.enabled) put("enabled", false)
        if (t.precondition.isNotEmpty()) put("precondition", JSONArray(t.precondition))
        if (t.loops.isNotEmpty()) {
            put(
                "loops",
                JSONArray().apply {
                    t.loops.forEach { lp ->
                        put(
                            JSONObject().apply {
                                put("id", lp.id)
                                put("startRuleId", lp.startRuleId)
                                put("endRuleId", lp.endRuleId)
                                put("times", lp.times)
                                if (lp.untilRuleId.isNotBlank()) put("untilRuleId", lp.untilRuleId)
                            },
                        )
                    }
                },
            )
        }
        put("rules", JSONArray().apply { t.rules.forEach { put(ruleToJson(it)) } })
    }

    private fun taskFromJson(o: JSONObject): Task {
        val rules = mutableListOf<ScreenRule>()
        o.optJSONArray("rules")?.let { arr ->
            for (i in 0 until arr.length()) {
                runCatching { ruleFromJson(arr.getJSONObject(i)) }.getOrNull()?.let { rules.add(it) }
            }
        }
        val pre = mutableListOf<String>()
        o.optJSONArray("precondition")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i, "").trim().let { if (it.isNotEmpty()) pre.add(it) }
        }
        val loops = mutableListOf<LoopBlock>()
        o.optJSONArray("loops")?.let { arr ->
            for (i in 0 until arr.length()) {
                runCatching {
                    val lo = arr.getJSONObject(i)
                    val s = lo.optString("startRuleId", "").trim()
                    val e = lo.optString("endRuleId", "").trim()
                    if (s.isNotBlank() && e.isNotBlank()) {
                        LoopBlock(
                            id = lo.optString("id", "").ifBlank { "loop_$i" },
                            startRuleId = s,
                            endRuleId = e,
                            times = lo.optInt("times", 0).coerceAtLeast(0),
                            untilRuleId = lo.optString("untilRuleId", "").trim(),
                        )
                    } else null
                }.getOrNull()?.let { loops.add(it) }
            }
        }
        return Task(
            id = o.optString("id").ifBlank { "t1" },
            name = o.optString("name", "").trim().ifBlank { "任务" },
            enabled = o.optBoolean("enabled", true),
            rules = rules,
            precondition = pre,
            loops = loops,
        )
    }

    fun ruleToJson(r: ScreenRule): JSONObject = JSONObject().apply {
        put("id", r.id)
        if (r.name.isNotBlank()) put("name", r.name)
        put("screenText", JSONArray(r.screenText))
        if (r.targetText.isNotBlank()) put("targetText", r.targetText)
        // 无条件写 act。以前只在 act != TAP 时写，TAP 靠读取端「猜」，结果图片规则
        // （没有 targetText 也没有 fixedNx）猜成了 NOTHING —— 存盘一次就再也不会点。
        put("act", r.act.name)
        if (r.notifyText.isNotBlank()) put("notifyText", r.notifyText)
        if (r.minCoverage < 1f) put("minCoverage", r.minCoverage.toDouble())
        if (r.threshold > 0f) put("threshold", r.threshold.toDouble())
        if (r.fixedNx >= 0f) {
            put("fixedNx", r.fixedNx.toDouble())
            put("fixedNy", r.fixedNy.toDouble())
        }
        if (r.scrollToFind) {
            put("scrollToFind", true)
            put("scrollTimes", r.scrollTimes)
        }
        if (r.templateFiles.isNotEmpty()) {
            put("templateFiles", JSONArray(r.templateFiles))
            put("templateThreshold", r.templateThreshold.toDouble())
            if (r.customThreshold) put("customThreshold", true)
        }
        if (r.sceneTemplateFile.isNotBlank()) {
            put("sceneTemplateFile", r.sceneTemplateFile)
            put("sceneThreshold", r.sceneThreshold.toDouble())
            if (r.sceneFullScreen) put("sceneFullScreen", true)
        }
        if (r.useSearchRegion) {
            put("useSearchRegion", true)
            put("roiLeft", r.roiLeft.toDouble())
            put("roiTop", r.roiTop.toDouble())
            put("roiRight", r.roiRight.toDouble())
            put("roiBottom", r.roiBottom.toDouble())
        }
        if (r.imageIndex != 0) put("imageIndex", r.imageIndex)
        if (r.maxTries != 3) put("maxTries", r.maxTries)
        if (r.repeatMode != StepRepeatMode.TIMES) put("repeatMode", r.repeatMode.name)
        if (r.repeatMode != StepRepeatMode.TIMES || r.repeatCount > 1) {
            put("repeatCount", r.repeatCount)
            put("repeatIntervalMs", r.repeatIntervalMs)
        }
        if (r.rotateTemplates) put("rotateTemplates", true)
        if (r.chain.isNotEmpty()) {
            put(
                "chain",
                JSONArray().apply {
                    r.chain.forEach { ca ->
                        put(
                            JSONObject().apply {
                                if (ca.id.isNotBlank()) put("id", ca.id)
                                if (ca.name.isNotBlank()) put("name", ca.name)
                                if (ca.templateFile.isNotBlank()) put("templateFile", ca.templateFile)
                                if (ca.fixedNx >= 0f) {
                                    put("fixedNx", ca.fixedNx.toDouble())
                                    put("fixedNy", ca.fixedNy.toDouble())
                                }
                                if (ca.useRoi) {
                                    put("useRoi", true)
                                    put("roiLeft", ca.roiLeft.toDouble())
                                    put("roiTop", ca.roiTop.toDouble())
                                    put("roiRight", ca.roiRight.toDouble())
                                    put("roiBottom", ca.roiBottom.toDouble())
                                }
                                put("waitMs", ca.waitMs)
                                put("timeoutMs", ca.timeoutMs)
                            },
                        )
                    }
                },
            )
        }
        if (r.groupName.isNotBlank()) put("groupName", r.groupName)
        if (r.excludeText.isNotEmpty()) put("excludeText", JSONArray(r.excludeText))
        if (r.useTargetRoi) {
            put("useTargetRoi", true)
            put("targetRoiLeft", round2(r.targetRoiLeft))
            put("targetRoiTop", round2(r.targetRoiTop))
            put("targetRoiRight", round2(r.targetRoiRight))
            put("targetRoiBottom", round2(r.targetRoiBottom))
        }
        if (r.useSafeTapBox) {
            put("useSafeTapBox", true)
            put("safeTapLeft", round2(r.safeTapLeft))
            put("safeTapTop", round2(r.safeTapTop))
            put("safeTapRight", round2(r.safeTapRight))
            put("safeTapBottom", round2(r.safeTapBottom))
        }
        if (r.isInterrupt) put("isInterrupt", true)
        if (r.stepTimeoutSec > 0) put("stepTimeoutSec", r.stepTimeoutSec)
        if (r.scrollDir != ScrollDir.UP) put("scrollDir", r.scrollDir.name)
        if (r.scrollStrength != ScrollStrength.NORMAL) put("scrollStrength", r.scrollStrength.name)
        if (r.optionalStep) put("optionalStep", true)
        if (r.bindStation.isNotBlank()) put("bindStation", r.bindStation)
        if (r.bindRole.isNotBlank()) put("bindRole", r.bindRole)
        if (r.craftItemTemplates.isNotEmpty()) {
            put("craftItemTemplates", JSONObject().apply {
                r.craftItemTemplates.forEach { (k, v) -> put(k, v) }
            })
        }
        if (!r.enabled) put("enabled", false)
    }

    fun ruleFromJson(o: JSONObject): ScreenRule {
        val kws = mutableListOf<String>()
        (o.optJSONArray("screenText") ?: o.optJSONArray("keywords") ?: JSONArray()).let { arr ->
            for (i in 0 until arr.length()) arr.optString(i, "").trim().let { if (it.isNotEmpty()) kws.add(it) }
        }
        // 新字段 templateFiles（多张）；老 JSON 只有单张 templateFile，读进来当第一张。
        val templateFiles = mutableListOf<String>()
        o.optJSONArray("templateFiles")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i, "").trim().let { if (it.isNotEmpty()) templateFiles.add(it) }
            }
        }
        if (templateFiles.isEmpty()) {
            o.optString("templateFile", "").trim().let { if (it.isNotEmpty()) templateFiles.add(it) }
        }
        val target = o.optString("targetText", o.optString("clickText", "")).trim()
        val act = when (o.optString("act", "").uppercase()) {
            "NOTIFY" -> RuleAct.NOTIFY
            "NOTIFY_AND_TAP" -> RuleAct.NOTIFY_AND_TAP
            "NOTHING" -> RuleAct.NOTHING
            "TAP" -> RuleAct.TAP
            "SKIP_STAGE" -> RuleAct.SKIP_STAGE
            "READ_COUNTDOWN" -> RuleAct.READ_COUNTDOWN
            "SWIPE" -> RuleAct.SWIPE
            // 兼容旧版数据：未显式写入 act 字段时，按是否存在模板图/目标文字/固定坐标推断动作类型
            else -> when {
                templateFiles.isNotEmpty() -> RuleAct.TAP
                target.isBlank() && o.optDouble("fixedNx", -1.0) < 0 -> RuleAct.NOTHING
                else -> RuleAct.TAP
            }
        }
        val chainList = mutableListOf<ChainAction>()
        o.optJSONArray("chain")?.let { arr ->
            for (i in 0 until arr.length()) {
                runCatching {
                    val co = arr.getJSONObject(i)
                    ChainAction(
                        id = co.optString("id", "").ifBlank { "ch_$i" },
                        name = co.optString("name", "").trim(),
                        templateFile = co.optString("templateFile", "").trim(),
                        fixedNx = co.optDouble("fixedNx", -1.0).toFloat(),
                        fixedNy = co.optDouble("fixedNy", -1.0).toFloat(),
                        useRoi = co.optBoolean("useRoi", false),
                        roiLeft = co.optDouble("roiLeft", 0.0).toFloat().coerceIn(0f, 1f),
                        roiTop = co.optDouble("roiTop", 0.0).toFloat().coerceIn(0f, 1f),
                        roiRight = co.optDouble("roiRight", 1.0).toFloat().coerceIn(0f, 1f),
                        roiBottom = co.optDouble("roiBottom", 1.0).toFloat().coerceIn(0f, 1f),
                        waitMs = co.optInt("waitMs", 750).coerceIn(150, 5000),
                        timeoutMs = co.optInt("timeoutMs", 6000).coerceIn(1000, 20000),
                    )
                }.getOrNull()?.let { chainList.add(it) }
            }
        }
        val exclArr = o.optJSONArray("excludeText")
        val excludeWords = if (exclArr != null) {
            (0 until exclArr.length()).mapNotNull { exclArr.optString(it, "").takeIf { s -> s.isNotBlank() } }
        } else emptyList()
        return ScreenRule(
            id = o.optString("id").ifBlank { "r" + System.nanoTime() },
            name = o.optString("name", "").trim(),
            screenText = kws,
            targetText = target,
            act = act,
            notifyText = o.optString("notifyText", "").trim(),
            minCoverage = o.optDouble("minCoverage", 1.0).toFloat().coerceIn(0.3f, 1f),
            threshold = o.optDouble("threshold", 0.0).toFloat(),
            fixedNx = o.optDouble("fixedNx", -1.0).toFloat(),
            fixedNy = o.optDouble("fixedNy", -1.0).toFloat(),
            scrollToFind = o.optBoolean("scrollToFind", false),
            scrollTimes = o.optInt("scrollTimes", 3),
            templateFiles = templateFiles,
            templateThreshold = o.optDouble("templateThreshold", 0.82).toFloat().coerceIn(0.4f, 0.99f),
            customThreshold = o.optBoolean("customThreshold", false),
            sceneTemplateFile = o.optString("sceneTemplateFile", "").trim(),
            sceneThreshold = o.optDouble("sceneThreshold", 0.55).toFloat().coerceIn(0.30f, 0.95f),
            sceneFullScreen = o.optBoolean("sceneFullScreen", false),
            useSearchRegion = o.optBoolean("useSearchRegion", false),
            roiLeft = o.optDouble("roiLeft", 0.0).toFloat().coerceIn(0f, 1f),
            roiTop = o.optDouble("roiTop", 0.0).toFloat().coerceIn(0f, 1f),
            roiRight = o.optDouble("roiRight", 1.0).toFloat().coerceIn(0f, 1f),
            roiBottom = o.optDouble("roiBottom", 1.0).toFloat().coerceIn(0f, 1f),
            imageIndex = o.optInt("imageIndex", 0).coerceAtLeast(0),
            // 不再卡 0~9：用户想填多少次就多少次，0 仍然表示不限。
            maxTries = o.optInt("maxTries", 3).coerceAtLeast(0),
            repeatMode = runCatching {
                StepRepeatMode.valueOf(o.optString("repeatMode", StepRepeatMode.TIMES.name))
            }.getOrDefault(StepRepeatMode.TIMES),
            repeatCount = o.optInt("repeatCount", 1).coerceIn(1, 99),
            repeatIntervalMs = o.optInt("repeatIntervalMs", 800).coerceIn(200, 10000),
            rotateTemplates = o.optBoolean("rotateTemplates", false),
            chain = chainList,
            groupName = o.optString("groupName", "").trim(),
            enabled = o.optBoolean("enabled", true),
            excludeText = excludeWords,
            useTargetRoi = o.optBoolean("useTargetRoi", false),
            targetRoiLeft = o.optDouble("targetRoiLeft", 0.0).toFloat().coerceIn(0f, 1f),
            targetRoiTop = o.optDouble("targetRoiTop", 0.0).toFloat().coerceIn(0f, 1f),
            targetRoiRight = o.optDouble("targetRoiRight", 1.0).toFloat().coerceIn(0f, 1f),
            targetRoiBottom = o.optDouble("targetRoiBottom", 1.0).toFloat().coerceIn(0f, 1f),
            useSafeTapBox = o.optBoolean("useSafeTapBox", false),
            safeTapLeft = o.optDouble("safeTapLeft", 0.2).toFloat().coerceIn(0f, 1f),
            safeTapTop = o.optDouble("safeTapTop", 0.2).toFloat().coerceIn(0f, 1f),
            safeTapRight = o.optDouble("safeTapRight", 0.8).toFloat().coerceIn(0f, 1f),
            safeTapBottom = o.optDouble("safeTapBottom", 0.8).toFloat().coerceIn(0f, 1f),
            isInterrupt = o.optBoolean("isInterrupt", false),
            stepTimeoutSec = o.optInt("stepTimeoutSec", 0).coerceAtLeast(0),
            scrollDir = runCatching { ScrollDir.valueOf(o.optString("scrollDir", ScrollDir.UP.name)) }
                .getOrDefault(ScrollDir.UP),
            scrollStrength = runCatching { ScrollStrength.valueOf(o.optString("scrollStrength", ScrollStrength.NORMAL.name)) }
                .getOrDefault(ScrollStrength.NORMAL),
            optionalStep = o.optBoolean("optionalStep", false),
            bindStation = o.optString("bindStation", "").trim(),
            bindRole = o.optString("bindRole", "").trim(),
            craftItemTemplates = o.optJSONObject("craftItemTemplates")?.let { obj ->
                buildMap {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = obj.optString(k, "").trim()
                        if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                    }
                }
            } ?: emptyMap(),
        )
    }

    private fun round2(v: Float): Double = Math.round(v * 100.0) / 100.0
}

/**
 * 执行进度：记住每个 App 当前跑到哪个任务的哪一步。
 * 关键点：存的是 ruleId 不是序号——中间插一条规则，序号会错位，id 不会。
 */
object ProgressStore {
    private const val PREFS = "xiaoti_progress"
    private const val TAG = "XiaoTi-Progress"

    data class Progress(
        val packageName: String = "",
        val taskId: String = "",
        val ruleId: String = "",
        val at: Long = 0,
    ) {
        val valid: Boolean get() = taskId.isNotBlank()
    }

    fun load(context: Context, packageName: String): Progress {
        val raw = prefs(context).getString(key(packageName), null) ?: return Progress()
        return runCatching {
            val o = JSONObject(raw)
            Progress(packageName, o.optString("taskId", ""), o.optString("ruleId", ""), o.optLong("at", 0))
        }.getOrDefault(Progress())
    }

    fun save(context: Context, p: Progress) {
        if (p.packageName.isBlank()) return
        val o = JSONObject()
            .put("taskId", p.taskId)
            .put("ruleId", p.ruleId)
            .put("at", System.currentTimeMillis())
        prefs(context).edit().putString(key(p.packageName), o.toString()).apply()
    }

    fun clear(context: Context, packageName: String) {
        prefs(context).edit().remove(key(packageName)).apply()
        clearScrollPositions(context, packageName)
        Log.i(TAG, "已清掉 $packageName 的进度与滚动位置缓存")
    }

    /** 滚动查找位置记忆：记住某条规则上次在第几屏命中（1-based；0 = 无记录） */
    fun saveScrollPos(context: Context, packageName: String, ruleId: String, page: Int) {
        if (packageName.isBlank() || ruleId.isBlank() || page <= 0) return
        prefs(context).edit().putInt(scrollKey(packageName, ruleId), page).apply()
    }

    fun loadScrollPos(context: Context, packageName: String, ruleId: String): Int {
        if (packageName.isBlank() || ruleId.isBlank()) return 0
        return prefs(context).getInt(scrollKey(packageName, ruleId), 0).coerceAtLeast(0)
    }

    fun clearScrollPos(context: Context, packageName: String, ruleId: String) {
        if (packageName.isBlank() || ruleId.isBlank()) return
        prefs(context).edit().remove(scrollKey(packageName, ruleId)).apply()
    }

    fun clearScrollPositions(context: Context, packageName: String) {
        if (packageName.isBlank()) return
        val prefix = "sp_${packageName}_"
        val p = prefs(context)
        val ed = p.edit()
        p.all.keys.filter { it.startsWith(prefix) }.forEach { ed.remove(it) }
        ed.apply()
    }

    private fun key(packageName: String) = "p_$packageName"
    private fun scrollKey(packageName: String, ruleId: String) = "sp_${packageName}_$ruleId"
    private fun prefs(context: Context) = PrefsCompat.open(context, PREFS, "progress")
}
