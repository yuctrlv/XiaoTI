package com.xiaoti.auto.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 统一的 OpenCV 模板匹配核心引擎。
 *
 * 为什么同时给「识别实验室」和主流程「TemplateMatcher」共用：
 * 以前两边各写了一套 matchTemplate，结果实验室和真跑可能出现参数不一致、修了一边漏另一边。
 * 收拢到这里后：
 * - 不碰 OCR、不碰 Shizuku、不碰副屏，零外部权限依赖；
 * - 统一输出 [RecognitionResult]，带明确失败分类 [RecognitionStatus] 和可读原因；
 * - 不回收调用方传入的 Bitmap / Mat，只释放内部临时创建的 Mat，防止原生内存泄漏。
 */
object LocalVision : VisionRecognizer {

    private const val TAG = "XiaoTi-Vision"

    override val engine: RecognitionEngine = RecognitionEngine.OPENCV

    private const val MIN_TEMPLATE_SIDE = 4
    private const val MAX_RAW_PEAKS = 4096
    private const val MAX_TOTAL_PEAKS = 16384
    private const val MIN_NMS_RADIUS = 0.008f

    /**
     * 以 1.0x 为中心的致密多尺度档位表（覆盖 0.25x ~ 2.80x，相邻档差仅 ~10%）。
     *
     * 为什么之前尺寸不匹配会失败：
     * 1. 旧档差高达 18% 且范围仅 0.50x~2.00x，手机主屏(1272×2800) ↔ 副屏(930×2048，0.73x)
     *    或跨分辨率截屏(0.35x~2.60x) 时，细边框/文字按钮只要差 8% 相关系数就会掉到 0.35 以下；
     * 2. 现在内置 0.73x / 1.37x / 0.58x / 1.70x 等常见真机↔副屏比例，半步误差 <=5%；
     * 3. 并且当 1.00x 已高分命中 (>= max(threshold, 0.92)) 时立即早停，同尺寸场景反而快 4 倍！
     */
    private val DEFAULT_SCALES = floatArrayOf(
        1.00f,
        0.90f, 1.11f,
        0.81f, 1.23f,
        0.73f, 1.37f,
        0.65f, 1.52f,
        0.58f, 1.70f,
        0.50f, 1.90f,
        0.42f, 2.20f,
        0.35f, 2.60f,
        0.28f,
    )

    /**
     * 第二阶段细扫倍率（围绕粗搜 Top-3 候选档位各做 ±3% / ±6% 精调，把最大尺度误差压到 <=1.5%）。
     * 为什么取 Top-3 而不是只取 Top-1：防止无关背景在某个大尺度上碰巧蹭到 0.42 分，
     * 抢走了真实按钮所在尺度（例如 0.38 分 @ 0.73x）的细扫机会！
     */
    private val FINE_OFFSETS = floatArrayOf(0.97f, 1.03f, 0.94f, 1.06f)
    private const val FINE_TRIGGER_SCORE = 0.25f
    private const val FAST_EXIT_SCORE = 0.92f

    @Volatile
    private var openCvReady = false
    private val initLock = Any()
    private val matchLock = Any()

    override val available: Boolean get() = openCvReady

    /** 幂等初始化 OpenCV。可在启动线程提前调，也会在首次匹配时兜底调用。 */
    fun init(context: Context? = null): Boolean {
        if (openCvReady) return true
        synchronized(initLock) {
            if (openCvReady) return true
            val ok = runCatching { OpenCVLoader.initLocal() }.getOrElse { t ->
                Log.e(TAG, "OpenCV 本地库初始化失败", t)
                false
            }
            openCvReady = ok
            Log.i(TAG, if (ok) "OpenCV 初始化成功" else "OpenCV 初始化失败")
            return ok
        }
    }

    /**
     * 算出这一对尺寸真正需要试的缩放档。
     * 内部函数保留可见性，便于单测直接校验档位表。
     */
    internal fun scaleCandidates(
        frameW: Int,
        frameH: Int,
        tplW: Int,
        tplH: Int,
        multiScale: Boolean = true,
    ): List<Float> {
        if (!multiScale) {
            return if (tplW in MIN_TEMPLATE_SIDE..frameW && tplH in MIN_TEMPLATE_SIDE..frameH) {
                listOf(1.0f)
            } else {
                emptyList()
            }
        }
        val out = ArrayList<Float>(DEFAULT_SCALES.size + 2)
        val seenSize = HashSet<Long>()

        fun tryAdd(scale: Float) {
            val s = scale.coerceIn(0.15f, 4.0f)
            val sw = (tplW * s).roundToInt()
            val sh = (tplH * s).roundToInt()
            if (sw < MIN_TEMPLATE_SIDE || sh < MIN_TEMPLATE_SIDE) return
            if (sw > frameW || sh > frameH) return
            // 小图标相邻缩放档四舍五入后可能是同一个像素宽高，去重避免白跑
            val key = (sw.toLong() shl 32) or (sh.toLong() and 0xFFFF_FFFFL)
            if (seenSize.add(key)) out.add(s)
        }

        for (s in DEFAULT_SCALES) tryAdd(s)

        // 当模板原图比测试画面还大时（例如 1272×2800 截的大按钮去匹配 930×2048 副屏），
        // 自动补一组以「刚好塞进画面」为上限的缩小档，让跨分辨率大图也能缩下来命中。
        val fitScale = minOf(frameW.toFloat() / tplW.coerceAtLeast(1), frameH.toFloat() / tplH.coerceAtLeast(1))
        if (fitScale < 1.0f) {
            tryAdd(fitScale * 0.98f)
            tryAdd(fitScale * 0.85f)
            tryAdd(fitScale * 0.72f)
            tryAdd(fitScale * 0.58f)
            tryAdd(fitScale * 0.45f)
        }

        // 兼容老规则里被压小的模板：整图宽/模板宽较大时补高倍档
        val ratioW = frameW.toFloat() / tplW.coerceAtLeast(1)
        if (tplW >= 300 && ratioW > 2.2f && ratioW <= 4.0f) {
            tryAdd((2.0f + ratioW) * 0.5f)
            tryAdd(ratioW)
        }
        return out
    }

    /**
     * Bitmap 版入口：给「识别实验室」用，输入两张完整 Bitmap（不回收调用方位图）。
     */
    fun match(
        frame: Bitmap,
        template: Bitmap,
        threshold: Float = 0.82f,
        multiScale: Boolean = true,
        maxHits: Int = 16,
        displayId: Int? = null,
    ): RecognitionResult {
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000L

        if (!init()) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.ENGINE_NOT_READY,
                matched = false,
                threshold = threshold,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "OpenCV 初始化失败（原生库未能加载），无法执行模板匹配",
            )
        }

        if (frame.isRecycled || template.isRecycled) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.IMAGE_READ_ERROR,
                matched = false,
                threshold = threshold,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "传入的图片已被回收，请重新选择图片",
            )
        }

        val fw = frame.width
        val fh = frame.height
        val tw = template.width
        val th = template.height
        if (fw <= 0 || fh <= 0) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.IMAGE_READ_ERROR,
                matched = false,
                threshold = threshold,
                frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "测试图片尺寸为空（${fw}×$fh），图片可能损坏",
            )
        }
        if (tw < MIN_TEMPLATE_SIDE || th < MIN_TEMPLATE_SIDE) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.INVALID_TEMPLATE_SIZE,
                matched = false,
                threshold = threshold,
                frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "模板图片太小（${tw}×$th，至少需要 ${MIN_TEMPLATE_SIDE}×$MIN_TEMPLATE_SIDE 像素）",
            )
        }
        // 仅在关闭多尺度时才直接拦截「模板比测试图大」；
        // 开启多尺度时允许先尝试缩小模板匹配（解决高分主屏大模板去匹配小分辨率副屏时直接报错的问题）。
        if (!multiScale && (tw > fw || th > fh)) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.INVALID_TEMPLATE_SIZE,
                matched = false,
                threshold = threshold,
                frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "模板图片（${tw}×$th）比测试图片（${fw}×$fh）还大，请开启「多尺度匹配」或把模板裁小",
            )
        }

        var frameGray: Mat? = null
        var tplGray: Mat? = null
        return try {
            frameGray = bitmapToGrayMat(frame)
            if (frameGray == null || frameGray.empty()) {
                return RecognitionResult(
                    engine = RecognitionEngine.OPENCV,
                    status = RecognitionStatus.IMAGE_READ_ERROR,
                    matched = false,
                    threshold = threshold,
                    frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                    displayId = displayId,
                    elapsedMs = elapsed(),
                    message = "测试图片转为 OpenCV 灰度矩阵失败（不支持的像素格式或内存不足）",
                )
            }
            tplGray = bitmapToGrayMat(template)
            if (tplGray == null || tplGray.empty()) {
                return RecognitionResult(
                    engine = RecognitionEngine.OPENCV,
                    status = RecognitionStatus.IMAGE_READ_ERROR,
                    matched = false,
                    threshold = threshold,
                    frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                    displayId = displayId,
                    elapsedMs = elapsed(),
                    message = "模板图片转为 OpenCV 灰度矩阵失败（不支持的像素格式或内存不足）",
                )
            }
            matchGrayTemplates(
                frameGray = frameGray,
                templates = listOf(tplGray),
                threshold = threshold,
                multiScale = multiScale,
                maxHits = maxHits,
                displayId = displayId,
                startedNanos = started,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Bitmap 模板匹配异常", t)
            RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.ERROR,
                matched = false,
                threshold = threshold,
                frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "OpenCV 匹配异常：${t.javaClass.simpleName} ${t.message.orEmpty()}",
            )
        } finally {
            tplGray?.release()
            frameGray?.release()
        }
    }

    /**
     * 灰度 Mat 版核心匹配入口：同时被上面的 [match] 和主流程 [com.xiaoti.auto.rules.TemplateMatcher] 调用。
     * 支持一次传入同一规则的多张模板灰度图，合并所有候选峰后再做统一 NMS 去重。
     */
    fun matchGrayTemplates(
        frameGray: Mat,
        templates: List<Mat>,
        threshold: Float = 0.82f,
        multiScale: Boolean = true,
        maxHits: Int = 32,
        displayId: Int? = null,
        startedNanos: Long = System.nanoTime(),
    ): RecognitionResult {
        fun elapsed() = (System.nanoTime() - startedNanos) / 1_000_000L

        if (!init()) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.ENGINE_NOT_READY,
                matched = false,
                threshold = threshold,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "OpenCV 未就绪，跳过模板匹配",
            )
        }

        if (frameGray.empty() || frameGray.cols() <= 0 || frameGray.rows() <= 0) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.IMAGE_READ_ERROR,
                matched = false,
                threshold = threshold,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "测试画面矩阵为空，无法匹配",
            )
        }

        val fw = frameGray.cols()
        val fh = frameGray.rows()
        val firstTpl = templates.firstOrNull { !it.empty() }
        val tw = firstTpl?.cols() ?: 0
        val th = firstTpl?.rows() ?: 0

        if (templates.isEmpty() || firstTpl == null) {
            return RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.IMAGE_READ_ERROR,
                matched = false,
                threshold = threshold,
                frameWidth = fw, frameHeight = fh,
                displayId = displayId,
                elapsedMs = elapsed(),
                message = "没有可用的模板图片（可能文件丢失或读取失败）",
            )
        }

        val safeThreshold = threshold.coerceIn(0.1f, 0.999f)
        val safeMaxHits = maxHits.coerceIn(1, 64)

        return synchronized(matchLock) {
            val peaks = ArrayList<Peak>(64)
            val triedScales = LinkedHashSet<Float>()
            var bestSeen = 0f
            var invalidSizeCount = 0
            var firstError: String? = null

            for (tpl in templates) {
                if (tpl.empty()) continue
                val curW = tpl.cols()
                val curH = tpl.rows()
                if (curW < MIN_TEMPLATE_SIDE || curH < MIN_TEMPLATE_SIDE || (!multiScale && (curW > fw || curH > fh))) {
                    invalidSizeCount++
                    continue
                }

                val testedSizes = HashSet<Long>()
                val coarseScores = ArrayList<Pair<Float, Float>>(24)
                var tplBestScore = 0f

                fun runScale(scale: Float): Float {
                    if (peaks.size >= MAX_TOTAL_PEAKS) return 0f
                    val s = scale.coerceIn(0.15f, 4.0f)
                    val sw = (curW * s).roundToInt()
                    val sh = (curH * s).roundToInt()
                    if (sw < MIN_TEMPLATE_SIDE || sh < MIN_TEMPLATE_SIDE || sw > fw || sh > fh) return 0f
                    val sizeKey = (sw.toLong() shl 32) or (sh.toLong() and 0xFFFF_FFFFL)
                    if (!testedSizes.add(sizeKey)) return 0f
                    triedScales.add(s)

                    var scaled: Mat? = null
                    var result: Mat? = null
                    var mask: Mat? = null
                    var mask8: Mat? = null
                    var nonZero: Mat? = null
                    try {
                        scaled = if (sw == curW && sh == curH) {
                            tpl
                        } else {
                            Mat().also {
                                Imgproc.resize(
                                    tpl,
                                    it,
                                    Size(sw.toDouble(), sh.toDouble()),
                                    0.0,
                                    0.0,
                                    if (s < 1f) Imgproc.INTER_AREA else Imgproc.INTER_CUBIC,
                                )
                            }
                        }
                        result = Mat()
                        Imgproc.matchTemplate(frameGray, scaled, result, Imgproc.TM_CCOEFF_NORMED)

                        val mm = Core.minMaxLoc(result)
                        val groupBest = mm.maxVal.toFloat()
                        // 纯单色模板方差为 0 时可能出现 NaN/Infinity，过滤掉防止污染最高分
                        if (!groupBest.isFinite()) return 0f
                        if (groupBest > bestSeen) bestSeen = groupBest
                        if (groupBest > tplBestScore) tplBestScore = groupBest
                        if (groupBest < safeThreshold) return groupBest

                        // 本档门槛抬到 max(阈值, 最高分×0.85)，防止弱噪声峰刷屏
                        val gate = maxOf(safeThreshold, groupBest * 0.85f)
                        mask = Mat()
                        mask8 = Mat()
                        nonZero = Mat()
                        Imgproc.threshold(result, mask, gate.toDouble(), 255.0, Imgproc.THRESH_BINARY)
                        // 关键：threshold 输出仍为 CV_32F，findNonZero 只接收 CV_8UC1，必须转 8 位
                        mask.convertTo(mask8, CvType.CV_8UC1)
                        Core.findNonZero(mask8, nonZero)

                        val total = nonZero.rows()
                        // 峰太多时采用等间隔抽样，保证屏幕下半部分按钮也能进入候选
                        val step = if (total <= MAX_RAW_PEAKS) 1 else (total / MAX_RAW_PEAKS) + 1
                        var i = 0
                        while (i < total) {
                            val p = nonZero.get(i, 0)
                            i += step
                            if (p == null || p.size < 2) continue
                            val x = p[0].toInt()
                            val y = p[1].toInt()
                            if (x < 0 || y < 0 || x >= result.cols() || y >= result.rows()) continue
                            val score = result.get(y, x)?.getOrNull(0)?.toFloat() ?: continue
                            if (!score.isFinite() || score < gate) continue
                            peaks.add(Peak(x, y, sw, sh, score, s))
                            if (peaks.size >= MAX_TOTAL_PEAKS) break
                        }
                        return groupBest
                    } catch (t: Throwable) {
                        Log.w(TAG, "缩放档 ${"%.2f".format(s)}x 匹配异常", t)
                        if (firstError == null) {
                            firstError = "缩放 ${"%.2f".format(s)}x 匹配出错：${t.javaClass.simpleName}"
                        }
                        return 0f
                    } finally {
                        nonZero?.release()
                        mask8?.release()
                        mask?.release()
                        result?.release()
                        if (scaled != null && scaled !== tpl) scaled.release()
                    }
                }

                // 第一阶段：致密粗扫（若 1.00x 已高分命中 >=0.92，早停省去其余档位耗时）
                val candidates = scaleCandidates(fw, fh, curW, curH, multiScale)
                if (candidates.isEmpty()) {
                    invalidSizeCount++
                    continue
                }
                for (scale in candidates) {
                    val sc = runScale(scale)
                    if (sc > 0f) coarseScores.add(scale to sc)
                    if (sc >= maxOf(safeThreshold, FAST_EXIT_SCORE)) break
                }

                // 第二阶段：若粗扫未过阈值，取 Top-3 候选尺度各自做 ±3%/±6% 精扫，彻底解决跨分辨率略微缩放失配
                if (multiScale && tplBestScore in FINE_TRIGGER_SCORE..<safeThreshold && coarseScores.isNotEmpty()) {
                    val topAnchors = coarseScores
                        .filter { it.second >= FINE_TRIGGER_SCORE }
                        .sortedByDescending { it.second }
                        .take(3)
                        .map { it.first }
                    for (anchor in topAnchors) {
                        for (offset in FINE_OFFSETS) {
                            val sc = runScale(anchor * offset)
                            if (sc >= maxOf(safeThreshold, FAST_EXIT_SCORE)) break
                        }
                        if (tplBestScore >= safeThreshold) break
                    }
                }
            }

            if (triedScales.isEmpty() && invalidSizeCount > 0) {
                return@synchronized RecognitionResult(
                    engine = RecognitionEngine.OPENCV,
                    status = RecognitionStatus.INVALID_TEMPLATE_SIZE,
                    matched = false,
                    threshold = safeThreshold,
                    frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                    displayId = displayId,
                    elapsedMs = elapsed(),
                    message = "模板尺寸（${tw}×$th）相对测试图（${fw}×$fh）不合法（过大或小于 4px），无法匹配",
                )
            }

            if (peaks.isEmpty()) {
                val status = if (firstError != null) RecognitionStatus.ERROR else RecognitionStatus.LOW_SCORE
                val reason = if (firstError != null) {
                    "$firstError；已测档位最高分 ${"%.3f".format(bestSeen)}，阈值 ${"%.2f".format(safeThreshold)}"
                } else {
                    "未找到目标：最高匹配分 ${"%.3f".format(bestSeen)} 低于阈值 ${"%.2f".format(safeThreshold)}（共试 ${triedScales.size} 档缩放）"
                }
                return@synchronized RecognitionResult(
                    engine = RecognitionEngine.OPENCV,
                    status = status,
                    matched = false,
                    bestScore = bestSeen.coerceIn(0f, 1f),
                    threshold = safeThreshold,
                    frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                    displayId = displayId,
                    elapsedMs = elapsed(),
                    scalesTried = triedScales.toList(),
                    message = reason,
                )
            }

            // 归一化坐标系 NMS 去重：不同缩放档在同一个按钮上重叠时只保留分数最高的框
            val targets = ArrayList<RecognitionTarget>(minOf(safeMaxHits, peaks.size))
            val keptCenters = ArrayList<Pair<Float, Float>>(minOf(safeMaxHits, peaks.size))
            for (p in peaks.sortedByDescending { it.score }) {
                if (targets.size >= safeMaxHits) break
                val box = BoundingBox(
                    left = p.x.coerceIn(0, fw),
                    top = p.y.coerceIn(0, fh),
                    right = (p.x + p.w).coerceIn(0, fw),
                    bottom = (p.y + p.h).coerceIn(0, fh),
                )
                val (nx, ny) = box.centerNorm(fw, fh)
                val wNorm = box.width.toFloat() / fw
                val hNorm = box.height.toFloat() / fh
                val radius = (minOf(wNorm, hNorm) * 0.5f).coerceAtLeast(MIN_NMS_RADIUS)

                val duplicated = keptCenters.any { (kx, ky) ->
                    val dx = kx - nx
                    val dy = ky - ny
                    dx * dx + dy * dy < radius * radius
                }
                if (duplicated) continue
                keptCenters.add(nx to ny)
                targets.add(
                    RecognitionTarget(
                        box = box,
                        score = p.score.coerceIn(0f, 1f),
                        scale = p.scale,
                    ),
                )
            }

            val topScore = targets.firstOrNull()?.score ?: bestSeen.coerceIn(0f, 1f)
            RecognitionResult(
                engine = RecognitionEngine.OPENCV,
                status = RecognitionStatus.SUCCESS,
                matched = targets.isNotEmpty(),
                targets = targets,
                bestScore = topScore,
                threshold = safeThreshold,
                frameWidth = fw, frameHeight = fh, templateWidth = tw, templateHeight = th,
                displayId = displayId,
                elapsedMs = elapsed(),
                scalesTried = triedScales.toList(),
                message = "",
            )
        }
    }

    /**
     * 安全把任意 Bitmap 转为单通道灰度 Mat（自动处理 HARDWARE / RGBA_F16 等非 ARGB_8888 位图）。
     * 调用方负责 release 返回的 Mat；此方法绝不回收传入的 [bmp]。
     */
    fun bitmapToGrayMat(bmp: Bitmap): Mat? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val src = if (bmp.config == Bitmap.Config.ARGB_8888) {
            bmp
        } else {
            bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        }
        var rgba: Mat? = null
        var gray: Mat? = null
        return try {
            rgba = Mat()
            gray = Mat()
            Utils.bitmapToMat(src, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val result = gray
            gray = null // 转交所有权给调用方，finally 不释放
            result
        } catch (t: Throwable) {
            Log.e(TAG, "Bitmap 转灰度 Mat 失败：${bmp.width}x${bmp.height} config=${bmp.config}", t)
            null
        } finally {
            rgba?.release()
            gray?.release()
            if (src !== bmp && !src.isRecycled) src.recycle()
        }
    }

    /**
     * 快速整屏宽松场景相似度（用于两段式识别的「整屏场景初筛」）：
     * 把两张灰度图统一缩到 160px 宽 + 轻微高斯模糊后算归一化相关系数（TM_CCOEFF_NORMED），
     * 耗时仅 ~4ms，能忽略 3D 游戏人物微小摆动和边缘小字变化，稳稳判断「是不是到了这个页面」。
     */
    fun quickSceneSimilarity(frameGray: Mat, sceneGray: Mat): Float {
        if (!init() || frameGray.empty() || sceneGray.empty()) return 0f
        val targetW = 160.0
        val targetH = (targetW * sceneGray.rows().toDouble() / sceneGray.cols().coerceAtLeast(1)).coerceIn(48.0, 320.0)
        val sz = Size(targetW, targetH)
        var fSmall: Mat? = null
        var sSmall: Mat? = null
        var res: Mat? = null
        return try {
            fSmall = Mat()
            sSmall = Mat()
            Imgproc.resize(frameGray, fSmall, sz, 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.resize(sceneGray, sSmall, sz, 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.GaussianBlur(fSmall, fSmall, Size(3.0, 3.0), 0.0)
            Imgproc.GaussianBlur(sSmall, sSmall, Size(3.0, 3.0), 0.0)
            res = Mat()
            Imgproc.matchTemplate(fSmall, sSmall, res, Imgproc.TM_CCOEFF_NORMED)
            val score = Core.minMaxLoc(res).maxVal.toFloat()
            if (score.isNaN()) 0f else score.coerceIn(0f, 1f)
        } catch (t: Throwable) {
            Log.w(TAG, "quickSceneSimilarity 失败：${t.message}")
            0f
        } finally {
            res?.release()
            sSmall?.release()
            fSmall?.release()
        }
    }

    /**
     * 计算两张同尺寸位图的抽样像素变化率（0~1），用于模式 C 真点击后验证画面是否真的变化。
     */
    fun diffRatio(before: Bitmap, after: Bitmap): Float {
        if (before.isRecycled || after.isRecycled) return -1f
        if (before.width != after.width || before.height != after.height) return -1f
        val stepX = (before.width / 32).coerceAtLeast(1)
        val stepY = (before.height / 32).coerceAtLeast(1)
        var changed = 0
        var total = 0
        var y = stepY / 2
        while (y < before.height) {
            var x = stepX / 2
            while (x < before.width) {
                val pa = before.getPixel(x, y)
                val pb = after.getPixel(x, y)
                val dr = abs(((pa shr 16) and 0xFF) - ((pb shr 16) and 0xFF))
                val dg = abs(((pa shr 8) and 0xFF) - ((pb shr 8) and 0xFF))
                val db = abs((pa and 0xFF) - (pb and 0xFF))
                if (dr + dg + db > 24) changed++
                total++
                x += stepX
            }
            y += stepY
        }
        return if (total == 0) -1f else changed.toFloat() / total
    }

    /**
     * 录制示教自动裁按钮图：以用户点击点 (nx, ny) 为中心，
     * 先在周围局部区域做 Canny 边缘 + 轮廓检测找包裹点击点的最小按钮外接框，
     * 找不到清晰轮廓时优雅降级为固定比例的居中按钮框，并返回 (裁剪后的按钮图, [left, top, right, bottom])。
     */
    fun autoCropAroundPoint(
        frame: Bitmap,
        nx: Float,
        ny: Float,
    ): Pair<Bitmap, FloatArray>? {
        if (frame.isRecycled || frame.width < 32 || frame.height < 32) return null
        val fw = frame.width
        val fh = frame.height
        val cx = (nx.coerceIn(0f, 1f) * fw).toInt().coerceIn(0, fw - 1)
        val cy = (ny.coerceIn(0f, 1f) * fh).toInt().coerceIn(0, fh - 1)

        var chosenLeft = -1
        var chosenTop = -1
        var chosenRight = -1
        var chosenBottom = -1

        if (init()) {
            val halfPatchW = (fw * 0.14f).toInt().coerceIn(90, 320)
            val halfPatchH = (fh * 0.11f).toInt().coerceIn(70, 240)
            val pLeft = (cx - halfPatchW).coerceAtLeast(0)
            val pTop = (cy - halfPatchH).coerceAtLeast(0)
            val pRight = (cx + halfPatchW).coerceAtMost(fw)
            val pBottom = (cy + halfPatchH).coerceAtMost(fh)
            val pW = pRight - pLeft
            val pH = pBottom - pTop

            if (pW >= 40 && pH >= 40) {
                var patchBmp: Bitmap? = null
                var gray: Mat? = null
                var blur: Mat? = null
                var edges: Mat? = null
                var kernel: Mat? = null
                var hierarchy: Mat? = null
                val contours = ArrayList<MatOfPoint>()
                try {
                    patchBmp = Bitmap.createBitmap(frame, pLeft, pTop, pW, pH)
                    gray = bitmapToGrayMat(patchBmp)
                    if (gray != null && !gray.empty()) {
                        blur = Mat()
                        edges = Mat()
                        hierarchy = Mat()
                        Imgproc.GaussianBlur(gray, blur, Size(3.0, 3.0), 0.0)
                        Imgproc.Canny(blur, edges, 45.0, 135.0)
                        kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
                        Imgproc.dilate(edges, edges, kernel)
                        Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

                        val localCx = cx - pLeft
                        val localCy = cy - pTop
                        val maxBtnW = (fw * 0.42f).toInt().coerceAtLeast(96)
                        val maxBtnH = (fh * 0.22f).toInt().coerceAtLeast(72)
                        var bestArea = Int.MAX_VALUE

                        for (cnt in contours) {
                            val r = Imgproc.boundingRect(cnt)
                            if (r.width < 32 || r.height < 24 || r.width > maxBtnW || r.height > maxBtnH) continue
                            val containsTap = localCx in r.x..(r.x + r.width) && localCy in r.y..(r.y + r.height)
                            val nearCenter = abs((r.x + r.width / 2) - localCx) <= 28 && abs((r.y + r.height / 2) - localCy) <= 28
                            if (!containsTap && !nearCenter) continue
                            val area = r.width * r.height
                            if (area < bestArea) {
                                bestArea = area
                                val pad = 6
                                chosenLeft = (pLeft + r.x - pad).coerceIn(0, fw - 2)
                                chosenTop = (pTop + r.y - pad).coerceIn(0, fh - 2)
                                chosenRight = (pLeft + r.x + r.width + pad).coerceIn(chosenLeft + 16, fw)
                                chosenBottom = (pTop + r.y + r.height + pad).coerceIn(chosenTop + 16, fh)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "autoCropAroundPoint 轮廓检测降级：${t.message}")
                } finally {
                    contours.forEach { runCatching { it.release() } }
                    hierarchy?.release()
                    kernel?.release()
                    edges?.release()
                    blur?.release()
                    gray?.release()
                    patchBmp?.let { if (!it.isRecycled) it.recycle() }
                }
            }
        }

        if (chosenLeft < 0 || chosenRight - chosenLeft < 24 || chosenBottom - chosenTop < 20) {
            val boxW = (fw * 0.12f).toInt().coerceIn(76, 220)
            val boxH = (fh * 0.068f).toInt().coerceIn(56, 148)
            chosenLeft = (cx - boxW / 2).coerceIn(0, (fw - boxW).coerceAtLeast(0))
            chosenTop = (cy - boxH / 2).coerceIn(0, (fh - boxH).coerceAtLeast(0))
            chosenRight = (chosenLeft + boxW).coerceAtMost(fw)
            chosenBottom = (chosenTop + boxH).coerceAtMost(fh)
        }

        val cw = (chosenRight - chosenLeft).coerceAtLeast(16)
        val ch = (chosenBottom - chosenTop).coerceAtLeast(16)
        val cropped = runCatching { Bitmap.createBitmap(frame, chosenLeft, chosenTop, cw, ch) }.getOrNull() ?: return null
        val norm = floatArrayOf(
            (chosenLeft.toFloat() / fw).coerceIn(0f, 1f),
            (chosenTop.toFloat() / fh).coerceIn(0f, 1f),
            (chosenRight.toFloat() / fw).coerceIn(0f, 1f),
            (chosenBottom.toFloat() / fh).coerceIn(0f, 1f),
        )
        return cropped to norm
    }

    private data class Peak(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val score: Float,
        val scale: Float,
    )
}
