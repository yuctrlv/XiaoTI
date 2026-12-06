package com.xiaoti.auto.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 实验室单步日志状态 */
enum class StepState(val tag: String) {
    OK("成功"),
    FAIL("失败"),
    SKIP("未执行"),
    INFO("提示"),
}

/** 一条步骤执行日志，展示成 `[成功] OpenCV 初始化` 的直观形式 */
data class StepLog(
    val state: StepState,
    val message: String,
) {
    fun formatLine(): String = "[${state.tag}] $message"
}

/**
 * 已保存的一条调试记录摘要，存盘目录独立位于 filesDir/lab_records/。
 */
data class LabRecord(
    val id: String,
    val savedAt: Long,
    val sourceLabel: String,
    val modeLabel: String,
    val statusLabel: String,
    val matched: Boolean,
    val bestScore: Float,
    val threshold: Float,
    val frameWidth: Int,
    val frameHeight: Int,
    val templateWidth: Int,
    val templateHeight: Int,
    val rawBoxDesc: String,
    val centerDesc: String,
    val tapDesc: String,
    val displayId: Int?,
    val elapsedMs: Long,
    val reason: String,
    val stepLines: List<String>,
    val frameFile: File,
    val templateFile: File,
    val annotatedFile: File,
)

/**
 * 已保存的测试画面样本（例如从虚拟副屏抓下来存成样本，关掉目标软件也能反复测试）。
 * 存盘目录独立在 filesDir/lab_samples/。
 */
data class LabSample(
    val id: String,
    val label: String,
    val savedAt: Long,
    val width: Int,
    val height: Int,
    val displayId: Int?,
    val imageFile: File,
)

object LabRecordStore {

    private const val TAG = "XiaoTi-LabStore"
    private const val RECORDS_DIR = "lab_records"
    private const val SAMPLES_DIR = "lab_samples"
    private const val MAX_RECORDS = 30
    private const val MAX_SAMPLES = 20

    private fun recordsDir(context: Context): File = File(context.filesDir, RECORDS_DIR)
    private fun samplesDir(context: Context): File = File(context.filesDir, SAMPLES_DIR)

    /**
     * 把一次完整调试记录落盘：
     * - frame.png（原始测试图）
     * - template.png（模板图）
     * - annotated.png（绘制了识别框、编号和模拟点击靶心的结果图）
     * - meta.json（分数、原始识别坐标、最终点击坐标、Display ID、耗时、错误与步骤日志）
     */
    fun saveRecord(
        context: Context,
        frame: Bitmap,
        template: Bitmap,
        result: RecognitionResult,
        selectedTargetIndex: Int,
        tapPlan: TapPlan?,
        sourceLabel: String,
        modeLabel: String,
        tapReceipt: String,
        steps: List<StepLog>,
    ): Result<LabRecord> = runCatching {
        val now = System.currentTimeMillis()
        val id = "rec_${SimpleDateFormat("MMdd_HHmmss_SSS", Locale.US).format(Date(now))}"
        val dir = File(recordsDir(context), id).apply { mkdirs() }

        val frameFile = File(dir, "frame.png")
        val templateFile = File(dir, "template.png")
        val annotatedFile = File(dir, "annotated.png")
        val metaFile = File(dir, "meta.json")

        writePng(frame, frameFile)
        writePng(template, templateFile)

        val annotated = renderAnnotatedBitmap(frame, result, selectedTargetIndex, tapPlan)
        try {
            writePng(annotated, annotatedFile)
        } finally {
            if (!annotated.isRecycled) annotated.recycle()
        }

        val chosen = result.targets.getOrNull(selectedTargetIndex) ?: result.primary
        val rawBoxDesc = chosen?.let {
            "左上(${it.box.left},${it.box.top}) 宽${it.box.width}×高${it.box.height} @${"%.2f".format(it.scale)}x"
        } ?: "无"
        val centerDesc = chosen?.let {
            val (nx, ny) = it.box.centerNorm(result.frameWidth, result.frameHeight)
            "像素(${it.box.centerX},${it.box.centerY}) 比例(${"%.1f".format(nx * 100)}%,${"%.1f".format(ny * 100)}%)"
        } ?: "无"
        val tapDesc = when {
            tapPlan != null && tapReceipt.isNotBlank() ->
                "目标(${tapPlan.screenX},${tapPlan.screenY}) | $tapReceipt"
            tapPlan != null ->
                "预计(${tapPlan.screenX},${tapPlan.screenY}) 比例(${"%.3f".format(tapPlan.nx)},${"%.3f".format(tapPlan.ny)})"
            else -> "未计算"
        }

        val stepLines = steps.map { it.formatLine() }
        val meta = JSONObject().apply {
            put("id", id)
            put("savedAt", now)
            put("sourceLabel", sourceLabel)
            put("modeLabel", modeLabel)
            put("statusLabel", result.status.label)
            put("matched", result.matched)
            put("bestScore", result.bestScore.toDouble())
            put("threshold", result.threshold.toDouble())
            put("frameWidth", result.frameWidth)
            put("frameHeight", result.frameHeight)
            put("templateWidth", result.templateWidth)
            put("templateHeight", result.templateHeight)
            put("rawBoxDesc", rawBoxDesc)
            put("centerDesc", centerDesc)
            put("tapDesc", tapDesc)
            put("displayId", tapPlan?.displayId ?: result.displayId ?: -1)
            put("elapsedMs", result.elapsedMs)
            put("reason", result.message)
            put("steps", JSONArray(stepLines))
        }
        metaFile.writeText(meta.toString(2))

        pruneOldRecords(context)

        LabRecord(
            id = id,
            savedAt = now,
            sourceLabel = sourceLabel,
            modeLabel = modeLabel,
            statusLabel = result.status.label,
            matched = result.matched,
            bestScore = result.bestScore,
            threshold = result.threshold,
            frameWidth = result.frameWidth,
            frameHeight = result.frameHeight,
            templateWidth = result.templateWidth,
            templateHeight = result.templateHeight,
            rawBoxDesc = rawBoxDesc,
            centerDesc = centerDesc,
            tapDesc = tapDesc,
            displayId = tapPlan?.displayId ?: result.displayId,
            elapsedMs = result.elapsedMs,
            reason = result.message,
            stepLines = stepLines,
            frameFile = frameFile,
            templateFile = templateFile,
            annotatedFile = annotatedFile,
        )
    }.onFailure {
        Log.e(TAG, "保存调试记录失败", it)
    }

    /** 列出所有已保存记录（最新在前） */
    fun listRecords(context: Context): List<LabRecord> {
        val root = recordsDir(context)
        if (!root.isDirectory) return emptyList()
        return root.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir -> parseRecord(dir) }
            ?.sortedByDescending { it.savedAt }
            ?: emptyList()
    }

    fun deleteRecord(context: Context, id: String) {
        runCatching {
            val safe = id.substringAfterLast('/').substringAfterLast('\\')
            if (safe.isBlank() || safe == "." || safe == "..") return
            File(recordsDir(context), safe).deleteRecursively()
        }
    }

    /** 把当前画面（例如虚拟副屏截图）保存为本地测试样本，便于不启目标软件反复复测 */
    fun saveSample(
        context: Context,
        frame: Bitmap,
        labelPrefix: String,
        displayId: Int?,
    ): Result<LabSample> = runCatching {
        val now = System.currentTimeMillis()
        val timeText = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(now))
        val id = "smp_${SimpleDateFormat("MMdd_HHmmss_SSS", Locale.US).format(Date(now))}"
        val dir = samplesDir(context).apply { mkdirs() }
        val imgFile = File(dir, "$id.png")
        val metaFile = File(dir, "$id.json")

        writePng(frame, imgFile)
        val label = "$labelPrefix · $timeText"
        val meta = JSONObject().apply {
            put("id", id)
            put("label", label)
            put("savedAt", now)
            put("width", frame.width)
            put("height", frame.height)
            put("displayId", displayId ?: -1)
        }
        metaFile.writeText(meta.toString(2))
        pruneOldSamples(context)

        LabSample(
            id = id,
            label = label,
            savedAt = now,
            width = frame.width,
            height = frame.height,
            displayId = displayId,
            imageFile = imgFile,
        )
    }.onFailure {
        Log.e(TAG, "保存测试样本失败", it)
    }

    fun listSamples(context: Context): List<LabSample> {
        val dir = samplesDir(context)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { metaFile -> parseSample(dir, metaFile) }
            ?.sortedByDescending { it.savedAt }
            ?: emptyList()
    }

    fun deleteSample(context: Context, id: String) {
        runCatching {
            val safe = id.substringAfterLast('/').substringAfterLast('\\')
            if (safe.isBlank() || safe == "." || safe == "..") return
            val dir = samplesDir(context)
            File(dir, "$safe.png").delete()
            File(dir, "$safe.json").delete()
        }
    }

    /**
     * 在测试图副本上绘制 OpenCV 识别框、分数标签和模拟点击靶心，用于保存可视结果图。
     * 绝不修改或回收传入的原图 [frame]。
     */
    fun renderAnnotatedBitmap(
        frame: Bitmap,
        result: RecognitionResult,
        selectedTargetIndex: Int,
        tapPlan: TapPlan?,
    ): Bitmap {
        val out = frame.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val baseStroke = (minOf(out.width, out.height) / 220f).coerceIn(3f, 8f)
        val textSize = (minOf(out.width, out.height) / 36f).coerceIn(22f, 44f)

        val selectedBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34C759")
            style = Paint.Style.STROKE
            strokeWidth = baseStroke * 1.4f
        }
        val otherBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9934C759")
            style = Paint.Style.STROKE
            strokeWidth = baseStroke
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34C759")
            style = Paint.Style.FILL
        }
        val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC141414")
            style = Paint.Style.FILL
        }
        val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize
            isFakeBoldText = true
        }

        result.targets.forEachIndexed { idx, target ->
            val b = target.box
            val isSelected = idx == selectedTargetIndex
            canvas.drawRect(
                b.left.toFloat(),
                b.top.toFloat(),
                b.right.toFloat(),
                b.bottom.toFloat(),
                if (isSelected) selectedBoxPaint else otherBoxPaint,
            )
            canvas.drawCircle(b.centerX.toFloat(), b.centerY.toFloat(), baseStroke * 1.5f, dotPaint)

            val label = "#${idx + 1} ${"%.2f".format(target.score)}"
            val pad = textSize * 0.25f
            val tw = tagTextPaint.measureText(label)
            val th = textSize * 1.15f
            val tagLeft = b.left.toFloat().coerceIn(0f, (out.width - tw - pad * 2).coerceAtLeast(0f))
            val tagTop = (b.top - th - pad).let { if (it < 0f) b.top.toFloat() else it }
            canvas.drawRoundRect(
                RectF(tagLeft, tagTop, tagLeft + tw + pad * 2, tagTop + th),
                pad,
                pad,
                tagBgPaint,
            )
            canvas.drawText(label, tagLeft + pad, tagTop + textSize * 0.92f, tagTextPaint)
        }

        // 若经过模拟点击或真实点击，额外画出醒目的橙色十字靶心
        if (tapPlan != null) {
            val cx = tapPlan.frameCenterX.toFloat()
            val cy = tapPlan.frameCenterY.toFloat()
            val r = (minOf(out.width, out.height) / 28f).coerceIn(18f, 44f)
            val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FF9F0A")
                style = Paint.Style.STROKE
                strokeWidth = baseStroke * 1.3f
            }
            val crossFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#44FF9F0A")
                style = Paint.Style.FILL
            }
            canvas.drawCircle(cx, cy, r, crossFill)
            canvas.drawCircle(cx, cy, r, crossPaint)
            canvas.drawLine(cx - r * 1.4f, cy, cx + r * 1.4f, cy, crossPaint)
            canvas.drawLine(cx, cy - r * 1.4f, cx, cy + r * 1.4f, crossPaint)
        }

        return out
    }

    private fun parseRecord(dir: File): LabRecord? = runCatching {
        val metaFile = File(dir, "meta.json")
        if (!metaFile.isFile) return null
        val o = JSONObject(metaFile.readText())
        val stepsArr = o.optJSONArray("steps") ?: JSONArray()
        val steps = (0 until stepsArr.length()).map { stepsArr.optString(it) }
        val rawDisp = o.optInt("displayId", -1)
        LabRecord(
            id = o.optString("id", dir.name),
            savedAt = o.optLong("savedAt", dir.lastModified()),
            sourceLabel = o.optString("sourceLabel", "未知来源"),
            modeLabel = o.optString("modeLabel", "仅识别"),
            statusLabel = o.optString("statusLabel", ""),
            matched = o.optBoolean("matched", false),
            bestScore = o.optDouble("bestScore", 0.0).toFloat(),
            threshold = o.optDouble("threshold", 0.82).toFloat(),
            frameWidth = o.optInt("frameWidth", 0),
            frameHeight = o.optInt("frameHeight", 0),
            templateWidth = o.optInt("templateWidth", 0),
            templateHeight = o.optInt("templateHeight", 0),
            rawBoxDesc = o.optString("rawBoxDesc", "无"),
            centerDesc = o.optString("centerDesc", "无"),
            tapDesc = o.optString("tapDesc", "未计算"),
            displayId = rawDisp.takeIf { it >= 0 },
            elapsedMs = o.optLong("elapsedMs", 0L),
            reason = o.optString("reason", ""),
            stepLines = steps,
            frameFile = File(dir, "frame.png"),
            templateFile = File(dir, "template.png"),
            annotatedFile = File(dir, "annotated.png"),
        )
    }.getOrNull()

    private fun parseSample(dir: File, metaFile: File): LabSample? = runCatching {
        val o = JSONObject(metaFile.readText())
        val id = o.optString("id").ifBlank { metaFile.nameWithoutExtension }
        val imgFile = File(dir, "$id.png")
        if (!imgFile.isFile) return null
        val rawDisp = o.optInt("displayId", -1)
        LabSample(
            id = id,
            label = o.optString("label", id),
            savedAt = o.optLong("savedAt", metaFile.lastModified()),
            width = o.optInt("width", 0),
            height = o.optInt("height", 0),
            displayId = rawDisp.takeIf { it >= 0 },
            imageFile = imgFile,
        )
    }.getOrNull()

    private fun writePng(bmp: Bitmap, dest: File) {
        dest.parentFile?.mkdirs()
        dest.outputStream().use { out ->
            check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG 写入失败：${dest.name}" }
        }
    }

    private fun pruneOldRecords(context: Context) {
        val all = listRecords(context)
        if (all.size > MAX_RECORDS) {
            all.drop(MAX_RECORDS).forEach { deleteRecord(context, it.id) }
        }
    }

    private fun pruneOldSamples(context: Context) {
        val all = listSamples(context)
        if (all.size > MAX_SAMPLES) {
            all.drop(MAX_SAMPLES).forEach { deleteSample(context, it.id) }
        }
    }
}
