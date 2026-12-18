package com.xiaoti.auto.automation

/** 一个步骤一只单调时钟。只有换步骤或用户恢复才重新计时。 */
class RecognitionWindow {
    private var key: String? = null
    private var started = 0L
    private var loading = false
    private var searched = false

    fun begin(id: String, now: Long) {
        if (id == key) return
        key = id
        started = now
        loading = false
        searched = false
    }

    fun reset() { key = null }
    fun observeLoading(value: Boolean) {
        if (value) loading = true
    }
    fun elapsed(now: Long) = (now - started).coerceAtLeast(0L)
    fun limitSeconds(step: Int, setting: Int): Int {
        if (loading) return 60
        val normal = if (setting <= 0) 15 else setting.coerceAtMost(15)
        return if (step > 0) minOf(step, normal) else normal
    }
    fun remaining(now: Long, step: Int, setting: Int) =
        (limitSeconds(step, setting) * 1000L - elapsed(now)).coerceAtLeast(0L)

    fun claimSearch(enabled: Boolean, onList: Boolean): Boolean {
        if (!enabled || !onList || searched) return false
        searched = true
        return true
    }
}
