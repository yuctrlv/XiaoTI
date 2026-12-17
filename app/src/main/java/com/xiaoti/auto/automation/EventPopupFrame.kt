package com.xiaoti.auto.automation

import android.graphics.Bitmap

internal fun EventPopup.locateIn(frame: Bitmap): EventPopup.Target? {
    val w = frame.width
    val h = frame.height
    if (w <= h) return null
    val cw = w / 6
    val ch = h / 5
    val crop = IntArray(cw * ch)
    frame.getPixels(crop, 0, cw, w - cw, 0, cw, ch)
    return locate(crop, cw, ch, h)?.let { EventPopup.Target(w - cw + it.x, it.y) }
}
