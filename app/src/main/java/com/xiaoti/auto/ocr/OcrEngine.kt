package com.xiaoti.auto.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 本地 OCR（文字识别）。
 *
 * OCR = Optical Character Recognition，光学的、字符的、识别。
 * 说人话：把图片里的字认出来变成文本。
 *
 * 用的是 Google 的 ML Kit（ML = Machine Learning，机器学习）。
 * 它把模型打包在 App 里，**不用联网、不上传任何画面**，这点对游戏截图很重要。
 *
 * 注意：这一步跑在 **App 自己的进程**里，不在 UserService（root 进程）里。
 * 原因：ML Kit 依赖 Android 的 Context / 图片解码这些能力，UserService 不是完整 App 进程。
 */
object OcrEngine {

    private const val TAG = "XiaoTi-Ocr"

    /**
     * 一行文字低于这个分就当成「不像字」，丢掉（见 Line.score）。
     *
     * 0.5 这个值是我拍的，不是理论值。定得太高会误杀正常文字（比如全角的「（）」），
     * 定得太低又会让图标边角混进来。真机上调了很久，0.5 是个能用的中间值。
     * 如果你发现某个界面正常文字被吞了，把这个数往下调。
     */
    private const val MIN_SCORE = 0.5f

    /** 识别器比较重，全局只建一个（懒加载：第一次用的时候才建） */
    private val recognizer: TextRecognizer by lazy {
        // ChineseTextRecognizerOptions = 中文文字识别选项，比默认的拉丁模型更认汉字
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 一行文字。rect 是在图片里的像素矩形，nx/ny 是换算成 0~1 的中心点比例。
     *
     * @param confidence ML Kit 给的置信度，0~1。
     *   注意：**中文识别器经常不填这个字段，返回 0**。所以不能拿它当唯一判断，
     *   0 要理解为「模型没告诉我」，不一定是「很差」。
     *   真正用起来靠下面 Lines 里的 score 自己估。
     */
    data class Line(
        val text: String,
        val rect: Rect,
        val nx: Float,
        val ny: Float,
        val confidence: Float = 0f,
    ) {
        /**
         * 我们自己估的「这行字像不像正经文本」，0~1。
         *
         * 为什么不用 ML Kit 的 confidence：
         * 中文模型基本不返回它，拿到全是 0，等于没用。
         * 所以换个思路 —— 看字长什么样：
         *   - 中文/字母/数字占比高 → 像真文字，分数高
         *   - 一堆符号、乱码、单个字符 → 多半是把图标/边框认成了字，分数低
         *
         * 这不是真「置信度」，但对付「这个字是不是 OCR 瞎编的」够用了。
         */
        val score: Float
            get() {
                if (text.isEmpty()) return 0f
                var good = 0
                for (ch in text) {
                    if (ch.isLetterOrDigit() || ch in CJK_RANGE_HINT) good++
                }
                val ratio = good.toFloat() / text.length
                // 太短的（1~2 个字）单独一档：不是不行，只是容易被误认，降一点分
                val lengthPenalty = when {
                    text.length == 1 -> 0.55f
                    text.length == 2 -> 0.8f
                    else -> 1f
                }
                return (ratio * lengthPenalty).coerceIn(0f, 1f)
            }

        companion object {
            // 汉字大致都落在这个码点区间里（跟 isLetter 有重叠，写出来是为了可读性）
            private val CJK_RANGE_HINT = '\u4e00'..'\u9fff'
        }
    }

    data class Result(
        val fullText: String,
        val lines: List<Line>,
        /** 过滤之前的全部行。排查「明明有字却认不出」时要看这个 */
        val rawLines: List<Line> = emptyList(),
    ) {
        val isEmpty: Boolean get() = fullText.isBlank()
    }

    /**
     * 识别一张图。
     *
     * 为什么写成 suspend（挂起函数）：ML Kit 是异步回调式的，
     * 用 suspendCancellableCoroutine 把它包一层，调用方就能像写普通代码一样 `val r = OcrEngine.recognize(bmp)`。
     */
    suspend fun recognize(bitmap: Bitmap): Result = suspendCancellableCoroutine { cont ->
        // 宽高和亮度都提前取好。
        // 这个回调是异步的，等到它真的跑起来时，调用方（Analyzer 的 finally）
        // 可能已经把 bitmap recycle 了；那之后对 bitmap 取像素会直接抛
        // "Can't call getPixel() on a recycled bitmap"，异常落在 ML Kit 的回调线程里，
        // 没人接，表现为偶发闪退。
        val w = bitmap.width.toFloat().coerceAtLeast(1f)
        val h = bitmap.height.toFloat().coerceAtLeast(1f)
        val input = InputImage.fromBitmap(bitmap, 0) // 0 = 不旋转
        recognizer.process(input)
            .addOnSuccessListener { visionText ->
                // 协程已经取消（用户按了停、或页面走了）就什么都不做：
                // 既不再碰 bitmap，也不往已经结束的 continuation 上 resume。
                if (!cont.isActive) return@addOnSuccessListener

                // textBlocks → lines：一块一块、一行一行
                val all = visionText.textBlocks
                    .flatMap { it.lines }
                    .mapNotNull { line ->
                        val text = line.text.trim()
                        if (text.isEmpty()) return@mapNotNull null
                        val r = line.boundingBox ?: Rect(0, 0, 0, 0)
                        Line(
                            text = text,
                            rect = r,
                            nx = ((r.left + r.right) / 2f) / w,
                            ny = ((r.top + r.bottom) / 2f) / h,
                            confidence = line.confidence, // 中文模型通常给 0，见 Line 的注释
                        )
                    }

                // 丢掉「看着就不像字」的行：符号堆、乱码、单个标点。
                // 这些多半是把图标、边框、装饰线认成了文字，留着只会干扰匹配。
                val lines = all.filter { it.score >= MIN_SCORE }

                Log.i(
                    TAG,
                    "✅ OCR 完成 | 行数=${lines.size} 字数=${visionText.text.length}" +
                        if (all.size != lines.size) " | 过滤掉 ${all.size - lines.size} 行可疑文字" else "",
                )
                // 整帧原文打出来。排查「明明画面上有字却没认出来」全靠这一行
                Log.i(TAG, "整帧文字 | ${visionText.text.replace("\n", " / ")}")
                // 一行都没认出来的时候，顺手报一下这张图到底是不是黑的。
                // 黑图（多半是副屏那一刻没内容）和「图是好的但 OCR 没认出来」是两回事，
                // 不区分开就会一直瞎猜。
                if (lines.isEmpty()) {
                    // 亮度要逐像素读，recycle 之后再读会抛；这里只是排查信息，读不了就跳过
                    val bright = if (bitmap.isRecycled) "未知" else brightness(bitmap).toString()
                    Log.w(
                        TAG,
                        "这一帧一行都没认出来 | ${w.toInt()}x${h.toInt()} 平均亮度=$bright",
                    )
                }
                if (cont.isActive) cont.resume(Result(visionText.text, lines, all))
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "OCR 失败", e)
                if (cont.isActive) cont.resumeWithException(e)
            }
    }

    /**
     * 抽样算个平均亮度，0~255。
     * 只为了排查时一眼看出「这张图是不是全黑」，所以隔行隔列取，不用算全图。
     */
    private fun brightness(bitmap: Bitmap): Int {
        var sum = 0L
        var n = 0
        val stepX = (bitmap.width / 32).coerceAtLeast(1)
        val stepY = (bitmap.height / 32).coerceAtLeast(1)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val p = bitmap.getPixel(x, y)
                sum += ((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3
                n++
                x += stepX
            }
            y += stepY
        }
        return if (n == 0) 0 else (sum / n).toInt()
    }
}
