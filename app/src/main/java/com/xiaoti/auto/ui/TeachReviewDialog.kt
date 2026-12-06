package com.xiaoti.auto.ui

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.TeachRecorder
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.AppStore
import com.xiaoti.auto.rules.ChainAction
import com.xiaoti.auto.rules.LoopBlock
import com.xiaoti.auto.rules.RuleAct
import com.xiaoti.auto.rules.ScreenRule
import com.xiaoti.auto.rules.Task
import com.xiaoti.auto.rules.TemplateMatcher
import com.xiaoti.auto.rules.TemplateStore
import com.xiaoti.auto.vision.CaptureBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/**
 * 视觉录制示教审阅与一键生成弹窗：
 * - 展示每次点击自动生成的场景图 + 轮廓按钮图 + 自检分数；
 * - 支持一键「合并同页连点为动作链」、一键「整批包为循环块」、重框低分按钮与删掉误点；
 * - 保存后生成纯视觉识别步骤（两段识别 + ROI 区域锁），绝非死板坐标回放。
 */
@Composable
fun TeachReviewDialog(
    state: TeachRecorder.State,
    apps: List<AppProfile>,
    activePkg: String,
    onSaved: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = LspTheme.colors

    var selectedPkg by remember(apps, state.targetPackage, activePkg) {
        mutableStateOf(
            state.targetPackage.takeIf { it.isNotBlank() }
                ?: activePkg.takeIf { it.isNotBlank() }
                ?: apps.firstOrNull()?.packageName.orEmpty(),
        )
    }
    var pickedAppLabel by remember { mutableStateOf("") }
    var pickingMoreApp by remember { mutableStateOf(false) }
    val targetApp = apps.firstOrNull { it.packageName == selectedPkg }
    val tasks = targetApp?.tasks.orEmpty()
    var selectedTaskId by remember(selectedPkg, tasks) {
        mutableStateOf(tasks.firstOrNull()?.id ?: "main")
    }

    var mergeSamePageToChain by remember { mutableStateOf(true) }
    var wrapAsLoop by remember { mutableStateOf(false) }
    var loopTimes by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var recroppingStep by remember { mutableStateOf<TeachRecorder.RecordedStep?>(null) }
    var renamingStep by remember { mutableStateOf<TeachRecorder.RecordedStep?>(null) }

    val steps = state.steps

    LspDialog(onDismissRequest = onDismiss, maxHeight = 680.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("示教录制审阅（${steps.size} 步）", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                Text("已自动切出按钮图、整屏场景初筛与区域锁，低分步可点「重框」微调", fontSize = 11.sp, color = c.onSurfaceVariant)
            }
            LspBadge("放弃", bg = c.errorContainer, fg = c.onErrorContainer, onClick = onDismiss)
        }

        Text("保存到哪个应用", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.onSurfaceVariant)
        if (apps.isNotEmpty() || selectedPkg.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (selectedPkg.isNotBlank() && apps.none { it.packageName == selectedPkg }) {
                    LspChip(
                        text = pickedAppLabel.ifBlank { selectedPkg },
                        subtitle = "新应用",
                        selected = true,
                        onClick = {},
                        leading = { CozyAppIcon(packageName = selectedPkg, label = pickedAppLabel.ifBlank { selectedPkg }, size = 18.dp) },
                    )
                }
                apps.forEach { p ->
                    LspChip(
                        text = p.title,
                        selected = p.packageName == selectedPkg,
                        onClick = { selectedPkg = p.packageName; pickedAppLabel = p.title },
                        leading = { CozyAppIcon(packageName = p.packageName, label = p.title, size = 18.dp) },
                    )
                }
            }
        }
        LspBadge(
            text = "+ 选择其他已装应用",
            bg = c.surfaceVariant,
            fg = c.onSurface,
            onClick = { pickingMoreApp = true },
        )

        if (tasks.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                tasks.forEach { t ->
                    LspChip(t.name, selected = t.id == selectedTaskId, onClick = { selectedTaskId = t.id })
                }
            }
        }

        // 智能合并同页连点为动作链
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("合并同页连点为单卡动作链", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                Text("同一页面内 3 秒内的连续点击自动合并，减少卡片数量", fontSize = 11.sp, color = c.onSurfaceVariant)
            }
            Switch(
                checked = mergeSamePageToChain,
                onCheckedChange = { mergeSamePageToChain = it },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = c.onPrimary,
                    checkedTrackColor = c.primary,
                    uncheckedThumbColor = c.onSurfaceVariant,
                    uncheckedTrackColor = c.surfaceSubtle,
                    uncheckedBorderColor = Color.Transparent,
                ),
            )
        }

        // 一键包为循环块
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("将这批步骤自动打包为循环块", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                Text("适合每日签到、批量领取等需要多轮重复的流程", fontSize = 11.sp, color = c.onSurfaceVariant)
            }
            Switch(
                checked = wrapAsLoop,
                onCheckedChange = { wrapAsLoop = it },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = c.onPrimary,
                    checkedTrackColor = c.primary,
                    uncheckedThumbColor = c.onSurfaceVariant,
                    uncheckedTrackColor = c.surfaceSubtle,
                    uncheckedBorderColor = Color.Transparent,
                ),
            )
        }
        if (wrapAsLoop) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0 to "无限循环", 3 to "3次", 5 to "5次", 10 to "10次").forEach { (v, lbl) ->
                    LspChip(lbl, selected = loopTimes == v, modifier = Modifier.weight(1f), onClick = { loopTimes = v })
                }
            }
        }

        LspDivider()

        // 录制步骤列表
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            steps.forEachIndexed { idx, st ->
                val lowScore = st.selfScore < 0.72f
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surfaceVariant)
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 48.dp, height = 38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF141618))
                            .border(1.dp, if (lowScore) c.warning else c.primary, RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (!st.buttonBitmap.isRecycled) {
                            Image(
                                bitmap = st.buttonBitmap.asImageBitmap(),
                                contentDescription = "录制按钮",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().padding(2.dp),
                            )
                        }
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { renamingStep = st },
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = "${idx + 1}. ${st.autoName}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            LspBadge(
                                text = "自检 ${(st.selfScore * 100).toInt()}%",
                                bg = if (lowScore) c.warningContainer else c.primaryContainer,
                                fg = if (lowScore) c.onWarningContainer else c.onPrimaryContainer,
                            )
                        }
                        Text(
                            text = buildString {
                                if (mergeSamePageToChain && st.sameSceneAsPrev && idx > 0) append("↪ 将并入上一步动作链 · ")
                                append("等 ${"%.1f".format(st.deltaMs / 1000f)}s")
                                if (lowScore) append(" · 建议点重框")
                            },
                            fontSize = 10.sp,
                            color = if (lowScore) c.warning else c.onSurfaceVariant,
                        )
                    }

                    LspBadge("重框", bg = c.surface, fg = c.onSurface, onClick = { recroppingStep = st })
                    LspBadge("删", bg = c.errorContainer, fg = c.onErrorContainer, onClick = { TeachRecorder.removeStep(st.uid) })
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, height = 42.dp, modifier = Modifier.weight(0.8f), onClick = onDismiss)
            LspButton(
                text = if (saving) "正在生成…" else "一键生成识别步骤",
                enabled = steps.isNotEmpty() && selectedPkg.isNotBlank() && !saving,
                kind = LspButtonKind.PRIMARY,
                height = 42.dp,
                modifier = Modifier.weight(1.4f),
                onClick = {
                    saving = true
                    scope.launch {
                        val generatedCount = withContext(Dispatchers.IO) {
                            val builtRules = mutableListOf<ScreenRule>()
                            val baseTs = System.currentTimeMillis()
                            for ((idx, st) in steps.withIndex()) {
                                val norm = NormalizedCropRect(
                                    st.buttonNormRect.getOrElse(0) { 0f },
                                    st.buttonNormRect.getOrElse(1) { 0f },
                                    st.buttonNormRect.getOrElse(2) { 1f },
                                    st.buttonNormRect.getOrElse(3) { 1f },
                                )
                                val roi = norm.expandToSearchRoi(0.14f)
                                if (mergeSamePageToChain && st.sameSceneAsPrev && builtRules.isNotEmpty()) {
                                    val parent = builtRules.last()
                                    val cIdx = parent.chain.size
                                    val cFile = "${parent.id}_chain_$cIdx.png"
                                    val ok = !st.buttonBitmap.isRecycled && TemplateStore.saveNamed(context, cFile, st.buttonBitmap)
                                    val ca = ChainAction(
                                        id = "ch_${baseTs.toString(36)}_$idx",
                                        name = st.autoName,
                                        templateFile = if (ok) cFile else "",
                                        fixedNx = if (ok) -1f else st.tapNx,
                                        fixedNy = if (ok) -1f else st.tapNy,
                                        useRoi = ok,
                                        roiLeft = roi.left,
                                        roiTop = roi.top,
                                        roiRight = roi.right,
                                        roiBottom = roi.bottom,
                                        waitMs = st.deltaMs.toInt().coerceIn(450, 2500),
                                    )
                                    builtRules[builtRules.lastIndex] = parent.copy(chain = parent.chain + ca)
                                } else {
                                    val rId = "rule_${(baseTs + idx).toString(36)}"
                                    val sFile = if (!st.sceneBitmap.isRecycled && TemplateStore.saveNamed(context, "${rId}_scene.png", st.sceneBitmap)) {
                                        "${rId}_scene.png"
                                    } else ""
                                    val bFile = if (!st.buttonBitmap.isRecycled && TemplateStore.saveNamed(context, "$rId.png", st.buttonBitmap)) {
                                        listOf("$rId.png")
                                    } else emptyList()
                                    TemplateMatcher.invalidate(rId)
                                    builtRules += ScreenRule(
                                        id = rId,
                                        name = st.autoName,
                                        screenText = emptyList(),
                                        targetText = st.ocrHint,
                                        act = RuleAct.TAP,
                                        templateFiles = bFile,
                                        templateThreshold = 0.78f,
                                        sceneTemplateFile = sFile,
                                        sceneThreshold = 0.52f,
                                        sceneFullScreen = true,
                                        useSearchRegion = true,
                                        roiLeft = roi.left,
                                        roiTop = roi.top,
                                        roiRight = roi.right,
                                        roiBottom = roi.bottom,
                                    )
                                }
                            }

                            val existing = AppStore.loadAll(context).firstOrNull { it.packageName == selectedPkg }
                            if (selectedPkg.isNotBlank() && builtRules.isNotEmpty()) {
                                val newLoop = if (wrapAsLoop) {
                                    LoopBlock(
                                        id = "loop_${baseTs.toString(36)}",
                                        startRuleId = builtRules.first().id,
                                        endRuleId = builtRules.last().id,
                                        times = loopTimes,
                                    )
                                } else null

                                val updated = if (existing != null) {
                                    val taskList = existing.tasks.toMutableList()
                                    if (taskList.isEmpty()) {
                                        taskList.add(
                                            Task(
                                                id = "main",
                                                name = "默认流程",
                                                rules = builtRules,
                                                loops = listOfNotNull(newLoop),
                                            ),
                                        )
                                    } else {
                                        val tIdx = taskList.indexOfFirst { it.id == selectedTaskId }.takeIf { it >= 0 } ?: 0
                                        val curTask = taskList[tIdx]
                                        taskList[tIdx] = curTask.copy(
                                            rules = curTask.rules + builtRules,
                                            loops = curTask.loops + listOfNotNull(newLoop),
                                        )
                                    }
                                    existing.copy(tasks = taskList)
                                } else {
                                    val resolvedLabel = pickedAppLabel.ifBlank {
                                        runCatching {
                                            val ai = context.packageManager.getApplicationInfo(selectedPkg, 0)
                                            context.packageManager.getApplicationLabel(ai).toString()
                                        }.getOrDefault(selectedPkg)
                                    }
                                    AppProfile(
                                        packageName = selectedPkg,
                                        appName = resolvedLabel,
                                        tasks = listOf(
                                            Task(
                                                id = "main",
                                                name = "默认流程",
                                                rules = builtRules,
                                                loops = listOfNotNull(newLoop),
                                            ),
                                        ),
                                    )
                                }
                                AppStore.upsert(context, updated)
                                AutomationRunner.updateProfile(updated)
                                CaptureBridge.notifyAppsChanged()
                            }
                            builtRules.size
                        }
                        saving = false
                        TeachRecorder.cancel()
                        Toast.makeText(context, "已生成 $generatedCount 条视觉识别步骤！", Toast.LENGTH_LONG).show()
                        onSaved(selectedPkg)
                    }
                },
            )
        }
    }

    recroppingStep?.let { st ->
        if (!st.frame.isRecycled) {
            TemplateCropDialog(
                source = st.frame,
                title = "重框「${st.autoName}」按钮区域",
                confirmLabel = "应用选区",
                onDismiss = { recroppingStep = null },
                onConfirmWithRect = { cropped, rect ->
                    TeachRecorder.updateStepCrop(
                        uid = st.uid,
                        newButton = cropped,
                        newNormRect = floatArrayOf(rect.left, rect.top, rect.right, rect.bottom),
                    )
                    recroppingStep = null
                },
            )
        }
    }

    renamingStep?.let { st ->
        var text by remember(st.uid) { mutableStateOf(st.autoName) }
        LspDialog(onDismissRequest = { renamingStep = null }) {
            Text("重命名录制步骤", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
            LspTextField(value = text, onValueChange = { text = it }, label = "步骤名称", placeholder = "例如：点击确认")
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = { renamingStep = null })
                LspButton(
                    "确定",
                    kind = LspButtonKind.PRIMARY,
                    enabled = text.isNotBlank(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        TeachRecorder.renameStep(st.uid, text.trim())
                        renamingStep = null
                    },
                )
            }
        }
    }

    if (pickingMoreApp) {
        var installed by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
        var loaded by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            installed = loadAppsForPicker(context)
            loaded = true
        }
        if (loaded) {
            AppPickerDialog(
                apps = installed,
                onDismiss = { pickingMoreApp = false },
                onPick = { entry ->
                    pickingMoreApp = false
                    selectedPkg = entry.packageName
                    pickedAppLabel = entry.label
                },
            )
        }
    }
}
