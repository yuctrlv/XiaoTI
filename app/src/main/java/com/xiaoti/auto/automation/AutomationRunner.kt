package com.xiaoti.auto.automation

import android.content.Context
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import android.graphics.BitmapFactory
import com.xiaoti.auto.rules.StationPage
import android.util.Log
import kotlin.math.abs
import kotlin.random.Random
import com.xiaoti.auto.account.AccountProfilePolicy
import com.xiaoti.auto.account.AccountStore
import com.xiaoti.auto.account.AccountSwitcher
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
import com.xiaoti.auto.rules.ScrollDir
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
    private const val TICK_MS = 400L
    private const val AFTER_ACT_MS = 550L

    data class State(
        val progress: RunProgress = RunProgress(),
        val interrupted: Boolean = false,
        val stopped: Boolean = false,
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
        val incompleteCrafts: Int = 0,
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
        val selectedAccountId: String = "",
    )

    private data class JumpRequest(
        val packageName: String,
        val taskId: String,
        val ruleId: String,
        val alreadyActed: Boolean,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var job: Job? = null
    @Volatile private var profileRef: AppProfile = AppProfile.empty()
    @Volatile private var appContext: Context? = null
    @Volatile private var lastStartArgs: StartArgs? = null
    /** 画面无变化超时秒数；0 表示一直等待不主动超时 */
    @Volatile private var timeoutSec: Int = AppSettings.DEFAULT_FRAME_TIMEOUT
    @Volatile private var retryCap: Int = 3
    @Volatile private var requestedAccountId: String = ""
    @Volatile private var loopForeverFlag: Boolean = false
    @Volatile private var incidentId = 0L
    private var incidentTimer: Job? = null
    private var incidentContext: Context? = null
    @Volatile private var cleaningUp = false
    @Volatile private var pausedFlag: Boolean = false
    @Volatile private var resumeRequested: Boolean = false
    @Volatile private var skipRequested: Boolean = false
    @Volatile private var pendingJump: JumpRequest? = null

    private val ownScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    fun pause() {
        if (!isRunning() || _state.value.needsUser) return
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
    @Synchronized
    private fun clearIncident() {
        incidentTimer?.cancel()
        incidentTimer = null
        incidentId = 0
        incidentContext?.let { AlertNotifier.clear(it) }
        incidentContext = null
    }

    @Synchronized
    private fun armIncident(ctx: Context, detail: String) {
        clearIncident()
        val id = android.os.SystemClock.elapsedRealtimeNanos()
        incidentId = id
        incidentContext = ctx
        val displayId = VirtualScreenClient.state.value.displayId
        val pkg = _state.value.packageName
        val summary = detail.replace(Regex("[0-9]{6,}"), "***").take(100)
        AlertNotifier.notify(ctx, "incident", "任务已暂停", "$summary。3 分钟无人处理将关闭副屏和游戏", 0, id)
        incidentTimer = ownScope.launch(Dispatchers.IO) {
            delay(180_000L)
            synchronized(AutomationRunner) {
                if (incidentId != id || !_state.value.needsUser) return@launch
                cleaningUp = true
                incidentTimer = null
                stop()
            }
            try {
                if (displayId >= 0 && VirtualScreenClient.state.value.displayId == displayId) {
                    val isMain = VirtualScreenClient.state.value.isMainDisplay
                    if (pkg.isNotBlank() && (isMain || !VirtualScreenClient.isPackageRunningOnMain(pkg)))
                        VirtualScreenClient.destroyDisplayAndStop(pkg)
                    else VirtualScreenClient.destroyDisplay()
                }
                com.xiaoti.auto.ui.OverlayPanel.hide()
                val reason = "异常暂停 3 分钟无人处理，任务已结束"
                RunLog.record(RunLog.Kind.SYS, text = reason)
                _state.value = _state.value.copy(detail = reason)
            } finally {
                cleaningUp = false
            }
        }
    }

    @Synchronized
    fun handleIncident(id: Long, retry: Boolean) {
        if (id == 0L || id != incidentId || !_state.value.needsUser) return
        if (retry) resume() else stop()
    }

    @Synchronized
    fun resume() {
        if (!isRunning() || !_state.value.paused) return
        clearIncident()
        val cur = _state.value
        val action = if (cur.needsUser) RunnerPolicy.ResumeAction.RETRY_CURRENT_STEP else RunnerPolicy.resolveResumeAction(cur.pauseReason)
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
        if (!isRunning() || _state.value.needsUser) return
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
            selectedAccountId = lastStartArgs?.selectedAccountId.orEmpty(),
        )
        return true
    }

    // 与制造任务共用互斥和停止入口，切号本身不进入 runAll，也不写制造计时。
    @Synchronized
    fun switchOnly(context: Context, profile: AppProfile, accountId: String) {
        if (isRunning() || com.xiaoti.auto.account.AccountRecorder.state.value.running) return
        val ctx = context.applicationContext
        val target = AccountStore.reload(ctx).findById(accountId) ?: return
        val pkg = profile.packageName
        pausedFlag = false
        resumeRequested = false
        val initial = State(
            running = true, packageName = pkg, taskId = SWITCH_ONLY,
            progress = RunProgress(account = target.displayName, stage = "切换账号", action = "准备副屏"),
            detail = "正在准备切换到「${target.displayName}」",
        )
        _state.value = initial
        job = ownScope.launch(Dispatchers.IO) {
            try {
                check(pkg.isNotBlank()) { "未找到游戏" }
                check(VirtualScreenClient.bind()) { "请先连接 Shizuku" }
                val screen = withTimeoutOrNull(5000) { VirtualScreenClient.state.first { it.connected } }
                    ?: error("副屏服务连接超时")
                val mainMode = AppSettings.load(ctx).isMainDisplayMode
                if (!mainMode) {
                    check(!VirtualScreenClient.isPackageRunningOnMain(pkg)) { "请先退出主屏游戏，再点切换" }
                }
                if (screen.displayId < 0 || screen.isMainDisplay != mainMode) {
                    check(VirtualScreenClient.prepareForRun(ctx) >= 0) { if (mainMode) "主屏模式准备失败" else "副屏创建失败" }
                    delay(if (mainMode) 300 else 900)
                }
                check(VirtualScreenClient.state.value.displayId >= 0) { if (mainMode) "主屏未就绪" else "副屏未就绪" }
                check(VirtualScreenClient.launchPackage(pkg)) { "游戏启动失败" }
                delay(700)
                val result = loginWithRecovery(ctx, target, { !isActive }) { msg ->
                    if (isActive) _state.value = initial.copy(detail = msg, progress = initial.progress.copy(action = msg))
                }
                if (!isActive) return@launch
                val detail = "已核对「${target.displayName}」，未执行制造"
                _state.value = initial.copy(running = false, finished = true, detail = detail, tapCount = result.taps)
                RunLog.record(RunLog.Kind.TASK, text = detail)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (!isActive) return@launch
                val detail = e.message ?: "切号失败"
                _state.value = initial.copy(running = false, interrupted = true, detail = detail)
                RunLog.record(RunLog.Kind.SYS, text = detail)
            }
        }
    }

    private suspend fun loginWithRecovery(
        context: Context,
        targetAccount: com.xiaoti.auto.account.AccountProfile,
        isCancelled: () -> Boolean,
        onStatus: (String) -> Unit,
    ): AccountSwitcher.SwitchResult.Success {
        while (!isCancelled()) {
            val result = AccountSwitcher.ensureLoggedIn(context, targetAccount, isCancelled, onStatus)
            val reason = when (result) {
                is AccountSwitcher.SwitchResult.Success -> return result
                is AccountSwitcher.SwitchResult.Failed -> result.reason
            }
            if (isCancelled()) break
            val msg = "切换到「${targetAccount.displayName}」失败 · $reason"
            RunLog.record(RunLog.Kind.TASK, text = msg)
            pausedFlag = true
            _state.value = _state.value.copy(detail = msg, needsUser = true, paused = true, pauseReason = PauseReason.TIMEOUT)
            armIncident(context, msg)
            while (pausedFlag && !isCancelled()) delay(200)
            resumeRequested = false
        }
        throw kotlinx.coroutines.CancellationException("已停止切号")
    }

    const val SWITCH_ONLY = "manual_account_switch"

    @Synchronized
    fun start(
        scope: CoroutineScope? = null,
        profile: AppProfile,
        context: Context? = null,
        timeoutSec: Int = AppSettings.DEFAULT_FRAME_TIMEOUT,
        retryCap: Int = 3,
        loopForever: Boolean = false,
        clearSavedProgress: Boolean = false,
        prepareDisplay: (suspend () -> Unit)? = null,
        selectedAccountId: String = "",
        respectWakePolicy: Boolean = false,
    ): Job? {
        if (isRunning() || com.xiaoti.auto.account.AccountRecorder.isRunning()) {
            Log.w(TAG, "已经在跑了")
            return null
        }
        if (profile.tasks.none { it.enabled && it.stepCount > 0 }) {
            _state.value = State(detail = "没有能跑的任务，先去步骤页加几步")
            return null
        }
        profileRef = profile
        appContext = context?.applicationContext
        this.timeoutSec = if (timeoutSec <= 0) 0 else timeoutSec.coerceIn(5, 300)
        this.retryCap = retryCap.coerceIn(1, 10)
        this.loopForeverFlag = loopForever
        this.requestedAccountId = selectedAccountId
        this.respectWakePolicyFlag = respectWakePolicy
        this.lastStartArgs = StartArgs(profile.packageName, this.timeoutSec, this.retryCap, selectedAccountId)
        pausedFlag = false
        resumeRequested = false
        skipRequested = false
        pendingJump = null

        if (clearSavedProgress) {
            appContext?.let { ProgressStore.clear(it, profile.packageName) }
        }

        TemplateMatcher.retain(profile.tasks.flatMap { t -> t.rules.map { it.id } })
        observedFinishTimes.clear()
        craftFailures.clear()
        stageBreakRequested = false
        fatalStopDetail = ""
        levelsSyncedThisRun = false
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
                ErrorSnapshotStore.reset()
                prepareDisplay?.invoke()
                runAll()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                RunLog.finishRound("已停止")
                throw cancelled
            } catch (t: Throwable) {
                RunLog.finishRound("执行中断 · ${t.message}")
                Log.e(TAG, "跑挂了", t)
                _state.value = _state.value.copy(
                    running = false,
                    paused = false,
                    needsUser = false,
                    pauseReason = PauseReason.NONE,
                    interrupted = true,
                    detail = "出错了：${t.message}",
                )
            } finally {
                // 也覆盖副屏准备失败、提前返回和任务被取消的路径。
                appContext?.let { ctx ->
                    runCatching {
                        if (!AppSettings.load(ctx).scheduleEnabled) return@runCatching
                        val finishes = synchronized(observedFinishTimes) { observedFinishTimes.toList() }
                        HarvestScheduler.rescheduleFromStoredTimers(ctx, extraObservedFinishes = finishes)
                    }.onFailure { Log.e(TAG, "重新预约制造任务失败", it) }
                }
            }
        }
        job?.invokeOnCompletion {
            ErrorSnapshotStore.reset()
            restoreTargetAppAudio()
        }
        muteTargetAppIfNeeded(appContext, profile.packageName)
        return job
    }

    @Synchronized
    fun stopIfOwner(owner: Job) {
        if (job === owner && owner.isActive) stop()
    }


    @Volatile
    private var mutedTargetPkg: String = ""

    private val craftFailures = mutableListOf<String>()
    private val observedFinishTimes = java.util.Collections.synchronizedList(mutableListOf<Long>())

    @Volatile
    private var stageBreakRequested = false

    @Volatile
    private var fatalStopDetail = ""

    @Volatile
    private var levelsSyncedThisRun = false

    @Volatile
    private var respectWakePolicyFlag = false

    private fun muteTargetAppIfNeeded(ctx: Context?, packageName: String) {
        if (ctx == null || packageName.isBlank()) return
        if (!AppSettings.load(ctx).muteDuringRun) return
        Thread {
            runCatching {
                if (!isRunning()) return@runCatching
                val ok = VirtualScreenClient.setPackageAudioMuted(packageName, true)
                if (ok) {
                    if (!isRunning()) {
                        VirtualScreenClient.setPackageAudioMuted(packageName, false)
                        return@runCatching
                    }
                    mutedTargetPkg = packageName
                    Log.i(TAG, "🔇 已通过 appops 单独静音 $packageName（不影响主屏音视频）")
                    RunLog.record(RunLog.Kind.SYS, text = "🔇 已仅对游戏单独静音（不影响主屏 B站/音乐）")
                } else {
                    Log.w(TAG, "Shizuku 不可用，跳过单独静音（绝不静音全局媒体音量）")
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun restoreTargetAppAudio() {
        val pkg = mutedTargetPkg.ifBlank { profileRef.packageName }
        if (pkg.isBlank()) return
        mutedTargetPkg = ""
        Thread {
            runCatching {
                if (VirtualScreenClient.setPackageAudioMuted(pkg, false)) {
                    Log.i(TAG, "🔊 已恢复 $pkg 声音与音频焦点")
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** 规则改了但不想打断当前任务时用：直接换掉内存里的那份 */
    fun updateProfile(profile: AppProfile) {
        if (profile.packageName == profileRef.packageName) {
            profileRef = profile
            Log.i(TAG, "规则已更新，下一次判定就用新的")
        }
    }

    @Synchronized
    fun stop() {
        clearIncident()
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
                stopped = true,
                detail = "已手动停止",
            )
        }
        restoreTargetAppAudio()
    }

    fun isRunning(): Boolean = cleaningUp || job?.isActive == true


    fun reset() {
        stop()
        _state.value = State()
    }

    private fun showAction(label: String) {
        val current = _state.value
        _state.value = current.copy(progress = current.progress.copy(action = label))
    }

    private suspend fun CoroutineScope.runAll() {
        var taps = 0
        var round = 1
        val history = mutableListOf<String>()
        val multiCfg = appContext?.let { AccountStore.reload(it) }
        if (multiCfg?.missingTarget == true) {
            val reason = "已开启多号轮换，请先勾选账号"
            RunLog.record(RunLog.Kind.SYS, text = reason)
            _state.value = _state.value.copy(running = false, interrupted = true, detail = reason)
            return
        }
        val rotationMode = multiCfg?.enabled == true
        val multiAccounts = multiCfg?.resolveExecutionTargets(requestedAccountId).orEmpty()
        val multiMode = multiAccounts.isNotEmpty()
        var executed = 0
        do {
            if (!isActive) return
            val profile = profileRef
            val tasks = profile.enabledTasks.filter { it.stepCount > 0 }
            if (tasks.isEmpty()) break

            RunLog.beginRound(round)
            if (round > 1) {
                appContext?.let { ProgressStore.clear(it, profile.packageName) }
                _state.value = _state.value.copy(
                    round = round,
                    progress = RunProgress(), stepName = "",
                    detail = "🔁 开始第 $round 轮自动执行…",
                )
                RunLog.record(RunLog.Kind.TASK, taskId = profile.packageName, text = "🔁 开始第 $round 轮自动执行")
                delay(700)
            }

            if (multiMode) {
                val ctx = appContext!!
                val now = System.currentTimeMillis()
                // 定时闹钟严格按唤醒策略跳过未到期号；手动点「开始轮换」采用三层智能挑号：
                // 有到期号时直接跳过未到期号（如直接跑星空、不浪费时间跑鱼），全未到期时才全扫同步。
                val due = if (rotationMode) {
                    val accountTimes = multiAccounts.map { account ->
                        val times = AccountStore.loadAccountStations(ctx, account.id).filter { it.enabled }.map { it.finishAtMs }
                        account to times
                    }
                    val wakePolicy = AccountStore.wakePolicy(ctx)
                    val rawDue = if (respectWakePolicyFlag) {
                        AccountProfilePolicy.selectDueAccounts(accountTimes, now, wakePolicy)
                    } else {
                        AccountProfilePolicy.selectAccountsForManualRun(accountTimes, now, wakePolicy)
                    }
                    // 多号就近优先：手动启动优先先跑首页当前选中的账号，定时闹钟优先先跑游戏内已登录账号，少切一次号。
                    if (respectWakePolicyFlag) {
                        AccountProfilePolicy.prioritizeExecutionOrder(rawDue, multiCfg?.activeAccountId, requestedAccountId)
                    } else {
                        AccountProfilePolicy.prioritizeExecutionOrder(rawDue, requestedAccountId, multiCfg?.activeAccountId)
                    }
                } else {
                    multiAccounts
                }
                if (due.isEmpty()) {
                    RunLog.record(RunLog.Kind.TASK, text = "没有到期或待检查的账号")
                    break
                }
                for ((accIdx, acc) in due.withIndex()) {
                    if (!isActive) return
                    val prefix = "账号 ${accIdx + 1}/${due.size}「${acc.displayName}」"
                    _state.value = _state.value.copy(
                        progress = RunProgress(
                            account = "${acc.displayName} · ${accIdx + 1}/${due.size}",
                            stage = "切换账号", action = "正在确认登录状态",
                        ),
                        stepName = "", stepIndex = -1, totalSteps = 0, stepRuleId = "",
                        detail = "$prefix · 正在确认登录状态",
                    )
                    ErrorSnapshotStore.reset()
                    RunLog.locate("$prefix · 切换账号")
                    val switchRes = loginWithRecovery(
                        context = ctx,
                        targetAccount = acc,
                        isCancelled = { !isActive },
                        onStatus = { msg ->
                            RunLog.record(RunLog.Kind.ACT, text = msg)
                            _state.value = _state.value.copy(
                                detail = "$prefix · $msg",
                                progress = _state.value.progress.copy(action = msg),
                            )
                        },
                    )
                    taps += switchRes.taps
                    executed++
                    ProgressStore.clear(ctx, profile.packageName)
                    levelsSyncedThisRun = false
                    val before = craftFailures.size
                    kotlinx.coroutines.withContext(stationAccount.asContextElement(acc.id)) {
                        for ((i, task) in tasks.withIndex()) {
                            taps += runTask(profile, task, i, tasks.size, history, round)
                            if (!isActive || fatalStopDetail.isNotBlank()) break
                        }
                    }
                    if (!isActive) return
                    if (fatalStopDetail.isNotBlank()) break
                    if (craftFailures.size > before) {
                        RunLog.record(RunLog.Kind.TASK, taskId = profile.packageName,
                            text = "$prefix 部分完成，未续造：${craftFailures.drop(before).joinToString()}")
                        continue
                    }
                    AccountStore.markAccountRunCompleted(ctx, acc.id)
                    RunLog.record(
                        RunLog.Kind.TASK,
                        taskId = profile.packageName,
                        text = "✅ $prefix 本轮完成",
                    )
                }
            } else {
                for ((i, task) in tasks.withIndex()) {
                    if (!isActive) return
                    taps += runTask(profile, task, i, tasks.size, history, round)
                    if (!isActive) return
                }
            }

            if (loopForeverFlag && isActive && fatalStopDetail.isBlank() && craftFailures.isEmpty()) {
                RunLog.finishRound("本轮结束")
                round++
            } else {
                break
            }
        } while (isActive)
        val doneMsg = if (fatalStopDetail.isNotBlank()) {
            fatalStopDetail
        } else {
            // 全部任务与阶段正常跑完后统一清理断点进度，避免下次冷启动误停在最后一步
            appContext?.let { ProgressStore.clear(it, profileRef.packageName) }
            when {
                craftFailures.isNotEmpty() -> "部分完成，未续造：${craftFailures.joinToString("、")}"
                multiMode && executed == 0 -> "暂无到期任务"
                multiAccounts.size == 1 -> "已完成「${multiAccounts.single().displayName}」的任务"
                multiMode -> "轮换完成，已执行 $executed 次"
                round > 1 -> "共完成 $round 轮任务"
                else -> "已完成本轮制造台检查"
            }
        }
        val succeeded = fatalStopDetail.isBlank() && craftFailures.isEmpty()
        if (succeeded && rotationMode && executed > 0) {
            val ctx = requireNotNull(appContext)
            val config = AccountStore.reload(ctx)
            val target = config.findById(AccountStore.returnAccountId(ctx))
            if (target != null && target.id != config.activeAccountId) {
                RunLog.locate("切回${target.displayName}")
                _state.value = _state.value.copy(
                    progress = RunProgress(account = target.displayName, stage = "切换账号"),
                    stepName = "", stepRuleId = "", stepIndex = -1, totalSteps = 0,
                )
                loginWithRecovery(ctx, target, { !isActive }) { msg ->
                    showAction(msg)
                    RunLog.record(RunLog.Kind.ACT, text = msg)
                }
            }
        }
        _state.value = _state.value.copy(
            running = false,
            finished = succeeded,
            interrupted = !succeeded,
            incompleteCrafts = craftFailures.size,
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
        Log.i(TAG, if (succeeded) "✅ $doneMsg" else doneMsg)
        RunLog.finishRound("$doneMsg · 点击 $taps 次")

        // 任务正常完成后，按设置自动关闭虚拟副屏并清理后台游戏进程（省电不占资源；即使 0 号到期也不能残留副屏）
        if (succeeded) {
            val endSettings = appContext?.let { AppSettings.load(it) }
            if (endSettings != null && endSettings.completion != AppSettings.Completion.KEEP) {
                val exit = endSettings.completion == AppSettings.Completion.EXIT
                if (exit || endSettings.panel == AppSettings.Panel.OVERLAY) {
                    com.xiaoti.auto.ui.OverlayPanel.hide()
                }
                val pkg = profileRef.packageName
                runCatching {
                    if (exit && pkg.isNotBlank()) {
                        VirtualScreenClient.destroyDisplayAndStop(pkg)
                    } else {
                        VirtualScreenClient.destroyDisplay()
                    }
                }
                Log.i(TAG, "🧹 任务已完成，已自动关闭虚拟副屏")
                RunLog.record(RunLog.Kind.TASK, taskId = pkg, text = "🧹 任务已完成，已自动关闭虚拟副屏")
            }
        }
    }

    // Coroutine context carries the account across dispatcher changes, including cancellation.
    private val stationAccount = ThreadLocal<String?>()

    private fun stationSettings(ctx: Context): AppSettings.Snapshot {
        val settings = AppSettings.load(ctx)
        val id = stationAccount.get() ?: return settings
        return settings.copy(dfmStations = AccountStore.loadAccountStations(ctx, id))
    }

    private fun saveStationSettings(ctx: Context, settings: AppSettings.Snapshot) {
        val id = stationAccount.get()
        if (id == null) AppSettings.save(ctx, settings)
        else AccountStore.saveAccountStations(ctx, id, settings.dfmStations)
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
        val settings = appContext?.let { stationSettings(it) } ?: AppSettings.Snapshot()
        val enabledStations = settings.dfmStations.filter { it.enabled }.map { it.id }.toSet()
        val selectedCraft = settings.dfmStations.associate { it.id to it.effectiveSelectedItem() }
        val fallbackCraft = settings.dfmStations.associate { it.id to it.effectiveFallbackItem() }
        val stages = RunnerPolicy.buildExecutionStages(
            rules = task.rules.map {
                RunnerPolicy.StageRuleMeta(
                    id = it.id,
                    groupName = it.groupName,
                    enabled = it.enabled,
                    isInterrupt = it.isInterrupt,
                    bindStation = it.bindStation,
                    bindRole = it.bindRole,
                )
            },
            enabledStations = enabledStations,
            selectedCraftByStation = selectedCraft,
        )
        if (stages.isEmpty()) return 0
        val stationByRule = task.rules.associate { it.id to it.bindStation }
        val stationOrder = stages.flatMap { it.ruleIds }.mapNotNull { stationByRule[it] }
            .filter { it.isNotBlank() }.distinct()
        var totalTaps = 0
        var previousStation = ""
        for (stage in stages) {
            if (!isActive || fatalStopDetail.isNotBlank()) break
            // 每个阶段前重新读取最新 AppSettings，确保刚刚在总览页自动识别出的制造台等级立刻生效！
            val latestSettings = appContext?.let { stationSettings(it) } ?: settings
            val (curSelectedCraft, curFallbackCraft) = resolveEffectiveCraftMaps(latestSettings)
            val stageSteps = resolveStageSteps(task, stage.ruleIds, curSelectedCraft)
            if (stageSteps.isEmpty()) continue
            val stationId = stageSteps.firstOrNull { it.bindStation.isNotBlank() }?.bindStation.orEmpty()
            val stageLabel = latestSettings.dfmStations.find { it.id == stationId }?.name ?: stage.stageName
            RunLog.locate(listOf(_state.value.progress.account, stageLabel).filter { it.isNotBlank() }.joinToString(" · "))
            _state.value = _state.value.copy(
                progress = _state.value.progress.atStage(stageLabel, stationId, stationOrder),
                stepName = "", stepRuleId = "", stepIndex = -1, totalSteps = stageSteps.size,
                detail = "正在进入${stageLabel.ifBlank { task.name }}",
            )
            stageBreakRequested = false
            totalTaps += runStage(
                initialProfile = profile,
                initialTask = task,
                stageName = stage.stageName,
                stageRuleIds = stage.ruleIds,
                selectedCraft = curSelectedCraft,
                fallbackCraft = curFallbackCraft,
                initialSteps = stageSteps,
                requireOverview = previousStation.isNotBlank() && stationId in StationPage.names && stationId != previousStation,
                taskIndex = taskIndex,
                taskCount = taskCount,
                history = history,
                outerRound = outerRound,
            )
            if (stationId in StationPage.names) previousStation = stationId
            if (fatalStopDetail.isNotBlank()) break
        }
        return totalTaps
    }

    /**
     * 按每个制造台当前真实等级（含总览页刚识别出的 Lv.1~3）计算本轮实际要造的首选与备选道具：
     * - 若选中的道具需要更高等级（例如换了小号，制药台实际 Lv.1 但之前选了 Lv.2 战地医疗箱），
     *   自动按真实等级降级选用当前等级最赚钱的第 1 名道具，杜绝硬点「等级不足」卡死或白白跳过！
     */
    private fun resolveEffectiveCraftMaps(
        settings: AppSettings.Snapshot,
    ): Pair<Map<String, String>, Map<String, String>> {
        val profitSnap = com.xiaoti.auto.profit.ProfitRepository.state.value
        val selected = mutableMapOf<String, String>()
        val fallback = mutableMapOf<String, String>()
        for (st in settings.dfmStations) {
            val rawWanted = st.effectiveSelectedItem()
            if (rawWanted.isBlank()) {
                selected[st.id] = ""
                fallback[st.id] = ""
                continue
            }
            val itemInfo = profitSnap.itemsByStation[st.id]
                ?.firstOrNull { it.name.equals(rawWanted, ignoreCase = true) }
            if (itemInfo != null && itemInfo.requiredLevel > st.level) {
                // 仅当用户勾选了「自动造最赚」时，才按当前真实等级自动降级选最赚道具；
                // 若用户是手动锁定的指定道具（未开自动选品），尊重用户意愿绝不擅自改做别的，直接跳过本台！
                if (st.autoProfit) {
                    val rankedForRealLv = profitSnap.rankedForStation(st.id, st.level, st.excludedItems)
                    val downgraded = rankedForRealLv.firstOrNull()?.name.orEmpty()
                    if (downgraded.isNotBlank()) {
                        selected[st.id] = downgraded
                        fallback[st.id] = rankedForRealLv.getOrNull(1)?.name.orEmpty()
                        RunLog.record(
                            RunLog.Kind.TASK,
                            text = "⚡ ${st.name}当前 Lv.${st.level} 无法制造 Lv.${itemInfo.requiredLevel}「$rawWanted」，已按 Lv.${st.level} 自动降级选品为「$downgraded」",
                        )
                    } else {
                        selected[st.id] = ""
                        fallback[st.id] = ""
                    }
                } else {
                    RunLog.record(
                        RunLog.Kind.TASK,
                        text = "⚠️ ${st.name}当前 Lv.${st.level} 无法制造手动指定的 Lv.${itemInfo.requiredLevel}「$rawWanted」（未开启自动选品），已跳过续造",
                    )
                    selected[st.id] = ""
                    fallback[st.id] = ""
                }
            } else {
                selected[st.id] = rawWanted
                fallback[st.id] = st.effectiveFallbackItem()
            }
        }
        return selected to fallback
    }

    /** 按本阶段隔离的 ruleIds 映射规则，并为动态道具槽（craft_slot）注入勾选道具名或对应模板图 */
    private fun resolveStageSteps(
        task: Task,
        stageRuleIds: List<String>,
        selectedCraft: Map<String, String>,
    ): List<ScreenRule> {
        val ruleById = task.rules.associateBy { it.id }
        return stageRuleIds.mapNotNull { id ->
            val r = ruleById[id]?.takeIf { it.enabled && !it.isInterrupt } ?: return@mapNotNull null
            if (r.bindRole == "craft_slot" && r.bindStation.isNotBlank()) {
                val wanted = selectedCraft[r.bindStation].orEmpty().trim()
                if (wanted.isNotBlank()) {
                    applyCraftItemToSlot(r, wanted)
                } else r
            } else r
        }
    }

    private fun applyCraftItemToSlot(r: ScreenRule, wanted: String): ScreenRule {
        val tpl = r.craftItemTemplates.entries
            .firstOrNull { it.key.equals(wanted, ignoreCase = true) }?.value.orEmpty()
        return if (tpl.isNotBlank()) {
            r.copy(name = "${r.displayName}（$wanted）", templateFiles = listOf(tpl), targetText = "")
        } else {
            r.copy(name = "${r.displayName}（$wanted）", templateFiles = emptyList(), targetText = wanted, scrollToFind = true)
        }
    }

    private suspend fun CoroutineScope.runStage(
        initialProfile: AppProfile,
        initialTask: Task,
        stageName: String,
        stageRuleIds: List<String>,
        selectedCraft: Map<String, String>,
        fallbackCraft: Map<String, String>,
        initialSteps: List<ScreenRule>,
        requireOverview: Boolean,
        taskIndex: Int,
        taskCount: Int,
        history: MutableList<String>,
        outerRound: Int = 1,
    ): Int {
        var profile = initialProfile
        var task = initialTask
        var steps = initialSteps
        val gate = StationGate(initialSteps, requireOverview)
        var interruptRules = task.steps.filter { it.isInterrupt }
        val interruptHits = mutableMapOf<String, MutableList<Long>>()
        if (steps.isEmpty()) return 0
        if (stageName.isNotBlank()) {
            RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "📁 进入阶段合集「$stageName」（${steps.size} 步，已隔离匹配范围）")
        }

        // 每次进入阶段一律从第 1 步起跑（依靠智能前瞻自动跳过已过界面），
        // 彻底杜绝「上次中途停止残留旧断点，导致下次冷启动跳过第 1 步死等超时」的隐蔽 Bug！
        var index = 0
        var located = false
        var acted = false
        var attempts = 0
        var completedRepeats = 0
        var failedTaps = 0
        var blankTicks = 0
        var missingTicks = 0
        val popups = StagePopups()
        val window = RecognitionWindow()
        var lastFrameTaps = 0
        var lastScreenText = emptyList<String>()
        var lastStepLabel = ""
        var taps = 0
        val loopCounts = mutableMapOf<String, Int>()
        val doneRules = mutableSetOf<String>().apply {
            for (k in 0 until index) add(steps[k].id)
        }

        Log.i(TAG, "▶ 任务 ${taskIndex + 1}/$taskCount「${task.name}」共 ${steps.size} 步")
        RunLog.record(
            RunLog.Kind.TASK,
            taskId = task.id,
            text = "开始「${task.name}」共 ${steps.size} 步",
        )

        while (isActive && task.precondition.isNotEmpty() && !waitPrecondition(profile, task)) {
            pauseAndAwaitUser(
                task = task,
                step = steps[index],
                index = index,
                total = steps.size,
                reason = PauseReason.TIMEOUT,
                detail = "「${task.name}」前置条件 ${task.precondition.joinToString("+")} 未出现，已暂停等待确认",
                taps = taps,
            )
            while (isActive && pausedFlag) delay(200)
        }

        while (isActive) {
            // 每轮热加载最新规则，允许运行期间改阈值/模板/步骤，同时严格保持本阶段隔离与续造道具注入
            val latestProfile = profileRef
            if (latestProfile.packageName == profile.packageName) {
                profile = latestProfile
                val latestTask = profile.tasks.firstOrNull { it.id == task.id }
                if (latestTask != null) {
                    val oldStepId = steps.getOrNull(index)?.id
                    task = latestTask
                    steps = resolveStageSteps(latestTask, stageRuleIds, selectedCraft)
                    interruptRules = latestTask.steps.filter { it.isInterrupt }
                    if (oldStepId != null) {
                        val remapped = steps.indexOfFirst { it.id == oldStepId }
                        if (remapped >= 0) index = remapped
                    }
                }
            }

            // 消费外部「调试同步进度」请求（例如在规则页三阶段测试成功 → 直接跳到三阶段）
            val jump = pendingJump
            if (gate.confirming == null && jump != null && jump.packageName == profile.packageName && jump.taskId == task.id) {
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

            if (index >= steps.size || stageBreakRequested || fatalStopDetail.isNotBlank()) {
                val endLabel = if (stageName.isNotBlank()) "阶段「$stageName」" else "任务「${task.name}」"
                Log.i(TAG, "✅ $endLabel 执行结束")
                RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "$endLabel 执行结束")
                return taps
            }

            // 消费「跳过当前步」指令（人工确认提醒页已处理，或用户主动跳过卡住的步骤）
            if (gate.confirming != null && skipRequested) {
                skipRequested = false
                resumeRequested = true
            }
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

            // 消费「恢复当前步」指令（重设超时计时与失败计数，并在制造台阶段自动回巢导航）
            if (resumeRequested) {
                window.reset()
                resumeRequested = false
                acted = false
                blankTicks = 0
                attempts = 0
                failedTaps = 0
                missingTicks = 0
                val account = stationAccount.get()
                if (account != null) {
                    val expected = appContext?.let { AccountStore.reload(it).findById(account)?.cnUid }
                    val confirmed = withTimeoutOrNull(15_000L) {
                        var matches = 0
                        var frameId = -1L
                        while (matches < 2 && !expected.isNullOrBlank()) {
                            val frame = VirtualScreenClient.grabNumberedFrame()
                            if (frame != null) {
                                try {
                                    if (frame.first != frameId) {
                                        frameId = frame.first
                                        val uid = com.xiaoti.auto.account.AccountSwitchVision.recognizeCnUid(frame.second)
                                        if (uid != null && uid != expected) return@withTimeoutOrNull false
                                        if (uid == expected) matches++
                                    }
                                } finally { frame.second.recycle() }
                            }
                            delay(250)
                        }
                        matches == 2
                    }
                    if (confirmed != true) {
                        pauseAndAwaitUser(task, steps[index], index, steps.size, PauseReason.TIMEOUT,
                            "无法确认目标账号，请回到显示 UID 的游戏页面再继续", taps)
                        continue
                    }
                }
                val isStationStage = steps.any { it.bindStation.isNotBlank() }
                gate.confirming?.resetSamples()
                if (isStationStage && gate.confirming == null) {
                    val returnedToOverview = withTimeoutOrNull(15_000L) { navigateBackToBlacksiteIfNeeded(task.id) } == true
                    if (returnedToOverview) {
                        // 回到特勤处总览页后重置本台指针，自动重新点击本台领取/进入，无需用户手动翻回！
                        index = 0
                        doneRules.clear()
                        acted = false
                        located = false
                        RunLog.record(
                            RunLog.Kind.TASK,
                            taskId = task.id,
                            text = "🧭 恢复后已自动导航回特勤处总览，将从本台第 1 步重新衔接执行",
                        )
                    }
                }
            }

            if (pausedFlag) {
                delay(280)
                continue
            }

            val confirmation = gate.confirming
            val step = if (confirmation == null) steps[index] else steps[index].copy(
                name = "核对${StationPage.names[confirmation.station]}倒计时", optionalStep = false, stepTimeoutSec = 15,
            )
            if (_state.value.stepName != step.displayName || _state.value.progress.action.isNotEmpty()) {
                _state.value = _state.value.copy(
                    stepName = step.displayName, stepRuleId = step.id, stepIndex = index,
                    progress = _state.value.progress.copy(action = ""),
                )
            }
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

            window.begin("${step.id}:$index:$currentLoopRound", android.os.SystemClock.elapsedRealtime())
            fun remaining() = window.remaining(android.os.SystemClock.elapsedRealtime(), step.stepTimeoutSec, timeoutSec)
            fun timeoutStep() {
                if (!gate.awaitingOverview && step.optionalStep && step.bindRole != "craft_slot" && !step.isProduction()) {
                    advance("可选步骤未出现")
                    return
                }
                val msg = when {
                    confirmation != null -> "未确认${StationPage.names[confirmation.station]}倒计时。请查看特勤处总览，继续时只核对，不重复生产"
                    gate.awaitingOverview -> "未确认特勤处总览，已停止切换制造台"
                    else -> "「${step.displayName}」识别超时（${window.limitSeconds(step.stepTimeoutSec, timeoutSec)} 秒）"
                }
                pauseAndAwaitUser(task, step, index, steps.size, PauseReason.TIMEOUT, msg, taps)
            }
            if (remaining() == 0L) {
                timeoutStep()
                continue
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
            val probeList = buildList {
                add(step)
                if (untilRule != null) add(untilRule)
                addAll(interruptRules)
            }
            val snap = withTimeoutOrNull(remaining()) {
                Analyzer.analyze(jpeg, profile, probeList, rotationIndex = rotationIndex)
            }
            if (snap == null || remaining() == 0L) {
                timeoutStep()
                continue
            }
            if (confirmation == null) window.observeLoading(RunnerPolicy.isGameLoadingText(snap.text))
            if (pausedFlag || !isActive) continue
            if (RunLog.enabled) {
                val screenText = snap.lines.map { it.text }
                if (lastStepLabel.isNotBlank() && taps > lastFrameTaps) {
                    val overlap = RunnerPolicy.ocrLineOverlapRatio(lastScreenText, screenText)
                    val result = if (overlap < 0f) "文字不足，无法比较"
                        else "前后文字重合 ${(overlap * 100).toInt()}%"
                    RunLog.record(RunLog.Kind.ACT, taskId = task.id, text = "「$lastStepLabel」操作后 · $result")
                }
                lastScreenText = screenText
                lastFrameTaps = taps
                lastStepLabel = step.displayName
            }
            ErrorSnapshotStore.observe(jpeg, snap.lines.joinToString(" ") { it.text })

            // 全局拦截步优先检查：命中后处理完直接进入下一帧，不推进主步骤指针
            val warning = snap.hits.firstOrNull { it.rule.id == "rule_intr_observation" }
            if (warning != null || RunnerPolicy.accountBlocked(snap.text)) {
                pauseAndAwaitUser(task, warning?.rule ?: step, index, steps.size, PauseReason.NOTIFY_WAIT,
                    "检测到账号限制，请手动检查游戏提示", taps)
                continue
            }
            val intrDelta = handleGlobalInterrupt(
                profile = profile,
                task = task,
                steps = steps,
                index = index,
                interruptRules = interruptRules,
                interruptHits = interruptHits,
                snap = snap,
                jpeg = jpeg,
                taps = taps,
                showAction = ::showAction,
            )
            if (intrDelta >= 0) {
                taps += intrDelta
                continue
            }

            // 点击生产后只允许确认这一台，不能前瞻跳步、重试生产或触发其他页面的点击。
            if (confirmation != null) {
                val seconds = checkProductionFrame(confirmation, step, steps, jpeg, snap, window)
                if (seconds != null && remaining() > 0 && !pausedFlag && isActive) {
                    saveObservedTime(confirmation.station, seconds)
                    gate.confirming = null
                    advance("已确认${StationPage.names[confirmation.station]}正在制造，剩余 ${seconds} 秒")
                }
                delay(TICK_MS)
                continue
            }

            // 统一处理交易行「价格变动提醒」与通用活动弹窗
            val popupRes = handleStagePopup(
                task = task,
                step = step,
                steps = steps,
                index = index,
                snap = snap,
                jpeg = jpeg,
                popups = popups,
                taps = taps,
                canTap = isActive && !pausedFlag,
                showAction = ::showAction,
            )
            if (popupRes != POPUP_NONE) {
                if (popupRes == POPUP_SKIP_STAGE) {
                    taps++
                    return taps
                }
                if (popupRes != POPUP_PRICE_PAUSED) {
                    if (popupRes >= 0) {
                        for (k in popupRes..index) doneRules.remove(steps[k].id)
                        index = popupRes
                        acted = false
                        attempts = 0
                        failedTaps = 0
                        blankTicks = 0
                        missingTicks = 0
                        window.reset()
                    }
                    taps++
                }
                continue
            }

            if (untilRule != null) {
                val stopHit = snap.hits.firstOrNull { it.rule.id == untilRule.id }
                if (stopHit != null) {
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
                    delay(AFTER_ACT_MS)
                    continue
                }
            }

            when (gate.check(task.id, snap, step, blankTicks, remaining())) {
                GateResult.WAIT -> continue
                GateResult.RESTART -> {
                    index = 0
                    doneRules.clear()
                    acted = false
                    located = false
                    blankTicks = 0
                    missingTicks = 0
                    attempts = 0
                    failedTaps = 0
                    window.reset()
                    continue
                }
                GateResult.PROCEED -> Unit
            }

            val rawHit = snap.hits.firstOrNull { it.rule.id == step.id }
            // 当配置了「滑动查找 + OCR目标词」时：即使页面特征词(如「已解锁」)命中，但当前屏找不到目标词(target==null)，
            // 也视为当前屏未命中，交给下方 scrollToFindHit 在列表区域内上滑查找！
            val hit = if (rawHit != null && step.scrollToFind && step.targetText.isNotBlank() && rawHit.target == null && rawHit.points.isEmpty()) {
                null
            } else {
                rawHit
            }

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
                val isStationStageEarly = steps.any { it.bindStation.isNotBlank() }
                // 已执行过当前步且画面连续 2 帧切走 → 稳妥推进下一步；
                // 但若制造台阶段内画面明显偏离到了大厅/模式选择/干员等非制造页（如中途误退），
                // 绝不当成正常切页推进或直接结束本台，立刻交给自动回巢导航重接！
                if (acted) {
                    val strayedOutside = isStationStageEarly && isStrayedOutsideBlacksite(snap.text)
                    if (strayedOutside && gate.attempts < 2) {
                        gate.attempts++
                        acted = false
                        missingTicks = 0
                        val returned = withTimeoutOrNull(remaining()) { navigateBackToBlacksiteIfNeeded(task.id) } == true
                        if (returned) {
                            index = 0
                            doneRules.clear()
                            located = false
                            blankTicks = 0
                            RunLog.record(
                                RunLog.Kind.TASK,
                                taskId = task.id,
                                text = "🧭 检测到执行中途偏离出特勤处，已自动回巢并重置本台重接（第 ${gate.attempts}/2 次）",
                            )
                            continue
                        }
                    }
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
                val nextSlot = (index..steps.lastIndex).firstOrNull { steps[it].bindRole == "craft_slot" }
                val lookMax = minOf(enclosingLoop?.second?.last ?: steps.lastIndex, nextSlot ?: steps.lastIndex)
                val doLookahead = RunnerPolicy.allowLookaheadDuringStep(
                    kind = repeatKind,
                    repeatCount = step.repeatCount,
                    completedRepeats = completedRepeats,
                    located = located,
                    blankTicks = blankTicks,
                    isNotifyStep = step.act == RuleAct.NOTIFY,
                    hasFollowingSteps = index < lookMax,
                )
                if (doLookahead && step.bindRole != "craft_slot") {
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
                            reportLookahead(task, profile, steps, index, found)
                            for (k in index until found.first) doneRules.add(steps[k].id)
                            index = found.first
                            acted = false
                            attempts = 0
                            failedTaps = 0
                            blankTicks = 0
                            missingTicks = 0
                            located = true
                            continue
                        }
                    }
                    located = true
                }

                // 支持图片模板与文字双模滑动查找：当前屏确认已在列表页（或纯图规则）且未命中目标时，1 帧立刻触发滑动查找
                val onListScreenForScroll = rawHit != null || step.screenText.isEmpty()
                if (window.claimSearch(step.scrollToFind, onListScreenForScroll)) {
                    RunLog.record(RunLog.Kind.SCROLL, ruleId = step.id,
                        text = "第 $blankTicks 帧确认列表，开始查找「${step.targetText}」")
                    val scrollRes = withTimeoutOrNull(remaining()) {
                        try {
                            executeScrollToFindStep(step, profile, task, stageName, fallbackCraft, snap.lines, jpeg)
                        } catch (lost: LostStationPage) {
                            SearchResult.Failed(lost.message.orEmpty())
                        }
                    }
                    when {
                        scrollRes == null -> {
                            timeoutStep()
                            continue
                        }
                        scrollRes is SearchResult.Failed -> {
                            pauseAndAwaitUser(task, step, index, steps.size, PauseReason.TAP_FAILED, scrollRes.reason, taps)
                            continue
                        }
                        scrollRes == SearchResult.SELECTED -> {
                            taps++
                            advance("已核对目标道具")
                            continue
                        }
                        scrollRes == SearchResult.SKIPPED -> continue
                    }
                }

                // 制造台阶段兜底自愈：若连续 6 帧认不到特勤处总览或制造台列表（如误点进干员/仓库/改枪台/市场/商城等任意子页），
                // 自动触发回巢导航退回大厅并重进特勤处，每阶段最多自愈 2 次防死循环
                val isStationStageNow = steps.any { it.bindStation.isNotBlank() }
                if (isStationStageNow && blankTicks == 6 && gate.attempts < 2 && !RunnerPolicy.isGameLoadingText(snap.text)) {
                    gate.attempts++
                    val returned = withTimeoutOrNull(remaining()) {
                        navigateBackToBlacksiteIfNeeded(task.id, leaveDetail = step.bindRole == "craft_slot")
                    } == true
                    if (returned) {
                        index = 0
                        doneRules.clear()
                        acted = false
                        located = false
                        blankTicks = 0
                        missingTicks = 0
                        RunLog.record(
                            RunLog.Kind.TASK,
                            taskId = task.id,
                            text = "🧭 检测到偏离特勤处，已自动回巢导航回总览并重接本台（第 ${gate.attempts}/2 次）",
                        )
                        continue
                    }
                }

                val waitBadge = "已等 ${window.elapsed(android.os.SystemClock.elapsedRealtime()) / 1000}/${window.limitSeconds(step.stepTimeoutSec, timeoutSec)}s"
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

            // 命中后仍沿用当前步骤的时限，直至真正推进。
            blankTicks = 0
            missingTicks = 0
            located = true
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
                        actOn(hit, jpeg)
                        pauseAndAwaitUser(task, step, index, steps.size, PauseReason.NOTIFY_WAIT,
                            step.notifyText.ifBlank { step.displayName }, taps)
                        acted = true
                        delay(TICK_MS)
                        continue
                    }
                    RuleAct.NOTHING -> {
                        actOn(hit, jpeg)
                        advance("只看不做")
                        delay(TICK_MS)
                        continue
                    }
                    RuleAct.TAP, RuleAct.NOTIFY_AND_TAP -> {
                        val ok = actOn(hit, jpeg)
                        attempts++
                        if (ok) {
                            taps++
                            failedTaps = 0
                            acted = true
                            if (step.bindRole == "craft_slot" && step.targetText.isNotBlank()) {
                                val verified = withTimeoutOrNull(remaining()) {
                                    verifyAndEnsureCraftSelected(step, profile, task.id, hit.target)
                                }
                                if (verified == null) {
                                    timeoutStep()
                                    continue
                                }
                                if (!verified) {
                                    pauseAndAwaitUser(task, step, index, steps.size, PauseReason.TAP_FAILED,
                                        "「${step.targetText}」与右侧详情不符，已暂停", taps)
                                    continue
                                }
                            }
                            appContext?.let {
                                ProgressStore.save(it, ProgressStore.Progress(profile.packageName, task.id, step.id))
                            }
                            if (step.isProduction()) {
                                gate.confirming = ProductionCheck(step.bindStation)
                                window.reset()
                                RunLog.record(RunLog.Kind.ACT, ruleId = step.id, text = "已点击生产，等待总览确认，尚未写入计时")
                                continue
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
                            if (maxTries == 1 || step.bindRole == "craft_slot") {
                                advance("已执行点击")
                                delay(AFTER_ACT_MS)
                                continue
                            }
                            if (attempts >= maxTries) {
                                advance("点满 $attempts 次")
                                delay(AFTER_ACT_MS)
                                continue
                            }
                        } else {
                            if (stageBreakRequested) {
                                if (step.bindRole == "craft_slot" || step.bindRole == "no_material") {
                                    VirtualScreenClient.tap(0.05f, 0.08f)
                                    delay(800)
                                }
                                continue
                            }
                            failedTaps++
                            if (failedTaps >= 5) {
                                pauseOnTapFailure(task, step, index, steps.size, failedTaps, taps)
                                delay(300)
                                continue
                            }
                        }
                    }
                    RuleAct.SKIP_STAGE, RuleAct.READ_COUNTDOWN, RuleAct.SWIPE -> {
                        actOn(hit, jpeg)
                        if (step.act == RuleAct.READ_COUNTDOWN && !stageBreakRequested) {
                            appContext?.let { ctx ->
                                val (freshSelected, _) = resolveEffectiveCraftMaps(stationSettings(ctx))
                                val refreshed = resolveStageSteps(task, stageRuleIds, freshSelected)
                                if (refreshed.size == steps.size) {
                                    steps = refreshed
                                }
                            }
                        }
                        advance(step.act.name)
                        delay(TICK_MS)
                        continue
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
                        val ok = actOn(hit, jpeg)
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
                            if (stageBreakRequested) {
                                if (step.bindRole == "craft_slot" || step.bindRole == "no_material") {
                                    VirtualScreenClient.tap(0.05f, 0.08f)
                                    delay(800)
                                }
                                continue
                            }
                            failedTaps++
                            if (failedTaps >= 5) {
                                pauseOnTapFailure(task, step, index, steps.size, failedTaps, taps)
                                delay(300)
                                continue
                            }
                        }
                    }
                    else -> Unit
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
            val deadline = android.os.SystemClock.elapsedRealtime() + ca.timeoutMs.coerceIn(1000, 15000)
            var subDone = false
            while (isActive && android.os.SystemClock.elapsedRealtime() < deadline) {
                if (pausedFlag) {
                    delay(250)
                    continue
                }
                val jpeg = VirtualScreenClient.grabFrameForOcr(90)
                if (jpeg != null) {
                    val snap = withTimeoutOrNull(deadline - android.os.SystemClock.elapsedRealtime()) {
                        Analyzer.analyze(jpeg, profile, listOf(subRule))
                    } ?: break
                    ErrorSnapshotStore.observe(jpeg, snap.lines.joinToString(" ") { it.text })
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
                    text = "串联 $label 超时(${ca.timeoutMs.coerceIn(1000, 15000)}ms)未出现，已原地暂停",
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
        appContext?.let { ctx ->
            armIncident(ctx, detail)
            val image = ErrorSnapshotStore.save(ctx)
            RunLog.record(RunLog.Kind.TASK, taskId = task.id, ruleId = step.id, text = "已暂停 · $detail", imagePath = image)
        }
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

    private fun reportLookahead(task: Task, profile: AppProfile, steps: List<ScreenRule>,
                                previous: Int, found: Pair<Int, RuleScore>) {
        val index = found.first
        val skippedNames = if (found.first > previous) {
            steps.subList(previous, found.first).joinToString("、") { it.displayName }
        } else {
            ""
        }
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
    }

    private enum class GateResult { PROCEED, WAIT, RESTART }

    private class StationGate(steps: List<ScreenRule>, var awaitingOverview: Boolean) {
        val station = steps.firstOrNull { it.bindStation in StationPage.names }?.bindStation
        var attempts = 0
        var waitingFrames = 0
        var confirming: ProductionCheck? = null
    }

    private suspend fun StationGate.check(taskId: String, snap: Analyzer.Snapshot, step: ScreenRule,
                                          blankTicks: Int, remainingMs: Long): GateResult {
        if (station == null || snap.error.isNotBlank()) return GateResult.PROCEED
        val page = StationPage.read(snap.lines)
        val route = page.route(station, awaitingOverview, isBlacksiteOverview(snap.lines))
        if (route == StationPage.Route.CONTINUE) {
            if (step.bindRole == "craft_slot" && blankTicks == 0 && !page.accepts(station)) {
                RunLog.record(RunLog.Kind.MATCH, taskId = taskId, ruleId = step.id,
                    text = "等待${StationPage.names[station]}列表，标题${if (page.station == null) "未确认" else "已确认"}，筛选栏${if (page.hasList) "已确认" else "未确认"}")
            }
            return GateResult.PROCEED
        }
        if (route == StationPage.Route.WAIT_FOR_OVERVIEW) {
            awaitingOverview = true
            if (waitingFrames++ == 0) RunLog.record(RunLog.Kind.TASK, taskId = taskId,
                text = "等待特勤处总览，目标为${StationPage.names[station]}，当前为${StationPage.names[page.station] ?: "未确认"}，禁止跳步")
            if (waitingFrames >= 2 && attempts < 2 && (page.station != null || isStrayedOutsideBlacksite(snap.text))) {
                attempts++
                awaitingOverview = withTimeoutOrNull(remainingMs) {
                    navigateBackToBlacksiteIfNeeded(taskId, leaveDetail = true)
                } != true
            }
            if (awaitingOverview) {
                delay(TICK_MS)
                return GateResult.WAIT
            }
        }
        awaitingOverview = false
        waitingFrames = 0
        RunLog.record(RunLog.Kind.TASK, taskId = taskId, text = "已确认特勤处总览，进入${StationPage.names[station]}")
        return GateResult.RESTART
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
        val gateWindow = RecognitionWindow().apply { begin("gate", android.os.SystemClock.elapsedRealtime()) }
        _state.value = _state.value.copy(
            taskId = task.id,
            taskName = task.name,
            detail = "等前置条件：${words.joinToString(" + ")}",
        )
        RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "等前置条件 ${words.joinToString(" + ")}")
        while (isActive) {
            val jpeg = VirtualScreenClient.grabFrameForOcr(90)
            if (jpeg != null) {
                val snap = withTimeoutOrNull(gateWindow.remaining(android.os.SystemClock.elapsedRealtime(), 0, timeoutSec)) {
                    Analyzer.analyze(jpeg, profile, listOf(gate))
                } ?: return false
                gateWindow.observeLoading(RunnerPolicy.isGameLoadingText(snap.text))
                if (snap.hits.isNotEmpty()) {
                    Log.i(TAG, "前置条件齐了：${words.joinToString(" + ")}")
                    RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "前置条件齐了")
                    return true
                }
                _state.value = _state.value.copy(
                    detail = "等前置条件：${words.joinToString(" + ")}（${snap.top?.hitWords ?: 0}/${words.size}）",
                )
            }
            if (gateWindow.remaining(android.os.SystemClock.elapsedRealtime(), 0, timeoutSec) == 0L) {
                return false
            }
            delay(TICK_MS)
        }
        return false
    }

    private suspend fun actOn(hit: RuleScore, currentJpeg: ByteArray? = null): Boolean {
        val rule = hit.rule
        // 兼容旧版演练开关，领取操作不在拦截范围内。
        val isDryRun = appContext?.let { AppSettings.load(it).dryRunMode } == true
        if (isDryRun) {
            val isSpendOrProduce = rule.id.startsWith("rule_buy_") ||
                rule.id.startsWith("rule_produce_") ||
                rule.displayName.contains("补齐") ||
                rule.displayName.contains("购买") ||
                rule.displayName.contains("生产") ||
                rule.targetText.contains("补齐") ||
                rule.targetText.contains("购买") ||
                rule.targetText.contains("生产")
            if (isSpendOrProduce) {
                val msg = "旧版演练已拦截「${rule.displayName}」，返回总览"
                Log.i(TAG, msg)
                RunLog.record(RunLog.Kind.TASK, ruleId = rule.id, score = hit.score, text = msg)
                if (rule.bindStation.isNotBlank()) {
                    VirtualScreenClient.tap(0.05f, 0.08f)
                    delay(800)
                    stageBreakRequested = true
                }
                return false
            }
        }
        // 自动检查手动选中的道具是否超过该制造台当前实际等级（防呆跳过，避免无效滑动）
        if (rule.bindRole == "craft_slot" && rule.bindStation.isNotBlank() && rule.targetText.isNotBlank()) {
            val ctx = appContext
            if (ctx != null) {
                val stCfg = stationSettings(ctx).dfmStations.firstOrNull { it.id == rule.bindStation }
                val itemInfo = com.xiaoti.auto.profit.ProfitRepository.state.value.itemsByStation[rule.bindStation]
                    ?.firstOrNull { it.name.equals(rule.targetText, ignoreCase = true) }
                if (stCfg != null && itemInfo != null && itemInfo.requiredLevel > stCfg.level) {
                    craftFailures += rule.targetText
                    val msg = "${stCfg.name}当前 Lv.${stCfg.level}，无法制造 Lv.${itemInfo.requiredLevel} 的「${itemInfo.name}」，已自动跳过本台"
                    RunLog.record(RunLog.Kind.TASK, ruleId = rule.id, text = "⚠️ $msg")
                    AlertNotifier.notify(ctx, "lv_low_${stCfg.id}", "制造台等级不足已跳过", msg, 5_000)
                    stageBreakRequested = true
                    return false
                }
            }
        }
        // 缺材料开关联动：未开启自动购买时单台柔性跳过并通知，继续巡检剩余制造台
        if (rule.bindRole == "no_material") {
            val autoBuy = appContext?.let { AppSettings.load(it).autoBuyMaterials } ?: false
            if (!autoBuy) {
                craftFailures += "${rule.bindStation}（材料不足）"
                val msg = rule.notifyText.ifBlank { "检测到缺材料且未开启自动购买，已跳过当前制造台" }
                appContext?.let { AlertNotifier.notify(it, "no_mat_${rule.bindStation}", "缺材料已跳过本台", msg, 5_000) }
                RunLog.record(RunLog.Kind.TASK, ruleId = rule.id, score = hit.score, text = "↷ $msg")
                stageBreakRequested = true
                return false
            }
        }
        return when (rule.act) {
        RuleAct.SKIP_STAGE -> {
            RunLog.record(RunLog.Kind.ACT, ruleId = rule.id, score = hit.score, text = "⏭️ 命中「${rule.displayName}」，跳出当前合集")
            stageBreakRequested = true
            true
        }
        RuleAct.READ_COUNTDOWN -> {
            var sec = -1L
            var countdownRaw = ""
            if (currentJpeg != null) {
                val full = BitmapFactory.decodeByteArray(currentJpeg, 0, currentJpeg.size)
                if (full != null) {
                    // 首次在特勤处总览页读倒计时时，顺手自动 OCR 识别 4 个制造台 Lv.1~3 等级并同步过滤
                    if (rule.bindRole == "craft_busy" && !levelsSyncedThisRun) {
                        levelsSyncedThisRun = true
                        appContext?.let { syncStationLevelsFromOverview(it, full) }
                    }
                    val joined = try { readClockText(full, rule) } finally { full.recycle() }
                    countdownRaw = joined
                    sec = RunnerPolicy.parseCountdownSeconds(joined)
                    if (sec <= 0L) {
                        RunLog.record(RunLog.Kind.OCR, ruleId = rule.id, text = "⏱️ 倒计时区域 OCR 原文：「$joined」（无进行中倒计时）")
                    }
                }
            }
            if (sec > 0L) {
                saveObservedTime(rule.bindStation, sec)
                RunLog.record(RunLog.Kind.ACT, ruleId = rule.id, score = hit.score, text = "⏱️ 识别到剩余时间：${sec / 3600}h${(sec % 3600) / 60}m（${sec}秒）[原文:$countdownRaw]")
                if (rule.bindRole == "craft_busy") {
                    if (rule.fixedNx >= 0f && rule.fixedNy >= 0f) {
                        VirtualScreenClient.tap(rule.fixedNx, rule.fixedNy)
                        delay(800)
                    }
                    RunLog.record(RunLog.Kind.TASK, ruleId = rule.id, text = "⏭️ 检测到该台正在制造中，已记下倒计时并跳过本台")
                    stageBreakRequested = true
                }
            } else {
                appContext?.let { ctx ->
                    if (rule.bindStation.isNotBlank() && rule.bindRole == "craft_busy") {
                        updateStationFinishAt(ctx, rule.bindStation, 0L)
                    }
                }
                RunLog.record(RunLog.Kind.ACT, ruleId = rule.id, score = hit.score, text = "⏱️ 该台当前无制造倒计时，继续后续领取/制造步骤")
            }
            true
        }
        RuleAct.SWIPE -> {
            performDirectedSwipe(rule)
            RunLog.record(RunLog.Kind.ACT, ruleId = rule.id, score = hit.score, text = "👉 执行滑动：${rule.scrollDir.label} · ${rule.scrollStrength.label}")
            true
        }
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
    }

    private fun updateStationFinishAt(ctx: Context, stationId: String, finishAtMs: Long) {
        val cfg = stationSettings(ctx)
        val updated = cfg.dfmStations.map { st ->
            if (st.id == stationId) st.copy(finishAtMs = finishAtMs) else st
        }
        if (updated != cfg.dfmStations) {
            saveStationSettings(ctx, cfg.copy(dfmStations = updated))
        }
    }

    private fun ScreenRule.isProduction() =
        bindStation in StationPage.names && id == "rule_produce_$bindStation"

    private fun saveObservedTime(station: String, seconds: Long) {
        val finishAt = System.currentTimeMillis() + seconds * 1000L
        if (station.isBlank() || stationAccount.get() == null) observedFinishTimes.add(finishAt)
        if (station.isNotBlank()) appContext?.let { updateStationFinishAt(it, station, finishAt) }
    }

    private suspend fun readClockText(full: android.graphics.Bitmap, rule: ScreenRule): String {
        val roi = RunnerPolicy.computeRoiRect(
            full.width, full.height, rule.useSearchRegion,
            rule.roiLeft, rule.roiTop, rule.roiRight, rule.roiBottom,
        )
        val crop = if (roi.applied) {
            android.graphics.Bitmap.createBitmap(full, roi.left, roi.top, roi.width, roi.height)
        } else full
        // 总览页倒计时小字像素较低，裁出小图后放大 2.5 倍再送 ML Kit OCR，识别率显著提升
        val ocrInput = if (crop.width in 1..600 || crop.height in 1..200) {
            android.graphics.Bitmap.createScaledBitmap(
                crop,
                (crop.width * 2.5f).toInt().coerceAtLeast(1),
                (crop.height * 2.5f).toInt().coerceAtLeast(1),
                true,
            )
        } else crop
        return try {
            OcrEngine.recognize(ocrInput).lines.joinToString(" ") { it.text }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        } finally {
            if (ocrInput !== crop) ocrInput.recycle()
            if (crop !== full) crop.recycle()
        }
    }

    private suspend fun checkProductionFrame(
        check: ProductionCheck, step: ScreenRule, steps: List<ScreenRule>, jpeg: ByteArray,
        snap: Analyzer.Snapshot, window: RecognitionWindow,
    ): Long? {
        if (snap.error.isNotBlank() || pausedFlag) return null
        val station = check.station
        val now = android.os.SystemClock.elapsedRealtime()
        val overview = isBlacksiteOverview(snap.lines)
        if (!overview) {
            val back = step.chain.singleOrNull { it.id == "ch_back_$station" } ?: return null
            if (window.elapsed(now) < back.waitMs || back.fixedNx < 0f || back.fixedNy < 0f) return null
            val page = StationPage.read(snap.lines)
            val craftingVisible = RunnerPolicy.extractAlreadyCraftingSeconds(snap.text) > 0L
            val visibleStation = page.station ?: if (craftingVisible) station else null
            if ((page.hasList || craftingVisible) && check.takeBackAction(visibleStation, overview)) {
                val sent = VirtualScreenClient.tap(back.fixedNx, back.fixedNy)
                RunLog.record(RunLog.Kind.ACT, ruleId = step.id, text = "生产后返回总览，已发送=$sent")
            }
            return null
        }
        val clock = steps.singleOrNull { it.act == RuleAct.READ_COUNTDOWN && it.bindStation == station && it.hasValidRoi }
            ?: return null
        val text = withTimeoutOrNull(window.remaining(now, step.stepTimeoutSec, timeoutSec)) {
            val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@withTimeoutOrNull ""
            try { readClockText(full, clock) } finally { full.recycle() }
        } ?: return null
        val seconds = check.observe(clock.bindStation, text, now)
        RunLog.record(RunLog.Kind.OCR, ruleId = clock.id,
            text = "${StationPage.names[station]}开工核对「${text.take(32)}」${if (seconds == null) "等待倒计时变化" else "已确认"}")
        return seconds
    }

    /**
     * 在特勤处总览页顺手 OCR 识别 4 个制造台的实际等级（Lv.1 / Lv.2 / Lv.3），
     * 自动同步更新首页配置并按真实等级重新过滤利润推荐，杜绝等级不足选错配方。
     */
    private suspend fun syncStationLevelsFromOverview(ctx: Context, full: android.graphics.Bitmap) {
        val boxes = listOf(
            Triple("tech", "技术中心", floatArrayOf(0.14f, 0.20f, 0.25f, 0.27f)),
            Triple("workbench", "工作台", floatArrayOf(0.30f, 0.20f, 0.41f, 0.27f)),
            Triple("pharmacy", "制药台", floatArrayOf(0.14f, 0.58f, 0.25f, 0.65f)),
            Triple("armor", "防具台", floatArrayOf(0.30f, 0.58f, 0.41f, 0.65f)),
        )
        val detected = mutableMapOf<String, Int>()
        for ((id, _, box) in boxes) {
            val roi = RunnerPolicy.computeRoiRect(full.width, full.height, true, box[0], box[1], box[2], box[3])
            if (!roi.applied) continue
            val crop = runCatching {
                android.graphics.Bitmap.createBitmap(full, roi.left, roi.top, roi.width, roi.height)
            }.getOrNull() ?: continue
            val scaled = android.graphics.Bitmap.createScaledBitmap(
                crop,
                (crop.width * 2.5f).toInt().coerceAtLeast(1),
                (crop.height * 2.5f).toInt().coerceAtLeast(1),
                true,
            )
            val txt = runCatching {
                com.xiaoti.auto.ocr.OcrEngine.recognize(scaled).lines.joinToString(" ") { it.text }
            }.getOrDefault("")
            scaled.recycle()
            crop.recycle()
            val lv = RunnerPolicy.parseStationLevel(txt)
            if (lv in 1..3) detected[id] = lv
        }
        // 兜底：若小框裁剪未覆盖到某制造台，直接从整屏 OCR 文本按「台名正下方最近 Lv.X」补齐
        if (detected.size < boxes.size) {
            val fullLines = runCatching { com.xiaoti.auto.ocr.OcrEngine.recognize(full).lines }.getOrDefault(emptyList())
            val lvLines = fullLines.mapNotNull { line ->
                val lv = RunnerPolicy.parseStationLevel(line.text)
                if (lv in 1..3) line to lv else null
            }
            for ((id, label, _) in boxes) {
                if (id in detected) continue
                val titleLine = com.xiaoti.auto.rules.Similarity.find(label, fullLines, 0.65f)?.first ?: continue
                val nearestLv = lvLines
                    .filter { (lvLine, _) ->
                        abs(lvLine.nx - titleLine.nx) <= 0.12f &&
                            (lvLine.ny - titleLine.ny) in -0.02f..0.12f
                    }
                    .minByOrNull { (lvLine, _) ->
                        abs(lvLine.nx - titleLine.nx) + abs(lvLine.ny - titleLine.ny)
                    }
                if (nearestLv != null) detected[id] = nearestLv.second
            }
        }
        if (detected.isEmpty()) return
        val cfg = stationSettings(ctx)
        val snap = com.xiaoti.auto.profit.ProfitRepository.state.value
        var changed = false
        val updatedStations = cfg.dfmStations.map { st ->
            val lv = detected[st.id] ?: st.level
            if (lv != st.level) changed = true
            val topNames = snap.rankedForStation(st.id, lv, st.excludedItems).take(8).map { it.name }
            st.copy(level = lv, recommendedItems = topNames)
        }
        if (changed) {
            saveStationSettings(ctx, cfg.copy(dfmStations = updatedStations))
        }
        val summary = boxes.mapNotNull { (id, label, _) -> detected[id]?.let { "$label Lv.$it" } }.joinToString(" · ")
        if (summary.isNotBlank()) {
            Log.i(TAG, "🔍 自动识别制造台等级：$summary")
            RunLog.record(RunLog.Kind.TASK, text = "🔍 自动识别制造台等级：$summary")
        }
    }

    private suspend fun performDirectedSwipe(rule: ScreenRule, reverse: Boolean = false) {
        val cx = if (rule.hasValidRoi) (rule.roiLeft + rule.roiRight) * 0.5f else 0.5f
        val cy = if (rule.hasValidRoi) (rule.roiTop + rule.roiBottom) * 0.5f else 0.5f
        val halfSpan = rule.scrollStrength.spanRatio * 0.5f
        val dir = if (!reverse) rule.scrollDir else when (rule.scrollDir) {
            ScrollDir.UP -> ScrollDir.DOWN
            ScrollDir.DOWN -> ScrollDir.UP
            ScrollDir.LEFT -> ScrollDir.RIGHT
            ScrollDir.RIGHT -> ScrollDir.LEFT
        }
        val (x1, y1, x2, y2) = when (dir) {
            ScrollDir.UP -> listOf(cx, (cy + halfSpan).coerceIn(0.1f, 0.9f), cx, (cy - halfSpan).coerceIn(0.1f, 0.9f))
            ScrollDir.DOWN -> listOf(cx, (cy - halfSpan).coerceIn(0.1f, 0.9f), cx, (cy + halfSpan).coerceIn(0.1f, 0.9f))
            ScrollDir.LEFT -> listOf((cx + halfSpan).coerceIn(0.1f, 0.9f), cy, (cx - halfSpan).coerceIn(0.1f, 0.9f), cy)
            ScrollDir.RIGHT -> listOf((cx - halfSpan).coerceIn(0.1f, 0.9f), cy, (cx + halfSpan).coerceIn(0.1f, 0.9f), cy)
        }
        VirtualScreenClient.swipe(x1, y1, x2, y2, rule.scrollStrength.durationMs)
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
            val ok = humanizedTap(nx, ny)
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
        val (nx, ny) = when {
            rule.useSafeTapBox && hit.hitBoxRight > hit.hitBoxLeft && hit.hitBoxBottom > hit.hitBoxTop ->
                RunnerPolicy.computeSafeBoxTap(
                    boxLeft = hit.hitBoxLeft,
                    boxTop = hit.hitBoxTop,
                    boxRight = hit.hitBoxRight,
                    boxBottom = hit.hitBoxBottom,
                    safeLeft = rule.safeTapLeft,
                    safeTop = rule.safeTapTop,
                    safeRight = rule.safeTapRight,
                    safeBottom = rule.safeTapBottom,
                    randX = Random.nextFloat(),
                    randY = Random.nextFloat(),
                )
            target != null -> target.nx to target.ny
            else -> {
                _state.value = _state.value.copy(
                    detail = "到了「${rule.displayName}」，但画面里找不到要点的「${rule.targetText}」",
                )
                RunLog.record(RunLog.Kind.ACT, ruleId = rule.id, score = hit.score, text = "找不到要点的「${rule.targetText}」")
                return false
            }
        }
        val ok = humanizedTap(nx, ny)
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

    /** 拟人化点击：按设置中的防风控强度，加入框内随机小偏移，避免每次死戳绝对中心 */
    private suspend fun humanizedTap(nx: Float, ny: Float): Boolean {
        val level = appContext?.let { AppSettings.load(it).humanizeLevel } ?: AppSettings.HumanizeLevel.STANDARD
        val radius = when (level) {
            AppSettings.HumanizeLevel.OFF -> 0f
            AppSettings.HumanizeLevel.STANDARD -> 0.008f
            AppSettings.HumanizeLevel.STRONG -> 0.015f
        }
        val (tx, ty) = RunnerPolicy.humanizeOffset(
            nx = nx,
            ny = ny,
            radiusNorm = radius,
            randX = Random.nextFloat() * 2f - 1f,
            randY = Random.nextFloat() * 2f - 1f,
        )
        if (level != AppSettings.HumanizeLevel.OFF) {
            val jitterMs = if (level == AppSettings.HumanizeLevel.STRONG) Random.nextLong(120, 320) else Random.nextLong(40, 140)
            delay(jitterMs)
        }
        return VirtualScreenClient.tap(tx, ty)
    }

    /**
     * 增强版滚动查找（支持位置记忆 + 前后帧到底检测 + 每屏 SCROLL 详细日志）：
     * 1. 若有上次命中的页码缓存，先直奔该屏校验，命中直接省去从头翻找；
     * 2. 若缓存失效，自动下滑回顶后从第 1 屏逐屏扫描；
     * 3. 前后两屏画面变化 <= 2.5% 判定已滑到底，立即停止避免无效空滑；
     * 4. 每屏均记入 RunLog.Kind.SCROLL（页码、最像文字分数、画面变化%），便于日志排查。
     */
    private val CRAFT_LIST_CROP = floatArrayOf(0.0f, 0.0f, 0.42f, 0.98f)
    // 左边界放宽至 0.145/0.14，避免把「全部类型 / 瞄具 / 头盔」首字切掉；下拉菜单高度最多扫描到 0.62
    private val DROPDOWN_HEADER_CROP = floatArrayOf(0.145f, 0.08f, 0.34f, 0.175f)
    private val DROPDOWN_MENU_CROP = floatArrayOf(0.14f, 0.15f, 0.34f, 0.62f)

    /** 辅助：对整帧按归一化区域裁剪并运行局部 OCR（坐标自动还原为整屏 0..1） */
    private suspend fun ocrCroppedRegion(frame: ByteArray, cropNorm: FloatArray): List<com.xiaoti.auto.ocr.OcrEngine.Line> {
        return runCatching {
            val bmp = BitmapFactory.decodeByteArray(frame, 0, frame.size) ?: return@runCatching emptyList()
            try {
                val cL = (cropNorm[0] * bmp.width).toInt().coerceIn(0, bmp.width - 1)
                val cT = (cropNorm[1] * bmp.height).toInt().coerceIn(0, bmp.height - 1)
                val cR = (cropNorm[2] * bmp.width).toInt().coerceIn(cL + 1, bmp.width)
                val cB = (cropNorm[3] * bmp.height).toInt().coerceIn(cT + 1, bmp.height)
                val sub = android.graphics.Bitmap.createBitmap(bmp, cL, cT, cR - cL, cB - cT)
                try {
                    com.xiaoti.auto.ocr.OcrEngine.recognize(sub).lines.map { ln ->
                        val fullRect = android.graphics.Rect(
                            ln.rect.left + cL,
                            ln.rect.top + cT,
                            ln.rect.right + cL,
                            ln.rect.bottom + cT,
                        )
                        ln.copy(
                            rect = fullRect,
                            nx = (fullRect.exactCenterX() / bmp.width).coerceIn(0f, 1f),
                            ny = (fullRect.exactCenterY() / bmp.height).coerceIn(0f, 1f),
                        )
                    }
                } finally {
                    if (!sub.isRecycled) sub.recycle()
                }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }.getOrDefault(emptyList())
    }

    /** 在顶部筛选栏 OCR 结果中精准定位「全部类型/当前分类」下拉框按钮（避开左侧的价格/品质） */
    private fun findDropdownHeaderButton(
        headerLines: List<com.xiaoti.auto.ocr.OcrEngine.Line>,
    ): Pair<Float, Float> {
        val headerBtn = headerLines.firstOrNull { line ->
            val t = line.text.replace(" ", "")
            t.isNotBlank() && !t.contains("价格") && !t.contains("品质") && line.nx >= 0.165f
        } ?: headerLines.maxByOrNull { it.nx }
        val btnX = (headerBtn?.nx ?: 0.225f).coerceIn(0.185f, 0.285f)
        val btnY = (headerBtn?.ny ?: 0.125f).coerceIn(0.10f, 0.155f)
        return btnX to btnY
    }

    /**
     * 在制造台列表页尝试通过顶部「全部类型」下拉框快速筛选目标分类（如技术中心→瞄具、防具台→头盔）。
     * 命中返回目标分类名；未配置或下拉未命中则返回 null（自动回退「全部类型」极速兜底）。
     */
    private suspend fun tryFilterCraftCategory(
        stationId: String,
        itemName: String,
        taskId: String,
        ruleId: String,
        resetScrollFirst: Boolean = false,
    ): String? {
        val label = com.xiaoti.auto.profit.ProfitRepository.resolveDropdownCategoryLabel(stationId, itemName)
            ?: return null
        val frame0 = VirtualScreenClient.grabFrameForOcr(85) ?: return null
        val headerLines = ocrCroppedRegion(frame0, DROPDOWN_HEADER_CROP)
        val alreadySelected = headerLines.any {
            RunnerPolicy.matchesCategoryLabel(label, it.text) ||
                com.xiaoti.auto.rules.Similarity.best(label, it.text) >= 0.80f
        }
        if (alreadySelected) {
            RunLog.record(RunLog.Kind.SCROLL, taskId = taskId, ruleId = ruleId, text = "🏷️ 当前已在分类「$label」中，直接查找")
            return label
        }
        val (btnX, btnY) = findDropdownHeaderButton(headerLines)
        VirtualScreenClient.tap(btnX, btnY)
        delay(320)

        if (resetScrollFirst) {
            repeat(3) {
                val upSwipe = RunnerPolicy.computeDropdownSwipe(emptyList(), emptyList(), btnX, scrollDown = false)
                VirtualScreenClient.swipe(upSwipe[0], upSwipe[1], upSwipe[0], upSwipe[2], 220)
                delay(160)
            }
        }

        val seenMenuTexts = LinkedHashSet<String>()
        var prevSignature = ""
        var sameFrameStreak = 0

        for (scrollTry in 0..8) {
            val menuFrame = VirtualScreenClient.grabFrameForOcr(85) ?: break
            val menuLines = ocrCroppedRegion(menuFrame, DROPDOWN_MENU_CROP)
                .filter { it.ny >= 0.165f && it.nx <= 0.32f && it.text.isNotBlank() }
            menuLines.forEach { seenMenuTexts.add(it.text.trim()) }

            val matchedLine = menuLines.firstOrNull {
                RunnerPolicy.matchesCategoryLabel(label, it.text)
            } ?: com.xiaoti.auto.rules.Similarity.find(label, menuLines, 0.78f)?.first
            if (matchedLine != null) {
                val tapX = matchedLine.nx.coerceIn(0.175f, 0.275f)
                VirtualScreenClient.tap(tapX, matchedLine.ny)
                RunLog.record(
                    RunLog.Kind.SCROLL,
                    taskId = taskId,
                    ruleId = ruleId,
                    text = "🏷️ 已筛选分类「$label」（识别：${matchedLine.text}），大幅缩减列表范围",
                )
                delay(340)
                return label
            }

            val signature = menuLines.filter { it.ny <= 0.46f }.joinToString("|") { it.text.trim() }
            if (signature.isNotBlank() && signature == prevSignature) {
                sameFrameStreak++
                if (sameFrameStreak >= 2) break
            } else {
                prevSignature = signature
                sameFrameStreak = 0
            }

            if (scrollTry < 8) {
                val swipe = RunnerPolicy.computeDropdownSwipe(
                    menuYs = menuLines.map { it.ny },
                    menuXs = menuLines.filter { it.ny <= 0.46f }.map { it.nx },
                    fallbackX = btnX,
                    scrollDown = true,
                )
                VirtualScreenClient.swipe(swipe[0], swipe[1], swipe[0], swipe[2], 280)
                delay(260)
            }
        }

        RunLog.record(
            RunLog.Kind.SCROLL,
            taskId = taskId,
            ruleId = ruleId,
            text = "🏷️ 下拉筛选「$label」未命中（可见项：${seenMenuTexts.take(12).joinToString("/")}），改用全部类型查找",
        )
        // 未找到对应分类，收起下拉菜单并回退全部类型兜底
        VirtualScreenClient.tap(btnX, btnY)
        delay(220)
        return null
    }

    /** 尝试把制造台顶部筛选下拉框复位回「全部类型」（备选道具无法按分类命中时兜底） */
    private suspend fun resetCraftCategoryToAll(taskId: String, ruleId: String) {
        val frame0 = VirtualScreenClient.grabFrameForOcr(85) ?: return
        val headerLines = ocrCroppedRegion(frame0, DROPDOWN_HEADER_CROP)
        if (headerLines.any { it.text.contains("全部") }) return
        val (btnX, btnY) = findDropdownHeaderButton(headerLines)
        VirtualScreenClient.tap(btnX, btnY)
        delay(280)
        repeat(4) {
            val swipe = RunnerPolicy.computeDropdownSwipe(emptyList(), emptyList(), btnX, scrollDown = false)
            VirtualScreenClient.swipe(swipe[0], swipe[1], swipe[0], swipe[2], 220)
            delay(160)
        }
        val menuFrame = VirtualScreenClient.grabFrameForOcr(85) ?: return
        val menuLines = ocrCroppedRegion(menuFrame, DROPDOWN_MENU_CROP).filter { it.ny >= 0.165f && it.nx <= 0.32f }
        val allBtn = menuLines.firstOrNull { it.text.contains("全部") }
        if (allBtn != null) {
            VirtualScreenClient.tap(allBtn.nx.coerceIn(0.175f, 0.275f), allBtn.ny)
            RunLog.record(RunLog.Kind.SCROLL, taskId = taskId, ruleId = ruleId, text = "🏷️ 已复位筛选为「全部类型」进行兜底查找")
            delay(300)
        } else {
            VirtualScreenClient.tap(btnX, btnY)
            delay(200)
        }
    }

    private class LostStationPage(message: String) : Exception(message)

    // 页面丢失不等于道具不存在。必须中断整次搜索，不能再点筛选或尝试备选。
    private fun checkSearchPage(rule: ScreenRule, lines: List<com.xiaoti.auto.ocr.OcrEngine.Line>, appliedCategory: String?) {
        val expected = StationPage.names[rule.bindStation] ?: return
        if (rule.bindRole != "craft_slot") return
        val page = StationPage.read(lines, appliedCategory)
        if (!page.accepts(rule.bindStation)) {
            throw LostStationPage("翻页时未确认${expected}列表，当前标题为${StationPage.names[page.station] ?: "未知"}，已停止查找")
        }
    }

    private suspend fun checkSwipePage(rule: ScreenRule, appliedCategory: String? = null) {
        if (rule.bindRole != "craft_slot" || rule.bindStation !in StationPage.names) return
        val frame = VirtualScreenClient.grabFrameForOcr(85)
        checkSearchPage(rule, if (frame == null) emptyList() else ocrCroppedRegion(frame, CRAFT_LIST_CROP), appliedCategory)
    }

    /** 快速反向大滑回列表顶部（未启用分类筛选时，顺延备选道具前复位） */
    private suspend fun scrollCraftListBackToTop(rule: ScreenRule) {
        val fastTopRule = rule.copy(scrollStrength = com.xiaoti.auto.rules.ScrollStrength.STRONG)
        repeat(5) {
            checkSwipePage(rule)
            performDirectedSwipe(fastTopRule, reverse = true)
            delay(180)
        }
        delay(220)
    }

    /** 对当前第 0 屏（左侧列表裁剪区）做一次即时 OCR 命中检测，常用于分类筛选后 0 滑动秒中 */
    private suspend fun probeCraftCurrentScreen(
        searchRule: ScreenRule,
        profile: AppProfile,
        appliedCategory: String?,
    ): RuleScore? {
        val frame = VirtualScreenClient.grabFrameForOcr(90) ?: throw LostStationPage("未获取到制造列表画面，已停止查找")
        val snap = Analyzer.analyze(frame, profile, listOf(searchRule), ocrCropNorm = CRAFT_LIST_CROP)
        ErrorSnapshotStore.observe(frame, snap.lines.joinToString(" ") { it.text })
        checkSearchPage(searchRule, snap.lines, appliedCategory)
        return snap.hits.firstOrNull {
            it.rule.id == searchRule.id && (searchRule.targetText.isBlank() || it.target != null || it.points.isNotEmpty())
        }
    }

    private sealed interface SearchResult {
        data object SELECTED : SearchResult
        data object SKIPPED : SearchResult
        data object WAIT : SearchResult
        data class Failed(val reason: String) : SearchResult
    }

    private suspend fun executeScrollToFindStep(
        step: ScreenRule,
        profile: AppProfile,
        task: Task,
        stageName: String,
        fallbackCraft: Map<String, String>,
        snapLines: List<com.xiaoti.auto.ocr.OcrEngine.Line>,
        jpeg: ByteArray,
    ): SearchResult {
        val isCraftSlot = step.bindRole == "craft_slot" && step.bindStation.isNotBlank() && step.targetText.isNotBlank()
        var appliedCategory: String? = null
        var foundHit: RuleScore? = null

        if (isCraftSlot) {
            appliedCategory = tryFilterCraftCategory(step.bindStation, step.targetText, task.id, step.id)
            // 筛选分类后，页面顶部不再显示「全部类型」，改用目标道具名作为 screenText 配合左侧列表局部 OCR 精准命中
            val searchRule = step.copy(screenText = listOf(step.targetText))
            if (appliedCategory != null) {
                foundHit = probeCraftCurrentScreen(searchRule, profile, appliedCategory)
                if (foundHit != null) {
                    RunLog.record(
                        RunLog.Kind.SCROLL,
                        taskId = task.id,
                        ruleId = step.id,
                        score = foundHit.score,
                        text = "⚡ 分类「$appliedCategory」首屏秒中「${step.targetText}」（0 次滑动）",
                    )
                }
            }
            if (foundHit == null) {
                foundHit = scrollToFindHit(
                    rule = searchRule,
                    profile = profile,
                    initialOcrLines = if (appliedCategory != null) emptyList() else snapLines,
                    appliedCategory = appliedCategory,
                    useCraftListCrop = true,
                )
            }
        } else {
            foundHit = scrollToFindHit(step, profile, snapLines)
        }

        if (foundHit == null && step.bindRole == "craft_slot" && step.bindStation.isNotBlank()) {
            val backupItem = fallbackCraft[step.bindStation].orEmpty().trim()
            if (backupItem.isNotBlank() && !backupItem.equals(step.targetText, ignoreCase = true)) {
                RunLog.record(
                    RunLog.Kind.SCROLL,
                    taskId = task.id,
                    ruleId = step.id,
                    text = "↷ 未找到首选道具「${step.targetText}」，自动顺延尝试备选「$backupItem」",
                )
                val backupRule = applyCraftItemToSlot(step, backupItem)
                val backupCategory = tryFilterCraftCategory(
                    stationId = step.bindStation,
                    itemName = backupItem,
                    taskId = task.id,
                    ruleId = step.id,
                    resetScrollFirst = appliedCategory != null,
                )
                if (backupCategory == null) {
                    if (appliedCategory != null) {
                        resetCraftCategoryToAll(task.id, step.id)
                    } else {
                        scrollCraftListBackToTop(backupRule)
                    }
                }
                val backupSearchRule = if (backupRule.targetText.isNotBlank()) backupRule.copy(screenText = listOf(backupRule.targetText)) else backupRule
                appliedCategory = backupCategory
                foundHit = probeCraftCurrentScreen(backupSearchRule, profile, appliedCategory)
                    ?: scrollToFindHit(
                        rule = backupSearchRule,
                        profile = profile,
                        appliedCategory = backupCategory,
                        useCraftListCrop = true,
                    )
            }
        }
        val selectedRule = foundHit?.rule ?: step
        if (foundHit != null) {
            val tappedOk = actOn(foundHit, jpeg)
            if (stageBreakRequested) return SearchResult.SKIPPED
            if (!tappedOk) return SearchResult.Failed("点击「${selectedRule.displayName}」未成功")
            if (isCraftSlot && !verifyAndEnsureCraftSelected(selectedRule, profile, task.id, foundHit.target, appliedCategory)) {
                return SearchResult.Failed("「${selectedRule.targetText}」与右侧详情不符，已暂停")
            }
            delay(500)
            return SearchResult.SELECTED
        }
        if (isCraftSlot) {
            return SearchResult.Failed("「${stageName.ifBlank { step.bindStation }}」列表中未找到「${step.targetText}」")
        }
        return SearchResult.WAIT
    }

    /** 判断当前画面是否明显偏离到了特勤处之外（大厅/模式选择/特战干员等），用于阻止 acted 误判正常切页 */
    private fun isStrayedOutsideBlacksite(fullText: String): Boolean {
        if (fullText.isBlank()) return false
        val inBlacksiteOrCraft = fullText.contains("升级制造") ||
            fullText.contains("全部类型") ||
            fullText.contains("一键补齐") ||
            fullText.contains("获得奖励") ||
            fullText.contains("点击空白跳过")
        if (inBlacksiteOrCraft) return false
        return fullText.contains("行前备战") ||
            fullText.contains("前往游玩") ||
            fullText.contains("特战干员") ||
            fullText.contains("改枪台") ||
            (fullText.contains("仓库") && fullText.contains("交易行"))
    }

    private fun isBlacksiteOverview(lines: List<com.xiaoti.auto.ocr.OcrEngine.Line>): Boolean =
        !StationPage.read(lines).hasList && (com.xiaoti.auto.rules.Similarity.find("升级制造", lines, 0.65f) != null ||
            (com.xiaoti.auto.rules.Similarity.find("技术中心", lines, 0.65f) != null &&
                com.xiaoti.auto.rules.Similarity.find("防具台", lines, 0.65f) != null))

    private class StagePopups {
        val event = EventPopup()
        var priceRetries = 0
    }

    private val POPUP_NONE = -10
    private val POPUP_SKIP_STAGE = -4
    private val POPUP_EVENT_CLOSED = -3
    private val POPUP_PRICE_PAUSED = -2
    private val POPUP_PRICE_CLOSED = -1

    /** 处理命中的全局拦截规则；返回 >= 0 表示已处理（值为新增点击数），返回 -1 表示未命中 */
    private suspend fun CoroutineScope.handleGlobalInterrupt(
        profile: AppProfile,
        task: Task,
        steps: List<ScreenRule>,
        index: Int,
        interruptRules: List<ScreenRule>,
        interruptHits: MutableMap<String, MutableList<Long>>,
        snap: Analyzer.Snapshot,
        jpeg: ByteArray,
        taps: Int,
        showAction: (String) -> Unit,
    ): Int {
        if (interruptRules.isEmpty()) return -1
        val intrHit = snap.hits.firstOrNull { h -> interruptRules.any { it.id == h.rule.id } } ?: return -1
        val intrRule = intrHit.rule
        showAction("处理" + intrRule.displayName.removePrefix("全局拦截："))
        if (intrRule.act == RuleAct.NOTIFY || intrRule.id == "rule_intr_observation") {
            val msg = intrRule.notifyText.ifBlank { "全局拦截命中「${intrRule.displayName}」，需要处理" }
            RunLog.record(
                RunLog.Kind.TASK,
                taskId = task.id,
                ruleId = intrRule.id,
                score = intrHit.score,
                text = "🛑 全局阻断拦截「${intrRule.displayName}」：$msg",
            )
            pauseAndAwaitUser(
                task, intrRule, index, steps.size, PauseReason.NOTIFY_WAIT,
                "全局拦截「${intrRule.displayName}」：$msg", taps,
            )
            delay(300)
            return 0
        }
        val nowMs = System.currentTimeMillis()
        val hist = interruptHits.getOrPut(intrRule.id) { mutableListOf() }
        hist.add(nowMs)
        if (RunnerPolicy.shouldTriggerLoopGuard(hist, nowMs, 60_000L, 5)) {
            pauseAndAwaitUser(
                task = task,
                step = intrRule,
                index = index,
                total = steps.size,
                reason = PauseReason.LOOP_GUARD,
                detail = "「${intrRule.displayName}」60 秒内重复触发 5 次，疑似死循环已暂停",
                taps = taps,
            )
            return 0
        }
        RunLog.record(
            RunLog.Kind.ACT,
            taskId = task.id,
            ruleId = intrRule.id,
            score = intrHit.score,
            text = "🛡️ 全局拦截命中：${intrRule.displayName}",
        )
        var addedTaps = 0
        val ok = actOn(intrHit, jpeg)
        if (ok && intrRule.isTapAction) {
            addedTaps++
            if (intrRule.chain.isNotEmpty()) {
                val chainTaps = executeChain(profile, task, intrRule, index, steps.size, taps + addedTaps)
                if (chainTaps > 0) addedTaps += chainTaps
            }
        }
        delay(650)
        return addedTaps
    }

    /** 统一处理「价格变动提醒」与通用活动弹窗：优先拦价格变动（防材料名误触「生产」），再判活动弹窗 */
    private suspend fun handleStagePopup(
        task: Task,
        step: ScreenRule,
        steps: List<ScreenRule>,
        index: Int,
        snap: Analyzer.Snapshot,
        jpeg: ByteArray,
        popups: StagePopups,
        taps: Int,
        canTap: Boolean,
        showAction: (String) -> Unit,
    ): Int {
        // 兜底：若因总览倒计时漏读而进入「已在制造中」的单台页面（含「中止」+「剩余时间」），立刻记下倒计时返回并跳过本台
        if (step.bindStation.isNotBlank() && !isBlacksiteOverview(snap.lines)) {
            val craftingSec = RunnerPolicy.extractAlreadyCraftingSeconds(snap.text)
            if (craftingSec > 0L) {
                saveObservedTime(step.bindStation, craftingSec)
                val stationName = StationPage.names[step.bindStation] ?: step.bindStation
                showAction("${stationName}正在制造中，返回总览跳过")
                VirtualScreenClient.tap(0.05f, 0.08f)
                RunLog.record(
                    RunLog.Kind.TASK,
                    taskId = task.id,
                    ruleId = step.id,
                    text = "⏭️ 详情页检测到「$stationName」已在制造中（剩 ${craftingSec / 3600}h${(craftingSec % 3600) / 60}m），已记下倒计时并返回跳过",
                )
                delay(700)
                return POPUP_SKIP_STAGE
            }
        }

        if (RunnerPolicy.isPriceChangeDialog(snap.text)) {
            val nextCount = ++popups.priceRetries
            if (nextCount > 2) {
                popups.priceRetries = 0
                val msg = "材料价格连续变动超过 2 次，已暂停等待确认（保护哈夫币）"
                RunLog.record(RunLog.Kind.TASK, taskId = task.id, ruleId = step.id, text = "⚠ $msg")
                pauseAndAwaitUser(task, step, index, steps.size, PauseReason.TAP_FAILED, msg, taps)
                delay(TICK_MS)
                return POPUP_PRICE_PAUSED
            }
            val closeLine = snap.lines.firstOrNull { ln ->
                ln.nx in 0.80f..0.92f && ln.ny in 0.08f..0.18f &&
                    ln.text.trim().uppercase() in setOf("X", "×", "✕", "✖")
            }
            val closeX = closeLine?.nx ?: 0.86f
            val closeY = closeLine?.ny ?: 0.12f
            showAction("关闭「价格变动提醒」并重新补齐（第 $nextCount/2 次）")
            VirtualScreenClient.tap(closeX, closeY)
            RunLog.record(
                RunLog.Kind.ACT,
                taskId = task.id,
                ruleId = step.id,
                text = "🏷️ 检测到「价格变动提醒」，点右上角 × (${"%.2f".format(closeX)}, ${"%.2f".format(closeY)}) 关闭后按最新价重买剩余材料（第 $nextCount/2 次）",
            )
            val buyIdx = steps.indexOfFirst { it.id.startsWith("rule_buy_") || it.displayName.contains("一键补齐") }
            delay(800)
            return if (buyIdx in 0..index) buyIdx else POPUP_PRICE_CLOSED
        }

        // Never compete with an existing action, blocker, or a manufacturing step.
        val popupTarget = if (snap.hits.isEmpty() && popups.event.eligible(step.id, snap.text)) {
            val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            image?.let { frame ->
                try {
                    popups.event.locateIn(frame)?.let { it to (frame.width to frame.height) }
                } finally {
                    frame.recycle()
                }
            }
        } else null
        if (popups.event.confirm(popupTarget?.first, snap.text) && popupTarget != null && canTap) {
            showAction("关闭活动弹窗")
            val (point, size) = popupTarget
            val closed = VirtualScreenClient.tap(point.x.toFloat() / size.first, point.y.toFloat() / size.second)
            RunLog.record(
                RunLog.Kind.ACT,
                taskId = task.id,
                ruleId = step.id,
                text = "活动弹窗双帧确认，点击关闭键 (${point.x}, ${point.y})，已发送=$closed",
            )
            delay(850)
            return POPUP_EVENT_CLOSED
        }
        return POPUP_NONE
    }

    /**
     * 人工接管恢复或中途偏离后的自动回巢导航（参考 MAA 状态路由思路）：
     * - 人工恢复保留详情页，切换制造台或选品卡住时允许退出已确认的详情；
     * - 已在特勤处总览页（升级制造）：返回 true，重置本台指针从头衔接；
     * - 在大厅（看到「特勤处」）：点击「特勤处」并补检最多 2 帧确认已进入总览页；
     * - 在仓库/交易行等其他二级界面：自动点左上角返回，最多回退 8 步直到回到总览页。
     */
    private suspend fun navigateBackToBlacksiteIfNeeded(taskId: String, leaveDetail: Boolean = false): Boolean {
        suspend fun grabOcrLines(): List<com.xiaoti.auto.ocr.OcrEngine.Line> {
            val frame = VirtualScreenClient.grabFrameForOcr(85) ?: return emptyList()
            return runCatching {
                val bmp = BitmapFactory.decodeByteArray(frame, 0, frame.size) ?: return@runCatching emptyList()
                try {
                    com.xiaoti.auto.ocr.OcrEngine.recognize(bmp).lines
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }.getOrDefault(emptyList())
        }

        for (stepIdx in 1..8) {
            val lines = grabOcrLines()
            if (lines.isEmpty()) {
                delay(400)
                continue
            }
            val fullText = lines.joinToString(" ") { it.text }
            if (isBlacksiteOverview(lines)) return true

            val inCraftDetail = stepIdx == 1 && (
                com.xiaoti.auto.rules.Similarity.find("全部类型", lines, 0.70f) != null ||
                    com.xiaoti.auto.rules.Similarity.find("一键补齐", lines, 0.70f) != null
                )
            if (!leaveDetail && (inCraftDetail || StationPage.read(lines).hasList)) return false

            val hazardBtn = com.xiaoti.auto.rules.Similarity.find("前往游玩", lines, 0.70f)?.first
            if (hazardBtn != null) {
                VirtualScreenClient.tap(hazardBtn.nx, hazardBtn.ny)
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = taskId,
                    text = "🧭 自动回巢：在模式选择页点击「前往游玩」(${"%.2f".format(hazardBtn.nx)}, ${"%.2f".format(hazardBtn.ny)})",
                )
                delay(950)
                continue
            }

            val bottomCenterLines = lines.filter { it.nx in 0.34f..0.56f && it.ny >= 0.80f }
            val blacksiteBtn = com.xiaoti.auto.rules.Similarity.find("特勤处", bottomCenterLines.ifEmpty { lines }, 0.70f)?.first
            if (blacksiteBtn != null && !fullText.contains("进入特勤处")) {
                VirtualScreenClient.tap(blacksiteBtn.nx, blacksiteBtn.ny)
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = taskId,
                    text = "🧭 自动回巢：在大厅点击「特勤处」(${"%.2f".format(blacksiteBtn.nx)}, ${"%.2f".format(blacksiteBtn.ny)})",
                )
                // 点完「特勤处」后多给 2 帧确认是否已进入总览页，避免刚好用完循环步数误返 false
                repeat(2) {
                    delay(650)
                    if (isBlacksiteOverview(grabOcrLines())) return true
                }
                continue
            }

            // 恢复制造时不在未知页面盲点，等下一帧重新确认。
            if (leaveDetail && !inCraftDetail && StationPage.read(lines).station == null) {
                delay(400)
                continue
            }
            // 仓库/其他二级界面：点左上角返回键退回上一层
            VirtualScreenClient.tap(0.05f, 0.08f)
            RunLog.record(
                RunLog.Kind.ACT,
                taskId = taskId,
                text = "🧭 自动回巢：第 $stepIdx 次点左上角返回尝试回到特勤处总览",
            )
            delay(550)
        }
        // 循环结束前补查最后一帧，防止最后一步刚切进总览页却返回 false
        delay(500)
        return isBlacksiteOverview(grabOcrLines())
    }

    /**
     * 选品后防买错铁闸：
     * 点击左侧列表道具后，核对右侧详情面板顶部（x=0.28..0.95, y=0.05..0.36）显示的标题是否确为目标道具。
     * 若因列表惯性未停稳导致点偏到相邻行，立刻在当前已静止的画面重新识别并补点校正（最多 2 次）；
     * 仍不符则返回 false，禁止继续点「一键补齐」与「生产」，宁可跳过本台也绝不买错材料。
     */
    private suspend fun verifyAndEnsureCraftSelected(
        rule: ScreenRule,
        profile: AppProfile,
        taskId: String,
        firstTarget: com.xiaoti.auto.ocr.OcrEngine.Line?,
        appliedCategory: String? = null,
    ): Boolean {
        var previous = firstTarget
        val wanted = rule.targetText.trim()
        if (wanted.isNotBlank()) showAction("核对物品 · $wanted")
        if (wanted.isBlank()) return true
        for (attempt in 0..2) {
            delay(380)
            val frame = VirtualScreenClient.grabFrameForOcr(90) ?: continue
            val ocrLines = runCatching {
                val bmp = BitmapFactory.decodeByteArray(frame, 0, frame.size) ?: return@runCatching emptyList()
                try {
                    com.xiaoti.auto.ocr.OcrEngine.recognize(bmp).let { it.rawLines.ifEmpty { it.lines } }
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }.getOrDefault(emptyList())
            if (rule.bindStation in StationPage.names && !StationPage.read(ocrLines, appliedCategory).accepts(rule.bindStation)) {
                // 转场时标题可能短暂消失，此帧不补点、不确认成功。
                continue
            }
            val detailLines = ocrLines.filter { it.nx in 0.28f..0.95f && it.ny in 0.05f..0.36f }
            val verified = com.xiaoti.auto.rules.Similarity.findCraft(wanted, detailLines, 0.72f)
            if (verified != null) {
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = taskId,
                    ruleId = rule.id,
                    score = verified.second,
                    text = "✅ 核对右侧详情已选中「$wanted」（识别：${verified.first.text}）",
                )
                return true
            }
            val actualPreview = detailLines.take(3).joinToString(" / ") { it.text }.ifBlank { "无标题" }
            if (attempt >= 2) {
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = taskId,
                    ruleId = rule.id,
                    text = "🛑 连续核对失败：目标「$wanted」，右侧实际显示「$actualPreview」，已阻止下单",
                )
                return false
            }
            RunLog.record(
                RunLog.Kind.ACT,
                taskId = taskId,
                ruleId = rule.id,
                text = "⚠ 详情核对不符：目标「$wanted」，右侧实际显示「$actualPreview」，重新识别列表（第 ${attempt + 1}/2 次）",
            )
            // 在当前已静止的左侧列表区域重新定位目标道具并点击
            val leftPool = ocrLines.filter { it.nx < 0.28f && it.ny in 0.18f..0.97f }
            val reTarget = com.xiaoti.auto.rules.Similarity.findCraft(wanted, leftPool, profile.threshold)?.first
            if (reTarget != null) {
                val last = previous
                if (last != null && abs(last.nx - reTarget.nx) < 0.02f && abs(last.ny - reTarget.ny) < 0.025f) {
                    // 同一行只等下一帧核对标题，不重复点选。
                    continue
                }
                previous = reTarget
                VirtualScreenClient.tap(reTarget.nx, reTarget.ny)
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = taskId,
                    ruleId = rule.id,
                    text = "🎯 静止重点「$wanted」(${"%.2f".format(reTarget.nx)}, ${"%.2f".format(reTarget.ny)})",
                )
            } else {
                // 目标已滑出当前视口，停止盲点
                return false
            }
        }
        return false
    }

    /**
     * 图片模板与 OCR 文字统一的滑动查找（支持 4 方向 + 3 档滑动力度 + 位置记忆 + 到底检测）。
     */
    private suspend fun scrollToFindHit(
        rule: ScreenRule,
        profile: AppProfile,
        initialOcrLines: List<com.xiaoti.auto.ocr.OcrEngine.Line> = emptyList(),
        appliedCategory: String? = null,
        useCraftListCrop: Boolean = false,
    ): RuleScore? {
        val rounds = if (rule.bindRole == "craft_slot") {
            rule.scrollTimes.coerceIn(35, 45)
        } else {
            rule.scrollTimes.coerceIn(1, 20)
        }
        val cropNorm = if (useCraftListCrop) CRAFT_LIST_CROP else null
        val ctx = appContext
        val baseKey = if (rule.targetText.isNotBlank()) "${rule.id}_${rule.targetText.trim()}" else rule.id
        val scrollCacheKey = if (!appliedCategory.isNullOrBlank()) "${baseKey}_$appliedCategory" else baseKey
        val remembered = ctx?.let { ProgressStore.loadScrollPos(it, profile.packageName, scrollCacheKey) } ?: 0

        fun extractScrollTexts(lines: List<com.xiaoti.auto.ocr.OcrEngine.Line>): List<String> {
            val filtered = when {
                rule.useTargetRoi -> lines.filter {
                    it.nx in rule.targetRoiLeft..rule.targetRoiRight &&
                        it.ny in rule.targetRoiTop..rule.targetRoiBottom
                }
                rule.hasValidRoi -> lines.filter {
                    it.nx in rule.roiLeft..rule.roiRight &&
                        it.ny in rule.roiTop..rule.roiBottom
                }
                else -> lines
            }
            return (if (filtered.isNotEmpty()) filtered else lines).map { it.text }
        }

        if (remembered in 1..rounds) {
            RunLog.record(RunLog.Kind.SCROLL, ruleId = rule.id, text = "${rule.displayName} · 位置记忆：直奔第 $remembered 屏")
            repeat(remembered) {
                checkSwipePage(rule, appliedCategory)
                performDirectedSwipe(rule, reverse = false)
                delay(240)
            }
            delay(360)
            val jpeg = VirtualScreenClient.grabFrameForOcr(90)
            if (jpeg != null) {
                val snap = Analyzer.analyze(jpeg, profile, listOf(rule), ocrCropNorm = cropNorm)
                checkSearchPage(rule, snap.lines, appliedCategory)
                ErrorSnapshotStore.observe(jpeg, snap.lines.joinToString(" ") { it.text })
                val hit = snap.hits.firstOrNull {
                    it.rule.id == rule.id && (rule.targetText.isBlank() || it.target != null || it.points.isNotEmpty())
                }
                if (hit != null) {
                    RunLog.record(RunLog.Kind.SCROLL, ruleId = rule.id, score = hit.score, text = "${rule.displayName} · 位置记忆第 $remembered 屏命中")
                    return hit
                }
            }
            ctx?.let { ProgressStore.clearScrollPos(it, profile.packageName, scrollCacheKey) }
            repeat(remembered + 1) {
                checkSwipePage(rule, appliedCategory)
                performDirectedSwipe(rule, reverse = true)
                delay(180)
            }
            delay(240)
        }

        var prevJpeg = VirtualScreenClient.grabFrameForOcr(75)
        var prevOcrTexts = extractScrollTexts(initialOcrLines)
        checkSwipePage(rule, appliedCategory)
        for (page in 1..rounds) {
            performDirectedSwipe(rule, reverse = false)
            delay(280)
            val jpeg = VirtualScreenClient.grabFrameForOcr(90)
            if (jpeg == null) {
                checkSearchPage(rule, emptyList(), appliedCategory)
                continue
            }
            val diffPct = computeFrameDiffPercent(prevJpeg, jpeg, rule)
            prevJpeg = jpeg
            val snap = Analyzer.analyze(jpeg, profile, listOf(rule), ocrCropNorm = cropNorm)
            ErrorSnapshotStore.observe(jpeg, snap.lines.joinToString(" ") { it.text })
            checkSearchPage(rule, snap.lines, appliedCategory)
            val currOcrTexts = extractScrollTexts(snap.lines)
            val ocrOverlap = RunnerPolicy.ocrLineOverlapRatio(prevOcrTexts, currOcrTexts)
            prevOcrTexts = currOcrTexts
            val hit = snap.hits.firstOrNull {
                it.rule.id == rule.id && (rule.targetText.isBlank() || it.target != null || it.points.isNotEmpty())
            }
            val bestScore = snap.top?.score ?: 0f
            val overlapDesc = if (ocrOverlap >= 0f) " · 文字重合 ${"%.0f".format(ocrOverlap * 100)}%" else ""
            if (hit != null) {
                ctx?.let { ProgressStore.saveScrollPos(it, profile.packageName, scrollCacheKey, page) }
                RunLog.record(
                    RunLog.Kind.SCROLL,
                    ruleId = rule.id,
                    score = hit.score,
                    text = "${rule.displayName} · 第 $page/$rounds 屏命中 (${"%.2f".format(hit.score)}) · 画面变化 ${"%.1f".format(diffPct)}%$overlapDesc",
                )
                return hit
            }
            RunLog.record(
                RunLog.Kind.SCROLL,
                ruleId = rule.id,
                score = bestScore,
                text = "${rule.displayName} · 第 $page/$rounds 屏未命中 (${"%.2f".format(bestScore)}) · 画面变化 ${"%.1f".format(diffPct)}%$overlapDesc",
            )
            if (RunnerPolicy.isScrollBottomReachedWithOcr(diffPct, ocrOverlap)) {
                RunLog.record(
                    RunLog.Kind.SCROLL,
                    ruleId = rule.id,
                    text = "${rule.displayName} · 画面变化 ${"%.1f".format(diffPct)}%$overlapDesc，判定到底",
                )
                break
            }
        }
        return null
    }

    /** 轻量降采样前后帧像素差异百分比（0~100%）：若配置了 ROI 则仅对比列表区域内像素，避免被静止背景拉低误判到底 */
    private fun computeFrameDiffPercent(prevJpeg: ByteArray?, currJpeg: ByteArray?, rule: ScreenRule? = null): Float {
        if (prevJpeg == null || currJpeg == null) return 100f
        return runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
            val b1 = BitmapFactory.decodeByteArray(prevJpeg, 0, prevJpeg.size, opts) ?: return 100f
            val b2 = BitmapFactory.decodeByteArray(currJpeg, 0, currJpeg.size, opts) ?: run {
                b1.recycle()
                return 100f
            }
            val w = minOf(b1.width, b2.width)
            val h = minOf(b1.height, b2.height)
            if (w <= 0 || h <= 0) {
                b1.recycle()
                b2.recycle()
                return 100f
            }
            val xStart = if (rule != null && rule.hasValidRoi) (rule.roiLeft * w).toInt().coerceIn(0, w - 1) else 0
            val xEnd = if (rule != null && rule.hasValidRoi) (rule.roiRight * w).toInt().coerceIn(xStart + 1, w) else w
            val yStart = if (rule != null && rule.hasValidRoi) (rule.roiTop * h).toInt().coerceIn(0, h - 1) else 0
            val yEnd = if (rule != null && rule.hasValidRoi) (rule.roiBottom * h).toInt().coerceIn(yStart + 1, h) else h
            var diffSum = 0L
            var samples = 0L
            val stepX = ((xEnd - xStart) / 20).coerceAtLeast(1)
            val stepY = ((yEnd - yStart) / 20).coerceAtLeast(1)
            var y = yStart
            while (y < yEnd) {
                var x = xStart
                while (x < xEnd) {
                    val p1 = b1.getPixel(x, y)
                    val p2 = b2.getPixel(x, y)
                    val dr = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
                    val dg = abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
                    val db = abs((p1 and 0xFF) - (p2 and 0xFF))
                    diffSum += (dr + dg + db) / 3
                    samples++
                    x += stepX
                }
                y += stepY
            }
            b1.recycle()
            b2.recycle()
            if (samples == 0L) 100f else (diffSum.toFloat() / (samples * 255f)) * 100f
        }.getOrDefault(100f)
    }
}
