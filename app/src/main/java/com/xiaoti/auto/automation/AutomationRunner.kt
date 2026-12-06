package com.xiaoti.auto.automation

import android.content.Context
import android.util.Log
import com.xiaoti.auto.analyze.Analyzer
import com.xiaoti.auto.automation.RunnerPolicy.PauseReason
import com.xiaoti.auto.ocr.OcrEngine
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.rules.ProgressStore
import com.xiaoti.auto.rules.RuleAct
import com.xiaoti.auto.rules.RuleScore
import com.xiaoti.auto.rules.RunTargetStore
import com.xiaoti.auto.rules.ScreenRule
import com.xiaoti.auto.rules.Similarity
import com.xiaoti.auto.rules.StepRepeatMode
import com.xiaoti.auto.rules.Task
import com.xiaoti.auto.rules.TemplateMatcher
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 闭环可恢复状态机（彻底消除死状态与误触人工处理）：
 *
 * 核心保障：
 * 1. **永不中途自杀**：遇到超时、点击失败、提醒等待或识别出错时，绝不 return 杀死任务，
 *    而是原地进入可恢复挂起态（`running = true, paused = true, needsUser = true`），
 *    首页与悬浮窗始终提供「继续自动化 / 跳过此步 / 停止」。
 * 2. **实时前瞻匹配（Lookahead）**：等待当前步时顺手扫描后续未完成步骤；
 *    如果第 1 步是「未登录（仅提醒）」但账号实际已登录、画面已进入第 2 步「登录大厅」，
 *    自动越过未出现的异常步，不再死等超时误报！
 * 3. **真实耗时计时 + 支持 0 = 不限时等待**：不再用拍数估算超时。
 * 4. **外部进度同步（[syncToRule]）**：规则页即时验证在某一步（例如第 3 步）测通时，
 *    立刻把 `ProgressStore` 和当前运行指针同步到第 3 步，告别从头傻等。
 */
object AutomationRunner {

    private const val TAG = "XiaoTi-Auto"
    private const val TICK_MS = 900L
    private const val AFTER_ACT_MS = 1200L

    data class State(
        val running: Boolean = false,
        val packageName: String = "",
        val taskId: String = "",
        val taskName: String = "",
        val stepName: String = "",
        val stepRuleId: String = "",
        val stepIndex: Int = -1,
        val totalSteps: Int = 0,
        val detail: String = "没在跑",
        val history: List<String> = emptyList(),
        val tapCount: Int = 0,
        val finished: Boolean = false,
        val lastScore: Float = 0f,
        val topBrief: String = "",
        val needsUser: Boolean = false,
        val paused: Boolean = false,
        val pauseReason: PauseReason = PauseReason.NONE,
        val round: Int = 1,
        val loopForever: Boolean = false,
    )

    private data class StartArgs(
        val packageName: String,
        val timeoutSec: Int,
        val retryCap: Int,
    )

    private data class JumpRequest(
        val packageName: String,
        val taskId: String,
        val ruleId: String,
        val alreadyActed: Boolean,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null
    @Volatile private var profileRef: AppProfile = AppProfile.empty()
    @Volatile private var appContext: Context? = null
    @Volatile private var lastStartArgs: StartArgs? = null
    /** 画面无变化超时秒数；0 表示一直等待不主动超时 */
    @Volatile private var timeoutSec: Int = 45
    @Volatile private var retryCap: Int = 3
    @Volatile private var loopForeverFlag: Boolean = false
    @Volatile private var pausedFlag: Boolean = false
    @Volatile private var resumeRequested: Boolean = false
    @Volatile private var skipRequested: Boolean = false
    @Volatile private var pendingJump: JumpRequest? = null

    private val ownScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    fun pause() {
        if (!isRunning()) return
        pausedFlag = true
        _state.value = _state.value.copy(
            paused = true,
            pauseReason = PauseReason.MANUAL,
            detail = "已暂停，可直接在副屏小窗手动操作，完成后点「继续自动」",
        )
        RunLog.record(RunLog.Kind.SYS, text = "已暂停自动执行（等待人工接管）")
    }

    /**
     * 首页 / 悬浮窗点「继续自动化」：
     * - 若停在「仅提醒并等待」（NOTIFY_WAIT），说明用户已处理完，直接推进到下一步；
     * - 若因超时 / 点不到 / 手动暂停而挂起，清零超时计时并原地恢复自动识别。
     */
    fun resume() {
        if (!isRunning()) return
        val cur = _state.value
        val action = RunnerPolicy.resolveResumeAction(cur.pauseReason)
        if (action == RunnerPolicy.ResumeAction.ADVANCE_NEXT_STEP) {
            skipRequested = true
        } else {
            resumeRequested = true
        }
        pausedFlag = false
        _state.value = cur.copy(
            paused = false,
            needsUser = false,
            pauseReason = PauseReason.NONE,
            detail = if (action == RunnerPolicy.ResumeAction.ADVANCE_NEXT_STEP) "已确认人工处理，继续下一步…" else "已恢复自动执行…",
        )
        RunLog.record(
            RunLog.Kind.SYS,
            taskId = cur.taskId,
            ruleId = cur.stepRuleId,
            text = if (action == RunnerPolicy.ResumeAction.ADVANCE_NEXT_STEP) "用户确认已处理，推进至下一步" else "用户恢复自动执行",
        )
    }

    /** 跳过当前卡住的步骤，直接进入下一步继续自动执行 */
    fun skipCurrentStep() {
        if (!isRunning()) return
        val cur = _state.value
        skipRequested = true
        pausedFlag = false
        _state.value = cur.copy(
            paused = false,
            needsUser = false,
            pauseReason = PauseReason.NONE,
            detail = "已跳过「${cur.stepName}」，准备继续下一步…",
        )
        RunLog.record(
            RunLog.Kind.TASK,
            taskId = cur.taskId,
            ruleId = cur.stepRuleId,
            text = "用户手动跳过步骤「${cur.stepName}」",
        )
    }

    /**
     * 将进度同步到指定规则（例如当前停在第 1 步，在规则页测试第 3 步成功，直接把流程推进到第 3 步）。
     *
     * @param alreadyActed true 表示刚做过「识别并点击」并已点击，切到第 3 步的“待切页确认”态；
     *                     false 表示仅识别验证命中，切到第 3 步待执行态。
     * @return 是否已立即同步到运行中的状态机（未运行时也会落盘 ProgressStore，下次启动直接从该步续跑）。
     */
    fun syncToRule(
        context: Context,
        packageName: String,
        taskId: String,
        ruleId: String,
        alreadyActed: Boolean,
    ): Boolean {
        if (packageName.isBlank() || taskId.isBlank() || ruleId.isBlank()) return false
        ProgressStore.save(context.applicationContext, ProgressStore.Progress(packageName, taskId, ruleId))
        val cur = _state.value
        val activeSameApp = isRunning() && cur.packageName == packageName && (cur.taskId.isBlank() || cur.taskId == taskId)
        if (activeSameApp) {
            pendingJump = JumpRequest(packageName, taskId, ruleId, alreadyActed)
            // 同步更新可见状态，哪怕当前处于暂停态也能立刻在首页/悬浮窗看到已切到新阶段
            val targetTask = profileRef.tasks.firstOrNull { it.id == taskId }
            val steps = targetTask?.steps.orEmpty()
            val idx = steps.indexOfFirst { it.id == ruleId }
            if (idx >= 0) {
                val targetStep = steps[idx]
                // 若此前停在旧步骤的 NOTIFY_WAIT/TIMEOUT/TAP_FAILED，同步到新步骤后清除旧报警原因，
                // 防止用户点「继续自动」时误把新同步的第 3 步直接跳过！
                val cleanedReason = if (cur.paused) PauseReason.MANUAL else PauseReason.NONE
                _state.value = cur.copy(
                    taskId = taskId,
                    taskName = targetTask?.name ?: cur.taskName,
                    stepIndex = idx,
                    totalSteps = steps.size,
                    stepName = targetStep.displayName,
                    stepRuleId = targetStep.id,
                    needsUser = false,
                    pauseReason = cleanedReason,
                    detail = if (cur.paused) {
                        "已同步进度至第 ${idx + 1}/${steps.size} 步「${targetStep.displayName}」（点继续自动续跑）"
                    } else {
                        "已同步至第 ${idx + 1}/${steps.size} 步：${targetStep.displayName}"
                    },
                )
            }
            RunLog.record(
                RunLog.Kind.TASK,
                taskId = taskId,
                ruleId = ruleId,
                text = "调试验证同步进度至该步（${if (alreadyActed) "已点击，等切页进入下一步" else "待执行当前步"}）",
            )
            return true
        }
        RunLog.record(
            RunLog.Kind.TASK,
            taskId = taskId,
            ruleId = ruleId,
            text = "已保存流程进度至该步（下次运行将从此步直接续跑）",
        )
        return false
    }

    fun setLoopForever(enabled: Boolean) {
        loopForeverFlag = enabled
        _state.value = _state.value.copy(loopForever = enabled)
        RunLog.record(
            RunLog.Kind.SYS,
            text = if (enabled) "已开启循环运行（跑完自动再来一轮）" else "已关闭循环运行（本轮跑完停止）",
        )
    }

    /**
     * 跑完或停止后，不回主界面直接从头「再跑一轮 / 循环运行」（供悬浮窗与首页调用）。
     */
    fun restart(context: Context, loopForever: Boolean = false): Boolean {
        if (isRunning()) return false
        val appCtx = context.applicationContext
        val all = AppStore.loadAll(appCtx)
        val wantedPkg = lastStartArgs?.packageName?.takeIf { it.isNotBlank() }
            ?: _state.value.packageName.takeIf { it.isNotBlank() }
            ?: RunTargetStore.load(appCtx)
        val target = all.firstOrNull { it.packageName == wantedPkg } ?: all.firstOrNull()
        if (target == null || target.tasks.none { it.enabled && it.stepCount > 0 }) {
            _state.value = _state.value.copy(detail = "没有可运行的步骤，请先在「步骤」页配置")
            return false
        }
        val cfg = AppSettings.load(appCtx)
        ProgressStore.clear(appCtx, target.packageName)
        start(
            profile = target.copy(threshold = cfg.threshold),
            context = appCtx,
            timeoutSec = cfg.frameTimeout,
            retryCap = cfg.maxRetry,
            loopForever = loopForever,
            clearSavedProgress = true,
        )
        return true
    }

    fun start(
        scope: CoroutineScope? = null,
        profile: AppProfile,
        context: Context? = null,
        timeoutSec: Int = 45,
        retryCap: Int = 3,
        loopForever: Boolean = false,
        clearSavedProgress: Boolean = false,
    ) {
        if (job?.isActive == true) {
            Log.w(TAG, "已经在跑了")
            return
        }
        if (profile.tasks.none { it.enabled && it.stepCount > 0 }) {
            _state.value = State(detail = "没有能跑的任务，先去步骤页加几步")
            return
        }
        profileRef = profile
        appContext = context?.applicationContext
        this.timeoutSec = if (timeoutSec <= 0) 0 else timeoutSec.coerceIn(5, 300)
        this.retryCap = retryCap.coerceIn(1, 10)
        this.loopForeverFlag = loopForever
        this.lastStartArgs = StartArgs(profile.packageName, this.timeoutSec, this.retryCap)
        pausedFlag = false
        resumeRequested = false
        skipRequested = false
        pendingJump = null

        if (clearSavedProgress) {
            appContext?.let { ProgressStore.clear(it, profile.packageName) }
        }

        TemplateMatcher.retain(profile.tasks.flatMap { t -> t.rules.map { it.id } })
        _state.value = State(
            running = true,
            packageName = profile.packageName,
            detail = if (loopForever) "准备开始（循环运行）" else "准备开始",
            totalSteps = profile.stepTotal,
            round = 1,
            loopForever = loopForever,
        )
        job = ownScope.launch {
            try {
                runAll()
            } catch (t: Throwable) {
                Log.e(TAG, "跑挂了", t)
                _state.value = _state.value.copy(
                    running = false,
                    paused = false,
                    needsUser = false,
                    pauseReason = PauseReason.NONE,
                    detail = "出错了：${t.message}",
                )
            }
        }
    }

    /** 规则改了但不想打断当前任务时用：直接换掉内存里的那份 */
    fun updateProfile(profile: AppProfile) {
        if (profile.packageName == profileRef.packageName) {
            profileRef = profile
            Log.i(TAG, "规则已更新，下一次判定就用新的")
        }
    }

    fun stop() {
        pausedFlag = false
        resumeRequested = false
        skipRequested = false
        pendingJump = null
        job?.cancel()
        job = null
        if (_state.value.running || _state.value.needsUser || _state.value.paused) {
            _state.value = _state.value.copy(
                running = false,
                paused = false,
                needsUser = false,
                pauseReason = PauseReason.NONE,
                detail = "手动停了",
            )
        }
    }

    fun isRunning(): Boolean = job?.isActive == true

    fun reset() {
        stop()
        _state.value = State()
    }

    private suspend fun CoroutineScope.runAll() {
        var taps = 0
        var round = 1
        val history = mutableListOf<String>()

        do {
            if (!isActive) return
            val profile = profileRef
            val tasks = profile.enabledTasks.filter { it.stepCount > 0 }
            if (tasks.isEmpty()) break

            if (round > 1) {
                appContext?.let { ProgressStore.clear(it, profile.packageName) }
                _state.value = _state.value.copy(
                    round = round,
                    detail = "🔁 开始第 $round 轮自动执行…",
                )
                RunLog.record(RunLog.Kind.TASK, taskId = profile.packageName, text = "🔁 开始第 $round 轮自动执行")
                delay(700)
            }

            for ((i, task) in tasks.withIndex()) {
                if (!isActive) return
                taps += runTask(profile, task, i, tasks.size, history, round)
                if (!isActive) return
            }

            if (loopForeverFlag && isActive) {
                round++
            } else {
                break
            }
        } while (isActive)

        val doneMsg = if (round > 1) "共跑完 $round 轮，累计点击 $taps 次" else "全部跑完了，点过 $taps 次"
        _state.value = _state.value.copy(
            running = false,
            finished = true,
            paused = false,
            needsUser = false,
            pauseReason = PauseReason.NONE,
            round = round,
            stepName = "",
            stepRuleId = "",
            detail = doneMsg,
            tapCount = taps,
            history = history.toList(),
        )
        Log.i(TAG, "✅ $doneMsg")
        RunLog.record(RunLog.Kind.TASK, taskId = profileRef.packageName, text = doneMsg)
    }

    private suspend fun CoroutineScope.runTask(
        initialProfile: AppProfile,
        initialTask: Task,
        taskIndex: Int,
        taskCount: Int,
        history: MutableList<String>,
        outerRound: Int = 1,
    ): Int {
        var profile = profileRef.takeIf { it.packageName == initialProfile.packageName } ?: initialProfile
        var task = profile.tasks.firstOrNull { it.id == initialTask.id } ?: initialTask
        var steps = task.steps
        if (steps.isEmpty()) return 0

        // 进度用 ruleId 记，插规则不会错位
        val saved = appContext?.let { ProgressStore.load(it, profile.packageName) }
        val restoredRuleId = saved?.takeIf { it.taskId == task.id }?.ruleId
            ?.takeIf { id -> steps.any { it.id == id } }.orEmpty()
        var index = if (restoredRuleId.isBlank()) 0 else steps.indexOfFirst { it.id == restoredRuleId }
        var located = restoredRuleId.isNotBlank()
        var acted = false
        var attempts = 0
        var completedRepeats = 0
        var failedTaps = 0
        var blankTicks = 0
        var missingTicks = 0
        var waitStartedAt = System.currentTimeMillis()
        var taps = 0
        val loopCounts = mutableMapOf<String, Int>()
        val doneRules = mutableSetOf<String>().apply {
            for (k in 0 until index) add(steps[k].id)
        }

        Log.i(
            TAG,
            "▶ 任务 ${taskIndex + 1}/$taskCount「${task.name}」共 ${steps.size} 步" +
                if (restoredRuleId.isNotBlank()) "，从第 ${index + 1} 步「${steps[index].displayName}」接着跑" else "",
        )
        RunLog.record(
            RunLog.Kind.TASK,
            taskId = task.id,
            text = "开始「${task.name}」共 ${steps.size} 步" +
                if (restoredRuleId.isNotBlank()) "（从第 ${index + 1} 步「${steps[index].displayName}」续跑）" else "",
        )

        if (task.precondition.isNotEmpty() && !waitPrecondition(profile, task)) {
            pauseAndAwaitUser(
                task = task,
                step = steps[index],
                index = index,
                total = steps.size,
                reason = PauseReason.TIMEOUT,
                detail = "「${task.name}」前置条件 ${task.precondition.joinToString("+")} 未出现，已暂停等待确认",
                taps = taps,
            )
        }

        while (isActive) {
            // 每轮热加载最新规则，允许运行期间改阈值/模板/步骤
            val latestProfile = profileRef
            if (latestProfile.packageName == profile.packageName) {
                profile = latestProfile
                val latestTask = profile.tasks.firstOrNull { it.id == task.id }
                if (latestTask != null) {
                    val oldStepId = steps.getOrNull(index)?.id
                    task = latestTask
                    steps = latestTask.steps
                    if (oldStepId != null) {
                        val remapped = steps.indexOfFirst { it.id == oldStepId }
                        if (remapped >= 0) index = remapped
                    }
                }
            }

            // 消费外部「调试同步进度」请求（例如在规则页三阶段测试成功 → 直接跳到三阶段）
            val jump = pendingJump
            if (jump != null && jump.packageName == profile.packageName && jump.taskId == task.id) {
                pendingJump = null
                val sync = RunnerPolicy.computeSyncJump(steps.map { it.id }, jump.ruleId, jump.alreadyActed)
                if (sync != null) {
                    index = sync.newIndex
                    acted = sync.acted
                    doneRules.clear()
                    doneRules.addAll(sync.doneRuleIds)
                    attempts = if (sync.acted) 1 else 0
                    completedRepeats = 0
                    failedTaps = 0
                    blankTicks = 0
                    missingTicks = 0
                    located = true
                    waitStartedAt = System.currentTimeMillis()
                    val jumpedStep = steps[index]
                    Log.i(TAG, "⚡ 外部同步进度至第 ${index + 1}/${steps.size} 步「${jumpedStep.displayName}」acted=$acted")
                    _state.value = _state.value.copy(
                        taskId = task.id,
                        taskName = task.name,
                        stepIndex = index,
                        totalSteps = steps.size,
                        stepName = jumpedStep.displayName,
                        stepRuleId = jumpedStep.id,
                        needsUser = false,
                        pauseReason = if (pausedFlag) PauseReason.MANUAL else PauseReason.NONE,
                        detail = if (pausedFlag) {
                            "已同步至第 ${index + 1}/${steps.size} 步「${jumpedStep.displayName}」（点继续自动续跑）"
                        } else {
                            "已同步至第 ${index + 1}/${steps.size} 步：${jumpedStep.displayName}"
                        },
                        tapCount = taps,
                        history = history.toList(),
                    )
                }
            }

            if (index >= steps.size) {
                Log.i(TAG, "✅ 任务「${task.name}」所有步骤都做完了")
                RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "「${task.name}」所有步骤都做完了")
                // 跑完清空本应用的断点进度，避免下次冷启动时误停在最后一步！
                appContext?.let { ProgressStore.clear(it, profile.packageName) }
                return taps
            }

            // 消费「跳过当前步」指令（人工确认提醒页已处理，或用户主动跳过卡住的步骤）
            if (skipRequested) {
                skipRequested = false
                resumeRequested = false
                val skipped = steps[index]
                val stepIds = steps.map { it.id }
                val loopSpecs = task.loops.map {
                    RunnerPolicy.LoopSpec(it.id, it.startRuleId, it.endRuleId, it.times, it.untilRuleId)
                }
                val dec = RunnerPolicy.advanceStepIndex(index, stepIds, loopSpecs, loopCounts)
                loopCounts.clear()
                loopCounts.putAll(dec.updatedLoopCounts)
                if (dec.loopedBack) {
                    doneRules.removeAll(dec.resetDoneRuleIds)
                } else {
                    doneRules.add(skipped.id)
                }
                history.add(skipped.displayName)
                trim(history)
                index = dec.nextIndex
                acted = false
                attempts = 0
                completedRepeats = 0
                failedTaps = 0
                blankTicks = 0
                missingTicks = 0
                waitStartedAt = System.currentTimeMillis()
                val next = steps.getOrNull(index)
                if (next != null) {
                    appContext?.let {
                        ProgressStore.save(it, ProgressStore.Progress(profile.packageName, task.id, next.id))
                    }
                }
                _state.value = _state.value.copy(
                    taskId = task.id,
                    taskName = task.name,
                    stepIndex = index,
                    totalSteps = steps.size,
                    stepName = next?.displayName.orEmpty(),
                    stepRuleId = next?.id.orEmpty(),
                    detail = if (next != null) "第 ${index + 1}/${steps.size} 步：${next.displayName}" else "任务完成",
                    tapCount = taps,
                    history = history.toList(),
                    needsUser = false,
                    paused = false,
                    pauseReason = PauseReason.NONE,
                )
                continue
            }

            // 消费「恢复当前步」指令（重设超时计时与失败计数）
            if (resumeRequested) {
                resumeRequested = false
                waitStartedAt = System.currentTimeMillis()
                blankTicks = 0
                attempts = 0
                failedTaps = 0
                missingTicks = 0
            }

            if (pausedFlag) {
                delay(280)
                continue
            }

            val step = steps[index]
            val stepIds = steps.map { it.id }
            val loopSpecs = task.loops.map {
                RunnerPolicy.LoopSpec(it.id, it.startRuleId, it.endRuleId, it.times, it.untilRuleId)
            }
            val enclosingLoop = RunnerPolicy.findEnclosingLoop(index, stepIds, loopSpecs)
            val currentLoopRound = enclosingLoop?.let { (lp, _) -> loopCounts[lp.id] ?: 0 } ?: 0
            val rotationIndex = currentLoopRound + (outerRound - 1).coerceAtLeast(0)
            val maxTries = if (step.maxTries <= 0) retryCap else step.maxTries.coerceAtMost(retryCap)
            val repeatKind = when (step.repeatMode) {
                StepRepeatMode.TIMES -> RunnerPolicy.RepeatKind.TIMES
                StepRepeatMode.UNTIL_GONE -> RunnerPolicy.RepeatKind.UNTIL_GONE
                StepRepeatMode.INFINITE -> RunnerPolicy.RepeatKind.INFINITE
            }
            val isMultiRepeatStep = repeatKind != RunnerPolicy.RepeatKind.TIMES || step.repeatCount > 1

            fun advance(reason: String) {
                val dec = RunnerPolicy.advanceStepIndex(index, stepIds, loopSpecs, loopCounts)
                loopCounts.clear()
                loopCounts.putAll(dec.updatedLoopCounts)
                if (dec.loopedBack) {
                    doneRules.removeAll(dec.resetDoneRuleIds)
                } else {
                    doneRules.add(step.id)
                }
                history.add(step.displayName)
                trim(history)
                Log.i(TAG, "第 ${index + 1}/${steps.size} 步「${step.displayName}」完成：$reason")
                RunLog.record(RunLog.Kind.ACT, taskId = task.id, ruleId = step.id, text = "完成：$reason")
                if (dec.loopedBack) {
                    val lp = task.loops.firstOrNull { it.id == dec.activeLoopId }
                    val limitTxt = if (lp == null || lp.times <= 0) "不限" else "${lp.times}"
                    RunLog.record(
                        RunLog.Kind.TASK,
                        taskId = task.id,
                        text = "🔁 循环完成第 ${dec.completedRounds}/$limitTxt 轮，回到第 ${dec.nextIndex + 1} 步",
                    )
                }
                index = dec.nextIndex
                acted = false
                attempts = 0
                completedRepeats = 0
                failedTaps = 0
                blankTicks = 0
                missingTicks = 0
                waitStartedAt = System.currentTimeMillis()
                val next = steps.getOrNull(index)
                if (next != null) {
                    appContext?.let {
                        ProgressStore.save(it, ProgressStore.Progress(profile.packageName, task.id, next.id))
                    }
                }
                _state.value = _state.value.copy(
                    taskId = task.id,
                    taskName = task.name,
                    stepIndex = index,
                    totalSteps = steps.size,
                    stepName = next?.displayName.orEmpty(),
                    stepRuleId = next?.id.orEmpty(),
                    detail = if (next != null) {
                        if (dec.loopedBack) "🔁 循环第 ${dec.completedRounds + 1} 轮 · 第 ${index + 1}/${steps.size} 步：${next.displayName}"
                        else "第 ${index + 1}/${steps.size} 步：${next.displayName}"
                    } else "任务完成",
                    tapCount = taps,
                    history = history.toList(),
                    needsUser = false,
                    paused = false,
                    pauseReason = PauseReason.NONE,
                )
            }

            val jpeg = VirtualScreenClient.grabFrameForOcr(90)
            if (jpeg == null) {
                RunLog.record(RunLog.Kind.FRAME, taskId = task.id, text = "这一帧没抓到")
                delay(TICK_MS)
                continue
            }

            // 循环内若配置了「停止条件规则」（如材料不足），同帧顺带检测，零额外开销！
            val untilRule = enclosingLoop?.first?.untilRuleId
                ?.takeIf { it.isNotBlank() && it != step.id }
                ?.let { uid -> task.rules.firstOrNull { it.id == uid }?.copy(enabled = true) }
            val probeList = if (untilRule != null) listOf(step, untilRule) else listOf(step)
            val snap = Analyzer.analyze(jpeg, profile, probeList, rotationIndex = rotationIndex)

            if (untilRule != null) {
                val stopHit = snap.hits.firstOrNull { it.rule.id == untilRule.id }
                if (stopHit != null && enclosingLoop != null) {
                    val (lp, range) = enclosingLoop
                    RunLog.record(
                        RunLog.Kind.TASK,
                        taskId = task.id,
                        ruleId = untilRule.id,
                        score = stopHit.score,
                        text = "🛑 命中循环停止条件「${untilRule.displayName}」，提前结束循环",
                    )
                    if (untilRule.act == RuleAct.NOTIFY || untilRule.act == RuleAct.NOTIFY_AND_TAP) {
                        val msg = untilRule.notifyText.ifBlank { "命中「${untilRule.displayName}」，循环已自动结束" }
                        appContext?.let {
                            AlertNotifier.notify(it, key = untilRule.id, title = untilRule.displayName, message = msg, cooldownMs = 10_000)
                        }
                    }
                    loopCounts.remove(lp.id)
                    for (k in range) doneRules.add(steps[k].id)
                    index = range.last + 1
                    acted = false
                    attempts = 0
                    completedRepeats = 0
                    failedTaps = 0
                    blankTicks = 0
                    missingTicks = 0
                    waitStartedAt = System.currentTimeMillis()
                    delay(AFTER_ACT_MS)
                    continue
                }
            }

            val hit = snap.hits.firstOrNull { it.rule.id == step.id }

            if (snap.error.isNotBlank()) {
                RunLog.record(
                    RunLog.Kind.TASK,
                    taskId = task.id,
                    ruleId = step.id,
                    text = "这一帧识别出错，暂停等待确认：${snap.error}",
                )
                pauseAndAwaitUser(
                    task = task,
                    step = step,
                    index = index,
                    total = steps.size,
                    reason = PauseReason.ANALYZE_ERROR,
                    detail = "「${step.displayName}」识别出错：${snap.error}（点「继续自动」重试）",
                    taps = taps,
                )
                delay(TICK_MS)
                continue
            }

            if (hit == null) {
                // 已执行过当前步且画面连续 2 帧切走 → 稳妥推进下一步
                if (acted) {
                    missingTicks++
                    if (missingTicks >= 2) {
                        advance("画面已经切走")
                        delay(AFTER_ACT_MS)
                        continue
                    }
                    delay(TICK_MS)
                    continue
                }

                blankTicks++

                // 智能前瞻匹配（Lookahead）：
                // 避免把「未登录」这类条件分支放前面时，已登录场景下傻等超时误报人工处理！
                val lookMax = enclosingLoop?.second?.last ?: steps.lastIndex
                val doLookahead = RunnerPolicy.allowLookaheadDuringStep(
                    kind = repeatKind,
                    repeatCount = step.repeatCount,
                    completedRepeats = completedRepeats,
                    located = located,
                    blankTicks = blankTicks,
                    isNotifyStep = step.act == RuleAct.NOTIFY,
                    hasFollowingSteps = index < lookMax,
                )
                if (doLookahead) {
                    val candidates = RunnerPolicy.lookaheadCandidateIndices(
                        currentIndex = index,
                        stepIds = stepIds,
                        doneRuleIds = doneRules,
                        located = located,
                        maxIndexInclusive = lookMax,
                    )
                    if (candidates.isNotEmpty()) {
                        val found = locateAmong(jpeg, profile, steps, candidates, rotationIndex)
                        if (found != null) {
                            val skippedNames = if (found.first > index) {
                                steps.subList(index, found.first).joinToString("、") { it.displayName }
                            } else {
                                ""
                            }
                            for (k in index until found.first) doneRules.add(steps[k].id)
                            index = found.first
                            acted = false
                            attempts = 0
                            failedTaps = 0
                            blankTicks = 0
                            missingTicks = 0
                            waitStartedAt = System.currentTimeMillis()
                            located = true
                            val landed = steps[index]
                            appContext?.let {
                                ProgressStore.save(it, ProgressStore.Progress(profile.packageName, task.id, landed.id))
                            }
                            val msg = if (skippedNames.isNotBlank()) {
                                "前瞻跳过未出现的「$skippedNames」，进入第 ${index + 1} 步「${landed.displayName}」"
                            } else {
                                "定位到第 ${index + 1} 步「${landed.displayName}」"
                            }
                            Log.i(TAG, msg)
                            RunLog.record(RunLog.Kind.TASK, taskId = task.id, ruleId = landed.id, text = msg, score = found.second.score)
                            _state.value = _state.value.copy(
                                taskId = task.id,
                                taskName = task.name,
                                stepIndex = index,
                                totalSteps = steps.size,
                                stepName = landed.displayName,
                                stepRuleId = landed.id,
                                detail = "第 ${index + 1}/${steps.size} 步：${landed.displayName}",
                                lastScore = found.second.score,
                                topBrief = found.second.brief(),
                                needsUser = false,
                                paused = false,
                                pauseReason = PauseReason.NONE,
                            )
                            continue
                        }
                    }
                    located = true
                }

                // 真实耗时超时检查（timeoutSec == 0 表示一直等不主动超时）
                val now = System.currentTimeMillis()
                val elapsedSec = ((now - waitStartedAt) / 1000L).coerceAtLeast(0L)
                if (RunnerPolicy.isTimedOut(waitStartedAt, now, timeoutSec)) {
                    // 超时前最后再全量扫描一次未完成步骤，绝不冤枉用户
                    val finalCandidates = RunnerPolicy.lookaheadCandidateIndices(index, steps.map { it.id }, doneRules, located = false)
                    val finalHit = if (finalCandidates.isNotEmpty()) locateAmong(jpeg, profile, steps, finalCandidates) else null
                    if (finalHit != null) {
                        for (k in index until finalHit.first) doneRules.add(steps[k].id)
                        index = finalHit.first
                        acted = false
                        attempts = 0
                        failedTaps = 0
                        blankTicks = 0
                        missingTicks = 0
                        waitStartedAt = System.currentTimeMillis()
                        continue
                    }

                    val near = snap.top?.let {
                        "最像「${it.rule.displayName}」${(it.score * 100).toInt()}%"
                    } ?: "画面未匹配当前规则"
                    RunLog.record(
                        RunLog.Kind.TASK,
                        taskId = task.id,
                        ruleId = step.id,
                        text = "等待第 ${index + 1} 步「${step.displayName}」超 ${timeoutSec}s，已原地暂停等待继续 | $near",
                    )
                    // 关键：绝不 return 杀死任务！原地挂起等用户点「继续自动」或「跳过此步」
                    pauseAndAwaitUser(
                        task = task,
                        step = step,
                        index = index,
                        total = steps.size,
                        reason = PauseReason.TIMEOUT,
                        detail = "等第 ${index + 1} 步「${step.displayName}」已超 ${timeoutSec} 秒（$near）。可在小窗手动处理后点「继续自动」或「跳过此步」",
                        taps = taps,
                    )
                    delay(300)
                    continue
                }

                val waitBadge = if (timeoutSec <= 0) "已等 ${elapsedSec}s · 不限时" else "已等 ${elapsedSec}/${timeoutSec}s"
                val waitDetail = when {
                    repeatKind == RunnerPolicy.RepeatKind.INFINITE && completedRepeats > 0 ->
                        "∞ 持续监控「${step.displayName}」（已点 $completedRepeats 次 · 等再次出现，$waitBadge）"
                    repeatKind == RunnerPolicy.RepeatKind.TIMES && step.repeatCount > 1 && completedRepeats > 0 ->
                        "第 ${index + 1}/${steps.size} 步：${step.displayName}（已完成 $completedRepeats/${step.repeatCount} 遍 · 等下次识别，$waitBadge）"
                    else -> "等第 ${index + 1}/${steps.size} 步：${step.displayName}（$waitBadge）"
                }
                _state.value = _state.value.copy(
                    taskId = task.id,
                    taskName = task.name,
                    stepIndex = index,
                    totalSteps = steps.size,
                    stepName = step.displayName,
                    stepRuleId = step.id,
                    detail = waitDetail,
                    lastScore = snap.top?.score ?: 0f,
                )
                delay(TICK_MS)
                continue
            }

            // 命中当前步！重置等待计时
            blankTicks = 0
            missingTicks = 0
            located = true
            waitStartedAt = System.currentTimeMillis()
            _state.value = _state.value.copy(
                taskId = task.id,
                taskName = task.name,
                stepName = step.displayName,
                stepRuleId = step.id,
                stepIndex = index,
                totalSteps = steps.size,
                lastScore = hit.score,
                topBrief = hit.brief(),
                detail = "第 ${index + 1}/${steps.size} 步：${step.displayName}",
            )

            // 多遍重复模式（指定遍数 N>=2 / 点到消失 / 无限重复此步）：
            // 每一遍都由外层循环重新抓帧识别，确认画面命中后再点击目标（含串联动作链），绝不盲戳旧坐标！
            if (isMultiRepeatStep && (step.act == RuleAct.TAP || step.act == RuleAct.NOTIFY_AND_TAP)) {
                val ok = actOn(hit)
                if (!ok) {
                    failedTaps++
                    if (failedTaps >= 5) {
                        pauseOnTapFailure(task, step, index, steps.size, failedTaps, taps)
                        delay(300)
                    } else {
                        delay(TICK_MS)
                    }
                    continue
                }
                taps++
                failedTaps = 0
                waitStartedAt = System.currentTimeMillis()
                if (step.chain.isNotEmpty()) {
                    val chainTaps = executeChain(profile, task, step, index, steps.size, taps)
                    if (chainTaps < 0) {
                        delay(300)
                        continue
                    }
                    taps += chainTaps
                }
                completedRepeats++
                appContext?.let {
                    ProgressStore.save(it, ProgressStore.Progress(profile.packageName, task.id, step.id))
                }
                when (RunnerPolicy.decideAfterRepeatTap(repeatKind, step.repeatCount, completedRepeats)) {
                    RunnerPolicy.PostTapRepeatDecision.ADVANCE_STEP_NOW -> {
                        advance("已完成全部 $completedRepeats/${step.repeatCount} 遍识别点击")
                        delay(AFTER_ACT_MS)
                        continue
                    }
                    RunnerPolicy.PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE -> {
                        acted = false
                        missingTicks = 0
                        val msg = if (repeatKind == RunnerPolicy.RepeatKind.INFINITE) {
                            "∞ 持续识别点击「${step.displayName}」（已完成 $completedRepeats 次）"
                        } else {
                            "第 ${index + 1}/${steps.size} 步：${step.displayName}（第 $completedRepeats/${step.repeatCount} 遍）"
                        }
                        RunLog.record(RunLog.Kind.ACT, taskId = task.id, ruleId = step.id, score = hit.score, text = msg)
                        _state.value = _state.value.copy(detail = msg, tapCount = taps, history = history.toList())
                        delay(step.repeatIntervalMs.coerceIn(200, 10000).toLong())
                        continue
                    }
                    RunnerPolicy.PostTapRepeatDecision.HOLD_UNTIL_DISAPPEAR -> {
                        acted = true
                        missingTicks = 0
                        val msg = "第 ${index + 1}/${steps.size} 步：${step.displayName}（已点 $completedRepeats 次 · 点到消失为止）"
                        RunLog.record(RunLog.Kind.ACT, taskId = task.id, ruleId = step.id, score = hit.score, text = msg)
                        _state.value = _state.value.copy(detail = msg, tapCount = taps, history = history.toList())
                        delay(step.repeatIntervalMs.coerceIn(200, 10000).toLong())
                        continue
                    }
                    RunnerPolicy.PostTapRepeatDecision.STANDARD_SINGLE -> Unit
                }
            }

            if (!acted) {
                when (step.act) {
                    RuleAct.NOTIFY -> {
                        actOn(hit)
                        acted = true
                        delay(TICK_MS)
                        continue
                    }
                    RuleAct.NOTHING -> {
                        actOn(hit)
                        advance("只看不做")
                        delay(TICK_MS)
                        continue
                    }
                    RuleAct.TAP, RuleAct.NOTIFY_AND_TAP -> {
                        val ok = actOn(hit)
                        attempts++
                        if (ok) {
                            taps++
                            failedTaps = 0
                            acted = true
                            appContext?.let {
                                ProgressStore.save(it, ProgressStore.Progress(profile.packageName, task.id, step.id))
                            }
                            if (step.chain.isNotEmpty()) {
                                val chainTaps = executeChain(profile, task, step, index, steps.size, taps)
                                if (chainTaps < 0) {
                                    acted = false
                                    delay(300)
                                    continue
                                }
                                taps += chainTaps
                                advance("主点击 + 串联 ${step.chain.size} 步完成")
                                delay(AFTER_ACT_MS)
                                continue
                            }
                            if (maxTries == 1) {
                                advance("点一下就行")
                                delay(AFTER_ACT_MS)
                                continue
                            }
                            if (attempts >= maxTries) {
                                advance("点满 $attempts 次")
                                delay(AFTER_ACT_MS)
                                continue
                            }
                        } else {
                            failedTaps++
                            if (attempts >= maxTries || failedTaps >= 5) {
                                pauseOnTapFailure(task, step, index, steps.size, attempts, taps)
                                delay(300)
                                continue
                            }
                        }
                    }
                }
            } else {
                when (step.act) {
                    RuleAct.NOTIFY -> {
                        // 提醒等待态：继续监听画面；如果用户手动处理使页面切走，上面 hit==null 分支会自动推进；
                        // 如果用户直接点「继续自动」，resume() 触发 skipRequested 也会立即推进下一步！
                        _state.value = _state.value.copy(
                            detail = "已提醒「${step.displayName}」，在小窗处理完可等切页或直接点「继续自动」",
                            needsUser = true,
                            pauseReason = PauseReason.NOTIFY_WAIT,
                        )
                        delay(TICK_MS)
                        continue
                    }
                    RuleAct.NOTHING -> {
                        advance("只看不做")
                        delay(TICK_MS)
                        continue
                    }
                    RuleAct.TAP, RuleAct.NOTIFY_AND_TAP -> {
                        if (attempts >= maxTries) {
                            advance("点满 $attempts 次")
                            delay(AFTER_ACT_MS)
                            continue
                        }
                        val ok = actOn(hit)
                        attempts++
                        if (ok) {
                            taps++
                            failedTaps = 0
                            appContext?.let {
                                ProgressStore.save(it, ProgressStore.Progress(profile.packageName, task.id, step.id))
                            }
                            if (attempts >= maxTries) {
                                advance("点满 $attempts 次")
                                delay(AFTER_ACT_MS)
                                continue
                            }
                        } else {
                            failedTaps++
                            if (attempts >= maxTries || failedTaps >= 5) {
                                pauseOnTapFailure(task, step, index, steps.size, attempts, taps)
                                delay(300)
                                continue
                            }
                        }
                    }
                }
            }

            _state.value = _state.value.copy(tapCount = taps, history = history.toList())
            delay(AFTER_ACT_MS)
        }
        return taps
    }

    /**
     * 执行单卡串联动作链：主动作点击后按顺序等待并点击每个子按钮。
     * 返回本次串联成功点击次数；若某子步骤超时未出现或点击失败，原地进入可恢复挂起态并返回 -1（绝不 return 杀死任务）。
     */
    private suspend fun CoroutineScope.executeChain(
        profile: AppProfile,
        task: Task,
        step: ScreenRule,
        index: Int,
        total: Int,
        tapsSoFar: Int,
    ): Int {
        var addedTaps = 0
        for ((cIdx, ca) in step.chain.withIndex()) {
            if (!isActive) return -1
            val label = ca.name.ifBlank { "串联#${cIdx + 1}" }
            _state.value = _state.value.copy(
                detail = "第 ${index + 1}/$total 步「${step.displayName}」→ 执行 $label（${cIdx + 1}/${step.chain.size}）",
            )
            delay(ca.waitMs.coerceIn(150, 5000).toLong())
            if (!isActive) return -1

            if (ca.templateFile.isBlank() && ca.fixedNx >= 0f && ca.fixedNy >= 0f) {
                val ok = VirtualScreenClient.tap(ca.fixedNx, ca.fixedNy)
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = task.id,
                    ruleId = step.id,
                    text = "串联 $label " + (if (ok) "点固定坐标" else "点固定坐标失败") +
                        " (${"%.2f".format(ca.fixedNx)}, ${"%.2f".format(ca.fixedNy)})",
                )
                if (!ok) {
                    pauseAndAwaitUser(
                        task = task,
                        step = step,
                        index = index,
                        total = total,
                        reason = PauseReason.TAP_FAILED,
                        detail = "「${step.displayName}」的 $label 点击失败，已暂停，点「继续自动」重试。",
                        taps = tapsSoFar + addedTaps,
                    )
                    return -1
                }
                addedTaps++
                continue
            }

            if (ca.templateFile.isBlank()) continue
            val subRule = ScreenRule(
                id = "${step.id}_c$cIdx",
                name = label,
                act = RuleAct.TAP,
                templateFiles = listOf(ca.templateFile),
                templateThreshold = if (step.customThreshold) step.templateThreshold else profile.threshold,
                customThreshold = step.customThreshold,
                useSearchRegion = ca.useRoi,
                roiLeft = ca.roiLeft,
                roiTop = ca.roiTop,
                roiRight = ca.roiRight,
                roiBottom = ca.roiBottom,
            )
            val deadline = System.currentTimeMillis() + ca.timeoutMs.coerceIn(1000, 20000)
            var subDone = false
            while (isActive && System.currentTimeMillis() <= deadline) {
                if (pausedFlag) {
                    delay(250)
                    continue
                }
                val jpeg = VirtualScreenClient.grabFrameForOcr(90)
                if (jpeg != null) {
                    val snap = Analyzer.analyze(jpeg, profile, listOf(subRule))
                    val subHit = snap.hits.firstOrNull { it.rule.id == subRule.id }
                    if (subHit != null && (subHit.points.isNotEmpty() || ca.fixedNx >= 0f)) {
                        val (nx, ny) = if (ca.fixedNx >= 0f && ca.fixedNy >= 0f) {
                            ca.fixedNx to ca.fixedNy
                        } else {
                            subHit.points.first()
                        }
                        val ok = VirtualScreenClient.tap(nx, ny)
                        RunLog.record(
                            RunLog.Kind.ACT,
                            taskId = task.id,
                            ruleId = step.id,
                            score = subHit.score,
                            text = "串联 $label " + (if (ok) "命中并点击" else "点击失败") +
                                " (${"%.2f".format(nx)}, ${"%.2f".format(ny)})",
                        )
                        if (ok) {
                            addedTaps++
                            subDone = true
                            break
                        }
                    }
                }
                delay(450)
            }
            if (!subDone) {
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = task.id,
                    ruleId = step.id,
                    text = "串联 $label 超时(${ca.timeoutMs}ms)未出现，已原地暂停",
                )
                pauseAndAwaitUser(
                    task = task,
                    step = step,
                    index = index,
                    total = total,
                    reason = PauseReason.TAP_FAILED,
                    detail = "「${step.displayName}」的串联动作「$label」超时未出现，已暂停。点「继续自动」将重新执行本步。",
                    taps = tapsSoFar + addedTaps,
                )
                return -1
            }
        }
        return addedTaps
    }

    private fun pauseAndAwaitUser(
        task: Task,
        step: ScreenRule,
        index: Int,
        total: Int,
        reason: PauseReason,
        detail: String,
        taps: Int,
    ) {
        pausedFlag = true
        _state.value = _state.value.copy(
            taskId = task.id,
            taskName = task.name,
            stepIndex = index,
            totalSteps = total,
            stepName = step.displayName,
            stepRuleId = step.id,
            detail = detail,
            needsUser = true,
            paused = true,
            pauseReason = reason,
            tapCount = taps,
        )
    }

    private fun pauseOnTapFailure(
        task: Task,
        step: ScreenRule,
        index: Int,
        total: Int,
        count: Int,
        taps: Int,
    ) {
        Log.w(TAG, "❌「${step.displayName}」点击失败 $count 次，原地挂起等用户确认")
        RunLog.record(
            RunLog.Kind.ACT,
            taskId = task.id,
            ruleId = step.id,
            text = "点击失败 $count 次，已原地暂停等待处理",
        )
        pauseAndAwaitUser(
            task = task,
            step = step,
            index = index,
            total = total,
            reason = PauseReason.TAP_FAILED,
            detail = "「${step.displayName}」连续 $count 次未能点击到目标，已暂停。检查模板/坐标后点「继续自动」或「跳过此步」。",
            taps = taps,
        )
    }

    private suspend fun locateAmong(
        jpeg: ByteArray,
        profile: AppProfile,
        steps: List<ScreenRule>,
        candidateIndices: List<Int>,
        rotationIndex: Int = 0,
    ): Pair<Int, RuleScore>? {
        val candidateRules = candidateIndices.mapNotNull { steps.getOrNull(it) }
        if (candidateRules.isEmpty()) return null
        val snap = Analyzer.analyze(jpeg, profile, candidateRules, rotationIndex = rotationIndex)
        val hit = snap.hits.firstOrNull() ?: return null
        val idx = steps.indexOfFirst { it.id == hit.rule.id }
        return if (idx >= 0) idx to hit else null
    }

    private fun trim(history: MutableList<String>) {
        if (history.size > 12) history.removeAt(0)
    }

    private suspend fun CoroutineScope.waitPrecondition(profile: AppProfile, task: Task): Boolean {
        val words = task.precondition.filter { it.isNotBlank() }
        if (words.isEmpty()) return true
        val gate = ScreenRule(
            id = "gate_" + task.id,
            name = task.name + " 前置",
            screenText = words,
            targetText = "",
            act = RuleAct.NOTHING,
            minCoverage = 1f,
        )
        val started = System.currentTimeMillis()
        _state.value = _state.value.copy(
            taskId = task.id,
            taskName = task.name,
            detail = "等前置条件：${words.joinToString(" + ")}",
        )
        RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "等前置条件 ${words.joinToString(" + ")}")
        while (isActive) {
            val jpeg = VirtualScreenClient.grabFrameForOcr(90)
            if (jpeg != null) {
                val snap = Analyzer.analyze(jpeg, profile, listOf(gate))
                if (snap.hits.isNotEmpty()) {
                    Log.i(TAG, "前置条件齐了：${words.joinToString(" + ")}")
                    RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "前置条件齐了")
                    return true
                }
                _state.value = _state.value.copy(
                    detail = "等前置条件：${words.joinToString(" + ")}（${snap.top?.hitWords ?: 0}/${words.size}）",
                )
            }
            if (RunnerPolicy.isTimedOut(started, System.currentTimeMillis(), timeoutSec)) {
                return false
            }
            delay(TICK_MS)
        }
        return false
    }

    private suspend fun actOn(hit: RuleScore): Boolean = when (hit.rule.act) {
        RuleAct.NOTIFY -> {
            val text = hit.rule.notifyText.ifBlank { "看到「${hit.rule.displayName}」了，等你处理" }
            appContext?.let {
                AlertNotifier.notify(it, key = hit.rule.id, title = hit.rule.displayName, message = text, cooldownMs = 10_000)
            }
            Log.i(TAG, "🔔 按规则「${hit.rule.displayName}」提醒：$text")
            RunLog.record(RunLog.Kind.ACT, ruleId = hit.rule.id, text = "提醒：$text", score = hit.score)
            _state.value = _state.value.copy(
                needsUser = true,
                pauseReason = PauseReason.NOTIFY_WAIT,
                detail = "提醒：$text",
            )
            false
        }

        RuleAct.NOTHING -> {
            Log.i(TAG, "「${hit.rule.displayName}」命中，规则是只看不做")
            RunLog.record(RunLog.Kind.ACT, ruleId = hit.rule.id, text = "只看不做", score = hit.score)
            true
        }

        RuleAct.TAP -> tapTarget(hit)

        RuleAct.NOTIFY_AND_TAP -> {
            val text = hit.rule.notifyText.ifBlank { "已命中「${hit.rule.displayName}」，正在自动点击" }
            appContext?.let {
                AlertNotifier.notify(it, key = hit.rule.id, title = hit.rule.displayName, message = text, cooldownMs = 10_000)
            }
            RunLog.record(RunLog.Kind.ACT, ruleId = hit.rule.id, text = "通知并点击：$text", score = hit.score)
            tapTarget(hit)
        }
    }

    private suspend fun tapTarget(hit: RuleScore): Boolean {
        val rule = hit.rule
        // 若用户显式选了固定坐标，优先使用固定坐标
        if (rule.fixedNx >= 0f && rule.fixedNy >= 0f) {
            val ok = VirtualScreenClient.tap(rule.fixedNx, rule.fixedNy)
            Log.i(
                TAG,
                if (ok) "✅「${rule.displayName}」点固定坐标 (${"%.2f".format(rule.fixedNx)}, ${"%.2f".format(rule.fixedNy)})"
                else "❌「${rule.displayName}」点固定坐标失败",
            )
            RunLog.record(
                RunLog.Kind.ACT, ruleId = rule.id, score = hit.score,
                text = (if (ok) "点了固定坐标" else "点固定坐标失败") +
                    " (${"%.2f".format(rule.fixedNx)}, ${"%.2f".format(rule.fixedNy)})",
            )
            return ok
        }

        if (hit.points.isNotEmpty()) {
            val wanted = rule.imageIndex.coerceAtLeast(0)
            val idx = wanted.coerceAtMost(hit.points.lastIndex)
            val (nx, ny) = hit.points[idx]
            val ok = VirtualScreenClient.tap(nx, ny)
            Log.i(
                TAG,
                if (ok) "✅「${rule.displayName}」点图片第 ${idx + 1}/${hit.points.size} 处 (${"%.2f".format(nx)}, ${"%.2f".format(ny)})"
                else "❌「${rule.displayName}」点图片位置失败",
            )
            RunLog.record(
                RunLog.Kind.ACT, ruleId = rule.id, score = hit.score,
                text = (if (ok) "点了图片第 ${idx + 1} 处" else "点图片失败") +
                    " (${"%.2f".format(nx)}, ${"%.2f".format(ny)})",
            )
            return ok
        }

        var target = hit.target
        if (target == null && rule.scrollToFind && rule.targetText.isNotBlank()) {
            target = scrollToFind(rule.targetText, rule.scrollTimes)
        }

        val (nx, ny) = when {
            target != null -> target.nx to target.ny
            else -> {
                _state.value = _state.value.copy(
                    detail = "到了「${rule.displayName}」，但画面里找不到要点的「${rule.targetText}」",
                )
                RunLog.record(RunLog.Kind.ACT, ruleId = rule.id, score = hit.score, text = "找不到要点的「${rule.targetText}」")
                return false
            }
        }
        val ok = VirtualScreenClient.tap(nx, ny)
        Log.i(
            TAG,
            if (ok) "✅「${rule.displayName}」点击 (${"%.2f".format(nx)}, ${"%.2f".format(ny)}) 置信度=${"%.2f".format(hit.score)}"
            else "❌「${rule.displayName}」点击失败",
        )
        RunLog.record(
            RunLog.Kind.ACT, ruleId = rule.id, score = hit.score,
            text = (if (ok) "点了" else "点失败") + " (${"%.2f".format(nx)}, ${"%.2f".format(ny)})",
        )
        return ok
    }

    private suspend fun scrollToFind(targetText: String, times: Int): OcrEngine.Line? {
        val rounds = times.coerceIn(1, 8)
        repeat(rounds) { i ->
            VirtualScreenClient.swipe(0.5f, 0.72f, 0.5f, 0.30f, 400)
            delay(500)
            val jpeg = VirtualScreenClient.grabFrameForOcr(90) ?: return@repeat
            val snap = Analyzer.analyze(jpeg, profileRef, profileRef.tasks.flatMap { it.rules })
            val found = Similarity.find(targetText, snap.lines, profileRef.threshold)?.first
            if (found != null) {
                Log.i(TAG, "滑了 ${i + 1} 次找到「$targetText」")
                return found
            }
        }
        Log.w(TAG, "滑了 $rounds 次还是没找到「$targetText」")
        return null
    }
}
