package com.xiaoti.auto.automation

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.xiaoti.auto.MainActivity
import com.xiaoti.auto.ocr.OcrEngine
import com.xiaoti.auto.virtual.VirtualScreenClient
import com.xiaoti.auto.vision.LocalVision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot

/**
 * 视觉录制示教引擎（边点边建识别规则，绝不是死板的坐标回放！）：
 *
 * 用户在悬浮窗副屏画面里正常点一遍流程，每次点击时：
 * 1. 点击前抢先抓下当前已扶正画面（确保按钮还没消失）；
 * 2. 立刻把真实点击转发给副屏，手感零卡顿；
 * 3. 后台自动用 OpenCV 轮廓检测以点击点为中心裁出按钮模板图 + 锁定 ROI 区域；
 * 4. 把整帧缩存为宽松页面场景图，并用局部 OCR 给步骤自动起名；
 * 5. 自动测一遍自识别分数 + 判断是否与上一步同页连点（便于一键合并为动作链）。
 */
object TeachRecorder {

    private const val TAG = "XiaoTi-Teach"

    enum class Mode { IDLE, RECORDING, REVIEWING }

    data class RecordedStep(
        val uid: String,
        val frame: Bitmap,
        val sceneBitmap: Bitmap,
        val buttonBitmap: Bitmap,
        /** 按钮在原图上的归一化矩形 [left, top, right, bottom] */
        val buttonNormRect: FloatArray,
        val tapNx: Float,
        val tapNy: Float,
        val autoName: String,
        val ocrHint: String,
        val selfScore: Float,
        val deltaMs: Long,
        val sameSceneAsPrev: Boolean,
    )

    data class State(
        val mode: Mode = Mode.IDLE,
        val targetPackage: String = "",
        val steps: List<RecordedStep> = emptyList(),
        val processingCount: Int = 0,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    @Volatile private var lastTapAtMs: Long = 0L

    fun startRecording(packageName: String) {
        if (AutomationRunner.isRunning()) {
            AutomationRunner.pause()
        }
        clearStepsInternal()
        lastTapAtMs = 0L
        _state.value = State(
            mode = Mode.RECORDING,
            targetPackage = packageName,
            steps = emptyList(),
            processingCount = 0,
        )
        RunLog.record(RunLog.Kind.SYS, text = "🔴 开始视觉录制示教（目标：$packageName）")
    }

    /**
     * 拦截悬浮窗点击：先抓点击前画面，立刻转发真实点击，后台异步生成视觉识别步骤。
     */
    fun recordTapAndForward(context: Context, nx: Float, ny: Float) {
        val now = System.currentTimeMillis()
        val delta = if (lastTapAtMs > 0L) (now - lastTapAtMs).coerceIn(200L, 15_000L) else 800L
        lastTapAtMs = now

        _state.value = _state.value.copy(processingCount = _state.value.processingCount + 1)

        scope.launch {
            // 1. 点击前抢先抓帧
            val preFrame = withContext(Dispatchers.IO) {
                VirtualScreenClient.grabLatestBitmap() ?: VirtualScreenClient.grabFrameForOcr(92)?.let {
                    BitmapFactory.decodeByteArray(it, 0, it.size)
                }
            }
            // 2. 立刻转发真实点击给副屏，绝不拖慢用户手感
            withContext(Dispatchers.IO) {
                VirtualScreenClient.tap(nx, ny)
            }

            if (preFrame == null || preFrame.isRecycled) {
                _state.value = _state.value.copy(processingCount = (_state.value.processingCount - 1).coerceAtLeast(0))
                return@launch
            }

            try {
                // 3. 自动轮廓裁出按钮模板
                val cropped = LocalVision.autoCropAroundPoint(preFrame, nx, ny)
                if (cropped == null) {
                    if (!preFrame.isRecycled) preFrame.recycle()
                    return@launch
                }
                val (btnBmp, normRect) = cropped

                // 4. 生成 480px 整屏场景初筛图
                val sceneBmp = shrinkBitmap(preFrame, 480)

                // 5. 局部 OCR 自动给步骤起名
                val ocrHint = extractNearbyText(preFrame, nx, ny)
                val stepNum = _state.value.steps.size + 1
                val autoName = if (ocrHint.isNotBlank()) "点「$ocrHint」" else "录制步骤 #$stepNum"

                // 6. 单尺度自识别分数检查（低分会在审阅页标黄提示重框）
                val selfScore = runCatching {
                    LocalVision.match(preFrame, btnBmp, threshold = 0.65f, multiScale = false, maxHits = 1).bestScore
                }.getOrDefault(0f)

                // 7. 判断是否与上一步在同一页面连点（相似度 >= 0.90 且间隔 < 3.2s）
                val prevScene = _state.value.steps.lastOrNull()?.sceneBitmap
                val sameScene = if (prevScene != null && !prevScene.isRecycled && delta < 3200L) {
                    computeSceneSim(prevScene, sceneBmp) >= 0.90f
                } else {
                    false
                }

                val recorded = RecordedStep(
                    uid = "teach_${System.currentTimeMillis().toString(36)}_$stepNum",
                    frame = preFrame,
                    sceneBitmap = sceneBmp,
                    buttonBitmap = btnBmp,
                    buttonNormRect = normRect,
                    tapNx = nx,
                    tapNy = ny,
                    autoName = autoName,
                    ocrHint = ocrHint,
                    selfScore = selfScore,
                    deltaMs = delta,
                    sameSceneAsPrev = sameScene,
                )

                val cur = _state.value
                if (cur.mode == Mode.RECORDING) {
                    _state.value = cur.copy(
                        steps = cur.steps + recorded,
                        processingCount = (cur.processingCount - 1).coerceAtLeast(0),
                    )
                    RunLog.record(
                        RunLog.Kind.SYS,
                        text = "🔴 已录第 ${cur.steps.size + 1} 步「$autoName」自检 ${(selfScore * 100).toInt()}%" +
                            if (sameScene) "（同页连点，可合并动作链）" else "",
                    )
                } else {
                    recycleStep(recorded)
                    _state.value = cur.copy(processingCount = (cur.processingCount - 1).coerceAtLeast(0))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "录制单步处理异常：${t.message}")
                _state.value = _state.value.copy(processingCount = (_state.value.processingCount - 1).coerceAtLeast(0))
            }
        }
    }

    fun renameStep(uid: String, newName: String) {
        _state.value = _state.value.copy(
            steps = _state.value.steps.map { if (it.uid == uid) it.copy(autoName = newName) else it },
        )
    }

    fun updateStepCrop(uid: String, newButton: Bitmap, newNormRect: FloatArray) {
        _state.value = _state.value.copy(
            steps = _state.value.steps.map { st ->
                if (st.uid != uid) st
                else {
                    val newScore = runCatching {
                        LocalVision.match(st.frame, newButton, threshold = 0.65f, multiScale = false, maxHits = 1).bestScore
                    }.getOrDefault(st.selfScore)
                    st.copy(buttonBitmap = newButton, buttonNormRect = newNormRect, selfScore = newScore)
                }
            },
        )
    }

    fun removeStep(uid: String) {
        val target = _state.value.steps.firstOrNull { it.uid == uid }
        _state.value = _state.value.copy(steps = _state.value.steps.filterNot { it.uid == uid })
        target?.let { recycleStep(it) }
    }

    fun finishToReview(context: Context) {
        val cur = _state.value
        if (cur.steps.isEmpty()) {
            cancel()
            return
        }
        _state.value = cur.copy(mode = Mode.REVIEWING)
        runCatching {
            context.applicationContext.startActivity(
                Intent(context.applicationContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    fun cancel() {
        clearStepsInternal()
        _state.value = State(mode = Mode.IDLE)
    }

    private fun clearStepsInternal() {
        val old = _state.value.steps
        old.forEach { recycleStep(it) }
    }

    private fun recycleStep(st: RecordedStep) {
        if (!st.buttonBitmap.isRecycled) runCatching { st.buttonBitmap.recycle() }
        if (st.sceneBitmap !== st.frame && !st.sceneBitmap.isRecycled) runCatching { st.sceneBitmap.recycle() }
        if (!st.frame.isRecycled) runCatching { st.frame.recycle() }
    }

    private suspend fun extractNearbyText(frame: Bitmap, nx: Float, ny: Float): String {
        val fw = frame.width
        val fh = frame.height
        val pw = (fw * 0.28f).toInt().coerceIn(140, fw)
        val ph = (fh * 0.14f).toInt().coerceIn(80, fh)
        val left = ((nx * fw).toInt() - pw / 2).coerceIn(0, (fw - pw).coerceAtLeast(0))
        val top = ((ny * fh).toInt() - ph / 2).coerceIn(0, (fh - ph).coerceAtLeast(0))
        val patch = runCatching { Bitmap.createBitmap(frame, left, top, pw, ph) }.getOrNull() ?: return ""
        return try {
            val ocr = OcrEngine.recognize(patch)
            val best = ocr.lines
                .filter { it.text.trim().length in 1..10 }
                .minByOrNull { hypot((it.nx - 0.5f).toDouble(), (it.ny - 0.5f).toDouble()) }
            best?.text?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        } finally {
            if (!patch.isRecycled) patch.recycle()
        }
    }

    private fun computeSceneSim(a: Bitmap, b: Bitmap): Float {
        val ma = LocalVision.bitmapToGrayMat(a) ?: return 0f
        val mb = LocalVision.bitmapToGrayMat(b) ?: run { ma.release(); return 0f }
        return try {
            LocalVision.quickSceneSimilarity(ma, mb)
        } finally {
            ma.release()
            mb.release()
        }
    }

    private fun shrinkBitmap(src: Bitmap, maxSide: Int): Bitmap {
        if (src.width <= maxSide && src.height <= maxSide) {
            return src.copy(Bitmap.Config.ARGB_8888, false) ?: src
        }
        val scale = maxSide.toFloat() / maxOf(src.width, src.height).coerceAtLeast(1)
        return Bitmap.createScaledBitmap(
            src,
            (src.width * scale).toInt().coerceAtLeast(1),
            (src.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }
}
