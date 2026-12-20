package com.xiaoti.auto.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.xiaoti.auto.account.AccountSwitchPolicy.AccountScreen
import com.xiaoti.auto.account.AccountSwitchPolicy.NormPoint
import com.xiaoti.auto.account.AccountSwitchPolicy.QqAccountEntry
import com.xiaoti.auto.automation.RunLog
import com.xiaoti.auto.automation.RunnerPolicy
import com.xiaoti.auto.rules.RunTargetStore
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.shizuku.ShizukuGate
import com.xiaoti.auto.virtual.VirtualDisplayConfig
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
import kotlin.random.Random

/**
 * 一键全自动识别全部 QQ 账号控制器（全程用户只需点 1 下，无需手动进副屏操作）：
 *
 * 自动执行链：
 * 1. 自动检查并连接 Shizuku 服务 → 若副屏未开则自动建副屏并启动《三角洲行动》；
 * 2. 自动识别当前画面并自主导航至 QQ「选择要登录的账号」页：
 *    - 大厅 → 自动点右上角「设置」→「退出登录」→「确认」；
 *    - 登录页 → 检测协议复选框（未勾才点，已勾跳过）→ 点「QQ登录」；
 *    - QQ 授权首页 → 点「切换账号」；
 * 3. 抵达「选择要登录的账号」页后，动态锚点 3x 放大 OCR 扫出全部 QQ 号和昵称，
 *    自动合并导入 [AccountStore]（老号保留 UID 与独立 4 台配置），完成后自动停下汇报结果！
 */
object AccountRecorder {

    private const val DEFAULT_GAME_PKG = "com.tencent.tmgp.dfm"
    private const val POLL_MS = 950L
    private const val AFTER_TAP_MS = 1200L
    private const val MAX_DURATION_MS = 95_000L
    private const val MAX_SAME_RETRY = 5

    data class RecordState(
        val running: Boolean = false,
        val lastScreen: AccountScreen = AccountScreen.UNKNOWN,
        val discoveredAccounts: List<QqAccountEntry> = emptyList(),
        val detectedCnUid: String = "",
        val statusMessage: String = "点击下方按钮，小替会自动在虚拟屏里打开 QQ 账号列表并一键导入全部账号",
        val lastUpdatedAtMs: Long = 0L,
    )

    private val _state = MutableStateFlow(RecordState())
    val state: StateFlow<RecordState> = _state.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var scanJob: Job? = null

    fun isRunning(): Boolean = scanJob?.isActive == true

    /**
     * 一键全自动导航到 QQ 账号选择页并扫描导入全部 QQ 账号。
     */
    fun startAutoScanAllQqAccounts(context: Context) = start(context, null)

    fun switchOnly(context: Context, account: AccountProfile) = start(context, account)

    private fun start(context: Context, target: AccountProfile?) {
        if (com.xiaoti.auto.automation.AutomationRunner.isRunning()) {
            updateStatus(false, "请先停止正在运行或暂停的收菜任务")
            return
        }
        if (scanJob?.isActive == true) return
        val appCtx = context.applicationContext
        val humanize = AppSettings.load(appCtx).humanizeLevel

        updateStatus(running = true, msg = "正在准备虚拟副屏与游戏环境…")
        RunLog.record(RunLog.Kind.TASK, text = if (target == null) "🔍 开始一键全自动扫描 QQ 账号列表" else "仅切号测试，不执行收菜")

        scanJob = scope.launch {
            try {
                // 1. 确保 Shizuku 服务已连接
                ShizukuGate.refresh()
                if (!ShizukuGate.status.value.hasShellPower) {
                    updateStatus(running = false, msg = "Shizuku 未授权或未启动，请先在首页/权限页完成 Shizuku 授权")
                    return@launch
                }
                if (!VirtualScreenClient.state.value.connected) {
                    updateStatus(running = true, msg = "正在连接虚拟屏服务…")
                    VirtualScreenClient.bind()
                    var waited = 0
                    while (isActive && !VirtualScreenClient.state.value.connected && waited < 5000) {
                        delay(250)
                        waited += 250
                    }
                    if (!VirtualScreenClient.state.value.connected) {
                        updateStatus(running = false, msg = "连接虚拟屏服务超时，请稍后重试")
                        return@launch
                    }
                }

                // 2. 若虚拟屏未创建则自动创建并拉起游戏
                val pkg = RunTargetStore.load(appCtx).ifBlank { DEFAULT_GAME_PKG }
                val mainMode = com.xiaoti.auto.settings.AppSettings.load(appCtx).isMainDisplayMode
                if (VirtualScreenClient.state.value.displayId < 0 || VirtualScreenClient.state.value.isMainDisplay != mainMode) {
                    updateStatus(running = true, msg = if (mainMode) "正在准备主屏模式并启动游戏…" else "正在创建虚拟副屏并启动游戏…")
                    val id = VirtualScreenClient.prepareForRun(appCtx)
                    if (id < 0) {
                        updateStatus(running = false, msg = if (mainMode) "主屏模式启动失败，请检查 Shizuku 状态" else "创建虚拟副屏失败，请检查 Shizuku 状态")
                        return@launch
                    }
                    delay(400)
                    VirtualScreenClient.launchPackage(pkg)
                    delay(1800)
                } else if (mainMode && VirtualScreenClient.getForegroundPackage() != pkg) {
                    // 主屏模式复用已有 displayId=0 时，若当前停留在小替或桌面，必须重新拉起游戏
                    updateStatus(running = true, msg = "正在切回游戏准备扫描…")
                    VirtualScreenClient.launchPackage(pkg)
                    delay(1400)
                }

                if (target != null) {
                    val result = AccountSwitcher.ensureLoggedIn(appCtx, target, { !isActive }) {
                        updateStatus(true, it)
                        Log.i("XiaoTi-SwitchOnly", it)
                    }
                    val message = when (result) {
                        is AccountSwitcher.SwitchResult.Success -> result.detail
                        is AccountSwitcher.SwitchResult.Failed -> result.reason
                    }
                    updateStatus(false, message)
                    Log.i("XiaoTi-SwitchOnly", "结束：$message")
                    return@launch
                }

                // 3. 全自动导航状态机 → 直达 QQ_ACCOUNT_PICKER 并 3x 放大提取全部 QQ 号
                val events = com.xiaoti.auto.automation.EventPopup()
                val startMs = System.currentTimeMillis()
                var lastActionKey = ""
                var sameCount = 0
                var emptyPickerFrames = 0
                val qqRelayEnabled = AppSettings.load(appCtx).qqMainScreenRelay
                var lastLoginQqTapAtMs = -1L
                var mainQqRelayActive = false
                var relayMissCount = 0
                val keyguardMgr = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager

                while (isActive) {
                    if (System.currentTimeMillis() - startMs > MAX_DURATION_MS) {
                        updateStatus(running = false, msg = "自动扫描超时（>95秒），请检查虚拟屏是否停留在更新/验证弹窗")
                        RunLog.record(RunLog.Kind.SYS, text = "⚠️ 一键扫描 QQ 账号超时")
                        return@launch
                    }

                    val nowLoopMs = android.os.SystemClock.elapsedRealtime()
                    val sinceQqTapMs = if (lastLoginQqTapAtMs > 0L) nowLoopMs - lastLoginQqTapAtMs else -1L
                    val isMainModeNow = VirtualScreenClient.state.value.isMainDisplay
                    var frameOnMainRelay = false
                    var report: AccountSwitchVision.FrameReport? = null

                    if (qqRelayEnabled && !isMainModeNow && (mainQqRelayActive || sinceQqTapMs in 0L..15_000L)) {
                        val fgPkg = VirtualScreenClient.getForegroundPackage()
                        val locked = keyguardMgr?.isKeyguardLocked == true
                        if (AccountSwitchPolicy.shouldProbeMainScreenForQqRelay(
                                isMainDisplayMode = false,
                                relayActive = mainQqRelayActive,
                                elapsedSinceQqTapMs = sinceQqTapMs,
                                mainForegroundPkg = fgPkg,
                                keyguardLocked = locked,
                            )
                        ) {
                            val mainBmp = acquireMainRelayBitmap()
                            if (mainBmp != null) {
                                val mainReport = try {
                                    AccountSwitchVision.inspectFrame(mainBmp, readCnUidIfLoggedIn = false, events = null)
                                } finally {
                                    if (!mainBmp.isRecycled) mainBmp.recycle()
                                }
                                if (AccountSwitchPolicy.isQqAuthScreen(mainReport.detection.screen)) {
                                    mainQqRelayActive = true
                                    relayMissCount = 0
                                    frameOnMainRelay = true
                                    report = mainReport
                                } else if (mainQqRelayActive) {
                                    if (++relayMissCount < 3) {
                                        delay(POLL_MS)
                                        continue
                                    }
                                    mainQqRelayActive = false
                                    relayMissCount = 0
                                }
                            } else if (mainQqRelayActive) {
                                delay(POLL_MS)
                                continue
                            }
                        } else if (mainQqRelayActive) {
                            mainQqRelayActive = false
                            relayMissCount = 0
                        }
                    }

                    if (report == null) {
                        val bmp = acquireFrameBitmap()
                        if (bmp == null) {
                            delay(POLL_MS)
                            continue
                        }
                        report = try {
                            AccountSwitchVision.inspectFrame(bmp, readCnUidIfLoggedIn = true, events = events)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }

                    val det = report.detection
                    Log.i("XiaoTi-AccRec", "screen=${det.screen} checked=${report.agreementChecked} qqCount=${report.qqAccounts.size} targets=${det.targets.keys}")
                    _state.value = _state.value.copy(
                        lastScreen = det.screen,
                        detectedCnUid = report.cnUid ?: _state.value.detectedCnUid,
                    )

                    when (det.screen) {
                        AccountScreen.QQ_ACCOUNT_PICKER -> {
                            val found = report.qqAccounts
                            if (found.isNotEmpty()) {
                                val imported = AccountStore.upsertFromScan(appCtx, found)
                                val maskedList = found.joinToString("、") { AccountProfilePolicy.maskQqForLog(it.qqNumber) }
                                val okMsg = "✅ 自动识别完成！共扫到 ${found.size} 个 QQ 账号并已导入（当前共 ${imported.size} 个）"
                                _state.value = _state.value.copy(
                                    running = false,
                                    discoveredAccounts = found,
                                    statusMessage = okMsg,
                                    lastUpdatedAtMs = System.currentTimeMillis(),
                                )
                                RunLog.record(RunLog.Kind.TASK, text = "$okMsg：$maskedList")
                                return@launch
                            } else {
                                emptyPickerFrames++
                                if (emptyPickerFrames >= 4) {
                                    updateStatus(running = false, msg = "已到达 QQ 账号列表页，但未识别到有效 QQ 号，请确认手机 QQ 已登录账号")
                                    return@launch
                                }
                                updateStatus(running = true, msg = "已到达账号列表，正在 3 倍放大识别 QQ 号…")
                                delay(POLL_MS)
                            }
                        }

                        AccountScreen.QQ_AUTH_CONFIRM -> {
                            val pt = det.target(AccountSwitchPolicy.KEY_SWITCH_ACCOUNT)
                            if (pt != null) {
                                if (!guardAndCount("qq_switch", lastActionKey, sameCount)) {
                                    updateStatus(running = false, msg = "反复点击「切换账号」未展开列表，已停止")
                                    return@launch
                                }
                                if (lastActionKey == "qq_switch") sameCount++ else {
                                    lastActionKey = "qq_switch"; sameCount = 1
                                }
                                updateStatus(running = true, msg = if (frameOnMainRelay) "主屏 QQ 接力 → 自动点击「切换账号」…" else "QQ 授权页 → 自动点击「切换账号」…")
                                tapHumanized(pt, humanize, onMainRelay = frameOnMainRelay)
                                delay(AFTER_TAP_MS)
                            } else {
                                delay(POLL_MS)
                            }
                        }

                        AccountScreen.LOGIN_PAGE -> {
                            val checked = report.agreementChecked ?: true
                            val cbPt = det.target(AccountSwitchPolicy.KEY_AGREEMENT_CHECKBOX)
                            val qqPt = det.target(AccountSwitchPolicy.KEY_QQ_LOGIN)
                            if (!checked && cbPt != null) {
                                if (!guardAndCount("login_cb", lastActionKey, sameCount)) {
                                    updateStatus(running = false, msg = "勾选协议复选框未生效，已停止")
                                    return@launch
                                }
                                if (lastActionKey == "login_cb") sameCount++ else {
                                    lastActionKey = "login_cb"; sameCount = 1
                                }
                                updateStatus(running = true, msg = "登录页 → 自动勾选用户协议…")
                                tapHumanized(cbPt, humanize)
                                delay(750)
                            } else if (qqPt != null) {
                                if (!guardAndCount("login_qq", lastActionKey, sameCount)) {
                                    updateStatus(running = false, msg = "点击「QQ登录」未拉起授权窗，已停止")
                                    return@launch
                                }
                                if (lastActionKey == "login_qq") sameCount++ else {
                                    lastActionKey = "login_qq"; sameCount = 1
                                }
                                updateStatus(running = true, msg = "登录页 → 自动点击「QQ登录」…")
                                if (tapHumanized(qqPt, humanize)) {
                                    lastLoginQqTapAtMs = android.os.SystemClock.elapsedRealtime()
                                }
                                delay(1800)
                            } else {
                                delay(POLL_MS)
                            }
                        }

                        AccountScreen.GAME_LOBBY -> {
                            val pt = det.target(AccountSwitchPolicy.KEY_SETTINGS)
                            if (pt != null) {
                                if (!guardAndCount("lobby_set", lastActionKey, sameCount)) {
                                    updateStatus(running = false, msg = "点击大厅「设置」无响应，已停止")
                                    return@launch
                                }
                                if (lastActionKey == "lobby_set") sameCount++ else {
                                    lastActionKey = "lobby_set"; sameCount = 1
                                }
                                updateStatus(running = true, msg = "当前在游戏大厅 → 自动点右上角「设置」准备退出登录…")
                                tapHumanized(pt, humanize)
                                delay(AFTER_TAP_MS)
                            } else {
                                delay(POLL_MS)
                            }
                        }

                        AccountScreen.GAME_SETTINGS -> {
                            val pt = det.target(AccountSwitchPolicy.KEY_LOGOUT)
                            if (pt != null) {
                                if (!guardAndCount("set_logout", lastActionKey, sameCount)) {
                                    updateStatus(running = false, msg = "点击「退出登录」未弹出确认框，已停止")
                                    return@launch
                                }
                                if (lastActionKey == "set_logout") sameCount++ else {
                                    lastActionKey = "set_logout"; sameCount = 1
                                }
                                updateStatus(running = true, msg = "设置页 → 自动点击「退出登录」…")
                                tapHumanized(pt, humanize)
                                delay(AFTER_TAP_MS)
                            } else {
                                delay(POLL_MS)
                            }
                        }

                        AccountScreen.LOGOUT_CONFIRM -> {
                            val pt = det.target(AccountSwitchPolicy.KEY_CONFIRM)
                            if (pt != null) {
                                if (!guardAndCount("logout_ok", lastActionKey, sameCount)) {
                                    updateStatus(running = false, msg = "点击「确认退出」未返回登录页，已停止")
                                    return@launch
                                }
                                if (lastActionKey == "logout_ok") sameCount++ else {
                                    lastActionKey = "logout_ok"; sameCount = 1
                                }
                                updateStatus(running = true, msg = "退出弹窗 → 自动点「确认」返回登录页…")
                                tapHumanized(pt, humanize)
                                delay(1800)
                            } else {
                                delay(POLL_MS)
                            }
                        }

                        AccountScreen.QQ_SECONDARY_AUTH -> {
                            // 万一误入二次授权，不点同意，直接等待或提示
                            updateStatus(running = true, msg = "检测到二次授权页，等待切换…")
                            delay(POLL_MS)
                        }

                        AccountScreen.UNKNOWN -> {
                            val navigation = det.target(AccountSwitchPolicy.KEY_CLOSE_EVENT)
                                ?: det.target(AccountSwitchPolicy.KEY_ENTER_HAZARD)
                            if (navigation != null && isActive) {
                                updateStatus(true, "正在通过活动或模式选择页进入大厅")
                                tapHumanized(navigation, humanize)
                                delay(AFTER_TAP_MS)
                            } else updateStatus(true, "等待游戏加载进入登录页或大厅…")
                            delay(POLL_MS)
                        }
                    }
                }
            } catch (t: Throwable) {
                updateStatus(running = false, msg = "自动扫描异常：${t.message}")
            }
        }
    }

    /** 手动停止正在进行的一键自动扫描 */
    fun stop() {
        scanJob?.cancel()
        scanJob = null
        updateStatus(running = false, msg = "已停止自动识别")
    }

    private fun updateStatus(running: Boolean, msg: String) {
        _state.value = _state.value.copy(
            running = running,
            statusMessage = msg,
            lastUpdatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun guardAndCount(key: String, lastKey: String, count: Int): Boolean =
        !(key == lastKey && count >= MAX_SAME_RETRY)

    private fun tapHumanized(pt: NormPoint, level: AppSettings.HumanizeLevel, onMainRelay: Boolean = false): Boolean {
        val radius = when (level) {
            AppSettings.HumanizeLevel.OFF -> 0f
            AppSettings.HumanizeLevel.STANDARD -> 0.005f
            AppSettings.HumanizeLevel.STRONG -> 0.009f
        }
        val (hx, hy) = if (radius > 0f) {
            RunnerPolicy.humanizeOffset(
                nx = pt.nx,
                ny = pt.ny,
                radiusNorm = radius,
                randX = Random.nextFloat() * 2f - 1f,
                randY = Random.nextFloat() * 2f - 1f,
            )
        } else {
            pt.nx to pt.ny
        }
        return if (onMainRelay) {
            VirtualScreenClient.tapMainScreen(hx, hy)
        } else {
            VirtualScreenClient.tap(hx, hy)
        }
    }

    private fun acquireMainRelayBitmap(): Bitmap? {
        val jpeg = VirtualScreenClient.grabMainScreenJpeg(quality = 88, scale = 1.0f) ?: return null
        if (jpeg.isEmpty()) return null
        return runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
    }

    private fun acquireFrameBitmap(): Bitmap? {
        VirtualScreenClient.grabLatestBitmap()?.let { return it }
        val jpeg = VirtualScreenClient.grabFrameForOcr() ?: return null
        if (jpeg.isEmpty()) return null
        return runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
    }
}
