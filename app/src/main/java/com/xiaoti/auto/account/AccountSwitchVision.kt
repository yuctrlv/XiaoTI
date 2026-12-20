package com.xiaoti.auto.account

import android.graphics.Bitmap
import android.graphics.Color
import com.xiaoti.auto.automation.EventPopup
import com.xiaoti.auto.automation.locateIn
import com.xiaoti.auto.account.AccountSwitchPolicy.AccountScreen
import com.xiaoti.auto.account.AccountSwitchPolicy.NormRect
import com.xiaoti.auto.account.AccountSwitchPolicy.OcrBox
import com.xiaoti.auto.account.AccountSwitchPolicy.QqAccountEntry
import com.xiaoti.auto.account.AccountSwitchPolicy.ScreenDetection
import com.xiaoti.auto.ocr.OcrEngine

/**
 * 账号切换视觉适配层（薄 Android 壳）：
 * 负责 Bitmap 裁剪、3 倍放大局部 OCR、协议复选框亮白像素检测，
 * 全部规则判定与坐标计算委托给零依赖的 [AccountSwitchPolicy]。
 */
object AccountSwitchVision {

    private const val ZOOM_SCALE = 3

    /** 单帧完整检测报告（同时服务于「自动多号轮换」与「一键扫描录制 QQ / CN UID」） */
    data class FrameReport(
        val detection: ScreenDetection,
        val agreementChecked: Boolean? = null,
        val qqAccounts: List<QqAccountEntry> = emptyList(),
        val cnUid: String? = null,
        val loading: Boolean = false,
        val blocked: Boolean = false,
        val eventCandidate: Boolean = false,
        val loginTransientNotice: Boolean = false,
    )

    /**
     * 将 [OcrEngine.Result] 转换为整屏归一化 [OcrBox] 列表。
     * 合并 `lines` 与 `rawLines`（保留单字昵称与纯数字 QQ 号），按文本+位置去重。
     */
    fun toOcrBoxes(
        result: OcrEngine.Result,
        bitmapWidth: Int,
        bitmapHeight: Int,
        offsetX: Int = 0,
        offsetY: Int = 0,
        fullWidth: Int = bitmapWidth,
        fullHeight: Int = bitmapHeight,
        scaleDivisor: Float = 1f,
    ): List<OcrBox> {
        val fw = fullWidth.toFloat().coerceAtLeast(1f)
        val fh = fullHeight.toFloat().coerceAtLeast(1f)
        val div = scaleDivisor.coerceAtLeast(0.1f)
        val source = if (result.rawLines.isNotEmpty()) result.rawLines else result.lines
        return source.mapNotNull { ln ->
            val t = ln.text.trim()
            if (t.isEmpty()) return@mapNotNull null
            val l = ((offsetX + ln.rect.left / div) / fw).coerceIn(0f, 1f)
            val top = ((offsetY + ln.rect.top / div) / fh).coerceIn(0f, 1f)
            val r = ((offsetX + ln.rect.right / div) / fw).coerceIn(l, 1f)
            val b = ((offsetY + ln.rect.bottom / div) / fh).coerceIn(top, 1f)
            OcrBox(text = t, left = l, top = top, right = r, bottom = b)
        }
    }

    /**
     * 综合识别一帧画面：
     * 1. 全屏 OCR 判定当前界面；
     * 2. 若在登录页：检测协议复选框是否已勾选（已勾选直接跳过，不重复点取消）；
     * 3. 若在 QQ 账号列表页：动态锚点 3x 放大 OCR 扫出全部「昵称 + QQ号 + 安全点击点」；
     * 4. 若在游戏大厅或设置页（可选）：左下角 3x 放大 OCR 提取稳定 `CN UID`。
     */
    suspend fun inspectFrame(
        bitmap: Bitmap,
        readCnUidIfLoggedIn: Boolean = false,
        events: EventPopup? = null,
    ): FrameReport {
        val fullOcr = OcrEngine.recognize(bitmap)
        val fullBoxes = toOcrBoxes(fullOcr, bitmap.width, bitmap.height)
        val detection = AccountSwitchPolicy.classifyScreen(fullBoxes)
        if (com.xiaoti.auto.automation.RunnerPolicy.accountBlocked(fullOcr.fullText)) {
            return FrameReport(detection, blocked = true)
        }

        if (events != null) {
            val candidate = if (detection.screen == AccountScreen.UNKNOWN &&
                detection.targets.isEmpty() && events.eligible("rule_ocr_enter_blacksite", fullOcr.fullText)
            ) events.locateIn(bitmap) else null
            if (events.confirm(candidate, fullOcr.fullText) && candidate != null) {
                val point = AccountSwitchPolicy.NormPoint(
                    candidate.x.toFloat() / bitmap.width, candidate.y.toFloat() / bitmap.height)
                return FrameReport(detection.copy(targets = mapOf(AccountSwitchPolicy.KEY_CLOSE_EVENT to point)))
            }
            // 首帧已匹配活动文字和关闭图标，进入独立核对步骤；不提供点击坐标。
            if (candidate != null) return FrameReport(detection, eventCandidate = true)
        }
        return when (detection.screen) {
            AccountScreen.LOGIN_PAGE -> {
                val cbRect = AccountSwitchPolicy.computeAgreementCheckboxRect(fullBoxes)
                val checked = cbRect?.let { isAgreementChecked(bitmap, it) }
                val transientNotice = AccountSwitchPolicy.isLoginTransientNotice(fullBoxes.map { it.text })
                FrameReport(
                    detection = detection,
                    agreementChecked = checked,
                    loginTransientNotice = transientNotice,
                )
            }

            AccountScreen.QQ_ACCOUNT_PICKER -> {
                val accounts = recognizeAccountList(bitmap, fullBoxes)
                FrameReport(detection = detection, qqAccounts = accounts)
            }

            AccountScreen.GAME_LOBBY, AccountScreen.GAME_SETTINGS -> {
                val uid = if (readCnUidIfLoggedIn) {
                    val crop = AccountSwitchPolicy.computeCnUidCropRect()
                    val raw = fullBoxes.filter { it.cy >= crop.top && it.cx <= crop.right }
                    val full = AccountSwitchPolicy.parseCnUid(raw.map { it.text })
                    val zoom = recognizeCnUid(bitmap)
                    listOfNotNull(full, zoom).distinct().singleOrNull()
                } else null
                FrameReport(detection = detection, cnUid = uid)
            }

            else -> FrameReport(
                detection = detection,
                loading = detection.screen == AccountScreen.UNKNOWN &&
                    com.xiaoti.auto.automation.RunnerPolicy.isGameLoadingText(fullOcr.fullText),
            )
        }
    }

    /**
     * 检测协议复选框内部亮白像素占比，判断是否已勾选。
     * 内缩 18% 避开复选框四周细边框，只采样框内区域（白勾 ✓ 亮度高且低饱和度）。
     */
    fun isAgreementChecked(bitmap: Bitmap, checkboxRect: NormRect): Boolean {
        val ratio = measureCheckboxWhiteRatio(bitmap, checkboxRect)
        return AccountSwitchPolicy.isCheckboxCheckedByBrightness(ratio)
    }

    /** 计算协议复选框内部高亮白像素占比（0f..1f） */
    fun measureCheckboxWhiteRatio(bitmap: Bitmap, checkboxRect: NormRect): Float {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0f

        val padX = checkboxRect.width * 0.18f
        val padY = checkboxRect.height * 0.18f
        val x0 = ((checkboxRect.left + padX) * w).toInt().coerceIn(0, w - 1)
        val y0 = ((checkboxRect.top + padY) * h).toInt().coerceIn(0, h - 1)
        val x1 = ((checkboxRect.right - padX) * w).toInt().coerceIn(x0 + 1, w)
        val y1 = ((checkboxRect.bottom - padY) * h).toInt().coerceIn(y0 + 1, h)

        var total = 0
        var white = 0
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val luma = (r * 299 + g * 587 + b * 114) / 1000
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                if (luma >= 185 && chroma <= 45) {
                    white++
                }
                total++
            }
        }
        return if (total > 0) white.toFloat() / total else 0f
    }

    /**
     * 动态锚点裁剪 + 3x 放大 OCR，提取 QQ 账号列表中的所有账号。
     * 既可用于多号自动切号，也可直接用于设置页「一键扫描/录制 QQ 账号列表」。
     */
    suspend fun recognizeAccountList(
        bitmap: Bitmap,
        fullBoxes: List<OcrBox>,
    ): List<QqAccountEntry> {
        val cropRect = AccountSwitchPolicy.computeAccountListCropRect(fullBoxes) ?: return emptyList()
        val cropBoxes = recognizeCroppedScaled(bitmap, cropRect, ZOOM_SCALE)
        return AccountSwitchPolicy.parseQqAccountEntries(cropBoxes, cropRect)
    }

    /**
     * 裁剪游戏左下角区域并 3x 放大 OCR，提取稳定 `CN UID`（自动剥离时间戳）。
     */
    suspend fun recognizeCnUid(bitmap: Bitmap): String? {
        val cropRect = AccountSwitchPolicy.computeCnUidCropRect()
        val cropBoxes = recognizeCroppedScaled(bitmap, cropRect, ZOOM_SCALE)
        val lines = cropBoxes.map { it.text }
        AccountSwitchPolicy.parseCnUid(lines)?.let { return it }
        // 限定左下角文本带，减少底栏按钮、延迟图标和背景的干扰。
        val strip = NormRect(0.085f, 0.968f, 0.36f, 1f)
        val detail = recognizeCroppedScaled(bitmap, strip, 4).map { it.text }
        return AccountSwitchPolicy.parseCnUid(detail)
    }

    private suspend fun recognizeCroppedScaled(
        bitmap: Bitmap,
        cropRect: NormRect,
        scale: Int,
    ): List<OcrBox> {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return emptyList()

        val cL = (cropRect.left * w).toInt().coerceIn(0, w - 1)
        val cT = (cropRect.top * h).toInt().coerceIn(0, h - 1)
        val cR = (cropRect.right * w).toInt().coerceIn(cL + 1, w)
        val cB = (cropRect.bottom * h).toInt().coerceIn(cT + 1, h)
        val cw = cR - cL
        val ch = cB - cT

        val crop = Bitmap.createBitmap(bitmap, cL, cT, cw, ch)
        var scaled: Bitmap? = null
        return try {
            val target = if (scale > 1) {
                Bitmap.createScaledBitmap(crop, cw * scale, ch * scale, true).also { scaled = it }
            } else {
                crop
            }
            val sub = OcrEngine.recognize(target)
            toOcrBoxes(
                result = sub,
                bitmapWidth = target.width,
                bitmapHeight = target.height,
                offsetX = cL,
                offsetY = cT,
                fullWidth = w,
                fullHeight = h,
                scaleDivisor = scale.toFloat(),
            )
        } finally {
            if (scaled != null && !scaled!!.isRecycled) scaled!!.recycle()
            if (!crop.isRecycled) crop.recycle()
        }
    }
}
