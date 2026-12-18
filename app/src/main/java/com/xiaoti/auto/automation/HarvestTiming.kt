package com.xiaoti.auto.automation

import java.util.Calendar

object HarvestTiming {
    fun isLegacyInterval(source: String?): Boolean =
        source == "备用间隔" || source?.startsWith("固定间隔") == true

    fun trigger(
        enabled: Boolean, enabling: Boolean, original: Long, now: Long,
        quiet: Boolean, start: Int, end: Int,
    ): Long {
        if (original <= 0L || (!enabled && !enabling)) return 0L
        return applyQuietHoursIfNeeded(maxOf(original, now), quiet, start, end)
    }

    /** 若目标时间戳落在免打扰时段，自动顺延到免打扰结束整点 */
    private fun applyQuietHoursIfNeeded(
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
}
