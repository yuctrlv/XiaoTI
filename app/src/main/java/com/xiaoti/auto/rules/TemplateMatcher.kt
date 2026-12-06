package com.xiaoti.auto.rules

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import com.xiaoti.auto.automation.RunnerPolicy
import com.xiaoti.auto.vision.LocalVision
import org.opencv.core.Mat
import org.opencv.core.Rect
import java.util.concurrent.ConcurrentHashMap

/**
 * 自动化主流程使用的模板匹配适配层（支持「两段式场景+按钮识别」与「ROI 区域锁定」）。
 *
 * 流程：
 * 1. 若规则配置了阶段 1 [ScreenRule.sceneTemplateFile]（页面特征锚点 / 整屏宽松样板）：
 *    - 先用宽松阈值 [ScreenRule.sceneThreshold] 判定是否已进入目标页面；
 *    - 阶段 1 未通过则直接短路返回未命中，避免在错误页面误点相似按钮！
 * 2. 阶段 2 目标按钮模板匹配：
 *    - 若开启 [ScreenRule.useSearchRegion]（ROI 区域锁），仅裁剪对应子区域送进 OpenCV，
 *      提速约 5 倍并杜绝屏幕其他角落误点，再把命中坐标精准映射回整帧 0~1 归一化坐标。
 */
object TemplateMatcher {

    private const val TAG = "XiaoTi-Template"
    private const val MAX_POINTS = 64

    @Volatile
    private var appContext: Context? = null

    private data class Cached(val modified: Long, val gray: Mat)

    private val cache = ConcurrentHashMap<String, Cached>()
    private val lock = Any()

    fun init(context: Context) {
        appContext = context.applicationContext
        LocalVision.init(appContext)
    }

    val available: Boolean get() = LocalVision.available

    fun matchAll(
        gray: Mat,
        rules: List<ScreenRule>,
        defaultThreshold: Float = 0f,
        rotationIndex: Int = 0,
    ): Map<String, TemplateHit> {
        if (!available) return emptyMap()
        val ctx = appContext ?: return emptyMap()
        synchronized(lock) {
            val out = mutableMapOf<String, TemplateHit>()
            for (rule in rules) {
                if (rule.templateFiles.none { it.isNotBlank() } && rule.sceneTemplateFile.isBlank()) continue
                val hit = runCatching { matchOne(ctx, gray, rule, defaultThreshold, rotationIndex) }
                    .onFailure { Log.e(TAG, "模板匹配失败：${rule.displayName}", it) }
                    .getOrNull() ?: continue
                out[rule.id] = hit
            }
            return out
        }
    }

    private fun matchOne(
        ctx: Context,
        frame: Mat,
        rule: ScreenRule,
        defaultThreshold: Float,
        rotationIndex: Int = 0,
    ): TemplateHit? {
        val started = System.nanoTime()
        val fw = frame.cols()
        val fh = frame.rows()
        if (fw <= 0 || fh <= 0) return null

        // ── 阶段 1：可选页面场景初筛（先确认页面，再找按钮） ──
        if (rule.sceneTemplateFile.isNotBlank()) {
            val sceneMat = templateGray(ctx, rule.sceneTemplateFile)
            if (sceneMat == null || sceneMat.empty()) {
                val elapsed = (System.nanoTime() - started) / 1_000_000L
                return TemplateHit(
                    ruleId = rule.id,
                    score = 0f,
                    matched = false,
                    nx = 0f,
                    ny = 0f,
                    frameWidth = fw,
                    frameHeight = fh,
                    elapsedMs = elapsed,
                    reason = "页面特征图读不出来：${rule.sceneTemplateFile}",
                )
            }
            val sceneThr = rule.sceneThreshold.coerceIn(0.30f, 0.95f)
            val sceneScore: Float
            val sceneMatched: Boolean
            if (rule.sceneFullScreen) {
                sceneScore = LocalVision.quickSceneSimilarity(frame, sceneMat)
                sceneMatched = sceneScore >= sceneThr
            } else {
                val r = LocalVision.matchGrayTemplates(
                    frameGray = frame,
                    templates = listOf(sceneMat),
                    threshold = sceneThr,
                    multiScale = true,
                    maxHits = 1,
                    startedNanos = started,
                )
                sceneScore = r.bestScore
                sceneMatched = r.matched
            }
            if (!sceneMatched) {
                val elapsed = (System.nanoTime() - started) / 1_000_000L
                return TemplateHit(
                    ruleId = rule.id,
                    score = sceneScore * 0.5f,
                    matched = false,
                    nx = 0f,
                    ny = 0f,
                    frameWidth = fw,
                    frameHeight = fh,
                    elapsedMs = elapsed,
                    reason = "页面未命中(${(sceneScore * 100).toInt()}% < ${(sceneThr * 100).toInt()}%)，跳过找按钮",
                )
            }
            // 仅配了场景图、没有按钮模板图（例如「到达大厅仅提醒」或「到达某页点固定坐标」）→ 阶段 1 通过即算命中！
            if (rule.templateFiles.none { it.isNotBlank() }) {
                val elapsed = (System.nanoTime() - started) / 1_000_000L
                val cx = if (rule.fixedNx >= 0f) rule.fixedNx else 0.5f
                val cy = if (rule.fixedNy >= 0f) rule.fixedNy else 0.5f
                return TemplateHit(
                    ruleId = rule.id,
                    score = sceneScore,
                    matched = true,
                    nx = cx,
                    ny = cy,
                    points = listOf(cx to cy),
                    frameWidth = fw,
                    frameHeight = fh,
                    elapsedMs = elapsed,
                )
            }
        }

        // ── 阶段 2：目标按钮模板图匹配（支持多图按轮次轮换 + 可选 ROI 区域限定） ──
        val nonBlankFiles = rule.templateFiles.filter { it.isNotBlank() }
        val activeFiles = if (rule.rotateTemplates && nonBlankFiles.size > 1) {
            val pickIdx = RunnerPolicy.selectRotatedTemplateIndex(nonBlankFiles.size, rotationIndex)
            listOf(nonBlankFiles[pickIdx])
        } else {
            nonBlankFiles
        }
        val mats = ArrayList<Mat>(activeFiles.size)
        val missing = ArrayList<String>()
        for (fileName in activeFiles) {
            val tpl = templateGray(ctx, fileName)
            if (tpl == null || tpl.empty()) {
                missing.add(fileName)
            } else {
                mats.add(tpl)
            }
        }

        if (mats.isEmpty()) {
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            return TemplateHit(
                ruleId = rule.id,
                score = 0f,
                matched = false,
                nx = 0f,
                ny = 0f,
                frameWidth = fw,
                frameHeight = fh,
                elapsedMs = elapsed,
                reason = "模板图读不出来：${missing.joinToString()}",
            )
        }

        val effectiveThreshold = (
            if (rule.customThreshold) rule.templateThreshold
            else if (defaultThreshold > 0f) defaultThreshold
            else rule.templateThreshold
            ).coerceIn(0.4f, 0.99f)

        // 若开启「仅在原位置附近查找（ROI 区域锁）」，共用 RunnerPolicy 裁剪公式，与规则页即时验证逐像素一致
        val roiRect = RunnerPolicy.computeRoiRect(
            frameWidth = fw,
            frameHeight = fh,
            useSearchRegion = rule.useSearchRegion,
            roiLeft = rule.roiLeft,
            roiTop = rule.roiTop,
            roiRight = rule.roiRight,
            roiBottom = rule.roiBottom,
        )
        val roiOffsetX = if (roiRect.applied) roiRect.left else 0
        val roiOffsetY = if (roiRect.applied) roiRect.top else 0
        var roiSubmat: Mat? = null
        val searchMat: Mat = if (roiRect.applied) {
            frame.submat(Rect(roiRect.left, roiRect.top, roiRect.width, roiRect.height)).also { roiSubmat = it }
        } else {
            frame
        }

        val res = try {
            LocalVision.matchGrayTemplates(
                frameGray = searchMat,
                templates = mats,
                threshold = effectiveThreshold,
                multiScale = true,
                maxHits = MAX_POINTS,
                startedNanos = started,
            )
        } finally {
            roiSubmat?.release()
        }

        if (!res.matched || res.targets.isEmpty()) {
            return TemplateHit(
                ruleId = rule.id,
                score = res.bestScore,
                matched = false,
                nx = 0f,
                ny = 0f,
                frameWidth = fw,
                frameHeight = fh,
                scalesTried = res.scalesTried,
                elapsedMs = res.elapsedMs,
                reason = (if (roiSubmat != null) "[区域锁] " else "") + res.message,
            )
        }

        val primary = res.targets.first()
        val absLeft = primary.box.left + roiOffsetX
        val absTop = primary.box.top + roiOffsetY
        val absRight = primary.box.right + roiOffsetX
        val absBottom = primary.box.bottom + roiOffsetY
        val bestNx = ((absLeft + absRight) * 0.5f / fw.coerceAtLeast(1)).coerceIn(0f, 1f)
        val bestNy = ((absTop + absBottom) * 0.5f / fh.coerceAtLeast(1)).coerceIn(0f, 1f)

        val points = res.targets
            .map { t ->
                val cx = ((t.box.left + t.box.right) * 0.5f + roiOffsetX) / fw.coerceAtLeast(1)
                val cy = ((t.box.top + t.box.bottom) * 0.5f + roiOffsetY) / fh.coerceAtLeast(1)
                cx.coerceIn(0f, 1f) to cy.coerceIn(0f, 1f)
            }
            .sortedWith(compareBy({ it.second }, { it.first }))

        return TemplateHit(
            ruleId = rule.id,
            score = primary.score,
            matched = true,
            nx = bestNx,
            ny = bestNy,
            points = points,
            frameWidth = fw,
            frameHeight = fh,
            bestLeft = absLeft,
            bestTop = absTop,
            bestRight = absRight,
            bestBottom = absBottom,
            scalesTried = res.scalesTried,
            elapsedMs = res.elapsedMs,
            reason = "",
        )
    }

    private fun templateGray(ctx: Context, fileName: String): Mat? {
        val f = TemplateStore.fileNamed(ctx, fileName) ?: return null
        if (!f.isFile) return null
        val modified = f.lastModified()
        cache[fileName]?.let { if (it.modified == modified) return it.gray }

        val bitmap = BitmapFactory.decodeFile(f.absolutePath) ?: return null
        return try {
            val gray = LocalVision.bitmapToGrayMat(bitmap) ?: return null
            cache.put(fileName, Cached(modified, gray))?.gray?.release()
            gray
        } catch (t: Throwable) {
            Log.e(TAG, "模板图读不出来：${f.name}", t)
            null
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    fun invalidate(ruleId: String) {
        synchronized(lock) {
            val keys = cache.keys.filter {
                it == "$ruleId.png" || it.startsWith("${ruleId}_") || it.startsWith("$ruleId.")
            }
            keys.forEach { cache.remove(it)?.gray?.release() }
        }
    }

    fun clear() {
        synchronized(lock) {
            cache.values.forEach { it.gray.release() }
            cache.clear()
        }
    }

    fun retain(ruleIds: Collection<String>) {
        val keep = ruleIds.toHashSet()
        synchronized(lock) {
            val dead = cache.keys.filter { name ->
                keep.none { id -> name == "$id.png" || name.startsWith("${id}_") }
            }
            dead.forEach { cache.remove(it)?.gray?.release() }
        }
    }
}
