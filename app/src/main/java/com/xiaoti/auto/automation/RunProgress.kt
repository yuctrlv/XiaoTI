package com.xiaoti.auto.automation

/** 当前账号内的制造台位置。位置只表示执行顺序，不代表已经领取或生产。 */
data class RunProgress(
    val account: String = "",
    val stage: String = "准备运行",
    val stations: List<String> = emptyList(),
    val stationId: String = "",
    val action: String = "",
) {
    val position: Int get() = stations.indexOf(stationId) + 1
    val location: String get() = if (position > 0) "$stage · $position/${stations.size}" else stage

    fun atStage(name: String, id: String, order: List<String>) =
        copy(stage = name.ifBlank { "识别画面" }, stations = order, stationId = id, action = "")

    fun stepLabel(step: String): String {
        if (action.isNotBlank()) return action
        val label = step.removePrefix("$stage-")
        return when (label) {
            "" -> "正在识别画面"
            "总览读倒计时" -> "读取制造倒计时"
            "点击领取/进入" -> "检查可领取的成品"
            "确认领取成功" -> "核对领取结果"
            "缺材料一键补齐" -> "检查所需材料"
            "点击生产并返回" -> "开始生产并返回总览"
            else -> label.replaceFirst("动态选道具", "查找制造物品")
        }
    }
}
