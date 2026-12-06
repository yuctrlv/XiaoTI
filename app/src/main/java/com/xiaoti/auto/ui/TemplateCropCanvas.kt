package com.xiaoti.auto.ui

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import top.yukonga.miuix.kmp.basic.Text
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 框选结果：用归一化 0..1 矩形表达，切屏/缩放后仍精确对应原图像素 */
data class NormalizedCropRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)

    fun toPixelRect(imgW: Int, imgH: Int): Rect {
        val l = (left * imgW).roundToInt().coerceIn(0, (imgW - 1).coerceAtLeast(0))
        val t = (top * imgH).roundToInt().coerceIn(0, (imgH - 1).coerceAtLeast(0))
        val r = (right * imgW).roundToInt().coerceIn((l + 1).coerceAtMost(imgW), imgW)
        val b = (bottom * imgH).roundToInt().coerceIn((t + 1).coerceAtMost(imgH), imgH)
        return Rect(l, t, r, b)
    }

    fun cropBitmap(src: Bitmap): Bitmap? {
        val r = toPixelRect(src.width, src.height)
        val w = r.width()
        val h = r.height()
        if (w < 8 || h < 8) return null
        return runCatching { Bitmap.createBitmap(src, r.left, r.top, w, h) }.getOrNull()
    }

    /** 基于按钮位置向外扩一圈安全边距，生成 ROI 搜索区（提速 5 倍 + 杜绝别处误点） */
    fun expandToSearchRoi(pad: Float = 0.14f): NormalizedCropRect = NormalizedCropRect(
        left = (left - pad).coerceIn(0f, 1f),
        top = (top - pad).coerceIn(0f, 1f),
        right = (right + pad).coerceIn(0f, 1f),
        bottom = (bottom + pad).coerceIn(0f, 1f),
    )
}

/** 一站式两段框选结果：阶段 1 页面特征（可选） + 阶段 2 目标按钮（含原屏位置） */
data class TwoStageCropResult(
    val sceneBitmap: Bitmap?,
    val sceneFullScreen: Boolean,
    val buttonBitmap: Bitmap?,
    val buttonRect: NormalizedCropRect?,
)

private enum class CropDragMode {
    NONE, NEW_BOX, MOVE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
}

/**
 * PC 风格「拖拽框选截按钮」交互画布（类似 Snipaste / QQ 截图）：
 * - 在空白处按下拖动：直接画新选区；
 * - 拖选区四个角上的 L 型白柄：精细微调四边；
 * - 拖选区内部：平移整个选区；
 * - 外部柔和压暗遮罩，内部保持原图 100% 清晰，方便对齐按钮边缘。
 */
@Composable
fun TemplateCropCanvas(
    bitmap: Bitmap,
    selection: NormalizedCropRect?,
    onSelectionChange: (NormalizedCropRect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val handleHitPx = with(density) { 28.dp.toPx() }
    val cornerLenPx = with(density) { 16.dp.toPx() }
    val cornerStrokePx = with(density) { 3.5.dp.toPx() }
    val borderStrokePx = with(density) { 1.6.dp.toPx() }

    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    var isDragging by remember { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF14110F)),
    ) {
        val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val imgRatio = bitmap.width.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)
        val boxRatio = boxW / boxH

        val drawW: Float
        val drawH: Float
        if (imgRatio > boxRatio) {
            drawW = boxW
            drawH = boxW / imgRatio
        } else {
            drawH = boxH
            drawW = boxH * imgRatio
        }
        val imgLeft = (boxW - drawW) / 2f
        val imgTop = (boxH - drawH) / 2f

        fun toNormX(px: Float): Float = ((px - imgLeft) / drawW).coerceIn(0f, 1f)
        fun toNormY(py: Float): Float = ((py - imgTop) / drawH).coerceIn(0f, 1f)
        fun toViewRect(r: NormalizedCropRect): ComposeRect = ComposeRect(
            left = imgLeft + r.left * drawW,
            top = imgTop + r.top * drawH,
            right = imgLeft + r.right * drawW,
            bottom = imgTop + r.bottom * drawH,
        )

        var dragMode by remember { mutableStateOf(CropDragMode.NONE) }
        var anchorNorm by remember { mutableStateOf(Offset.Zero) }
        var startRect by remember { mutableStateOf<NormalizedCropRect?>(null) }
        // 关键修复：绝对不能把 selection 放进 pointerInput 的 key 里，否则 onDragStart 一改 selection
        // 就会立刻取消重启 detectDragGestures，导致拖动中途断掉！用 rememberUpdatedState 读最新值。
        val latestSelection by rememberUpdatedState(selection)
        val latestOnChange by rememberUpdatedState(onSelectionChange)

        Image(
            bitmap = imageBitmap,
            contentDescription = "待框选截图",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(bitmap, drawW, drawH) {
                    detectDragGestures(
                        onDragStart = { pos ->
                            isDragging = true
                            val cur = latestSelection
                            if (cur != null) {
                                val vr = toViewRect(cur)
                                val dTL = hypot(pos.x - vr.left, pos.y - vr.top)
                                val dTR = hypot(pos.x - vr.right, pos.y - vr.top)
                                val dBL = hypot(pos.x - vr.left, pos.y - vr.bottom)
                                val dBR = hypot(pos.x - vr.right, pos.y - vr.bottom)
                                val minCorner = minOf(dTL, dTR, dBL, dBR)
                                dragMode = when {
                                    minCorner <= handleHitPx && minCorner == dTL -> CropDragMode.TOP_LEFT
                                    minCorner <= handleHitPx && minCorner == dTR -> CropDragMode.TOP_RIGHT
                                    minCorner <= handleHitPx && minCorner == dBL -> CropDragMode.BOTTOM_LEFT
                                    minCorner <= handleHitPx && minCorner == dBR -> CropDragMode.BOTTOM_RIGHT
                                    vr.contains(pos) -> CropDragMode.MOVE
                                    else -> CropDragMode.NEW_BOX
                                }
                                startRect = cur
                            } else {
                                dragMode = CropDragMode.NEW_BOX
                                startRect = null
                            }
                            anchorNorm = Offset(toNormX(pos.x), toNormY(pos.y))
                            if (dragMode == CropDragMode.NEW_BOX) {
                                latestOnChange(
                                    NormalizedCropRect(anchorNorm.x, anchorNorm.y, anchorNorm.x, anchorNorm.y),
                                )
                            }
                        },
                        onDragEnd = {
                            isDragging = false
                            dragMode = CropDragMode.NONE
                        },
                        onDragCancel = {
                            isDragging = false
                            dragMode = CropDragMode.NONE
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val nx = toNormX(change.position.x)
                            val ny = toNormY(change.position.y)
                            val minSpan = 0.015f
                            val orig = startRect
                            val updated = when (dragMode) {
                                CropDragMode.NEW_BOX -> NormalizedCropRect(
                                    left = min(anchorNorm.x, nx),
                                    top = min(anchorNorm.y, ny),
                                    right = max(anchorNorm.x, nx),
                                    bottom = max(anchorNorm.y, ny),
                                )
                                CropDragMode.MOVE -> if (orig != null) {
                                    val dx = nx - anchorNorm.x
                                    val dy = ny - anchorNorm.y
                                    val w = orig.width
                                    val h = orig.height
                                    val nl = (orig.left + dx).coerceIn(0f, (1f - w).coerceAtLeast(0f))
                                    val nt = (orig.top + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
                                    NormalizedCropRect(nl, nt, nl + w, nt + h)
                                } else null
                                CropDragMode.TOP_LEFT -> if (orig != null) {
                                    orig.copy(
                                        left = nx.coerceIn(0f, (orig.right - minSpan).coerceAtLeast(0f)),
                                        top = ny.coerceIn(0f, (orig.bottom - minSpan).coerceAtLeast(0f)),
                                    )
                                } else null
                                CropDragMode.TOP_RIGHT -> if (orig != null) {
                                    orig.copy(
                                        right = nx.coerceIn((orig.left + minSpan).coerceAtMost(1f), 1f),
                                        top = ny.coerceIn(0f, (orig.bottom - minSpan).coerceAtLeast(0f)),
                                    )
                                } else null
                                CropDragMode.BOTTOM_LEFT -> if (orig != null) {
                                    orig.copy(
                                        left = nx.coerceIn(0f, (orig.right - minSpan).coerceAtLeast(0f)),
                                        bottom = ny.coerceIn((orig.top + minSpan).coerceAtMost(1f), 1f),
                                    )
                                } else null
                                CropDragMode.BOTTOM_RIGHT -> if (orig != null) {
                                    orig.copy(
                                        right = nx.coerceIn((orig.left + minSpan).coerceAtMost(1f), 1f),
                                        bottom = ny.coerceIn((orig.top + minSpan).coerceAtMost(1f), 1f),
                                    )
                                } else null
                                CropDragMode.NONE -> latestSelection
                            }
                            if (updated != null) {
                                latestOnChange(updated)
                            }
                        },
                    )
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val scrim = Color.Black.copy(alpha = 0.56f)
                val sel = selection
                if (sel == null || sel.width < 0.005f || sel.height < 0.005f) {
                    drawRect(scrim)
                    return@Canvas
                }
                val r = toViewRect(sel)
                // 四块遮罩围出高亮透窗，零离屏开销
                if (r.top > 0f) {
                    drawRect(scrim, topLeft = Offset.Zero, size = Size(size.width, r.top))
                }
                if (r.bottom < size.height) {
                    drawRect(scrim, topLeft = Offset(0f, r.bottom), size = Size(size.width, size.height - r.bottom))
                }
                if (r.left > 0f) {
                    drawRect(scrim, topLeft = Offset(0f, r.top), size = Size(r.left, r.height))
                }
                if (r.right < size.width) {
                    drawRect(scrim, topLeft = Offset(r.right, r.top), size = Size(size.width - r.right, r.height))
                }

                // 拖动时显示三分辅助细线，方便按钮居中对齐
                if (isDragging && r.width > 40f && r.height > 40f) {
                    val guide = Color.White.copy(alpha = 0.28f)
                    val x1 = r.left + r.width / 3f
                    val x2 = r.left + r.width * 2f / 3f
                    val y1 = r.top + r.height / 3f
                    val y2 = r.top + r.height * 2f / 3f
                    drawLine(guide, Offset(x1, r.top), Offset(x1, r.bottom), strokeWidth = 1f)
                    drawLine(guide, Offset(x2, r.top), Offset(x2, r.bottom), strokeWidth = 1f)
                    drawLine(guide, Offset(r.left, y1), Offset(r.right, y1), strokeWidth = 1f)
                    drawLine(guide, Offset(r.left, y2), Offset(r.right, y2), strokeWidth = 1f)
                }

                // 薄荷绿高亮边框
                drawRect(
                    color = Color(0xFF34D399),
                    topLeft = Offset(r.left, r.top),
                    size = Size(r.width, r.height),
                    style = Stroke(width = borderStrokePx),
                )

                // 四角 L 型白色手柄（Snipaste 风格）
                val cl = min(cornerLenPx, min(r.width, r.height) / 2.2f).coerceAtLeast(6f)
                val hc = Color.White
                // 左上
                drawLine(hc, Offset(r.left, r.top), Offset(r.left + cl, r.top), cornerStrokePx, StrokeCap.Round)
                drawLine(hc, Offset(r.left, r.top), Offset(r.left, r.top + cl), cornerStrokePx, StrokeCap.Round)
                // 右上
                drawLine(hc, Offset(r.right - cl, r.top), Offset(r.right, r.top), cornerStrokePx, StrokeCap.Round)
                drawLine(hc, Offset(r.right, r.top), Offset(r.right, r.top + cl), cornerStrokePx, StrokeCap.Round)
                // 左下
                drawLine(hc, Offset(r.left, r.bottom - cl), Offset(r.left, r.bottom), cornerStrokePx, StrokeCap.Round)
                drawLine(hc, Offset(r.left, r.bottom), Offset(r.left + cl, r.bottom), cornerStrokePx, StrokeCap.Round)
                // 右下
                drawLine(hc, Offset(r.right - cl, r.bottom), Offset(r.right, r.bottom), cornerStrokePx, StrokeCap.Round)
                drawLine(hc, Offset(r.right, r.bottom - cl), Offset(r.right, r.bottom), cornerStrokePx, StrokeCap.Round)
            }
        }
    }
}

/**
 * App 内通用全屏框选裁剪弹窗（原生 Dialog + LspCard，绝不用 Miuix SuperDialog）：
 * 供「步骤编辑器」和「识图实验室」直接从整屏截图或副屏画面中框出目标按钮当 OpenCV 模板。
 */
@Composable
fun TemplateCropDialog(
    source: Bitmap,
    title: String = "拖拽框选目标按钮",
    confirmLabel: String = "使用这个模板",
    onDismiss: () -> Unit,
    onConfirmWithRect: ((Bitmap, NormalizedCropRect) -> Unit)? = null,
    onConfirm: (Bitmap) -> Unit = {},
) {
    val c = LspTheme.colors
    var selection by remember { mutableStateOf<NormalizedCropRect?>(null) }
    val pxRect = remember(selection, source) { selection?.toPixelRect(source.width, source.height) }
    val valid = pxRect != null && pxRect.width() >= 16 && pxRect.height() >= 16
    val thumb = remember(pxRect, source) {
        if (valid) selection?.cropBitmap(source) else null
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(modifier = Modifier.fillMaxSize().background(Color(0xFF14110F))) {
            TemplateCropCanvas(
                bitmap = source,
                selection = selection,
                onSelectionChange = { selection = it },
                modifier = Modifier.fillMaxSize(),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LspBadge(
                    text = if (pxRect != null && pxRect.width() >= 4 && pxRect.height() >= 4) {
                        "${pxRect.width()}×${pxRect.height()} px"
                    } else {
                        title
                    },
                    bg = if (valid) c.primary else c.surface,
                    fg = if (valid) c.onPrimary else c.onSurface,
                )
                Box(modifier = Modifier.weight(1f))
                if (selection != null) {
                    LspBadge(text = "重选", bg = c.warningContainer, fg = c.onWarningContainer, onClick = { selection = null })
                }
                LspBadge(text = "取消", bg = c.surface, fg = c.onSurface, onClick = onDismiss)
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                LspCard(contentPadding = PaddingValues(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF141618))
                                .border(1.2.dp, if (valid) c.primary else c.divider, RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (thumb != null) {
                                Image(
                                    bitmap = thumb.asImageBitmap(),
                                    contentDescription = "按钮预览",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize().padding(3.dp),
                                )
                            } else {
                                Text("预览", fontSize = 10.sp, color = Color(0xFF9CA3AF))
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (valid) "选区已就绪（拖四角可微调）" else "在画面上拖出一个框",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = c.onSurface,
                            )
                            Text(
                                "框紧按钮本体最准，OpenCV 识别率更高",
                                fontSize = 10.sp,
                                color = c.onSurfaceVariant,
                            )
                        }
                        LspButton(
                            text = confirmLabel,
                            enabled = valid,
                            kind = LspButtonKind.PRIMARY,
                            height = 40.dp,
                            fontSize = 12,
                            modifier = Modifier.fillMaxWidth(0.38f),
                            onClick = {
                                val sel = selection ?: return@LspButton
                                val cropped = sel.cropBitmap(source) ?: return@LspButton
                                if (onConfirmWithRect != null) onConfirmWithRect(cropped, sel)
                                else onConfirm(cropped)
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 一站式「两段框选」全屏弹窗：
 * 传一次整屏截图，依次在同屏完成：
 * - 第 1 步（可选）：框选「页面特征锚点」（如大厅标题/角标），或一键「用整屏做宽松初筛」，或「跳过」；
 * - 第 2 步：框选「要点击的目标按钮」，自动记住按钮位置以开启 ROI 区域锁（提速 5 倍 + 杜绝跨页/别处误点）。
 */
@Composable
fun TwoStageCropDialog(
    source: Bitmap,
    onDismiss: () -> Unit,
    onComplete: (TwoStageCropResult) -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        TwoStageCropScreenContent(
            source = source,
            sourceLabel = "",
            onDismiss = onDismiss,
            onComplete = onComplete,
        )
    }
}

/**
 * 一站式两段框选全屏内容组件：供步骤编辑器 Dialog 与悬浮窗 CaptureCropActivity 共同复用。
 */
@Composable
fun TwoStageCropScreenContent(
    source: Bitmap,
    sourceLabel: String = "",
    onDismiss: () -> Unit,
    onComplete: (TwoStageCropResult) -> Unit,
) {
    val c = LspTheme.colors
    var step by remember { mutableStateOf(1) } // 1 = 页面特征(可选), 2 = 目标按钮
    var selection by remember { mutableStateOf<NormalizedCropRect?>(null) }
    var sceneBmp by remember { mutableStateOf<Bitmap?>(null) }
    var sceneFull by remember { mutableStateOf(false) }

    val pxRect = remember(selection, source) { selection?.toPixelRect(source.width, source.height) }
    val valid = pxRect != null && pxRect.width() >= 16 && pxRect.height() >= 16
    val thumb = remember(pxRect, source) { if (valid) selection?.cropBitmap(source) else null }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF14110F))) {
            TemplateCropCanvas(
                bitmap = source,
                selection = selection,
                onSelectionChange = { selection = it },
                modifier = Modifier.fillMaxSize(),
            )

            // 顶部步骤条
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (sourceLabel.isNotBlank()) {
                    LspBadge(
                        text = sourceLabel,
                        bg = c.surface,
                        fg = c.onSurface,
                    )
                }
                LspBadge(
                    text = if (step == 1) "① 框页面特征（可选）" else "② 框目标按钮",
                    bg = c.primary,
                    fg = c.onPrimary,
                )
                if (pxRect != null && pxRect.width() >= 4 && pxRect.height() >= 4) {
                    LspBadge(
                        text = "${pxRect.width()}×${pxRect.height()}",
                        bg = if (valid) c.primaryContainer else c.errorContainer,
                        fg = if (valid) c.onPrimaryContainer else c.onErrorContainer,
                    )
                }
                Box(modifier = Modifier.weight(1f))
                if (step == 2) {
                    LspBadge("上一步", bg = c.surface, fg = c.onSurface, onClick = { step = 1; selection = null })
                }
                LspBadge("取消", bg = c.surface, fg = c.onSurface, onClick = onDismiss)
            }

            // 底部控制卡
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            ) {
                LspCard(contentPadding = PaddingValues(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF141618))
                                .border(1.2.dp, if (valid) c.primary else c.divider, RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (thumb != null) {
                                Image(
                                    bitmap = thumb.asImageBitmap(),
                                    contentDescription = "框选预览",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize().padding(3.dp),
                                )
                            } else {
                                Text(if (step == 1) "页面" else "按钮", fontSize = 10.sp, color = Color(0xFF9CA3AF))
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (step == 1) {
                                    "第 1 步：框出本页固定标志（或直接用整屏初筛）"
                                } else {
                                    "第 2 步：框紧要点击的按钮（自动记录位置防误点）"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = c.onSurface,
                            )
                            Text(
                                text = if (step == 1) {
                                    "例：大厅左上角标题/弹窗抬头；3D 背景会动的页面框固定图标最稳"
                                } else {
                                    if (sceneBmp != null) {
                                        if (sceneFull) "已选「整屏宽松初筛」，现在框要点的按钮即可"
                                        else "已选「页面特征锚点」，现在框要点的按钮即可"
                                    } else {
                                        "已跳过页面判定，将直接全图/区域查找此按钮"
                                    }
                                },
                                fontSize = 10.sp,
                                color = c.onSurfaceVariant,
                            )
                        }
                    }

                    if (step == 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            LspButton(
                                text = "跳过此步",
                                kind = LspButtonKind.OUTLINED,
                                height = 38.dp,
                                fontSize = 12,
                                modifier = Modifier.weight(0.85f),
                                onClick = {
                                    sceneBmp = null
                                    sceneFull = false
                                    selection = null
                                    step = 2
                                },
                            )
                            LspButton(
                                text = "用整屏初筛",
                                kind = LspButtonKind.TONAL,
                                height = 38.dp,
                                fontSize = 12,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    sceneBmp = source.copy(Bitmap.Config.ARGB_8888, false)
                                    sceneFull = true
                                    selection = null
                                    step = 2
                                },
                            )
                            LspButton(
                                text = "框选特征→",
                                kind = LspButtonKind.PRIMARY,
                                enabled = valid,
                                height = 38.dp,
                                fontSize = 12,
                                modifier = Modifier.weight(1.1f),
                                onClick = {
                                    val cropped = selection?.cropBitmap(source) ?: return@LspButton
                                    sceneBmp = cropped
                                    sceneFull = false
                                    selection = null
                                    step = 2
                                },
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (sceneBmp != null) {
                                LspButton(
                                    text = "仅认页面（不选按钮）",
                                    kind = LspButtonKind.OUTLINED,
                                    height = 40.dp,
                                    fontSize = 12,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onComplete(
                                            TwoStageCropResult(
                                                sceneBitmap = sceneBmp,
                                                sceneFullScreen = sceneFull,
                                                buttonBitmap = null,
                                                buttonRect = null,
                                            ),
                                        )
                                    },
                                )
                            }
                            LspButton(
                                text = "完成并填入步骤",
                                kind = LspButtonKind.PRIMARY,
                                enabled = valid,
                                height = 40.dp,
                                fontSize = 13,
                                modifier = Modifier.weight(1.2f),
                                onClick = {
                                    val sel = selection ?: return@LspButton
                                    val cropped = sel.cropBitmap(source) ?: return@LspButton
                                    onComplete(
                                        TwoStageCropResult(
                                            sceneBitmap = sceneBmp,
                                            sceneFullScreen = sceneFull,
                                            buttonBitmap = cropped,
                                            buttonRect = sel,
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
}
