package com.xiaoti.auto.rules

import com.xiaoti.auto.ocr.OcrEngine

/** 模糊匹配：OCR 常把「前往游玩」认成「前住游玩」，用精确相等就废了 */
object Similarity {

    /** 编辑距离：把 a 改成 b 最少要动几个字。同长度时等价于「有几个字不一样」 */
    fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val t = prev
            prev = cur
            cur = t
        }
        return prev[b.length]
    }

    /** 相似度 0~1。1 表示一模一样，0 表示毫不相干 */
    fun ratio(a: String, b: String): Float {
        if (a.isEmpty() && b.isEmpty()) return 1f
        val d = editDistance(a, b)
        return 1f - d.toFloat() / maxOf(a.length, b.length)
    }

    /**
     * 目标词在一整行里找最像的一段。
     * 先看是不是直接包含（那算满分），再滑窗比。
     */
    fun best(target: String, line: String): Float {
        val t = target.trim().lowercase()
        val l = line.trim().lowercase()
        if (t.isEmpty() || l.isEmpty()) return 0f
        if (l.contains(t)) return 1f
        // 去空格二次包含匹配：防止 OCR 把 "7.62x51mm M62" 拆成 "7.62x51 mm M62" 漏判
        val tNoSp = t.replace(" ", "")
        val lNoSp = l.replace(" ", "")
        if (tNoSp.isNotEmpty() && lNoSp.contains(tNoSp)) return 1f
        // OCR 常见 0/o 字形混淆容错（如 H09 <-> HO9、OE2 <-> 0E2、RK-0 <-> RK-O）
        val tNorm = tNoSp.replace('0', 'o')
        val lNorm = lNoSp.replace('0', 'o')
        if (tNorm.isNotEmpty() && lNorm.contains(tNorm)) return 0.96f
        if (lNorm.length <= tNorm.length) return ratio(tNorm, lNorm)

        var best = 0f
        val w = tNorm.length
        var i = 0
        while (i + w <= lNorm.length) {
            val r = ratio(tNorm, lNorm.substring(i, i + w))
            if (r > best) best = r
            if (best >= 1f) return 1f
            i++
        }
        return best
    }

    /**
     * 短词放宽阈值。
     * 两个字的词只要错一个就只剩 0.5，按 0.7 永远过不了；
     * 四个字的词错一个还有 0.75，所以长短不能一个标准。
     */
    fun threshold(base: Float, target: String): Float {
        val n = target.trim().length
        val relaxed = when {
            n <= 1 -> base - 0.30f
            n == 2 -> base - 0.20f
            n == 3 -> base - 0.10f
            else -> base
        }
        return relaxed.coerceIn(0.40f, 0.95f)
    }

    // 方案 A：保留原版模糊匹配的高容错，仅用「数字型号计数」防止 DICH-1/9、M62/M61 买错。
    // 不再死磕空格和单个字母（如 OCR 把 7.62x51mm M62 吞成 7.62x51mm 62*120 也能稳稳通过）。
    private val digitGroups = Regex("[0-9]+")
    private val alphaNumToken = Regex("[A-Z0-9]+")
    private val separators = Regex("[\\s‐‑–—−-]+")
    private val quantity = Regex("[*×]\\s*[0-9]+\\s*$")

    private fun craftName(text: String): String =
        text.uppercase().replace(quantity, "").replace(separators, "")

    /** 提取型号里的纯数字分组（如 7.62x51mm M62 -> [7, 62, 51, 62]），先做常见 O/0、I/1 纠偏 */
    private fun extractDigitCounts(text: String): Map<String, Int> {
        val cleaned = text.uppercase().replace(quantity, "")
        val normalized = alphaNumToken.replace(cleaned) { m ->
            val v = m.value
            if (v.any { it.isDigit() } || v == "O") {
                v.replace('O', '0').replace('I', '1')
            } else {
                v
            }
        }
        val counts = HashMap<String, Int>()
        for (m in digitGroups.findAll(normalized)) {
            counts[m.value] = (counts[m.value] ?: 0) + 1
        }
        return counts
    }

    fun craftScore(target: String, text: String): Float {
        val wanted = craftName(target)
        val actual = craftName(text)
        if (wanted.isEmpty() || actual.isEmpty()) return 0f
        val expectedDigits = extractDigitCounts(target)
        if (expectedDigits.isNotEmpty()) {
            val observedDigits = extractDigitCounts(text)
            if (expectedDigits.any { (num, need) -> (observedDigits[num] ?: 0) < need }) {
                return 0f
            }
        }
        return best(wanted, actual)
    }

    fun findCraft(target: String, lines: List<OcrEngine.Line>, base: Float): Pair<OcrEngine.Line, Float>? {
        val need = threshold(base, target)
        return lines.asSequence().map { it to craftScore(target, it.text) }
            .filter { it.second >= need }.maxByOrNull { it.second }
    }

    /** 在一堆 OCR 行里找最像目标词的那行 */
    fun find(target: String, lines: List<OcrEngine.Line>, base: Float): Pair<OcrEngine.Line, Float>? {
        if (target.isBlank()) return null
        val need = threshold(base, target)
        var bestLine: OcrEngine.Line? = null
        var bestScore = 0f
        for (line in lines) {
            val s = best(target, line.text)
            if (s > bestScore) {
                bestScore = s
                bestLine = line
            }
        }
        val hit = bestLine ?: return null
        return if (bestScore >= need) hit to bestScore else null
    }
}
