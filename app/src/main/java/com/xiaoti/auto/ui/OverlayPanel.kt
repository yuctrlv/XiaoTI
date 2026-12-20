package com.xiaoti.auto.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.xiaoti.auto.MainActivity
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 极简悬浮球与高帧率可交互副屏小窗：
 * - 直连 [VirtualScreenClient.livePreviewFrame]（~18 FPS，横屏自动扶正宽卡，零 JPEG/IPC 延迟）；
 * - 展开默认自动打开副屏画面（可配置，默认开）；
 * - 拖动区与画面交互区严格分离：仅拖顶部标题栏移动浮窗，画面区域 100% 透传「点击 + 滑动」给副屏，
 *   配合底部「暂停 / 继续自动」实现随时人工接管（处理登录/验证码/异常弹窗）。
 */
object OverlayPanel {

    private const val TAG = "XiaoTi-Overlay"

    private var rootFrame: DraggableOverlayFrame? = null
    private var owners: OverlayOwners? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var snapAnimator: ValueAnimator? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val expandedState = MutableStateFlow(false)
    private val previewOpenState = MutableStateFlow(true)
    private val lastTouchAt = MutableStateFlow(System.currentTimeMillis())
    private val themeTick = MutableStateFlow(0)

    private var dockRight = true
    private var savedY = -1

    @Volatile
    private var showing = false

    fun isShowing(): Boolean = showing

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun refreshTheme() {
        themeTick.value = themeTick.value + 1
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        mainHandler.post {
            rootFrame?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context, startExpanded: Boolean = false): Boolean {
        val appCtx = context.applicationContext
        val cfg = AppSettings.load(appCtx)
        val isMainMode = VirtualScreenClient.state.value.isMainDisplay || cfg.isMainDisplayMode
        val autoOpen = cfg.autoOpenPreview && !isMainMode
        val effectiveStartExpanded = startExpanded && !isMainMode
        if (showing) {
            if (isMainMode) {
                expandedState.value = false
            } else if (effectiveStartExpanded) {
                expandedState.value = true
                if (autoOpen) previewOpenState.value = true
            }
            setTemporarilyHidden(false)
            return true
        }
        if (!canShow(context)) {
            Log.w(TAG, "没有悬浮窗权限，先不加")
            return false
        }
        val manager = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = appCtx.resources.displayMetrics
        val marginPx = dp(appCtx, 6)
        val ballPx = dp(appCtx, 62)
        val initialY = if (isMainMode) {
            dp(appCtx, 6)
        } else if (savedY >= 0) {
            savedY.coerceIn(dp(appCtx, 48), (dm.heightPixels - dp(appCtx, 120)).coerceAtLeast(100))
        } else {
            (dm.heightPixels * 0.22f).toInt()
        }
        val initialX = if (isMainMode) {
            ((dm.widthPixels - ballPx) / 2).coerceAtLeast(marginPx)
        } else if (dockRight) {
            (dm.widthPixels - ballPx - marginPx).coerceAtLeast(0)
        } else {
            marginPx
        }

        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val hostOwners = OverlayOwners()
        expandedState.value = effectiveStartExpanded
        previewOpenState.value = autoOpen
        lastTouchAt.value = System.currentTimeMillis()

        val dragHeaderLimitPx = dp(appCtx, 60)

        val frame = DraggableOverlayFrame(
            context = appCtx,
            canInterceptAt = { localY ->
                // 收起态整个圆球都能拖；展开态只有顶部 60dp 标题栏可拖，下方预览画面 100% 留给副屏点/滑！
                !expandedState.value || localY <= dragHeaderLimitPx
            },
            onDragDelta = { dx, dy ->
                snapAnimator?.cancel()
                val sw = appCtx.resources.displayMetrics.widthPixels
                val sh = appCtx.resources.displayMetrics.heightPixels
                val vw = (rootFrame?.width ?: ballPx).coerceAtLeast(ballPx)
                val vh = (rootFrame?.height ?: ballPx).coerceAtLeast(ballPx)
                layout.x = (layout.x + dx).coerceIn(0, (sw - vw).coerceAtLeast(0))
                layout.y = (layout.y + dy).coerceIn(dp(appCtx, 24), (sh - vh - dp(appCtx, 24)).coerceAtLeast(dp(appCtx, 24)))
                savedY = layout.y
                lastTouchAt.value = System.currentTimeMillis()
                runCatching { manager.updateViewLayout(rootFrame, layout) }
            },
            onDragEnd = {
                lastTouchAt.value = System.currentTimeMillis()
                snapToEdge(appCtx, manager, layout)
            },
            onAnyTouch = {
                lastTouchAt.value = System.currentTimeMillis()
            },
        ).apply {
            setViewTreeLifecycleOwner(hostOwners)
            setViewTreeSavedStateRegistryOwner(hostOwners)
            setViewTreeViewModelStoreOwner(hostOwners)
            addView(
                ComposeView(appCtx).apply {
                    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                    setContent {
                        val tick by themeTick.collectAsState()
                        val cfg = remember(tick) { AppSettings.load(appCtx) }
                        val mode = when (cfg.themeMode) {
                            AppSettings.ThemeMode.SYSTEM -> ColorSchemeMode.System
                            AppSettings.ThemeMode.LIGHT -> ColorSchemeMode.Light
                            AppSettings.ThemeMode.DARK -> ColorSchemeMode.Dark
                        }
                        val controller = remember(mode) { ThemeController(mode) }
                        MiuixTheme(controller = controller) {
                            LspThemeProvider(style = cfg.uiStyle, themeMode = cfg.themeMode, accentColor = cfg.accentColor) {
                                OverlayContent(
                                    appCtx = appCtx,
                                    onToggleExpand = { expand ->
                                        snapAnimator?.cancel()
                                        expandedState.value = expand
                                        if (expand && cfg.autoOpenPreview) previewOpenState.value = true
                                        lastTouchAt.value = System.currentTimeMillis()
                                    },
                                    onHide = { hide() },
                                )
                            }
                        }
                    }
                },
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        // 展开、收起预览和旋转时使用实际测量宽度，避免右侧停在旧位置。
        var lastScreenWidth = dm.widthPixels
        frame.addOnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val width = right - left
            val height = bottom - top
            val screenWidth = appCtx.resources.displayMetrics.widthPixels
            val reposition = width != oldRight - oldLeft || screenWidth != lastScreenWidth
            lastScreenWidth = screenWidth
            if (reposition || height != oldBottom - oldTop) {
                view.post {
                    if (rootFrame !== view || view.width != width || view.height != height) return@post
                    val metrics = appCtx.resources.displayMetrics
                    val yInset = dp(appCtx, 24)
                    val y = layout.y.coerceIn(yInset, (metrics.heightPixels - height - yInset).coerceAtLeast(yInset))
                    val x = if (reposition) {
                        snapAnimator?.cancel()
                        OverlayControls.edge(metrics.widthPixels, width, dockRight, dp(appCtx, 6))
                    } else layout.x
                    if (layout.x != x || layout.y != y) {
                        layout.x = x
                        layout.y = y
                        runCatching { manager.updateViewLayout(view, layout) }
                    }
                }
            }
        }

        return runCatching {
            hostOwners.start()
            manager.addView(frame, layout)
            rootFrame = frame
            owners = hostOwners
            wm = manager
            params = layout
            showing = true
            Log.i(TAG, "✅ 高帧率交互悬浮窗已启动")
            true
        }.onFailure {
            Log.e(TAG, "悬浮窗创建失败", it)
            runCatching { hostOwners.stop() }
            showing = false
        }.getOrDefault(false)
    }

    fun hide() {
        mainHandler.post {
            snapAnimator?.cancel()
            snapAnimator = null
            val v = rootFrame
            val m = wm
            val o = owners
            rootFrame = null
            wm = null
            params = null
            owners = null
            showing = false
            expandedState.value = false
            if (v != null && m != null) {
                runCatching { m.removeView(v) }
            }
            if (o != null) {
                runCatching { o.stop() }
            }
            Log.i(TAG, "悬浮窗已关闭")
        }
    }

    private fun snapToEdge(context: Context, manager: WindowManager, layout: WindowManager.LayoutParams) {
        val frame = rootFrame ?: return
        val sw = context.resources.displayMetrics.widthPixels
        val margin = dp(context, 6)
        val w = frame.width.coerceAtLeast(dp(context, 56))
        val center = layout.x + w / 2
        dockRight = center >= sw / 2
        val targetX = OverlayControls.edge(sw, w, dockRight, margin)
        val startX = layout.x
        if (abs(targetX - startX) <= 2) return

        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = rootFrame ?: return@addUpdateListener
                layout.x = anim.animatedValue as Int
                runCatching { manager.updateViewLayout(f, layout) }
            }
            start()
        }
    }

    @Composable
    private fun OverlayContent(
        appCtx: Context,
        onToggleExpand: (Boolean) -> Unit,
        onHide: () -> Unit,
    ) {
        val expanded by expandedState.collectAsState()
        val previewOpen by previewOpenState.collectAsState()
        val touchStamp by lastTouchAt.collectAsState()
        val auto by AutomationRunner.state.collectAsState()
        val display = auto.executionDisplay()
        val screen by VirtualScreenClient.state.collectAsState()
        val liveFrame by VirtualScreenClient.livePreviewFrame.collectAsState()
        val scope = rememberCoroutineScope()
        val c = LspTheme.colors

        val panelBg = c.surface.copy(alpha = 0.96f)
        val panelBorder = if (c.outline != Color.Transparent) c.outline else c.divider
        val ready = screen.connected && screen.displayId >= 0
        val canPreview = ready && !screen.isMainDisplay
        val isLandscape = (liveFrame != null && liveFrame!!.width > liveFrame!!.height) || screen.isLandscapeNow

        var idleDimmed by remember { mutableStateOf(false) }
        var cropBusy by remember { mutableStateOf(false) }
        var tapFeedback by remember { mutableStateOf<Offset?>(null) }

        // 展开且看副屏时自动通知底层开启 ~18 FPS 实时帧泵，收起自动降频零耗电
        DisposableEffect(expanded, previewOpen, canPreview) {
            val active = expanded && previewOpen && canPreview
            if (active) VirtualScreenClient.setPreviewActive(true)
            onDispose {
                if (active) VirtualScreenClient.setPreviewActive(false)
            }
        }

        // 遇到需要人工处理（登录/验证码/卡住）时自动展开小窗和副屏预览，方便用户直接手动操作！
        LaunchedEffect(auto.needsUser, ready, canPreview) {
            if (auto.needsUser && ready) {
                if (!expanded) onToggleExpand(true)
                if (canPreview) previewOpenState.value = true
            }
        }

        // 主屏直跑模式下，任务运行/恢复时自动收起为无文字悬浮球，防止 OCR 误读悬浮窗自身提示文字或遮挡活动弹窗关闭按钮
        LaunchedEffect(auto.running, auto.paused, auto.needsUser, screen.isMainDisplay) {
            if (screen.isMainDisplay && auto.running && !auto.paused && !auto.needsUser && expanded) {
                onToggleExpand(false)
            }
        }

        LaunchedEffect(expanded, touchStamp) {
            idleDimmed = false
            if (!expanded) {
                delay(3000)
                idleDimmed = true
            }
        }

        val ballAlpha by animateFloatAsState(
            targetValue = if (!expanded && idleDimmed) 0.58f else 1f,
            animationSpec = tween(320),
            label = "overlayIdleAlpha",
        )

        if (!expanded) {
            val dotColor = when {
                auto.needsUser -> c.error
                auto.paused -> c.warning
                auto.running -> c.primary
                ready -> Color(0xFF0EA5E9)
                else -> c.warning
            }
            Box(
                modifier = Modifier
                    .padding(6.dp)
                    .size(50.dp)
                    .alpha(ballAlpha)
                    .shadow(8.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.25f))
                    .clip(CircleShape)
                    .background(panelBg, CircleShape)
                    .border(1.2.dp, if (auto.running) c.primary else panelBorder, CircleShape)
                    .pointerInput(isLandscape) {
                        detectTapGestures(onTap = { onToggleExpand(true) })
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (auto.running) Icons.Filled.PlayArrow else Icons.Filled.Star,
                    contentDescription = "小替悬浮球",
                    tint = if (auto.running) c.primary else Color(0xFFF59E0B),
                    modifier = Modifier.size(26.dp),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(3.dp)
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                        .border(1.5.dp, panelBg, CircleShape),
                )
            }
        } else {
            val config = LocalConfiguration.current
            val wide = previewOpen && canPreview && isLandscape
            val cardWidth = minOf(if (wide) 332.dp else 268.dp, (config.screenWidthDp - 28).coerceAtLeast(1).dp)
            val maxPreviewHeight = (config.screenHeightDp - 228).coerceAtLeast(60).dp
            val cardShape = RoundedCornerShape(18.dp)

            LaunchedEffect(tapFeedback) {
                if (tapFeedback != null) {
                    delay(260)
                    tapFeedback = null
                }
            }

            Box(modifier = Modifier.padding(8.dp)) {
                Column(
                    modifier = Modifier
                        .width(cardWidth)
                        .shadow(14.dp, cardShape, ambientColor = Color.Black.copy(alpha = 0.24f), spotColor = Color.Black.copy(alpha = 0.24f))
                        .clip(cardShape)
                        .background(panelBg, cardShape)
                        .border(0.8.dp, panelBorder, cardShape)
                        .padding(11.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // ── 顶部标题栏（拖动这里移动浮窗） ──
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (auto.running) Icons.Filled.PlayArrow else Icons.Filled.Star,
                            contentDescription = "小替",
                            tint = if (auto.running) c.primary else Color(0xFFF59E0B),
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                display?.title ?: "小替", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = c.onSurface, maxLines = 2,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                auto.needsUser -> c.error
                                                auto.paused -> c.warning
                                                auto.running -> c.primary
                                                ready -> Color(0xFF0EA5E9)
                                                else -> c.onSurfaceVariant
                                            },
                                        ),
                                )
                                Text(
                                    text = display?.summary ?: when {
                                        ready && screen.isMainDisplay -> "主屏直跑已就绪"
                                        ready -> "副屏已就绪"
                                        else -> "等待启动"
                                    },
                                    fontSize = 11.sp,
                                    color = if (auto.needsUser || auto.interrupted) c.error else c.onSurfaceVariant,
                                    maxLines = if (auto.needsUser || auto.paused || auto.interrupted) 4 else 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                            }
                        }
                        OverlayCircleBtn("—", bg = c.surfaceVariant, fg = c.onSurfaceVariant) { onToggleExpand(false) }
                        OverlayCircleBtn("✕", bg = c.surfaceVariant, fg = c.onSurfaceVariant) { onHide() }
                    }

                    // ── 高帧率扶正交互式副屏画面（仅虚拟副屏模式展示，主屏模式不挡画面） ──
                    AnimatedVisibility(
                        visible = previewOpen && canPreview,
                        enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                        exit = shrinkVertically(tween(180)) + fadeOut(tween(140)),
                    ) {
                        val bmp = liveFrame
                        val ratio = bmp?.let { it.height.toFloat() / it.width } ?: (9f / 16f)
                        val boxHeight = minOf(maxPreviewHeight, if (isLandscape) (cardWidth - 22.dp) * ratio.coerceIn(0.4f, 0.8f) else 264.dp)
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(boxHeight)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF0E1012))
                                .border(0.8.dp, panelBorder, RoundedCornerShape(12.dp)),
                        ) {
                            val boxW = constraints.maxWidth.toFloat()
                            val boxH = constraints.maxHeight.toFloat()
                            if (bmp != null && !bmp.isRecycled) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "副屏实时画面（可点可滑）",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(bmp.width, bmp.height, boxW, boxH) {
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false)
                                                val downPos = down.position
                                                val downAt = System.currentTimeMillis()
                                                var lastPos = downPos
                                                while (true) {
                                                    val ev = awaitPointerEvent()
                                                    val ch = ev.changes.firstOrNull() ?: break
                                                    lastPos = ch.position
                                                    ch.consume()
                                                    if (!ch.pressed) break
                                                }
                                                val dist = hypot(lastPos.x - downPos.x, lastPos.y - downPos.y)
                                                val dur = (System.currentTimeMillis() - downAt).coerceIn(120L, 1200L).toInt()
                                                val startRatio = fitOverlayRatio(bmp.width, bmp.height, boxW, boxH, downPos)
                                                    ?: return@awaitEachGesture
                                                if (dist < 16f) {
                                                    tapFeedback = downPos
                                                    scope.launch(Dispatchers.IO) {
                                                        VirtualScreenClient.tap(startRatio.first, startRatio.second)
                                                    }
                                                } else {
                                                    val endRatio = fitOverlayRatio(bmp.width, bmp.height, boxW, boxH, lastPos)
                                                        ?: startRatio
                                                    tapFeedback = lastPos
                                                    scope.launch(Dispatchers.IO) {
                                                        VirtualScreenClient.swipe(
                                                            startRatio.first, startRatio.second,
                                                            endRatio.first, endRatio.second,
                                                            dur,
                                                        )
                                                    }
                                                }
                                            }
                                        },
                                )
                                tapFeedback?.let { pos ->
                                    Canvas(modifier = Modifier.fillMaxSize()) {
                                        drawCircle(Color(0x5510B981), radius = 22f, center = pos)
                                        drawCircle(Color(0xFF10B981), radius = 22f, center = pos, style = Stroke(width = 3f))
                                    }
                                }
                            } else {
                                Text(
                                    "等待副屏画面…",
                                    fontSize = 11.sp,
                                    color = Color(0xFF9CA3AF),
                                    modifier = Modifier.align(Alignment.Center),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OverlayControls.actions(
                            canPreview, previewOpen, auto.running, auto.paused || auto.needsUser,
                            auto.taskId == AutomationRunner.SWITCH_ONLY,
                        ).forEach { action ->
                            val (bg, fg) = when (action) {
                                OverlayAction.STOP -> c.errorContainer to c.onErrorContainer
                                OverlayAction.RESUME -> c.primaryContainer to c.onPrimaryContainer
                                OverlayAction.PAUSE -> c.warningContainer to c.onWarningContainer
                                else -> c.surfaceVariant to c.onSurface
                            }
                            OverlayTileBtn(action.label, bg, fg, Modifier.weight(1f)) {
                                when (action) {
                                    OverlayAction.SHOW -> previewOpenState.value = true
                                    OverlayAction.HIDE -> previewOpenState.value = false
                                    OverlayAction.PAUSE -> AutomationRunner.pause()
                                    OverlayAction.RESUME -> AutomationRunner.resume()
                                    OverlayAction.STOP -> AutomationRunner.stop()
                                    OverlayAction.HOME -> {
                                        onToggleExpand(false)
                                        runCatching {
                                            appCtx.startActivity(
                                                Intent(appCtx, MainActivity::class.java)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun OverlayCircleBtn(label: String, bg: Color, fg: Color, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(bg, CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = fg)
        }
    }

    @Composable
    private fun OverlayTileBtn(
        text: String,
        bg: Color,
        fg: Color,
        modifier: Modifier = Modifier,
        onClick: () -> Unit,
    ) {
        Box(
            modifier = modifier
                .height(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(bg, RoundedCornerShape(10.dp))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
        }
    }

    private fun fitOverlayRatio(imgW: Int, imgH: Int, boxW: Float, boxH: Float, offset: Offset): Pair<Float, Float>? {
        val imgRatio = imgW.toFloat() / imgH.toFloat().coerceAtLeast(1f)
        val boxRatio = boxW / boxH.coerceAtLeast(1f)
        val drawW: Float
        val drawH: Float
        if (imgRatio > boxRatio) {
            drawW = boxW
            drawH = boxW / imgRatio
        } else {
            drawH = boxH
            drawW = boxH * imgRatio
        }
        val left = (boxW - drawW) / 2f
        val top = (boxH - drawH) / 2f
        if (offset.x < left || offset.x > left + drawW) return null
        if (offset.y < top || offset.y > top + drawH) return null
        return ((offset.x - left) / drawW).coerceIn(0f, 1f) to ((offset.y - top) / drawH).coerceIn(0f, 1f)
    }

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    private class DraggableOverlayFrame(
        context: Context,
        private val canInterceptAt: (localY: Float) -> Boolean,
        private val onDragDelta: (Int, Int) -> Unit,
        private val onDragEnd: () -> Unit,
        private val onAnyTouch: () -> Unit,
    ) : FrameLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downRawX = 0f
        private var downRawY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var allowDrag = false
        private var dragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            onAnyTouch()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    allowDrag = canInterceptAt(ev.y)
                    dragging = false
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!allowDrag) return false
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        lastRawX = ev.rawX
                        lastRawY = ev.rawY
                        return true
                    }
                    return dragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    allowDrag = false
                    return false
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            onAnyTouch()
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (!allowDrag) return false
                    val dx = (ev.rawX - lastRawX).toInt()
                    val dy = (ev.rawY - lastRawY).toInt()
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    if (dx != 0 || dy != 0) onDragDelta(dx, dy)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        allowDrag = false
                        onDragEnd()
                        return true
                    }
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    private class OverlayOwners : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val savedState = SavedStateRegistryController.create(this)
        private val store = ViewModelStore()

        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry
        override val viewModelStore: ViewModelStore get() = store

        fun start() {
            savedState.performRestore(null)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        fun stop() {
            if (registry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            }
            if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
            if (registry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            }
            store.clear()
        }
    }
}
