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
        val text = raw.replace('：', ':').replace(Regex("""(\d)[-–—](\d)"""), "$1:$2")
        val times = clock.findAll(text).map { it.value }.toList()
        val time = times.singleOrNull() ?: return null
        // OCR 偶尔漏掉一个或两个冒号（如 05:5732 / 055732），按完整时分秒还原。拒绝退化为半截 MM:SS。
        val parts = time.split(':', '.')
        val (hour, min, sec) = when {
            parts.size == 3 -> parts
            parts.size == 1 -> {
                val six = parts[0].takeLast(6)
                listOf(six.substring(0, 2), six.substring(2, 4), six.substring(4, 6))
            }
            parts[1].length == 4 -> listOf(parts[0], parts[1].take(2), parts[1].takeLast(2))
            else -> listOf(parts[0].dropLast(2), parts[0].takeLast(2), parts[1])
        }
        val hVal = hour.takeLast(2).toIntOrNull() ?: return null
        val mVal = min.toIntOrNull() ?: return null
        val sVal = sec.toIntOrNull() ?: return null
        if (hVal >= 24 || mVal >= 60 || sVal >= 60) return null
        val seconds = hVal.toLong() * 3600 + mVal.toLong() * 60 + sVal.toLong()
        if (seconds <= 0L || seconds == previousSeconds) return null
        val elapsed = now - previousAt
        val drop = previousSeconds - seconds
        previousSeconds = seconds
        previousAt = now
        return seconds.takeIf { drop > 0 && elapsed > 0 && kotlin.math.abs(drop * 1000 - elapsed) <= 1500 }
    }

    private companion object {
        val clock = Regex("""(?<!\d)(?:\d{1,3}[:.]\d{2}[:.]\d{2}|\d{1,3}[:.]\d{4}|\d{4,5}[:.]\d{2}|\d{6,7})(?!\d)""")
    }
}
