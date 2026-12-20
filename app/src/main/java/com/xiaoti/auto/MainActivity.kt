package com.xiaoti.auto

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import com.xiaoti.auto.account.AccountStore
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.EventPopupTemplate
import com.xiaoti.auto.automation.HarvestScheduler
import com.xiaoti.auto.automation.RunLog
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.rules.SingleAppPack
import com.xiaoti.auto.rules.TemplateMatcher
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.settings.PrefsCompat
import com.xiaoti.auto.settings.UpdateChecker
import com.xiaoti.auto.shizuku.ShizukuGate
import com.xiaoti.auto.ui.LogPage
import com.xiaoti.auto.ui.LspBottomBar
import com.xiaoti.auto.ui.LspChip
import com.xiaoti.auto.ui.LspDialog
import com.xiaoti.auto.ui.LspNavItem
import com.xiaoti.auto.ui.LspTheme
import com.xiaoti.auto.ui.LspThemeProvider
import com.xiaoti.auto.ui.OverlayPanel
import com.xiaoti.auto.ui.RunPage
import com.xiaoti.auto.ui.SettingsPage
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

class MainActivity : ComponentActivity() {

    private val askNotify =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.i("XiaoTi-Main", if (granted) "通知权限已给" else "通知权限被拒，卡住时只能看日志")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HarvestScheduler.migrateInterval(this)
        HarvestScheduler.ensureAlarmRegistered(this)
        enableEdgeToEdge()
        ShizukuGate.init()
        AccountStore.init(applicationContext)
        EventPopupTemplate.init(applicationContext)
        VirtualScreenClient.init(applicationContext)
        Thread({ TemplateMatcher.init(applicationContext) }, "opencv-init").start()

        if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)

        setContent {
            AppRoot(window)
        }
    }

    override fun onDestroy() {
        ShizukuGate.release()
        Log.i("XiaoTi-Main", "MainActivity 销毁")
        super.onDestroy()
    }
}

/** 极简 3-Tab 导航：启动 / 日志 / 设置 */
private enum class Tab(val label: String, val icon: ImageVector) {
    HOME("启动", Icons.Filled.PlayArrow),
    LOGS("日志", Icons.Filled.Info),
    SETTINGS("设置", Icons.Filled.Settings),
}

@Composable
private fun AppRoot(window: android.view.Window) {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(AppSettings.load(context)) }
    androidx.compose.runtime.DisposableEffect(context) {
        val unsubscribe = AppSettings.observeSchedule(context) { settings = AppSettings.load(context) }
        onDispose { unsubscribe() }
    }
    val miuixMode = when (settings.themeMode) {
        AppSettings.ThemeMode.SYSTEM -> ColorSchemeMode.System
        AppSettings.ThemeMode.LIGHT -> ColorSchemeMode.Light
        AppSettings.ThemeMode.DARK -> ColorSchemeMode.Dark
    }
    val controller = remember(miuixMode) { ThemeController(miuixMode) }

    MiuixTheme(controller = controller) {
        LspThemeProvider(
            style = settings.uiStyle,
            themeMode = settings.themeMode,
            accentColor = settings.accentColor,
        ) {
            // 系统主题和应用主题可以不同，系统栏图标应跟随当前页面的实际底色。
            val dark = LspTheme.colors.isDark
            val view = androidx.compose.ui.platform.LocalView.current
            androidx.compose.runtime.SideEffect {
                val bars = androidx.core.view.WindowCompat.getInsetsController(window, view)
                bars.isAppearanceLightStatusBars = !dark
                bars.isAppearanceLightNavigationBars = !dark
            }
            App(
                settings = settings,
                onSettingsUpdated = { next ->
                    val logChanged = next.runLog != settings.runLog
                    settings = next
                    AppSettings.save(context, next)
                    if (logChanged) RunLog.setEnabled(context, next.runLog)
                    OverlayPanel.refreshTheme()
                },
            )
        }
    }
}

@Composable
private fun App(
    settings: AppSettings.Snapshot,
    onSettingsUpdated: (AppSettings.Snapshot) -> Unit,
) {
    val context = LocalContext.current
    val c = LspTheme.colors

    val shizuku by ShizukuGate.status.collectAsState()
    val screen by VirtualScreenClient.state.collectAsState()

    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var visitedTabs by remember { mutableStateOf(setOf(Tab.HOME)) }
    LaunchedEffect(tab) {
        if (tab !in visitedTabs) visitedTabs = visitedTabs + tab
    }

    var apps by remember { mutableStateOf(AppStore.loadAll(context)) }

    // 启动时按内置底包版本号自动无感同步最新规则（升级 APK 无需手动恢复）
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val prefs = PrefsCompat.open(context, "xiaoti_settings", "settings")
            val appliedVer = prefs.getInt("builtin_pack_ver", 0)
            val all = AppStore.loadAll(context)
            val dfm = all.firstOrNull { it.packageName == DFM_PACKAGE }
            if (dfm == null || dfm.stepTotal == 0 || appliedVer < BUILTIN_PACK_VERSION) {
                val builtIn = SingleAppPack.importFromAssets(context).getOrNull()?.profile
                val profileToSave = builtIn ?: AppProfile(packageName = DFM_PACKAGE, appName = "三角洲行动")
                prefs.edit().putInt("builtin_pack_ver", BUILTIN_PACK_VERSION).apply()
                AppStore.upsert(context, profileToSave)
            } else {
                all
            }
        }
    }

    var catchUpCountdown by remember { mutableStateOf(0) }
    val catchUpScope = androidx.compose.runtime.rememberCoroutineScope()
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current

    fun checkCatchUp() {
        if (catchUpCountdown <= 0 && HarvestScheduler.isOverdueNeedCatchUp(context)) {
            catchUpCountdown = 5
        }
    }

    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                if (intent?.action == android.content.Intent.ACTION_USER_PRESENT) checkCatchUp()
            }
        }
        val filter = android.content.IntentFilter(android.content.Intent.ACTION_USER_PRESENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_RESUME) checkCatchUp()
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            lifecycleOwner.lifecycle.removeObserver(obs)
        }
    }

    fun launchCatchUpNow() {
        if (!HarvestScheduler.consumeDue(context)) return
        val target = apps.firstOrNull { it.packageName == DFM_PACKAGE } ?: apps.firstOrNull() ?: return
        catchUpScope.launch {
            ShizukuGate.refresh()
            if (!ShizukuGate.status.value.hasShellPower) {
                RunLog.record(RunLog.Kind.SYS, text = "补跑取消：Shizuku 尚未就绪")
                return@launch
            }
            if (!VirtualScreenClient.state.value.connected) {
                VirtualScreenClient.bind()
                var waited = 0L
                while (!VirtualScreenClient.state.value.connected && waited < 5_000L) {
                    delay(200)
                    waited += 200
                }
            }
            if (!VirtualScreenClient.state.value.connected) {
                RunLog.record(RunLog.Kind.SYS, text = "补跑取消：副屏服务 5 秒内未连接")
                return@launch
            }
            val mainMode = AppSettings.load(context).isMainDisplayMode
            val st = VirtualScreenClient.state.value
            if (!(st.connected && st.displayId >= 0 && st.isMainDisplay == mainMode)) {
                VirtualScreenClient.prepareForRun(context)
                delay(if (mainMode) 350 else 800)
            }
            VirtualScreenClient.launchPackage(target.packageName)
            delay(900)
            AutomationRunner.start(
                catchUpScope,
                target.copy(threshold = settings.threshold),
                context,
                settings.frameTimeout,
                settings.maxRetry,
            )
        }
    }

    LaunchedEffect(catchUpCountdown) {
        if (catchUpCountdown > 0) {
            delay(1000)
            if (catchUpCountdown == 1) {
                catchUpCountdown = 0
                launchCatchUpNow()
            } else {
                catchUpCountdown--
            }
        }
    }

    var replayOnboarding by rememberSaveable { mutableStateOf(false) }
    var replayDisclaimer by rememberSaveable { mutableStateOf(false) }
    var showPreview by rememberSaveable { mutableStateOf(false) }

    val showDisclaimer = !settings.disclaimerAccepted || replayDisclaimer
    val showOnboarding = !showDisclaimer && (!settings.onboardingDone || replayOnboarding)

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { RunLog.init(context, settings.runLog) }
        if (settings.panel == AppSettings.Panel.ALWAYS && OverlayPanel.canShow(context)) {
            OverlayPanel.show(context)
        }
    }

    val current: AppProfile? = apps.firstOrNull { it.packageName == DFM_PACKAGE } ?: apps.firstOrNull()
    val tabs = Tab.entries

    LaunchedEffect(shizuku.state) {
        if (shizuku.state == ShizukuGate.State.READY) {
            VirtualScreenClient.bind()
        }
    }

    val availableUpdate by UpdateChecker.availableUpdate.collectAsState()

    LaunchedEffect(Unit) {
        delay(1500)
        UpdateChecker.checkSilentlyOnce(context)
    }

    BackHandler(enabled = tab != Tab.HOME) {
        tab = Tab.HOME
    }

    Box(modifier = Modifier.fillMaxSize().background(c.background)) {
        run {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    KeepAliveTabSlot(active = tab == Tab.HOME, mounted = Tab.HOME in visitedTabs, index = Tab.HOME.ordinal, selectedIndex = tab.ordinal) {
                        val auto by AutomationRunner.state.collectAsState()
                        RunPage(
                            modifier = Modifier.fillMaxSize().statusBarsPadding(),
                            shizuku = shizuku,
                            screen = screen,
                            auto = auto,
                            profile = current,
                            settings = settings,
                            onSettingsChange = onSettingsUpdated,
                            onOpenSettings = { tab = Tab.SETTINGS },
                            showPreview = showPreview,
                            onShowPreviewChange = { showPreview = it },
                        )
                    }

                    KeepAliveTabSlot(active = tab == Tab.LOGS, mounted = Tab.LOGS in visitedTabs, index = Tab.LOGS.ordinal, selectedIndex = tab.ordinal) {
                        LogPage(
                            modifier = Modifier.fillMaxSize().statusBarsPadding(),
                            enabled = settings.runLog,
                        )
                    }

                    KeepAliveTabSlot(active = tab == Tab.SETTINGS, mounted = Tab.SETTINGS in visitedTabs, index = Tab.SETTINGS.ordinal, selectedIndex = tab.ordinal) {
                        SettingsPage(
                            modifier = Modifier.fillMaxSize().statusBarsPadding(),
                            settings = settings,
                            onSettingsChange = onSettingsUpdated,
                            shizuku = shizuku,
                            onOpenOnboarding = { replayOnboarding = true },
                            onOpenDisclaimer = { replayDisclaimer = true },
                        )
                    }
                }

                LspBottomBar(
                    items = tabs.map { LspNavItem(it.label, it.icon) },
                    selectedIndex = tab.ordinal,
                    onSelect = { tab = tabs[it] },
                )
            }
        }

        availableUpdate?.let { info ->
            LspDialog(onDismissRequest = { UpdateChecker.dismissPrompt() }) {
                Text(
                    "发现新版本 ${info.latestVersion}",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = c.onSurface,
                )
                Text(
                    "当前版本 ${info.currentVersion} · 可从 GitHub Releases 下载更新",
                    fontSize = 12.sp,
                    color = c.onSurfaceVariant,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        info.notes,
                        fontSize = 13.sp,
                        color = c.onSurface,
                        lineHeight = 19.sp,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LspChip(
                        text = "稍后再说",
                        selected = false,
                        modifier = Modifier.weight(1f),
                        onClick = { UpdateChecker.dismissPrompt() },
                    )
                    LspChip(
                        text = "前往下载",
                        selected = true,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            UpdateChecker.dismissPrompt()
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                            }
                        },
                    )
                }
            }
        }

        // 新手引导与风险告知：以覆盖层形式滑入/淡出，切换时有连贯过渡
        androidx.compose.animation.AnimatedVisibility(
            visible = showOnboarding,
            enter = fadeIn(tween(260)) + slideInHorizontally(tween(300)) { it / 4 },
            exit = fadeOut(tween(240)) + slideOutHorizontally(tween(280)) { -it / 4 },
            modifier = Modifier.zIndex(5f),
        ) {
            com.xiaoti.auto.ui.OnboardingScreen(
                shizuku = shizuku,
                settings = settings,
                onSettingsChange = onSettingsUpdated,
                onFinish = {
                    replayOnboarding = false
                    if (!settings.onboardingDone) onSettingsUpdated(settings.copy(onboardingDone = true))
                },
            )
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = showDisclaimer,
            enter = fadeIn(tween(260)),
            exit = fadeOut(tween(260)) + slideOutHorizontally(tween(300)) { -it / 4 },
            modifier = Modifier.zIndex(6f),
        ) {
            com.xiaoti.auto.ui.DisclaimerScreen(
                onAccept = {
                    replayDisclaimer = false
                    if (!settings.disclaimerAccepted) onSettingsUpdated(settings.copy(disclaimerAccepted = true))
                },
                onDecline = {
                    if (replayDisclaimer) replayDisclaimer = false
                    else (context as? ComponentActivity)?.finish()
                },
            )
        }
    }

    if (catchUpCountdown > 0) {
        com.xiaoti.auto.ui.LspConfirmDialog(
            title = "检测到漏跑的定时收菜",
            message = "刚才可能因锁屏未能按时启动收菜，将在 $catchUpCountdown 秒后自动在副屏补跑。",
            confirmText = "立即开始",
            cancelText = "取消本次",
            onConfirm = {
                catchUpCountdown = 0
                launchCatchUpNow()
            },
            onDismiss = {
                catchUpCountdown = 0
                HarvestScheduler.consumeDue(context)
            },
        )
    }
}

@Composable
private fun KeepAliveTabSlot(
    active: Boolean,
    mounted: Boolean,
    index: Int = 0,
    selectedIndex: Int = 0,
    content: @Composable () -> Unit,
) {
    if (!mounted) return
    val alpha by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = 240),
        label = "tabAlpha",
    )
    // 切 Tab 时按方向轻微横移：往右的 Tab 从右侧滑入，往左的从左侧滑入
    val offsetFraction by animateFloatAsState(
        targetValue = when {
            active -> 0f
            index < selectedIndex -> -0.08f
            else -> 0.08f
        },
        animationSpec = tween(durationMillis = 260),
        label = "tabOffset",
    )
    Box(
        modifier = Modifier
            .zIndex(if (active) 1f else 0f)
            .layout { measurable, constraints ->
                if (!active && alpha <= 0.01f) {
                    layout(0, 0) {}
                } else {
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) {
                        placeable.place(0, 0)
                    }
                }
            }
            .graphicsLayer {
                this.alpha = alpha
                translationX = size.width * offsetFraction
            },
    ) {
        content()
    }
}

private const val DFM_PACKAGE = "com.tencent.tmgp.dfm"
private const val BUILTIN_PACK_VERSION = 308
