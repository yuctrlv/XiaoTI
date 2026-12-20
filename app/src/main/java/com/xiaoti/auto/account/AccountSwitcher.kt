package com.xiaoti.auto.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.xiaoti.auto.account.AccountSwitchPolicy.AccountScreen
import com.xiaoti.auto.account.AccountSwitchPolicy.NormPoint
import com.xiaoti.auto.automation.RunLog
import com.xiaoti.auto.automation.RunnerPolicy
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * 多号自动切号执行状态机（退出当前号 + 登录目标 QQ 号 + 核对/自动绑定 CN UID）。
 *
 * 核心保障：
 * 1. 绝不盲点固定坐标：每一步都抓最新帧通过 [AccountSwitchVision] 实时定位；
 * 2. 若当前已在大厅且 CN UID 已是目标账号，直接免退免登秒进收菜；
 * 3. 登录页协议复选框通过亮白像素检测，已勾选绝不重复点击取消；
 * 4. 账号列表 3x 动态锚点放大 OCR 匹配目标 QQ 号，点击坐标锁定在行左中部彻底避开右侧「×」；
 * 5. 登录成功进大厅后自动核对 CN UID：未绑定则首次自动绑定；不一致则立即报错阻断，绝不误操作他人账号。
 */
object AccountSwitcher {

    private const val STEP_POLL_MS = 900L
    private const val AFTER_TAP_MS = 1100L
    private const val MAX_SWITCH_DURATION_MS = 180_000L
    private const val MAX_SAME_ACTION_RETRY = 5

    sealed class SwitchResult {
        data class Success(val detail: String, val taps: Int, val verifiedUid: String = "") : SwitchResult()
        data class Failed(val reason: String, val taps: Int) : SwitchResult()
    }

    /**
     * 确保虚拟屏里的游戏已登录到 [targetAccount] 并停留在游戏大厅。
     */
    suspend fun ensureLoggedIn(
        context: Context,
        targetAccount: AccountProfile,
        isCancelled: () -> Boolean,
        onStatus: (String) -> Unit = {},
    ): SwitchResult {
        val appCtx = context.applicationContext
        val maskedQq = AccountProfilePolicy.maskQqForLog(targetAccount.qqNumber)
        val initSettings = AppSettings.load(appCtx)
        val humanize = initSettings.humanizeLevel
        val qqMainRelayEnabled = initSettings.qqMainScreenRelay
        var events = com.xiaoti.auto.automation.EventPopup()
        var taps = 0
        val startMs = android.os.SystemClock.elapsedRealtime()
        val window = com.xiaoti.auto.automation.RecognitionWindow().apply { begin("UNKNOWN", startMs) }
        fun remaining() = window.remaining(android.os.SystemClock.elapsedRealtime(), 0, 15)
        var lastPage = "等待游戏画面"
        fun timedOut() = SwitchResult.Failed("「${targetAccount.displayName}」等待超时（${window.limitSeconds(0, 15)} 秒），上次识别到：$lastPage", taps)

        var previousScreen: AccountScreen? = null
        var observedTaps = 0
        var returningUid: String? = null
        var returnChecks = 0
        if (targetAccount.cnUid.isNotBlank() && !AccountSwitchPolicy.isCompleteUid(targetAccount.cnUid)) {
            return SwitchResult.Failed("「${targetAccount.displayName}」绑定的 UID 不完整，请先在多账号管理中核对", 0)
        }
        var samples = AccountSwitchPolicy.UidSamples()
        var pickedFromList = false
        var lastActionKey = ""
        var sameActionCount = 0
        var loginRetryAllowedAtMs = 0L
        var loginNoticeWaits = 0
        var lastLoginQqTapAtMs = -1L
        var mainQqRelayActive = false
        var relayMissCount = 0
        val keyguardMgr = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager

        onStatus("正在切换到账号「${targetAccount.displayName}」（QQ $maskedQq）…")
        RunLog.record(
            RunLog.Kind.TASK,
            text = "🔄 开始切换账号 → 「${targetAccount.displayName}」（QQ $maskedQq）",
        )

        while (!isCancelled()) {
            if (remaining() == 0L) return timedOut()
            val elapsed = android.os.SystemClock.elapsedRealtime() - startMs
            if (elapsed > MAX_SWITCH_DURATION_MS) {
                val msg = "切换账号「${targetAccount.displayName}」超时（>${MAX_SWITCH_DURATION_MS / 1000}s），已中止"
                RunLog.record(RunLog.Kind.SYS, text = msg)
                return SwitchResult.Failed(msg, taps)
            }

            val nowLoopMs = android.os.SystemClock.elapsedRealtime()
            val sinceQqTapMs = if (lastLoginQqTapAtMs > 0L) nowLoopMs - lastLoginQqTapAtMs else -1L
            val isMainModeNow = VirtualScreenClient.state.value.isMainDisplay
            var frameOnMainRelay = false
            var report: AccountSwitchVision.FrameReport? = null
            var frameId = 0L

            if (qqMainRelayEnabled && !isMainModeNow && (mainQqRelayActive || sinceQqTapMs in 0L..15_000L)) {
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
                            kotlinx.coroutines.withTimeoutOrNull(remaining()) {
                                AccountSwitchVision.inspectFrame(mainBmp, readCnUidIfLoggedIn = false, events = null)
                            } ?: return timedOut()
                        } finally {
                            if (!mainBmp.isRecycled) mainBmp.recycle()
                        }
                        if (AccountSwitchPolicy.isQqAuthScreen(mainReport.detection.screen)) {
                            if (!mainQqRelayActive) {
                                RunLog.record(RunLog.Kind.ACT, text = "🔀 检测到 QQ 授权页弹出在主屏，启动跨屏接力（副屏保持运行）")
                            }
                            mainQqRelayActive = true
                            relayMissCount = 0
                            frameOnMainRelay = true
                            report = mainReport
                        } else if (mainQqRelayActive) {
                            // 接力期间主屏仍是 QQ 但处于切换动画过渡帧，等待下一帧，绝不中途掉回副屏冲掉 pickedFromList
                            if (++relayMissCount < 3) {
                                delay(STEP_POLL_MS)
                                continue
                            }
                            mainQqRelayActive = false
                            relayMissCount = 0
                            RunLog.record(RunLog.Kind.ACT, text = "主屏已离开 QQ 授权页，切回副屏继续识别")
                        }
                    } else if (mainQqRelayActive) {
                        // 接力期间主屏截图偶发为空，短暂等待下一帧，不中途掉回副屏
                        delay(STEP_POLL_MS)
                        continue
                    }
                } else if (mainQqRelayActive) {
                    mainQqRelayActive = false
                    relayMissCount = 0
                    RunLog.record(RunLog.Kind.ACT, text = "✅ 主屏 QQ 授权完成，已切回副屏等待游戏进大厅")
                }
            }

            if (report == null) {
                val frame = acquireFrameBitmap()
                if (frame == null) {
                    delay(STEP_POLL_MS)
                    continue
                }
                frameId = frame.first
                val bmp = frame.second
                report = try {
                    kotlinx.coroutines.withTimeoutOrNull(remaining()) {
                        AccountSwitchVision.inspectFrame(bmp, readCnUidIfLoggedIn = true, events = events)
                    } ?: return timedOut()
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }

            if (isCancelled()) break
            if (remaining() == 0L) return timedOut()
            if (report.blocked) return SwitchResult.Failed("检测到账号限制，请手动核对", taps)
            val det = report.detection
            // 过渡帧识别不到页面时沿用原时钟，避免在已知页与未知页之间抖动续期。
            val page = det.pageLabel(report.eventCandidate, report.loading)
            if (page != null) window.begin(page, android.os.SystemClock.elapsedRealtime())
            window.observeLoading(page == "游戏加载")
            if (taps != observedTaps || page != null && page != lastPage) {
                val label = when {
                    taps == observedTaps -> "当前页面"
                    page == lastPage -> "点击后仍在"
                    else -> "点击后识别到"
                }
                RunLog.record(RunLog.Kind.ACT, text = "$label · ${page ?: "等待画面稳定"}")
                observedTaps = taps
            }
            if (page != null) lastPage = page
            if (det.screen != previousScreen) samples = AccountSwitchPolicy.UidSamples()
            if (det.screen != AccountScreen.LOGIN_PAGE) {
                loginRetryAllowedAtMs = 0L
                loginNoticeWaits = 0
            }
            previousScreen = det.screen
            // 设置页核验后只允许直接返回大厅，不跨过登录、切号等页面复用结果。
            if (returningUid != null && det.screen != AccountScreen.GAME_LOBBY) {
                if (++returnChecks > 4 || (det.screen != AccountScreen.GAME_SETTINGS && det.screen != AccountScreen.UNKNOWN)) {
                    return SwitchResult.Failed("核验后没有直接回到大厅，已停止", taps)
                }
                delay(STEP_POLL_MS)
                continue
            }
            if (report.eventCandidate) {
                onStatus("正在核对活动弹窗的关闭按钮")
                delay(250L)
                continue
            }
            when (det.screen) {
                AccountScreen.GAME_LOBBY -> {
                    val uid = returningUid ?: samples.accept(frameId, report.cnUid)
                    if (uid == null && samples.attempts < 3) {
                        onStatus("正在复核大厅 UID（${samples.attempts}/3）")
                        delay(STEP_POLL_MS)
                        continue
                    }
                    val outcome = AccountProfilePolicy.verifyLoggedInUid(targetAccount, uid)
                    when {
                        // 刚选完号进大厅、或一开始就恰好在目标号上
                        uid != null && outcome == UidVerifyOutcome.MATCHED -> {
                            val okMsg = "账号核对通过：「${targetAccount.displayName}」（UID ${uid}）"
                            AccountStore.setActiveAccount(appCtx, targetAccount.id)
                            RunLog.record(RunLog.Kind.TASK, text = "✅ $okMsg")
                            onStatus(okMsg)
                            return SwitchResult.Success(okMsg, taps, uid)
                        }

                        returningUid != null && outcome == UidVerifyOutcome.FIRST_BIND_NEEDED && pickedFromList -> {
                            val cleanUid = returningUid
                            when (val bindRes = AccountStore.bindCnUid(appCtx, targetAccount.id, cleanUid)) {
                                is BindUidResult.Bound -> {
                                    AccountStore.setActiveAccount(appCtx, targetAccount.id)
                                    val okMsg = "首次登录自动绑定 CN UID（${cleanUid}）→「${targetAccount.displayName}」"
                                    RunLog.record(RunLog.Kind.TASK, text = "✅ $okMsg")
                                    onStatus(okMsg)
                                    return SwitchResult.Success(okMsg, taps, cleanUid)
                                }
                                is BindUidResult.Conflict -> {
                                    val err = "登录核对冲突：大厅 UID 已属于「${bindRes.conflictAccount.displayName}」，并非目标号「${targetAccount.displayName}」"
                                    RunLog.record(RunLog.Kind.SYS, text = "❌ $err")
                                    return SwitchResult.Failed(err, taps)
                                }
                                is BindUidResult.NotFound -> {
                                    val err = "绑定 UID 失败：${bindRes.reason}"
                                    return SwitchResult.Failed(err, taps)
                                }
                            }
                        }

                        // 透明大厅背景容易导致稳定误读，改在纯色设置页独立复核。
                        else -> {
                            val settingsPt = det.target(AccountSwitchPolicy.KEY_SETTINGS)
                            if (settingsPt != null) {
                                if (!guardRetry("lobby_settings", lastActionKey, sameActionCount)) {
                                    return SwitchResult.Failed("反复点击大厅「设置」未响应，切号中止", taps)
                                }
                                if (lastActionKey == "lobby_settings") sameActionCount++ else {
                                    lastActionKey = "lobby_settings"
                                    sameActionCount = 1
                                }
                                onStatus(if (uid == null) "大厅文字不清晰，前往设置页复核…" else "进入游戏设置页复核 UID…")
                                tapHumanized(settingsPt, humanize)
                                taps++
                                delay(AFTER_TAP_MS)
                            } else {
                                delay(STEP_POLL_MS)
                            }
                        }
                    }
                }

                AccountScreen.GAME_SETTINGS -> {
                    val uid = samples.accept(frameId, report.cnUid)
                    if (uid == null) {
                        if (samples.attempts >= 6) return SwitchResult.Failed("设置页 UID 读数不稳定，已停止", taps)
                        onStatus("正在复核设置页 UID（${samples.attempts}/6）")
                        delay(STEP_POLL_MS)
                        continue
                    }
                    when (AccountSwitchPolicy.settingsDecision(targetAccount.cnUid, uid, pickedFromList)) {
                        AccountSwitchPolicy.SettingsDecision.RETURN_TO_LOBBY -> {
                            if (!VirtualScreenClient.back()) return SwitchResult.Failed("设置页返回失败，已停止", taps)
                            returningUid = uid
                            returnChecks = 0
                            onStatus("设置页核对完成，正在返回大厅…")
                            delay(AFTER_TAP_MS)
                            continue
                        }
                        AccountSwitchPolicy.SettingsDecision.STOP -> {
                            val err = "设置页 UID 复核不匹配，已停止\n绑定 UID：${targetAccount.cnUid}\n识别 UID：$uid"
                            RunLog.record(RunLog.Kind.SYS, text = err)
                            return SwitchResult.Failed(err, taps)
                        }
                        AccountSwitchPolicy.SettingsDecision.SWITCH -> Unit
                    }
                    val logoutPt = det.target(AccountSwitchPolicy.KEY_LOGOUT)
                    if (logoutPt != null) {
                        if (!guardRetry("settings_logout", lastActionKey, sameActionCount)) {
                            return SwitchResult.Failed("反复点击「退出登录」未弹出确认框", taps)
                        }
                        if (lastActionKey == "settings_logout") sameActionCount++ else {
                            lastActionKey = "settings_logout"
                            sameActionCount = 1
                        }
                        onStatus("设置页 → 点击「退出登录」…")
                        tapHumanized(logoutPt, humanize)
                        taps++
                        delay(AFTER_TAP_MS)
                    } else {
                        delay(STEP_POLL_MS)
                    }
                }

                AccountScreen.LOGOUT_CONFIRM -> {
                    val confirmPt = det.target(AccountSwitchPolicy.KEY_CONFIRM)
                    if (confirmPt != null) {
                        if (!guardRetry("logout_confirm", lastActionKey, sameActionCount)) {
                            return SwitchResult.Failed("反复点击「确认退出」未返回登录页", taps)
                        }
                        if (lastActionKey == "logout_confirm") sameActionCount++ else {
                            lastActionKey = "logout_confirm"
                            sameActionCount = 1
                        }
                        onStatus("确认退出当前账号…")
                        tapHumanized(confirmPt, humanize)
                        taps++

                        pickedFromList = false
                        delay(1800L)
                    } else {
                        delay(STEP_POLL_MS)
                    }
                }

                AccountScreen.LOGIN_PAGE -> {
                    // 回到登录页（含 QQ 二次授权异常回弹）时重置选号标记，确保重点「QQ登录」后一定再走「切换账号」
                    pickedFromList = false

                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    if (report.loginTransientNotice) {
                        window.observeLoading(true)
                        if (++loginNoticeWaits > 12) {
                            return SwitchResult.Failed("登录页持续提示超时或繁忙，请稍后再试", taps)
                        }
                        val cooldown = AccountSwitchPolicy.loginQqRetryCooldownMs(sameActionCount, transientNoticeSeen = true)
                        loginRetryAllowedAtMs = maxOf(loginRetryAllowedAtMs, nowMs + cooldown)
                        onStatus("检测到登录超时/繁忙提示，冷静等待 ${cooldown / 1000} 秒…")
                        RunLog.record(RunLog.Kind.ACT, text = "⏳ 登录页检测到超时/繁忙提示，暂停点击冷却 ${cooldown / 1000}s")
                        delay(STEP_POLL_MS)
                        continue
                    }

                    if (nowMs < loginRetryAllowedAtMs) {
                        window.observeLoading(true)
                        val waitSec = ((loginRetryAllowedAtMs - nowMs + 999L) / 1000L).coerceAtLeast(1L)
                        onStatus("等待 QQ 授权响应中（${waitSec}s 后可重试）…")
                        delay(STEP_POLL_MS)
                        continue
                    }

                    val isChecked = report.agreementChecked ?: true
                    val checkboxPt = det.target(AccountSwitchPolicy.KEY_AGREEMENT_CHECKBOX)
                    val qqBtnPt = det.target(AccountSwitchPolicy.KEY_QQ_LOGIN)

                    if (!isChecked && checkboxPt != null) {
                        if (!guardRetry("login_checkbox", lastActionKey, sameActionCount)) {
                            return SwitchResult.Failed("协议复选框反复点击未勾选成功", taps)
                        }
                        if (lastActionKey == "login_checkbox") sameActionCount++ else {
                            lastActionKey = "login_checkbox"
                            sameActionCount = 1
                        }
                        onStatus("登录页：勾选用户协议…")
                        tapHumanized(checkboxPt, humanize)
                        taps++
                        delay(700L)
                    } else if (qqBtnPt != null) {
                        if (!guardRetry("login_qq", lastActionKey, sameActionCount)) {
                            return SwitchResult.Failed("反复点击「QQ登录」未拉起 QQ 授权窗", taps)
                        }
                        if (lastActionKey == "login_qq") sameActionCount++ else {
                            lastActionKey = "login_qq"
                            sameActionCount = 1
                        }
                        val cooldown = AccountSwitchPolicy.loginQqRetryCooldownMs(sameActionCount, transientNoticeSeen = false)
                        if (sameActionCount >= 2) window.observeLoading(true)
                        onStatus(if (sameActionCount == 1) "登录页：点击「QQ登录」…" else "登录页：重试点击「QQ登录」（第 $sameActionCount 次）…")
                        val tapped = tapHumanized(qqBtnPt, humanize)
                        if (tapped) {
                            taps++
                            val tapEndMs = android.os.SystemClock.elapsedRealtime()
                            lastLoginQqTapAtMs = tapEndMs
                            loginRetryAllowedAtMs = tapEndMs + cooldown
                        }
                        delay(1200L)
                    } else {
                        delay(STEP_POLL_MS)
                    }
                }

                AccountScreen.QQ_AUTH_CONFIRM -> {
                    val targetPt = if (pickedFromList) {
                        det.target(AccountSwitchPolicy.KEY_AGREE)
                    } else {
                        det.target(AccountSwitchPolicy.KEY_SWITCH_ACCOUNT)
                    }
                    val actionKey = if (pickedFromList) "qq_agree" else "qq_switch_account"
                    if (targetPt != null) {
                        if (!guardRetry(actionKey, lastActionKey, sameActionCount)) {
                            return SwitchResult.Failed("QQ 授权页操作（$actionKey）反复无响应", taps)
                        }
                        if (lastActionKey == actionKey) sameActionCount++ else {
                            lastActionKey = actionKey
                            sameActionCount = 1
                        }
                        val relayPrefix = if (frameOnMainRelay) "主屏 QQ 接力 → " else "QQ 授权页 → "
                        onStatus(if (pickedFromList) "${relayPrefix}点击「同意」…" else "${relayPrefix}点击「切换账号」…")
                        tapHumanized(targetPt, humanize, onMainRelay = frameOnMainRelay)
                        taps++
                        delay(if (pickedFromList) 1800L else 1200L)
                    } else {
                        delay(STEP_POLL_MS)
                    }
                }

                AccountScreen.QQ_ACCOUNT_PICKER -> {
                    val hit = AccountSwitchPolicy.findTargetQqAccount(report.qqAccounts, targetAccount.qqNumber)
                    if (hit != null) {
                        if (!guardRetry("qq_pick_${targetAccount.qqNumber}", lastActionKey, sameActionCount)) {
                            return SwitchResult.Failed("反复点击目标 QQ 账号未切换成功", taps)
                        }
                        val key = "qq_pick_${targetAccount.qqNumber}"
                        if (lastActionKey == key) sameActionCount++ else {
                            lastActionKey = key
                            sameActionCount = 1
                        }
                        onStatus(if (frameOnMainRelay) "主屏 QQ 接力：命中 QQ $maskedQq → 安全点选…" else "账号列表命中 QQ $maskedQq → 安全点选…")
                        RunLog.record(RunLog.Kind.ACT, text = "🎯 ${if (frameOnMainRelay) "主屏接力 " else ""}账号列表命中 QQ $maskedQq（安全区点击，避开右侧×）")
                        val tapped = tapHumanized(hit.tapPoint, humanize, onMainRelay = frameOnMainRelay)
                        if (tapped) {
                            taps++
                            // A different login can display the very same event poster again.
                            if (!pickedFromList) events = com.xiaoti.auto.automation.EventPopup()
                            pickedFromList = true
                        }
                        delay(1200L)
                    } else {
                        // 当前屏幕未见目标 QQ，稍等重扫或提示未登录
                        sameActionCount++
                        if (sameActionCount >= 4) {
                            val err = "QQ 账号列表未找到目标 QQ $maskedQq（请先在手机 QQ 添加该账号登录态）"
                            RunLog.record(RunLog.Kind.SYS, text = "❌ $err")
                            return SwitchResult.Failed(err, taps)
                        }
                        delay(STEP_POLL_MS)
                    }
                }

                AccountScreen.QQ_SECONDARY_AUTH -> {
                    val agreePt = det.target(AccountSwitchPolicy.KEY_AGREE)
                    if (agreePt != null) {
                        if (!guardRetry("qq_secondary_agree", lastActionKey, sameActionCount)) {
                            return SwitchResult.Failed("QQ 二次授权页点击「同意」未响应", taps)
                        }
                        if (lastActionKey == "qq_secondary_agree") sameActionCount++ else {
                            lastActionKey = "qq_secondary_agree"
                            sameActionCount = 1
                        }
                        onStatus(if (frameOnMainRelay) "主屏 QQ 接力：二次授权 → 点击「同意」…" else "QQ 二次授权页 → 点击「同意」…")
                        tapHumanized(agreePt, humanize, onMainRelay = frameOnMainRelay)
                        taps++
                        delay(1800L)
                    } else {
                        delay(STEP_POLL_MS)
                    }
                }

                AccountScreen.UNKNOWN -> {
                    val back = det.target(AccountSwitchPolicy.KEY_BACK_TO_LOBBY)
                    if (back != null) {
                        val key = "back:${det.detail}"
                        if (lastActionKey != key) sameActionCount = 0
                        if (++sameActionCount > 3) return SwitchResult.Failed("未能离开${det.detail}", taps)
                        lastActionKey = key
                        onStatus("从${det.detail}返回大厅")
                        tapHumanized(back, humanize)
                        taps++
                        delay(AFTER_TAP_MS)
                        continue
                    }
                    val close = det.target(AccountSwitchPolicy.KEY_CLOSE_EVENT)
                    if (close != null) {
                        onStatus("关闭活动弹窗后核对账号")
                        RunLog.record(RunLog.Kind.ACT, text = "连续两帧确认活动弹窗，点击右上角关闭")
                        tapHumanized(close, humanize)
                        taps++
                        delay(AFTER_TAP_MS)
                        continue
                    }
                    val enter = det.target(AccountSwitchPolicy.KEY_ENTER_HAZARD)
                    if (enter != null) {
                        if (lastActionKey != "hazard") sameActionCount = 0
                        if (++sameActionCount > 3) return SwitchResult.Failed("未能进入烽火地带", taps)
                        lastActionKey = "hazard"
                        onStatus("模式选择页 → 前往游玩")
                        tapHumanized(enter, humanize)
                        taps++
                        delay(AFTER_TAP_MS)
                    }
                    delay(STEP_POLL_MS)
                }
            }
        }
        return SwitchResult.Failed("已手动停止切号", taps)
    }

    private fun guardRetry(actionKey: String, lastKey: String, count: Int): Boolean =
        !(actionKey == lastKey && count >= MAX_SAME_ACTION_RETRY)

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

    private fun acquireFrameBitmap(): Pair<Long, Bitmap>? {
        VirtualScreenClient.grabNumberedFrame()?.let { return it }
        val jpeg = VirtualScreenClient.grabFrameForOcr() ?: return null
        if (jpeg.isEmpty()) return null
        return runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()?.let {
            // 远端截图无帧序号，重复 JPEG 不计作下一帧。
            (Long.MIN_VALUE + jpeg.contentHashCode().toUInt().toLong()) to it
        }
    }
}
