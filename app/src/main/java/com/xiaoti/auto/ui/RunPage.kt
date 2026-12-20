package com.xiaoti.auto.ui

import com.xiaoti.auto.account.AccountStore
import androidx.compose.runtime.saveable.rememberSaveable
import android.content.Context
import android.graphics.Bitmap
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import com.xiaoti.auto.R
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.profit.ProfitRepository
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.shizuku.ShizukuGate
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import com.xiaoti.auto.virtual.VirtualScreenClient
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
    auto: AutomationRunner.State,
    profile: AppProfile?,
    settings: AppSettings.Snapshot,
    onSettingsChange: (AppSettings.Snapshot) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    showPreview: Boolean,
    onShowPreviewChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showShizukuGuide by remember { mutableStateOf(false) }
    val c = LspTheme.colors
    val ready = screen.connected && screen.displayId >= 0
    val hasSteps = profile?.enabledTasks?.any { task -> task.rules.any { it.enabled } } == true
    val accounts by AccountStore.state.collectAsState()
    val rotation = accounts.rotationAccounts
    val previewList = accounts.previewAccounts
    var viewedId by rememberSaveable { mutableStateOf(AccountStore.selectedHomeAccountId(context)) }
    val viewed = accounts.previewAccount(viewedId)
    val recording by com.xiaoti.auto.account.AccountRecorder.state.collectAsState()
    val switchLocked = auto.running || recording.running

    val frame by VirtualScreenClient.livePreviewFrame.collectAsState()
    val profitState by ProfitRepository.state.collectAsState()
    val stationsByAccount = remember(accounts, settings.dfmStations, profitState) {
        previewList.associate { it.id to AccountStore.loadAccountStations(context, it.id) }
    }
    val stations = viewed?.let { stationsByAccount[it.id] } ?: settings.dfmStations
    fun saveStations(next: List<AppSettings.DfmStationConfig>) {
        if (switchLocked || AutomationRunner.isRunning()) return
        if (viewed == null) onSettingsChange(settings.copy(dfmStations = next))
        else AccountStore.saveAccountStations(context, viewed.id, next)
    }
    val perm = rememberPermSnapshot()
    val dfmInstalled = remember(context) {
        context.packageManager.getLaunchIntentForPackage("com.tencent.tmgp.dfm") != null
    }
    var editingStation by remember(viewed?.id, switchLocked) { mutableStateOf<AppSettings.DfmStationConfig?>(null) }
    var busy by remember { mutableStateOf(false) }
    var sessionActive by remember { mutableStateOf(false) }
    var conflictAppToRestart by remember { mutableStateOf<AppProfile?>(null) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }

    // 每 30 秒刷新一次当前时间，驱动 4 个制造台剩余倒计时动态更新
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    LaunchedEffect(Unit) {
        ProfitRepository.init(context)
        if (profitState.source == ProfitRepository.DataSource.FALLBACK) {
            val fresh = ProfitRepository.refresh(context)
            val synced = AppSettings.load(context)
            if (synced.dfmStations != settings.dfmStations) {
                onSettingsChange(settings.copy(dfmStations = synced.dfmStations))
            }
        }
    }

    LaunchedEffect(auto.running, ready) {
        if (auto.running) {
            sessionActive = true
        } else {
            if (!ready) {
                sessionActive = false
                onShowPreviewChange(false)
            }
            // 运行结束后同步自动识别到的制造台真实等级（Lv.1~3）到首页显示
            val latest = AppSettings.load(context)
            if (latest.dfmStations != settings.dfmStations) {
                onSettingsChange(settings.copy(dfmStations = latest.dfmStations))
            }
        }
    }

    // 首页内联预览打开时开启高帧率帧泵，收起自动关闭（主屏直跑模式无需副屏预览）
    DisposableEffect(showPreview, ready, screen.isMainDisplay) {
        val active = showPreview && ready && !screen.isMainDisplay
        if (active) VirtualScreenClient.setPreviewActive(true)
        onDispose {
            if (active) VirtualScreenClient.setPreviewActive(false)
        }
    }

    suspend fun launchAndStart(p: AppProfile, forceColdStart: Boolean) {
        busy = true
        try {
            if (!screen.connected) {
                if (!VirtualScreenClient.bind()) return
                delay(500)
            }
            val mainMode = settings.isMainDisplayMode
            if (forceColdStart && p.packageName.isNotBlank()) {
                withContext(Dispatchers.IO) { VirtualScreenClient.forceStopPackage(p.packageName) }
                delay(350)
            }
            if (!ready || screen.isMainDisplay != mainMode) {
                withContext(Dispatchers.IO) {
                    VirtualScreenClient.prepareForRun(context)
                }
                delay(if (mainMode) 350 else 900)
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
                selectedAccountId = viewed?.id.orEmpty(),
            )
            sessionActive = true
            if (settings.panel == AppSettings.Panel.OVERLAY || settings.panel == AppSettings.Panel.ALWAYS) {
                if (OverlayPanel.canShow(context)) {
                    // 主屏模式下默认收起为顶部小球，绝不遮挡游戏画面
                    OverlayPanel.show(context, startExpanded = settings.autoOpenPreview && !mainMode)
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

    val display = auto.executionDisplay()
    val bannerTitle = display?.title ?: when {
        busy -> if (settings.isMainDisplayMode) "正在准备主屏模式…" else "正在准备虚拟副屏…"
        ready -> if (screen.isMainDisplay) "主屏模式已就绪" else "副屏已就绪"
        shizuku.hasShellPower -> if (settings.isMainDisplayMode) "Shizuku 已就绪 · 主屏直跑" else "Shizuku 已就绪"
        else -> "Shizuku 未连接"
    }

    val bannerSummary = display?.summary ?: when {
        !shizuku.hasShellPower -> "点击查看授权步骤"
        !dfmInstalled && !settings.debugMode -> "未检测到三角洲行动"
        profile == null -> "正在准备游戏配置…"
        !hasSteps -> "没有可执行的步骤"
        accounts.missingTarget -> "请先选择要执行的账号"
        rotation.size > 1 -> "按顺序检查 ${rotation.size} 个账号，跳过未到期的账号"
        rotation.size == 1 -> "仅检查「${rotation.single().displayName}」的到期任务"
        viewed != null -> "启动后将切到「${viewed.displayName}」执行，已选 ${stations.count { it.enabled }} 个制造台"
        else -> "按当前游戏账号执行，已选 ${stations.count { it.enabled }} 个制造台"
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
                text = if (shizuku.hasShellPower) "已就绪" else "未就绪 · 点我看引导",
                bg = if (shizuku.hasShellPower) c.primaryContainer else c.errorContainer,
                fg = if (shizuku.hasShellPower) c.onPrimaryContainer else c.onErrorContainer,
                onClick = if (shizuku.hasShellPower) onOpenSettings else { -> showShizukuGuide = true },
            )
        }

        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ── ⓪ 待处理权限提醒卡（全开后自动动画收起） ──
            val missingPermItems = buildList {
                if (!shizuku.hasShellPower) add("Shizuku 未授权" to { showShizukuGuide = true })
                if (!perm.canOverlay) add("悬浮窗权限（随时看副屏）" to { openOverlayPermissionSettings(context) })
                if (!perm.batteryIgnored) add("忽略电池优化（防杀后台）" to { openBatteryOptimizationSettings(context) })
                if (!perm.exactAlarmOk) add("精确闹钟（定时收菜）" to { openExactAlarmSettings(context) })
            }
            AnimatedVisibility(
                visible = missingPermItems.isNotEmpty(),
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                LspCard(containerColor = c.warningContainer) {
                    Text(
                        "待处理权限（${missingPermItems.size} 项）",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.onWarningContainer,
                    )
                    missingPermItems.forEach { (label, go) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(label, fontSize = 12.sp, color = c.onWarningContainer, modifier = Modifier.weight(1f))
                            LspBadge(
                                text = "去开启",
                                bg = c.surface,
                                fg = c.onSurface,
                                onClick = go,
                            )
                        }
                    }
                }
            }

            // ── ① LSPosed 招牌顶部激活状态卡 + 主操作按钮 ──
            LspCard(
                containerColor = bannerBg,
                contentPadding = PaddingValues(18.dp),
                onClick = if (!shizuku.hasShellPower) { -> showShizukuGuide = true } else null,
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

                if (awaitingContinue || (auto.running && auto.taskId != AutomationRunner.SWITCH_ONLY)) {
                    LspButton(
                        text = if (awaitingContinue) "继续执行" else "暂停接管",
                        kind = if (awaitingContinue) LspButtonKind.PRIMARY else LspButtonKind.OUTLINED,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { if (awaitingContinue) AutomationRunner.resume() else AutomationRunner.pause() },
                    )
                } else if (ready && sessionOn && auto.finished && auto.taskId != AutomationRunner.SWITCH_ONLY) {
                    LspButton(
                        text = "再跑一轮",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!AutomationRunner.restart(context)) {
                                Toast.makeText(context, "没有可执行的启用步骤", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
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
                    accounts.missingTarget -> false
                    else -> hasSteps && shizuku.hasShellPower
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .lspPressBounce(
                            enabled = canPress,
                            pressedScale = 0.96f,
                            onClick = if (canPress) {
                                {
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
                                            val onMain = if (!settings.isMainDisplayMode && p.packageName.isNotBlank()) {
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
                            } else null,
                        )
                        .clip(RoundedCornerShape(12.dp))
                        .background(actionBg.copy(alpha = if (canPress) 1f else 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            busy -> "正在准备…"
                            auto.running -> if (screen.isMainDisplay) "停止任务并退出游戏" else "停止并关闭副屏"
                            sessionOn -> if (screen.isMainDisplay) "结束主屏会话" else "关闭副屏"
                            accounts.missingTarget -> "请在多号轮换中勾选账号"
                            accounts.enabled && rotation.size > 1 -> "开始轮换（${rotation.size} 个账号）"
                            accounts.enabled && rotation.size == 1 -> "开始执行「${rotation.single().displayName}」"
                            !accounts.enabled && viewed != null -> "开始执行「${viewed.displayName}」"
                            else -> "开始运行"
                        },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = actionFg,
                    )
                }
            }

            if (ready && !screen.isMainDisplay) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LspButton(
                        text = "打开悬浮窗",
                        modifier = Modifier.weight(1f),
                        kind = LspButtonKind.TONAL,
                        onClick = {
                            if (OverlayPanel.canShow(context)) OverlayPanel.show(context, startExpanded = true)
                            else openOverlayPermissionSettings(context)
                        },
                    )
                    LspButton(
                        text = if (showPreview) "收起预览" else "预览副屏",
                        modifier = Modifier.weight(1f),
                        kind = LspButtonKind.TONAL,
                        onClick = { onShowPreviewChange(!showPreview) },
                    )
                }
            }

            // ── 按需展开的副屏实时预览 ──
            AnimatedVisibility(
                visible = showPreview && ready && !screen.isMainDisplay,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                LspCard(contentPadding = PaddingValues(14.dp)) {
                    Text("副屏画面", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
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

            // ── ②.5 特勤处 4 制造台收菜与实时利润续造配置 ──
            LspCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("特勤处收菜配置", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                        Text(
                            "${profitState.source.label} · ${profitState.formattedTime()}",
                            fontSize = 11.sp,
                            color = c.onSurfaceVariant,
                        )
                    }
                    LspBadge(
                        text = if (profitState.refreshing) "刷新中…" else "刷新物价",
                        bg = c.primaryContainer,
                        fg = c.onPrimaryContainer,
                        onClick = if (!profitState.refreshing) {
                            {
                                scope.launch {
                                    val fresh = ProfitRepository.refresh(context)
                                    val synced = AppSettings.load(context)
                                    onSettingsChange(settings.copy(dfmStations = synced.dfmStations))
                                    val msg = if (fresh.error.isBlank()) "已更新 moligod.com 实时利润排行" else fresh.error
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        } else null,
                    )
                }
                if (profitState.error.isNotBlank()) {
                    Text(profitState.error, fontSize = 11.sp, color = c.warning)
                }
                if (viewed != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        previewList.forEach { account ->
                            val enabled = stationsByAccount[account.id].orEmpty().filter { it.enabled }
                            val due = enabled.filter { it.finishAtMs > 0L }.minOfOrNull { it.finishAtMs }
                            val badge = when {
                                enabled.isEmpty() -> "全部停用"
                                due == null -> "暂无计时"
                                due <= nowMs -> "可领取"
                                else -> {
                                    val minutes = (due - nowMs + 59_999L) / 60_000L
                                    if (minutes < 60) "剩${minutes}分" else "剩${minutes / 60}时${minutes % 60}分"
                                }
                            }
                            LspChip(
                                text = account.displayName + if (account.id == accounts.activeAccountId) " · 当前" else "",
                                selected = account.id == viewed.id,
                                subtitle = badge,
                                onClick = {
                                    viewedId = account.id
                                    AccountStore.setSelectedHomeAccountId(context, account.id)
                                    if (!accounts.enabled && settings.scheduleEnabled) {
                                        com.xiaoti.auto.automation.HarvestScheduler.rescheduleFromStoredTimers(context)
                                    }
                                },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            if (accounts.enabled) {
                                "预览「${viewed.displayName}」的计时与配置，开始运行时按轮换名单执行。"
                            } else {
                                "仅预览「${viewed.displayName}」，点「开始运行」才切到此号执行。"
                            },
                            fontSize = 11.sp,
                            color = c.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (!busy && !switchLocked && profile != null) {
                            LspBadge(
                                text = "仅切到此号",
                                bg = c.surfaceVariant,
                                fg = c.onSurfaceVariant,
                                onClick = {
                                    if (!shizuku.hasShellPower) showShizukuGuide = true
                                    else AutomationRunner.switchOnly(context, profile, viewed.id)
                                },
                            )
                        }
                    }
                }
                stations.forEach { st ->
                    val ranked = remember(st.id, st.level, st.excludedItems, profitState) {
                        profitState.rankedForStation(st.id, st.level, st.excludedItems)
                    }
                    val activeItem = if (st.autoProfit) {
                        ranked.firstOrNull()?.name ?: st.effectiveSelectedItem()
                    } else {
                        st.selectedItem.trim()
                    }
                    val sourceTag = when {
                        st.autoProfit -> "网站优选"
                        activeItem.isNotBlank() -> "用户自选"
                        else -> "仅收菜"
                    }
                    val badgeLabel = when {
                        st.autoProfit && activeItem.isNotBlank() -> "优选：$activeItem ›"
                        st.autoProfit -> "网站优选 ›"
                        activeItem.isNotBlank() -> "自选：$activeItem ›"
                        else -> "仅收菜 ›"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        androidx.compose.material3.Checkbox(
                            checked = st.enabled,
                            enabled = !switchLocked,
                            onCheckedChange = { ck ->
                                val next = stations.map {
                                    if (it.id == st.id) it.copy(enabled = ck) else it
                                }
                                saveStations(next)
                            },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${st.name} · Lv.${st.level}",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (st.enabled) c.onSurface else c.onSurfaceVariant,
                            )
                            val remainText = formatStationRemain(st.finishAtMs, nowMs)
                            if (remainText != null) {
                                Text(
                                    "$sourceTag · ${remainText.first}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (remainText.second) c.primary else c.onSurfaceVariant,
                                )
                            } else {
                                val topProfit = ranked.firstOrNull { it.name.equals(activeItem, ignoreCase = true) }
                                val subText = if (topProfit != null && activeItem.isNotBlank()) {
                                    "$sourceTag · 约 ${topProfit.profitPerHour}/时 · 耗时 ${topProfit.periodText}"
                                } else {
                                    sourceTag
                                }
                                Text(
                                    subText,
                                    fontSize = 11.sp,
                                    color = if (st.autoProfit) c.primary else c.onSurfaceVariant,
                                )
                            }
                        }
                        LspBadge(
                            text = badgeLabel,
                            bg = when {
                                st.autoProfit -> c.primaryContainer
                                activeItem.isNotBlank() -> c.surfaceVariant
                                else -> c.surfaceVariant
                            },
                            fg = when {
                                st.autoProfit -> c.onPrimaryContainer
                                activeItem.isNotBlank() -> c.onSurface
                                else -> c.onSurfaceVariant
                            },
                            onClick = if (!switchLocked) ({ editingStation = st }) else null,
                        )
                    }
                }
                LspDivider()
                LspSwitchRow(
                    title = if (accounts.enabled && rotation.size > 1) "材料不足时自动购买补齐（所有账号）" else "材料不足时自动购买补齐",
                    summary = if (settings.autoBuyMaterials) "开启后缺材料将自动点击补齐，请注意哈夫币余额" else "关闭时遇到缺材料将跳过当前台子并发通知提醒",
                    checked = settings.autoBuyMaterials,
                    enabled = !switchLocked,
                    onCheckedChange = { onSettingsChange(settings.copy(autoBuyMaterials = it)) },
                )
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

    if (showShizukuGuide) {
        LspDialog(onDismissRequest = { showShizukuGuide = false }) {
            Text("3 步开启 Shizuku", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
            Text(
                "小替需要 Shizuku 提供的系统级隐身副屏与模拟点击权限，无需 Root。",
                fontSize = 12.sp,
                color = c.onSurfaceVariant,
            )
            LspCard(containerColor = c.surfaceVariant, contentPadding = PaddingValues(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("1. 安装并打开 Shizuku（可在 GitHub / 酷安下载）", fontSize = 13.sp, color = c.onSurface)
                    Text("2. 手机开启「开发者选项 → 无线调试」，在 Shizuku 中完成配对并点启动", fontSize = 13.sp, color = c.onSurface)
                    Text("3. 回到小替，点击下方「前往授权」，允许小替使用 Shizuku", fontSize = 13.sp, color = c.onSurface)
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LspButton("稍后再说", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = { showShizukuGuide = false })
                LspButton("前往设置/授权", kind = LspButtonKind.PRIMARY, modifier = Modifier.weight(1f), onClick = { showShizukuGuide = false; onOpenSettings() })
            }
        }
    }

    editingStation?.let { st ->
        var searchQuery by remember(st.id) { mutableStateOf("") }
        var localSelected by remember(st.id) { mutableStateOf(st.selectedItem) }
        var localAutoProfit by remember(st.id) { mutableStateOf(st.autoProfit) }
        var localLevel by remember(st.id) { mutableStateOf(st.level) }
        var localExcluded by remember(st.id) { mutableStateOf(st.excludedItems) }

        val ranked = remember(st.id, localLevel, localExcluded, profitState) {
            profitState.rankedForStation(st.id, localLevel, localExcluded)
        }
        val filtered = remember(ranked, searchQuery) {
            val q = searchQuery.trim()
            if (q.isEmpty()) ranked
            else ranked.filter { it.name.contains(q, ignoreCase = true) }
        }

        fun commitAndClose(
            selected: String = localSelected,
            autoProfit: Boolean = localAutoProfit,
            level: Int = localLevel,
            excluded: List<String> = localExcluded,
        ) {
            val topNames = profitState.rankedForStation(st.id, level, excluded).take(8).map { it.name }
            val next = stations.map {
                if (it.id == st.id) {
                    it.copy(
                        selectedItem = selected,
                        autoProfit = autoProfit,
                        level = level,
                        excludedItems = excluded,
                        recommendedItems = topNames,
                    )
                } else it
            }
            saveStations(next)
            editingStation = null
        }

        LspDialog(onDismissRequest = { commitAndClose() }) {
            Text((viewed?.let { "${it.displayName} · " } ?: "") + "${st.name} · 续造与利润选品", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)

            // 制造台等级过滤
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("制造台等级", fontSize = 12.sp, color = c.onSurfaceVariant)
                listOf(1, 2, 3).forEach { lv ->
                    LspChip(
                        text = "Lv.$lv",
                        selected = localLevel == lv,
                        modifier = Modifier.weight(1f),
                        onClick = { localLevel = lv },
                    )
                }
            }

            // 快捷模式：自动最赚 / 仅收菜
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LspChip(
                    text = "自动造最赚（第 1 名）",
                    selected = localAutoProfit,
                    modifier = Modifier.weight(1.25f),
                    onClick = {
                        localAutoProfit = true
                        commitAndClose(autoProfit = true)
                    },
                )
                LspChip(
                    text = "仅收菜",
                    selected = !localAutoProfit && localSelected.isBlank(),
                    modifier = Modifier.weight(0.75f),
                    onClick = {
                        localAutoProfit = false
                        localSelected = ""
                        commitAndClose(selected = "", autoProfit = false)
                    },
                )
            }

            // 顶部快捷搜索过滤
            LspTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索${st.name}全部 ${ranked.size} 件道具…",
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                "共 ${filtered.size} 件 · 按每小时利润排序（点选即锁定；长按拉黑未解锁）",
                fontSize = 11.sp,
                color = c.onSurfaceVariant,
            )

            // 全量可上下滚动道具清单
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (filtered.isEmpty()) {
                    Text(
                        "没有匹配的道具，请调整搜索词或制造台等级。",
                        fontSize = 12.sp,
                        color = c.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                } else {
                    filtered.forEach { item ->
                        val isPicked = !localAutoProfit && localSelected.equals(item.name, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isPicked) c.primaryContainer else c.surfaceVariant)
                                .pointerInput(item.name) {
                                    detectTapGestures(
                                        onTap = {
                                            localAutoProfit = false
                                            localSelected = item.name
                                            commitAndClose(selected = item.name, autoProfit = false)
                                        },
                                        onLongPress = {
                                            if (item.name !in localExcluded) {
                                                localExcluded = localExcluded + item.name
                                                Toast.makeText(context, "已拉黑「${item.name}」（自动推荐将跳过）", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                    )
                                }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    item.name,
                                    fontSize = 13.sp,
                                    fontWeight = if (isPicked) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isPicked) c.onPrimaryContainer else c.onSurface,
                                )
                                Text(
                                    "Lv.${item.requiredLevel} · 耗时 ${item.periodText}",
                                    fontSize = 11.sp,
                                    color = if (isPicked) c.onPrimaryContainer.copy(alpha = 0.8f) else c.onSurfaceVariant,
                                )
                            }
                            Text(
                                "${item.profitPerHour}/h",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isPicked) c.onPrimaryContainer else c.primary,
                            )
                        }
                    }
                }
            }

            if (localExcluded.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "已排除 ${localExcluded.size} 个未解锁/拉黑道具",
                        fontSize = 11.sp,
                        color = c.warning,
                    )
                    LspBadge(
                        text = "清空排除",
                        bg = c.surfaceVariant,
                        fg = c.onSurfaceVariant,
                        onClick = { localExcluded = emptyList() },
                    )
                }
            }

            LspButton(
                text = "保存",
                kind = LspButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
                onClick = { commitAndClose() },
            )
        }
    }
}

@Composable
private fun PreviewBox(
    frame: Bitmap?,
    height: Dp,
    onTap: (Float, Float) -> Unit,
    onSwipe: (Float, Float, Float, Float, Int) -> Unit = { _, _, _, _, _ -> },
) {
    var showShizukuGuide by remember { mutableStateOf(false) }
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

/** 返回 (展示文案, 是否高亮)；finishAtMs <= 0 返回 null */
private fun formatStationRemain(finishAtMs: Long, nowMs: Long): Pair<String, Boolean>? {
    if (finishAtMs <= 0L) return null
    val remMs = finishAtMs - nowMs
    if (remMs <= 0L) return "已造好 · 可领取" to true
    val totalMin = ((remMs + 59_999L) / 60_000L).toInt()
    val h = totalMin / 60
    val m = totalMin % 60
    val remStr = when {
        h > 0 && m > 0 -> "${h}h ${m}m"
        h > 0 -> "${h}h"
        else -> "${m}m"
    }
    val finishClock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        .format(java.util.Date(finishAtMs))
    return "制造中 · 剩 $remStr（$finishClock 完成）" to false
}
