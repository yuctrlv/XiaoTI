package com.xiaoti.auto.ui

internal enum class OverlayAction(val label: String) {
    SHOW("看副屏"), HIDE("收起画面"), PAUSE("暂停"), RESUME("继续自动"),
    STOP("停止"), HOME("回到小替")
}

internal object OverlayControls {
    fun actions(ready: Boolean, preview: Boolean, running: Boolean, waiting: Boolean,
                switchingOnly: Boolean): List<OverlayAction> = buildList {
        if (ready) add(if (preview) OverlayAction.HIDE else OverlayAction.SHOW)
        if (running) {
            if (!switchingOnly || waiting) add(if (waiting) OverlayAction.RESUME else OverlayAction.PAUSE)
            add(OverlayAction.STOP)
        } else {
            add(OverlayAction.HOME)
        }
    }

    fun edge(screen: Int, width: Int, right: Boolean, margin: Int): Int {
        val space = (screen - width).coerceAtLeast(0)
        val gap = margin.coerceIn(0, space / 2)
        return if (right) space - gap else gap
    }
}
