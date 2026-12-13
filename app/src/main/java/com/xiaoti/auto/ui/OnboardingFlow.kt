package com.xiaoti.auto.ui

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xiaoti.auto.R
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.shizuku.ShizukuGate
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Text

/**
 * 首次进入的风险告知与免责声明页：
 * 必须勾选「已知晓可能存在封禁风险」并等待 3 秒倒计时后才能同意进入。
 */
@Composable
fun DisclaimerScreen(
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val c = LspTheme.colors
    var checked by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(3) }

    LaunchedEffect(checked) {
        if (checked) {
            countdown = 3
            while (countdown > 0) {
                delay(1000)
                countdown--
            }
        } else {
            countdown = 3
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .padding(20.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(12.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.app_logo),
                contentDescription = "小替",
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(48.dp).clip(CircleShape),
            )
            Column {
                Text("使用前请阅读", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                Text("小替 · 本地视觉自动化助手", fontSize = 13.sp, color = c.onSurfaceVariant)
            }
        }

        LspCard(containerColor = c.warningContainer) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = c.onWarningContainer, modifier = Modifier.size(20.dp))
                Text("封号与合规风险提示", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = c.onWarningContainer)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "1. 小替仅在你的手机本地通过「后台虚拟副屏 + 画面识别 + 模拟点击」工作，不修改任何游戏内存、封包或客户端文件，也不上传任何截图数据。\n\n" +
                    "2. 尽管如此，游戏厂商的反作弊与安全策略仍可能将自动化操作判定为违规行为，存在账号被限制、警告或封禁的风险。\n\n" +
                    "3. 请务必斟酌使用，建议先使用小号充分验证。继续使用即表示你已充分理解上述风险并自愿承担全部后果。",
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = c.onWarningContainer,
            )
        }

        LspCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { checked = !checked },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { checked = it },
                    colors = CheckboxDefaults.colors(
                        checkedColor = c.primary,
                        checkmarkColor = c.onPrimary,
                    ),
                )
                Text(
                    "我已仔细阅读并了解可能存在封禁风险，自愿使用并承担相应后果",
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.onSurface,
                )
            }
        }

        Spacer(Modifier.weight(1f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LspButton(
                text = "不用了",
                onClick = onDecline,
                kind = LspButtonKind.OUTLINED,
                modifier = Modifier.weight(1f),
            )
            val canProceed = checked && countdown == 0
            LspButton(
                text = if (!checked) "请先勾选同意" else if (countdown > 0) "同意并继续 (${countdown}s)" else "同意并继续",
                enabled = canProceed,
                onClick = onAccept,
                kind = LspButtonKind.PRIMARY,
                modifier = Modifier.weight(1.4f),
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 响应式权限状态快照：从系统设置页返回 ON_RESUME 时自动刷新 */
data class PermSnapshot(
    val canOverlay: Boolean,
    val batteryIgnored: Boolean,
    val exactAlarmOk: Boolean,
)

@Composable
fun rememberPermSnapshot(): PermSnapshot {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var snap by remember {
        mutableStateOf(
            PermSnapshot(
                canOverlay = Settings.canDrawOverlays(context),
                batteryIgnored = isBatteryOptimizationIgnored(context),
                exactAlarmOk = canScheduleExactAlarm(context),
            ),
        )
    }
    DisposableEffect(owner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                snap = PermSnapshot(
                    canOverlay = Settings.canDrawOverlays(context),
                    batteryIgnored = isBatteryOptimizationIgnored(context),
                    exactAlarmOk = canScheduleExactAlarm(context),
                )
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return snap
}

/**
 * 首次进入 3 步新手引导：
 * 1. Shizuku 准备
 * 2. 悬浮窗 + 忽略电池优化 + 精确闹钟权限
 * 3. 选择喜欢的主题色
 */
@Composable
fun OnboardingScreen(
    shizuku: ShizukuGate.Status,
    settings: AppSettings.Snapshot,
    onSettingsChange: (AppSettings.Snapshot) -> Unit,
    onFinish: () -> Unit,
) {
    val context = LocalContext.current
    val c = LspTheme.colors
    var step by remember { mutableIntStateOf(0) }
    val perm = rememberPermSnapshot()
    val canOverlay = perm.canOverlay
    var batteryIgnored by remember { mutableStateOf(perm.batteryIgnored) }
    var exactAlarmOk by remember { mutableStateOf(perm.exactAlarmOk) }
    var pendingGuardAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(perm, step) {
        batteryIgnored = perm.batteryIgnored
        exactAlarmOk = perm.exactAlarmOk
    }

    val missingPerms = buildList {
        if (!shizuku.hasShellPower) add("Shizuku 授权")
        if (!canOverlay) add("悬浮窗权限")
        if (!batteryIgnored) add("忽略电池优化（防杀后台）")
        if (!exactAlarmOk) add("精确闹钟权限（定时收菜）")
    }

    fun jumpFirstMissingPerm() {
        when {
            !shizuku.hasShellPower -> {
                if (shizuku.state == ShizukuGate.State.UNAUTHORIZED) ShizukuGate.requestPermission()
                else ShizukuGate.refresh()
                step = 0
            }
            !canOverlay -> openOverlayPermissionSettings(context)
            !batteryIgnored -> openBatteryOptimizationSettings(context)
            !exactAlarmOk -> openExactAlarmSettings(context)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .padding(20.dp),
    ) {
        // 顶部进度点 + 跳过
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(3) { idx ->
                    Box(
                        modifier = Modifier
                            .size(width = if (idx == step) 22.dp else 8.dp, height = 8.dp)
                            .clip(CircleShape)
                            .background(if (idx == step) c.primary else c.outline),
                    )
                }
            }
            Text(
                "跳过",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = c.onSurfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        if (missingPerms.isNotEmpty()) pendingGuardAction = onFinish else onFinish()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }

        Spacer(Modifier.height(20.dp))

        AnimatedContent(
            targetState = step,
            modifier = Modifier.weight(1f),
            transitionSpec = {
                val dir = if (targetState > initialState) 1 else -1
                (slideInHorizontally(tween(240)) { dir * it / 4 } + fadeIn(tween(200)))
                    .togetherWith(slideOutHorizontally(tween(200)) { -dir * it / 5 } + fadeOut(tween(150)))
            },
            label = "onboardingStep",
        ) { currentStep ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (currentStep) {
                0 -> {
                    Text("第 1 步 · 打开 Shizuku", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                    Text(
                        "小替依靠 Shizuku 在后台虚拟副屏里运行和点击，无需 Root，主屏照常刷手机。",
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = c.onSurfaceVariant,
                    )
                    LspCard(
                        containerColor = if (shizuku.hasShellPower) c.primaryContainer else c.surfaceVariant,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (shizuku.hasShellPower) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                                contentDescription = null,
                                tint = if (shizuku.hasShellPower) c.onPrimaryContainer else c.warning,
                                modifier = Modifier.size(22.dp),
                            )
                            Column {
                                Text(
                                    if (shizuku.hasShellPower) "Shizuku 已就绪" else "Shizuku 尚未就绪",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (shizuku.hasShellPower) c.onPrimaryContainer else c.onSurface,
                                )
                                Text(
                                    shizuku.detail,
                                    fontSize = 12.sp,
                                    color = if (shizuku.hasShellPower) c.onPrimaryContainer.copy(alpha = 0.85f) else c.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    LspCard {
                        Text("30 秒开启方法", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "① 安装并打开 Shizuku App\n" +
                                "② 在系统开发者选项中开启「无线调试」，用 Shizuku 配对并启动服务\n" +
                                "③ 回到小替点下方「检测并授权」",
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = c.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            LspButton(
                                text = "下载 Shizuku",
                                kind = LspButtonKind.OUTLINED,
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/zh-hans/download/"))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            LspButton(
                                text = if (shizuku.hasShellPower) "已就绪" else "检测并授权",
                                kind = LspButtonKind.PRIMARY,
                                onClick = {
                                    if (shizuku.state == ShizukuGate.State.UNAUTHORIZED) {
                                        ShizukuGate.requestPermission()
                                    } else {
                                        ShizukuGate.refresh()
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                1 -> {
                    Text("第 2 步 · 权限与防杀后台", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                    Text(
                        "开启悬浮窗即可随时查看副屏实时画面；加上电池白名单和精确闹钟，定时收菜才不会被系统杀掉。",
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = c.onSurfaceVariant,
                    )
                    LspGroupCard {
                        LspPreferenceRow(
                            title = "悬浮窗权限",
                            summary = if (canOverlay) "已允许，可悬浮看副屏与接管" else "建议开启，方便随时看副屏画面",
                            icon = Icons.Filled.Lock,
                            badge = if (canOverlay) "已开启" else "去开启",
                            badgeColor = if (canOverlay) c.primaryContainer else c.warningContainer,
                            badgeTextColor = if (canOverlay) c.onPrimaryContainer else c.onWarningContainer,
                            onClick = { openOverlayPermissionSettings(context) },
                        )
                        LspDivider(indentStart = 64.dp)
                        LspPreferenceRow(
                            title = "忽略电池优化（防杀后台）",
                            summary = if (batteryIgnored) "已加入白名单，定时挂机更稳" else "防止息屏后定时收菜被系统冻结",
                            icon = Icons.Filled.Settings,
                            badge = if (batteryIgnored) "已开启" else "去设置",
                            badgeColor = if (batteryIgnored) c.primaryContainer else c.warningContainer,
                            badgeTextColor = if (batteryIgnored) c.onPrimaryContainer else c.onWarningContainer,
                            onClick = {
                                openBatteryOptimizationSettings(context)
                                batteryIgnored = isBatteryOptimizationIgnored(context)
                            },
                        )
                        LspDivider(indentStart = 64.dp)
                        LspPreferenceRow(
                            title = "精确闹钟权限（定时收菜）",
                            summary = if (exactAlarmOk) "已允许按点唤醒执行任务" else "Android 12+ 定时收菜需要此权限",
                            icon = Icons.Filled.Notifications,
                            badge = if (exactAlarmOk) "已开启" else "去开启",
                            badgeColor = if (exactAlarmOk) c.primaryContainer else c.warningContainer,
                            badgeTextColor = if (exactAlarmOk) c.onPrimaryContainer else c.onWarningContainer,
                            onClick = {
                                openExactAlarmSettings(context)
                                exactAlarmOk = canScheduleExactAlarm(context)
                            },
                        )
                    }
                    LspButton(
                        text = "刷新权限状态",
                        kind = LspButtonKind.OUTLINED,
                        onClick = {
                            batteryIgnored = isBatteryOptimizationIgnored(context)
                            exactAlarmOk = canScheduleExactAlarm(context)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                2 -> {
                    Text("第 3 步 · 挑选你的主题色", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                    Text(
                        "点选色块立即预览效果，之后随时可以在「设置 → 外观与界面」里修改。",
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = c.onSurfaceVariant,
                    )
                    LspCard {
                        AccentColorPickerRow(
                            selected = settings.accentColor,
                            onSelect = { onSettingsChange(settings.copy(accentColor = it)) },
                        )
                    }
                    LspCard {
                        Text("深浅色模式", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                        Spacer(Modifier.height(8.dp))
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
            }
        }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (step > 0) {
                LspButton(
                    text = "上一步",
                    kind = LspButtonKind.OUTLINED,
                    onClick = { step-- },
                    modifier = Modifier.weight(1f),
                )
            }
            LspButton(
                text = if (step < 2) "下一步" else "开始使用小替",
                kind = LspButtonKind.PRIMARY,
                onClick = {
                    if (step == 1 && missingPerms.isNotEmpty()) {
                        pendingGuardAction = { step = 2 }
                    } else if (step < 2) {
                        step++
                    } else {
                        onFinish()
                    }
                },
                modifier = Modifier.weight(1.4f),
            )
        }
    }

    pendingGuardAction?.let { proceed ->
        LspConfirmDialog(
            title = "还有 ${missingPerms.size} 项权限未开启",
            message = "未开启：${missingPerms.joinToString("、")}\n\n这可能导致无法悬浮查看副屏或定时收菜被系统冻结，建议现在开启。",
            confirmText = "去开启",
            cancelText = "稍后在首页处理",
            onConfirm = {
                pendingGuardAction = null
                jumpFirstMissingPerm()
            },
            onDismiss = {
                pendingGuardAction = null
                proceed()
            },
        )
    }
}

/**
 * 复用的圆形主题色选择器（引导页和设置页共用）。
 */
@Composable
fun AccentColorPickerRow(
    selected: AppSettings.AccentColor,
    onSelect: (AppSettings.AccentColor) -> Unit,
) {
    val c = LspTheme.colors
    val items = AppSettings.AccentColor.entries.filter {
        it != AppSettings.AccentColor.SYSTEM_WALLPAPER || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("主题色", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            Text(selected.label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.primary)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items.forEach { accent ->
                val isSelected = accent == selected
                val swatch = if (accent == AppSettings.AccentColor.SYSTEM_WALLPAPER) c.primary else Color(accent.previewHex)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelect(accent) }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(swatch)
                            .then(
                                if (isSelected) Modifier.border(2.5.dp, c.onSurface, CircleShape) else Modifier,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = accent.label,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    Text(
                        text = if (accent == AppSettings.AccentColor.SYSTEM_WALLPAPER) "壁纸" else accent.label.take(2),
                        fontSize = 10.sp,
                        color = if (isSelected) c.primary else c.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

fun openOverlayPermissionSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

fun isBatteryOptimizationIgnored(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

fun openBatteryOptimizationSettings(context: Context) {
    runCatching {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

fun canScheduleExactAlarm(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
    return am.canScheduleExactAlarms()
}

fun openExactAlarmSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
