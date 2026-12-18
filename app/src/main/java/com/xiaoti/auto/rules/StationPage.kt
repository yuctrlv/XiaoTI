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

        fun read(lines: List<OcrEngine.Line>): StationPage {
            val left = lines.filter { it.nx < 0.36f && it.ny < 0.23f }
            return classify(left.filter { it.ny < 0.125f }.map { it.text }, left.map { it.text })
        }

        fun classify(title: List<String>, header: List<String>): StationPage {
            val titles = title.map { it.replace(" ", "") }
            val id = names.filterValues { name -> titles.any { name in it } }.keys.singleOrNull()
            val bar = header.joinToString("|").replace(" ", "")
            val cues = listOf("价格", "品质", "已解锁").count { it in bar }
            return StationPage(id, "全部类型" in bar || cues >= 2 ||
                (cues >= 1 && ("全部型" in bar || "全部类" in bar)))
        }
    }
}
