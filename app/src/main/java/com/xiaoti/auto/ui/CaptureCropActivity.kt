package com.xiaoti.auto.ui

import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.R
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.rules.RuleAct
import com.xiaoti.auto.rules.ScreenRule
import com.xiaoti.auto.rules.Task
import com.xiaoti.auto.rules.TemplateMatcher
import com.xiaoti.auto.rules.TemplateStore
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.vision.CaptureBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 全局全屏「一站式框选建步骤」页面（由悬浮窗 / 首页一键唤起，支持两段式场景+按钮+自动区域锁）。
 */
class CaptureCropActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val captured = CaptureBridge.takePendingCapture()
        if (captured == null || captured.bitmap.isRecycled) {
            finish()
            return
        }

        val cfg = AppSettings.load(this)
        setContent {
            val mode = when (cfg.themeMode) {
                AppSettings.ThemeMode.SYSTEM -> ColorSchemeMode.System
                AppSettings.ThemeMode.LIGHT -> ColorSchemeMode.Light
                AppSettings.ThemeMode.DARK -> ColorSchemeMode.Dark
            }
            val controller = remember(mode) { ThemeController(mode) }
            MiuixTheme(controller = controller) {
                LspThemeProvider(style = cfg.uiStyle, themeMode = cfg.themeMode) {
                    CaptureCropScreen(
                        captured = captured,
                        onClose = { finish() },
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        CaptureBridge.clearPendingCapture(recycle = false)
        OverlayPanel.setTemporarilyHidden(false)
        super.onDestroy()
    }
}

@Composable
private fun CaptureCropScreen(
    captured: CaptureBridge.PendingCapture,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = LspTheme.colors
    val src = captured.bitmap

    var pendingTwoStage by remember { mutableStateOf<TwoStageCropResult?>(null) }
    var selection by remember { mutableStateOf<NormalizedCropRect?>(null) }
    var saveStepDialog by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    val pxRect = remember(selection, src) { selection?.toPixelRect(src.width, src.height) }
    val validCrop = pxRect != null && pxRect.width() >= 16 && pxRect.height() >= 16
    val previewThumb = remember(pxRect, src) {
        if (pxRect != null && pxRect.width() >= 12 && pxRect.height() >= 12) {
            selection?.cropBitmap(src)
        } else null
    }

    BackHandler {
        if (saveStepDialog) {
            saveStepDialog = false
            pendingTwoStage = null
        } else {
            onClose()
        }
    }

    if (captured.twoStage) {
        TwoStageCropScreenContent(
            source = src,
            sourceLabel = captured.sourceLabel,
            onDismiss = onClose,
            onComplete = { res ->
                pendingTwoStage = res
                saveStepDialog = true
            },
        )
    } else {
        Box(modifier = Modifier.fillMaxSize()) {
            TemplateCropCanvas(
                bitmap = src,
                selection = selection,
                onSelectionChange = { selection = it },
                modifier = Modifier.fillMaxSize(),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LspBadge(text = captured.sourceLabel, bg = c.surface, fg = c.onSurface)
                LspBadge(
                    text = if (pxRect != null && pxRect.width() >= 4 && pxRect.height() >= 4) "${pxRect.width()}×${pxRect.height()} px"
                    else "手指拖拽框选目标按钮",
                    bg = when {
                        pxRect == null -> c.surfaceVariant
                        validCrop -> c.primary
                        else -> c.errorContainer
                    },
                    fg = when {
                        pxRect == null -> c.onSurface
                        validCrop -> c.onPrimary
                        else -> c.onErrorContainer
                    },
                )
                Box(modifier = Modifier.weight(1f))
                if (selection != null) {
                    LspBadge("重选", bg = c.warningContainer, fg = c.onWarningContainer, onClick = { selection = null })
                }
                LspBadge("取消", bg = c.surface, fg = c.onSurface, onClick = onClose)
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                LspCard(contentPadding = PaddingValues(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(54.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF141618))
                                .border(1.2.dp, if (validCrop) c.primary else c.divider, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (previewThumb != null) {
                                Image(
                                    bitmap = previewThumb.asImageBitmap(),
                                    contentDescription = "按钮预览",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize().padding(3.dp),
                                )
                            } else {
                                Image(
                                    painter = painterResource(R.drawable.link_ssb4),
                                    contentDescription = "截屏助手",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.size(34.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (validCrop) "已框选按钮模板" else "在画面上拖动框选按钮",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = c.onSurface,
                            )
                            Text(
                                text = if (pxRect != null && validCrop) {
                                    "坐标 (${pxRect.left}, ${pxRect.top}) · ${pxRect.width()}×${pxRect.height()} px · 拖四角可微调"
                                } else {
                                    "框紧按钮本体最准，尽量少带周边背景"
                                },
                                fontSize = 11.sp,
                                fontFamily = if (validCrop) FontFamily.Monospace else FontFamily.Default,
                                color = c.onSurfaceVariant,
                            )
                        }
                    }
                    LspButton(
                        text = "存为识别步骤",
                        enabled = validCrop && !busy,
                        kind = LspButtonKind.PRIMARY,
                        height = 42.dp,
                        fontSize = 14,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { saveStepDialog = true },
                    )
                }
            }
        }
    }

    val activePreview = pendingTwoStage?.buttonBitmap ?: pendingTwoStage?.sceneBitmap ?: previewThumb
    val hasScene = pendingTwoStage?.sceneBitmap != null
    val hasRoi = pendingTwoStage?.buttonRect != null || selection != null

    if (saveStepDialog && (pendingTwoStage != null || validCrop)) {
        QuickSaveStepDialog(
            foregroundPkg = captured.foregroundPkg,
            preview = activePreview,
            scenePreview = pendingTwoStage?.sceneBitmap,
            hasRoi = hasRoi,
            onDismiss = {
                saveStepDialog = false
                pendingTwoStage = null
            },
            onSave = { targetPkg, targetAppName, targetTaskId, stepName, act ->
                val ts = pendingTwoStage
                val singleCrop = if (ts == null) selection?.cropBitmap(src) else null
                val singleRect = if (ts == null) selection else null
                busy = true
                scope.launch {
                    withContext(Dispatchers.IO) {
                        val ruleId = "rule_${System.currentTimeMillis().toString(36)}"
                        var sceneFile = ""
                        val sceneFull = ts?.sceneFullScreen ?: false
                        ts?.sceneBitmap?.let { sb ->
                            val shrunk = shrinkBitmapForSave(sb, if (sceneFull) 480 else 960)
                            if (TemplateStore.saveNamed(context, "${ruleId}_scene.png", shrunk)) {
                                sceneFile = "${ruleId}_scene.png"
                            }
                            if (shrunk !== sb && !shrunk.isRecycled) shrunk.recycle()
                        }

                        val btnBmp = ts?.buttonBitmap ?: singleCrop
                        val btnFiles = if (btnBmp != null && !btnBmp.isRecycled) {
                            val shrunk = shrinkBitmapForSave(btnBmp, 960)
                            val ok = TemplateStore.saveNamed(context, "$ruleId.png", shrunk)
                            if (shrunk !== btnBmp && !shrunk.isRecycled) shrunk.recycle()
                            if (ok) listOf("$ruleId.png") else emptyList()
                        } else {
                            emptyList()
                        }

                        val roi = (ts?.buttonRect ?: singleRect)?.expandToSearchRoi(0.14f)
                        TemplateMatcher.invalidate(ruleId)

                        val newRule = ScreenRule(
                            id = ruleId,
                            name = stepName.ifBlank { if (hasScene) "两段识图步骤" else "识别点击" },
                            screenText = emptyList(),
                            act = act,
                            templateFiles = btnFiles,
                            templateThreshold = 0.82f,
                            sceneTemplateFile = sceneFile,
                            sceneThreshold = 0.55f,
                            sceneFullScreen = sceneFull,
                            useSearchRegion = roi != null,
                            roiLeft = roi?.left ?: 0f,
                            roiTop = roi?.top ?: 0f,
                            roiRight = roi?.right ?: 1f,
                            roiBottom = roi?.bottom ?: 1f,
                        )
                        val existing = AppStore.loadAll(context).firstOrNull { it.packageName == targetPkg }
                        val updated = if (existing != null) {
                            val tasks = existing.tasks.toMutableList()
                            if (tasks.isEmpty()) {
                                tasks.add(Task(id = "main", name = "默认流程", rules = listOf(newRule)))
                            } else {
                                val tIdx = tasks.indexOfFirst { it.id == targetTaskId }.takeIf { it >= 0 } ?: 0
                                val target = tasks[tIdx]
                                tasks[tIdx] = target.copy(rules = target.rules + newRule)
                            }
                            existing.copy(tasks = tasks)
                        } else {
                            AppProfile(
                                packageName = targetPkg,
                                appName = targetAppName.ifBlank { targetPkg },
                                tasks = listOf(Task(id = "main", name = "默认流程", rules = listOf(newRule))),
                            )
                        }
                        AppStore.upsert(context, updated)
                        AutomationRunner.updateProfile(updated)
                        CaptureBridge.notifyAppsChanged()
                    }
                    busy = false
                    Toast.makeText(
                        context,
                        "已给「$targetAppName」添加步骤「${stepName.ifBlank { "识别步骤" }}」" +
                            if (hasScene) "（含页面初筛+区域锁）" else "（含区域锁）",
                        Toast.LENGTH_LONG,
                    ).show()
                    onClose()
                }
            },
        )
    }
}

private fun shrinkBitmapForSave(src: Bitmap, maxSide: Int): Bitmap {
    if (src.width <= maxSide && src.height <= maxSide) return src
    val scale = maxSide.toFloat() / maxOf(src.width, src.height).coerceAtLeast(1)
    return Bitmap.createScaledBitmap(
        src,
        (src.width * scale).toInt().coerceAtLeast(1),
        (src.height * scale).toInt().coerceAtLeast(1),
        true,
    )
}

@Composable
private fun QuickSaveStepDialog(
    foregroundPkg: String,
    preview: Bitmap?,
    scenePreview: Bitmap?,
    hasRoi: Boolean,
    onDismiss: () -> Unit,
    onSave: (pkg: String, appName: String, taskId: String, stepName: String, act: RuleAct) -> Unit,
) {
    val context = LocalContext.current
    val c = LspTheme.colors
    val existingApps = remember { AppStore.loadAll(context) }

    var fgLabel by remember { mutableStateOf("") }
    LaunchedEffect(foregroundPkg) {
        if (foregroundPkg.isNotBlank()) {
            fgLabel = withContext(Dispatchers.IO) {
                runCatching {
                    val ai = context.packageManager.getApplicationInfo(foregroundPkg, 0)
                    context.packageManager.getApplicationLabel(ai).toString()
                }.getOrDefault(foregroundPkg)
            }
        }
    }

    val candidates = remember(existingApps, foregroundPkg, fgLabel) {
        buildList {
            if (foregroundPkg.isNotBlank() && existingApps.none { it.packageName == foregroundPkg }) {
                add(foregroundPkg to (fgLabel.ifBlank { foregroundPkg }))
            }
            existingApps.forEach { add(it.packageName to it.title) }
        }
    }

    var selectedPkg by remember(candidates) {
        mutableStateOf(
            when {
                foregroundPkg.isNotBlank() && candidates.any { it.first == foregroundPkg } -> foregroundPkg
                else -> candidates.firstOrNull()?.first.orEmpty()
            },
        )
    }
    val selectedAppProfile = remember(existingApps, selectedPkg) {
        existingApps.firstOrNull { it.packageName == selectedPkg }
    }
    val tasks = selectedAppProfile?.tasks.orEmpty()
    var selectedTaskId by remember(selectedPkg, tasks) {
        mutableStateOf(tasks.firstOrNull()?.id ?: "main")
    }
    var stepName by remember { mutableStateOf("") }
    var act by remember { mutableStateOf(RuleAct.TAP) }
    var pickingMore by remember { mutableStateOf(false) }

    val selectedName = candidates.firstOrNull { it.first == selectedPkg }?.second ?: selectedPkg

    LspDialog(onDismissRequest = onDismiss) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (scenePreview != null && !scenePreview.isRecycled) {
                Image(
                    bitmap = scenePreview.asImageBitmap(),
                    contentDescription = "场景特征",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(width = 42.dp, height = 36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF141618))
                        .border(0.8.dp, c.primary, RoundedCornerShape(8.dp))
                        .padding(2.dp),
                )
            }
            if (preview != null && !preview.isRecycled && preview !== scenePreview) {
                Image(
                    bitmap = preview.asImageBitmap(),
                    contentDescription = "按钮缩略图",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF141618))
                        .padding(3.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("保存为识别步骤", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                Text(
                    buildString {
                        append(if (scenePreview != null) "两段识别（页面+按钮）" else "OpenCV 找图步骤")
                        if (hasRoi) append(" · 已自动开启区域锁")
                    },
                    fontSize = 11.sp,
                    color = c.primary,
                )
            }
        }

        LspTextField(
            value = stepName,
            onValueChange = { stepName = it },
            label = "步骤名称",
            placeholder = "例如：打开工作台 / 确认提交",
        )

        Text("命中后动作", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.onSurfaceVariant)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LspChip("点击目标", act == RuleAct.TAP, modifier = Modifier.weight(1f), onClick = { act = RuleAct.TAP })
            LspChip("通知并点击", act == RuleAct.NOTIFY_AND_TAP, modifier = Modifier.weight(1f), onClick = { act = RuleAct.NOTIFY_AND_TAP })
            LspChip("仅提醒", act == RuleAct.NOTIFY, modifier = Modifier.weight(0.8f), onClick = { act = RuleAct.NOTIFY })
        }

        Text("归属哪个应用", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.onSurfaceVariant)
        if (candidates.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                candidates.forEach { (pkg, title) ->
                    LspChip(
                        text = title,
                        subtitle = if (pkg == foregroundPkg) "当前" else "",
                        selected = pkg == selectedPkg,
                        onClick = { selectedPkg = pkg },
                        leading = { CozyAppIcon(packageName = pkg, label = title, size = 20.dp) },
                    )
                }
            }
        }
        LspBadge(
            text = "+ 从已装应用里挑别的",
            bg = c.surfaceVariant,
            fg = c.onSurface,
            onClick = { pickingMore = true },
        )

        if (tasks.size > 1) {
            Text("添加到哪个流程", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.onSurfaceVariant)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                tasks.forEach { t ->
                    LspChip(t.name, selected = t.id == selectedTaskId, onClick = { selectedTaskId = t.id })
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, height = 42.dp, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton(
                text = "保存步骤",
                enabled = selectedPkg.isNotBlank(),
                kind = LspButtonKind.PRIMARY,
                height = 42.dp,
                modifier = Modifier.weight(1.3f),
                onClick = { onSave(selectedPkg, selectedName, selectedTaskId, stepName.trim(), act) },
            )
        }
    }

    if (pickingMore) {
        var installed by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
        var loaded by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            installed = loadAppsForPicker(context)
            loaded = true
        }
        if (loaded) {
            AppPickerDialog(
                apps = installed,
                onDismiss = { pickingMore = false },
                onPick = { entry ->
                    pickingMore = false
                    selectedPkg = entry.packageName
                    fgLabel = entry.label
                    onSave(entry.packageName, entry.label, "main", stepName.trim(), act)
                },
            )
        }
    }
}
