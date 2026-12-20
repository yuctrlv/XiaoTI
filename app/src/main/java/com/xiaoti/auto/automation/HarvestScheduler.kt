package com.xiaoti.auto.automation

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.xiaoti.auto.MainActivity
import com.xiaoti.auto.R
import com.xiaoti.auto.account.AccountProfilePolicy
import com.xiaoti.auto.account.AccountStore
import com.xiaoti.auto.rules.TemplateMatcher
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.rules.RunTargetStore
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.settings.PrefsCompat
import com.xiaoti.auto.shizuku.ShizukuGate
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 定时自动收菜调度器（基于系统 AlarmManager + 副屏自启前台服务）：
 * - 只按制造倒计时预约，无有效时间时保持开启并等待识别；
 * - 若下一次时间落在免打扰时段，自动顺延到免打扰结束整点；
 * - 到点后由前台服务在虚拟副屏拉起目标游戏执行，不打断主屏使用。
 */
object HarvestScheduler {

    private const val TAG = "XiaoTi-Schedule"
    const val ACTION_HARVEST_ALARM = "com.xiaoti.auto.ACTION_HARVEST_ALARM"
    const val ACTION_HARVEST_RETRY = "com.xiaoti.auto.ACTION_HARVEST_RETRY"
    private const val REQ_CODE = 202612
    private const val RETRY_REQ_CODE = 202613
    private const val MAX_AUTO_RETRIES = 3
    internal const val ALARM_EARLY_TOLERANCE_MS = 30_000L

    private var unlockReceiver: BroadcastReceiver? = null

    fun enable(context: Context) {
        rescheduleFromStoredTimers(context, enabling = true)
    }

    @Synchronized
    fun rescheduleFromStoredTimers(
        context: Context,
        enabling: Boolean = false,
        extraObservedFinishes: List<Long> = emptyList(),
    ): Long {
        val settings = AppSettings.load(context)
        if (!enabling && !settings.scheduleEnabled) return 0L
        val cfg = AccountStore.reload(context)
        val selectedId = AccountStore.selectedHomeAccountId(context)
        val targets = cfg.resolveExecutionTargets(selectedId)
        val policy = AccountStore.wakePolicy(context)
        if (cfg.missingTarget) {
            clearAlarm(context, enabled = true)
            return 0L
        }
        val groups = targets.map { account ->
            AccountStore.loadAccountStations(context, account.id)
                .filter { it.enabled }.map { it.finishAtMs }
        }.toMutableList()
        if (cfg.accounts.isEmpty()) {
            groups.add(settings.dfmStations.filter { it.enabled }.map { it.finishAtMs })
        }
        if (extraObservedFinishes.isNotEmpty() && groups.size == 1) {
            // 单号的现场计时归入同一组；多号已由各账号独立落盘至 AccountStore，避免混成虚拟分组导致提前唤醒。
            groups[0] = groups[0] + extraObservedFinishes
        }
        val now = System.currentTimeMillis()
        val next = AccountProfilePolicy.nextAlarmMsByPolicy(groups, now, policy)
        if (next > 0L) return scheduleAtExactMs(context, next, policy.label, enabling)
        if (!enabling && settings.scheduleNextTriggerMs > now) return settings.scheduleNextTriggerMs
        clearAlarm(context, enabled = true)
        return 0L
    }

    @Synchronized
    fun updateQuietHours(context: Context) {
        val settings = AppSettings.load(context)
        if (!settings.scheduleEnabled) return
        val rp = runtimePrefs(context)
        if (AutomationRunner.isRunning() && settings.scheduleNextTriggerMs <= System.currentTimeMillis()) return
        val original = rp.getLong("original_ms", settings.scheduleNextTriggerMs)
        if (original > 0) scheduleAtExactMs(context, original, rp.getString("last_source", null) ?: "恢复预约")
    }

    @Synchronized
    fun scheduleAtExactMs(
        context: Context,
        originalMs: Long,
        source: String,
        enabling: Boolean = false,
    ): Long {
        val settings = AppSettings.load(context)
        val triggerMs = HarvestTiming.trigger(
            settings.scheduleEnabled, enabling, originalMs, System.currentTimeMillis(),
            settings.quietHoursEnabled, settings.quietStartHour, settings.quietEndHour,
        )
        if (triggerMs == 0L) return 0L
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return 0L
        val pi = alarmPendingIntent(context)
        val showIntent = PendingIntent.getActivity(
            context,
            REQ_CODE + 1,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            // 优先使用 setAlarmClock（系统级闹钟白名单，Doze 休眠也准点唤醒，且合法豁免 Android 14+ 后台拉起前台服务限制）
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, showIntent), pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "系统闹钟通道无权限，降级为普通唤醒闹钟", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
        }
        runtimePrefs(context).edit()
            .putLong("next_trigger_ms", triggerMs)
            .putLong("original_ms", originalMs)
            .putBoolean("overdue_pending", false)
            .putInt("retry_count", 0)
            .putString("last_source", source)
            .apply()
        cancelDelayedRetry(context)
        unregisterUnlockCatchUpListener(context)
        AppSettings.saveSchedule(context, triggerMs)
        RunLog.record(RunLog.Kind.SYS, text = "已预约下次定时收菜（$source）：${formatTriggerTime(triggerMs)}")
        return triggerMs
    }

    // 旧版固定闹钟可能仍在系统中，升级、冷启动及收到旧广播时均检查来源。
    @Synchronized
    fun migrateInterval(context: Context) {
        val source = runtimePrefs(context).getString("last_source", null)
        if (!HarvestTiming.isLegacyInterval(source)) return
        if (AppSettings.load(context).scheduleEnabled) enable(context) else cancel(context)
    }

    @Synchronized
    fun cancel(context: Context) {
        clearAlarm(context, enabled = false)
    }

    /** 仅消费已到期的那一次（允许系统闹钟提前最多 30 秒唤醒），避免旧广播或漏跑弹窗清除更新的预约。 */
    @Synchronized
    fun consumeDue(context: Context): Boolean {
        val cfg = AppSettings.load(context)
        if (!cfg.scheduleEnabled || cfg.scheduleNextTriggerMs !in 1L..(System.currentTimeMillis() + ALARM_EARLY_TOLERANCE_MS)) return false
        clearAlarm(context, enabled = true)
        return true
    }

    /** App 升级覆盖安装或冷启动时确保未来预约已真实挂回系统 AlarmManager（防止系统 pi_cancelled 后无声失效） */
    @Synchronized
    fun ensureAlarmRegistered(context: Context) {
        val settings = AppSettings.load(context)
        if (!settings.scheduleEnabled) return
        val now = System.currentTimeMillis()
        if (settings.scheduleNextTriggerMs > now) {
            updateQuietHours(context)
        } else if (settings.scheduleNextTriggerMs > 0L) {
            setOverduePending(context, true)
        } else {
            rescheduleFromStoredTimers(context)
        }
    }

    private fun clearAlarm(context: Context, enabled: Boolean) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        am?.cancel(alarmPendingIntent(context))
        cancelDelayedRetry(context)
        unregisterUnlockCatchUpListener(context)
        runtimePrefs(context).edit().remove("original_ms").remove("last_source")
            .putLong("next_trigger_ms", 0L).putBoolean("overdue_pending", false).putInt("retry_count", 0).apply()
        AppSettings.saveSchedule(context, 0L, enabled)
        RunLog.record(RunLog.Kind.SYS, text = if (enabled) "等待新的制造倒计时" else "已关闭自动续造")
    }

    @Synchronized
    fun setOverduePending(context: Context, pending: Boolean) {
        runtimePrefs(context).edit().putBoolean("overdue_pending", pending).apply()
        if (pending) {
            registerUnlockCatchUpListener(context)
        } else {
            unregisterUnlockCatchUpListener(context)
            cancelDelayedRetry(context)
        }
    }

    /** 注册动态解锁桌面广播（ACTION_USER_PRESENT），进程存活时一解锁桌面立即自动补跑，无需手动打开 App */
    @Synchronized
    fun registerUnlockCatchUpListener(context: Context) {
        if (unlockReceiver != null) return
        val appCtx = context.applicationContext
        val rx = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                unregisterUnlockCatchUpListener(ctx)
                if (!isOverdueNeedCatchUp(ctx)) return
                RunLog.record(RunLog.Kind.SYS, text = "🔓 检测到解锁桌面，自动拉起挂起的定时收菜补跑…")
                startHarvestService(ctx, "解锁桌面自动补跑")
            }
        }
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(rx, filter)
            }
            unlockReceiver = rx
            Log.i(TAG, "已注册解锁桌面自动补跑监听（ACTION_USER_PRESENT）")
        }.onFailure {
            Log.w(TAG, "注册解锁监听失败：${it.message}")
        }
    }

    @Synchronized
    fun unregisterUnlockCatchUpListener(context: Context) {
        val rx = unlockReceiver ?: return
        unlockReceiver = null
        runCatching { context.applicationContext.unregisterReceiver(rx) }
    }

    /** 锁屏挂起或 Shizuku 冷启动未就绪时预约延迟自动重试（最多 3 次，防进程被杀后漏跑） */
    @Synchronized
    fun scheduleDelayedRetry(context: Context, delayMinutes: Int, reason: String): Boolean {
        val rp = runtimePrefs(context)
        val count = rp.getInt("retry_count", 0)
        if (count >= MAX_AUTO_RETRIES) return false
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        val triggerMs = System.currentTimeMillis() + delayMinutes.coerceIn(1, 30) * 60_000L
        val pi = retryPendingIntent(context)
        val showIntent = PendingIntent.getActivity(
            context,
            RETRY_REQ_CODE + 1,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, showIntent), pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            }
        }.onFailure {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi) }
        }
        rp.edit().putInt("retry_count", count + 1).apply()
        RunLog.record(RunLog.Kind.SYS, text = "🔁 $reason：已预约 ${delayMinutes} 分钟后自动重试（第 ${count + 1}/$MAX_AUTO_RETRIES 次）")
        return true
    }

    @Synchronized
    fun cancelDelayedRetry(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        am?.cancel(retryPendingIntent(context))
    }

    fun startHarvestService(context: Context, triggerLabel: String): Boolean {
        val svc = Intent(context, HarvestForegroundService::class.java)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
            true
        }.onFailure { e ->
            Log.e(TAG, "$triggerLabel 拉起定时收菜前台服务失败", e)
            setOverduePending(context, true)
            RunLog.record(RunLog.Kind.SYS, text = "⏰ $triggerLabel 拉起后台服务被系统拦截（${e.javaClass.simpleName}），已挂起等待解锁/打开 App 补跑")
            AlertNotifier.notify(context, "sched_blocked", "定时收菜被系统拦截", "请点进小替立即补跑，并检查系统自启动/电池白名单")
        }.getOrDefault(false)
    }

    fun isOverdueNeedCatchUp(context: Context): Boolean {
        if (AutomationRunner.isRunning()) return false
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) return false
        val rp = runtimePrefs(context)
        val settings = AppSettings.load(context)
        if (!settings.scheduleEnabled || settings.scheduleNextTriggerMs <= 0L) return false
        if (rp.getBoolean("overdue_pending", false)) return true
        val nextMs = rp.getLong("next_trigger_ms", settings.scheduleNextTriggerMs)
        return settings.scheduleEnabled && nextMs in 1L..(System.currentTimeMillis() - 30_000L)
    }

    private fun runtimePrefs(context: Context) =
        PrefsCompat.open(context, "xiaoti_schedule_runtime", "schedule")

    fun formatTriggerTime(triggerMs: Long): String {
        if (triggerMs <= 0L) return "未预约"
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply { timeInMillis = triggerMs }
        val dayPrefix = when {
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR) -> "今天 "
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) + 1 == target.get(Calendar.DAY_OF_YEAR) -> "明天 "
            else -> SimpleDateFormat("MM-dd ", Locale.getDefault()).format(Date(triggerMs))
        }
        val hm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(triggerMs))
        return dayPrefix + hm
    }

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, HarvestAlarmReceiver::class.java).apply {
            action = ACTION_HARVEST_ALARM
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, REQ_CODE, intent, flags)
    }

    private fun retryPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, HarvestAlarmReceiver::class.java).apply {
            action = ACTION_HARVEST_RETRY
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, RETRY_REQ_CODE, intent, flags)
    }
}

class HarvestAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        HarvestScheduler.migrateInterval(context)
        val settings = AppSettings.load(context)
        RunLog.init(context, settings.runLog)

        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            HarvestScheduler.ensureAlarmRegistered(context)
            return
        }

        if (action != HarvestScheduler.ACTION_HARVEST_ALARM && action != HarvestScheduler.ACTION_HARVEST_RETRY) return
        if (!settings.scheduleEnabled ||
            settings.scheduleNextTriggerMs !in 1L..(System.currentTimeMillis() + HarvestScheduler.ALARM_EARLY_TOLERANCE_MS)
        ) {
            RunLog.record(RunLog.Kind.SYS, text = "⏰ 收到定时广播但当前无到期预约，已忽略")
            return
        }

        val label = if (action == HarvestScheduler.ACTION_HARVEST_RETRY) "定时延迟重试" else "系统闹钟到点唤醒"
        RunLog.record(RunLog.Kind.SYS, text = "⏰ $label，正在拉起后台定时收菜服务…")
        HarvestScheduler.startHarvestService(context, label)
    }
}

/**
 * 定时收菜前台服务：
 * 1. 先检查电量（低于 20% 且未充电则跳过）与 Shizuku 状态；
 * 2. 在虚拟副屏中拉起目标应用并启动 AutomationRunner；
 * 3. 等待任务结束后按设置关闭游戏并自动预约下一次。
 */
class HarvestForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = buildNotification("正在准备定时收菜…")
        val startedFg = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        }.onFailure { e ->
            Log.e("XiaoTi-Schedule", "startForeground 异常（系统限制）", e)
            HarvestScheduler.setOverduePending(applicationContext, true)
            RunLog.record(RunLog.Kind.SYS, text = "⏰ 前台服务启动受限（${e.javaClass.simpleName}），已挂起等待解锁补跑")
        }.getOrDefault(false)
        if (!startedFg) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 防止解锁广播与延迟重试同时拉起两个并发协程，后启动的提前退出误停正在执行的前台服务
        if (!activeRun.compareAndSet(false, true)) {
            Log.i("XiaoTi-Schedule", "定时收菜服务已在运行，合并忽略重复拉起")
            return START_NOT_STICKY
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XiaoTi:HarvestLock")
        runCatching { wakeLock?.acquire(16 * 60_000L) }
        scope.launch {
            try {
                runScheduledHarvest()
            } finally {
                activeRun.set(false)
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runScheduledHarvest() {
        val ctx = applicationContext
        val settings = AppSettings.load(ctx)
        RunLog.init(ctx, settings.runLog)
        com.xiaoti.auto.profit.ProfitRepository.init(ctx)
        if (!settings.scheduleEnabled ||
            settings.scheduleNextTriggerMs !in 1L..(System.currentTimeMillis() + HarvestScheduler.ALARM_EARLY_TOLERANCE_MS)
        ) return
        if (AutomationRunner.isRunning()) {
            HarvestScheduler.consumeDue(ctx)
            return
        }

        if (com.xiaoti.auto.account.AccountStore.reload(ctx).missingTarget) {
            HarvestScheduler.consumeDue(ctx)
            RunLog.record(RunLog.Kind.SYS, text = "未勾选轮换账号，已跳过定时任务")
            return
        }

        // 1. 锁屏防呆：锁屏状态下部分机型（以及主屏直跑模式）无法操作界面，挂起并注册解锁监听 + 延迟重试
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            HarvestScheduler.setOverduePending(ctx, true)
            HarvestScheduler.scheduleDelayedRetry(ctx, delayMinutes = 10, reason = "到点锁屏挂起")
            val lockNote = if (settings.isMainDisplayMode) {
                "主屏直跑模式下锁屏无法操作，解锁进入桌面后将自动补跑"
            } else {
                "到点时手机处于锁屏状态，解锁进入桌面后将自动补跑"
            }
            RunLog.record(RunLog.Kind.SYS, text = "⏰ $lockNote")
            AlertNotifier.notify(ctx, "sched_locked", "定时收菜等待解锁补跑", lockNote)
            return
        }

        // 2. 电量防呆：低于 20% 且未在充电时跳过本次
        val (pct, charging) = batteryStatus(ctx)
        if (pct in 0..19 && !charging) {
            RunLog.record(RunLog.Kind.SYS, text = "电量仅 $pct% 且未充电，跳过本次定时收菜")
            AlertNotifier.notify(ctx, "sched_battery", "跳过本次定时收菜", "手机电量仅 $pct%（未充电），本次未执行，请充电后手动运行")
            HarvestScheduler.consumeDue(ctx)
            return
        }

        EventPopupTemplate.init(ctx)
        TemplateMatcher.init(ctx)

        // 2. 加载目标应用
        val apps = AppStore.loadAll(ctx)
        val savedPkg = RunTargetStore.load(ctx)
        val profile = apps.firstOrNull { it.packageName == savedPkg }
            ?: apps.firstOrNull { it.packageName == "com.tencent.tmgp.dfm" }
            ?: apps.firstOrNull()
        if (profile == null || profile.enabledTasks.isEmpty()) {
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜取消：尚未配置可执行的应用规则")
            HarvestScheduler.consumeDue(ctx)
            return
        }

        // 3. 初始化 Shizuku 并轮询等待 Binder 就绪（后台冷启动最多等 5 秒，避免 600ms 过早放弃）
        ShizukuGate.init()
        VirtualScreenClient.init(ctx)
        var bindStarted = false
        var binderWaitMs = 0L
        while (binderWaitMs < 5_000L) {
            ShizukuGate.refresh()
            if (VirtualScreenClient.bind()) {
                bindStarted = true
                break
            }
            delay(250)
            binderWaitMs += 250
        }
        if (!bindStarted) {
            HarvestScheduler.setOverduePending(ctx, true)
            HarvestScheduler.scheduleDelayedRetry(ctx, delayMinutes = 3, reason = "Shizuku 未就绪")
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜受限：Shizuku 服务 5 秒内未就绪，已挂起等待自动重试或解锁补跑")
            AlertNotifier.notify(ctx, "sched_shizuku", "定时收菜未启动", "Shizuku 尚未就绪（若无线调试休眠断网请检查），稍后将自动重试")
            return
        }
        // 轮询等待 UserService 真正连接就绪（最多 5 秒），防止冷启动连接较慢导致建屏落空
        var waitedMs = 0L
        while (!VirtualScreenClient.state.value.connected && waitedMs < 5_000L) {
            delay(200)
            waitedMs += 200
        }
        if (!VirtualScreenClient.state.value.connected) {
            HarvestScheduler.setOverduePending(ctx, true)
            HarvestScheduler.scheduleDelayedRetry(ctx, delayMinutes = 3, reason = "UserService 连接超时")
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜受限：UserService 5 秒内未连上，已挂起等待自动重试或解锁补跑")
            AlertNotifier.notify(ctx, "sched_shizuku", "定时收菜未启动", "后台服务连接超时，稍后将自动重试或解锁后补跑")
            return
        }

        if (AutomationRunner.isRunning() || !HarvestScheduler.consumeDue(ctx)) return
        // 先获得执行权，再创建副屏。超时只能停止本次调度持有的任务。
        val scheduled = AutomationRunner.start(
            scope = scope,
            profile = profile.copy(threshold = settings.threshold),
            context = ctx,
            timeoutSec = settings.frameTimeout,
            retryCap = settings.maxRetry,
            selectedAccountId = AccountStore.selectedHomeAccountId(ctx),
            respectWakePolicy = true,
            prepareDisplay = {
                val mainMode = AppSettings.load(ctx).isMainDisplayMode
                val st = VirtualScreenClient.state.value
                if (!(st.connected && st.displayId >= 0 && st.isMainDisplay == mainMode)) {
                    check(VirtualScreenClient.prepareForRun(ctx) >= 0) {
                        if (mainMode) "定时准备主屏模式失败" else "定时创建副屏失败"
                    }
                    delay(if (mainMode) 350 else 1000)
                }
                check(VirtualScreenClient.state.value.displayId >= 0 && VirtualScreenClient.launchPackage(profile.packageName)) {
                    "定时启动游戏失败"
                }
                delay(1200)
                RunLog.record(RunLog.Kind.SYS, text = "已在${if (mainMode) "主屏" else "副屏"}启动「${profile.title}」")
            },
        ) ?: return

        val deadline = android.os.SystemClock.elapsedRealtime() + 15 * 60_000L
        while (scheduled.isActive && android.os.SystemClock.elapsedRealtime() < deadline) delay(2000)
        if (scheduled.isActive) {
            if (AutomationRunner.state.value.needsUser) return
            AutomationRunner.stopIfOwner(scheduled)
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜达到 15 分钟上限，已自动停止")
        }
        if (AutomationRunner.isRunning()) return

        val updated = AppSettings.load(ctx)
        if (!updated.scheduleEnabled) return
        val nextMs = if (updated.scheduleNextTriggerMs <= System.currentTimeMillis()) {
            HarvestScheduler.rescheduleFromStoredTimers(ctx)
        } else updated.scheduleNextTriggerMs
        val result = AutomationRunner.state.value
        AlertNotifier.notify(
            ctx,
            "sched_done",
            "定时收菜已结束",
            "「${profile.title}」${result.detail}，下次预约：${HarvestScheduler.formatTriggerTime(nextMs)}",
        )
    }

    private fun batteryStatus(context: Context): Pair<Int, Boolean> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return 100 to true
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0) (level * 100) / scale else 100
        return pct to charging
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "定时收菜后台执行", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("小替 · 定时收菜")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification_cat)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        activeRun.set(false)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "xiaoti_harvest_schedule"
        private const val NOTIF_ID = 3091
        private val activeRun = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}
