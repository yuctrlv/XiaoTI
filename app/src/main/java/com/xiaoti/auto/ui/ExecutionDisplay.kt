package com.xiaoti.auto.ui

import com.xiaoti.auto.automation.AutomationRunner

internal data class ExecutionDisplay(val title: String, val summary: String)

/** 首页与展开的小窗共用同一个执行快照。空闲时由各自界面提示设备状态。 */
internal fun AutomationRunner.State.executionDisplay(): ExecutionDisplay? {
    val status = when {
        stopped -> "已停止"
        taskId == AutomationRunner.SWITCH_ONLY && finished -> "账号已就绪"
        taskId == AutomationRunner.SWITCH_ONLY && interrupted -> "切换未完成"
        incompleteCrafts > 0 && !running -> "本轮部分完成"
        interrupted -> "执行中断"
        finished -> "本轮已完成"
        needsUser -> "需要人工确认"
        paused -> "已暂停"
        running -> ""
        else -> return null
    }
    if (!running) return ExecutionDisplay(status, detail)
    val switching = progress.stage == "切换账号"
    val account = if (switching) "目标 ${progress.account}" else progress.account
    val title = listOf(
        status,
        if (loopForever || round > 1) "第${round}轮" else "",
        account,
        progress.location,
    ).filter { it.isNotBlank() }.joinToString(" · ")
    val summary = if (paused || needsUser) detail.ifBlank { "等待继续" }
        else progress.stepLabel(stepName)
    return ExecutionDisplay(title, summary)
}
