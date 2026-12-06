package com.xiaoti.auto.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.xiaoti.auto.analyze.Analyzer
import com.xiaoti.auto.analyze.probeRule
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.RunLog
import com.xiaoti.auto.automation.RunnerPolicy
import com.xiaoti.auto.rules.RuleAct
import com.xiaoti.auto.rules.ScreenRule
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.opencv.core.Mat
import org.opencv.core.Rect as CvRect

/**
 * 规则页「即时验证」统一执行引擎（单一事实来源）：
 * - 支持双模式：[VerifyMode.RECOGNIZE_ONLY]（仅识别）与 [VerifyMode.RECOGNIZE_AND_TAP]（识别并点击）；
 * - 100% 复用 [RunnerPolicy.computeRoiRect] 与两段式识别逻辑，坐标映射与正式运行逐像素一致；
 * - 每次验证必写 [RunLog]，底栏「日志」页可完整追溯分数、坐标、耗时与点击回执；
 * - 自动保存带绿框 + 橙色靶心的 [LabRecord] 测试记录，随时回看；
 * - 验证成功后自动通过 [AutomationRunner.syncToRule] 同步流程进度（如停在 1 阶段，测通 3 阶段直接切到 3 阶段）。
 */
object RuleVerifier {

    enum class VerifyMode(val label: String, val desc: String) {
        RECOGNIZE_ONLY("仅识别测试", "抓副屏画面跑两段判定与区域锁，输出分数/坐标/日志，绝不发真点击"),
        RECOGNIZE_AND_TAP("识别并点击", "命中后真实点击副屏对应位置并写日志，成功后自动同步流程进度到此步"),
    }

    data class VerifyOutcome(
        val ok: Boolean,
        val title: String,
        val detail: String,
        val tapReceipt: String = "",
        val syncedProgress: Boolean = false,
        val syncSummary: String = "",
        val stepLogs: List<StepLog> = emptyList(),
        val savedRecord: LabRecord? = null,
    )

    suspend fun verify(
        context: Context,
        packageName: String,
        taskId: String,
        stepNumber: Int,
        rule: ScreenRule,
        isImageMode: Boolean,
        sceneBitmap: Bitmap?,
        buttonBitmaps: List<Bitmap>,
        effectiveThreshold: Float,
        mode: VerifyMode,
        syncProgressOnSuccess: Boolean,
        saveRecord: Boolean = true,
    ): VerifyOutcome {
        val steps = mutableListOf<StepLog>()
        val ruleLabel = rule.displayName
        val dispState = VirtualScreenClient.state.value
        val displayId = dispState.displayId

        if (displayId < 0) {
            val msg = "虚拟副屏未在线，请先回首页创建副屏并打开目标应用"
            steps += StepLog(StepState.FAIL, msg)
            RunLog.record(RunLog.Kind.MATCH, taskId = taskId, ruleId = rule.id, text = "[即时验证·${mode.label}] $ruleLabel 失败：$msg")
            return VerifyOutcome(false, "副屏未在线", msg, stepLogs = steps)
        }

        steps += StepLog(StepState.INFO, "开始「${mode.label}」· 第 $stepNumber 步「$ruleLabel」· 副屏 #$displayId")

        return if (isImageMode) {
            verifyImage(
                context = context,
                packageName = packageName,
                taskId = taskId,
                stepNumber = stepNumber,
                rule = rule,
                sceneBitmap = sceneBitmap,
                buttonBitmaps = buttonBitmaps,
                effectiveThreshold = effectiveThreshold,
                mode = mode,
                displayId = displayId,
                syncProgressOnSuccess = syncProgressOnSuccess,
                saveRecord = saveRecord,
                steps = steps,
            )
        } else {
            verifyOcr(
                context = context,
                packageName = packageName,
                taskId = taskId,
                stepNumber = stepNumber,
                rule = rule,
                effectiveThreshold = effectiveThreshold,
                mode = mode,
                displayId = displayId,
                syncProgressOnSuccess = syncProgressOnSuccess,
                saveRecord = saveRecord,
                steps = steps,
            )
        }
    }

    private suspend fun verifyImage(
        context: Context,
        packageName: String,
        taskId: String,
        stepNumber: Int,
        rule: ScreenRule,
        sceneBitmap: Bitmap?,
        buttonBitmaps: List<Bitmap>,
        effectiveThreshold: Float,
        mode: VerifyMode,
        displayId: Int,
        syncProgressOnSuccess: Boolean,
        saveRecord: Boolean,
        steps: MutableList<StepLog>,
    ): VerifyOutcome {
        val frameBmp = grabVirtualBitmap()
        if (frameBmp == null) {
            val msg = "副屏抓帧失败，请确认目标软件已在副屏显示画面"
            steps += StepLog(StepState.FAIL, msg)
            RunLog.record(RunLog.Kind.FRAME, taskId = taskId, ruleId = rule.id, text = "[即时验证] $msg")
            return VerifyOutcome(false, "抓帧失败", msg, stepLogs = steps)
        }

        try {
            val fw = frameBmp.width
            val fh = frameBmp.height
            steps += StepLog(StepState.OK, "抓取副屏画面成功（${fw}×${fh}）")

            data class ImageEval(
                val matched: Boolean,
                val title: String,
                val detail: String,
                val score: Float,
                val recognition: RecognitionResult,
                val chosenIndex: Int,
                val tapNx: Float?,
                val tapNy: Float?,
                val templateForRecord: Bitmap?,
            )

            val eval = withContext(Dispatchers.Default) {
                val frameGray = LocalVision.bitmapToGrayMat(frameBmp)
                if (frameGray == null) {
                    return@withContext ImageEval(
                        matched = false,
                        title = "OpenCV 未就绪",
                        detail = "本地识图引擎初始化失败。",
                        score = 0f,
                        recognition = RecognitionResult(
                            engine = RecognitionEngine.OPENCV,
                            status = RecognitionStatus.ENGINE_NOT_READY,
                            matched = false,
                            frameWidth = fw,
                            frameHeight = fh,
                            displayId = displayId,
                            message = "OpenCV 未就绪",
                        ),
                        chosenIndex = 0,
                        tapNx = null,
                        tapNy = null,
                        templateForRecord = buttonBitmaps.firstOrNull() ?: sceneBitmap,
                    )
                }

                var sceneNote = ""
                var roiSubmat: Mat? = null
                val tplMats = ArrayList<Mat>(buttonBitmaps.size)
                try {
                    // ── 阶段 1：页面场景初筛（可选） ──
                    if (sceneBitmap != null && !sceneBitmap.isRecycled) {
                        val sMat = LocalVision.bitmapToGrayMat(sceneBitmap)
                        if (sMat != null) {
                            try {
                                val sScore: Float
                                val sOk: Boolean
                                if (rule.sceneFullScreen) {
                                    sScore = LocalVision.quickSceneSimilarity(frameGray, sMat)
                                    sOk = sScore >= rule.sceneThreshold
                                } else {
                                    val r1 = LocalVision.matchGrayTemplates(frameGray, listOf(sMat), rule.sceneThreshold, true, 1)
                                    sScore = r1.bestScore
                                    sOk = r1.matched
                                }
                                val p1 = "${(sScore * 100).toInt()}%"
                                val t1 = "${(rule.sceneThreshold * 100).toInt()}%"
                                if (!sOk) {
                                    steps += StepLog(StepState.FAIL, "阶段①页面场景未命中：$p1 < $t1（已拦截后续按钮匹配）")
                                    return@withContext ImageEval(
                                        matched = false,
                                        title = "✗ 阶段①页面未命中（$p1 < $t1）",
                                        detail = "系统已拦住后续按钮查找，防止在错误页面误触。",
                                        score = sScore,
                                        recognition = RecognitionResult(
                                            engine = RecognitionEngine.OPENCV,
                                            status = RecognitionStatus.LOW_SCORE,
                                            matched = false,
                                            bestScore = sScore,
                                            threshold = rule.sceneThreshold,
                                            frameWidth = fw,
                                            frameHeight = fh,
                                            templateWidth = sceneBitmap.width,
                                            templateHeight = sceneBitmap.height,
                                            displayId = displayId,
                                            message = "阶段①页面未命中（$p1 < $t1）",
                                        ),
                                        chosenIndex = 0,
                                        tapNx = null,
                                        tapNy = null,
                                        templateForRecord = sceneBitmap,
                                    )
                                }
                                steps += StepLog(StepState.OK, "阶段①页面场景命中：$p1 ≥ $t1")
                                sceneNote = "①页面 $p1 ✓ → "
                                if (buttonBitmaps.isEmpty()) {
                                    val nx = if (rule.fixedNx >= 0f) rule.fixedNx else 0.5f
                                    val ny = if (rule.fixedNy >= 0f) rule.fixedNy else 0.5f
                                    val box = BoundingBox(
                                        left = ((nx * fw).toInt() - 36).coerceIn(0, (fw - 2).coerceAtLeast(0)),
                                        top = ((ny * fh).toInt() - 36).coerceIn(0, (fh - 2).coerceAtLeast(0)),
                                        right = ((nx * fw).toInt() + 36).coerceIn(1, fw),
                                        bottom = ((ny * fh).toInt() + 36).coerceIn(1, fh),
                                    )
                                    return@withContext ImageEval(
                                        matched = true,
                                        title = "✓ 页面特征命中（$p1 ≥ $t1）",
                                        detail = "未配按钮图，按页面命中触发（坐标 ${(nx * 100).toInt()}%, ${(ny * 100).toInt()}%）",
                                        score = sScore,
                                        recognition = RecognitionResult(
                                            engine = RecognitionEngine.OPENCV,
                                            status = RecognitionStatus.SUCCESS,
                                            matched = true,
                                            targets = listOf(RecognitionTarget(box = box, score = sScore, label = "页面命中")),
                                            bestScore = sScore,
                                            threshold = rule.sceneThreshold,
                                            frameWidth = fw,
                                            frameHeight = fh,
                                            templateWidth = sceneBitmap.width,
                                            templateHeight = sceneBitmap.height,
                                            displayId = displayId,
                                        ),
                                        chosenIndex = 0,
                                        tapNx = nx,
                                        tapNy = ny,
                                        templateForRecord = sceneBitmap,
                                    )
                                }
                            } finally {
                                sMat.release()
                            }
                        }
                    }

                    // ── 阶段 2：目标按钮模板图 + ROI 区域锁（与 TemplateMatcher 100% 同源计算） ──
                    buttonBitmaps.forEach { bmp ->
                        if (!bmp.isRecycled) LocalVision.bitmapToGrayMat(bmp)?.let { tplMats.add(it) }
                    }
                    if (tplMats.isEmpty()) {
                        steps += StepLog(StepState.FAIL, "按钮模板图无效，无法匹配")
                        return@withContext ImageEval(
                            matched = false,
                            title = "按钮模板无效",
                            detail = "请重新添加按钮图。",
                            score = 0f,
                            recognition = RecognitionResult(
                                engine = RecognitionEngine.OPENCV,
                                status = RecognitionStatus.IMAGE_READ_ERROR,
                                matched = false,
                                frameWidth = fw,
                                frameHeight = fh,
                                displayId = displayId,
                                message = "按钮模板无效",
                            ),
                            chosenIndex = 0,
                            tapNx = null,
                            tapNy = null,
                            templateForRecord = sceneBitmap,
                        )
                    }

                    val roiRect = RunnerPolicy.computeRoiRect(
                        frameWidth = fw,
                        frameHeight = fh,
                        useSearchRegion = rule.useSearchRegion,
                        roiLeft = rule.roiLeft,
                        roiTop = rule.roiTop,
                        roiRight = rule.roiRight,
                        roiBottom = rule.roiBottom,
                    )
                    val roiX = if (roiRect.applied) roiRect.left else 0
                    val roiY = if (roiRect.applied) roiRect.top else 0
                    val searchMat = if (roiRect.applied) {
                        steps += StepLog(
                            StepState.INFO,
                            "已启用 ROI 区域锁：(${roiRect.left},${roiRect.top}) ${roiRect.width}×${roiRect.height}",
                        )
                        frameGray.submat(CvRect(roiRect.left, roiRect.top, roiRect.width, roiRect.height)).also { roiSubmat = it }
                    } else {
                        frameGray
                    }

                    val r2 = LocalVision.matchGrayTemplates(searchMat, tplMats, effectiveThreshold, true, 16)
                    val p2 = "${(r2.bestScore * 100).toInt()}%"
                    val t2 = "${(effectiveThreshold * 100).toInt()}%"
                    val roiTag = if (roiRect.applied) " · 区域锁" else ""

                    // 把子图坐标还原到整帧像素坐标，确保标注框与真实点击完全一致！
                    val fullTargets = r2.targets
                        .map { t ->
                            val absBox = BoundingBox(
                                left = (t.box.left + roiX).coerceIn(0, fw),
                                top = (t.box.top + roiY).coerceIn(0, fh),
                                right = (t.box.right + roiX).coerceIn(0, fw),
                                bottom = (t.box.bottom + roiY).coerceIn(0, fh),
                            )
                            t.copy(box = absBox)
                        }
                        .sortedWith(compareBy({ it.box.centerY }, { it.box.centerX }))

                    val fullRecognition = r2.copy(
                        targets = fullTargets,
                        frameWidth = fw,
                        frameHeight = fh,
                        templateWidth = buttonBitmaps.first().width,
                        templateHeight = buttonBitmaps.first().height,
                        displayId = displayId,
                    )

                    if (fullRecognition.matched && fullTargets.isNotEmpty()) {
                        val wantedIdx = rule.imageIndex.coerceIn(0, fullTargets.lastIndex)
                        val chosen = fullTargets[wantedIdx]
                        val (nx, ny) = if (rule.fixedNx >= 0f && rule.fixedNy >= 0f) {
                            rule.fixedNx to rule.fixedNy
                        } else {
                            chosen.box.centerNorm(fw, fh)
                        }
                        steps += StepLog(
                            StepState.OK,
                            "阶段②按钮命中 $p2（阈值 $t2）· 共 ${fullTargets.size} 处 · 耗时 ${r2.elapsedMs}ms$roiTag · 目标 (${"%.1f".format(nx * 100)}%, ${"%.1f".format(ny * 100)}%)",
                        )
                        ImageEval(
                            matched = true,
                            title = "✓ ${sceneNote}②按钮命中 $p2（阈值 $t2）",
                            detail = "共 ${fullTargets.size} 处 · 坐标 (${"%.1f".format(nx * 100)}%, ${"%.1f".format(ny * 100)}%) · 耗时 ${r2.elapsedMs}ms$roiTag",
                            score = r2.bestScore,
                            recognition = fullRecognition,
                            chosenIndex = wantedIdx,
                            tapNx = nx,
                            tapNy = ny,
                            templateForRecord = buttonBitmaps.firstOrNull(),
                        )
                    } else {
                        steps += StepLog(
                            StepState.FAIL,
                            "阶段②按钮未命中：$p2 < $t2 · 耗时 ${r2.elapsedMs}ms$roiTag · ${r2.message}",
                        )
                        ImageEval(
                            matched = false,
                            title = "✗ ${sceneNote}②按钮未命中（$p2 < $t2）",
                            detail = "${r2.message.ifBlank { "未达阈值" }} · 耗时 ${r2.elapsedMs}ms$roiTag",
                            score = r2.bestScore,
                            recognition = fullRecognition,
                            chosenIndex = 0,
                            tapNx = null,
                            tapNy = null,
                            templateForRecord = buttonBitmaps.firstOrNull(),
                        )
                    }
                } finally {
                    roiSubmat?.release()
                    frameGray.release()
                    tplMats.forEach { it.release() }
                }
            }

            // 构造点击计划（如果选了固定坐标，也构造对应靶心用于标注图！）
            val tapPlan = if (eval.matched && eval.tapNx != null && eval.tapNy != null) {
                val baseTarget = eval.recognition.targets.getOrNull(eval.chosenIndex)
                    ?: RecognitionTarget(
                        box = BoundingBox(
                            ((eval.tapNx * fw).toInt() - 24).coerceAtLeast(0),
                            ((eval.tapNy * fh).toInt() - 24).coerceAtLeast(0),
                            ((eval.tapNx * fw).toInt() + 24).coerceAtMost(fw),
                            ((eval.tapNy * fh).toInt() + 24).coerceAtMost(fh),
                        ),
                        score = eval.score,
                    )
                TapPlan(
                    targetIndex = eval.chosenIndex,
                    target = baseTarget,
                    nx = eval.tapNx,
                    ny = eval.tapNy,
                    frameCenterX = (eval.tapNx * fw).toInt(),
                    frameCenterY = (eval.tapNy * fh).toInt(),
                    screenX = (eval.tapNx * fw).toInt(),
                    screenY = (eval.tapNy * fh).toInt(),
                    screenWidth = fw,
                    screenHeight = fh,
                    displayId = displayId,
                )
            } else {
                null
            }

            // 写匹配日志到全局「日志」页！
            RunLog.record(
                RunLog.Kind.MATCH,
                taskId = taskId,
                ruleId = rule.id,
                score = eval.score,
                text = "[即时验证·${mode.label}] 第${stepNumber}步「${rule.displayName}」${if (eval.matched) "✓ 命中" else "✗ 未命中"} | ${eval.detail}",
            )

            // 若选「识别并点击」且命中 → 真正注入点击！
            var tapOk = false
            var tapReceipt = ""
            if (mode == VerifyMode.RECOGNIZE_AND_TAP) {
                if (eval.matched && tapPlan != null) {
                    tapOk = withContext(Dispatchers.IO) { VirtualScreenClient.tap(tapPlan.nx, tapPlan.ny) }
                    tapReceipt = if (tapOk) {
                        "已真实点击副屏 #$displayId (${"%.1f".format(tapPlan.nx * 100)}%, ${"%.1f".format(tapPlan.ny * 100)}%)"
                    } else {
                        "副屏点击注入失败，请检查 Shizuku 状态"
                    }
                    steps += StepLog(if (tapOk) StepState.OK else StepState.FAIL, tapReceipt)
                    RunLog.record(
                        RunLog.Kind.ACT,
                        taskId = taskId,
                        ruleId = rule.id,
                        score = eval.score,
                        text = "[即时验证点击] 第${stepNumber}步「${rule.displayName}」$tapReceipt",
                    )
                    // 若配置了串联动作链，验证点击模式下也顺带按顺序验证点击
                    if (tapOk && rule.chain.isNotEmpty()) {
                        var chainOkCount = 0
                        for ((ci, ca) in rule.chain.withIndex()) {
                            delay(ca.waitMs.coerceIn(150, 5000).toLong())
                            val cLabel = ca.name.ifBlank { "串联#${ci + 1}" }
                            val cOk = if (ca.fixedNx >= 0f && ca.fixedNy >= 0f && ca.templateFile.isBlank()) {
                                withContext(Dispatchers.IO) { VirtualScreenClient.tap(ca.fixedNx, ca.fixedNy) }
                            } else if (ca.templateFile.isNotBlank()) {
                                val tplBmp = com.xiaoti.auto.rules.TemplateStore.loadNamed(context, ca.templateFile)
                                val f2 = grabVirtualBitmap()
                                if (tplBmp != null && f2 != null) {
                                    try {
                                        val r = withContext(Dispatchers.Default) {
                                            LocalVision.match(f2, tplBmp, effectiveThreshold, true, 1, displayId)
                                        }
                                        val pt = r.primary?.box?.centerNorm(f2.width, f2.height)
                                        if (r.matched && pt != null) {
                                            withContext(Dispatchers.IO) { VirtualScreenClient.tap(pt.first, pt.second) }
                                        } else false
                                    } finally {
                                        if (!tplBmp.isRecycled) tplBmp.recycle()
                                        if (!f2.isRecycled) f2.recycle()
                                    }
                                } else false
                            } else false
                            steps += StepLog(if (cOk) StepState.OK else StepState.FAIL, "串联 $cLabel：${if (cOk) "已点击" else "未命中/失败"}")
                            RunLog.record(RunLog.Kind.ACT, taskId = taskId, ruleId = rule.id, text = "[即时验证串联] $cLabel ${if (cOk) "✓" else "✗"}")
                            if (cOk) chainOkCount++ else break
                        }
                        tapReceipt += " · 串联 $chainOkCount/${rule.chain.size}"
                    }
                } else {
                    tapReceipt = "未命中，未发送点击"
                    steps += StepLog(StepState.SKIP, tapReceipt)
                }
            } else {
                steps += StepLog(StepState.SKIP, "仅识别测试模式，未发送真实点击")
            }

            // 同步进度（如：前面执行到 1 阶段，在 3 阶段测试成功 → 直接同步到 3 阶段！）
            val canSync = syncProgressOnSuccess && eval.matched && (mode == VerifyMode.RECOGNIZE_ONLY || tapOk)
            var synced = false
            var syncSummary = ""
            if (canSync && packageName.isNotBlank() && taskId.isNotBlank() && rule.id.isNotBlank()) {
                val liveSynced = AutomationRunner.syncToRule(
                    context = context,
                    packageName = packageName,
                    taskId = taskId,
                    ruleId = rule.id,
                    alreadyActed = (mode == VerifyMode.RECOGNIZE_AND_TAP && tapOk),
                )
                synced = true
                syncSummary = if (liveSynced) {
                    "已实时同步执行进度至第 $stepNumber 步「${rule.displayName}」"
                } else {
                    "已保存流程断点至第 $stepNumber 步「${rule.displayName}」（下次运行直接从此步续跑）"
                }
                steps += StepLog(StepState.OK, syncSummary)
            }

            // 保存带标注框的测试记录（保留大家最喜欢的「已保存的测试记录」能力！）
            val savedRec = if (saveRecord && eval.templateForRecord != null && !eval.templateForRecord.isRecycled) {
                withContext(Dispatchers.IO) {
                    LabRecordStore.saveRecord(
                        context = context,
                        frame = frameBmp,
                        template = eval.templateForRecord,
                        result = eval.recognition,
                        selectedTargetIndex = eval.chosenIndex,
                        tapPlan = tapPlan,
                        sourceLabel = "步骤#$stepNumber「${rule.displayName}」· 副屏 #$displayId",
                        modeLabel = mode.label,
                        tapReceipt = tapReceipt,
                        steps = steps,
                    ).getOrNull()
                }
            } else {
                null
            }

            val finalDetail = buildString {
                append(eval.detail)
                if (tapReceipt.isNotBlank()) append("\n").append(tapReceipt)
                if (syncSummary.isNotBlank()) append("\n⚡ ").append(syncSummary)
            }

            return VerifyOutcome(
                ok = eval.matched && (mode == VerifyMode.RECOGNIZE_ONLY || tapOk),
                title = eval.title,
                detail = finalDetail,
                tapReceipt = tapReceipt,
                syncedProgress = synced,
                syncSummary = syncSummary,
                stepLogs = steps,
                savedRecord = savedRec,
            )
        } finally {
            if (!frameBmp.isRecycled) frameBmp.recycle()
        }
    }

    private suspend fun verifyOcr(
        context: Context,
        packageName: String,
        taskId: String,
        stepNumber: Int,
        rule: ScreenRule,
        effectiveThreshold: Float,
        mode: VerifyMode,
        displayId: Int,
        syncProgressOnSuccess: Boolean,
        saveRecord: Boolean,
        steps: MutableList<StepLog>,
    ): VerifyOutcome {
        val jpeg = withContext(Dispatchers.IO) { VirtualScreenClient.grabFrameForOcr(90) }
        if (jpeg == null) {
            val msg = "副屏抓帧失败，无法执行 OCR 验证"
            steps += StepLog(StepState.FAIL, msg)
            RunLog.record(RunLog.Kind.FRAME, taskId = taskId, ruleId = rule.id, text = "[即时验证·OCR] $msg")
            return VerifyOutcome(false, "抓帧失败", msg, stepLogs = steps)
        }

        val score = Analyzer.probeRule(jpeg, rule, effectiveThreshold)
        if (score == null) {
            val msg = "无法解析当前副屏文字"
            steps += StepLog(StepState.FAIL, msg)
            RunLog.record(RunLog.Kind.MATCH, taskId = taskId, ruleId = rule.id, text = "[即时验证·OCR] 第${stepNumber}步「${rule.displayName}」$msg")
            return VerifyOutcome(false, "识别失败", msg, stepLogs = steps)
        }

        val pct = "${(score.score * 100).toInt()}%"
        val matched = score.matched
        val targetNx: Float? = when {
            rule.fixedNx >= 0f && rule.fixedNy >= 0f -> rule.fixedNx
            score.target != null -> score.target.nx
            else -> null
        }
        val targetNy: Float? = when {
            rule.fixedNx >= 0f && rule.fixedNy >= 0f -> rule.fixedNy
            score.target != null -> score.target.ny
            else -> null
        }

        steps += StepLog(
            if (matched) StepState.OK else StepState.FAIL,
            "OCR 匹配 $pct（命中 ${score.hitWords}/${score.totalWords} 词）" +
                if (targetNx != null && targetNy != null) " · 点击目标 (${"%.1f".format(targetNx * 100)}%, ${"%.1f".format(targetNy * 100)}%)" else "",
        )
        RunLog.record(
            RunLog.Kind.MATCH,
            taskId = taskId,
            ruleId = rule.id,
            score = score.score,
            text = "[即时验证·${mode.label}·OCR] 第${stepNumber}步「${rule.displayName}」${if (matched) "✓ 命中" else "✗ 未命中"} $pct（${score.hitWords}/${score.totalWords} 词）",
        )

        var tapOk = false
        var tapReceipt = ""
        if (mode == VerifyMode.RECOGNIZE_AND_TAP) {
            if (matched && targetNx != null && targetNy != null) {
                tapOk = withContext(Dispatchers.IO) { VirtualScreenClient.tap(targetNx, targetNy) }
                tapReceipt = if (tapOk) {
                    "已真实点击副屏 #$displayId (${"%.1f".format(targetNx * 100)}%, ${"%.1f".format(targetNy * 100)}%)"
                } else {
                    "副屏点击注入失败"
                }
                steps += StepLog(if (tapOk) StepState.OK else StepState.FAIL, tapReceipt)
                RunLog.record(
                    RunLog.Kind.ACT,
                    taskId = taskId,
                    ruleId = rule.id,
                    score = score.score,
                    text = "[即时验证点击·OCR] 第${stepNumber}步「${rule.displayName}」$tapReceipt",
                )
            } else if (matched && rule.act != RuleAct.TAP && rule.act != RuleAct.NOTIFY_AND_TAP) {
                tapOk = true
                tapReceipt = "该步为非点击动作，命中即验证通过"
                steps += StepLog(StepState.OK, tapReceipt)
            } else if (matched) {
                tapReceipt = "页面文字命中，但未找到可点击目标词「${rule.targetText}」"
                steps += StepLog(StepState.FAIL, tapReceipt)
            } else {
                tapReceipt = "未命中，未发送点击"
                steps += StepLog(StepState.SKIP, tapReceipt)
            }
        } else {
            steps += StepLog(StepState.SKIP, "仅识别测试模式，未发送真实点击")
        }

        val canSync = syncProgressOnSuccess && matched && (mode == VerifyMode.RECOGNIZE_ONLY || tapOk)
        var synced = false
        var syncSummary = ""
        if (canSync && packageName.isNotBlank() && taskId.isNotBlank() && rule.id.isNotBlank()) {
            val liveSynced = AutomationRunner.syncToRule(
                context = context,
                packageName = packageName,
                taskId = taskId,
                ruleId = rule.id,
                alreadyActed = (mode == VerifyMode.RECOGNIZE_AND_TAP && tapOk),
            )
            synced = true
            syncSummary = if (liveSynced) {
                "已实时同步执行进度至第 $stepNumber 步「${rule.displayName}」"
            } else {
                "已保存流程断点至第 $stepNumber 步「${rule.displayName}」"
            }
            steps += StepLog(StepState.OK, syncSummary)
        }

        // OCR 验证同样留存带坐标靶心的测试记录
        val savedRec = if (saveRecord) {
            withContext(Dispatchers.IO) {
                val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@withContext null
                val stub = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                try {
                    val fw = bmp.width
                    val fh = bmp.height
                    val targetBox = if (targetNx != null && targetNy != null) {
                        BoundingBox(
                            ((targetNx * fw).toInt() - 48).coerceIn(0, (fw - 2).coerceAtLeast(0)),
                            ((targetNy * fh).toInt() - 28).coerceIn(0, (fh - 2).coerceAtLeast(0)),
                            ((targetNx * fw).toInt() + 48).coerceIn(1, fw),
                            ((targetNy * fh).toInt() + 28).coerceAtMost(fh),
                        )
                    } else null
                    val recTarget = targetBox?.let { RecognitionTarget(it, score.score, label = rule.targetText.ifBlank { rule.displayName }) }
                    val res = RecognitionResult(
                        engine = RecognitionEngine.OCR,
                        status = if (matched) RecognitionStatus.SUCCESS else RecognitionStatus.LOW_SCORE,
                        matched = matched,
                        targets = listOfNotNull(recTarget),
                        bestScore = score.score,
                        threshold = effectiveThreshold,
                        frameWidth = fw,
                        frameHeight = fh,
                        displayId = displayId,
                        message = "命中 ${score.hitWords}/${score.totalWords} 词",
                    )
                    val tapPlan = if (targetNx != null && targetNy != null && recTarget != null) {
                        TapPlan(
                            targetIndex = 0,
                            target = recTarget,
                            nx = targetNx,
                            ny = targetNy,
                            frameCenterX = (targetNx * fw).toInt(),
                            frameCenterY = (targetNy * fh).toInt(),
                            screenX = (targetNx * fw).toInt(),
                            screenY = (targetNy * fh).toInt(),
                            screenWidth = fw,
                            screenHeight = fh,
                            displayId = displayId,
                        )
                    } else null
                    LabRecordStore.saveRecord(
                        context = context,
                        frame = bmp,
                        template = stub,
                        result = res,
                        selectedTargetIndex = 0,
                        tapPlan = tapPlan,
                        sourceLabel = "OCR·步骤#$stepNumber「${rule.displayName}」· 副屏 #$displayId",
                        modeLabel = mode.label,
                        tapReceipt = tapReceipt,
                        steps = steps,
                    ).getOrNull()
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                    if (!stub.isRecycled) stub.recycle()
                }
            }
        } else {
            null
        }

        val title = if (matched) {
            "✓ OCR 命中 $pct（${score.hitWords}/${score.totalWords} 词）"
        } else {
            "✗ OCR 未命中 $pct（${score.hitWords}/${score.totalWords} 词）"
        }
        val detail = buildString {
            if (tapReceipt.isNotBlank()) append(tapReceipt) else append("请检查画面关键词或匹配阈值")
            if (syncSummary.isNotBlank()) append("\n⚡ ").append(syncSummary)
        }

        return VerifyOutcome(
            ok = matched && (mode == VerifyMode.RECOGNIZE_ONLY || tapOk),
            title = title,
            detail = detail,
            tapReceipt = tapReceipt,
            syncedProgress = synced,
            syncSummary = syncSummary,
            stepLogs = steps,
            savedRecord = savedRec,
        )
    }

    private suspend fun grabVirtualBitmap(): Bitmap? {
        val direct = withContext(Dispatchers.IO) { VirtualScreenClient.grabLatestBitmap() }
        if (direct != null) return direct
        val bytes = withContext(Dispatchers.IO) { VirtualScreenClient.grabFrameForOcr(92) } ?: return null
        return withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
    }
}
