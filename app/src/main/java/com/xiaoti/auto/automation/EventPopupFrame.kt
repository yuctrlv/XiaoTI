package com.xiaoti.auto.automation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.xiaoti.auto.rules.TemplateMatcher
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.roundToInt

/**
 * 活动弹窗右上角 [×] 模板加载与 OpenCV 匹配（主力）+ 像素几何识别（兜底）。
 */
internal object EventPopupTemplate {
    private const val TAG = "XiaoTi-EventPopup"
    private const val ASSET_NAME = "event_popup_close.png"
    private const val MATCH_THRESHOLD = 0.72

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var templateGray: Mat? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun loadTemplate(): Mat? {
        templateGray?.let { if (!it.empty()) return it }
        if (!TemplateMatcher.available) return null
        val ctx = appContext ?: return null
        return synchronized(this) {
            templateGray?.let { if (!it.empty()) return@synchronized it }
            runCatching {
                val bmp = ctx.assets.open(ASSET_NAME).use { BitmapFactory.decodeStream(it) } ?: return@runCatching null
                val rgba = Mat()
                val gray = Mat()
                try {
                    Utils.bitmapToMat(bmp, rgba)
                    Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                    templateGray = gray
                    gray
                } finally {
                    rgba.release()
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }.onFailure {
                Log.w(TAG, "加载活动关闭模板失败，将回退几何识别：${it.message}")
            }.getOrNull()
        }
    }

    fun matchTopRight(frame: Bitmap): EventPopup.Target? {
        val tmpl = loadTemplate() ?: return null
        val w = frame.width
        val h = frame.height
        if (w <= h || h < 360) return null

        val cropX = (w * 0.82f).toInt().coerceIn(0, w - 1)
        val cropW = (w - cropX).coerceAtLeast(1)
        val cropH = (h * 0.22f).toInt().coerceIn(1, h)
        val cropBmp = Bitmap.createBitmap(frame, cropX, 0, cropW, cropH)
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(cropBmp, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

            val baseScale = h / 726.0
            var bestScore = -1.0
            var bestTarget: EventPopup.Target? = null
            for (factor in doubleArrayOf(1.0, 0.88, 1.12)) {
                val tw = (tmpl.cols() * baseScale * factor).roundToInt()
                val th = (tmpl.rows() * baseScale * factor).roundToInt()
                if (tw < 14 || th < 14 || tw >= gray.cols() || th >= gray.rows()) continue
                val resized = Mat()
                val res = Mat()
                try {
                    Imgproc.resize(tmpl, resized, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                    Imgproc.matchTemplate(gray, resized, res, Imgproc.TM_CCOEFF_NORMED)
                    val mm = Core.minMaxLoc(res)
                    if (mm.maxVal > bestScore) {
                        bestScore = mm.maxVal
                        bestTarget = EventPopup.Target(
                            cropX + mm.maxLoc.x.roundToInt() + tw / 2,
                            mm.maxLoc.y.roundToInt() + th / 2,
                        )
                    }
                } finally {
                    resized.release()
                    res.release()
                }
            }
            return if (bestScore >= MATCH_THRESHOLD) bestTarget else null
        } catch (t: Throwable) {
            Log.w(TAG, "OpenCV 匹配活动关闭图标异常：${t.message}")
            return null
        } finally {
            rgba.release()
            gray.release()
            if (!cropBmp.isRecycled) cropBmp.recycle()
        }
    }
}

internal fun EventPopup.locateIn(frame: Bitmap): EventPopup.Target? {
    // 优先 OpenCV [×] 模板匹配（极快且抗皮肤/亮度波动），未就绪时自动回退像素几何识别
    EventPopupTemplate.matchTopRight(frame)?.let { return it }
    val w = frame.width
    val h = frame.height
    if (w <= h) return null
    val cw = w / 6
    val ch = h / 5
    val crop = IntArray(cw * ch)
    frame.getPixels(crop, 0, cw, w - cw, 0, cw, ch)
    return locate(crop, cw, ch, h)?.let { EventPopup.Target(w - cw + it.x, it.y) }
}
