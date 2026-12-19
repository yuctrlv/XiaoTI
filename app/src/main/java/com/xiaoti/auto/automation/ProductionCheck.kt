package com.xiaoti.auto.automation

/** 只接受目标卡片上真实走动的时钟。价格、弹药口径和冻结帧都不能作为开工凭据。 */
class ProductionCheck(val station: String) {
    private var previousSeconds = 0L
    private var previousAt = 0L
    private var returned = false

    fun takeBackAction(visibleStation: String?, overview: Boolean): Boolean {
        if (returned || overview || visibleStation != station) return false
        returned = true
        return true
    }

    fun resetSamples() {
        previousSeconds = 0L
        previousAt = 0L
    }

    fun observe(card: String, raw: String, now: Long): Long? {
        if (card != station) return null
        val text = raw.replace('：', ':')
        val times = clock.findAll(text).map { it.value }.toList()
        val time = times.singleOrNull() ?: return null
        // OCR 偶尔漏掉一个冒号，按完整时分秒还原。拒绝退化为半截 MM:SS。
        val parts = time.split(':', '.')
        val (hour, min, sec) = when {
            parts.size == 3 -> parts
            parts[1].length == 4 -> listOf(parts[0], parts[1].take(2), parts[1].takeLast(2))
            else -> listOf(parts[0].dropLast(2), parts[0].takeLast(2), parts[1])
        }
        if (min.toInt() >= 60 || sec.toInt() >= 60) return null
        val seconds = hour.takeLast(2).toLong() * 3600 + min.toLong() * 60 + sec.toLong()
        if (seconds <= 0L || seconds == previousSeconds) return null
        val elapsed = now - previousAt
        val drop = previousSeconds - seconds
        previousSeconds = seconds
        previousAt = now
        return seconds.takeIf { drop > 0 && elapsed > 0 && kotlin.math.abs(drop * 1000 - elapsed) <= 1500 }
    }

    private companion object {
        val clock = Regex("""(?<!\d)(?:\d{1,3}[:.]\d{2}[:.]\d{2}|\d{1,3}:\d{4}|\d{4,5}:\d{2})(?!\d)""")
    }
}
