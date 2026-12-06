package com.xiaoti.auto

import android.Manifest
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.xiaoti.auto.analyze.Analyzer
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.RunLog
import com.xiaoti.auto.automation.TeachRecorder
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.rules.ProgressStore
import com.xiaoti.auto.rules.RunTargetStore
import com.xiaoti.auto.rules.TemplateMatcher
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.shizuku.ShizukuGate
import com.xiaoti.auto.ui.AppPickerDialog
import com.xiaoti.auto.ui.LogPage
import com.xiaoti.auto.ui.LspBottomBar
import com.xiaoti.auto.ui.LspNavItem
import com.xiaoti.auto.ui.LspTheme
import com.xiaoti.auto.ui.LspThemeProvider
import com.xiaoti.auto.ui.OverlayPanel
import com.xiaoti.auto.ui.RulesNav
import com.xiaoti.auto.ui.RulesPage
import com.xiaoti.auto.ui.RunPage
import com.xiaoti.auto.ui.SettingsPage
import com.xiaoti.auto.ui.TeachReviewDialog
import com.xiaoti.auto.ui.loadAppsForPicker
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import com.xiaoti.auto.virtual.VirtualScreenClient
import com.xiaoti.auto.vision.CaptureBridge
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
        enableEdgeToEdge()
        ShizukuGate.init()
        VirtualScreenClient.init(applicationContext)
        Thread({ TemplateMatcher.init(applicationContext) }, "opencv-init").start()

        if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)

        setContent {
            AppRoot()
        }
    }

    override fun onDestroy() {
        ShizukuGate.release()
        Log.i("XiaoTi-Main", "MainActivity 销毁")
        super.onDestroy()
    }
}

/** 对标 LSPosed 4-Tab 清晰结构：首页 / 步骤 / 日志 / 设置；实验室与诊断收进设置 → 开发者选项 */
private enum class Tab(val label: String, val icon: ImageVector) {
    HOME("首页", Icons.Filled.Home),
    TASKS("步骤", Icons.Filled.List),
    LOGS("日志", Icons.Filled.Info),
    SETTINGS("设置", Icons.Filled.Settings),
}

private val RulesNavSaver: Saver<RulesNav, Any> = listSaver(
    save = { nav ->
        when (nav) {
            is RulesNav.Apps -> listOf("apps")
            is RulesNav.Rules -> listOf("rules", nav.packageName)
        }
    },
    restore = { back ->
        @Suppress("UNCHECKED_CAST")
        val list = back as List<String>
        when (list.firstOrNull()) {
            "rules" -> RulesNav.Rules(list.getOrElse(1) { "" })
            else -> RulesNav.Apps
        }
    },
)

@Composable
private fun AppRoot() {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(AppSettings.load(context)) }
    val miuixMode = when (settings.themeMode) {
        AppSettings.ThemeMode.SYSTEM -> ColorSchemeMode.System
        AppSettings.ThemeMode.LIGHT -> ColorSchemeMode.Light
        AppSettings.ThemeMode.DARK -> ColorSchemeMode.Dark
    }
    val controller = remember(miuixMode) { ThemeController(miuixMode) }

    MiuixTheme(controller = controller) {
        LspThemeProvider(style = settings.uiStyle, themeMode = settings.themeMode) {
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
    val appsVersion by CaptureBridge.appsVersion.collectAsState()
    val teachState by TeachRecorder.state.collectAsState()

    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var visitedTabs by remember { mutableStateOf(setOf(Tab.HOME)) }
    LaunchedEffect(tab) {
        if (tab !in visitedTabs) visitedTabs = visitedTabs + tab
    }

    var apps by remember { mutableStateOf(AppStore.loadAll(context)) }
    LaunchedEffect(appsVersion) {
        if (appsVersion > 0) {
            apps = withContext(Dispatchers.IO) { AppStore.loadAll(context) }
        }
    }

    var activePkg by rememberSaveable {
        val saved = RunTargetStore.load(context)
        mutableStateOf(
            if (apps.any { it.packageName == saved }) saved
            else apps.firstOrNull()?.packageName.orEmpty(),
        )
    }
    var rulesNav by rememberSaveable(stateSaver = RulesNavSaver) { mutableStateOf<RulesNav>(RulesNav.Apps) }
    var showPreview by rememberSaveable { mutableStateOf(false) }
    var pickingApp by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { RunLog.init(context, settings.runLog) }
        if (settings.panel == AppSettings.Panel.ALWAYS && OverlayPanel.canShow(context)) {
            OverlayPanel.show(context)
        }
    }

    val ready = screen.connected && screen.displayId >= 0
    val current: AppProfile? = apps.firstOrNull { it.packageName == activePkg } ?: apps.firstOrNull()
    val tabs = Tab.entries

    fun saveApp(profile: AppProfile) {
        val keep = activePkg.isNotBlank() && apps.any { it.packageName == activePkg }
        apps = AppStore.upsert(context, profile)
        if (!keep) activePkg = profile.packageName
    }

    fun selectApp(pkg: String) {
        if (pkg == activePkg) return
        if (apps.none { it.packageName == pkg }) return
        if (AutomationRunner.isRunning()) return
        AutomationRunner.reset()
        activePkg = pkg
    }

    fun deleteApp(pkg: String) {
        apps.firstOrNull { it.packageName == pkg }?.tasks
            ?.flatMap { it.rules }
            ?.forEach {
                com.xiaoti.auto.rules.TemplateStore.delete(context, it.id)
                TemplateMatcher.invalidate(it.id)
            }
        apps = AppStore.remove(context, pkg)
        ProgressStore.clear(context, pkg)
        if (activePkg == pkg) activePkg = apps.firstOrNull()?.packageName.orEmpty()
    }

    LaunchedEffect(shizuku.state) {
        if (shizuku.state == ShizukuGate.State.READY) {
            // 仅连接后台服务，不自动创建空副屏；实际运行或点击快捷工具时再按需创建
            VirtualScreenClient.bind()
        }
    }

    LaunchedEffect(activePkg) {
        if (activePkg.isNotBlank()) RunTargetStore.save(context, activePkg)
    }

    BackHandler(enabled = tab != Tab.HOME || rulesNav != RulesNav.Apps) {
        when {
            tab == Tab.TASKS && rulesNav is RulesNav.Rules -> rulesNav = RulesNav.Apps
            tab != Tab.HOME -> tab = Tab.HOME
            else -> rulesNav = RulesNav.Apps
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(c.background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                KeepAliveTabSlot(active = tab == Tab.HOME, mounted = Tab.HOME in visitedTabs) {
                    val analysis by Analyzer.state.collectAsState()
                    val auto by AutomationRunner.state.collectAsState()
                    RunPage(
                        modifier = Modifier.fillMaxSize().statusBarsPadding(),
                        shizuku = shizuku,
                        screen = screen,
                        analysis = analysis,
                        auto = auto,
                        profile = current,
                        settings = settings,
                        onSettingsChange = onSettingsUpdated,
                        onEditRules = { rulesNav = RulesNav.Apps; tab = Tab.TASKS },
                        onOpenSettings = { tab = Tab.SETTINGS },
                        showPreview = showPreview,
                        onShowPreviewChange = { showPreview = it },
                        apps = apps,
                        onSelectApp = { selectApp(it) },
                        onManageApp = { pkg -> rulesNav = RulesNav.Rules(pkg); tab = Tab.TASKS },
                    )
                }

                KeepAliveTabSlot(active = tab == Tab.TASKS, mounted = Tab.TASKS in visitedTabs) {
                    val analysis by Analyzer.state.collectAsState()
                    val auto by AutomationRunner.state.collectAsState()
                    RulesPage(
                        modifier = Modifier.fillMaxSize().statusBarsPadding(),
                        apps = apps,
                        nav = rulesNav,
                        onNav = { rulesNav = it },
                        auto = auto,
                        analysis = analysis,
                        globalThreshold = settings.threshold,
                        debugMode = settings.debugMode,
                        onChange = { saveApp(it) },
                        onDelete = { deleteApp(it) },
                        onAddApp = { pickingApp = true },
                    )
                }

                KeepAliveTabSlot(active = tab == Tab.LOGS, mounted = Tab.LOGS in visitedTabs) {
                    LogPage(
                        modifier = Modifier.fillMaxSize().statusBarsPadding(),
                        enabled = settings.runLog,
                    )
                }

                KeepAliveTabSlot(active = tab == Tab.SETTINGS, mounted = Tab.SETTINGS in visitedTabs) {
                    SettingsPage(
                        modifier = Modifier.fillMaxSize().statusBarsPadding(),
                        settings = settings,
                        onSettingsChange = onSettingsUpdated,
                        shizuku = shizuku,
                        apps = apps,
                        onImportApps = { imported ->
                            if (imported.isNotEmpty()) {
                                val merged = apps.toMutableList()
                                imported.forEach { p ->
                                    val i = merged.indexOfFirst { it.packageName == p.packageName }
                                    if (i >= 0) merged[i] = p else merged.add(p)
                                }
                                apps = AppStore.saveAndReturn(context, merged)
                                if (activePkg.isBlank()) activePkg = imported.first().packageName
                            }
                        },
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

    if (teachState.mode == TeachRecorder.Mode.REVIEWING) {
        TeachReviewDialog(
            state = teachState,
            apps = apps,
            activePkg = activePkg,
            onSaved = { pkg ->
                apps = AppStore.loadAll(context)
                rulesNav = RulesNav.Rules(pkg)
                tab = Tab.TASKS
            },
            onDismiss = { TeachRecorder.cancel() },
        )
    }

    if (pickingApp) {
        var pool by remember { mutableStateOf<List<com.xiaoti.auto.ui.AppEntry>>(emptyList()) }
        var loaded by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            pool = loadAppsForPicker(context)
            loaded = true
        }
        if (loaded) {
            AppPickerDialog(
                apps = pool,
                onDismiss = { pickingApp = false },
                onPick = { entry ->
                    pickingApp = false
                    val existing = apps.firstOrNull { it.packageName == entry.packageName }
                    if (existing != null) {
                        if (existing.appName != entry.label && entry.label.isNotBlank()) {
                            saveApp(existing.copy(appName = entry.label))
                        }
                    } else {
                        saveApp(AppProfile(packageName = entry.packageName, appName = entry.label))
                    }
                    rulesNav = RulesNav.Rules(entry.packageName)
                },
            )
        }
    }
}

@Composable
private fun KeepAliveTabSlot(
    active: Boolean,
    mounted: Boolean,
    content: @Composable () -> Unit,
) {
    if (!mounted) return
    val alpha by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = 150),
        label = "tabAlpha",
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
            .graphicsLayer { this.alpha = alpha },
    ) {
        content()
    }
}
