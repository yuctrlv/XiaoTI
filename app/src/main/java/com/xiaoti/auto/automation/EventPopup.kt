package com.xiaoti.auto.automation

import kotlin.math.abs
import kotlin.math.roundToInt

/** Only for the landscape event overlay before entering Black Site. Coordinates are relative
 * to the top-right crop. Match the four diagonal arms, dark gaps and square frame independently. */
class EventPopup {
    private val blocked = listOf("验证", "安全", "观察期", "登录", "登陆", "协议", "授权", "实名",
        "购买", "支付", "消耗", "确定", "确认", "充值", "仓库空间", "退出", "特勤处", "匹配中")
    private val hints = listOf("活动", "限时", "兑换", "奖励", "参与", "福利", "上线",
        "外观", "赠送", "领取", "累计", "限定", "免费", "掉落", "签到", "开启", "收集")

    fun eligible(step: String, text: String): Boolean {
        if (step != "rule_ocr_enter_blacksite" && step != "rule_ocr_enter_hazard") return false
        val clean = text.filterNot { it.isWhitespace() }
        return blocked.none { it in clean } && hints.count { it in clean } >= 2
    }

    data class Target(val x: Int, val y: Int)

    fun locate(pixels: IntArray, width: Int, height: Int, screenHeight: Int): Target? {
        if (screenHeight < 360 || width * height != pixels.size) return null
        fun light(x: Int, y: Int): Int = (pixels[y * width + x] ushr 8) and 255
        val unit = screenHeight / 726.0
        var found: Target? = null
        for (factor in listOf(1.0, 0.85, 1.15)) {
            val scale = unit * factor
            fun d(n: Int) = (n * scale).roundToInt()
            val margin = d(26) + 1
            for (y in margin until height - margin) for (x in margin until width - margin) {
                if (light(x, y) < 115) continue
                fun peak(i: Int, j: Int): Int {
                    val a = x + d(i)
                    val b = y + d(j)
                    return maxOf(light(a,b), light(a-1,b), light(a+1,b), light(a,b-1), light(a,b+1))
                }
                if (peak(9,8) < 115 || peak(-9,-8) < 115) continue
                var arms = 0
                var edges = 0
                var gaps = 0
                for (sx in listOf(-1,1)) for (sy in listOf(-1,1)) {
                    if (peak(sx*5,sy*4) > 115 && peak(sx*10,sy*9) > 115) arms++
                    if (light(x+d(sx*12), y+d(sy*2)) < 85 &&
                        light(x+d(sx*2), y+d(sy*12)) < 85) gaps++
                    if ((21..25).any { peak(sx*it, sy*14) > light(x+d(sx*17), y+d(sy*14)) + 14 }) edges++
                    if ((21..25).any { peak(sx*14, sy*it) > light(x+d(sx*14), y+d(sy*17)) + 14 }) edges++
                }
                if (arms != 4 || gaps != 4 || edges < 6) continue
                val prior = found
                if (prior == null) found = Target(x,y)
                else if (abs(x-prior.x) > d(6) || abs(y-prior.y) > d(6)) return null
            }
        }
        return found
    }

    private var last: Target? = null
    private var count = 0
    private val handled = mutableSetOf<String>()
    private var priorTitle: String? = null
    private var priorAt = 0L

    @JvmOverloads
    fun confirm(target: Target?, text: String, nowMs: Long = System.nanoTime() / 1_000_000): Boolean {
        if (target == null || count >= 3) {
            last = null
            return false
        }
        val title = text.lineSequence().map { it.filter { c -> c in '一'..'龥' } }
            .firstOrNull { it.length >= 4 }
        val previous = last
        val stable = previous != null && title != null && priorTitle == title &&
            nowMs - priorAt in 0..2500 && abs(target.x - previous.x) <= 3 && abs(target.y - previous.y) <= 3
        last = target
        priorTitle = title
        priorAt = nowMs
        if (!stable || title == null || !handled.add(title)) return false
        count++
        last = null
        return true
    }
}
