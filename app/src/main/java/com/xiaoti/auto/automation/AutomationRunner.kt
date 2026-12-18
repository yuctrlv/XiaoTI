package com.xiaoti.auto.automation

import android.content.Context
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import android.graphics.BitmapFactory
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
    @Volatile private var loopForeverFlag: Boolean = false
    @Volatile private var unattendedRunFlag: Boolean = false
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

    // 与制造任务共用互斥和停止入口，切号本身不进入 runAll，也不写制造计时。
    @Synchronized
    fun switchOnly(context: Context, profile: AppProfile, accountId: String) {
        if (isRunning() || com.xiaoti.auto.account.AccountRecorder.state.value.running) return
        val ctx = context.applicationContext
        val target = AccountStore.reload(ctx).findById(accountId) ?: return
        val pkg = profile.packageName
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
                check(!VirtualScreenClient.isPackageRunningOnMain(pkg)) { "请先退出主屏游戏，再点切换" }
                if (screen.displayId < 0) {
                    val cfg = VirtualDisplayConfig.load(ctx)
                    check(VirtualScreenClient.createDisplay(cfg.width, cfg.height, cfg.densityDpi) > 0) { "副屏创建失败" }
                    delay(900)
                }
                check(VirtualScreenClient.state.value.displayId > 0) { "副屏未就绪" }
                check(VirtualScreenClient.launchPackage(pkg)) { "游戏启动失败" }
                delay(700)
                val result = AccountSwitcher.ensureLoggedIn(ctx, target, { !isActive }) { msg ->
                    if (isActive) _state.value = initial.copy(detail = msg, progress = initial.progress.copy(action = msg))
                }
                if (!isActive) return@launch
                val detail = when (result) {
                    is AccountSwitcher.SwitchResult.Success -> "已核对「${target.displayName}」，未执行制造"
                    is AccountSwitcher.SwitchResult.Failed -> result.reason
                }
                val ok = result is AccountSwitcher.SwitchResult.Success
                _state.value = initial.copy(running = false, finished = ok, interrupted = !ok, detail = detail)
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
        unattended: Boolean = false,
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
        this.unattendedRunFlag = unattended
        this.lastStartArgs = StartArgs(profile.packageName, this.timeoutSec, this.retryCap)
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
        muteTargetAppIfNeeded(appContext, profile.packageName)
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
            }
        }
        job?.invokeOnCompletion {
            ErrorSnapshotStore.reset()
            restoreTargetAppAudio()
        }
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

    private fun muteTargetAppIfNeeded(ctx: Context?, packageName: String) {
        if (ctx == null || packageName.isBlank()) return
        if (!AppSettings.load(ctx).muteDuringRun) return
        Thread {
            runCatching {
                val ok = VirtualScreenClient.setPackageAudioMuted(packageName, true)
                if (ok) {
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
                stopped = true,
                detail = "已手动停止",
            )
        }
        restoreTargetAppAudio()
    }

    fun isRunning(): Boolean = job?.isActive == true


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
        val multiAccounts = multiCfg?.rotationAccounts.orEmpty()
        val multiMode = multiAccounts.isNotEmpty()
        var failedSwitches = 0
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
                var switchedOkCount = 0
                for ((accIdx, acc) in multiAccounts.withIndex()) {
                    if (!isActive) return
                    val prefix = "账号 ${accIdx + 1}/${multiAccounts.size}「${acc.displayName}」"
                    _state.value = _state.value.copy(
                        progress = RunProgress(
                            account = "${acc.displayName} · ${accIdx + 1}/${multiAccounts.size}",
                            stage = "切换账号", action = "正在确认登录状态",
                        ),
                        stepName = "", stepIndex = -1, totalSteps = 0, stepRuleId = "",
                        detail = "$prefix · 正在确认登录状态",
                    )
                    ErrorSnapshotStore.reset()
                    RunLog.locate("$prefix · 切换账号")
                    val switchRes = AccountSwitcher.ensureLoggedIn(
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
                    when (switchRes) {
                        is AccountSwitcher.SwitchResult.Success -> {
                            taps += switchRes.taps
                            switchedOkCount++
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

                        is AccountSwitcher.SwitchResult.Failed -> {
                            if (multiAccounts.size == 1) {
                                fatalStopDetail = "$prefix 切号失败 · ${switchRes.reason}"
                                RunLog.record(RunLog.Kind.TASK, text = fatalStopDetail)
                                break
                            }
                            failedSwitches++
                            RunLog.record(RunLog.Kind.TASK, text = "切号失败 · ${switchRes.reason}")
                            taps += switchRes.taps
                            RunLog.record(
                                RunLog.Kind.SYS,
                                taskId = profile.packageName,
                                text = "⚠️ $prefix 切号失败（${switchRes.reason}），跳过继续下一账号",
                            )
                            _state.value = _state.value.copy(detail = "$prefix 切号失败，继续下一账号…")
                        }
                    }
                }
                if (switchedOkCount == 0 && fatalStopDetail.isBlank()) {
                    fatalStopDetail = "多号轮换全部账号切号失败，请检查副屏 QQ 登录态与日志"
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
            val finishes = synchronized(observedFinishTimes) { observedFinishTimes.toMutableList() }
            if (multiMode) {
                val ctx = requireNotNull(appContext)
                for (account in AccountStore.reload(ctx).enabledAccounts) {
                    finishes += AccountStore.loadAccountStations(ctx, account.id)
                        .filter { it.enabled }.map { it.finishAtMs }
                }
            }
            val candidateNextMs = AccountProfilePolicy.nextAlarmMs(finishes, System.currentTimeMillis())
            if (candidateNextMs > 0L) {
                appContext?.let { ctx ->
                    HarvestScheduler.scheduleAtExactMs(
                        ctx,
                        candidateNextMs,
                        source = if (multiMode) "多号最早倒计时" else "识别最短倒计时",
                    )
                }
            }
            when {
                craftFailures.isNotEmpty() -> "部分完成，未续造：${craftFailures.joinToString("、")}" +
                    if (failedSwitches > 0) "，切号失败 $failedSwitches 次" else ""
                failedSwitches > 0 -> "多号轮换部分失败，切号失败 $failedSwitches 次，累计点击 $taps 次"
                multiAccounts.size == 1 -> "已完成「${multiAccounts.single().displayName}」的任务"
                multiMode -> "多号轮换完成（${multiAccounts.size} 个账号），累计点击 $taps 次"
                round > 1 -> "共跑完 $round 轮，累计点击 $taps 次"
                else -> "全部跑完了，点过 $taps 次"
            }
        }
        val succeeded = fatalStopDetail.isBlank() && failedSwitches == 0 && craftFailures.isEmpty()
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
        RunLog.finishRound(doneMsg)

        // 任务正常完成后，按设置自动关闭虚拟副屏并清理后台游戏进程（省电不占资源）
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
                taskIndex = taskIndex,
                taskCount = taskCount,
                history = history,
                outerRound = outerRound,
            )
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
        taskIndex: Int,
        taskCount: Int,
        history: MutableList<String>,
        outerRound: Int = 1,
    ): Int {
        var profile = initialProfile
        var task = initialTask
        var steps = initialSteps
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
        val eventPopup = EventPopup()
        var waitStartedAt = System.currentTimeMillis()
        var loadingGraceStartedAt = 0L
        var lastFrameTaps = 0
        var lastScreenText = emptyList<String>()
        var lastStepLabel = ""
        var autoHomeAttempts = 0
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

            if (index >= steps.size || stageBreakRequested || fatalStopDetail.isNotBlank()) {
                val endLabel = if (stageName.isNotBlank()) "阶段「$stageName」" else "任务「${task.name}」"
                Log.i(TAG, "✅ $endLabel 执行结束")
                RunLog.record(RunLog.Kind.TASK, taskId = task.id, text = "$endLabel 执行结束")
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

            // 消费「恢复当前步」指令（重设超时计时与失败计数，并在制造台阶段自动回巢导航）
            if (resumeRequested) {
                resumeRequested = false
                waitStartedAt = System.currentTimeMillis()
                blankTicks = 0
                attempts = 0
                failedTaps = 0
                missingTicks = 0
                val isStationStage = steps.any { it.bindStation.isNotBlank() }
                if (isStationStage) {
                    val returnedToOverview = navigateBackToBlacksiteIfNeeded(task.id)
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

            val step = steps[index]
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
            val probeList = buildList {
                add(step)
                if (untilRule != null) add(untilRule)
                addAll(interruptRules)
            }
            val snap = Analyzer.analyze(jpeg, profile, probeList, rotationIndex = rotationIndex)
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
            if (interruptRules.isNotEmpty()) {
                val intrHit = snap.hits.firstOrNull { h -> interruptRules.any { it.id == h.rule.id } }
                if (intrHit != null) {
                    val intrRule = intrHit.rule
                    showAction("处理" + intrRule.displayName.removePrefix("全局拦截："))
                    // 阻断型提醒（未登录 / 满仓 / 安全验证）：按手动 vs 定时无人值守分流处理，绝不循环刷屏
                    if (intrRule.act == RuleAct.NOTIFY) {
                        val msg = intrRule.notifyText.ifBlank { "全局拦截命中「${intrRule.displayName}」，需要处理" }
                        val snapPath = appContext?.let { ErrorSnapshotStore.save(it, jpeg) }.orEmpty()
                        RunLog.record(
                            RunLog.Kind.TASK,
                            taskId = task.id,
                            ruleId = intrRule.id,
                            score = intrHit.score,
                            imagePath = snapPath,
                            text = "🛑 全局阻断拦截「${intrRule.displayName}」：$msg",
                        )
                        appContext?.let {
                            AlertNotifier.notify(it, key = "intr_${intrRule.id}", title = intrRule.displayName, message = msg, cooldownMs = 10_000)
                        }
                        if (unattendedRunFlag) {
                            fatalStopDetail = "🛑 后台定时遇到「${intrRule.displayName}」已留图并停止"
                            return taps
                        } else {
                            pauseAndAwaitUser(
                                task = task,
                                step = intrRule,
                                index = index,
                                total = steps.size,
                                reason = PauseReason.MANUAL,
                                detail = "全局拦截「${intrRule.displayName}」：$msg（处理完后点「继续执行」）",
                                taps = taps,
                            )
                            delay(300)
                            continue
                        }
                    }

                    val nowMs = System.currentTimeMillis()
                    val hist = interruptHits.getOrPut(intrRule.id) { mutableListOf() }
                    hist.add(nowMs)
                    if (RunnerPolicy.shouldTriggerLoopGuard(hist, nowMs, 60_000L, 5)) {
                        if (unattendedRunFlag) {
                            val snapPath = appContext?.let { ErrorSnapshotStore.save(it, jpeg) }.orEmpty()
                            RunLog.record(
                                RunLog.Kind.TASK,
                                taskId = task.id,
                                ruleId = intrRule.id,
                                imagePath = snapPath,
                                text = "🛑 拦截「${intrRule.displayName}」60秒内重复5次，后台定时熔断停止",
                            )
                            fatalStopDetail = "🛑 「${intrRule.displayName}」重复触发死循环，已留图停止"
                            return taps
                        }
                        pauseAndAwaitUser(
                            task = task,
                            step = intrRule,
                            index = index,
                            total = steps.size,
                            reason = PauseReason.LOOP_GUARD,
                            detail = "「${intrRule.displayName}」60 秒内重复触发 5 次，疑似死循环已暂停",
                            taps = taps,
                        )
                        continue
                    }
                    RunLog.record(
                        RunLog.Kind.ACT,
                        taskId = task.id,
                        ruleId = intrRule.id,
                        score = intrHit.score,
                        text = "🛡️ 全局拦截命中：${intrRule.displayName}",
                    )
                    val ok = actOn(intrHit, jpeg)
                    if (ok && intrRule.isTapAction) {
                        taps++
                        if (intrRule.chain.isNotEmpty()) {
                            val chainTaps = executeChain(profile, task, intrRule, index, steps.size, taps)
                            if (chainTaps > 0) taps += chainTaps
                        }
                    }
                    // 消解弹窗后重置当前主步骤等待计时，避免弹窗耗时误触主步骤超时
                    waitStartedAt = System.currentTimeMillis()
                    delay(650)
                    continue
                }
            }

            // Never compete with an existing action, blocker, or a manufacturing step.
            val popupTarget = if (snap.hits.isEmpty() && eventPopup.eligible(step.id, snap.text)) {
                val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                image?.let { frame ->
                    try {
                        eventPopup.locateIn(frame)?.let { it to (frame.width to frame.height) }
                    } finally {
                        frame.recycle()
                    }
                }
            } else null
            if (eventPopup.confirm(popupTarget?.first, snap.text) && popupTarget != null &&
                isActive && !pausedFlag) {
                showAction("关闭活动弹窗")
                val (point, size) = popupTarget
                val closed = VirtualScreenClient.tap(point.x.toFloat() / size.first, point.y.toFloat() / size.second)
                if (closed) taps++
                RunLog.record(RunLog.Kind.ACT, taskId = task.id, ruleId = step.id,
                    text = "活动弹窗双帧确认，点击关闭键 (${point.x}, ${point.y})，已发送=$closed")
                delay(850)
                continue
            }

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
                    if (strayedOutside && autoHomeAttempts < 2) {
                        autoHomeAttempts++
                        acted = false
                        missingTicks = 0
                        val returned = navigateBackToBlacksiteIfNeeded(task.id)
                        if (returned) {
                            index = 0
                            doneRules.clear()
                            located = false
                            blankTicks = 0
                            waitStartedAt = System.currentTimeMillis()
                            RunLog.record(
                                RunLog.Kind.TASK,
                                taskId = task.id,
                                text = "🧭 检测到执行中途偏离出特勤处，已自动回巢并重置本台重接（第 $autoHomeAttempts/2 次）",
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

                // 支持图片模板与文字双模滑动查找：当前屏确认已在列表页（或纯图规则）且未命中目标时，1 帧立刻触发滑动查找
                val onListScreenForScroll = rawHit != null || step.screenText.isEmpty()
                if (step.scrollToFind && blankTicks == 1 && onListScreenForScroll) {
                    val scrollRes = executeScrollToFindStep(
                        step = step,
                        profile = profile,
                        task = task,
                        stageName = stageName,
                        fallbackCraft = fallbackCraft,
                        snapLines = snap.lines,
                        jpeg = jpeg,
                    )
                    when (scrollRes) {
                        1 -> {
                            taps++
                            doneRules.add(step.id)
                            index++
                            acted = false
                            attempts = 0
                            blankTicks = 0
                            missingTicks = 0
                            waitStartedAt = System.currentTimeMillis()
                            continue
                        }
                        2 -> continue
                    }
                }

                // 制造台阶段兜底自愈：若连续 6 帧认不到特勤处总览或制造台列表（如误点进干员/仓库/改枪台/市场/商城等任意子页），
                // 自动触发回巢导航退回大厅并重进特勤处，每阶段最多自愈 2 次防死循环
                val isStationStageNow = steps.any { it.bindStation.isNotBlank() }
                if (isStationStageNow && blankTicks == 6 && autoHomeAttempts < 2 && !RunnerPolicy.isGameLoadingText(snap.text)) {
                    autoHomeAttempts++
                    val returned = navigateBackToBlacksiteIfNeeded(task.id)
                    if (returned) {
                        index = 0
                        doneRules.clear()
                        acted = false
                        located = false
                        blankTicks = 0
                        missingTicks = 0
                        waitStartedAt = System.currentTimeMillis()
                        RunLog.record(
                            RunLog.Kind.TASK,
                            taskId = task.id,
                            text = "🧭 检测到偏离特勤处，已自动回巢导航回总览并重接本台（第 $autoHomeAttempts/2 次）",
                        )
                        continue
                    }
                }

                // 真实耗时超时检查（timeoutSec == 0 表示一直等不主动超时）
                val now = System.currentTimeMillis()
                // 老手机加载/检查扩展资源较慢时自动延长超时等待（总上限 5 分钟防真卡死）
                if (RunnerPolicy.isGameLoadingText(snap.text)) {
                    if (loadingGraceStartedAt == 0L) loadingGraceStartedAt = now
                    if (now - loadingGraceStartedAt < 300_000L) {
                        waitStartedAt = now
                        _state.value = _state.value.copy(
                            progress = _state.value.progress.copy(action = "等待游戏加载"),
                            detail = "游戏正在检查扩展资源/加载中，耐心等待（已等 ${(now - loadingGraceStartedAt) / 1000}s）…",
                        )
                    }
                } else {
                    loadingGraceStartedAt = 0L
                }
                val elapsedSec = ((now - waitStartedAt) / 1000L).coerceAtLeast(0L)
                val stepLimitSec = step.stepTimeoutSec.takeIf { it > 0 } ?: timeoutSec
                if (RunnerPolicy.isTimedOut(waitStartedAt, now, stepLimitSec)) {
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

                    if (step.optionalStep) {
                        RunLog.record(
                            RunLog.Kind.TASK,
                            taskId = task.id,
                            ruleId = step.id,
                            text = "↷ 可选步骤「${step.displayName}」未出现，自动跳过",
                        )
                        doneRules.add(step.id)
                        index++
                        acted = false
                        attempts = 0
                        completedRepeats = 0
                        failedTaps = 0
                        blankTicks = 0
                        missingTicks = 0
                        waitStartedAt = System.currentTimeMillis()
                        delay(200)
                        continue
                    }

                    val snapPath = appContext?.let { ErrorSnapshotStore.save(it, jpeg) }.orEmpty()
                    val stageTag = stageName.ifBlank { "未分组" }
                    val errText = "❌ 未知位置报错停止 [合集:$stageTag → 步骤:${step.displayName}] · $near"
                    RunLog.record(
                        RunLog.Kind.TASK,
                        taskId = task.id,
                        ruleId = step.id,
                        score = snap.top?.score ?: -1f,
                        imagePath = snapPath,
                        text = errText,
                    )
                    appContext?.let {
                        AlertNotifier.notify(
                            it,
                            key = "err_${step.id}",
                            title = "收菜卡在未知位置已停止",
                            message = "卡在「$stageTag / ${step.displayName}」，点进日志页可查看现场截图",
                            cooldownMs = 5_000,
                        )
                    }
                    fatalStopDetail = "❌ 卡在「${step.displayName}」已留图停止（前往日志查看截图）"
                    return taps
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
                        actOn(hit, jpeg)
                        if (unattendedRunFlag) {
                            val snapPath = appContext?.let { ErrorSnapshotStore.save(it, jpeg) }.orEmpty()
                            RunLog.record(
                                RunLog.Kind.TASK,
                                taskId = task.id,
                                ruleId = step.id,
                                imagePath = snapPath,
                                text = "🛑 后台定时命中阻断提醒「${step.displayName}」，已留图并停止",
                            )
                            fatalStopDetail = "🛑 后台定时遇到「${step.displayName}」已留图并停止"
                            return taps
                        }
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
                                // 铁闸：第 0 屏直接命中动态道具槽后，同样核对右侧详情标题确为目标道具，防点偏买错！
                                if (step.bindRole == "craft_slot" && step.targetText.isNotBlank()) {
                                    val verified = verifyAndEnsureCraftSelected(step, profile, task.id, hit.target)
                                    if (!verified) {
                                        craftFailures += step.targetText
                                        val msg = "制造台「${stageName.ifBlank { step.bindStation }}」点选「${step.targetText}」后右侧核对不符，已安全返回总览防买错"
                                        RunLog.record(RunLog.Kind.TASK, taskId = task.id, ruleId = step.id, text = "🛑 $msg")
                                        appContext?.let {
                                            AlertNotifier.notify(it, "craft_verify_${step.bindStation}", "防买错拦截已跳过本台", msg, 5_000)
                                        }
                                        VirtualScreenClient.tap(0.05f, 0.08f)
                                        delay(800)
                                        stageBreakRequested = true
                                        continue
                                    }
                                }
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
                    val ocrLines = runCatching { com.xiaoti.auto.ocr.OcrEngine.recognize(ocrInput).lines }.getOrDefault(emptyList())
                    if (ocrInput !== crop) ocrInput.recycle()
                    if (crop !== full) crop.recycle()
                    full.recycle()
                    val joined = ocrLines.joinToString(" ") { it.text }
                    countdownRaw = joined
                    sec = RunnerPolicy.parseCountdownSeconds(joined)
                    if (sec <= 0L) {
                        RunLog.record(RunLog.Kind.OCR, ruleId = rule.id, text = "⏱️ 倒计时区域 OCR 原文：「$joined」（无进行中倒计时）")
                    }
                }
            }
            if (sec > 0L) {
                if (rule.bindStation.isBlank() || stationAccount.get() == null) {
                    observedFinishTimes.add(System.currentTimeMillis() + sec * 1000L)
                }
                appContext?.let { ctx ->
                    if (rule.bindStation.isNotBlank()) {
                        updateStationFinishAt(ctx, rule.bindStation, System.currentTimeMillis() + sec * 1000L)
                    }
                }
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

        RuleAct.TAP -> {
            val ok = tapTarget(hit)
            if (ok && rule.id.startsWith("rule_produce_") && rule.bindStation.isNotBlank()) {
                appContext?.let { ctx -> recordNewCraftDuration(ctx, rule.bindStation) }
            }
            ok
        }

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

    /** 刚点击「生产」开始新制造时，按该道具耗时立即推算预计完成时间并记入倒计时调度 */
    private fun recordNewCraftDuration(ctx: Context, stationId: String) {
        val cfg = stationSettings(ctx)
        val st = cfg.dfmStations.firstOrNull { it.id == stationId } ?: return
        val wanted = st.effectiveSelectedItem()
        val item = com.xiaoti.auto.profit.ProfitRepository.state.value.itemsByStation[stationId]
            ?.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
        val durSec = item?.durationsByLevel?.get(st.level)
            ?: item?.durationsByLevel?.values?.minOrNull()
            ?: 0
        if (durSec > 0) {
            if (stationAccount.get() == null) observedFinishTimes.add(System.currentTimeMillis() + durSec * 1000L)
            updateStationFinishAt(ctx, stationId, System.currentTimeMillis() + durSec * 1000L)
        }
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
    private val CRAFT_LIST_CROP = floatArrayOf(0.0f, 0.14f, 0.42f, 0.98f)
    private val DROPDOWN_HEADER_CROP = floatArrayOf(0.17f, 0.08f, 0.34f, 0.17f)
    private val DROPDOWN_MENU_CROP = floatArrayOf(0.17f, 0.15f, 0.34f, 0.62f)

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

    /**
     * 在制造台列表页尝试通过顶部「全部类型」下拉框快速筛选目标分类（如技术中心→战术配件、防具台→头盔）。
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
        val normLabel = label.replace(" ", "").lowercase()
        val alreadySelected = headerLines.any {
            val t = it.text.replace(" ", "").lowercase()
            t.contains(normLabel) || com.xiaoti.auto.rules.Similarity.best(label, it.text) >= 0.80f
        }
        if (alreadySelected) {
            RunLog.record(RunLog.Kind.SCROLL, taskId = taskId, ruleId = ruleId, text = "🏷️ 当前已在分类「$label」中，直接查找")
            return label
        }
        val headerBtn = headerLines.firstOrNull { it.text.isNotBlank() }
        val btnX = headerBtn?.nx ?: 0.25f
        val btnY = headerBtn?.ny ?: 0.125f
        VirtualScreenClient.tap(btnX, btnY)
        delay(280)

        if (resetScrollFirst) {
            repeat(3) {
                VirtualScreenClient.swipe(0.25f, 0.23f, 0.25f, 0.54f, 220)
                delay(160)
            }
        }

        for (scrollTry in 0..5) {
            val menuFrame = VirtualScreenClient.grabFrameForOcr(85) ?: break
            val menuLines = ocrCroppedRegion(menuFrame, DROPDOWN_MENU_CROP).filter { it.ny >= 0.165f }
            val matchedLine = menuLines.firstOrNull {
                val t = it.text.replace(" ", "").lowercase()
                t.contains(normLabel)
            } ?: com.xiaoti.auto.rules.Similarity.find(label, menuLines, 0.78f)?.first
            if (matchedLine != null) {
                VirtualScreenClient.tap(matchedLine.nx, matchedLine.ny)
                RunLog.record(
                    RunLog.Kind.SCROLL,
                    taskId = taskId,
                    ruleId = ruleId,
                    text = "🏷️ 已筛选分类「$label」（识别：${matchedLine.text}），大幅缩减列表范围",
                )
                delay(320)
                return label
            }
            if (scrollTry < 5) {
                VirtualScreenClient.swipe(0.25f, 0.54f, 0.25f, 0.22f, 260)
                delay(240)
            }
        }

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
        val btnX = headerLines.firstOrNull()?.nx ?: 0.25f
        val btnY = headerLines.firstOrNull()?.ny ?: 0.125f
        VirtualScreenClient.tap(btnX, btnY)
        delay(260)
        repeat(4) {
            VirtualScreenClient.swipe(0.25f, 0.23f, 0.25f, 0.54f, 220)
            delay(150)
        }
        val menuFrame = VirtualScreenClient.grabFrameForOcr(85) ?: return
        val menuLines = ocrCroppedRegion(menuFrame, DROPDOWN_MENU_CROP).filter { it.ny >= 0.165f }
        val allBtn = menuLines.firstOrNull { it.text.contains("全部") }
        if (allBtn != null) {
            VirtualScreenClient.tap(allBtn.nx, allBtn.ny)
            RunLog.record(RunLog.Kind.SCROLL, taskId = taskId, ruleId = ruleId, text = "🏷️ 已复位筛选为「全部类型」进行兜底查找")
            delay(300)
        } else {
            VirtualScreenClient.tap(btnX, btnY)
            delay(200)
        }
    }

    /** 快速反向大滑回列表顶部（未启用分类筛选时，顺延备选道具前复位） */
    private suspend fun scrollCraftListBackToTop(rule: ScreenRule) {
        val fastTopRule = rule.copy(scrollStrength = com.xiaoti.auto.rules.ScrollStrength.STRONG)
        repeat(5) {
            performDirectedSwipe(fastTopRule, reverse = true)
            delay(180)
        }
        delay(220)
    }

    /** 对当前第 0 屏（左侧列表裁剪区）做一次即时 OCR 命中检测，常用于分类筛选后 0 滑动秒中 */
    private suspend fun probeCraftCurrentScreen(
        searchRule: ScreenRule,
        profile: AppProfile,
    ): RuleScore? {
        val frame = VirtualScreenClient.grabFrameForOcr(90) ?: return null
        val snap = Analyzer.analyze(frame, profile, listOf(searchRule), ocrCropNorm = CRAFT_LIST_CROP)
        ErrorSnapshotStore.observe(frame, snap.lines.joinToString(" ") { it.text })
        return snap.hits.firstOrNull {
            it.rule.id == searchRule.id && (searchRule.targetText.isBlank() || it.target != null || it.points.isNotEmpty())
        }
    }

    /**
     * 执行单步滑动查找 + 分类筛选 + 备选顺延 + 点击后防买错核对铁闸。
     * 返回值：1 = 命中点击且核对通过（推进下一步）；2 = 已触发跳过/返回（直接 continue）；0 = 未处理。
     */
    private suspend fun executeScrollToFindStep(
        step: ScreenRule,
        profile: AppProfile,
        task: Task,
        stageName: String,
        fallbackCraft: Map<String, String>,
        snapLines: List<com.xiaoti.auto.ocr.OcrEngine.Line>,
        jpeg: ByteArray,
    ): Int {
        val isCraftSlot = step.bindRole == "craft_slot" && step.bindStation.isNotBlank() && step.targetText.isNotBlank()
        var appliedCategory: String? = null
        var foundHit: RuleScore? = null

        if (isCraftSlot) {
            appliedCategory = tryFilterCraftCategory(step.bindStation, step.targetText, task.id, step.id)
            // 筛选分类后，页面顶部不再显示「全部类型」，改用目标道具名作为 screenText 配合左侧列表局部 OCR 精准命中
            val searchRule = step.copy(screenText = listOf(step.targetText))
            if (appliedCategory != null) {
                foundHit = probeCraftCurrentScreen(searchRule, profile)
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
                    categoryTag = appliedCategory.orEmpty(),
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
                foundHit = probeCraftCurrentScreen(backupSearchRule, profile)
                    ?: scrollToFindHit(
                        rule = backupSearchRule,
                        profile = profile,
                        categoryTag = backupCategory.orEmpty(),
                        useCraftListCrop = true,
                    )
            }
        }
        val selectedRule = foundHit?.rule ?: step
        if (foundHit != null) {
            val tappedOk = actOn(foundHit, jpeg)
            if (stageBreakRequested || !tappedOk) {
                if (selectedRule.bindRole == "craft_slot") {
                    if (!stageBreakRequested) {
                        craftFailures += selectedRule.targetText
                        stageBreakRequested = true
                    }
                    VirtualScreenClient.tap(0.05f, 0.08f)
                    delay(800)
                }
                return 2
            }
            if (selectedRule.bindRole == "craft_slot" && selectedRule.targetText.isNotBlank()) {
                val verified = verifyAndEnsureCraftSelected(selectedRule, profile, task.id, foundHit.target)
                if (!verified) {
                    craftFailures += selectedRule.targetText
                    val msg = "制造台「${stageName.ifBlank { selectedRule.bindStation }}」点选「${selectedRule.targetText}」后右侧核对不符，已安全返回总览防买错"
                    RunLog.record(RunLog.Kind.TASK, taskId = task.id, ruleId = selectedRule.id, imagePath = appContext?.let { ErrorSnapshotStore.save(it) }.orEmpty(), text = "🛑 $msg")
                    appContext?.let {
                        AlertNotifier.notify(it, "craft_verify_${selectedRule.bindStation}", "防买错拦截已跳过本台", msg, 5_000)
                    }
                    VirtualScreenClient.tap(0.05f, 0.08f)
                    delay(800)
                    stageBreakRequested = true
                    return 2
                }
            }
            delay(500)
            return 1
        } else if (step.bindRole == "craft_slot" && step.bindStation.isNotBlank()) {
            craftFailures += step.targetText
            val msg = "制造台「${stageName.ifBlank { step.bindStation }}」滑到底未找到目标道具「${step.targetText}」，已返回总览并跳过本台"
            RunLog.record(RunLog.Kind.TASK, taskId = task.id, ruleId = step.id, imagePath = appContext?.let { ErrorSnapshotStore.save(it) }.orEmpty(), text = "↷ $msg")
            appContext?.let {
                AlertNotifier.notify(it, "craft_miss_${step.bindStation}", "跳过未找到的制造道具", msg, 5_000)
            }
            VirtualScreenClient.tap(0.05f, 0.08f)
            delay(800)
            stageBreakRequested = true
            return 2
        }
        return 0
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
        com.xiaoti.auto.rules.Similarity.find("升级制造", lines, 0.65f) != null ||
            (com.xiaoti.auto.rules.Similarity.find("技术中心", lines, 0.65f) != null &&
                com.xiaoti.auto.rules.Similarity.find("防具台", lines, 0.65f) != null)

    /**
     * 人工接管恢复或中途偏离后的自动回巢导航（参考 MAA 状态路由思路）：
     * - 已在制造台详情页（全部类型/一键补齐）：首帧直接返回 false，原地衔接继续；
     * - 已在特勤处总览页（升级制造）：返回 true，重置本台指针从头衔接；
     * - 在大厅（看到「特勤处」）：点击「特勤处」并补检最多 2 帧确认已进入总览页；
     * - 在仓库/交易行等其他二级界面：自动点左上角返回，最多回退 8 步直到回到总览页。
     */
    private suspend fun navigateBackToBlacksiteIfNeeded(taskId: String): Boolean {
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
            if (inCraftDetail) return false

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
        categoryTag: String = "",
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
        val scrollCacheKey = if (categoryTag.isNotBlank()) "${baseKey}_$categoryTag" else baseKey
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
                performDirectedSwipe(rule, reverse = false)
                delay(240)
            }
            delay(360)
            val jpeg = VirtualScreenClient.grabFrameForOcr(90)
            if (jpeg != null) {
                val snap = Analyzer.analyze(jpeg, profile, listOf(rule), ocrCropNorm = cropNorm)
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
                performDirectedSwipe(rule, reverse = true)
                delay(180)
            }
            delay(240)
        }

        var prevJpeg = VirtualScreenClient.grabFrameForOcr(75)
        var prevOcrTexts = extractScrollTexts(initialOcrLines)
        for (page in 1..rounds) {
            performDirectedSwipe(rule, reverse = false)
            delay(280)
            val jpeg = VirtualScreenClient.grabFrameForOcr(90) ?: continue
            val diffPct = computeFrameDiffPercent(prevJpeg, jpeg, rule)
            prevJpeg = jpeg
            val snap = Analyzer.analyze(jpeg, profile, listOf(rule), ocrCropNorm = cropNorm)
            ErrorSnapshotStore.observe(jpeg, snap.lines.joinToString(" ") { it.text })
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
