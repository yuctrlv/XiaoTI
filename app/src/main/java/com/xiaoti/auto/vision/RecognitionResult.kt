package com.xiaoti.auto.vision

import com.xiaoti.auto.ocr.OcrEngine

/**
 * 识别引擎类型。
 * 当前接入 OCR 和 OpenCV，YOLO 仅预留枚举与接口，暂不实现。
 */
enum class RecognitionEngine(val label: String) {
    OCR("OCR 文字识别"),
    OPENCV("OpenCV 模板匹配"),
    YOLO("YOLO 目标检测（预留）"),
}

/**
 * 识别结果状态分类。
 *
 * 为什么要分这么细：以前只返回 true/false 或 null，用户看到「识别失败」根本不知道是
 * 没选好图、模板比整图大、OpenCV 没加载起来，还是单纯分数没过阈值。
 * 把状态拆开后，界面和日志都能直接说清具体卡在哪一环。
 */
enum class RecognitionStatus(val label: String) {
    SUCCESS("识别成功"),
    LOW_SCORE("匹配分数不足"),
    IMAGE_READ_ERROR("图片读取失败"),
    INVALID_TEMPLATE_SIZE("模板尺寸不合法"),
    ENGINE_NOT_READY("OpenCV 未就绪"),
    ERROR("识别异常"),
}

/**
 * 识别边界框，单位为原始测试图像的像素坐标（不是缩放后的预览坐标）。
 */
data class BoundingBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    /**
     * 换算成 0~1 的归一化中心比例，与 OCR 和 VirtualScreenClient.tap(nx, ny) 完全对齐。
     */
    fun centerNorm(frameWidth: Int, frameHeight: Int): Pair<Float, Float> {
        val w = frameWidth.coerceAtLeast(1).toFloat()
        val h = frameHeight.coerceAtLeast(1).toFloat()
        return (centerX / w).coerceIn(0f, 1f) to (centerY / h).coerceIn(0f, 1f)
    }
}

/**
 * 单个识别命中目标。
 * 一张画面里可能有多个相同按钮，每个目标保留独立的像素框、分数和命中缩放倍率，
 * 方便调试页让用户自由切换点哪一个。
 */
data class RecognitionTarget(
    val box: BoundingBox,
    val score: Float,
    /** OpenCV 命中这一处时所用的模板缩放倍率；OCR / YOLO 固定为 1.0 */
    val scale: Float = 1.0f,
    /** 附加标签：OCR 放识别文本，YOLO 放类别名，OpenCV 可为空 */
    val label: String = "",
)

/**
 * 准备发往点击模块的完整坐标转换计划。
 *
 * 模式 B（模拟点击）和模式 C（真实点击）共用这份计划，保证
 * 「模拟画出来的点」与「真实发给 Shizuku 的坐标」走完全相同的换算公式。
 */
data class TapPlan(
    val targetIndex: Int,
    val target: RecognitionTarget,
    /** 0~1 归一化比例坐标，直接传给 VirtualScreenClient.tapEx(nx, ny) */
    val nx: Float,
    val ny: Float,
    /** 原始测试图上的中心像素坐标 */
    val frameCenterX: Int,
    val frameCenterY: Int,
    /** 换算到目标副屏分辨率后的最终像素坐标（与 VirtualDisplayHost.tapEx 算法一致） */
    val screenX: Int,
    val screenY: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    /** 目标虚拟副屏的 Display ID；null 表示本地图片，没有对应副屏 */
    val displayId: Int?,
)

/**
 * 统一的识别结果结构。
 * OCR、OpenCV 以及未来扩展的 YOLO 都输出这一结构，再交给同一套坐标转换与点击逻辑处理。
 */
data class RecognitionResult(
    val engine: RecognitionEngine,
    val status: RecognitionStatus,
    val matched: Boolean,
    /** 所有命中目标，按置信度/分数从高到低排列 */
    val targets: List<RecognitionTarget> = emptyList(),
    /** 本次匹配见过的最高分数（未达阈值也如实保留，便于调参） */
    val bestScore: Float = 0f,
    val threshold: Float = 0f,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val templateWidth: Int = 0,
    val templateHeight: Int = 0,
    /** 对应的副屏 Display ID；本地相册/样本图时为 null，绝不编造数字 */
    val displayId: Int? = null,
    val elapsedMs: Long = 0L,
    val scalesTried: List<Float> = emptyList(),
    /** 失败或未命中的可读说明；成功时为空串 */
    val message: String = "",
) {
    /** 最高分的默认目标 */
    val primary: RecognitionTarget? get() = targets.firstOrNull()

    /**
     * 计算第 [targetIndex] 个命中目标的点击坐标。
     * 换算公式与服务端 VirtualDisplayHost.tapEx 保持逐字一致：
     *   screenX = (nx.coerceIn(0f, 1f) * screenW).toInt()
     *   screenY = (ny.coerceIn(0f, 1f) * screenH).toInt()
     */
    fun buildTapPlan(
        targetIndex: Int = 0,
        displayWidth: Int = frameWidth,
        displayHeight: Int = frameHeight,
        targetDisplayId: Int? = displayId,
    ): TapPlan? {
        val target = targets.getOrNull(targetIndex) ?: return null
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val (nx, ny) = target.box.centerNorm(frameWidth, frameHeight)
        val screenW = displayWidth.coerceAtLeast(1)
        val screenH = displayHeight.coerceAtLeast(1)
        return TapPlan(
            targetIndex = targetIndex,
            target = target,
            nx = nx,
            ny = ny,
            frameCenterX = target.box.centerX,
            frameCenterY = target.box.centerY,
            screenX = (nx.coerceIn(0f, 1f) * screenW).toInt(),
            screenY = (ny.coerceIn(0f, 1f) * screenH).toInt(),
            screenWidth = screenW,
            screenHeight = screenH,
            displayId = targetDisplayId,
        )
    }

    companion object {
        /**
         * 将现有 OcrEngine 的输出包装成统一的 RecognitionResult。
         * 不修改 OcrEngine 的任何实现，保证 OCR 现有链路零改动。
         */
        fun fromOcr(
            ocr: OcrEngine.Result,
            frameWidth: Int,
            frameHeight: Int,
            displayId: Int? = null,
            elapsedMs: Long = 0L,
        ): RecognitionResult {
            val targets = ocr.lines.map { line ->
                RecognitionTarget(
                    box = BoundingBox(
                        left = line.rect.left,
                        top = line.rect.top,
                        right = line.rect.right,
                        bottom = line.rect.bottom,
                    ),
                    score = line.score,
                    label = line.text,
                )
            }
            return RecognitionResult(
                engine = RecognitionEngine.OCR,
                status = if (targets.isNotEmpty()) RecognitionStatus.SUCCESS else RecognitionStatus.LOW_SCORE,
                matched = targets.isNotEmpty(),
                targets = targets,
                bestScore = targets.maxOfOrNull { it.score } ?: 0f,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                displayId = displayId,
                elapsedMs = elapsedMs,
                message = if (targets.isEmpty()) "OCR 未识别到有效文字" else "",
            )
        }
    }
}

/**
 * 识别引擎扩展接口（为未来 YOLO 等检测引擎预留）。
 * 目前不引入推理模型，后续接入时直接实现该接口并输出 [RecognitionResult]。
 */
interface VisionRecognizer {
    val engine: RecognitionEngine
    val available: Boolean
}
