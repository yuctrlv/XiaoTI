package com.xiaoti.auto.analyze

import android.graphics.BitmapFactory
import android.util.Log
import com.xiaoti.auto.automation.RunLog
import com.xiaoti.auto.ocr.OcrEngine
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.Matcher
import com.xiaoti.auto.rules.RuleScore
import com.xiaoti.auto.rules.ScreenRule
import com.xiaoti.auto.rules.TemplateMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * 一帧画面认出来的东西。
 *
 * 和以前最大的区别：不再问「当前这一步命中了吗」，
 * 而是给所有规则打分、排好序，让调用方自己看第一名是谁——第一名就是当前所处的阶段。
 */
object Analyzer {

    private const val TAG = "XiaoTi-Analyze"

    /**
     * 把数字、以及数字之间夹的标点一起剔掉。
     * 例：「剩余 12,345.6 金币」->「剩余  金币」。
     * 为什么：倒计时/价格/数量每帧都在变，参与文字匹配只会让同一条规则忽高忽低。
     */
    private val NUMBER_RE = Regex("[0-9\\.,\\+\\-\\*/]+")

    /** 只用于文字匹配的干净行；纯数字行直接丢掉，保留原行给界面显示。 */
    internal fun cleanForMatch(line: OcrEngine.Line): OcrEngine.Line? {
        val text = NUMBER_RE.replace(line.text, "").trim()
        return if (text.isEmpty()) null else line.copy(text = text)
    }

    data class Snapshot(
        val running: Boolean = false,
        val text: String = "",
        val lines: List<OcrEngine.Line> = emptyList(),
        /** 全部规则按分数从高到低 */
        val ranked: List<RuleScore> = emptyList(),
        /** 只保留达到各自命中比例要求的 */
        val hits: List<RuleScore> = emptyList(),
        val error: String = "",
        val costMs: Long = 0,
        val keyFrame: ByteArray? = null,
        val keyFrameAt: Long = 0,
        val droppedFrames: Int = 0,
    ) {
        /** 当前最像哪一步 */
        val top: RuleScore? get() = ranked.firstOrNull()

        fun scoreOf(id: String): RuleScore? = ranked.firstOrNull { it.rule.id == id }
    }

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    private var dropped = 0

    /**
     * 认一帧（按需调度 OCR 与 OpenCV，不白跑无用引擎）：
     * - 纯图片步骤只跑 OpenCV，跳过 OCR，既省 150~300ms 耗时又不往日志刷屏聊天文字；
     * - 纯文字步骤只跑 OCR，跳过 OpenCV；
     * - [forceOcr] = true 用于高级设备诊断「识别原文」，无论规则类型都强制跑一次 OCR。
     */
    suspend fun analyze(
        jpeg: ByteArray,
        profile: AppProfile,
        rules: List<ScreenRule>,
        forceOcr: Boolean = false,
        rotationIndex: Int = 0,
        ocrCropNorm: FloatArray? = null,
    ): Snapshot {
        if (jpeg.isEmpty()) {
            val s = Snapshot(error = "没拿到画面")
            _state.value = s
            return s
        }
        _state.value = _state.value.copy(running = true, error = "")

        val start = System.currentTimeMillis()
        return withContext(Dispatchers.Default) {
            // bitmap 声明在 try 外面，catch/finally 都够得着。
            // 以前 recycle() 写在 try 末尾，OCR 或匹配抛异常就漏了一张整屏 Bitmap，
            // 每帧漏一张，几十帧后必然 OOM —— 而 OOM 又正好表现为「越跑越卡然后闪退」。
            var bitmap: android.graphics.Bitmap? = null
            try {
                val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                if (decoded == null) {
                    val s = Snapshot(error = "图片解码失败")
                    _state.value = s
                    return@withContext s
                }
                bitmap = decoded

                val activeRules = rules.filter { it.enabled }
                val needOpenCv = activeRules.any { r ->
                    r.templateFiles.any { it.isNotBlank() } || r.sceneTemplateFile.isNotBlank()
                }
                val needOcr = forceOcr ||
                    activeRules.isEmpty() ||
                    activeRules.any { r -> r.screenText.any { it.isNotBlank() } || r.targetText.isNotBlank() }

                val ocr = if (needOcr) {
                    if (ocrCropNorm != null && ocrCropNorm.size == 4) {
                        val cL = (ocrCropNorm[0] * decoded.width).toInt().coerceIn(0, decoded.width - 1)
                        val cT = (ocrCropNorm[1] * decoded.height).toInt().coerceIn(0, decoded.height - 1)
                        val cR = (ocrCropNorm[2] * decoded.width).toInt().coerceIn(cL + 1, decoded.width)
                        val cB = (ocrCropNorm[3] * decoded.height).toInt().coerceIn(cT + 1, decoded.height)
                        val crop = android.graphics.Bitmap.createBitmap(decoded, cL, cT, cR - cL, cB - cT)
                        try {
                            val sub = OcrEngine.recognize(crop)
                            val mapped = sub.lines.map { ln ->
                                val fullRect = android.graphics.Rect(
                                    ln.rect.left + cL,
                                    ln.rect.top + cT,
                                    ln.rect.right + cL,
                                    ln.rect.bottom + cT,
                                )
                                ln.copy(
                                    rect = fullRect,
                                    nx = (fullRect.exactCenterX() / decoded.width).coerceIn(0f, 1f),
                                    ny = (fullRect.exactCenterY() / decoded.height).coerceIn(0f, 1f),
                                )
                            }
                            sub.copy(lines = mapped)
                        } finally {
                            if (!crop.isRecycled) crop.recycle()
                        }
                    } else {
                        OcrEngine.recognize(decoded)
                    }
                } else null
                // 数字每帧都在变，先剔掉再匹配；原行仍保留在 ocr 里供日志排查。
                val matchLines = ocr?.lines?.mapNotNull(::cleanForMatch) ?: emptyList()

                // 仅当存在图片规则时才转灰度并跑 OpenCV，且把用户在「运行设置」调好的阈值传下去
                val templates = if (needOpenCv) {
                    runCatching {
                        val rgba = Mat()
                        val gray = Mat()
                        try {
                            Utils.bitmapToMat(decoded, rgba)
                            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                            TemplateMatcher.matchAll(gray, activeRules, defaultThreshold = profile.threshold, rotationIndex = rotationIndex)
                        } finally {
                            rgba.release()
                            gray.release()
                        }
                    }.onFailure { Log.e(TAG, "模板匹配这一帧失败", it) }.getOrNull()
                } else {
                    emptyMap()
                }
                if (needOpenCv && templates == null) {
                    RunLog.record(
                        RunLog.Kind.MATCH,
                        text = "⚠ 模板匹配这一帧出错，图类规则全部按未命中处理",
                    )
                }
                val matchedTemplates = templates ?: emptyMap()
                val cost = System.currentTimeMillis() - start
                val bitmapWidth = decoded.width
                val bitmapHeight = decoded.height

                val rawOcrLines = ocr?.lines ?: emptyList()
                // 全部规则一起打分排序：这就是「遍历所有规则、按置信度判断到了哪一步」
                val ranked = Matcher.rank(rules, matchLines, profile.threshold, matchedTemplates, rawOcrLines)
                val hits = ranked.filter { it.matched }

                val prev = _state.value
                var keyFrame = prev.keyFrame
                var keyFrameAt = prev.keyFrameAt
                if (hits.isNotEmpty()) {
                    keyFrame = jpeg
                    keyFrameAt = System.currentTimeMillis()
                } else {
                    dropped++
                }

                val s = Snapshot(
                    running = false,
                    // 界面/日志/调试要看原字，数字不能被清洗掉；清洗只用于匹配。
                    text = ocr?.fullText.orEmpty(),
                    lines = ocr?.lines ?: emptyList(),
                    ranked = ranked,
                    hits = hits,
                    costMs = cost,
                    keyFrame = keyFrame,
                    keyFrameAt = keyFrameAt,
                    droppedFrames = dropped,
                )
                _state.value = s

                val engineTag = when {
                    needOcr && needOpenCv -> "OCR+OpenCV"
                    needOpenCv -> "OpenCV"
                    else -> "OCR"
                }
                Log.i(
                    TAG,
                    "✅ 识别($engineTag) ${cost}ms | 阈值=${"%.0f".format(profile.threshold * 100)}% | " +
                        "最像=${ranked.firstOrNull()?.brief() ?: "无"} | " +
                        "命中=${hits.joinToString { it.brief() }.ifBlank { "无" }}",
                )
                if (ocr != null) {
                    RunLog.record(
                        RunLog.Kind.OCR,
                        text = "${bitmapWidth}x${bitmapHeight} | 行=${matchLines.size}/${ocr.rawLines.size} | " +
                            ocr.fullText.replace("\n", " / "),
                    )
                }
                ranked.take(3).forEach {
                    RunLog.record(
                        RunLog.Kind.MATCH,
                        ruleId = it.rule.id,
                        score = it.score,
                        text = "${it.rule.displayName} 命中${it.hitWords}/${it.totalWords}" + if (it.matched) " ✓" else "",
                    )
                }
                // 模板未命中时保留最高分记录，方便运行页与日志排查阈值问题
                // 日志里只剩「命中0/1」，用户无从判断是图没读到、阈值太高还是 OpenCV 出错。
                matchedTemplates.values
                    .filter { !it.matched && it.reason.isNotBlank() }
                    .take(3)
                    .forEach { h ->
                        RunLog.record(
                            RunLog.Kind.MATCH,
                            ruleId = h.ruleId,
                            score = h.score,
                            text = "模板未命中 · ${h.frameWidth}x${h.frameHeight} · ${h.elapsedMs}ms · ${h.reason}",
                        )
                    }
                s
            } catch (t: Throwable) {
                Log.e(TAG, "分析失败", t)
                val s = Snapshot(error = t.message ?: "未知错误")
                _state.value = s
                s
            } finally {
                // 不管从哪条路出去（成功、解码失败、OCR 抛异常）都只回收一次。
                // isRecycled 判断是给「已经 recycle 过又走到这儿」的重复调用兜底。
                bitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    fun reset() {
        dropped = 0
        _state.value = Snapshot()
    }
}

/** 只认一条规则（调试界面「试试这条」用），同样按需调度 OCR/OpenCV 并保证回收 Bitmap */
suspend fun Analyzer.probeRule(jpeg: ByteArray, rule: ScreenRule, threshold: Float): RuleScore? =
    withContext(Dispatchers.Default) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@withContext null
        try {
            val needOpenCv = rule.templateFiles.any { it.isNotBlank() } || rule.sceneTemplateFile.isNotBlank()
            val needOcr = rule.screenText.any { it.isNotBlank() } || rule.targetText.isNotBlank()
            val rawOcrLines = if (needOcr) OcrEngine.recognize(bitmap).lines else emptyList()
            val matchLines = rawOcrLines.mapNotNull(::cleanForMatch)
            val template = if (needOpenCv) {
                runCatching {
                    val rgba = Mat()
                    val gray = Mat()
                    try {
                        Utils.bitmapToMat(bitmap, rgba)
                        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                        TemplateMatcher.matchAll(gray, listOf(rule), defaultThreshold = threshold)[rule.id]
                    } finally {
                        rgba.release()
                        gray.release()
                    }
                }.getOrNull()
            } else {
                null
            }
            Matcher.score(rule, matchLines, threshold, template, rawOcrLines)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
