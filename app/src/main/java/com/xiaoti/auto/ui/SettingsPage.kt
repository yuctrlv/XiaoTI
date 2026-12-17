package com.xiaoti.auto.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.R
import com.xiaoti.auto.account.AccountStore
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.HarvestScheduler
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.SingleAppPack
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
    ACCOUNTS("多号轮换（QQ）"),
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
 * 4. 备份与数据（导出、覆盖预览二次确认导入）
 * 5. 开发者选项（默认关闭；开启后才出现「识图实验室」和「高级设备诊断」）
 * 6. 关于（权限状态与版本）
 */
@Composable
fun SettingsPage(
    modifier: Modifier = Modifier,
    settings: AppSettings.Snapshot,
    onSettingsChange: (AppSettings.Snapshot) -> Unit,
    shizuku: ShizukuGate.Status = ShizukuGate.Status(),
    profile: AppProfile? = null,
    onOpenOnboarding: () -> Unit = {},
    onOpenDisclaimer: () -> Unit = {},
    onProfileUpdated: (AppProfile) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(SPage.ROOT) }
    var toast by remember { mutableStateOf("") }
    var confirmRestoreBuiltin by remember { mutableStateOf(false) }
    var display by remember { mutableStateOf(VirtualDisplayConfig.load(context)) }

    val exportZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val p = profile
        if (uri == null || p == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) { SingleAppPack.exportToUri(context, p, uri) }
            res.onSuccess { count ->
                toast = "已导出带图规则包（共 ${p.stepTotal} 步 / $count 张模板图）"
                Toast.makeText(context, toast, Toast.LENGTH_LONG).show()
            }.onFailure { e ->
                toast = "导出失败：${e.message}"
                Toast.makeText(context, toast, Toast.LENGTH_LONG).show()
            }
        }
    }

    val importZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) { SingleAppPack.importFromUri(context, uri) }
            res.onSuccess { imp ->
                onProfileUpdated(imp.profile)
                toast = "已导入「${imp.profile.title}」（共 ${imp.profile.stepTotal} 步 / ${imp.imageCount} 张模板图）"
                Toast.makeText(context, toast, Toast.LENGTH_LONG).show()
            }.onFailure { e ->
                toast = "导入失败：${e.message}"
                Toast.makeText(context, toast, Toast.LENGTH_LONG).show()
            }
        }
    }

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
                        profile = profile,
                        toast = toast,
                        onGo = { page = it },
                        onOpenOnboarding = onOpenOnboarding,
                        onOpenDisclaimer = onOpenDisclaimer,
                        onImportZip = { importZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                        onExportZip = {
                            if (profile != null) exportZipLauncher.launch("XiaoTi_三角洲行动.zip")
                        },
                        onRestoreBuiltin = { confirmRestoreBuiltin = true },
                    )

                    SPage.ACCOUNTS -> {
                        LspTopBar(title = SPage.ACCOUNTS.title, navigationIcon = Icons.Filled.ArrowBack, onNavigationClick = { page = SPage.ROOT })
                        MultiAccountSubPage()
                    }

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

    if (confirmRestoreBuiltin) {
        LspConfirmDialog(
            title = "恢复内置默认规则？",
            message = "将用小替内置的《三角洲行动》默认规则与模板图覆盖当前本地规则（如需保留当前修改，请先点上方「导出规则包」备份）。",
            confirmText = "确认恢复",
            onConfirm = {
                confirmRestoreBuiltin = false
                scope.launch {
                    val res = withContext(Dispatchers.IO) { SingleAppPack.importFromAssets(context) }
                    res.onSuccess { imp ->
                        onProfileUpdated(imp.profile)
                        toast = "已恢复内置默认规则（${imp.profile.stepTotal} 步 / ${imp.imageCount} 张模板图）"
                    }.onFailure { e ->
                        toast = "恢复失败：${e.message}"
                    }
                }
            },
            onDismiss = { confirmRestoreBuiltin = false },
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
    profile: AppProfile?,
    toast: String,
    onGo: (SPage) -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenDisclaimer: () -> Unit,
    onImportZip: () -> Unit,
    onExportZip: () -> Unit,
    onRestoreBuiltin: () -> Unit,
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
        LspDivider(indentStart = 16.dp)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            AccentColorPickerRow(
                selected = settings.accentColor,
                onSelect = { onSettingsChange(settings.copy(accentColor = it)) },
            )
        }
    }

    // ── 分组 1.5：定时自动收菜（本地副屏自启）──
    LspSectionHeader("定时自动收菜")
    LspGroupCard {
        LspSwitchRow(
            title = "启用定时循环收菜",
            summary = if (settings.scheduleEnabled) {
                "下次预计执行：${HarvestScheduler.formatTriggerTime(settings.scheduleNextTriggerMs)}"
            } else {
                "到点自动在副屏拉起游戏收菜，完成后自动预约下一轮"
            },
            icon = Icons.Filled.Notifications,
            checked = settings.scheduleEnabled,
            onCheckedChange = { enable ->
                if (enable) {
                    val nextMs = HarvestScheduler.scheduleNext(context, settings.copy(scheduleEnabled = true))
                    onSettingsChange(settings.copy(scheduleEnabled = true, scheduleNextTriggerMs = nextMs))
                    Toast.makeText(
                        context,
                        "已开启定时收菜，下次：${HarvestScheduler.formatTriggerTime(nextMs)}。请确保系统设置已开「后台弹出界面」「自启动」并在多任务加锁！",
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    HarvestScheduler.cancel(context, settings)
                    onSettingsChange(settings.copy(scheduleEnabled = false, scheduleNextTriggerMs = 0L))
                }
            },
        )
        LspDivider(indentStart = 16.dp)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("收菜间隔", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                LspBadge("每 ${settings.scheduleIntervalHours} 小时")
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2, 4, 6, 8, 12).forEach { h ->
                    LspChip(
                        text = "${h}h",
                        selected = settings.scheduleIntervalHours == h,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val updated = settings.copy(scheduleIntervalHours = h)
                            if (updated.scheduleEnabled) {
                                val nextMs = HarvestScheduler.scheduleNext(context, updated)
                                onSettingsChange(updated.copy(scheduleNextTriggerMs = nextMs))
                            } else {
                                onSettingsChange(updated)
                            }
                        },
                    )
                }
            }
        }
        LspDivider(indentStart = 64.dp)
        LspSwitchRow(
            title = "夜间免打扰（01:00 - 08:00）",
            summary = "若下一次收菜落在凌晨时段，自动顺延到早上 08:00 再执行",
            icon = Icons.Filled.Lock,
            checked = settings.quietHoursEnabled,
            onCheckedChange = { on ->
                val updated = settings.copy(quietHoursEnabled = on)
                if (updated.scheduleEnabled) {
                    val nextMs = HarvestScheduler.scheduleNext(context, updated)
                    onSettingsChange(updated.copy(scheduleNextTriggerMs = nextMs))
                } else {
                    onSettingsChange(updated)
                }
            },
        )
    }

    // ── 分组 2：运行与虚拟副屏 ──
    LspSectionHeader("运行与虚拟副屏")
    val multiCfg by AccountStore.state.collectAsState()
    LspGroupCard {
        LspPreferenceRow(
            title = "多号轮换（QQ）",
            summary = if (multiCfg.enabled) {
                "已开启 · ${multiCfg.enabledAccounts.size}/${multiCfg.accounts.size} 个账号参与轮换"
            } else if (multiCfg.accounts.isNotEmpty()) {
                "已导入 ${multiCfg.accounts.size} 个账号（未开启轮换）"
            } else {
                "一键自动识别全部 QQ 账号，支持多号自动切号连收"
            },
            icon = Icons.Filled.AccountCircle,
            onClick = { onGo(SPage.ACCOUNTS) },
        )
        LspDivider(indentStart = 64.dp)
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
        LspDivider(indentStart = 64.dp)
        LspSwitchRow(
            title = "任务完成后自动关闭副屏",
            summary = "正常完成后销毁副屏，是否退出游戏由上方开关决定",
            icon = Icons.Filled.Lock,
            checked = settings.autoCloseDisplayOnFinish,
            onCheckedChange = { onSettingsChange(settings.copy(autoCloseDisplayOnFinish = it)) },
        )
        LspDivider(indentStart = 64.dp)
        LspSwitchRow(
            title = "任务成功后关闭悬浮窗并退出游戏",
            summary = "包括常驻悬浮窗和定时任务，同时关闭副屏。开启后优先于上方两个开关",
            icon = Icons.Filled.Lock,
            checked = settings.closeSessionOnSuccess,
            onCheckedChange = { onSettingsChange(settings.copy(closeSessionOnSuccess = it)) },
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
        LspPreferenceRow(
            title = "启动悬浮窗",
            summary = "关闭悬浮窗后可随时点此重新拉起悬浮球与小窗",
            icon = Icons.Filled.PlayArrow,
            badge = "打开",
            badgeColor = c.primaryContainer,
            badgeTextColor = c.onPrimaryContainer,
            onClick = {
                if (canOverlay) {
                    OverlayPanel.show(context, startExpanded = true)
                    Toast.makeText(context, "已启动悬浮窗", Toast.LENGTH_SHORT).show()
                } else {
                    openOverlaySetting(context)
                    Toast.makeText(context, "请先授予悬浮窗权限", Toast.LENGTH_LONG).show()
                }
            },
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
        val stepTotal = profile?.stepTotal ?: 0
        LspPreferenceRow(
            title = "导出规则包（.zip）",
            summary = if (stepTotal == 0) "暂无可导出的规则" else "打包导出全部步骤 JSON 与模板图片，支持跨设备恢复",
            icon = Icons.Filled.Share,
            badge = if (stepTotal == 0) null else "$stepTotal 步",
            enabled = stepTotal > 0,
            onClick = onExportZip,
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "导入规则包（.zip）",
            summary = "从手机文件选择 .zip 规则包恢复步骤与模板图",
            icon = Icons.Filled.Star,
            onClick = onImportZip,
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "恢复内置默认规则",
            summary = "重新释放小替内置的《三角洲行动》默认规则与模板图",
            icon = Icons.Filled.Refresh,
            onClick = onRestoreBuiltin,
        )
    }

    // ── 分组 5：引导与关于 ──
    LspSectionHeader("引导与关于")
    LspGroupCard {
        LspPreferenceRow(
            title = "重新查看新手引导",
            summary = "Shizuku / 悬浮窗 / 电池白名单 / 精确闹钟与主题色设置",
            icon = Icons.Filled.PlayArrow,
            onClick = onOpenOnboarding,
        )
        LspDivider(indentStart = 64.dp)
        LspPreferenceRow(
            title = "封号风险与免责声明",
            summary = "查看本地视觉自动化原理与风险提示",
            icon = Icons.Filled.Info,
            onClick = onOpenDisclaimer,
        )
        LspDivider(indentStart = 64.dp)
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
                Text("拟人化点击（防机械节奏）", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                LspBadge(settings.humanizeLevel.label)
            }
            Text(
                settings.humanizeLevel.desc,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = c.onSurfaceVariant,
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppSettings.HumanizeLevel.entries.forEach { lv ->
                    LspChip(
                        text = lv.label,
                        selected = settings.humanizeLevel == lv,
                        modifier = Modifier.weight(1f),
                        onClick = { onSettingsChange(settings.copy(humanizeLevel = lv)) },
                    )
                }
            }
        }
        LspDivider(indentStart = 16.dp)
        LspSwitchRow(
            title = "仅对后台游戏单独静音",
            summary = "后台挂机时仅静音游戏且不抢音频焦点（不影响主屏刷视频/听歌），结束后自动恢复",
            checked = settings.muteDuringRun,
            onCheckedChange = { onSettingsChange(settings.copy(muteDuringRun = it)) },
        )
        LspDivider(indentStart = 16.dp)
        LspSwitchRow(
            title = "安全演练模式（不真实购买/生产）",
            summary = "完整演练导航、分类筛选与选品核对，但在确认购买与生产前自动拦截返回（0 哈夫币/0 冷却测试）",
            checked = settings.dryRunMode,
            onCheckedChange = { onSettingsChange(settings.copy(dryRunMode = it)) },
        )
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

    LspSectionHeader("游戏帧率提醒")
    LspCard(modifier = Modifier.padding(horizontal = 16.dp)) {
        Text(
            "使用副屏后，下次从主屏进入游戏时，帧率档位可能会变化，原因尚未确认。开局前请检查游戏内的画面设置，按需调回常用档位。",
            fontSize = 13.sp,
            color = c.onSurfaceVariant,
        )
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
                    .clip(CircleShape),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("小替（XiaoTi Auto）", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                Text("${appVersion(context)} · 纯本地离线自动化工具", fontSize = 12.sp, color = c.onSurfaceVariant)
            }
        }
    }
    LspSectionHeader("开源项目")
    LspGroupCard {
        LspPreferenceRow(
            title = "GitHub 项目主页",
            summary = "https://github.com/yuctrlv/XiaoTI",
            icon = Icons.Filled.Share,
            onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/yuctrlv/XiaoTI")))
                }
            },
        )
        LspDivider(indentStart = 64.dp)
        var checkingUpdate by remember { mutableStateOf(false) }
        val updateScope = rememberCoroutineScope()
        LspPreferenceRow(
            title = if (checkingUpdate) "正在检查更新…" else "检查更新",
            summary = "从 GitHub Releases 自动对比最新版本",
            icon = Icons.Filled.Refresh,
            badge = if (checkingUpdate) "检查中" else "检查",
            badgeColor = c.primaryContainer,
            badgeTextColor = c.onPrimaryContainer,
            onClick = {
                if (checkingUpdate) return@LspPreferenceRow
                checkingUpdate = true
                updateScope.launch {
                    val res = com.xiaoti.auto.settings.UpdateChecker.checkNow(context)
                    checkingUpdate = false
                    when (res) {
                        is com.xiaoti.auto.settings.UpdateChecker.CheckResult.HasUpdate -> Unit
                        is com.xiaoti.auto.settings.UpdateChecker.CheckResult.UpToDate -> {
                            Toast.makeText(context, "当前已是最新版本（${res.currentVersion}）", Toast.LENGTH_SHORT).show()
                        }
                        is com.xiaoti.auto.settings.UpdateChecker.CheckResult.Failed -> {
                            Toast.makeText(context, "检查失败：${res.reason}，正在打开 Releases 页面", Toast.LENGTH_LONG).show()
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(com.xiaoti.auto.settings.UpdateChecker.RELEASES_PAGE_URL)))
                            }
                        }
                    }
                }
            },
        )
        LspDivider(indentStart = 64.dp)
        LspInfoRow("开源协议", "MIT License")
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
        "本地视觉自动化工具：仅在刷新特勤处利润推荐时请求 moligod.com，不收集或上传任何个人账号与设备信息。\n请仅用于个人设备研究与合法场景，遵守目标软件用户协议。",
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
