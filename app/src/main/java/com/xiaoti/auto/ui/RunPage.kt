package com.xiaoti.auto.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import com.xiaoti.auto.R
import com.xiaoti.auto.analyze.Analyzer
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.TeachRecorder
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.shizuku.ShizukuGate
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import com.xiaoti.auto.virtual.VirtualScreenClient
import com.xiaoti.auto.vision.CaptureBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/**
 * 首页（对标 LSPosed HomeFragment）：
 * 顶部 AppLogo + 招牌高亮状态横幅卡 + 纯平指标卡 + 目标应用 + 快捷工具，零假阴影零杂乱。
 */
@Composable
fun RunPage(
    modifier: Modifier = Modifier,
    shizuku: ShizukuGate.Status,
    screen: VirtualScreenClient.State,
    analysis: Analyzer.Snapshot,
    auto: AutomationRunner.State,
    profile: AppProfile?,
    settings: AppSettings.Snapshot,
    onSettingsChange: (AppSettings.Snapshot) -> Unit = {},
    onEditRules: () -> Unit,
    onOpenSettings: () -> Unit = {},
    showPreview: Boolean,
    onShowPreviewChange: (Boolean) -> Unit,
    apps: List<AppProfile> = emptyList(),
    onSelectApp: (String) -> Unit = {},
    onManageApp: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = LspTheme.colors
    val ready = screen.connected && screen.displayId >= 0
    val steps = profile?.enabledTasks?.flatMap { t -> t.rules.map { t to it } }?.filter { it.second.enabled } ?: emptyList()
    val switchLocked = auto.running

    val frame by VirtualScreenClient.livePreviewFrame.collectAsState()
    val canOverlay = rememberOverlayPermission()
    var busy by remember { mutableStateOf(false) }
    var cropBusy by remember { mutableStateOf(false) }
    var toolBusy by remember { mutableStateOf(false) }
    var dispCfg by remember { mutableStateOf(VirtualDisplayConfig.load(context)) }
    var sessionActive by remember { mutableStateOf(false) }
    var pendingEnableAlwaysOverlay by remember { mutableStateOf(false) }
    var conflictAppToRestart by remember { mutableStateOf<AppProfile?>(null) }

    LaunchedEffect(auto.running) {
        if (auto.running) sessionActive = true
    }

    // 从系统悬浮窗授权页返回且权限已允许时，自动完成「开启悬浮球」操作，无需再点第二次！
    LaunchedEffect(canOverlay, pendingEnableAlwaysOverlay) {
        if (canOverlay && pendingEnableAlwaysOverlay) {
            pendingEnableAlwaysOverlay = false
            onSettingsChange(settings.copy(panel = AppSettings.Panel.ALWAYS))
            OverlayPanel.show(context)
            Toast.makeText(context, "悬浮窗权限已生效，悬浮球已常驻", Toast.LENGTH_SHORT).show()
        }
    }

    // 首页内联预览打开时开启高帧率帧泵，收起自动关闭
    DisposableEffect(showPreview, ready) {
        if (showPreview && ready) VirtualScreenClient.setPreviewActive(true)
        onDispose {
            if (showPreview && ready) VirtualScreenClient.setPreviewActive(false)
        }
    }

    suspend fun launchAndStart(p: AppProfile, forceColdStart: Boolean) {
        busy = true
        try {
            if (!screen.connected) {
                if (!VirtualScreenClient.bind()) return
                delay(500)
            }
            if (forceColdStart && p.packageName.isNotBlank()) {
                withContext(Dispatchers.IO) { VirtualScreenClient.forceStopPackage(p.packageName) }
                delay(350)
            }
            if (!ready) {
                val cfg = VirtualDisplayConfig.load(context)
                withContext(Dispatchers.IO) {
                    VirtualScreenClient.createDisplay(cfg.width, cfg.height, cfg.densityDpi)
                }
                delay(900)
            }
            if (p.packageName.isNotBlank()) {
                withContext(Dispatchers.IO) { VirtualScreenClient.launchPackage(p.packageName) }
                delay(700)
            }
            AutomationRunner.start(
                scope,
                p.copy(threshold = settings.threshold),
                context,
                timeoutSec = settings.frameTimeout,
                retryCap = settings.maxRetry,
            )
            sessionActive = true
            if (settings.panel == AppSettings.Panel.OVERLAY || settings.panel == AppSettings.Panel.ALWAYS) {
                if (OverlayPanel.canShow(context)) {
                    OverlayPanel.show(context, startExpanded = settings.autoOpenPreview)
                } else {
                    Toast.makeText(context, "尚未授予悬浮窗权限，请在设置中开启", Toast.LENGTH_LONG).show()
                }
            }
        } finally {
            busy = false
        }
    }

    val sessionOn = auto.running || sessionActive
    val awaitingContinue = auto.running && (auto.needsUser || auto.paused)

    // LSPosed 招牌顶部状态卡配色
    val (bannerBg, bannerFg, bannerIcon) = when {
        auto.needsUser -> Triple(c.errorContainer, c.onErrorContainer, Icons.Filled.Warning)
        auto.paused -> Triple(c.warningContainer, c.onWarningContainer, Icons.Filled.Warning)
        auto.running -> Triple(c.primary, c.onPrimary, Icons.Filled.PlayArrow)
        ready -> Triple(c.primary, c.onPrimary, Icons.Filled.CheckCircle)
        shizuku.hasShellPower -> Triple(c.primaryContainer, c.onPrimaryContainer, Icons.Filled.CheckCircle)
        else -> Triple(c.surfaceVariant, c.onSurface, Icons.Filled.Warning)
    }

    val bannerTitle = when {
        auto.needsUser -> "需要人工确认"
        auto.paused -> "已暂停（等待继续）"
        auto.running && (auto.loopForever || auto.round > 1) -> "正在循环执行 · 第 ${auto.round} 轮"
        auto.running -> "正在自动执行"
        auto.finished -> "本轮已执行完毕"
        busy -> "正在准备虚拟副屏…"
        ready -> "已激活 · 副屏 #${screen.displayId}"
        shizuku.hasShellPower -> "Shizuku 已就绪"
        else -> "Shizuku 未连接"
    }

    val bannerSummary = when {
        auto.needsUser || auto.paused -> auto.detail
        auto.running -> auto.detail.ifBlank { "目标：${profile?.title.orEmpty()}" }
        auto.finished -> "累计点击 ${auto.tapCount} 次 · 可随时关闭副屏"
        !shizuku.hasShellPower -> "前往设置授权 Shizuku 后即可创建后台副屏"
        profile != null && steps.isNotEmpty() ->
            "Shizuku uid=${shizuku.uid} · ${profile.title}（${steps.size} 步 · 阈值 ${(settings.threshold * 100).toInt()}%）"
        profile != null -> "「${profile.title}」还没有启用的步骤"
        else -> "先去「步骤」页添加一个目标应用吧"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 20.dp),
    ) {
        // 顶栏（对标 LSPosed：左侧小圆标 + 大标题）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Image(
                painter = painterResource(id = R.drawable.app_logo),
                contentDescription = "小替图标",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .border(0.6.dp, c.divider, CircleShape),
            )
            Text("小替", fontSize = 23.sp, fontWeight = FontWeight.Bold, color = c.onSurface, modifier = Modifier.weight(1f))
            LspBadge(
                text = if (shizuku.hasShellPower) "已就绪" else "未就绪",
                bg = if (shizuku.hasShellPower) c.primaryContainer else c.errorContainer,
                fg = if (shizuku.hasShellPower) c.onPrimaryContainer else c.onErrorContainer,
                onClick = onOpenSettings,
            )
        }

        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ── ① LSPosed 招牌顶部激活状态卡 + 主操作按钮 ──
            LspCard(
                containerColor = bannerBg,
                contentPadding = PaddingValues(18.dp),
                onClick = if (!shizuku.hasShellPower) onOpenSettings else null,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        imageVector = bannerIcon,
                        contentDescription = null,
                        tint = bannerFg,
                        modifier = Modifier.size(26.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(bannerTitle, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = bannerFg)
                        Text(bannerSummary, fontSize = 12.sp, lineHeight = 17.sp, color = bannerFg.copy(alpha = 0.86f))
                    }
                }

                Spacer(Modifier.height(4.dp))

                // 人工确认 / 暂停态：在状态卡里直接给出「继续自动化」+「跳过此步」明确出口！
                if (awaitingContinue) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LspButton(
                            text = "继续执行",
                            kind = LspButtonKind.PRIMARY,
                            height = 42.dp,
                            fontSize = 14,
                            modifier = Modifier.weight(1.35f),
                            onClick = { AutomationRunner.resume() },
                        )
                        LspButton(
                            text = "跳过此步",
                            kind = LspButtonKind.OUTLINED,
                            height = 42.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(0.95f),
                            onClick = { AutomationRunner.skipCurrentStep() },
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                } else if (auto.running) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LspButton(
                            text = if (auto.loopForever) "循环运行中（点此关闭）" else "跑完继续循环",
                            kind = if (auto.loopForever) LspButtonKind.TONAL else LspButtonKind.OUTLINED,
                            height = 38.dp,
                            fontSize = 12,
                            modifier = Modifier.weight(1f),
                            onClick = { AutomationRunner.setLoopForever(!auto.loopForever) },
                        )
                        LspButton(
                            text = "暂停接管",
                            kind = LspButtonKind.OUTLINED,
                            height = 38.dp,
                            fontSize = 12,
                            modifier = Modifier.weight(0.75f),
                            onClick = { AutomationRunner.pause() },
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                } else if (ready && (auto.finished || sessionActive)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LspButton(
                            text = "再跑一轮",
                            kind = LspButtonKind.PRIMARY,
                            height = 42.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!AutomationRunner.restart(context, loopForever = false)) {
                                    Toast.makeText(context, "没有可执行的启用步骤", Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                        LspButton(
                            text = "循环运行",
                            kind = LspButtonKind.TONAL,
                            height = 42.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!AutomationRunner.restart(context, loopForever = true)) {
                                    Toast.makeText(context, "没有可执行的启用步骤", Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }

                // 纯平高对比启停按钮
                val actionBg = when {
                    sessionOn -> c.errorContainer
                    bannerBg == c.primary -> c.surface
                    else -> c.primary
                }
                val actionFg = when {
                    sessionOn -> c.onErrorContainer
                    bannerBg == c.primary -> c.primary
                    else -> c.onPrimary
                }
                val canPress = when {
                    busy -> false
                    sessionOn -> true
                    else -> steps.isNotEmpty() && shizuku.hasShellPower
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(actionBg.copy(alpha = if (canPress) 1f else 0.45f))
                        .then(
                            if (canPress) {
                                Modifier.pointerInput(sessionOn, profile, settings) {
                                    detectTapGestures {
                                        if (sessionOn) {
                                            onShowPreviewChange(false)
                                            AutomationRunner.reset()
                                            if (settings.panel == AppSettings.Panel.OVERLAY) {
                                                OverlayPanel.hide()
                                            }
                                            val pkg = profile?.packageName.orEmpty()
                                            scope.launch(Dispatchers.IO) {
                                                if (settings.killOnClose) {
                                                    VirtualScreenClient.destroyDisplayAndStop(pkg)
                                                } else {
                                                    VirtualScreenClient.destroyDisplay()
                                                }
                                            }
                                            sessionActive = false
                                        } else {
                                            scope.launch {
                                                val p = profile ?: return@launch
                                                if (!screen.connected && !VirtualScreenClient.bind()) return@launch
                                                if (!screen.connected) delay(500)
                                                val onMain = if (p.packageName.isNotBlank()) {
                                                    withContext(Dispatchers.IO) {
                                                        VirtualScreenClient.isPackageRunningOnMain(p.packageName)
                                                    }
                                                } else {
                                                    false
                                                }
                                                if (onMain) {
                                                    conflictAppToRestart = p
                                                } else {
                                                    launchAndStart(p, forceColdStart = false)
                                                }
                                            }
                                        }
                                    }
                                }
                            } else Modifier,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            busy -> "正在准备…"
                            sessionOn -> "停止并关闭副屏"
                            else -> "开始运行"
                        },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = actionFg,
                    )
                }
            }

            // ── ② 双列纯平状态概览卡 ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LspCard(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(14.dp),
                ) {
                    Text("本轮执行", fontSize = 12.sp, color = c.onSurfaceVariant)
                    Text("${auto.tapCount} 次点击", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                    Text(
                        if (auto.stepIndex >= 0 && auto.totalSteps > 0) "进度 ${auto.stepIndex + 1} / ${auto.totalSteps} 步"
                        else "共 ${steps.size} 条启用步骤",
                        fontSize = 11.sp,
                        color = c.onSurfaceVariant,
                    )
                }

                LspCard(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(14.dp),
                    onClick = if (ready) ({ onShowPreviewChange(!showPreview) }) else null,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("虚拟副屏", fontSize = 12.sp, color = c.onSurfaceVariant)
                        if (ready) {
                            Text(
                                if (showPreview) "收起" else "预览",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.primary,
                            )
                        }
                    }
                    Text(
                        if (ready) "Display #${screen.displayId}" else "未创建",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.onSurface,
                    )
                    Text(
                        when {
                            analysis.costMs > 0 -> "最近耗时 ${analysis.costMs}ms"
                            ready -> if (showPreview) "点此收起画面" else "点此查看画面"
                            else -> "启动时自动创建"
                        },
                        fontSize = 11.sp,
                        color = c.onSurfaceVariant,
                    )
                }
            }

            // ── 按需展开的副屏实时预览 ──
            AnimatedVisibility(
                visible = showPreview && ready,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                LspCard(contentPadding = PaddingValues(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("副屏画面", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                            Text("可直接向副屏注入点击", fontSize = 11.sp, color = c.onSurfaceVariant)
                        }
                        LspBadge(
                            text = "收起",
                            bg = c.surfaceVariant,
                            fg = c.onSurfaceVariant,
                            onClick = { onShowPreviewChange(false) },
                        )
                    }
                    val isPortrait = frame?.let { it.height > it.width } ?: !screen.isLandscapeNow
                    PreviewBox(
                        frame = frame,
                        height = if (isPortrait) 320.dp else 206.dp,
                        onTap = { nx, ny ->
                            scope.launch(Dispatchers.IO) { VirtualScreenClient.tap(nx, ny) }
                        },
                        onSwipe = { x1, y1, x2, y2, ms ->
                            scope.launch(Dispatchers.IO) { VirtualScreenClient.swipe(x1, y1, x2, y2, ms) }
                        },
                    )
                }
            }

            // ── ③ 目标应用选择卡 ──
            LspCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("目标应用", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface, modifier = Modifier.weight(1f))
                    if (profile != null) {
                        LspBadge(
                            text = "管理步骤 ›",
                            bg = c.primaryContainer,
                            fg = c.onPrimaryContainer,
                            onClick = if (!switchLocked) ({ onManageApp(profile.packageName) }) else null,
                        )
                    }
                }

                if (apps.isEmpty()) {
                    Text("暂未配置目标应用，前往步骤页添加后即可运行。", fontSize = 12.sp, color = c.onSurfaceVariant)
                    LspButton(
                        text = "+ 添加应用",
                        kind = LspButtonKind.TONAL,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onEditRules,
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        apps.forEach { p ->
                            val selected = p.packageName == profile?.packageName
                            LspChip(
                                text = p.title,
                                subtitle = "${p.stepTotal}步",
                                selected = selected,
                                enabled = !switchLocked || selected,
                                onClick = { onSelectApp(p.packageName) },
                                leading = {
                                    CozyAppIcon(
                                        packageName = p.packageName,
                                        label = p.title,
                                        size = 22.dp,
                                    )
                                },
                            )
                        }
                    }
                    if (switchLocked) {
                        Text("运行中，请先停止后再切换应用", fontSize = 11.sp, color = c.warning)
                    }
                }
            }

            // ── ④ 执行动态（有记录时展示） ──
            if (auto.topBrief.isNotBlank() || auto.history.isNotEmpty() || auto.running) {
                LspCard {
                    Text("运行动态", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                    if (auto.detail.isNotBlank()) {
                        Text(auto.detail, fontSize = 12.sp, color = c.onSurfaceVariant)
                    }
                    if (auto.topBrief.isNotBlank()) {
                        LspBadge(text = "最近命中：${auto.topBrief}")
                    }
                    if (auto.history.isNotEmpty()) {
                        Text(
                            auto.history.takeLast(5).joinToString(" → "),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = c.onSurfaceVariant,
                        )
                    }
                }
            }

            // ── ⑤ 快捷工具箱（2×3 常用高频工具） ──
            LspCard {
                Text("快捷工具", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                Text(
                    "悬浮球、一站式截屏、视觉示教录制、副屏方向与规则备份一键直达。",
                    fontSize = 12.sp,
                    color = c.onSurfaceVariant,
                )
                val alwaysOn = settings.panel == AppSettings.Panel.ALWAYS && canOverlay
                // 第 1 行：悬浮球 + 一站式截屏
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LspButton(
                        text = if (alwaysOn) "悬浮球已常驻" else "开启悬浮球",
                        kind = if (alwaysOn) LspButtonKind.TONAL else LspButtonKind.OUTLINED,
                        height = 40.dp,
                        fontSize = 13,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (!canOverlay) {
                                pendingEnableAlwaysOverlay = true
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}"),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                                Toast.makeText(context, "请先授予「显示在其他应用上层」权限，开启后返回即自动生效", Toast.LENGTH_LONG).show()
                            } else if (alwaysOn) {
                                onSettingsChange(settings.copy(panel = AppSettings.Panel.IN_APP))
                                OverlayPanel.hide()
                            } else {
                                onSettingsChange(settings.copy(panel = AppSettings.Panel.ALWAYS))
                                OverlayPanel.show(context)
                                Toast.makeText(context, "悬浮球已常驻，随时可点开截屏建点", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                    LspButton(
                        text = if (cropBusy) "截屏中…" else "一站式截屏",
                        enabled = !cropBusy && screen.connected,
                        kind = LspButtonKind.PRIMARY,
                        height = 40.dp,
                        fontSize = 13,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            cropBusy = true
                            scope.launch {
                                val useMain = if (ready) settings.cropMainScreen else true
                                CaptureBridge.captureAndOpenCropper(context, useMainScreen = useMain)
                                cropBusy = false
                            }
                        },
                    )
                }
                // 第 2 行：录制示教 + 副屏横/竖屏切换
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LspButton(
                        text = "录制示教",
                        enabled = !toolBusy && !auto.running && shizuku.hasShellPower,
                        kind = LspButtonKind.TONAL,
                        height = 40.dp,
                        fontSize = 13,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val p = profile
                            if (p == null) {
                                Toast.makeText(context, "请先在「步骤」页添加一个目标应用", Toast.LENGTH_SHORT).show()
                                return@LspButton
                            }
                            if (!OverlayPanel.canShow(context)) {
                                Toast.makeText(context, "请先授予悬浮窗权限，示教录制在小窗副屏画面内进行", Toast.LENGTH_LONG).show()
                                return@LspButton
                            }
                            toolBusy = true
                            scope.launch {
                                try {
                                    if (!screen.connected) {
                                        if (!VirtualScreenClient.bind()) return@launch
                                        delay(450)
                                    }
                                    if (!ready) {
                                        val cfg = VirtualDisplayConfig.load(context)
                                        withContext(Dispatchers.IO) {
                                            VirtualScreenClient.createDisplay(cfg.width, cfg.height, cfg.densityDpi)
                                        }
                                        delay(800)
                                        if (p.packageName.isNotBlank()) {
                                            withContext(Dispatchers.IO) {
                                                VirtualScreenClient.launchPackage(p.packageName)
                                            }
                                        }
                                    }
                                    TeachRecorder.startRecording(p.packageName)
                                    OverlayPanel.show(context, startExpanded = true)
                                    Toast.makeText(context, "已进入示教录制，直接在悬浮小窗副屏画面操作即可", Toast.LENGTH_LONG).show()
                                } finally {
                                    toolBusy = false
                                }
                            }
                        },
                    )
                    LspButton(
                        text = if (dispCfg.isLandscape) "副屏：横屏" else "副屏：竖屏",
                        enabled = !toolBusy && !auto.running,
                        kind = LspButtonKind.OUTLINED,
                        height = 40.dp,
                        fontSize = 13,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val nextLandscape = !dispCfg.isLandscape
                            val updated = VirtualDisplayConfig.setOrientationPreset(context, nextLandscape)
                            dispCfg = updated
                            val modeLabel = if (updated.isLandscape) "横屏 (${updated.width}×${updated.height})" else "竖屏 (${updated.width}×${updated.height})"
                            if (ready) {
                                toolBusy = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            VirtualScreenClient.destroyDisplay()
                                            VirtualScreenClient.createDisplay(updated.width, updated.height, updated.densityDpi)
                                        }
                                        Toast.makeText(context, "已切换并重建为$modeLabel", Toast.LENGTH_SHORT).show()
                                    } finally {
                                        toolBusy = false
                                    }
                                }
                            } else {
                                Toast.makeText(context, "已切换副屏预设为$modeLabel", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }
                // 第 3 行：预开/关闭副屏 + 导出规则备份
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LspButton(
                        text = if (ready) "关闭副屏" else "预开副屏",
                        enabled = !toolBusy && !busy && shizuku.hasShellPower,
                        kind = if (ready) LspButtonKind.DANGER else LspButtonKind.OUTLINED,
                        height = 40.dp,
                        fontSize = 13,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            toolBusy = true
                            scope.launch {
                                try {
                                    if (ready) {
                                        onShowPreviewChange(false)
                                        AutomationRunner.reset()
                                        withContext(Dispatchers.IO) { VirtualScreenClient.destroyDisplay() }
                                        sessionActive = false
                                        Toast.makeText(context, "已关闭虚拟副屏", Toast.LENGTH_SHORT).show()
                                    } else {
                                        if (!screen.connected) {
                                            if (!VirtualScreenClient.bind()) return@launch
                                            delay(450)
                                        }
                                        val cfg = VirtualDisplayConfig.load(context)
                                        dispCfg = cfg
                                        withContext(Dispatchers.IO) {
                                            VirtualScreenClient.createDisplay(cfg.width, cfg.height, cfg.densityDpi)
                                        }
                                        Toast.makeText(context, "已创建后台虚拟副屏", Toast.LENGTH_SHORT).show()
                                    }
                                } finally {
                                    toolBusy = false
                                }
                            }
                        },
                    )
                    LspButton(
                        text = "导出规则备份",
                        enabled = apps.isNotEmpty(),
                        kind = LspButtonKind.OUTLINED,
                        height = 40.dp,
                        fontSize = 13,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("xiaoti_rules", AppStore.exportJson(apps)))
                            Toast.makeText(
                                context,
                                "已复制 ${apps.size} 个应用（共 ${apps.sumOf { it.stepTotal }} 步）的规则备份",
                                Toast.LENGTH_LONG,
                            ).show()
                        },
                    )
                }
            }
        }
    }

    // 检测到目标 App 已在手机主屏运行时，弹窗询问是否强行关闭并在副屏干净重开
    conflictAppToRestart?.let { p ->
        LspConfirmDialog(
            title = "「${p.title}」已在手机中运行",
            message = "若直接往后台副屏启动，单实例游戏/应用可能会黑屏卡死或跳回主屏。\n是否先强行关闭主屏中的「${p.title}」，再在副屏干净启动？",
            confirmText = "强行关闭并重开",
            cancelText = "取消",
            danger = true,
            onConfirm = {
                conflictAppToRestart = null
                scope.launch { launchAndStart(p, forceColdStart = true) }
            },
            onDismiss = { conflictAppToRestart = null },
        )
    }
}

@Composable
private fun PreviewBox(
    frame: Bitmap?,
    height: Dp,
    onTap: (Float, Float) -> Unit,
    onSwipe: (Float, Float, Float, Float, Int) -> Unit = { _, _, _, _, _ -> },
) {
    val c = LspTheme.colors
    var ripple by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(ripple) {
        if (ripple != null) {
            delay(250)
            ripple = null
        }
    }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0E1012))
            .border(0.8.dp, c.divider, RoundedCornerShape(12.dp)),
    ) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        val bmp = frame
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
                            val start = fitRatio(bmp.width, bmp.height, boxW, boxH, downPos) ?: return@awaitEachGesture
                            if (dist < 16f) {
                                ripple = downPos
                                onTap(start.first, start.second)
                            } else {
                                val end = fitRatio(bmp.width, bmp.height, boxW, boxH, lastPos) ?: start
                                ripple = lastPos
                                onSwipe(start.first, start.second, end.first, end.second, dur)
                            }
                        }
                    },
            )
            ripple?.let { pos ->
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(Color(0x5510B981), radius = 22f, center = pos)
                    drawCircle(Color(0xFF10B981), radius = 22f, center = pos, style = Stroke(width = 3f))
                }
            }
        } else {
            Text("等待副屏画面…", fontSize = 12.sp, color = Color(0xFF9CA3AF), modifier = Modifier.align(Alignment.Center))
        }
    }
}

private fun fitRatio(imgW: Int, imgH: Int, boxW: Float, boxH: Float, offset: Offset): Pair<Float, Float>? {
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
