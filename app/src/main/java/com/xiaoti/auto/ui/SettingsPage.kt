package com.xiaoti.auto.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.R
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.rules.ProgressStore
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.shizuku.ShizukuGate
import com.xiaoti.auto.virtual.VirtualDisplayConfig
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text

private enum class SPage(val title: String) {
    ROOT("设置"),
    RUN("运行参数"),
    SCREEN("副屏尺寸与方向"),
    PERM("权限与 Shizuku"),
    ABOUT("关于小替"),
}

/**
 * 设置页（严格参考 LSPosed prefs.xml 清晰分组，零散入口全部归位）：
 * 1. 外观与界面（Material You / 澎湃极简风切换 + 深浅色）
 * 2. 运行与副屏（统一识别阈值、重试/超时、竖横屏安全 DPI）
 * 3. 悬浮窗与截屏（三档显示模式 + 默认截屏目标）
 * 4. 备份与数据（导出、覆盖预览二次确认导入、重置执行进度二次确认）
 * 5. 开发者选项（默认关闭；开启后才出现「识图实验室」和「高级设备诊断」）
 * 6. 关于（权限状态与版本）
 */
@Composable
fun SettingsPage(
    modifier: Modifier = Modifier,
    settings: AppSettings.Snapshot,
    onSettingsChange: (AppSettings.Snapshot) -> Unit,
    shizuku: ShizukuGate.Status = ShizukuGate.Status(),
    apps: List<AppProfile> = emptyList(),
    onImportApps: (List<AppProfile>) -> Unit = {},
) {
    val context = LocalContext.current
    var page by remember { mutableStateOf(SPage.ROOT) }
    var toast by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var pendingImportApps by remember { mutableStateOf<List<AppProfile>?>(null) }
    var confirmResetProgress by remember { mutableStateOf(false) }
    var display by remember { mutableStateOf(VirtualDisplayConfig.load(context)) }

    BackHandler(enabled = page != SPage.ROOT) { page = SPage.ROOT }

    Column(modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AnimatedContent(
            targetState = page,
            modifier = Modifier.fillMaxWidth(),
            transitionSpec = {
                val dir = if (targetState != SPage.ROOT) 1 else -1
                (slideInHorizontally(tween(220)) { w -> dir * w / 6 } + fadeIn(tween(180)))
                    .togetherWith(slideOutHorizontally(tween(160)) { w -> -dir * w / 8 } + fadeOut(tween(130)))
            },
            label = "settingsNav",
        ) { p ->
            Column(modifier = Modifier.fillMaxWidth()) {
                when (p) {
                    SPage.ROOT -> RootSettings(
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        shizuku = shizuku,
                        context = context,
                        display = display,
                        apps = apps,
                        toast = toast,
                        onGo = { page = it },
                        onImport = { importing = true },
                        onExport = {
                            copyToClipboard(context, AppStore.exportJson(apps))
                            Toast.makeText(
                                context,
                                "已复制 ${apps.size} 个应用 / ${apps.sumOf { it.stepTotal }} 条步骤到剪贴板",
                                Toast.LENGTH_LONG,
                            ).show()
                        },
                        onClearProgress = { confirmResetProgress = true },
                    )

                    SPage.RUN -> {
                        LspTopBar(title = SPage.RUN.title, navigationIcon = Icons.Filled.ArrowBack, onNavigationClick = { page = SPage.ROOT })
                        RunSettingsSubPage(settings, onSettingsChange)
                    }

                    SPage.SCREEN -> {
                        LspTopBar(title = SPage.SCREEN.title, navigationIcon = Icons.Filled.ArrowBack, onNavigationClick = { page = SPage.ROOT })
                        ScreenSettingsSubPage(
                            context = context,
                            display = display,
                            toast = toast,
                            onUpdated = { cfg, msg ->
                                display = cfg
                                toast = msg
                            },
                        )
                    }

                    SPage.PERM -> {
                        LspTopBar(title = SPage.PERM.title, navigationIcon = Icons.Filled.ArrowBack, onNavigationClick = { page = SPage.ROOT })
                        PermSettingsSubPage(context, shizuku)
                    }

                    SPage.ABOUT -> {
                        LspTopBar(title = SPage.ABOUT.title, navigationIcon = Icons.Filled.ArrowBack, onNavigationClick = { page = SPage.ROOT })
                        AboutSettingsSubPage(context)
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (importing) {
        ImportRulesDialog(
            existingApps = apps,
            onDismiss = { importing = false },
            onProceed = { parsed ->
                importing = false
                val conflicts = parsed.filter { imp -> apps.any { it.packageName == imp.packageName } }
                if (conflicts.isNotEmpty()) {
                    pendingImportApps = parsed
                } else {
                    onImportApps(parsed)
                    toast = "已导入 ${parsed.size} 个应用的规则"
                }
            },
        )
    }

    pendingImportApps?.let { parsed ->
        val conflictNames = parsed
            .filter { imp -> apps.any { it.packageName == imp.packageName } }
            .joinToString("、") { it.title }
        LspConfirmDialog(
            title = "确认覆盖已有规则？",
            message = "以下应用已存在配置，导入将整份覆盖它们的步骤（其他应用不受影响）：\n$conflictNames",
            confirmText = "确认覆盖并导入",
            onConfirm = {
                pendingImportApps = null
                onImportApps(parsed)
                toast = "已导入并更新 ${parsed.size} 个应用的规则"
            },
            onDismiss = { pendingImportApps = null },
        )
    }

    if (confirmResetProgress) {
        LspConfirmDialog(
            title = "重置所有执行进度？",
            message = "会清掉所有应用的「上次跑到第几步」断点记录，下次从第 1 步重新开始。步骤规则本身不会被删除。",
            confirmText = "确认重置",
            onConfirm = {
                confirmResetProgress = false
                apps.forEach { ProgressStore.clear(context, it.packageName) }
                toast = "已重置全部执行进度"
            },
            onDismiss = { confirmResetProgress = false },
        )
    }
}

@Composable
private fun RootSettings(
    settings: AppSettings.Snapshot,
    onSettingsChange: (AppSettings.Snapshot) -> Unit,
    shizuku: ShizukuGate.Status,
    context: Context,
    display: VirtualDisplayConfig,
    apps: List<AppProfile>,
    toast: String,
    onGo: (SPage) -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit,
    onClearProgress: () -> Unit,
) {
    val c = LspTheme.colors
    val canOverlay = rememberOverlayPermission()
    var pendingPanelMode by remember { mutableStateOf<AppSettings.Panel?>(null) }

    // 从系统悬浮窗授权页回来并已授权时，自动完成之前点击的悬浮球显示模式切换！
    LaunchedEffect(canOverlay, pendingPanelMode) {
        val target = pendingPanelMode
        if (canOverlay && target != null) {
            pendingPanelMode = null
            onSettingsChange(settings.copy(panel = target))
            when (target) {
                AppSettings.Panel.ALWAYS -> OverlayPanel.show(context)
                AppSettings.Panel.IN_APP -> OverlayPanel.hide()
                AppSettings.Panel.OVERLAY -> if (AutomationRunner.isRunning()) OverlayPanel.show(context) else OverlayPanel.hide()
            }
            Toast.makeText(context, "悬浮窗权限已生效，已切换为「${target.label}」", Toast.LENGTH_SHORT).show()
        }
    }

    LspTopBar(
        title = "设置",
        actions = {
            LspBadge(
                text = if (shizuku.hasShellPower) "已就绪" else "未就绪",
                bg = if (shizuku.hasShellPower) c.primaryContainer else c.errorContainer,
                fg = if (shizuku.hasShellPower) c.onPrimaryContainer else c.onErrorContainer,
                onClick = { onGo(SPage.PERM) },
            )
        },
    )

    if (toast.isNotBlank()) {
        LspCard(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            containerColor = c.primaryContainer,
        ) {
            Text(toast, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.onPrimaryContainer)
        }
    }

    // ── 分组 1：外观与界面（LSPosed 双风格切换）──
    LspSectionHeader("外观与界面")
    LspGroupCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("界面风格", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            Text(settings.uiStyle.desc, fontSize = 12.sp, color = c.onSurfaceVariant)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppSettings.UiStyle.entries.forEach { st ->
                    LspChip(
                        text = st.label,
                        selected = settings.uiStyle == st,
                        modifier = Modifier.weight(1f),
                        onClick = { onSettingsChange(settings.copy(uiStyle = st)) },
                    )
                }
            }
        }
        LspDivider(indentStart = 16.dp)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("深浅色模式", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppSettings.ThemeMode.entries.forEach { tm ->
                    LspChip(
                        text = tm.label,
                        selected = settings.themeMode == tm,
                        modifier = Modifier.weight(1f),
                        onClick = { onSettingsChange(settings.copy(themeMode = tm)) },
                    )
                }
            }
        }
    }

    // ── 分组 2：运行与虚拟副屏 ──
    LspSectionHeader("运行与虚拟副屏")
    LspGroupCard {
        LspPreferenceRow(
            title = "运行参数",
            summary = "识别达标线 ${(settings.threshold * 100).toInt()}% · 重试 ${settings.maxRetry} 次 · " +
                if (settings.frameTimeout <= 0) "超时 不限时" else "超时 ${settings.frameTimeout} 秒",
            icon = Icons.Filled.PlayArrow,
            onClick = { onGo(SPage.RUN) },
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "副屏尺寸与方向",
            summary = "${if (display.isLandscape) "横屏" else "竖屏"} · ${display.width}×${display.height} · ${display.densityDpi} dpi",
            icon = Icons.Filled.Settings,
            onClick = { onGo(SPage.SCREEN) },
        )
        LspDivider(indentStart = 64.dp)
        LspSwitchRow(
            title = "关闭副屏时彻底结束目标应用",
            summary = "销毁副屏前先关闭副屏上的进程，防止游戏弹回前台或后台耗电",
            icon = Icons.Filled.Lock,
            checked = settings.killOnClose,
            onCheckedChange = { onSettingsChange(settings.copy(killOnClose = it)) },
        )
    }

    // ── 分组 3：悬浮窗与截屏 ──
    LspSectionHeader("悬浮窗与截屏")
    LspGroupCard {
        LspPreferenceRow(
            title = "悬浮窗权限",
            summary = if (canOverlay) "已授权，支持悬浮球贴边常驻" else "未授权，点此前往系统开启",
            icon = Icons.Filled.Lock,
            badge = if (canOverlay) "已允许" else "去开启",
            badgeColor = if (canOverlay) c.primaryContainer else c.warningContainer,
            badgeTextColor = if (canOverlay) c.onPrimaryContainer else c.onWarningContainer,
            onClick = { if (canOverlay) onGo(SPage.PERM) else openOverlaySetting(context) },
        )
        LspDivider(indentStart = 64.dp)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("悬浮球显示模式", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            Text(settings.panel.desc, fontSize = 12.sp, color = c.onSurfaceVariant)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppSettings.Panel.entries.forEach { mode ->
                    LspChip(
                        text = mode.label,
                        selected = settings.panel == mode,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (mode != AppSettings.Panel.IN_APP && !canOverlay) {
                                pendingPanelMode = mode
                                openOverlaySetting(context)
                                Toast.makeText(context, "请开启悬浮窗权限，返回后将自动切换为「${mode.label}」", Toast.LENGTH_LONG).show()
                                return@LspChip
                            }
                            onSettingsChange(settings.copy(panel = mode))
                            when (mode) {
                                AppSettings.Panel.ALWAYS -> OverlayPanel.show(context)
                                AppSettings.Panel.IN_APP -> OverlayPanel.hide()
                                AppSettings.Panel.OVERLAY -> if (!AutomationRunner.isRunning()) OverlayPanel.hide()
                            }
                        },
                    )
                }
            }
        }
        LspDivider(indentStart = 16.dp)
        LspSwitchRow(
            title = "展开小窗自动打开副屏画面",
            summary = "点开悬浮球或启动运行时自动展示实时画面，随时手动点击接管",
            icon = Icons.Filled.PlayArrow,
            checked = settings.autoOpenPreview,
            onCheckedChange = { onSettingsChange(settings.copy(autoOpenPreview = it)) },
        )
        LspDivider(indentStart = 64.dp)
        LspSwitchRow(
            title = "悬浮球默认截取当前主屏",
            summary = if (settings.cropMainScreen) "打开任意软件即可直接框选当前画面" else "默认截取后台虚拟副屏画面",
            icon = Icons.Filled.Edit,
            checked = settings.cropMainScreen,
            onCheckedChange = { onSettingsChange(settings.copy(cropMainScreen = it)) },
        )
    }

    // ── 分组 4：数据与备份（删除日志已收拢至「日志」页并强校验二次确认）──
    LspSectionHeader("数据与备份")
    LspGroupCard {
        LspSwitchRow(
            title = "记录运行日志",
            summary = "开启后在底栏「日志」页查看每帧识别与执行记录",
            icon = Icons.Filled.List,
            checked = settings.runLog,
            onCheckedChange = { onSettingsChange(settings.copy(runLog = it)) },
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "导出规则备份",
            summary = if (apps.isEmpty()) "暂无可导出的规则" else "复制全部规则 JSON 到剪贴板",
            icon = Icons.Filled.Share,
            badge = if (apps.isEmpty()) null else "${apps.size} 个应用",
            enabled = apps.isNotEmpty(),
            onClick = onExport,
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "导入规则备份",
            summary = "粘贴 JSON 恢复或合并（同包名覆盖前会二次确认）",
            icon = Icons.Filled.Star,
            onClick = onImport,
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "重置所有执行进度",
            summary = "仅清除断点进度，不影响规则步骤",
            icon = Icons.Filled.Refresh,
            onClick = onClearProgress,
        )
    }

    // ── 分组 5：开发者选项（默认关闭，开启后在「步骤」与规则编辑器中解锁调试工具）──
    LspSectionHeader("开发者选项")
    LspGroupCard {
        LspSwitchRow(
            title = "调试模式",
            summary = "开启后在「步骤」与步骤编辑器中显示即时验证（含点击测试）、进度同步与已保存的测试记录",
            icon = Icons.Filled.Build,
            checked = settings.debugMode,
            onCheckedChange = { onSettingsChange(settings.copy(debugMode = it)) },
        )
        AnimatedVisibility(
            visible = settings.debugMode,
            enter = expandVertically(tween(220)) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(180)) + fadeOut(tween(140)),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                LspDivider(indentStart = 16.dp)
                Text(
                    "已解锁规则内调试能力：进入「步骤」页可查看已保存的测试记录与全步骤打分；编辑任意步骤可切换「仅识别测试 / 识别并点击」并自动同步执行进度。",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = c.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }

    // ── 分组 6：系统与关于 ──
    LspSectionHeader("关于")
    LspGroupCard {
        LspPreferenceRow(
            title = "Shizuku 与权限状态",
            summary = if (shizuku.hasShellPower) "已授权 uid=${shizuku.uid}" else "点击检查权限配置",
            icon = Icons.Filled.Lock,
            onClick = { onGo(SPage.PERM) },
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "关于小替",
            summary = "版本 ${appVersion(context)} · 纯本地离线自动化工具",
            icon = Icons.Filled.Info,
            onClick = { onGo(SPage.ABOUT) },
        )
    }
}

@Composable
private fun RunSettingsSubPage(
    settings: AppSettings.Snapshot,
    onSettingsChange: (AppSettings.Snapshot) -> Unit,
) {
    val c = LspTheme.colors
    LspSectionHeader("全局识别达标线")
    LspCard(modifier = Modifier.padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("默认匹配阈值", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
            LspBadge("${(settings.threshold * 100).toInt()}%")
        }
        Text(
            "同时控制文字识别（OCR）和图片找图（OpenCV）的默认达标门槛；单条步骤也可在步骤编辑器里单独覆盖。",
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = c.onSurfaceVariant,
        )
        Slider(
            value = settings.threshold,
            onValueChange = { onSettingsChange(settings.copy(threshold = it)) },
            valueRange = 0.40f..0.95f,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0.60f to "60% 宽松", 0.72f to "72% 均衡", 0.82f to "82% 严格").forEach { (v, label) ->
                LspChip(
                    text = label,
                    selected = kotlin.math.abs(settings.threshold - v) < 0.02f,
                    modifier = Modifier.weight(1f),
                    onClick = { onSettingsChange(settings.copy(threshold = v)) },
                )
            }
        }
    }

    LspSectionHeader("容错与超时")
    LspGroupCard {
        NumberSettingRow(
            title = "单步最多重试次数",
            unit = "次",
            value = settings.maxRetry,
            range = 1..10,
            onChange = { onSettingsChange(settings.copy(maxRetry = it)) },
        )
        LspDivider(indentStart = 16.dp)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("画面无变化等待超时", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                LspBadge(if (settings.frameTimeout <= 0) "一直等待" else "${settings.frameTimeout} 秒")
            }
            Text(
                "等待当前步骤超过该时长后原地暂停提醒（不会终止任务，随时可点继续）；选「不限时」适合加载较慢的大型游戏。",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = c.onSurfaceVariant,
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0 to "不限时", 30 to "30秒", 45 to "45秒", 90 to "90秒", 180 to "3分").forEach { (sec, lbl) ->
                    LspChip(
                        text = lbl,
                        selected = settings.frameTimeout == sec,
                        modifier = Modifier.weight(1f),
                        onClick = { onSettingsChange(settings.copy(frameTimeout = sec)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ScreenSettingsSubPage(
    context: Context,
    display: VirtualDisplayConfig,
    toast: String,
    onUpdated: (VirtualDisplayConfig, String) -> Unit,
) {
    val c = LspTheme.colors
    val scope = rememberCoroutineScope()
    var showDialog by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var rebuilding by remember { mutableStateOf(false) }

    val logicalW = (display.width * 160f / display.densityDpi.coerceAtLeast(120)).toInt()
    val logicalH = (display.height * 160f / display.densityDpi.coerceAtLeast(120)).toInt()

    fun applyAndRebuild(cfg: VirtualDisplayConfig, msg: String) {
        onUpdated(cfg, msg)
        if (VirtualScreenClient.state.value.connected) {
            rebuilding = true
            scope.launch {
                val id = withContext(Dispatchers.IO) {
                    VirtualScreenClient.createDisplay(cfg.width, cfg.height, cfg.densityDpi)
                }
                rebuilding = false
                onUpdated(
                    cfg,
                    if (id >= 0) "已立即重建副屏 #$id（${cfg.width}×${cfg.height} @${cfg.densityDpi}dpi）"
                    else "$msg（下次创建副屏时生效）",
                )
            }
        }
    }

    if (toast.isNotBlank()) {
        LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), containerColor = c.primaryContainer) {
            Text(toast, fontSize = 12.sp, color = c.onPrimaryContainer)
        }
    }

    LspSectionHeader("当前参数")
    LspGroupCard {
        LspInfoRow("屏幕方向", if (display.isLandscape) "横屏（游戏模式）" else "竖屏（日常软件）")
        LspDivider(indentStart = 16.dp)
        LspInfoRow("物理分辨率", "${display.width} × ${display.height} px")
        LspDivider(indentStart = 16.dp)
        LspInfoRow("显示密度", "${display.densityDpi} dpi（逻辑 ${logicalW}×${logicalH} dp）")
    }

    LspSectionHeader("方向预设")
    LspCard(modifier = Modifier.padding(horizontal = 16.dp)) {
        Text(
            "短边逻辑宽度自动保持约 360dp，与真机显示比例一致，杜绝字和图标畸形放大。",
            fontSize = 12.sp,
            color = c.onSurfaceVariant,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton(
                text = if (!display.isLandscape) "✓ 竖屏（日常应用）" else "切为竖屏",
                enabled = !rebuilding,
                kind = if (!display.isLandscape) LspButtonKind.PRIMARY else LspButtonKind.OUTLINED,
                modifier = Modifier.weight(1f),
                onClick = {
                    val cfg = VirtualDisplayConfig.setOrientationPreset(context, landscape = false)
                    applyAndRebuild(cfg, "已切换为竖屏模式")
                },
            )
            LspButton(
                text = if (display.isLandscape) "✓ 横屏（横屏游戏）" else "切为横屏",
                enabled = !rebuilding,
                kind = if (display.isLandscape) LspButtonKind.PRIMARY else LspButtonKind.OUTLINED,
                modifier = Modifier.weight(1f),
                onClick = {
                    val cfg = VirtualDisplayConfig.setOrientationPreset(context, landscape = true)
                    applyAndRebuild(cfg, "已切换为横屏模式")
                },
            )
        }
    }

    LspSectionHeader("高级微调")
    LspGroupCard {
        LspPreferenceRow(
            title = "自定义宽高与 DPI",
            summary = "手动指定参数（内置一键算安全 DPI）",
            onClick = { showDialog = true },
        )
        LspDivider(indentStart = 16.dp)
        LspPreferenceRow(
            title = "立即重建副屏",
            summary = if (rebuilding) "正在重建…" else "无需重启 App，立刻按当前参数生效",
            onClick = { if (!rebuilding) applyAndRebuild(display, "正在重建副屏…") },
        )
        LspDivider(indentStart = 16.dp)
        LspPreferenceRow(
            title = "恢复默认竖屏参数",
            summary = "清除自定义数值，按本机屏幕比例重算",
            onClick = { confirmReset = true },
        )
    }

    if (showDialog) {
        CustomDisplayDialog(
            context = context,
            current = display,
            onDismiss = { showDialog = false },
            onConfirm = { w, h, dpi ->
                val updated = display.copy(width = w, height = h, densityDpi = dpi, landscape = w > h)
                VirtualDisplayConfig.save(context, updated)
                showDialog = false
                applyAndRebuild(updated, "副屏参数已保存")
            },
        )
    }

    if (confirmReset) {
        LspConfirmDialog(
            title = "恢复默认副屏尺寸？",
            message = "将清除你手动设置的分辨率与 DPI，恢复为跟随手机竖屏等比计算并重建副屏。",
            confirmText = "确认恢复",
            danger = false,
            onConfirm = {
                confirmReset = false
                VirtualDisplayConfig.reset(context)
                applyAndRebuild(VirtualDisplayConfig.load(context), "已恢复默认竖屏参数")
            },
            onDismiss = { confirmReset = false },
        )
    }
}

@Composable
private fun PermSettingsSubPage(context: Context, shizuku: ShizukuGate.Status) {
    val c = LspTheme.colors
    val canOverlay = rememberOverlayPermission()
    LspSectionHeader("核心权限")
    LspGroupCard {
        LspPreferenceRow(
            title = "Shizuku（必需）",
            summary = when {
                shizuku.hasShellPower -> "已授权 uid=${shizuku.uid}，可创建虚拟副屏与注入点击"
                shizuku.state == ShizukuGate.State.UNAUTHORIZED -> "服务运行中，点此请求授权"
                shizuku.state == ShizukuGate.State.DENIED_FOREVER -> "已被永久拒绝，请在 Shizuku App 内重新授权"
                else -> "未检测到 Shizuku 服务，点此打开 Shizuku"
            },
            badge = if (shizuku.hasShellPower) "已授权" else "去处理",
            badgeColor = if (shizuku.hasShellPower) c.primaryContainer else c.warningContainer,
            badgeTextColor = if (shizuku.hasShellPower) c.onPrimaryContainer else c.onWarningContainer,
            onClick = {
                when (shizuku.state) {
                    ShizukuGate.State.UNAUTHORIZED -> ShizukuGate.requestPermission()
                    ShizukuGate.State.DENIED_FOREVER, ShizukuGate.State.UNAVAILABLE -> openShizukuApp(context)
                    ShizukuGate.State.READY -> Unit
                }
            },
        )
        LspDivider(indentStart = 16.dp)
        LspPreferenceRow(
            title = "悬浮窗权限",
            summary = if (canOverlay) "已允许，支持常驻悬浮球与全局框选截屏" else "未允许，点此前往系统开启",
            badge = if (canOverlay) "已允许" else "去开启",
            badgeColor = if (canOverlay) c.primaryContainer else c.warningContainer,
            badgeTextColor = if (canOverlay) c.onPrimaryContainer else c.onWarningContainer,
            onClick = { openOverlaySetting(context) },
        )
    }
    LspSectionHeader("辅助权限")
    LspGroupCard {
        LspInfoRow("系统通知", "用于规则触发「只提醒」时发送高优先级通知")
    }
}

@Composable
private fun AboutSettingsSubPage(context: Context) {
    val c = LspTheme.colors
    LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.app_logo),
                contentDescription = "小替图标",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp)),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("小替（XiaoTi Auto）", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                Text("${appVersion(context)} · 纯本地离线自动化工具", fontSize = 12.sp, color = c.onSurfaceVariant)
            }
            Image(
                painter = painterResource(R.drawable.link_ssb4),
                contentDescription = "林克徽章",
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(36.dp),
            )
        }
    }
    LspSectionHeader("应用信息")
    LspGroupCard {
        LspInfoRow("应用名称", "小替（XiaoTi Auto）")
        LspDivider(indentStart = 16.dp)
        LspInfoRow("版本号", appVersion(context))
        LspDivider(indentStart = 16.dp)
        LspInfoRow("设备信息", "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}")
    }
    Text(
        "纯本地离线自动化工具：不联网、不收集用户数据、不保存任何账号信息。\n请仅用于个人设备研究与合法场景，遵守目标软件用户协议。",
        fontSize = 12.sp,
        lineHeight = 18.sp,
        color = c.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
    )
}

@Composable
private fun NumberSettingRow(
    title: String,
    unit: String,
    value: Int,
    range: IntRange,
    onChange: (Int) -> Unit,
) {
    val c = LspTheme.colors
    var text by remember(value) { mutableStateOf(value.toString()) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            Text("范围 ${range.first} ~ ${range.last} $unit", fontSize = 11.sp, color = c.onSurfaceVariant)
        }
        LspTextField(
            value = text,
            onValueChange = { s ->
                val digits = s.filter { it.isDigit() }.take(3)
                text = digits
                digits.toIntOrNull()?.let { if (it in range) onChange(it) }
            },
            numeric = true,
            modifier = Modifier.width(76.dp),
        )
        Text(unit, fontSize = 13.sp, color = c.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun CustomDisplayDialog(
    context: Context,
    current: VirtualDisplayConfig,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int, Int) -> Unit,
) {
    val c = LspTheme.colors
    var w by remember { mutableStateOf(current.width.toString()) }
    var h by remember { mutableStateOf(current.height.toString()) }
    var dpi by remember { mutableStateOf(current.densityDpi.toString()) }

    LspDialog(onDismissRequest = onDismiss) {
        Text("自定义副屏参数", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        LspTextField(value = w, onValueChange = { w = it }, label = "宽度（px）", numeric = true)
        LspTextField(value = h, onValueChange = { h = it }, label = "高度（px）", numeric = true)
        LspTextField(value = dpi, onValueChange = { dpi = it }, label = "DPI", numeric = true)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("竖屏高大于宽，横屏宽大于高", fontSize = 11.sp, color = c.onSurfaceVariant)
            LspBadge(
                text = "自动算安全 DPI",
                onClick = {
                    val wi = (w.toIntOrNull() ?: current.width).coerceIn(320, 3840)
                    val hi = (h.toIntOrNull() ?: current.height).coerceIn(320, 3840)
                    dpi = VirtualDisplayConfig.recommendedDpi(context, wi, hi).toString()
                },
            )
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton(
                "保存并重建",
                kind = LspButtonKind.PRIMARY,
                modifier = Modifier.weight(1f),
                onClick = {
                    val wi = w.toIntOrNull() ?: current.width
                    val hi = h.toIntOrNull() ?: current.height
                    val di = dpi.toIntOrNull() ?: VirtualDisplayConfig.recommendedDpi(context, wi, hi)
                    onConfirm(wi.coerceIn(320, 3840), hi.coerceIn(320, 3840), di.coerceIn(120, 640))
                },
            )
        }
    }
}

@Composable
private fun ImportRulesDialog(
    existingApps: List<AppProfile>,
    onDismiss: () -> Unit,
    onProceed: (List<AppProfile>) -> Unit,
) {
    val context = LocalContext.current
    val c = LspTheme.colors
    var text by remember { mutableStateOf("") }
    var tip by remember { mutableStateOf("") }
    val detected = remember(text) {
        if (text.isBlank()) emptyList() else AppStore.importJson(text)
    }
    val stepCount = detected.sumOf { it.stepTotal }
    val conflicts = remember(detected, existingApps) {
        detected.filter { imp -> existingApps.any { it.packageName == imp.packageName } }
    }

    LspDialog(onDismissRequest = onDismiss) {
        Text("导入规则备份", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        LspTextField(
            value = text,
            onValueChange = { text = it; tip = "" },
            label = "规则 JSON",
            placeholder = "[{\"packageName\": ...}]",
            singleLine = false,
            minLines = 4,
            monospace = true,
        )
        LspButton(
            text = "从剪贴板粘贴",
            kind = LspButtonKind.OUTLINED,
            height = 38.dp,
            fontSize = 13,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val clip = readClipboard(context)
                if (clip.isNullOrBlank()) {
                    tip = "剪贴板为空，请先复制导出的规则 JSON"
                } else {
                    text = clip
                    tip = "已粘贴，请确认下方解析结果"
                }
            },
        )
        Text(
            text = when {
                text.isBlank() -> "支持导出的 JSON 数组、单个 App 对象或 {\"apps\":[...]}。"
                detected.isEmpty() -> "无法识别这段 JSON，请检查是否粘贴完整。"
                conflicts.isNotEmpty() ->
                    "解析出 ${detected.size} 个应用（共 $stepCount 步），其中 ${conflicts.size} 个应用（${conflicts.joinToString("、") { it.title }}）已存在，下一步将弹出覆盖确认。"
                else -> "解析出 ${detected.size} 个新应用（共 $stepCount 步），不会覆盖现有配置。"
            },
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = when {
                text.isBlank() -> c.onSurfaceVariant
                detected.isEmpty() -> c.error
                conflicts.isNotEmpty() -> c.warning
                else -> c.primary
            },
        )
        if (tip.isNotBlank()) {
            Text(tip, fontSize = 11.sp, color = c.onSurfaceVariant)
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton(
                text = if (conflicts.isNotEmpty()) "下一步" else "导入",
                enabled = detected.isNotEmpty(),
                kind = LspButtonKind.PRIMARY,
                modifier = Modifier.weight(1f),
                onClick = { onProceed(detected) },
            )
        }
    }
}

private fun appVersion(context: Context): String = runCatching {
    "v${context.packageManager.getPackageInfo(context.packageName, 0).versionName}"
}.getOrDefault("v?")

private fun openOverlaySetting(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun openShizukuApp(context: Context) {
    runCatching {
        context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let {
            context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    if (text.isBlank()) return
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("dfm-apps", text))
}

private fun readClipboard(context: Context): String? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return runCatching { clip.getItemAt(0).coerceToText(context)?.toString() }.getOrNull()
}
