package com.xiaoti.auto.automation

/**
 * 自动化状态机的纯逻辑决策层（零 Android 依赖，可直接在 JVM 单元测试全覆盖验证）。
 *
 * 把「什么时候前瞻跳步」「什么时候算超时」「同步到某步后指针该怎么落」「人工恢复怎么处理」
 * 全部收拢到纯函数里，杜绝状态机死胡同与边界漂移。
 */
object RunnerPolicy {

    /** 暂停/挂起原因：让首页和悬浮窗都知道为什么停了，并始终提供明确的恢复出口 */
    enum class PauseReason {
        NONE,
        MANUAL,        // 用户手动点了「暂停接管」
        NOTIFY_WAIT,   // 命中「仅发提醒并等待」，等画面切走或用户点「继续自动」
        TIMEOUT,       // 超过设定等待时间仍未识别到当前步/后续步，原地挂起等用户决定
        TAP_FAILED,    // 连续点击失败，原地挂起等用户检查目标位置
        ANALYZE_ERROR, // 当前帧识别出错，原地暂停防误跳步
    }

    /**
     * 严格按真实耗时判断是否超时。
     * @param timeoutSec 设置里的超时秒数；0 表示「一直等待，永不主动超时」。
     */
    fun isTimedOut(waitStartedAtMs: Long, nowMs: Long, timeoutSec: Int): Boolean {
        if (timeoutSec <= 0) return false
        val limitMs = timeoutSec.coerceIn(5, 300) * 1000L
        return (nowMs - waitStartedAtMs) >= limitMs
    }

    /**
     * 等待当前步未命中时，是否应该顺手执行「前瞻扫描（Lookahead）」。
     *
     * 为什么需要它：
     * 用户经常把异常/分支步放前面（例如第 1 步「未登录 → 仅提醒」，第 2 步「登录大厅 → 点开始」）。
     * 正常已登录时第 1 步永远不会出现；如果在未命中时立刻/高频顺手扫描后续步骤，
     * 只要第 2 步画面出现，就能丝滑切到第 2 步，彻底杜绝「死等第 1 步直到误触人工处理」。
     */
    fun shouldLookahead(
        located: Boolean,
        blankTicks: Int,
        isNotifyStep: Boolean,
        hasFollowingSteps: Boolean,
    ): Boolean {
        if (!located) return true
        if (!hasFollowingSteps) return false
        if (isNotifyStep) return true
        return blankTicks >= 2 && blankTicks % 2 == 0
    }

    /**
     * 计算前瞻扫描应该检查哪些候选步骤下标。
     * - 刚启动尚未定位（located = false）：检查全部未完成步骤（支持断点恢复与中间界面接入）；
     * - 已经定位后等待当前步：只向前看（index + 1 .. maxIndexInclusive），绝不往回跳造成死循环，
     *   在循环块内时通过 [maxIndexInclusive] 锁在循环尾以内，绝不越界逃出循环。
     */
    fun lookaheadCandidateIndices(
        currentIndex: Int,
        stepIds: List<String>,
        doneRuleIds: Set<String>,
        located: Boolean,
        maxIndexInclusive: Int = stepIds.lastIndex,
    ): List<Int> {
        if (stepIds.isEmpty()) return emptyList()
        val start = if (located) (currentIndex + 1).coerceAtMost(stepIds.size) else 0
        val endExclusive = (maxIndexInclusive + 1).coerceIn(0, stepIds.size)
        if (start >= endExclusive) return emptyList()
        return (start until endExclusive).filter { stepIds[it] !in doneRuleIds }
    }

    /** 纯逻辑循环块规格（与 Android 无关，直接用于 JVM 单元测试） */
    data class LoopSpec(
        val id: String,
        val startRuleId: String,
        val endRuleId: String,
        val times: Int = 0,
        val untilRuleId: String = "",
    )

    /** 推进步骤后的决策结果（支持循环跳回与循环结束退出） */
    data class AdvanceDecision(
        val nextIndex: Int,
        val updatedLoopCounts: Map<String, Int>,
        val resetDoneRuleIds: Set<String>,
        val loopedBack: Boolean,
        val activeLoopId: String? = null,
        val completedRounds: Int = 0,
    )

    /** 查找当前下标 [currentIndex] 所在的最内层有效循环块及其下标区间 */
    fun findEnclosingLoop(
        currentIndex: Int,
        stepIds: List<String>,
        loops: List<LoopSpec>,
    ): Pair<LoopSpec, IntRange>? {
        if (currentIndex !in stepIds.indices || loops.isEmpty()) return null
        var best: Pair<LoopSpec, IntRange>? = null
        for (lp in loops) {
            val s = stepIds.indexOf(lp.startRuleId)
            val e = stepIds.indexOf(lp.endRuleId)
            if (s >= 0 && e >= s && currentIndex in s..e) {
                val range = s..e
                if (best == null || (range.last - range.first) < (best.second.last - best.second.first)) {
                    best = lp to range
                }
            }
        }
        return best
    }

    /**
     * 当前步 [currentIndex] 完成后的下一步推进决策：
     * 若当前步恰好是某循环块的终点，按 [LoopSpec.times] 决定跳回起点或退出循环继续往下。
     */
    fun advanceStepIndex(
        currentIndex: Int,
        stepIds: List<String>,
        loops: List<LoopSpec>,
        loopCounts: Map<String, Int>,
    ): AdvanceDecision {
        val endingLoop = loops
            .mapNotNull { lp ->
                val s = stepIds.indexOf(lp.startRuleId)
                val e = stepIds.indexOf(lp.endRuleId)
                if (s >= 0 && e >= s && e == currentIndex) Triple(lp, s, e) else null
            }
            .minByOrNull { it.third - it.second }

        if (endingLoop != null) {
            val (lp, s, e) = endingLoop
            val completed = (loopCounts[lp.id] ?: 0) + 1
            if (lp.times <= 0 || completed < lp.times) {
                val nextCounts = loopCounts.toMutableMap().apply { put(lp.id, completed) }
                val resetSet = stepIds.subList(s, e + 1).toSet()
                return AdvanceDecision(
                    nextIndex = s,
                    updatedLoopCounts = nextCounts,
                    resetDoneRuleIds = resetSet,
                    loopedBack = true,
                    activeLoopId = lp.id,
                    completedRounds = completed,
                )
            } else {
                val nextCounts = loopCounts.toMutableMap().apply { remove(lp.id) }
                return AdvanceDecision(
                    nextIndex = currentIndex + 1,
                    updatedLoopCounts = nextCounts,
                    resetDoneRuleIds = emptySet(),
                    loopedBack = false,
                    activeLoopId = lp.id,
                    completedRounds = completed,
                )
            }
        }
        return AdvanceDecision(
            nextIndex = currentIndex + 1,
            updatedLoopCounts = loopCounts,
            resetDoneRuleIds = emptySet(),
            loopedBack = false,
        )
    }

    /** 多目标模板轮换（例如条目 A → B → C）：按轮次取模返回本轮应使用的模板下标 */
    fun selectRotatedTemplateIndex(totalTemplates: Int, rotationRound: Int): Int {
        if (totalTemplates <= 0) return 0
        return rotationRound.coerceAtLeast(0) % totalTemplates
    }

    /** 单步重复执行模式（纯逻辑枚举，对应 ScreenRule.StepRepeatMode） */
    enum class RepeatKind { TIMES, UNTIL_GONE, INFINITE }

    /** 单步某次识别+点击完成后的流转决策 */
    enum class PostTapRepeatDecision {
        /** 普通单次（TIMES && repeatCount <= 1），走常规 acted + maxTries / 切页判定 */
        STANDARD_SINGLE,
        /** 保持在当前步并清零 acted，等待 repeatIntervalMs 后重新抓帧识别下一遍 */
        WAIT_AND_RE_RECOGNIZE,
        /** 已完成全部指定遍数，立即推进到下一步 */
        ADVANCE_STEP_NOW,
        /** 点到消失模式：保持 acted=true（不受 maxTries 截断），等间隔后重新识别，连续认不到时推进下一步 */
        HOLD_UNTIL_DISAPPEAR,
    }

    fun decideAfterRepeatTap(
        kind: RepeatKind,
        repeatCount: Int,
        completedRepeatsAfterTap: Int,
    ): PostTapRepeatDecision = when (kind) {
        RepeatKind.INFINITE -> PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
        RepeatKind.UNTIL_GONE -> PostTapRepeatDecision.HOLD_UNTIL_DISAPPEAR
        RepeatKind.TIMES -> {
            val target = repeatCount.coerceAtLeast(1)
            when {
                target <= 1 -> PostTapRepeatDecision.STANDARD_SINGLE
                completedRepeatsAfterTap >= target -> PostTapRepeatDecision.ADVANCE_STEP_NOW
                else -> PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
            }
        }
    }

    /**
     * 重复模式下的前瞻控制：
     * - INFINITE（一直重复此步）绝不前瞻跳走；
     * - TIMES 且已开始重复（completedRepeats > 0）时锁在当前步，避免动画过渡帧误跳下一步；
     * - UNTIL_GONE 且已点过时由 acted 消失检测收尾，不做前瞻跳走。
     */
    fun allowLookaheadDuringStep(
        kind: RepeatKind,
        repeatCount: Int,
        completedRepeats: Int,
        located: Boolean,
        blankTicks: Int,
        isNotifyStep: Boolean,
        hasFollowingSteps: Boolean,
    ): Boolean {
        if (kind == RepeatKind.INFINITE) return false
        if (kind == RepeatKind.TIMES && repeatCount > 1 && completedRepeats > 0) return false
        if (kind == RepeatKind.UNTIL_GONE && completedRepeats > 0) return false
        return shouldLookahead(located, blankTicks, isNotifyStep, hasFollowingSteps)
    }

    /** 指针跳转/同步决策结果 */
    data class SyncResult(
        val newIndex: Int,
        val acted: Boolean,
        val doneRuleIds: Set<String>,
    )

    /**
     * 将流程进度同步到指定规则 [targetRuleId]（例如原本在第 1 步，用户在第 3 步即时验证成功）。
     *
     * @param alreadyActed true 表示测试模式已经执行了真实点击（进入「等画面切走即进下一步」态，
     *                     画面切走直接推进第 4 步，未切走则继续补点第 3 步，既不重复点也不漏点）；
     *                     false 表示仅识别命中尚未点击（恢复后立即执行第 3 步动作）。
     */
    fun computeSyncJump(
        stepIds: List<String>,
        targetRuleId: String,
        alreadyActed: Boolean,
    ): SyncResult? {
        val idx = stepIds.indexOf(targetRuleId)
        if (idx < 0) return null
        val doneBefore = stepIds.subList(0, idx).toSet()
        return SyncResult(
            newIndex = idx,
            acted = alreadyActed,
            doneRuleIds = doneBefore,
        )
    }

    /**
     * 用户点击「继续自动化」时的统一状态动作：
     * - 若停在「仅提醒并等待」（NOTIFY_WAIT），说明用户已人工处理完当前提醒页，直接推进下一步；
     * - 其他暂停原因（超时 / 手动暂停 / 点击失败 / 识别报错），原地清零等待计时并恢复当前步识别。
     */
    enum class ResumeAction {
        ADVANCE_NEXT_STEP,
        RETRY_CURRENT_STEP,
    }

    fun resolveResumeAction(reason: PauseReason): ResumeAction = when (reason) {
        PauseReason.NOTIFY_WAIT -> ResumeAction.ADVANCE_NEXT_STEP
        else -> ResumeAction.RETRY_CURRENT_STEP
    }

    /**
     * ROI 归一化区域子图边界与点击坐标回映射（纯数学计算，无 OpenCV 依赖）。
     * 保证「正式运行 TemplateMatcher」与「规则页即时验证 RuleVerifier」坐标换算 100% 逐像素一致。
     */
    data class RoiPixelRect(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val applied: Boolean,
    )

    fun computeRoiRect(
        frameWidth: Int,
        frameHeight: Int,
        useSearchRegion: Boolean,
        roiLeft: Float,
        roiTop: Float,
        roiRight: Float,
        roiBottom: Float,
    ): RoiPixelRect {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return RoiPixelRect(0, 0, 0, 0, applied = false)
        }
        val valid = useSearchRegion &&
            (roiRight - roiLeft) > 0.02f &&
            (roiBottom - roiTop) > 0.02f &&
            (roiLeft > 0f || roiTop > 0f || roiRight < 1f || roiBottom < 1f)
        if (!valid) {
            return RoiPixelRect(0, 0, frameWidth, frameHeight, applied = false)
        }
        val x1 = (roiLeft * frameWidth).toInt().coerceIn(0, (frameWidth - 16).coerceAtLeast(0))
        val y1 = (roiTop * frameHeight).toInt().coerceIn(0, (frameHeight - 16).coerceAtLeast(0))
        val x2 = (roiRight * frameWidth).toInt().coerceIn((x1 + 16).coerceAtMost(frameWidth), frameWidth)
        val y2 = (roiBottom * frameHeight).toInt().coerceIn((y1 + 16).coerceAtMost(frameHeight), frameHeight)
        val rw = x2 - x1
        val rh = y2 - y1
        return if (rw >= 16 && rh >= 16 && (rw < frameWidth || rh < frameHeight)) {
            RoiPixelRect(x1, y1, rw, rh, applied = true)
        } else {
            RoiPixelRect(0, 0, frameWidth, frameHeight, applied = false)
        }
    }

    /** 把子图内的命中框中心换算为整帧归一化坐标 (0..1, 0..1) */
    fun remapCenterNorm(
        localLeft: Int,
        localTop: Int,
        localRight: Int,
        localBottom: Int,
        roiOffsetX: Int,
        roiOffsetY: Int,
        frameWidth: Int,
        frameHeight: Int,
    ): Pair<Float, Float> {
        val fw = frameWidth.coerceAtLeast(1).toFloat()
        val fh = frameHeight.coerceAtLeast(1).toFloat()
        val absCx = (localLeft + localRight) * 0.5f + roiOffsetX
        val absCy = (localTop + localBottom) * 0.5f + roiOffsetY
        return (absCx / fw).coerceIn(0f, 1f) to (absCy / fh).coerceIn(0f, 1f)
    }
}
