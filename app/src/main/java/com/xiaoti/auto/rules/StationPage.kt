package com.xiaoti.auto.rules

import com.xiaoti.auto.ocr.OcrEngine

/** 只看左上标题与筛选栏。总览卡片、道具名和右侧详情不能证明所在制造台。 */
data class StationPage(val station: String?, val hasList: Boolean) {
    fun accepts(id: String) = station == id && hasList

    enum class Route { CONTINUE, WAIT_FOR_OVERVIEW, RESTART }

    fun route(expected: String, awaitingOverview: Boolean, overviewVisible: Boolean): Route {
        if (overviewVisible && !hasList) return if (awaitingOverview) Route.RESTART else Route.CONTINUE
        if (awaitingOverview || (station != null && station != expected)) return Route.WAIT_FOR_OVERVIEW
        return Route.CONTINUE
    }

    companion object {
        val names = mapOf("tech" to "技术中心", "workbench" to "工作台",
            "pharmacy" to "制药台", "armor" to "防具台")

        // 真机上左上角返回箭头紧挨首字。仅在制造列表标题中接受实测过的误读。
        private val misreadTitles = mapOf(
            "workbench" to listOf("H作台"),
            "pharmacy" to listOf("甜药台", "世药台"),
        )

        @JvmOverloads
        fun read(lines: List<OcrEngine.Line>, activeCategory: String? = null): StationPage {
            val left = lines.filter { it.nx < 0.36f && it.ny < 0.23f }
            return classify(left.filter { it.ny < 0.125f }.map { it.text }, left.map { it.text }, activeCategory)
        }

        @JvmOverloads
        fun classify(title: List<String>, header: List<String>, activeCategory: String? = null): StationPage {
            val bar = header.joinToString("|").replace(" ", "").replace("己解锁", "已解锁")
            val cues = listOf("价格", "品质", "已解锁").count { it in bar }
            val category = activeCategory?.replace(" ", "")
            val categoryHit = !category.isNullOrBlank() && category in bar
            val hasList = "全部类型" in bar || cues >= 2 || (categoryHit && cues >= 1) ||
                (cues >= 1 && ("全部型" in bar || "全部类" in bar))
            val titles = title.map { it.replace(" ", "") }
            // 同一帧出现两个台名时，即使其中一个精确匹配，也不能据此点击。
            val station = names.keys.singleOrNull { id ->
                titles.any { text ->
                    names.getValue(id) in text || (hasList && misreadTitles[id].orEmpty().any { it in text })
                }
            }
            return StationPage(station, hasList || (categoryHit && station != null))
        }
    }
}
