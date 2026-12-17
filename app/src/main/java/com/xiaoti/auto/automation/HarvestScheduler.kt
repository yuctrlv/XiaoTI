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
 * - 任务完成后按设定间隔（1~24 小时）自动预约下一次收菜；
 * - 若下一次时间落在免打扰时段，自动顺延到免打扰结束整点；
 * - 到点后由前台服务在虚拟副屏拉起目标游戏执行，不打断主屏使用。
 */
object HarvestScheduler {

    private const val TAG = "XiaoTi-Schedule"
    const val ACTION_HARVEST_ALARM = "com.xiaoti.auto.ACTION_HARVEST_ALARM"
    private const val REQ_CODE = 202612

    /** 纯计算：给出下一次触发时间戳（含免打扰顺延逻辑） */
    fun computeNextTriggerMs(
        nowMs: Long,
        intervalHours: Int,
        quietEnabled: Boolean,
        quietStartHour: Int,
        quietEndHour: Int,
    ): Long {
        val hours = intervalHours.coerceIn(1, 24)
        val raw = nowMs + hours * 3600_000L
        return applyQuietHoursIfNeeded(raw, quietEnabled, quietStartHour, quietEndHour)
    }

    /** 若目标时间戳落在免打扰时段，自动顺延到免打扰结束整点 */
    fun applyQuietHoursIfNeeded(
        targetMs: Long,
        quietEnabled: Boolean,
        quietStartHour: Int,
        quietEndHour: Int,
    ): Long {
        if (!quietEnabled || quietStartHour == quietEndHour) return targetMs

        val cal = Calendar.getInstance().apply { timeInMillis = targetMs }
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val inQuiet = if (quietStartHour < quietEndHour) {
            h in quietStartHour until quietEndHour
        } else {
            // 跨午夜（例如 23:00 ~ 08:00）
            h >= quietStartHour || h < quietEndHour
        }
        if (inQuiet) {
            if (quietStartHour > quietEndHour && h >= quietStartHour) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            cal.set(Calendar.HOUR_OF_DAY, quietEndHour)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
        return targetMs
    }

    /** 按精确时间戳预约下一次定时收菜（独立运行态存储，绝不污染静态规则文件） */
    fun scheduleAtExactMs(
        context: Context,
        triggerMs: Long,
        source: String = "定时循环",
    ): Long {
        val settings = AppSettings.load(context)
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
            .putBoolean("overdue_pending", false)
            .putString("last_source", source)
            .apply()
        AppSettings.save(context, settings.copy(scheduleEnabled = true, scheduleNextTriggerMs = triggerMs))
        RunLog.record(RunLog.Kind.SYS, text = "已预约下次定时收菜（$source）：${formatTriggerTime(triggerMs)}")
        return triggerMs
    }

    /** 预约下一次定时收菜并保存时间戳 */
    fun scheduleNext(context: Context, settings: AppSettings.Snapshot = AppSettings.load(context)): Long {
        val triggerMs = computeNextTriggerMs(
            nowMs = System.currentTimeMillis(),
            intervalHours = settings.scheduleIntervalHours,
            quietEnabled = settings.quietHoursEnabled,
            quietStartHour = settings.quietStartHour,
            quietEndHour = settings.quietEndHour,
        )
        return scheduleAtExactMs(context, triggerMs, source = "固定间隔 ${settings.scheduleIntervalHours}h")
    }

    /** 取消定时收菜预约 */
    fun cancel(context: Context, settings: AppSettings.Snapshot = AppSettings.load(context)) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        am?.cancel(alarmPendingIntent(context))
        runtimePrefs(context).edit().putLong("next_trigger_ms", 0L).putBoolean("overdue_pending", false).apply()
        AppSettings.save(context, settings.copy(scheduleEnabled = false, scheduleNextTriggerMs = 0L))
        RunLog.record(RunLog.Kind.SYS, text = "已取消定时收菜预约")
    }

    fun setOverduePending(context: Context, pending: Boolean) {
        runtimePrefs(context).edit().putBoolean("overdue_pending", pending).apply()
    }

    fun clearOverdue(context: Context) {
        runtimePrefs(context).edit().putBoolean("overdue_pending", false).apply()
    }

    fun isOverdueNeedCatchUp(context: Context): Boolean {
        if (AutomationRunner.isRunning()) return false
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) return false
        val rp = runtimePrefs(context)
        if (rp.getBoolean("overdue_pending", false)) return true
        val settings = AppSettings.load(context)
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
}

class HarvestAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val settings = AppSettings.load(context)
        RunLog.init(context, settings.runLog)

        if (action == Intent.ACTION_BOOT_COMPLETED) {
            if (settings.scheduleEnabled && settings.scheduleNextTriggerMs > System.currentTimeMillis()) {
                HarvestScheduler.scheduleAtExactMs(context, settings.scheduleNextTriggerMs, source = "开机恢复预约")
            } else if (settings.scheduleEnabled && settings.scheduleNextTriggerMs > 0L) {
                HarvestScheduler.setOverduePending(context, true)
            }
            return
        }

        if (action != HarvestScheduler.ACTION_HARVEST_ALARM) return
        if (!settings.scheduleEnabled) return

        val svc = Intent(context, HarvestForegroundService::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        }.onFailure { e ->
            Log.e("XiaoTi-Schedule", "拉起定时收菜前台服务失败", e)
            HarvestScheduler.setOverduePending(context, true)
            RunLog.record(RunLog.Kind.SYS, text = "⏰ 定时闹钟拉起后台服务被系统拦截（${e.javaClass.simpleName}），已挂起等待解锁/打开 App 补跑")
            AlertNotifier.notify(context, "sched_blocked", "定时收菜被系统拦截", "请点进小替立即补跑，并检查系统自启动/电池白名单")
        }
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
        startForeground(NOTIF_ID, buildNotification("正在准备定时收菜…"))
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XiaoTi:HarvestLock")
        runCatching { wakeLock?.acquire(16 * 60_000L) }
        scope.launch {
            try {
                runScheduledHarvest()
            } finally {
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runScheduledHarvest() {
        val ctx = applicationContext
        val settings = AppSettings.load(ctx)
        RunLog.init(ctx, settings.runLog)
        com.xiaoti.auto.profit.ProfitRepository.init(ctx)
        if (!settings.scheduleEnabled) return

        // 1. 锁屏防呆：锁屏状态下部分机型禁止后台拉起副屏，挂起等待解锁桌面后自动补跑
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            HarvestScheduler.setOverduePending(ctx, true)
            RunLog.record(RunLog.Kind.SYS, text = "⏰ 到点时处于锁屏状态，已挂起等待解锁桌面后自动补跑")
            AlertNotifier.notify(ctx, "sched_locked", "定时收菜等待解锁补跑", "到点时手机处于锁屏状态，解锁进入桌面后将自动补跑")
            return
        }

        // 2. 电量防呆：低于 20% 且未在充电时跳过本次
        val (pct, charging) = batteryStatus(ctx)
        if (pct in 0..19 && !charging) {
            RunLog.record(RunLog.Kind.SYS, text = "电量仅 $pct% 且未充电，跳过本次定时收菜")
            AlertNotifier.notify(ctx, "sched_battery", "跳过本次定时收菜", "手机电量仅 $pct%（未充电），已自动顺延至下一周期")
            HarvestScheduler.scheduleNext(ctx, settings)
            return
        }

        // 2. 加载目标应用
        val apps = AppStore.loadAll(ctx)
        val savedPkg = RunTargetStore.load(ctx)
        val profile = apps.firstOrNull { it.packageName == savedPkg }
            ?: apps.firstOrNull { it.packageName == "com.tencent.tmgp.dfm" }
            ?: apps.firstOrNull()
        if (profile == null || profile.enabledTasks.isEmpty()) {
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜取消：尚未配置可执行的应用规则")
            HarvestScheduler.scheduleNext(ctx, settings)
            return
        }

        // 3. 初始化 Shizuku 并连接副屏
        ShizukuGate.init()
        ShizukuGate.refresh()
        VirtualScreenClient.init(ctx)
        delay(600)
        if (!VirtualScreenClient.bind()) {
            HarvestScheduler.setOverduePending(ctx, true)
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜受限：Shizuku 服务未就绪，已挂起等待解锁补跑")
            AlertNotifier.notify(ctx, "sched_shizuku", "定时收菜未启动", "Shizuku 尚未就绪，解锁后可自动补跑")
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
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜受限：UserService 5 秒内未连上，已挂起等待解锁补跑")
            AlertNotifier.notify(ctx, "sched_shizuku", "定时收菜未启动", "副屏服务连接超时，解锁后可自动补跑")
            return
        }

        val cfg = VirtualDisplayConfig.load(ctx)
        if (!VirtualScreenClient.state.value.let { it.connected && it.displayId >= 0 }) {
            VirtualScreenClient.createDisplay(cfg.width, cfg.height, cfg.densityDpi)
            delay(1000)
        }
        VirtualScreenClient.launchPackage(profile.packageName)
        delay(1200)

        RunLog.record(RunLog.Kind.SYS, text = "定时收菜已自动在副屏启动「${profile.title}」")
        AutomationRunner.start(
            scope = scope,
            profile = profile.copy(threshold = settings.threshold),
            context = ctx,
            timeoutSec = settings.frameTimeout,
            retryCap = settings.maxRetry,
            unattended = true,
        )

        // 等待本次任务结束（上限 15 分钟防无限挂起）
        val deadline = System.currentTimeMillis() + 15 * 60_000L
        while (AutomationRunner.isRunning() && System.currentTimeMillis() < deadline) {
            delay(2000)
        }
        if (AutomationRunner.isRunning()) {
            AutomationRunner.stop()
            RunLog.record(RunLog.Kind.SYS, text = "定时收菜达到 15 分钟上限，已自动停止")
        }

        if (settings.killOnClose && !settings.closeSessionOnSuccess) {
            VirtualScreenClient.destroyDisplayAndStop(profile.packageName)
        }

        val countdownNextMs = AutomationRunner.countdownScheduledTriggerMs()
        val nextMs = if (countdownNextMs > System.currentTimeMillis()) {
            countdownNextMs
        } else {
            HarvestScheduler.scheduleNext(ctx, settings)
        }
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
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "xiaoti_harvest_schedule"
        private const val NOTIF_ID = 3091
    }
}
