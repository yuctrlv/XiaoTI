package com.xiaoti.auto.rules

import com.xiaoti.auto.ocr.OcrEngine

const val DEFAULT_THRESHOLD = 0.7f
const val DEFAULT_MAX_RETRY = 3

/** 一条规则命中后干什么 */
enum class RuleAct {
    /** 点一下（默认） */
    TAP,

    /** 既发通知提醒用户，又自动点一下目标 */
    NOTIFY_AND_TAP,

    /** 不点，弹条通知喊人并停住等待 */
    NOTIFY,

    /** 什么都不做，只是记一下看到过 */
    NOTHING,

    /** 命中后立即结束当前合集/阶段，跳入下一个合集 */
    SKIP_STAGE,

    /** 只框选区域识别制造剩余倒计时，不点击 */
    READ_COUNTDOWN,

    /** 直接按设定方向与力度滑动屏幕 */
    SWIPE,
}

enum class ScrollDir(val label: String) {
    UP("上滑（往下翻列表）"),
    DOWN("下滑（往上翻列表）"),
    LEFT("左滑"),
    RIGHT("右滑"),
}

enum class ScrollStrength(val label: String, val spanRatio: Float, val durationMs: Int, val desc: String) {
    GENTLE("轻柔微移", 0.22f, 520, "慢推稳停无惯性，一格一格找防滑过头"),
    NORMAL("标准翻屏", 0.38f, 420, "干脆推进兼顾重叠区，配合核对铁闸极速查找"),
    STRONG("大幅快翻", 0.58f, 300, "较大跨度快滚，适合长列表快速到底或回顶"),
}

/** 单步重复执行模式（每一遍都重新抓帧识别确认画面后再点击，绝不盲戳旧坐标） */
enum class StepRepeatMode(val label: String, val desc: String) {
    /** 每一遍都先重新识别确认画面，再点击目标；跑满 repeatCount 遍进入下一步（1 = 普通单次） */
    TIMES("指定遍数", "每一遍都先重新识别确认画面，再点击目标；跑满 N 遍自动进入下一步"),
    /** 首次命中后持续重新识别并点击，直到画面连续认不到该目标时自动进入下一步 */
    UNTIL_GONE("点到消失", "只要画面还能识别出目标就继续点击，目标消失后自动进入下一步"),
    /** 一直守在这一步循环「等待识别 → 命中点击 → 等间隔 → 再识别」，直到手动跳过或停止 */
    INFINITE("一直重复", "一直盯着画面识别，只要认出来就点击该位置，适合单步持续挂机"),
}

/**
 * 单卡串联动作链中的后续子点击（例如「选择条目 → 确认操作 → 完成提交」合并在一张卡里连续点完）。
 * 支持按按钮模板图识别点击（带可选 ROI 区域锁），也支持固定坐标点击。
 */
data class ChainAction(
    val id: String = "",
    val name: String = "",
    val templateFile: String = "",
    val fixedNx: Float = -1f,
    val fixedNy: Float = -1f,
    val useRoi: Boolean = false,
    val roiLeft: Float = 0f,
    val roiTop: Float = 0f,
    val roiRight: Float = 1f,
    val roiBottom: Float = 1f,
    /** 执行本子动作前的等待时间（毫秒，给上一下点击后的弹窗/动画留时间） */
    val waitMs: Int = 750,
    /** 按图寻找该子按钮的最长等待时间（毫秒） */
    val timeoutMs: Int = 6000,
)

/**
 * 一条规则 = 一个「界面长什么样」的描述 + 到这儿该干什么。
 *
 * screenText 是判定用的词，一个也能用，词越多判定越准。
 * 一个词命中的界面可能到处都有，三个词同时出现基本就是那个界面。
 * 如果界面里的字老认不准，也可以只放一张模板图，用图片来认。
 */
data class ScreenRule(
    val id: String,
    val name: String = "",
    /** 判定词，至少两个。全部出现才算这个界面 */
    val screenText: List<String> = emptyList(),
    /** 要点的字；空 = 只看不点 */
    val targetText: String = "",
    val act: RuleAct = RuleAct.TAP,
    /** act = NOTIFY 时弹出来的字 */
    val notifyText: String = "",
    /**
     * 需要多大比例的判定词出现才算命中。1 = 全部都要出现。
     * 想宽松点就 0.6，比如界面上有时会漏认一个词。
     */
    val minCoverage: Float = 1f,
    /** 0 = 用这个 App 的默认值 */
    val threshold: Float = 0f,
    /** >= 0 表示点固定位置（给纯图标按钮用），优先级高于 targetText */
    val fixedNx: Float = -1f,
    val fixedNy: Float = -1f,
    /** 要点的字不在画面上时，先往上滑找它 */
    val scrollToFind: Boolean = false,
    val scrollTimes: Int = 3,
    /**
     * 可选：一或多张模板图（存在 App 私有目录里的文件名）。
     * 有它的时候优先用图片模板判定，不再依赖 OCR 把那几个字认出来。
     * 多张 = 同一个按钮在不同界面/不同皮肤下的样子，任意一张命中都算。
     */
    val templateFiles: List<String> = emptyList(),
    /** 模板匹配分数达到多少算命中，0.4~0.98（仅当 customThreshold=true 时覆盖全局设置） */
    val templateThreshold: Float = 0.82f,
    /** 是否启用本步独立阈值：false=跟随「设置 → 运行设置」里的全局达标线；true=使用本步单独配置的阈值 */
    val customThreshold: Boolean = false,
    /**
     * 两段式识别 · 阶段 1（可选）：页面场景特征图（文件名）。
     * 非空时，先用宽松阈值确认当前已处于目标页面/场景，通过后再执行阶段 2 按钮模板匹配，大幅杜绝跨页误触。
     */
    val sceneTemplateFile: String = "",
    /** 阶段 1 页面特征图的宽松达标线（默认 0.55，只需大致对上页面即可） */
    val sceneThreshold: Float = 0.55f,
    /** true=整屏快速结构初筛（降采样至 160px 宽，抗 3D 动态画面抖动）；false=局部特征锚点多尺度匹配 */
    val sceneFullScreen: Boolean = false,
    /**
     * 阶段 2 区域限定（ROI）：仅在按钮原始位置附近区域找图，速度提升约 5 倍并杜绝屏幕别处相似图标误点。
     */
    val useSearchRegion: Boolean = false,
    val roiLeft: Float = 0f,
    val roiTop: Float = 0f,
    val roiRight: Float = 1f,
    val roiBottom: Float = 1f,
    /**
     * 模板命中多个位置时，点第几个（从 0 开始）。
     * 0 = 最上面那个。配合模板匹配的 points 列表使用。
     */
    val imageIndex: Int = 0,
    /** 同一步最多点几次；到了还没过就停下喊人，避免一直卡在同一页。0 = 不限 */
    val maxTries: Int = 3,
    /** 单步重复执行模式（指定遍数 / 点到消失 / 一直重复） */
    val repeatMode: StepRepeatMode = StepRepeatMode.TIMES,
    /** 命中后重复「识别+点击」的遍数（1~99；仅在 repeatMode=TIMES 时生效，1=普通单次） */
    val repeatCount: Int = 1,
    /** 每遍点击完等待多久再重新抓帧识别（毫秒，默认 800ms） */
    val repeatIntervalMs: Int = 800,
    /** 多张按钮模板图时，是否每轮循环按顺序轮换匹配其中一张（如条目 A → B → C） */
    val rotateTemplates: Boolean = false,
    /** 命中并执行主动作后，自动串联执行的后续子点击列表（减少卡片数量） */
    val chain: List<ChainAction> = emptyList(),
    /** 所属规则合集名称（非空时，相邻同合集步骤在列表中自动折叠归组） */
    val groupName: String = "",
    val enabled: Boolean = true,
    /** 整屏 OCR 排除词：画面中出现任一排除词则本规则判定为不命中（防弹窗遮挡误判） */
    val excludeText: List<String> = emptyList(),
    /** 目标点击区域锁：全屏多词确认页面后，仅在该区域内寻找 targetText 点击（防同名标题误点） */
    val useTargetRoi: Boolean = false,
    val targetRoiLeft: Float = 0f,
    val targetRoiTop: Float = 0f,
    val targetRoiRight: Float = 1f,
    val targetRoiBottom: Float = 1f,
    /** 命中框内安全点击子区域（相对框自身宽高的 0~1 比例，跨分辨率安全点击） */
    val useSafeTapBox: Boolean = false,
    val safeTapLeft: Float = 0.2f,
    val safeTapTop: Float = 0.2f,
    val safeTapRight: Float = 0.8f,
    val safeTapBottom: Float = 0.8f,
    /** 是否为全局拦截步（每帧优先检查，处理完不推进主流程指针） */
    val isInterrupt: Boolean = false,
    /** 单步独立超时秒数（0 表示跟随全局设置） */
    val stepTimeoutSec: Int = 0,
    /** 滑动方向与力度（支持模板图与文字双模滑动查找，以及 SWIPE 动作） */
    val scrollDir: ScrollDir = ScrollDir.UP,
    val scrollStrength: ScrollStrength = ScrollStrength.NORMAL,
    /** true = 可选步骤（未出现自动跳过）；false = 必经步骤（超时截现场图报错停止） */
    val optionalStep: Boolean = false,
    /** 绑定制造台 ID（"" = 公共必跑；tech/workbench/pharmacy/armor） */
    val bindStation: String = "",
    /** 绑定角色（"" = 常规；collect = 收菜领取；craft_slot = 动态道具槽；craft_after = 选完道具后的续造步；no_material = 缺材料处理） */
    val bindRole: String = "",
    /** 动态道具槽映射：道具名 -> 对应模板图文件名（仅在 bindRole == "craft_slot" 时使用） */
    val craftItemTemplates: Map<String, String> = emptyMap(),
) {
    val isTapAction: Boolean get() = act == RuleAct.TAP || act == RuleAct.NOTIFY_AND_TAP
    val hasSceneGate: Boolean get() = sceneTemplateFile.isNotBlank()
    val hasValidRoi: Boolean get() = useSearchRegion && (roiRight - roiLeft) > 0.02f && (roiBottom - roiTop) > 0.02f
    val repeatBadgeText: String
        get() = when (repeatMode) {
            StepRepeatMode.INFINITE -> "∞ 一直点"
            StepRepeatMode.UNTIL_GONE -> "点到消失"
            StepRepeatMode.TIMES -> if (repeatCount > 1) "×${repeatCount}遍" else "×1遍"
        }

    val canTap: Boolean get() = isTapAction &&
        (targetText.isNotBlank() || fixedNx >= 0f || templateFiles.isNotEmpty())
    val displayName: String get() = name.ifBlank { screenText.firstOrNull() ?: id }

    /** 只有一个判定词时容易误点，界面上给个温和提醒，但不拦着保存 */
    val weak: Boolean get() = screenText.count { it.isNotBlank() } < 2 && templateFiles.isEmpty()

    fun describe(): String = when (act) {
        RuleAct.NOTIFY -> "仅提醒「${notifyText.ifBlank { displayName }}」"
        RuleAct.NOTHING -> if (templateFiles.isNotEmpty()) "看模板图" else "只看不点"
        RuleAct.SKIP_STAGE -> "命中跳出当前合集"
        RuleAct.READ_COUNTDOWN -> "识别剩余倒计时（不点击）"
        RuleAct.SWIPE -> "${scrollDir.label} · ${scrollStrength.label}"
        RuleAct.TAP, RuleAct.NOTIFY_AND_TAP -> {
            val prefix = if (act == RuleAct.NOTIFY_AND_TAP) "通知并" else ""
            val base = when {
                fixedNx >= 0f -> "${prefix}点固定位置 ${"%.0f".format(fixedNx * 100)}%, ${"%.0f".format(fixedNy * 100)}%"
                targetText.isNotBlank() -> "${prefix}点「$targetText」"
                templateFiles.isNotEmpty() -> "${prefix}点按钮第 ${imageIndex + 1} 个"
                else -> "只看不点"
            }
            val extra = buildString {
                if (hasSceneGate) append(" · 先认页面")
                if (hasValidRoi) append(" · 区域锁")
                when (repeatMode) {
                    StepRepeatMode.INFINITE -> append(" · ∞一直识别点击")
                    StepRepeatMode.UNTIL_GONE -> append(" · 一直识别点到消失")
                    StepRepeatMode.TIMES -> if (repeatCount > 1) append(" · 重复识别点击${repeatCount}遍")
                }
                if (rotateTemplates && templateFiles.size > 1) append(" · 轮换${templateFiles.size}图")
                if (chain.isNotEmpty()) append(" · 串联+${chain.size}步")
                if (scrollToFind) append(" · ${scrollStrength.label}查找")
                if (optionalStep) append(" · 可选")
                if (bindRole.startsWith("craft:")) append(" · 方案:${bindRole.removePrefix("craft:")}")
                else if (bindRole == "no_material") append(" · 缺材料")
                if (maxTries > 0 && repeatMode == StepRepeatMode.TIMES && repeatCount <= 1) append(" · 最多${maxTries}次")
            }
            base + extra
        }
    }
}

/**
 * 一条规则在这一帧的得分。
 *
 * 置信度 = 命中率 × 0.8 + 平均相似度 × 0.2
 * 命中率 = 判定词里「出现了几个」/ 一共几个词。
 * 这就是用户要的「置信度排序」：每帧给所有规则打分，谁高就是现在停在哪一步。
 */
data class RuleScore(
    val rule: ScreenRule,
    /** 0~1，用来排序 */
    val score: Float,
    /** 判定词的命中比例 */
    val coverage: Float,
    /** 命中了几个词 / 一共几个词 */
    val hitWords: Int,
    val totalWords: Int,
    /** 平均相似度 */
    val avg: Float,
    /** 命中的那行（用来点它或者打日志） */
    val anchor: OcrEngine.Line?,
    /** 要点的目标行 */
    val target: OcrEngine.Line?,
    /**
     * 模板图命中的全部坐标（nx, ny，0~1），已经按 Y 轴从上到下排好。
     * OCR 命中时为空；图片命中时 [anchor]/[target] 是第一个点的合成行，
     * 真正要“点第几个”由规则里的 imageIndex 决定。
     */
    val points: List<Pair<Float, Float>> = emptyList(),
    /** 命中目标的归一化外框（-1 表示未提供） */
    val hitBoxLeft: Float = -1f,
    val hitBoxTop: Float = -1f,
    val hitBoxRight: Float = -1f,
    val hitBoxBottom: Float = -1f,
) {
    /** 达到规则要求的命中比例，算是真的到了这个界面 */
    val matched: Boolean
        get() = if (totalWords == 1 && points.isNotEmpty()) {
            // 图片规则：命中与否只能由模板自己的阈值决定。
            // 以前拿模板分当 coverage 再去过 rule.minCoverage（默认 1.0），
            // 于是 templateThreshold=0.82 的命中会在这里被第二次拦死 —— 图片规则永远不触发。
            coverage > 0f
        } else {
            totalWords > 0 && coverage >= rule.minCoverage
        }

    fun brief(): String = "${rule.displayName} ${"%.2f".format(score)}（$hitWords/$totalWords）" +
        if (points.isNotEmpty()) " · 图${points.size}处" else ""
}

object Matcher {

    /**
     * 给一条规则打分。不判断「命中没命中」，只算分——命中与否看 [RuleScore.matched]，
     * 排序和「还差多少」都靠这个分数。
     */
    fun score(
        rule: ScreenRule,
        lines: List<OcrEngine.Line>,
        base: Float,
        template: TemplateHit? = null,
        rawLines: List<OcrEngine.Line> = lines,
    ): RuleScore {
        // 排除词短路：画面中出现任一排除词（例如活动公告遮挡），直接判为未命中
        val excludes = rule.excludeText.filter { it.isNotBlank() }
        if (excludes.isNotEmpty() && (lines.isNotEmpty() || rawLines.isNotEmpty())) {
            for (ex in excludes) {
                val need = Similarity.threshold(rule.threshold.takeIf { it > 0f } ?: base, ex)
                val pool = if (ex.any { it.isDigit() }) rawLines else lines
                if (pool.any { Similarity.best(ex, it.text) >= need }) {
                    return RuleScore(rule, 0f, 0f, 0, rule.screenText.size.coerceAtLeast(1), 0f, null, null)
                }
            }
        }

        // 正常识别、前瞻和滚动共用这道检查，不能仅凭通用筛选按钮跨台命中。
        val stationSlot = rule.bindRole == "craft_slot" && rule.bindStation in StationPage.names
        if (stationSlot && !StationPage.read(rawLines).accepts(rule.bindStation)) {
            return RuleScore(rule, 0f, 0f, 0, 1, 0f, null, null)
        }

        val cleanTargetPool = if (rule.useTargetRoi) {
            lines.filter {
                it.nx in rule.targetRoiLeft..rule.targetRoiRight &&
                    it.ny in rule.targetRoiTop..rule.targetRoiBottom
            }
        } else {
            lines
        }
        val rawTargetPool = if (rule.useTargetRoi) {
            rawLines.filter {
                it.nx in rule.targetRoiLeft..rule.targetRoiRight &&
                    it.ny in rule.targetRoiTop..rule.targetRoiBottom
            }
        } else {
            rawLines
        }

        fun findTarget(targetText: String): OcrEngine.Line? {
            if (targetText.isBlank()) return null
            if (rule.bindRole == "craft_slot") {
                val list = rawTargetPool.filter { it.nx < 0.28f && it.ny in 0.18f..0.97f }
                return Similarity.findCraft(targetText, list, base)?.first
            }
            // 目标词优先在保留数字的原始 OCR 行里找（防止 "7.62x51mm M62" / "H09 防暴头盔" 数字被剔除后永远失配）
            return Similarity.find(targetText, rawTargetPool, base)?.first
                ?: Similarity.find(targetText, cleanTargetPool, base)?.first
        }

        // 有模板图并且这次真的拿图去比了：模板命中就说了算，不再被 OCR 漏字拖累。
        // 但有字、模板又没命中时，仍回退到 OCR——不能因为传了张图就把词废掉。
        val hasWords = rule.screenText.any { it.isNotBlank() }
        if (template != null && (template.matched || !hasWords)) {
            val matched = template.matched
            val anchor = OcrEngine.Line(
                text = "模板图",
                rect = android.graphics.Rect(
                    (template.nx * 1000).toInt() - 1,
                    (template.ny * 1000).toInt() - 1,
                    (template.nx * 1000).toInt() + 1,
                    (template.ny * 1000).toInt() + 1,
                ),
                nx = template.nx,
                ny = template.ny,
            )
            val target = when {
                !rule.isTapAction -> null
                rule.fixedNx >= 0f -> anchor
                rule.targetText.isNotBlank() -> findTarget(rule.targetText) ?: anchor
                else -> anchor
            }
            val fw = template.frameWidth.toFloat()
            val fh = template.frameHeight.toFloat()
            val hasBox = fw > 0f && fh > 0f && template.bestRight > template.bestLeft && template.bestBottom > template.bestTop
            return RuleScore(
                rule = rule,
                score = template.score.coerceIn(0f, 1f),
                coverage = if (matched) template.score.coerceIn(0f, 1f) else 0f,
                hitWords = if (matched) 1 else 0,
                totalWords = 1,
                avg = template.score,
                anchor = anchor,
                target = target,
                points = template.points,
                hitBoxLeft = if (hasBox) (template.bestLeft / fw).coerceIn(0f, 1f) else -1f,
                hitBoxTop = if (hasBox) (template.bestTop / fh).coerceIn(0f, 1f) else -1f,
                hitBoxRight = if (hasBox) (template.bestRight / fw).coerceIn(0f, 1f) else -1f,
                hitBoxBottom = if (hasBox) (template.bestBottom / fh).coerceIn(0f, 1f) else -1f,
            )
        }

        // 默认选品规则只负责确认列表。筛选后使用道具名的搜索规则仍须实际命中道具。
        if (stationSlot && rule.screenText == listOf("全部类型")) {
            return RuleScore(rule, 1f, 1f, 1, 1, 1f, null, findTarget(rule.targetText))
        }

        val words = rule.screenText.filter { it.isNotBlank() }
        if (words.isEmpty()) {
            return RuleScore(rule, 0f, 0f, 0, 0, 0f, null, null)
        }

        var hitWords = 0
        var sum = 0f
        var anchor: OcrEngine.Line? = null
        var anchorScore = 0f

        for (word in words) {
            val need = Similarity.threshold(rule.threshold.takeIf { it > 0f } ?: base, word)
            val wordPool = if (word.any { it.isDigit() }) rawLines else lines
            var best = 0f
            var bestLine: OcrEngine.Line? = null
            for (line in wordPool) {
                val s = Similarity.best(word, line.text)
                if (s > best) {
                    best = s
                    bestLine = line
                }
            }
            sum += best
            if (best >= need) hitWords++
            if (best > anchorScore) {
                anchorScore = best
                anchor = bestLine
            }
        }

        val n = words.size
        val coverage = hitWords.toFloat() / n
        val avg = sum / n
        val score = (coverage * 0.8f + avg * 0.2f).coerceIn(0f, 1f)

        val target = when {
            !rule.isTapAction -> null
            rule.fixedNx >= 0f -> anchor
            rule.targetText.isBlank() -> null
            else -> findTarget(rule.targetText)
        }
        return RuleScore(rule, score, coverage, hitWords, n, avg, anchor, target)
    }

    /** 给一堆规则打分，按分数从高到低排 */
    fun rank(
        rules: List<ScreenRule>,
        lines: List<OcrEngine.Line>,
        base: Float,
        templates: Map<String, TemplateHit> = emptyMap(),
        rawLines: List<OcrEngine.Line> = lines,
    ): List<RuleScore> =
        rules.filter { it.enabled }
            .map { score(it, lines, base, templates[it.id], rawLines) }
            .sortedByDescending { it.score }

    /** 只要命中的，最高的排前面 */
    fun hits(
        rules: List<ScreenRule>,
        lines: List<OcrEngine.Line>,
        base: Float,
        templates: Map<String, TemplateHit> = emptyMap(),
        rawLines: List<OcrEngine.Line> = lines,
    ): List<RuleScore> = rank(rules, lines, base, templates, rawLines).filter { it.matched }

    /** 最高分那条（不管命中没命中），调试界面用来显示「最像第几步」 */
    fun top(
        rules: List<ScreenRule>,
        lines: List<OcrEngine.Line>,
        base: Float,
        templates: Map<String, TemplateHit> = emptyMap(),
        rawLines: List<OcrEngine.Line> = lines,
    ): RuleScore? = rank(rules, lines, base, templates, rawLines).firstOrNull()
}
