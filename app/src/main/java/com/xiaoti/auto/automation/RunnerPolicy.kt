package com.xiaoti.auto.automation

/**
 * 自动化状态机的纯逻辑决策层（零 Android 依赖，可直接在 JVM 单元测试全覆盖验证）。
 *
 * 把「什么时候前瞻跳步」「什么时候算超时」「同步到某步后指针该怎么落」「人工恢复怎么处理」
 * 全部收拢到纯函数里，杜绝状态机死胡同与边界漂移。
 */
object RunnerPolicy {

    /** 暂停/挂起原因：让首页和悬浮窗都知道为什么停了，并始终提供明确的恢复出口 */
    /** 兼容旧规则包，不允许自动确认账号限制。 */
    fun accountBlocked(text: String): Boolean {
        val compact = text.filterNot { it.isWhitespace() }
        if (listOf("已解除", "解除冻结", "未被冻结", "未被封禁", "未处于观察期", "解除封禁").any { it in compact }) return false
        return listOf("账号已被冻结", "账号已冻结", "账号被冻结", "账号已被封禁", "账号已封禁",
            "账号被封禁", "账号处于观察期", "账号进入观察期", "账号已被封停").any { it in compact }
    }

    enum class PauseReason {
        NONE,
        MANUAL,        // 用户手动点了「暂停接管」
        NOTIFY_WAIT,   // 命中「仅发提醒并等待」，等画面切走或用户点「继续自动」
        TIMEOUT,       // 超过设定等待时间仍未识别到当前步/后续步，原地挂起等用户决定
        TAP_FAILED,    // 连续点击失败，原地挂起等用户检查目标位置
        ANALYZE_ERROR, // 当前帧识别出错，原地暂停防误跳步
        LOOP_GUARD,    // 同一步或拦截步短时间内反复触发，疑似死循环熔断挂起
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

    /**
     * 滚动到底检测（纯逻辑）：
     * 前后两屏在滚动区域内的平均像素变化率（0~100%）低于阈值即判定已滑到底，避免继续空滑。
     */
    fun isScrollBottomReached(
        frameDiffPercent: Float,
        thresholdPercent: Float = 2.5f,
    ): Boolean = frameDiffPercent >= 0f && frameDiffPercent <= thresholdPercent

    /**
     * 计算前后两屏 OCR 文本行的重合率（0~1），无法判断（任一屏为空）时返回 -1f。
     * 过滤掉纯数字、延迟(ms)、单字符噪点，专注对比列表条目文字是否真的翻页了。
     */
    fun ocrLineOverlapRatio(
        prevLines: List<String>,
        currLines: List<String>,
    ): Float {
        fun normalizeSet(lines: List<String>): Set<String> = lines.mapNotNull { raw ->
            val s = raw.trim().lowercase().replace(Regex("\\s+"), "")
            if (s.length < 2) return@mapNotNull null
            if (s.all { it.isDigit() || it in ".,:+-/%" }) return@mapNotNull null
            if (s.endsWith("ms") && s.dropLast(2).any { it.isDigit() }) return@mapNotNull null
            if (s.contains("uid:")) return@mapNotNull null
            s
        }.toSet()
        val prevSet = normalizeSet(prevLines)
        val currSet = normalizeSet(currLines)
        if (prevSet.isEmpty() || currSet.isEmpty()) return -1f
        val common = prevSet.intersect(currSet).size
        return common.toFloat() / maxOf(prevSet.size, currSet.size).toFloat()
    }

    /**
     * 双保险滚动到底检测（像素变化率 + OCR 文本重合率）：
     * - 深色/黑底列表（如制造台）翻页后大部分底色像素仍是黑的，平均像素差可能只有 1.0%~1.8%；
     * - 若 OCR 文本行已明显翻新（重合率 < ocrSameThreshold），绝不误判到底；
     * - 仅当文字几乎没变（重合率 >= ocrSameThreshold）且像素变化率 <= pixelThreshold 时，才判定到底；
     * - 无 OCR 文本时（ocrOverlapRatio < 0f），回退到纯像素变化率检测。
     */
    fun isScrollBottomReachedWithOcr(
        frameDiffPercent: Float,
        ocrOverlapRatio: Float,
        pixelThreshold: Float = 2.5f,
        ocrSameThreshold: Float = 0.85f,
    ): Boolean {
        if (ocrOverlapRatio < 0f) {
            return isScrollBottomReached(frameDiffPercent, pixelThreshold)
        }
        return ocrOverlapRatio >= ocrSameThreshold && isScrollBottomReached(frameDiffPercent, pixelThreshold)
    }

    /**
     * 滚动查找页码计划（纯逻辑）：
     * - 若有位置记忆（rememberedPage 在 1..maxPages 之间），优先返回 [rememberedPage] 作为直奔校验目标；
     * - 校验失败或无记忆时，按 1..maxPages 顺序扫描。
     */
    fun planScrollPages(rememberedPage: Int, maxPages: Int): List<Int> {
        val cap = maxPages.coerceIn(1, 20)
        val result = mutableListOf<Int>()
        if (rememberedPage in 1..cap) {
            result.add(rememberedPage)
        }
        for (p in 1..cap) {
            if (p != rememberedPage) result.add(p)
        }
        return result
    }

    /**
     * 死循环熔断保护（LOOP_GUARD）：
     * 若同一个拦截步或同一步在 [windowMs]（默认 60 秒）内命中次数达到 [maxHits]（默认 5 次），
     * 判定陷入死循环，立即挂起并通知人工处理。
     */
    fun shouldTriggerLoopGuard(
        recentHitTimestampsMs: List<Long>,
        nowMs: Long,
        windowMs: Long = 60_000L,
        maxHits: Int = 5,
    ): Boolean {
        val cap = maxHits.coerceAtLeast(1)
        val cutoff = nowMs - windowMs.coerceAtLeast(1000L)
        val count = recentHitTimestampsMs.count { it in cutoff..nowMs }
        return count >= cap
    }

    /**
     * 拟人化点击坐标偏移（纯逻辑）：
     * @param randX / @param randY 范围 [-1f, 1f] 的随机数
     * @param radiusNorm 允许偏移的归一化半径（0 表示关闭偏移）
     */
    fun humanizeOffset(
        nx: Float,
        ny: Float,
        radiusNorm: Float,
        randX: Float,
        randY: Float,
    ): Pair<Float, Float> {
        if (radiusNorm <= 0f) return nx.coerceIn(0.01f, 0.99f) to ny.coerceIn(0.01f, 0.99f)
        val dx = randX.coerceIn(-1f, 1f) * radiusNorm
        val dy = randY.coerceIn(-1f, 1f) * radiusNorm
        return (nx + dx).coerceIn(0.01f, 0.99f) to (ny + dy).coerceIn(0.01f, 0.99f)
    }

    /**
     * 命中框内安全点击子区域映射（跨分辨率）：
     * 在模板或文字命中外框 [boxLeft..boxRight, boxTop..boxBottom] 内，
     * 按相对比例 [safeLeft..safeRight, safeTop..safeBottom] 随机采样点击坐标。
     */
    fun computeSafeBoxTap(
        boxLeft: Float,
        boxTop: Float,
        boxRight: Float,
        boxBottom: Float,
        safeLeft: Float,
        safeTop: Float,
        safeRight: Float,
        safeBottom: Float,
        randX: Float,
        randY: Float,
    ): Pair<Float, Float> {
        val sl = safeLeft.coerceIn(0.05f, 0.95f)
        val sr = safeRight.coerceIn(sl, 0.95f)
        val st = safeTop.coerceIn(0.05f, 0.95f)
        val sb = safeBottom.coerceIn(st, 0.95f)
        val rx = sl + (sr - sl) * randX.coerceIn(0f, 1f)
        val ry = st + (sb - st) * randY.coerceIn(0f, 1f)
        val tx = (boxLeft + (boxRight - boxLeft) * rx).coerceIn(0.01f, 0.99f)
        val ty = (boxTop + (boxBottom - boxTop) * ry).coerceIn(0.01f, 0.99f)
        return tx to ty
    }

    /** 分阶段合集切分元数据（零 Android 依赖，供 JVM 单测） */
    data class StageRuleMeta(
        val id: String,
        val groupName: String,
        val enabled: Boolean,
        val isInterrupt: Boolean,
        val bindStation: String,
        val bindRole: String,
    )

    data class StageSlice(
        val stageName: String,
        val ruleIds: List<String>,
    )

    /**
     * 按合集（groupName）与前台配置（enabledStations / selectedCraftByStation）切分严格隔离的执行阶段：
     * - 未勾选的制造台合集整段跳过；
     * - 选「仅收菜」跳过全部 craft:* 合集；选「M62」则只保留 craft:M62 合集；
     * - 相邻同 groupName 归为同一个独立 Stage，未分组单步各自独立，绝不跨阶段误判。
     */
    fun buildExecutionStages(
        rules: List<StageRuleMeta>,
        enabledStations: Set<String>,
        selectedCraftByStation: Map<String, String>,
    ): List<StageSlice> {
        val filtered = rules.filter { r ->
            if (!r.enabled || r.isInterrupt) return@filter false
            if (r.bindStation.isNotBlank() && r.bindStation !in enabledStations) return@filter false
            if (r.bindRole == "craft_slot" || r.bindRole == "craft_after") {
                val wanted = selectedCraftByStation[r.bindStation].orEmpty().trim()
                if (wanted.isBlank()) return@filter false
            } else if (r.bindRole.startsWith("craft:")) {
                val plan = r.bindRole.removePrefix("craft:").trim()
                val wanted = selectedCraftByStation[r.bindStation].orEmpty().trim()
                if (wanted.isBlank() || !wanted.equals(plan, ignoreCase = true)) return@filter false
            }
            true
        }
        if (filtered.isEmpty()) return emptyList()
        val stages = mutableListOf<StageSlice>()
        var curGroup = ""
        val curIds = mutableListOf<String>()
        for (r in filtered) {
            val g = r.groupName.trim()
            if (g.isBlank()) {
                if (curIds.isNotEmpty()) {
                    stages.add(StageSlice(curGroup, curIds.toList()))
                    curIds.clear()
                    curGroup = ""
                }
                stages.add(StageSlice("", listOf(r.id)))
            } else if (g == curGroup && curIds.isNotEmpty()) {
                curIds.add(r.id)
            } else {
                if (curIds.isNotEmpty()) {
                    stages.add(StageSlice(curGroup, curIds.toList()))
                    curIds.clear()
                }
                curGroup = g
                curIds.add(r.id)
            }
        }
        if (curIds.isNotEmpty()) {
            stages.add(StageSlice(curGroup, curIds.toList()))
        }
        return stages
    }

    /**
     * 解析游戏剩余倒计时文本为总秒数（支持 HH:MM:SS、MM:SS、X小时Y分Z秒 等格式）。
     * 无法解析出正数秒时返回 -1L。
     */
    fun parseCountdownSeconds(rawText: String): Long {
        if (rawText.isBlank()) return -1L
        val cleaned = rawText.trim()
            .replace('：', ':')
            .replace(Regex("""(\d)[-–—](\d)"""), "$1:$2")
        // 1. HH:MM:SS 或 H:MM:SS（若小闹钟图标被 OCR 误认成首位数字如 "411:46:33"/"904:24:40"，取后两位还原真实小时）
        Regex("""(\d{1,3})[:.](\d{1,2})[:.](\d{1,2})""").find(cleaned)?.let { m ->
            var h = m.groupValues[1].toLongOrNull() ?: 0L
            if (h >= 100L) h %= 100L
            val min = m.groupValues[2].toLongOrNull() ?: 0L
            val sec = m.groupValues[3].toLongOrNull() ?: 0L
            if (min < 60 && sec < 60) {
                val total = h * 3600L + min * 60L + sec
                if (total > 0L) return total
            }
        }
        // 1.5 容错：OCR 漏掉第二个冒号（如 "07:2027"）或第一个冒号（如 "0720:27"），绝不截半段误当成 MM:SS！
        Regex("""(\d{1,3})[:.](\d{2})(\d{2})(?!\d)""").find(cleaned)?.let { m ->
            var h = m.groupValues[1].toLongOrNull() ?: 0L
            if (h >= 100L) h %= 100L
            val min = m.groupValues[2].toLongOrNull() ?: 0L
            val sec = m.groupValues[3].toLongOrNull() ?: 0L
            if (min < 60 && sec < 60) {
                val total = h * 3600L + min * 60L + sec
                if (total > 0L) return total
            }
        }
        Regex("""(\d{2,3})(\d{2})[:.](\d{2})(?!\d)""").find(cleaned)?.let { m ->
            var h = m.groupValues[1].toLongOrNull() ?: 0L
            if (h >= 100L) h %= 100L
            val min = m.groupValues[2].toLongOrNull() ?: 0L
            val sec = m.groupValues[3].toLongOrNull() ?: 0L
            if (min < 60 && sec < 60) {
                val total = h * 3600L + min * 60L + sec
                if (total > 0L) return total
            }
        }
        // 1.6 容错：OCR 把两个冒号全都吞掉（如真机实测 ")112226" / "002921" / "4112226"），
        // 严格限定 6~7 位独立数字且时∈[0..23]、分秒∈[0..59]，绝不误认 20 位 UID 或普通大数字。
        Regex("""(?<!\d)(\d{6,7})(?!\d)""").find(cleaned)?.let { m ->
            val six = m.groupValues[1].takeLast(6)
            val h = six.substring(0, 2).toLongOrNull() ?: -1L
            val min = six.substring(2, 4).toLongOrNull() ?: -1L
            val sec = six.substring(4, 6).toLongOrNull() ?: -1L
            if (h in 0L..23L && min in 0L..59L && sec in 0L..59L) {
                val total = h * 3600L + min * 60L + sec
                if (total > 0L) return total
            }
        }
        // 2. MM:SS（要求末尾无多余数字，防止把漏冒号的 HH:MMSS 错截成 MM:SS）
        Regex("""(\d{1,3}):(\d{2})(?!\d)""").find(cleaned)?.let { m ->
            val min = m.groupValues[1].toLongOrNull() ?: 0L
            val sec = m.groupValues[2].toLongOrNull() ?: 0L
            if (sec < 60) {
                val total = min * 60L + sec
                if (total > 0L) return total
            }
        }
        // 3. 中文 X小时Y分Z秒 / X时Y分 / Y分Z秒
        var total = 0L
        var matchedAny = false
        Regex("""(\d+)\s*(?:小时|时|h|H)""").find(cleaned)?.let {
            total += (it.groupValues[1].toLongOrNull() ?: 0L) * 3600L
            matchedAny = true
        }
        Regex("""(\d+)\s*(?:分钟|分|m|M)""").find(cleaned)?.let {
            total += (it.groupValues[1].toLongOrNull() ?: 0L) * 60L
            matchedAny = true
        }
        Regex("""(\d+)\s*(?:秒钟|秒|s|S)""").find(cleaned)?.let {
            total += (it.groupValues[1].toLongOrNull() ?: 0L)
            matchedAny = true
        }
        return if (matchedAny && total > 0L) total else -1L
    }

    /**
     * 解析制造台等级文本（如 "Lv.2" / "LV 3" / "2级"），返回 1..3；无法解析返回 0。
     */
    fun parseStationLevel(rawText: String): Int {
        if (rawText.isBlank()) return 0
        val cleaned = rawText.trim()
        Regex("""[Ll][Vv]\.?\s*([1-3])""").find(cleaned)?.let { m ->
            return m.groupValues[1].toIntOrNull() ?: 0
        }
        Regex("""([1-3])\s*级""").find(cleaned)?.let { m ->
            return m.groupValues[1].toIntOrNull() ?: 0
        }
        return 0
    }

    /**
     * 判断当前画面是否处于游戏冷启动/更新加载态（老手机较慢时自动延长超时等待，绝不误报未登录）。
     */
    fun isGameLoadingText(ocrText: String): Boolean {
        if (ocrText.isBlank()) return false
        val lower = ocrText.lowercase().filterNot { it.isWhitespace() }
        val keywords = listOf(
            "正在检查扩展资源",
            "检查扩展资源",
            "正在初始化",
            "正在更新",
            "检查更新",
            "正在加载",
            "加载中",
            "加载资源",
            "正在登陆",
            "正在登录",
            "资源加载",
            "正在连接",
            "着色器",
            "unreal",
            "timi",
        )
        return keywords.any { lower.contains(it) }
    }

    /**
     * 规范化制造台下拉分类 OCR 文本：去除空格与边框符号，并纠偏真机 ML Kit 常见形近误读
     *（如「瞄具→喵具」「头盔→买盔」「枪口→抢口」），避免 2 字短分类被单字误读打成 0.50 分直接漏判。
     */
    fun normalizeCategoryOcr(raw: String): String {
        if (raw.isBlank()) return ""
        val stripped = raw.trim()
            .replace(Regex("[\\s|+·•—\\-vVˇ▽▼<>〈〉‹›]+"), "")
            .replace("买盔", "头盔")
            .replace("提把", "握把")
            .replace("据把", "握把")
            .replace("瞄准", "瞄准")
        return buildString(stripped.length) {
            for (ch in stripped) {
                append(
                    when (ch) {
                        '喵' -> '瞄'
                        '抢', '搶', '槍' -> '枪'
                        '託' -> '托'
                        '頭' -> '头'
                        '護' -> '护'
                        '藥' -> '药'
                        '裝' -> '装'
                        '彈' -> '弹'
                        '級' -> '级'
                        '類' -> '类'
                        '體' -> '体'
                        '擊' -> '击'
                        '備' -> '备'
                        '戰' -> '战'
                        '術' -> '术'
                        '據' -> '握'
                        else -> ch.lowercaseChar()
                    },
                )
            }
        }
    }

    /**
     * 判断下拉菜单某一行 OCR 文本是否命中目标分类（兼容实测别名与单字形近误读，同时避免前/后握把串台）。
     */
    fun matchesCategoryLabel(targetLabel: String, ocrText: String): Boolean {
        val normTarget = normalizeCategoryOcr(targetLabel)
        val normOcr = normalizeCategoryOcr(ocrText)
        if (normTarget.isBlank() || normOcr.isBlank()) return false
        val candidates = when (normTarget) {
            "瞄具" -> listOf("瞄具", "光学瞄具", "瞄准镜", "倍镜")
            "枪口" -> listOf("枪口", "枪口配件")
            "战术配件" -> listOf("战术配件", "功能配件")
            "狙击枪" -> listOf("狙击枪", "狙击步枪")
            "精准射手步枪" -> listOf("精准射手步枪", "射手步枪")
            "机枪" -> listOf("机枪", "轻机枪")
            "维修插板" -> listOf("维修插板", "维修工具包", "维修包")
            else -> listOf(normTarget)
        }
        return candidates.any { cand -> normOcr.contains(cand) }
    }

    /**
     * 基于下拉菜单当前可见项的真实坐标计算安全滑动轨迹 `[swipeX, startY, endY]`：
     * 严格限制在下拉弹窗可视高度以内（y <= 0.44），绝不点到弹窗下方空白处把下拉菜单误关掉。
     */
    fun computeDropdownSwipe(
        menuYs: List<Float>,
        menuXs: List<Float>,
        fallbackX: Float,
        scrollDown: Boolean,
    ): FloatArray {
        val inMenuYs = menuYs.filter { it in 0.165f..0.46f }
        val swipeX = if (menuXs.isNotEmpty()) {
            menuXs.average().toFloat().coerceIn(0.185f, 0.275f)
        } else {
            fallbackX.coerceIn(0.185f, 0.275f)
        }
        val topY: Float
        val bottomY: Float
        if (inMenuYs.size >= 2) {
            topY = inMenuYs.min().coerceIn(0.175f, 0.26f)
            bottomY = inMenuYs.max().coerceIn((topY + 0.08f).coerceAtMost(0.44f), 0.44f)
        } else {
            topY = 0.195f
            bottomY = 0.415f
        }
        return if (scrollDown) {
            floatArrayOf(swipeX, bottomY, topY)
        } else {
            floatArrayOf(swipeX, topY, bottomY)
        }
    }

    /**
     * 检测「一键补齐」后可能弹出的交易行「价格变动提醒」弹窗（全部 4 个制造台通用）。
     * 用于提前拦截并关闭重买，防止弹窗里的材料名（如「初级子弹生产零件」）误触「生产」规则。
     */
    fun isPriceChangeDialog(ocrText: String): Boolean {
        if (ocrText.isBlank()) return false
        val norm = ocrText.replace(Regex("\\s+"), "")
        return norm.contains("价格变动提醒") ||
            norm.contains("物品价格有变动") ||
            (norm.contains("价格变动") && (norm.contains("来自:交易行") || norm.contains("来自：交易行")))
    }

    /**
     * 检测是否已进入「正在制造中」的单台详情页（同时出现「中止」与「剩余时间/利余时间」倒计时）。
     * 命中返回剩余秒数（> 0），未命中返回 -1L，用于总览漏读倒计时后的兜底跳过返回。
     */
    fun extractAlreadyCraftingSeconds(ocrText: String): Long {
        if (ocrText.isBlank()) return -1L
        val norm = ocrText.replace(Regex("\\s+"), "")
        if (!norm.contains("中止")) return -1L
        val idx = norm.indexOf("剩余时间").takeIf { it >= 0 }
            ?: norm.indexOf("利余时间").takeIf { it >= 0 }
            ?: return -1L
        return parseCountdownSeconds(norm.substring(idx).take(24))
    }
}
