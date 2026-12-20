package com.xiaoti.auto.account

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 多号轮换（QQ 切换 + 登录/退出 + CN UID 核对）的纯逻辑识图规则与解析引擎。
 *
 * 设计原则：
 * 1. 零 Android 依赖：全部基于归一化坐标（0f..1f）和 OCR 文本行计算，可直接跑 JVM 单测；
 * 2. 一套规则通吃新机型「居中悬浮小窗」与老机型「全屏铺开 / 左右黑边居中」：
 *    - 不写死小窗固定坐标，所有按钮均按 OCR 文本位置动态定位；
 *    - QQ 账号列表局部放大裁剪以「选择要登录的账号」「添加账号」为动态尺子，宽度自适应伸缩；
 * 3. 安全护栏：
 *    - 协议复选框通过亮白像素占比判定是否已勾选，已勾选绝不重复点击取消；
 *    - QQ 账号列表点击坐标严格锁定在行左中部，彻底避开最右侧的「×」删除登录态按钮；
 *    - CN UID 自动剥离下划线后的实时时间戳（如 `_202612161442`），只保留稳定账号 UID。
 */
object AccountSwitchPolicy {

    /** 账号切换流程中可能遇到的 7 类界面状态 */
    enum class AccountScreen {
        /** 游戏登录页（含微信登录、QQ登录、用户协议行） */
        LOGIN_PAGE,

        /** QQ 授权确认首页（申请使用 QQ 头像/昵称，含「同意」「切换账号」） */
        QQ_AUTH_CONFIRM,

        /** QQ 账号选择列表页（含「选择要登录的账号」「添加账号」及各 QQ 号条目） */
        QQ_ACCOUNT_PICKER,

        /** QQ 二次信息授权页（首次/新号授权：申请使用游戏账号信息，含「同意」「拒绝」） */
        QQ_SECONDARY_AUTH,

        /** 游戏大厅主页（含「特勤处」「行前备战」与右上角「设置」） */
        GAME_LOBBY,

        /** 游戏设置页（含「模式切换」「基础设置」与右下角「退出登录」） */
        GAME_SETTINGS,

        /** 退出登录二次确认弹窗（含「确定退出登录」「取消」「确认」） */
        LOGOUT_CONFIRM,

        /** 未命中上述任何切号相关界面 */
        UNKNOWN,
    }

    /** 归一化 OCR 文本框（0f..1f，相对于整屏画面） */
    data class OcrBox(
        val text: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val cx: Float get() = (left + right) * 0.5f
        val cy: Float get() = (top + bottom) * 0.5f
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    /** 归一化矩形（0f..1f） */
    data class NormRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
        val cx: Float get() = (left + right) * 0.5f
        val cy: Float get() = (top + bottom) * 0.5f
    }

    /** 归一化点击点（0f..1f） */
    data class NormPoint(
        val nx: Float,
        val ny: Float,
    )

    /** 账号列表页解析出的单条 QQ 账号记录（同时用于「一键扫描录制」与「精准切换点选」） */
    data class QqAccountEntry(
        val qqNumber: String,
        val nickname: String,
        val tapPoint: NormPoint,
        val qqBox: OcrBox,
    )

    /** 一帧画面的分类结果与关键按钮坐标 */
    data class ScreenDetection(
        val screen: AccountScreen,
        val targets: Map<String, NormPoint> = emptyMap(),
        val detail: String = "",
    ) {
        fun target(key: String): NormPoint? = targets[key]

        /** 只有已认出的新页面才换计时。过渡黑帧、重复候选和重试不延长同一步。 */
        fun pageLabel(eventCandidate: Boolean, loading: Boolean): String? = when (screen) {
            AccountScreen.LOGIN_PAGE -> "游戏登录"
            AccountScreen.QQ_AUTH_CONFIRM -> "QQ 授权"
            AccountScreen.QQ_ACCOUNT_PICKER -> "QQ 账号列表"
            AccountScreen.QQ_SECONDARY_AUTH -> "QQ 二次授权"
            AccountScreen.GAME_LOBBY -> "游戏大厅"
            AccountScreen.GAME_SETTINGS -> "游戏设置"
            AccountScreen.LOGOUT_CONFIRM -> "退出确认"
            AccountScreen.UNKNOWN -> when {
                target(KEY_BACK_TO_LOBBY) != null -> detail
                target(KEY_ENTER_HAZARD) != null -> "模式选择页"
                target(KEY_CLOSE_EVENT) != null || eventCandidate -> "活动弹窗"
                loading -> "游戏加载"
                else -> null
            }
        }
    }

    // 常用目标按钮 Key（统一常量，避免拼写错）
    const val KEY_QQ_LOGIN = "qq_login"
    const val KEY_WECHAT_LOGIN = "wechat_login"
    const val KEY_AGREEMENT_CHECKBOX = "agreement_checkbox"
    const val KEY_AGREE = "agree"
    const val KEY_SWITCH_ACCOUNT = "switch_account"
    const val KEY_REJECT = "reject"
    const val KEY_BACK_TO_LOBBY = "back_to_lobby"
    const val KEY_CLOSE_EVENT = "close_event"
    const val KEY_ENTER_HAZARD = "enter_hazard"
    const val KEY_SETTINGS = "settings"
    const val KEY_LOGOUT = "logout"
    const val KEY_CONFIRM = "confirm"
    const val KEY_CANCEL = "cancel"

    /** 协议复选框亮白像素占比阈值：未勾选为深灰黑框（<0.02），已勾选含明显白勾（通常 0.08~0.28） */
    const val CHECKBOX_WHITE_RATIO_THRESHOLD = 0.045f

    private val WHITESPACE_RE = Regex("\\s+")
    private val EDGE_NOISE_RE = Regex("^[^\\u4e00-\\u9fffa-zA-Z0-9]+|[^\\u4e00-\\u9fffa-zA-Z0-9]+$")
    private val QQ_DIGITS_RE = Regex("\\d{5,12}")
    // 只接受有明确结束边界的完整号码，避免把时间戳或截断的前半段当作 UID。
    private val stampedUid = Regex("""(?<![0-9])([0-9]{20,21})[._\- ]+20[0-9]{10}(?![0-9])""")
    private val labelledUid = Regex("""(?:CN *)?UID[:： ]*([0-9]{20,21})(?:[._ -]+[0-9OolI]{9,14})?""", RegexOption.IGNORE_CASE)
    private val uidDigits = Regex("[0-9]{20,21}")
    fun isCompleteUid(value: String): Boolean = uidDigits.matches(value)

    /** 规范化文本：去空白、剥离按钮边框噪声符号、统一常见繁简字与小写 */
    internal fun normalize(raw: String): String {
        val noSpace = WHITESPACE_RE.replace(raw, "")
        val stripped = EDGE_NOISE_RE.replace(noSpace, "")
        return buildString(stripped.length) {
            for (ch in stripped) {
                append(
                    when (ch) {
                        '換' -> '换'
                        '帳' -> '账'
                        '號' -> '号'
                        '認' -> '认'
                        '選' -> '选'
                        '擇' -> '择'
                        '錄' -> '录'
                        '登' -> '登'
                        '退' -> '退'
                        '確' -> '确'
                        '刪' -> '删'
                        '頭' -> '头'
                        '暱' -> '昵'
                        '稱' -> '称'
                        '戲' -> '戏'
                        '訊' -> '讯'
                        '處' -> '处'
                        '級' -> '级'
                        '製' -> '制'
                        '術' -> '术'
                        '藥' -> '药'
                        '臺' -> '台'
                        '動' -> '动'
                        '場' -> '场'
                        '庫' -> '库'
                        else -> ch.lowercaseChar()
                    },
                )
            }
        }
    }

    /**
     * 按优先级判定当前画面属于哪一个切号阶段，并提取该画面下所有可点击目标的归一化坐标。
     *
     * 优先级说明：
     * 1. 弹窗覆盖层优先于底层页面（LOGOUT_CONFIRM > GAME_SETTINGS；QQ_ACCOUNT_PICKER > QQ_AUTH_CONFIRM）；
     * 2. 二次授权与首次授权靠「游戏账号信息 / 拒绝」明确区分；
     * 3. 按钮坐标全部从 OCR 文本框实时算出，天然兼容悬浮小窗与全屏铺开。
     */
    fun classifyScreen(boxes: List<OcrBox>): ScreenDetection {
        if (boxes.isEmpty()) return ScreenDetection(AccountScreen.UNKNOWN, detail = "无 OCR 文本")

        // 1. 退出登录二次确认弹窗（覆盖在设置页之上，必须最先判）
        val logoutPrompt = findFirst(boxes) { it.contains("确定退出登录") || it.contains("退出登录?") || it.contains("退出登录？") }
        val confirmBox = findFirst(boxes) { it == "确认" || it == "确定" }
        val cancelBox = findFirst(boxes) { it == "取消" }
        if (logoutPrompt != null && confirmBox != null && cancelBox != null) {
            return ScreenDetection(
                screen = AccountScreen.LOGOUT_CONFIRM,
                targets = mapOf(
                    KEY_CONFIRM to NormPoint(confirmBox.cx, confirmBox.cy),
                    KEY_CANCEL to NormPoint(cancelBox.cx, cancelBox.cy),
                ),
                detail = "退出登录确认弹窗",
            )
        }

        // 2. QQ 账号选择列表页（覆盖在 QQ 授权首页下半部，优先于授权首页判定）
        val pickerTitle = findFirst(boxes) {
            it.contains("选择要登录的账号") || it.contains("选择要登录") || it.contains("登录的账号")
        }
        val addAccountBox = findFirst(boxes) { it.contains("添加账号") }
        if (pickerTitle != null && (addAccountBox != null || hasAnyText(boxes, "申请使用", "qq头像", "三角洲"))) {
            return ScreenDetection(
                screen = AccountScreen.QQ_ACCOUNT_PICKER,
                detail = "QQ 账号选择列表页",
            )
        }

        // 3. QQ 二次信息授权页（申请使用你在三角洲行动的以下信息：游戏账号信息 / 拒绝）
        val gameInfoBox = findFirst(boxes) { it.contains("游戏账号信息") || it.contains("以下信息") }
        val rejectBox = findFirst(boxes) { it == "拒绝" }
        val agreeBox = findBestAgreeButton(boxes)
        if (agreeBox != null && (gameInfoBox != null || (rejectBox != null && hasAnyText(boxes, "申请使用", "三角洲")))) {
            val targets = linkedMapOf(KEY_AGREE to NormPoint(agreeBox.cx, agreeBox.cy))
            if (rejectBox != null) {
                targets[KEY_REJECT] = NormPoint(rejectBox.cx, rejectBox.cy)
            }
            return ScreenDetection(
                screen = AccountScreen.QQ_SECONDARY_AUTH,
                targets = targets,
                detail = "QQ 二次信息授权页",
            )
        }

        // 4. QQ 授权确认首页（申请使用你的 QQ 头像、昵称和朋友关系，含「同意」「切换账号」）
        val switchBox = findFirst(boxes) { it.contains("切换账号") }
        if (agreeBox != null && switchBox != null && hasAnyText(boxes, "申请使用", "qq头像", "昵称", "三角洲")) {
            return ScreenDetection(
                screen = AccountScreen.QQ_AUTH_CONFIRM,
                targets = mapOf(
                    KEY_AGREE to NormPoint(agreeBox.cx, agreeBox.cy),
                    KEY_SWITCH_ACCOUNT to NormPoint(switchBox.cx, switchBox.cy),
                ),
                detail = "QQ 授权确认页",
            )
        }

        // 5. 游戏登录页（微信登录 + QQ登录；注意 ML Kit 常把「QQ登录」误识为「日登录」「0日登录」「00登录」）
        val wechatLoginBox = findFirst(boxes) { it.contains("微信登录") || it.contains("微信登陆") }
        val qqLoginBox = findFirst(boxes) { it.contains("qq登录") || it.contains("qq登陆") }
            ?: if (wechatLoginBox != null) {
                boxes.firstOrNull { b ->
                    val n = normalize(b.text)
                    b !== wechatLoginBox &&
                        (n.endsWith("登录") || n.endsWith("登陆")) &&
                        b.cx > wechatLoginBox.cx + 0.08f &&
                        abs(b.cy - wechatLoginBox.cy) <= 0.06f
                }
            } else {
                null
            }
        val hasAgreementHint = hasAnyText(boxes, "已详细阅读", "腾讯游戏许可", "服务协议", "隐私保护")
        if ((qqLoginBox != null && (wechatLoginBox != null || hasAgreementHint)) ||
            (wechatLoginBox != null && hasAgreementHint)
        ) {
            val qqPoint = if (qqLoginBox != null) {
                NormPoint(qqLoginBox.cx, qqLoginBox.cy)
            } else {
                // 镜像兜底：微信登录与 QQ 登录关于屏幕中心左右对称
                NormPoint((1f - wechatLoginBox!!.cx).coerceIn(0.52f, 0.72f), wechatLoginBox.cy)
            }
            val targets = linkedMapOf(KEY_QQ_LOGIN to qqPoint)
            if (wechatLoginBox != null) {
                targets[KEY_WECHAT_LOGIN] = NormPoint(wechatLoginBox.cx, wechatLoginBox.cy)
            }
            computeAgreementCheckboxRect(boxes)?.let { cb ->
                targets[KEY_AGREEMENT_CHECKBOX] = NormPoint(cb.cx, cb.cy)
            }
            return ScreenDetection(
                screen = AccountScreen.LOGIN_PAGE,
                targets = targets,
                detail = "游戏登录页",
            )
        }

        // 6. 游戏设置页（模式切换 / 基础设置 + 右下角「退出登录」）
        val logoutBtn = findFirst(boxes) {
            it == "退出登录" && it.isNotEmpty()
        } ?: boxes.firstOrNull { normalize(it.text).contains("退出登录") && it.cx >= 0.75f && it.cy >= 0.80f }
        if (logoutBtn != null && hasAnyText(boxes, "模式切换", "基础设置", "操作设置", "音画设置")) {
            return ScreenDetection(
                screen = AccountScreen.GAME_SETTINGS,
                targets = mapOf(KEY_LOGOUT to NormPoint(logoutBtn.cx, logoutBtn.cy)),
                detail = "游戏设置页",
            )
        }

        // 7. 游戏大厅页（特勤处 + 行前备战 + 右上角设置）
        val hasBlacksite = hasAnyText(boxes, "特勤处")
        val hasDeploy = hasAnyText(boxes, "行前备战", "烽火地带", "改枪台", "交易行")
        // 底栏小字可能漏掉特勤处。仅在底栏多个独立导航项和右下角按钮同时出现时补判。
        val bottomMenu = boxes.filter { it.cy > 0.83f && it.cx < 0.6f }
        val lobbyNavCount = listOf("仓库", "部门", "交易行", "特战干员", "改枪台")
            .count { hasAnyText(bottomMenu, it) }
        val deployButton = boxes.any { it.cx > 0.70f && it.cy > 0.72f && normalize(it.text).contains("行前备战") }
        if ((hasBlacksite && hasDeploy) || (deployButton && lobbyNavCount >= 2)) {
            val settingsBox = boxes.firstOrNull {
                normalize(it.text) == "设置" && it.cx >= 0.88f && it.cy <= 0.16f
            }
            val targets = linkedMapOf<String, NormPoint>()
            if (settingsBox != null) {
                // 稍微往上偏 1.5% 点在齿轮+文字正中，容错更稳
                targets[KEY_SETTINGS] = NormPoint(settingsBox.cx, (settingsBox.cy - 0.015f).coerceIn(0.02f, 0.14f))
            }
            return ScreenDetection(
                screen = AccountScreen.GAME_LOBBY,
                targets = targets,
                detail = "游戏大厅页",
            )
        }

        // 只在标题/总览特征同时匹配时允许点左上角返回，避免把大厅底栏误判成返回按钮。
        // 真机 ML Kit 经常把左上角「< 特勤处」读成「人特動处」、「升级制造」读成「升级級制造」，
        // 或把「< 工作台」读成「ぐ工作台」「H作台」，这里按实测噪声做定向容错。
        val stations = setOf("技术中心", "工作台", "制药台", "防具台")
        val stationTitleAliases = listOf("技术中心", "工作台", "h作台", "制药台", "甜药台", "世药台", "防具台")
        fun isOverviewTitle(norm: String): Boolean = norm.contains("特勤处") || norm.contains("特动处")
        fun isStationTitle(norm: String): Boolean = stationTitleAliases.any { norm.contains(it) }

        if (confirmBox == null && cancelBox == null) {
            val topLeftTitle = boxes.firstOrNull { b ->
                b.cx < 0.24f && b.cy < 0.13f && run {
                    val norm = normalize(b.text)
                    isOverviewTitle(norm) || isStationTitle(norm)
                }
            }
            val titleNorm = topLeftTitle?.let { normalize(it.text) }.orEmpty()
            val stationCardCount = stations.count { hasAnyText(boxes, it) }
            val hasOverviewAnchor = hasAnyText(
                boxes,
                "升级制造",
                "升级级制造",
                "进入特勤处",
                "进入特动处",
                "指挥中心",
                "训练中心",
                "靶场",
            )
            val isOverview = (topLeftTitle != null && isOverviewTitle(titleNorm) && stationCardCount >= 2) ||
                (stationCardCount >= 3 && hasOverviewAnchor)
            if (isOverview) {
                val backY = (topLeftTitle?.cy ?: 0.052f).coerceIn(0.03f, 0.09f)
                return ScreenDetection(
                    AccountScreen.UNKNOWN,
                    mapOf(KEY_BACK_TO_LOBBY to NormPoint(0.026f, backY)),
                    "特勤处总览",
                )
            }
            val isStationList = topLeftTitle != null &&
                isStationTitle(titleNorm) &&
                hasAnyText(boxes, "价格", "品质") &&
                hasAnyText(boxes, "全部类型", "全部型", "全部类", "已解锁", "己解锁", "生产")
            if (isStationList) {
                val backY = topLeftTitle!!.cy.coerceIn(0.03f, 0.09f)
                return ScreenDetection(
                    AccountScreen.UNKNOWN,
                    mapOf(KEY_BACK_TO_LOBBY to NormPoint(0.026f, backY)),
                    "制造列表",
                )
            }
        }

        // 只核对烽火地带这一栏，其他模式的文案随版本变化。
        val enter = boxes.firstOrNull {
            it.cx < 0.35f && it.cy > 0.72f && normalize(it.text).contains("前往游玩")
        }
        if (enter != null && confirmBox == null && cancelBox == null &&
            boxes.any { it.cx < 0.35f && normalize(it.text).contains("烽火地带") }) {
            return ScreenDetection(AccountScreen.UNKNOWN,
                mapOf(KEY_ENTER_HAZARD to NormPoint(enter.cx, enter.cy)), "模式选择页")
        }
        return ScreenDetection(AccountScreen.UNKNOWN, detail = "未匹配切号界面")
    }

    /**
     * 基于协议文字行动态推算左侧勾选复选框的归一化区域。
     *
     * 原理：复选框紧贴在「我已详细阅读并同意...」文字左侧，边长略大于文字行高（约 1.35 倍行高）。
     * 这样无论分辨率、横屏比例如何变化，都能精准框住复选框中心。
     */
    fun computeAgreementCheckboxRect(boxes: List<OcrBox>): NormRect? {
        val line = boxes.firstOrNull {
            val t = normalize(it.text)
            (t.contains("已详细阅读") || t.contains("我已阅读") || t.contains("腾讯游戏许可") ||
                t.contains("服务协议") || t.contains("隐私保护指引")) && it.cy >= 0.70f
        } ?: return null

        val h = line.height.coerceIn(0.016f, 0.055f)
        // 横屏下宽高比约 2.2:1，归一化宽约为高的 0.45 倍；复选框本身是正方形，边长约 h * 1.45
        val boxH = (h * 1.45f).coerceIn(0.024f, 0.065f)
        val boxW = (boxH * 0.48f).coerceIn(0.012f, 0.036f)
        val gap = boxW * 0.40f
        // 真机 ML Kit 经常把左侧复选框边框/勾吞进协议行最左端（识别为「<我已...」「く我已...」「|我已...」）。
        // 若首字符非汉字，说明 line.left 已贴在复选框左沿；否则复选框在 line.left 左侧。
        val firstCh = line.text.trimStart().firstOrNull()
        val boxSwallowedIntoLine = firstCh != null && firstCh !in '\u4e00'..'\u9fff'
        val left: Float
        val right: Float
        if (boxSwallowedIntoLine) {
            left = line.left.coerceIn(0.01f, 0.94f)
            right = (left + boxW).coerceIn(left + 0.008f, 0.98f)
        } else {
            right = (line.left - gap).coerceIn(0.02f, 0.95f)
            left = (right - boxW).coerceIn(0.01f, right - 0.008f)
        }
        val top = (line.cy - boxH * 0.5f).coerceIn(0.01f, 0.96f)
        val bottom = (line.cy + boxH * 0.5f).coerceIn(top + 0.01f, 0.99f)
        return NormRect(left, top, right, bottom)
    }

    /** 根据复选框内亮白像素占比判断是否已经勾选 */
    fun isCheckboxCheckedByBrightness(whitePixelRatio: Float): Boolean =
        whitePixelRatio >= CHECKBOX_WHITE_RATIO_THRESHOLD

    /**
     * 动态锚点计算 QQ 账号列表的局部放大裁剪区。
     *
     * 兼容两类设备形态：
     * - 新机型居中悬浮小窗：title 与「添加账号」间距约 0.16~0.24 屏宽，裁剪框自动收窄贴合小窗；
     * - 老机型全屏/黑边铺开：title 与「添加账号」间距变大，裁剪框自动随窗口宽度伸缩。
     */
    fun computeAccountListCropRect(boxes: List<OcrBox>): NormRect? {
        val title = boxes.firstOrNull {
            val t = normalize(it.text)
            t.contains("选择要登录的账号") || t.contains("选择要登录") || t.contains("登录的账号")
        } ?: return null

        val addBtn = boxes.firstOrNull {
            val t = normalize(it.text)
            t.contains("添加账号") && abs(it.cy - title.cy) <= 0.08f
        }

        val anchorLeft = title.left
        val anchorRight = if (addBtn != null && addBtn.right > title.right) {
            addBtn.right
        } else {
            // 兜底：若「添加账号」偶发漏认，按标题宽度的 2.5 倍估算列表右边界
            (title.left + title.width * 2.5f).coerceAtMost(0.96f)
        }
        val spanW = (anchorRight - anchorLeft).coerceIn(0.14f, 0.92f)
        val padX = spanW * 0.04f

        val left = (anchorLeft - padX).coerceIn(0f, 0.90f)
        val right = (anchorRight + padX).coerceIn(left + 0.12f, 1f)
        val top = (max(title.bottom, addBtn?.bottom ?: title.bottom) + 0.005f).coerceIn(0.05f, 0.85f)
        // 账号列表高度通常约占窗口宽度的 1.5~2.2 倍（横屏归一化下 y 单位比 x 短一半，乘以 1.9 左右覆盖 4~6 条账号）
        val estHeight = (spanW * 1.9f).coerceIn(0.28f, 0.55f)
        val bottom = (top + estHeight).coerceIn(top + 0.15f, 0.95f)
        return NormRect(left, top, right, bottom)
    }

    /**
     * 从局部 3x 放大 OCR 的原始文本框中解析全部 QQ 账号条目（昵称 + 纯数字 QQ 号 + 安全点击点）。
     *
     * @param boxes 已映射回整屏归一化坐标（0f..1f）的 OCR 文本框列表
     * @param listBounds 动态裁剪框（用于计算安全点击边界，彻底避开最右侧的「×」删除按钮）
     */
    fun parseQqAccountEntries(
        boxes: List<OcrBox>,
        listBounds: NormRect,
    ): List<QqAccountEntry> {
        if (boxes.isEmpty()) return emptyList()

        val sorted = boxes.sortedBy { it.cy }
        val qqCandidates = mutableListOf<Pair<String, OcrBox>>()
        val nickCandidates = mutableListOf<OcrBox>()

        for (b in sorted) {
            val norm = normalize(b.text)
            if (norm.isEmpty()) continue
            // 过滤标题与噪声符号（如右侧的 x / × / +）
            if (norm.contains("选择要登录") || norm.contains("添加账号") || norm == "x" || norm == "×") {
                continue
            }
            val extractedQq = extractQqDigits(b.text)
            if (extractedQq != null) {
                qqCandidates += extractedQq to b
            } else {
                // 排除靠最右侧的孤立删除符号噪声
                val relX = if (listBounds.width > 0f) (b.cx - listBounds.left) / listBounds.width else 0.5f
                if (relX < 0.82f) {
                    nickCandidates += b
                }
            }
        }

        if (qqCandidates.isEmpty()) return emptyList()

        // 估算相邻两条账号的垂直间距，用来把上方紧邻的昵称行归属给对应 QQ 号
        val avgRowGap = if (qqCandidates.size >= 2) {
            qqCandidates.zipWithNext { a, b -> (b.second.cy - a.second.cy).coerceAtLeast(0.03f) }
                .average().toFloat()
        } else {
            0.09f
        }
        val maxNickDeltaY = (avgRowGap * 0.65f).coerceIn(0.025f, 0.08f)

        val safeMaxX = listBounds.left + listBounds.width * 0.62f
        val safeMinX = listBounds.left + listBounds.width * 0.22f

        val seenQq = hashSetOf<String>()
        val result = mutableListOf<QqAccountEntry>()
        for ((qq, qqBox) in qqCandidates) {
            if (!seenQq.add(qq)) continue

            // 找位于该 QQ 号正上方最近的一行作为昵称
            val nickBox = nickCandidates
                .filter { nb ->
                    val dy = qqBox.cy - nb.cy
                    dy > 0.002f && dy <= maxNickDeltaY
                }
                .minByOrNull { qqBox.cy - it.cy }

            val tapX = qqBox.cx.coerceIn(safeMinX, safeMaxX)
            val tapY = if (nickBox != null) {
                ((nickBox.cy + qqBox.cy) * 0.5f).coerceIn(0.02f, 0.96f)
            } else {
                qqBox.cy.coerceIn(0.02f, 0.96f)
            }

            result += QqAccountEntry(
                qqNumber = qq,
                nickname = nickBox?.text?.trim().orEmpty(),
                tapPoint = NormPoint(tapX, tapY),
                qqBox = qqBox,
            )
        }
        return result
    }

    /**
     * 在扫描到的 QQ 账号列表中查找目标 QQ 号。
     * 1. 优先精确匹配完整 QQ 号；
     * 2. 若 OCR 偶发漏认首尾 1 位，允许按「后 6 位」兜底，但必须列表内**唯一命中**才返回，绝不登错号。
     */
    fun findTargetQqAccount(
        entries: List<QqAccountEntry>,
        targetQq: String,
    ): QqAccountEntry? {
        val cleanTarget = targetQq.filter { it.isDigit() }
        if (cleanTarget.length < 5) return null

        entries.firstOrNull { it.qqNumber == cleanTarget }?.let { return it }

        if (cleanTarget.length >= 6) {
            val suffix = cleanTarget.takeLast(6)
            val suffixMatches = entries.filter { it.qqNumber.endsWith(suffix) }
            if (suffixMatches.size == 1) return suffixMatches.first()
        }
        return null
    }

    /** 游戏大厅/设置页左下角 CN UID 专属放大裁剪区（0f..1f） */
    fun computeCnUidCropRect(): NormRect = NormRect(
        left = 0.06f,
        top = 0.94f,
        right = 0.46f,
        bottom = 1.0f,
    )

    /**
     * 从左下角局部放大 OCR 文本中提取稳定的账号 CN UID（自动剥离 `_时间戳` 后缀）。
     * 例：`CN UID:123456789012345678901_202612161442` → `123456789012345678901`。
     */
    fun parseCnUid(lines: List<String>): String? {
        val candidates = mutableSetOf<String>()
        for (line in lines) {
            val text = line.trim().replace('＿', '_').replace('．', '.')
            for (match in stampedUid.findAll(text)) candidates.add(match.groupValues[1])
            labelledUid.matchEntire(text)?.let { candidates.add(it.groupValues[1]) }
        }
        return candidates.singleOrNull()
    }

    enum class SettingsDecision { RETURN_TO_LOBBY, SWITCH, STOP }

    fun settingsDecision(expected: String, observed: String, picked: Boolean): SettingsDecision = when {
        !isCompleteUid(observed) -> SettingsDecision.STOP
        expected == observed || (expected.isBlank() && picked) -> SettingsDecision.RETURN_TO_LOBBY
        picked -> SettingsDecision.STOP
        else -> SettingsDecision.SWITCH
    }

    private val LOGIN_TRANSIENT_HINTS = listOf(
        "登录超时", "登陆超时", "授权超时", "连接超时", "网络超时", "请求超时",
        "操作频繁", "操作过于频繁", "请求频繁", "点击过于频繁",
        "请稍后再试", "请稍候再试", "请稍后重试", "请稍候重试",
        "登录失败", "登陆失败", "授权失败",
        "正在登录", "正在登陆", "登录中", "登陆中", "授权中",
    )

    /**
     * 判断登录页是否出现一闪而过的「登录超时 / 操作频繁 / 正在登录」等瞬态提示条。
     * 命中时应暂停点击「QQ登录」并冷静冷却，避免连续猛点触发更严的防刷/超时死循环。
     */
    fun isLoginTransientNotice(lines: List<String>): Boolean {
        if (lines.isEmpty()) return false
        return lines.any { raw ->
            val norm = normalize(raw)
            norm.isNotEmpty() && LOGIN_TRANSIENT_HINTS.any { hint -> norm.contains(hint) }
        }
    }

    /**
     * 点击「QQ登录」后的智能阶梯退避时长（毫秒）：
     * - 刚看到超时/频繁提示：统一冷静等待 5 秒；
     * - 否则按点击次数逐步拉长（第 1 次 4s → 第 2 次 6s → 第 3 次及以后 8s），
     *   等待期间仍持续轮询画面，一旦 QQ 授权窗弹出立即放行，不拖慢正常流程。
     */
    fun loginQqRetryCooldownMs(attemptAfterTap: Int, transientNoticeSeen: Boolean): Long {
        if (transientNoticeSeen) return 5_000L
        return when {
            attemptAfterTap <= 1 -> 4_000L
            attemptAfterTap == 2 -> 6_000L
            else -> 8_000L
        }
    }

    /** 是否属于手机 QQ 授权流程三类界面之一（绝不包含普通 QQ 聊天界面） */
    fun isQqAuthScreen(screen: AccountScreen): Boolean = when (screen) {
        AccountScreen.QQ_AUTH_CONFIRM,
        AccountScreen.QQ_ACCOUNT_PICKER,
        AccountScreen.QQ_SECONDARY_AUTH -> true
        else -> false
    }

    /**
     * 虚拟副屏模式下，判断是否需要探测主屏进行「跨屏 QQ 授权接力」（专治 HyperOS 等把 QQ 授权页强行弹回主屏的 ROM）：
     * - 仅在虚拟副屏模式、主屏未锁屏、且主屏前台正是手机 QQ 时才允许探测；
     * - 且仅在刚刚点过副屏「QQ登录」的 15 秒窗口内，或已经进入接力态时触发，绝不打扰日常用 QQ 聊天。
     */
    fun shouldProbeMainScreenForQqRelay(
        isMainDisplayMode: Boolean,
        relayActive: Boolean,
        elapsedSinceQqTapMs: Long,
        mainForegroundPkg: String,
        keyguardLocked: Boolean,
    ): Boolean {
        if (isMainDisplayMode || keyguardLocked) return false
        if (mainForegroundPkg != "com.tencent.mobileqq") return false
        return relayActive || elapsedSinceQqTapMs in 0L..15_000L
    }

    /** 同一帧不重复投票。离开大厅或切换账号时丢弃之前的证据。 */
    class UidSamples {
        private var lastFrame: Long? = null
        private var previous: String? = null
        var attempts = 0
            private set

        fun accept(frame: Long, value: String?): String? {
            if (frame == lastFrame) return null
            lastFrame = frame
            attempts++
            val current = value?.takeIf { isCompleteUid(it) }
            val confirmed = current?.takeIf { it == previous }
            previous = current
            return confirmed
        }
    }

    /**
     * 从 OCR 文本行中提取 QQ 号（5~12 位数字），对常见数字形近字符做保守纠偏。
     * 只接受「整行主体就是数字」的行，避免把含数字的昵称（如 `玩家12345`）误判为 QQ 号。
     */
    internal fun extractQqDigits(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        // 如果包含汉字，直接不是 QQ 号行
        if (trimmed.any { it in '\u4e00'..'\u9fff' }) return null

        val mapped = buildString(trimmed.length) {
            for (ch in trimmed) {
                when (ch) {
                    in '0'..'9' -> append(ch)
                    'O', 'o' -> append('0')
                    'l', 'I' -> append('1')
                    ' ', '-', '\t' -> Unit
                    else -> return null
                }
            }
        }
        return if (QQ_DIGITS_RE.matches(mapped)) mapped else null
    }

    private fun findFirst(boxes: List<OcrBox>, pred: (String) -> Boolean): OcrBox? =
        boxes.firstOrNull { pred(normalize(it.text)) }

    private fun hasAnyText(boxes: List<OcrBox>, vararg keywords: String): Boolean =
        boxes.any { b ->
            val n = normalize(b.text)
            keywords.any { kw -> n.contains(kw) }
        }

    /**
     * 找授权弹窗里独立的「同意」按钮（必须精确等于「同意」，绝不误匹配协议长句里的「我已详细阅读并同意...」）。
     */
    private fun findBestAgreeButton(boxes: List<OcrBox>): OcrBox? =
        boxes.firstOrNull { normalize(it.text) == "同意" }
}
