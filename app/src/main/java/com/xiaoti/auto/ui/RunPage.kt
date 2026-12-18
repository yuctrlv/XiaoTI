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
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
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
    analysis: Analyzer.Snapshot,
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
    val steps = profile?.enabledTasks?.flatMap { t -> t.rules.map { t to it } }?.filter { it.second.enabled } ?: emptyList()
    val accounts by AccountStore.state.collectAsState()
    val rotation = accounts.rotationAccounts
    var viewedId by rememberSaveable { mutableStateOf("") }
    val viewed = accounts.viewedAccount(viewedId)
    val recording by com.xiaoti.auto.account.AccountRecorder.state.collectAsState()
    val switchLocked = auto.running || recording.running

    val frame by VirtualScreenClient.livePreviewFrame.collectAsState()
    val profitState by ProfitRepository.state.collectAsState()
    val stationsByAccount = remember(rotation, settings.dfmStations, profitState) {
        rotation.associate { it.id to AccountStore.loadAccountStations(context, it.id) }
    }
    val stations = viewed?.let { stationsByAccount.getValue(it.id) } ?: settings.dfmStations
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
    var manualDisplayOnly by remember { mutableStateOf(false) }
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
            manualDisplayOnly = false
        } else {
            if (!ready) {
                sessionActive = false
                manualDisplayOnly = false
                onShowPreviewChange(false)
            }
            // 运行结束后同步自动识别到的制造台真实等级（Lv.1~3）到首页显示
            val latest = AppSettings.load(context)
            if (latest.dfmStations != settings.dfmStations) {
                onSettingsChange(settings.copy(dfmStations = latest.dfmStations))
            }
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
            manualDisplayOnly = false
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

    // TEMP: 仅开启虚拟副屏并启动目标游戏，不运行任何自动化任务（用于采图/多账号调试）
    suspend fun openDisplayOnly(p: AppProfile) {
        busy = true
        try {
            if (!VirtualScreenClient.state.value.connected) {
                if (!VirtualScreenClient.bind()) return
                var waited = 0L
                while (!VirtualScreenClient.state.value.connected && waited < 3_000L) {
                    delay(150)
                    waited += 150
                }
                if (!VirtualScreenClient.state.value.connected) {
                    Toast.makeText(context, "副屏服务连接超时，请检查 Shizuku", Toast.LENGTH_SHORT).show()
                    return
                }
            }
            if (p.packageName.isNotBlank()) {
                val onMain = withContext(Dispatchers.IO) {
                    VirtualScreenClient.isPackageRunningOnMain(p.packageName)
                }
                if (onMain) {
                    Toast.makeText(context, "游戏正在主屏运行，请先关闭主屏游戏再开副屏", Toast.LENGTH_LONG).show()
                    return
                }
            }
            if (!VirtualScreenClient.state.value.let { it.connected && it.displayId >= 0 }) {
                val cfg = VirtualDisplayConfig.load(context)
                withContext(Dispatchers.IO) {
                    VirtualScreenClient.createDisplay(cfg.width, cfg.height, cfg.densityDpi)
                }
                delay(900)
            }
            if (p.packageName.isNotBlank()) {
                withContext(Dispatchers.IO) { VirtualScreenClient.launchPackage(p.packageName) }
                delay(600)
            }
            manualDisplayOnly = true
            sessionActive = true
            onShowPreviewChange(true)
            Toast.makeText(context, "纯副屏已打开（不执行任务），可在下方预览手动操作并存原图", Toast.LENGTH_SHORT).show()
        } finally {
            busy = false
        }
    }

    // TEMP: 将当前副屏原尺寸无损帧保存为 PNG 到应用专属 captures 目录，便于 adb pull 采图
    fun captureDisplayPng() {
        scope.launch {
            val savedName = withContext(Dispatchers.IO) {
                val dir = java.io.File(context.getExternalFilesDir(null), "captures").apply { mkdirs() }
                val ts = java.text.SimpleDateFormat("HHmmss_SSS", java.util.Locale.US).format(java.util.Date())
                val bmp = VirtualScreenClient.grabLatestBitmap()
                if (bmp != null) {
                    val file = java.io.File(dir, "cap_$ts.png")
                    try {
                        java.io.FileOutputStream(file).use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                        file.name
                    } finally {
                        bmp.recycle()
                    }
                } else {
                    val jpg = VirtualScreenClient.grabFrameForOcr(100) ?: return@withContext null
                    val file = java.io.File(dir, "cap_$ts.jpg")
                    file.writeBytes(jpg)
                    file.name
                }
            }
            val msg = if (savedName != null) "已保存副屏原图：$savedName" else "未获取到副屏画面，请稍后再试"
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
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
        busy -> "正在准备虚拟副屏…"
        manualDisplayOnly && ready -> "纯副屏模式（不执行任务）"
        ready -> "已激活 · 副屏 #${screen.displayId}"
        shizuku.hasShellPower -> "Shizuku 已就绪"
        else -> "Shizuku 未连接"
    }

    val bannerSummary = display?.summary ?: when {
        manualDisplayOnly && ready -> "副屏 #${screen.displayId} 已就绪 · 手动操作中，随时可保存原图"
        !shizuku.hasShellPower -> "前往设置授权 Shizuku 后即可创建后台副屏"
        profile != null && steps.isNotEmpty() ->
            "Shizuku uid=${shizuku.uid} · ${profile.title}（${steps.size} 步 · 阈值 ${(settings.threshold * 100).toInt()}%）" +
                if (!dfmInstalled && !settings.debugMode) " · 未检测到三角洲客户端" else ""
        profile != null -> "「${profile.title}」还没有启用的步骤"
        else -> "正在准备三角洲行动配置…"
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

            if (accounts.accounts.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("切换游戏账号", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        accounts.loginTargets.forEach { account ->
                            val current = account.id == accounts.activeAccountId
                            LspChip(
                                text = account.displayName,
                                subtitle = if (current) "上次登录 · 点此核对" else "点击切换",
                                selected = current,
                                enabled = !busy && !switchLocked && profile != null,
                                onClick = {
                                    if (!shizuku.hasShellPower) showShizukuGuide = true
                                    else if (profile != null) AutomationRunner.switchOnly(context, profile, account.id)
                                },
                            )
                        }
                    }
                    Text("只切换登录，不领取、不制造，不改变轮换名单。", fontSize = 11.sp, color = c.onSurfaceVariant)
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
                        if (!auto.needsUser) LspButton(
                            text = "跳过此步",
                            kind = LspButtonKind.OUTLINED,
                            height = 42.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(0.95f),
                            onClick = { AutomationRunner.skipCurrentStep() },
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                } else if (auto.running && auto.taskId != AutomationRunner.SWITCH_ONLY) {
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
                } else if (ready && manualDisplayOnly) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LspButton(
                            text = "保存当前副屏原图",
                            kind = LspButtonKind.TONAL,
                            height = 40.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(1f),
                            onClick = { captureDisplayPng() },
                        )
                        LspButton(
                            text = if (showPreview) "收起预览" else "展开预览",
                            kind = LspButtonKind.OUTLINED,
                            height = 40.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(0.75f),
                            onClick = { onShowPreviewChange(!showPreview) },
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                } else if (ready && (auto.finished || sessionActive) && auto.taskId != AutomationRunner.SWITCH_ONLY) {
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
                    accounts.missingTarget -> false
                    else -> steps.isNotEmpty() && shizuku.hasShellPower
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
                                        manualDisplayOnly = false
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
                            } else null,
                        )
                        .clip(RoundedCornerShape(12.dp))
                        .background(actionBg.copy(alpha = if (canPress) 1f else 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            busy -> "正在准备…"
                            sessionOn -> "停止并关闭副屏"
                            accounts.missingTarget -> "请在多号轮换中勾选账号"
                            rotation.size == 1 -> "开始执行「${rotation.single().displayName}」"
                            viewed != null -> "开始轮换（${rotation.size} 个账号）"
                            else -> "开始运行"
                        },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = actionFg,
                    )
                }

                // TEMP: 临时入口——仅开副屏不跑任务，方便手动切换账号与采图
                if (!sessionOn) {
                    Spacer(Modifier.height(8.dp))
                    val canOpenOnly = !busy && shizuku.hasShellPower && profile != null
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .lspPressBounce(
                                enabled = canOpenOnly,
                                pressedScale = 0.97f,
                                onClick = if (canOpenOnly) {
                                    {
                                        scope.launch {
                                            val p = profile ?: return@launch
                                            openDisplayOnly(p)
                                        }
                                    }
                                } else null,
                            )
                            .clip(RoundedCornerShape(10.dp))
                            .background(bannerFg.copy(alpha = if (canOpenOnly) 0.14f else 0.06f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "仅开副屏（不执行任务 · 采图用）",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = bannerFg.copy(alpha = if (canOpenOnly) 0.95f else 0.45f),
                        )
                    }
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
                    Text("本轮统计", fontSize = 12.sp, color = c.onSurfaceVariant)
                    Text("${auto.tapCount} 次点击", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                    Text(
                        "共 ${steps.size} 条启用步骤",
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
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "悬浮窗",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        if (OverlayPanel.canShow(context)) {
                                            OverlayPanel.show(context, startExpanded = ready)
                                            Toast.makeText(context, "已启动悬浮窗", Toast.LENGTH_SHORT).show()
                                        } else {
                                            openOverlayPermissionSettings(context)
                                            Toast.makeText(context, "请先授予悬浮窗权限", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                            if (ready) {
                                Text(
                                    if (showPreview) "收起" else "预览",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = c.primary,
                                )
                            }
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
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            LspBadge(
                                text = "存原图",
                                bg = c.primaryContainer,
                                fg = c.onPrimaryContainer,
                                onClick = { captureDisplayPng() },
                            )
                            LspBadge(
                                text = "收起",
                                bg = c.surfaceVariant,
                                fg = c.onSurfaceVariant,
                                onClick = { onShowPreviewChange(false) },
                            )
                        }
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
                        rotation.forEach { account ->
                            val enabled = stationsByAccount.getValue(account.id).filter { it.enabled }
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
                                onClick = { viewedId = account.id },
                            )
                        }
                    }
                    Text("正在编辑「${viewed.displayName}」的制造配置。切换登录请点首页上方的账号。",
                        fontSize = 11.sp, color = c.onSurfaceVariant)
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
                    val badgeLabel = when {
                        st.autoProfit && activeItem.isNotBlank() -> "自动最赚：$activeItem ›"
                        st.autoProfit -> "自动最赚 ›"
                        activeItem.isNotBlank() -> "续造：$activeItem ›"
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
                                    remainText.first,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (remainText.second) c.primary else c.onSurfaceVariant,
                                )
                            } else {
                                val topProfit = ranked.firstOrNull { it.name.equals(activeItem, ignoreCase = true) }
                                if (topProfit != null && activeItem.isNotBlank()) {
                                    Text(
                                        "约 ${topProfit.profitPerHour}/时 · 耗时 ${topProfit.periodText}",
                                        fontSize = 11.sp,
                                        color = c.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        LspBadge(
                            text = badgeLabel,
                            bg = if (activeItem.isBlank()) c.surfaceVariant else c.primaryContainer,
                            fg = if (activeItem.isBlank()) c.onSurfaceVariant else c.onPrimaryContainer,
                            onClick = if (!switchLocked) ({ editingStation = st }) else null,
                        )
                    }
                }
                LspDivider()
                LspSwitchRow(
                    title = if (viewed == null) "材料不足时自动购买补齐" else "材料不足时自动购买补齐（所有账号）",
                    summary = if (settings.autoBuyMaterials) "开启后缺材料将自动点击补齐，请注意哈夫币余额" else "关闭时遇到缺材料将跳过当前台子并发通知提醒",
                    checked = settings.autoBuyMaterials,
                    enabled = !switchLocked,
                    onCheckedChange = { onSettingsChange(settings.copy(autoBuyMaterials = it)) },
                )
            }

            // ── ④ 执行动态（有记录时展示） ──
            if (auto.topBrief.isNotBlank() || auto.history.isNotEmpty() || auto.running) {
                LspCard {
                    Text("运行动态", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                    if (auto.detail.isNotBlank()) {
                        Text(display?.summary ?: auto.detail, fontSize = 12.sp, color = c.onSurfaceVariant)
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
