package com.xiaoti.auto.automation

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 通用活动弹窗识别与关闭决策（零活动关键词依赖，零 Android 依赖）。
 *
 * 策略：排除法 + 右上角 [×] 图标双帧确认 + 点击后消失闭环校验：
 * 1. 只在进入特勤处前（大厅/模式页）生效；
 * 2. 排除敏感页（登录/安全验证/购买/充值/确认/退出/仓库满）与正常游戏页（大厅/设置/加载页）；
 * 3. 不要求出现任何特定活动文字，哪怕 0 字纯海报也能通过；
 * 4. 点击关闭后若同一位置的 [×] 未消失（且未切换新海报标题），立刻停手防死戳。
 */
class EventPopup {
    private val blocked = listOf(
        "验证", "安全", "观察期", "登录", "登陆", "协议", "授权", "实名",
        "购买", "支付", "消耗", "确定", "确认", "充值", "仓库空间", "退出",
        "特勤处", "匹配中", "模式切换", "基础设置", "正在检查", "资源更新",
    )

    fun eligible(step: String, text: String): Boolean {
        if (step != "rule_ocr_enter_blacksite" && step != "rule_ocr_enter_hazard") return false
        val clean = text.filterNot { it.isWhitespace() }.lowercase()
        if (blocked.any { it in clean }) return false
        // 正常游戏大厅或引擎启动页，直接放行给常规规则处理
        if ("行前备战" in clean && ("仓库" in clean || "部门" in clean || "改枪台" in clean)) return false
        if ("unreal" in clean && "engine" in clean) return false
        return true
    }

    data class Target(val x: Int, val y: Int)

    /** 纯像素几何兜底（当 OpenCV 模板尚未就绪或不可用时启用）。 */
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
                    return maxOf(light(a, b), light(a - 1, b), light(a + 1, b), light(a, b - 1), light(a, b + 1))
                }
                if (peak(9, 8) < 115 || peak(-9, -8) < 115) continue
                var arms = 0
                var edges = 0
                var gaps = 0
                for (sx in listOf(-1, 1)) for (sy in listOf(-1, 1)) {
                    if (peak(sx * 5, sy * 4) > 115 && peak(sx * 10, sy * 9) > 115) arms++
                    if (light(x + d(sx * 12), y + d(sy * 2)) < 85 &&
                        light(x + d(sx * 2), y + d(sy * 12)) < 85
                    ) gaps++
                    if ((21..25).any { peak(sx * it, sy * 14) > light(x + d(sx * 17), y + d(sy * 14)) + 14 }) edges++
                    if ((21..25).any { peak(sx * 14, sy * it) > light(x + d(sx * 14), y + d(sy * 17)) + 14 }) edges++
                }
                if (arms != 4 || gaps != 4 || edges < 6) continue
                val prior = found
                if (prior == null) found = Target(x, y)
                else if (abs(x - prior.x) > d(6) || abs(y - prior.y) > d(6)) return null
            }
        }
        return found
    }

    private var last: Target? = null
    private var count = 0
    private val handled = mutableSetOf<String>()
    private var priorTitle: String? = null
    private var priorAt = 0L
    private var lastClicked: Target? = null
    private var lastClickedTitle: String? = null
    private var lastClickedAt = 0L
    private var stuckBlocked = false

    @JvmOverloads
    fun confirm(target: Target?, text: String, nowMs: Long = System.nanoTime() / 1_000_000): Boolean {
        if (target == null) {
            // 关闭图标已消失，说明刚才点击生效，解除等待态并允许关后续叠加弹窗
            last = null
            lastClicked = null
            lastClickedTitle = null
            return false
        }
        if (count >= 3 || stuckBlocked) {
            last = null
            return false
        }
        val title = text.lineSequence().map { it.filter { c -> c in '一'..'龥' } }
            .firstOrNull { it.length >= 4 }

        // 点击后消失校验：如果刚点过同一位置且过了 >500ms，[×] 还在原地且标题没换，说明关不掉，立刻停手
        val clicked = lastClicked
        if (clicked != null && nowMs - lastClickedAt in 500..4500) {
            val samePos = abs(target.x - clicked.x) <= 6 && abs(target.y - clicked.y) <= 6
            val samePopup = (title == null && lastClickedTitle == null) || (title != null && title == lastClickedTitle)
            if (samePos && samePopup) {
                stuckBlocked = true
                last = null
                return false
            }
            // 换了新海报或新位置，清除上一次点击待验证态
            lastClicked = null
            lastClickedTitle = null
        }

        val previous = last
        val stable = previous != null &&
            (title == priorTitle) &&
            nowMs - priorAt in 0..2500 &&
            abs(target.x - previous.x) <= 4 &&
            abs(target.y - previous.y) <= 4
        last = target
        priorTitle = title
        priorAt = nowMs
        if (!stable) return false

        // 有标题按标题去重；纯图无字海报按位置+轮次防重复点
        val dedupKey = title ?: "pos_${target.x / 12}_${target.y / 12}_$count"
        if (!handled.add(dedupKey)) return false

        count++
        last = null
        lastClicked = target
        lastClickedTitle = title
        lastClickedAt = nowMs
        return true
    }
}
