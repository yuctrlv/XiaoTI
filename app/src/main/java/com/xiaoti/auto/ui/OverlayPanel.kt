package com.xiaoti.auto.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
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
import com.xiaoti.auto.R
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.TeachRecorder
import com.xiaoti.auto.rules.RunTargetStore
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.virtual.VirtualScreenClient
import com.xiaoti.auto.vision.CaptureBridge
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
 *   配合底部「返回 / 暂停 / 继续」实现随时人工接管（处理登录/验证码/异常弹窗）。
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
        val autoOpen = AppSettings.load(appCtx).autoOpenPreview
        if (showing) {
            if (startExpanded) {
                expandedState.value = true
                if (autoOpen) previewOpenState.value = true
                mainHandler.post {
                    val m = wm ?: return@post
                    val l = params ?: return@post
                    repositionForMode(appCtx, m, l, expanded = true, landscape = VirtualScreenClient.state.value.isLandscapeNow)
                }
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
        val initialY = if (savedY >= 0) {
            savedY.coerceIn(dp(appCtx, 48), (dm.heightPixels - dp(appCtx, 120)).coerceAtLeast(100))
        } else {
            (dm.heightPixels * 0.22f).toInt()
        }
        val initialX = if (dockRight) (dm.widthPixels - ballPx - marginPx).coerceAtLeast(0) else marginPx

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
        expandedState.value = startExpanded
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
                if (!expandedState.value) {
                    snapToEdge(appCtx, manager, layout)
                }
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
                            LspThemeProvider(style = cfg.uiStyle, themeMode = cfg.themeMode) {
                                OverlayContent(
                                    appCtx = appCtx,
                                    autoOpenPreview = cfg.autoOpenPreview,
                                    onToggleExpand = { expand, land ->
                                        expandedState.value = expand
                                        if (expand && cfg.autoOpenPreview) {
                                            previewOpenState.value = true
                                        }
                                        lastTouchAt.value = System.currentTimeMillis()
                                        mainHandler.post {
                                            repositionForMode(appCtx, manager, layout, expand, land)
                                        }
                                    },
                                    onLayoutWidthChanged = { land ->
                                        if (expandedState.value) {
                                            mainHandler.post {
                                                repositionForMode(appCtx, manager, layout, expanded = true, landscape = land)
                                            }
                                        }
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

        return runCatching {
            hostOwners.start()
            manager.addView(frame, layout)
            rootFrame = frame
            owners = hostOwners
            wm = manager
            params = layout
            showing = true
            if (startExpanded) {
                mainHandler.post {
                    repositionForMode(appCtx, manager, layout, expanded = true, landscape = VirtualScreenClient.state.value.isLandscapeNow)
                }
            }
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
        val targetX = if (dockRight) (sw - w - margin).coerceAtLeast(0) else margin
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

    private fun repositionForMode(
        context: Context,
        manager: WindowManager,
        layout: WindowManager.LayoutParams,
        expanded: Boolean,
        landscape: Boolean,
    ) {
        val frame = rootFrame ?: return
        val sw = context.resources.displayMetrics.widthPixels
        val margin = dp(context, 8)
        if (expanded) {
            val cardW = dp(context, if (landscape) 348 else 268)
            layout.x = if (dockRight) {
                (sw - cardW - margin).coerceAtLeast(margin)
            } else {
                margin
            }
            runCatching { manager.updateViewLayout(frame, layout) }
        } else {
            val ballW = dp(context, 62)
            layout.x = if (dockRight) (sw - ballW - dp(context, 6)).coerceAtLeast(0) else dp(context, 6)
            runCatching { manager.updateViewLayout(frame, layout) }
        }
    }

    @Composable
    private fun OverlayContent(
        appCtx: Context,
        autoOpenPreview: Boolean,
        onToggleExpand: (Boolean, Boolean) -> Unit,
        onLayoutWidthChanged: (Boolean) -> Unit,
        onHide: () -> Unit,
    ) {
        val expanded by expandedState.collectAsState()
        val previewOpen by previewOpenState.collectAsState()
        val touchStamp by lastTouchAt.collectAsState()
        val auto by AutomationRunner.state.collectAsState()
        val teach by TeachRecorder.state.collectAsState()
        val screen by VirtualScreenClient.state.collectAsState()
        val liveFrame by VirtualScreenClient.livePreviewFrame.collectAsState()
        val scope = rememberCoroutineScope()
        val c = LspTheme.colors

        val panelBg = c.surface.copy(alpha = 0.96f)
        val panelBorder = if (c.outline != Color.Transparent) c.outline else c.divider
        val ready = screen.connected && screen.displayId >= 0
        val isLandscape = (liveFrame != null && liveFrame!!.width > liveFrame!!.height) || screen.isLandscapeNow

        var idleDimmed by remember { mutableStateOf(false) }
        var cropBusy by remember { mutableStateOf(false) }
        var tapFeedback by remember { mutableStateOf<Offset?>(null) }

        // 展开且看副屏时自动通知底层开启 ~18 FPS 实时帧泵，收起自动降频零耗电
        DisposableEffect(expanded, previewOpen, ready) {
            val active = expanded && previewOpen && ready
            if (active) VirtualScreenClient.setPreviewActive(true)
            onDispose {
                if (active) VirtualScreenClient.setPreviewActive(false)
            }
        }

        // 遇到需要人工处理（登录/验证码/卡住）时自动展开小窗和副屏预览，方便用户直接手动操作！
        LaunchedEffect(auto.needsUser) {
            if (auto.needsUser && ready) {
                if (!expanded) onToggleExpand(true, isLandscape)
                previewOpenState.value = true
            }
        }

        // 横竖屏切换时自动调整小窗横坐标防止超出屏幕边缘
        LaunchedEffect(isLandscape, expanded) {
            if (expanded) onLayoutWidthChanged(isLandscape)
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

        val orbRes = if (auto.running) R.drawable.link_stock_mint else R.drawable.link_stock_gold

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
                        detectTapGestures(onTap = { onToggleExpand(true, isLandscape) })
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(orbRes),
                    contentDescription = "小替悬浮球",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(34.dp),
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
            val cardWidth = if (previewOpen && ready && isLandscape) 332.dp else 252.dp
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
                        Image(
                            painter = painterResource(orbRes),
                            contentDescription = "小替",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(26.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text("小替", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                                Text("拖顶栏移动", fontSize = 9.sp, color = c.onSurfaceVariant.copy(alpha = 0.7f))
                            }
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
                                    text = when {
                                        auto.needsUser -> "需人工处理 · 可直接点画面"
                                        auto.paused -> "已暂停 · 手动接管中"
                                        auto.running && (auto.loopForever || auto.round > 1) -> "循环第${auto.round}轮 · ${auto.tapCount}次"
                                        auto.running -> "运行中 · ${auto.tapCount}次"
                                        auto.finished -> "本轮已完成 · 点下方再跑"
                                        ready -> "副屏 #${screen.displayId} · ${if (isLandscape) "横屏" else "竖屏"}"
                                        else -> "待命中"
                                    },
                                    fontSize = 10.sp,
                                    color = if (auto.needsUser) c.error else c.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                        OverlayCircleBtn("—", bg = c.surfaceVariant, fg = c.onSurfaceVariant) { onToggleExpand(false, isLandscape) }
                        OverlayCircleBtn("✕", bg = c.surfaceVariant, fg = c.onSurfaceVariant) { onHide() }
                    }

                    // ── 视觉录制示教状态栏（边点下方画面边自动生成识别规则！） ──
                    if (teach.mode == TeachRecorder.Mode.RECORDING) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.errorContainer)
                                .padding(horizontal = 9.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = "🔴 示教录制中 · 已录 ${teach.steps.size} 步" +
                                    if (teach.processingCount > 0) "（处理中…）" else " · 直接点下方画面操作",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = c.onErrorContainer,
                                maxLines = 1,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OverlayTileBtn(
                                    text = "完成并生成步骤(${teach.steps.size})",
                                    bg = c.primary,
                                    fg = c.onPrimary,
                                    enabled = teach.steps.isNotEmpty() && teach.processingCount == 0,
                                    modifier = Modifier.weight(1.4f),
                                    onClick = {
                                        onToggleExpand(false, isLandscape)
                                        TeachRecorder.finishToReview(appCtx)
                                    },
                                )
                                OverlayTileBtn(
                                    text = "取消录制",
                                    bg = c.surface,
                                    fg = c.onSurface,
                                    modifier = Modifier.weight(0.8f),
                                    onClick = { TeachRecorder.cancel() },
                                )
                            }
                        }
                    }

                    // ── 高帧率扶正交互式副屏画面（支持直接点按 + 滑动人工接管！） ──
                    AnimatedVisibility(
                        visible = previewOpen && ready,
                        enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                        exit = shrinkVertically(tween(180)) + fadeOut(tween(140)),
                    ) {
                        val bmp = liveFrame
                        val boxHeight = if (isLandscape) 186.dp else 264.dp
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
                                                    if (TeachRecorder.state.value.mode == TeachRecorder.Mode.RECORDING) {
                                                        TeachRecorder.recordTapAndForward(appCtx, startRatio.first, startRatio.second)
                                                    } else {
                                                        scope.launch(Dispatchers.IO) {
                                                            VirtualScreenClient.tap(startRatio.first, startRatio.second)
                                                        }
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

                    // ── 人工确认 / 暂停提醒条（说明为什么暂停，并直接提供「继续自动 / 跳过此步」！） ──
                    if (auto.running && (auto.needsUser || auto.paused)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (auto.needsUser) c.errorContainer else c.warningContainer)
                                .padding(horizontal = 9.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = auto.detail.ifBlank { "等待人工确认，操作完点「继续自动」" },
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                                color = if (auto.needsUser) c.onErrorContainer else c.onWarningContainer,
                                maxLines = 2,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OverlayTileBtn(
                                    text = "继续自动",
                                    bg = c.primary,
                                    fg = c.onPrimary,
                                    modifier = Modifier.weight(1.35f),
                                    onClick = { AutomationRunner.resume() },
                                )
                                OverlayTileBtn(
                                    text = "跳过此步",
                                    bg = c.surface,
                                    fg = c.onSurface,
                                    modifier = Modifier.weight(1f),
                                    onClick = { AutomationRunner.skipCurrentStep() },
                                )
                            }
                        }
                    }

                    // ── 跑完 / 待命直接启动行（无需回主界面重启！） ──
                    if (ready && !auto.running) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OverlayTileBtn(
                                text = if (auto.finished) "再跑一轮" else "开始自动",
                                bg = c.primary,
                                fg = c.onPrimary,
                                modifier = Modifier.weight(1.15f),
                                onClick = { AutomationRunner.restart(appCtx, loopForever = false) },
                            )
                            OverlayTileBtn(
                                text = "循环运行",
                                bg = c.primaryContainer,
                                fg = c.onPrimaryContainer,
                                modifier = Modifier.weight(1f),
                                onClick = { AutomationRunner.restart(appCtx, loopForever = true) },
                            )
                        }
                    }

                    // ── 人工接管微操作条（返回键 / 暂停继续 / 循环开关 / 看副屏） ──
                    if (ready) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OverlayTileBtn(
                                text = "返回键",
                                bg = c.surfaceVariant,
                                fg = c.onSurface,
                                modifier = Modifier.weight(0.9f),
                                onClick = {
                                    scope.launch(Dispatchers.IO) { VirtualScreenClient.back() }
                                },
                            )
                            if (auto.running && !auto.needsUser && !auto.paused) {
                                OverlayTileBtn(
                                    text = if (auto.loopForever) "循环:开" else "循环:关",
                                    bg = if (auto.loopForever) c.primaryContainer else c.surfaceVariant,
                                    fg = if (auto.loopForever) c.onPrimaryContainer else c.onSurface,
                                    modifier = Modifier.weight(0.95f),
                                    onClick = { AutomationRunner.setLoopForever(!auto.loopForever) },
                                )
                                OverlayTileBtn(
                                    text = "暂停",
                                    bg = c.warningContainer,
                                    fg = c.onWarningContainer,
                                    modifier = Modifier.weight(0.8f),
                                    onClick = { AutomationRunner.pause() },
                                )
                            } else {
                                OverlayTileBtn(
                                    text = if (previewOpen) "收画面" else "看副屏",
                                    bg = if (previewOpen) c.primaryContainer else c.surfaceVariant,
                                    fg = if (previewOpen) c.onPrimaryContainer else c.onSurface,
                                    modifier = Modifier.weight(1f),
                                    onClick = { previewOpenState.value = !previewOpen },
                                )
                            }
                            if (auto.running) {
                                OverlayTileBtn(
                                    text = "停止",
                                    bg = c.errorContainer,
                                    fg = c.onErrorContainer,
                                    modifier = Modifier.weight(0.8f),
                                    onClick = { AutomationRunner.stop() },
                                )
                            } else {
                                OverlayTileBtn(
                                    text = "回小替",
                                    bg = c.surfaceVariant,
                                    fg = c.onSurface,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onToggleExpand(false, isLandscape)
                                        runCatching {
                                            appCtx.startActivity(
                                                Intent(appCtx, MainActivity::class.java)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }

                    // ── 一站式建步骤 + 视觉录制示教快捷行 ──
                    if (teach.mode != TeachRecorder.Mode.RECORDING) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            LspButton(
                                text = if (cropBusy) "截屏中…" else if (ready) "一站式建步骤" else "一站式截主屏",
                                kind = LspButtonKind.PRIMARY,
                                enabled = !cropBusy,
                                height = 36.dp,
                                fontSize = 11,
                                modifier = Modifier.weight(1.2f),
                                onClick = {
                                    cropBusy = true
                                    val useMain = !ready
                                    if (useMain) setTemporarilyHidden(true)
                                    onToggleExpand(false, isLandscape)
                                    scope.launch {
                                        CaptureBridge.captureAndOpenCropper(appCtx, useMainScreen = useMain, twoStage = true)
                                        cropBusy = false
                                    }
                                },
                            )
                            if (ready) {
                                OverlayTileBtn(
                                    text = "录制示教",
                                    bg = c.warningContainer,
                                    fg = c.onWarningContainer,
                                    enabled = !cropBusy,
                                    modifier = Modifier.weight(0.9f).height(36.dp),
                                    onClick = {
                                        previewOpenState.value = true
                                        TeachRecorder.startRecording(RunTargetStore.load(appCtx))
                                    },
                                )
                                OverlayTileBtn(
                                    text = "截主屏",
                                    bg = c.surfaceVariant,
                                    fg = c.onSurface,
                                    enabled = !cropBusy,
                                    modifier = Modifier.weight(0.75f).height(36.dp),
                                    onClick = {
                                        cropBusy = true
                                        setTemporarilyHidden(true)
                                        onToggleExpand(false, isLandscape)
                                        scope.launch {
                                            CaptureBridge.captureAndOpenCropper(appCtx, useMainScreen = true, twoStage = true)
                                            cropBusy = false
                                        }
                                    },
                                )
                            } else if (!autoOpenPreview) {
                                OverlayTileBtn(
                                    text = "回小替",
                                    bg = c.surfaceVariant,
                                    fg = c.onSurface,
                                    modifier = Modifier.weight(0.85f).height(36.dp),
                                    onClick = {
                                        onToggleExpand(false, isLandscape)
                                        runCatching {
                                            appCtx.startActivity(
                                                Intent(appCtx, MainActivity::class.java)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                                            )
                                        }
                                    },
                                )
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
                .size(26.dp)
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
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) {
        Box(
            modifier = modifier
                .height(33.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(bg, RoundedCornerShape(10.dp))
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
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
