package com.xiaoti.auto.automation

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * 只负责「发一条通知」这件事。
 * 什么时候发、发什么字，全在规则里写（用户自己定），这里不预设任何场景。
 */
object AlertNotifier {

    private const val TAG = "XiaoTi-Alert"
    private const val CHANNEL = "xiaoti_alert"
    private const val ID = 1001

    /** 同一个 key 在 cooldown 内不重复响 */
    private val lastAt = mutableMapOf<String, Long>()

    fun notify(
        context: Context,
        key: String,
        title: String,
        message: String,
        cooldownMs: Long = 10_000,
        incidentId: Long = 0,
    ) {
        val now = System.currentTimeMillis()
        val prev = lastAt[key] ?: 0L
        if (now - prev < cooldownMs) return
        lastAt[key] = now

        Log.i(TAG, "🔔 $title：$message")
        ensureChannel(context)

        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pi = launch?.let {
            PendingIntent.getActivity(
                context, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .apply {
                if (incidentId != 0L) {
                    fun action(retry: Boolean): PendingIntent {
                        val i = android.content.Intent(context, IncidentReceiver::class.java)
                            .putExtra("incident", incidentId).putExtra("retry", retry)
                        return PendingIntent.getBroadcast(context, if (retry) 401 else 402, i,
                            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    }
                    addAction(0, "查看现场", pi)
                    addAction(0, "继续执行", action(true))
                    addAction(0, "结束任务", action(false))
                }
            }
            .build()

        // 能不能发通知：Android 13 起要 POST_NOTIFICATIONS 运行时权限，
        // 没授权时 notify() 会抛 SecurityException。权限检查和 notify 必须在同一个
        // 方法里直接写，lint 的 MissingPermission 只认本方法内的 checkSelfPermission
        // （以前藏在 canPost() 里它看不到，所以报错）；try/catch 再兜一层机型差异。
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        try {
            NotificationManagerCompat.from(context).notify(ID, n)
        } catch (e: SecurityException) {
            Log.w(TAG, "通知发不出去（可能没给权限）", e)
        }
    }

    fun clear(context: Context) {
        NotificationManagerCompat.from(context).cancel(ID)
        lastAt.clear()
    }

    private fun ensureChannel(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL) != null) return
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL, "规则提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "规则里写了「提醒」的那一刻"
            }
        )
    }
}

class IncidentReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        AutomationRunner.handleIncident(intent.getLongExtra("incident", 0), intent.getBooleanExtra("retry", false))
    }
}
