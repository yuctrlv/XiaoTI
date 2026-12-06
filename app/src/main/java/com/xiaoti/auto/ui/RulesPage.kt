package com.xiaoti.auto.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import android.widget.Toast
import com.xiaoti.auto.R
import com.xiaoti.auto.analyze.Analyzer
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.automation.TeachRecorder
import com.xiaoti.auto.rules.AppProfile
import com.xiaoti.auto.rules.ChainAction
import com.xiaoti.auto.rules.LoopBlock
import com.xiaoti.auto.rules.RuleAct
import com.xiaoti.auto.rules.RuleScore
import com.xiaoti.auto.rules.ScreenRule
import com.xiaoti.auto.rules.StepRepeatMode
import com.xiaoti.auto.rules.Task
import com.xiaoti.auto.rules.TemplateMatcher
import com.xiaoti.auto.rules.TemplateStore
import com.xiaoti.auto.virtual.VirtualScreenClient
import com.xiaoti.auto.vision.LabImageLoader
import com.xiaoti.auto.vision.LabRecord
import com.xiaoti.auto.vision.RuleVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text

private enum class RuleMode { IMAGE, TEXT }
private enum class TapMode { MATCHED, FIXED }
private enum class ListToolMode { NORMAL, REORDER, SELECT }

private data class TemplateSlot(
    val uid: String,
    val bitmap: Bitmap,
)

private data class ChainSlot(
    val uid: String,
    val name: String = "",
    val bitmap: Bitmap? = null,
    val fixedNx: Float = -1f,
    val fixedNy: Float = -1f,
    val useRoi: Boolean = false,
    val roiLeft: Float = 0f,
    val roiTop: Float = 0f,
    val roiRight: Float = 1f,
    val roiBottom: Float = 1f,
    val waitMs: Int = 750,
    val timeoutMs: Int = 6000,
)

sealed interface RulesNav {
    data object Apps : RulesNav
    data class Rules(val packageName: String) : RulesNav
}

@Composable
fun RulesPage(
    modifier: Modifier = Modifier,
    apps: List<AppProfile>,
    nav: RulesNav,
    onNav: (RulesNav) -> Unit,
    auto: AutomationRunner.State,
    analysis: Analyzer.Snapshot,
    globalThreshold: Float,
    debugMode: Boolean = false,
    onChange: (AppProfile) -> Unit,
    onDelete: (String) -> Unit,
    onAddApp: () -> Unit,
) {
    Box(modifier = modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = nav,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                val forward = targetState is RulesNav.Rules
                val dir = if (forward) 1 else -1
                (slideInHorizontally(tween(220)) { w -> dir * w / 5 } + fadeIn(tween(180)))
                    .togetherWith(slideOutHorizontally(tween(160)) { w -> -dir * w / 8 } + fadeOut(tween(130)))
            },
            label = "rulesNav",
        ) { n ->
            when (n) {
                RulesNav.Apps -> AppListLevel(
                    apps = apps,
                    auto = auto,
                    onAddApp = onAddApp,
                    onOpen = { onNav(RulesNav.Rules(it)) },
                    onDelete = onDelete,
                )

                is RulesNav.Rules -> {
                    val profile = apps.firstOrNull { it.packageName == n.packageName }
                    if (profile == null) {
                        EmptyHint("找不到这个应用的配置") { onNav(RulesNav.Apps) }
                    } else if (profile.tasks.isEmpty()) {
                        LaunchedEffect(profile.packageName) {
                            onChange(profile.copy(tasks = listOf(Task(id = "main", name = "默认流程"))))
                        }
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("正在准备流程…", fontSize = 13.sp, color = LspTheme.colors.onSurfaceVariant)
                        }
                    } else {
                        RuleLevel(
                            profile = profile,
                            auto = auto,
                            analysis = analysis,
                            globalThreshold = globalThreshold,
                            debugMode = debugMode,
                            onBack = { onNav(RulesNav.Apps) },
                            onChange = onChange,
                            onDeleteApp = { onDelete(profile.packageName); onNav(RulesNav.Apps) },
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 第 1 层：应用列表

@Composable
private fun AppListLevel(
    apps: List<AppProfile>,
    auto: AutomationRunner.State,
    onAddApp: () -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val c = LspTheme.colors
    var pendingDelete by remember { mutableStateOf<AppProfile?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        LspTopBar(
            title = "步骤",
            subtitle = "按应用编排自动化流程 · 长按可删除",
            actions = {
                LspButton(
                    text = "+ 加应用",
                    kind = LspButtonKind.TONAL,
                    height = 36.dp,
                    fontSize = 13,
                    onClick = onAddApp,
                )
            },
        )

        if (apps.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                LspCard(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 28.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Image(
                            painter = painterResource(R.drawable.link_pixel),
                            contentDescription = "空状态像素林克",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(64.dp),
                        )
                        Text("还没有添加应用", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                        Text(
                            "添加一个手机里的 App 或游戏，按顺序编排「先认页面 → 再点按钮」步骤即可自动执行。",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = c.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        LspButton("+ 添加第一个应用", kind = LspButtonKind.PRIMARY, onClick = onAddApp)
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(apps, key = { it.packageName }) { p ->
                    val running = auto.running && auto.packageName == p.packageName
                    LspCard(
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                        onClick = { onOpen(p.packageName) },
                        onLongClick = { pendingDelete = p },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CozyAppIcon(packageName = p.packageName, label = p.title, size = 44.dp)
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        p.title,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = c.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (running) LspBadge("运行中", bg = c.primary, fg = c.onPrimary)
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    LspBadge(
                                        text = "${p.tasks.size} 个流程 · ${p.stepTotal} 步",
                                        bg = if (p.stepTotal > 0) c.primaryContainer else c.surfaceVariant,
                                        fg = if (p.stepTotal > 0) c.onPrimaryContainer else c.onSurfaceVariant,
                                    )
                                    Text(
                                        p.packageName,
                                        fontSize = 11.sp,
                                        color = c.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Text("›", fontSize = 20.sp, color = c.onSurfaceVariant.copy(alpha = 0.65f))
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { p ->
        LspConfirmDialog(
            title = "删除「${p.title}」？",
            message = "该应用下的 ${p.tasks.size} 个流程、共 ${p.stepTotal} 条步骤与模板图会一并删除，无法撤销。",
            confirmText = "确认删除",
            onConfirm = {
                pendingDelete = null
                onDelete(p.packageName)
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

// ---------------------------------------------------------------- 第 2 层：全新零重叠时间线流程页

@Composable
private fun RuleLevel(
    profile: AppProfile,
    auto: AutomationRunner.State,
    analysis: Analyzer.Snapshot,
    globalThreshold: Float,
    debugMode: Boolean,
    onBack: () -> Unit,
    onChange: (AppProfile) -> Unit,
    onDeleteApp: () -> Unit,
) {
    val c = LspTheme.colors
    val context = LocalContext.current

    var activeTaskId by remember(profile.packageName) { mutableStateOf(profile.tasks.first().id) }
    val task = profile.tasks.firstOrNull { it.id == activeTaskId } ?: profile.tasks.first()

    var editorOpen by remember { mutableStateOf(false) }
    var editorRule by remember { mutableStateOf<ScreenRule?>(null) }

    var toolMode by remember { mutableStateOf(ListToolMode.NORMAL) }
    var selected by remember { mutableStateOf(setOf<String>()) }

    var confirmDeleteApp by remember { mutableStateOf(false) }
    var quickActionRule by remember { mutableStateOf<ScreenRule?>(null) }
    var quickRepeatRule by remember { mutableStateOf<ScreenRule?>(null) }
    var pendingDeleteRules by remember { mutableStateOf(setOf<String>()) }
    var showTestRecords by remember { mutableStateOf(false) }
    var editingLoop by remember { mutableStateOf<LoopBlock?>(null) }
    var pendingDeleteLoop by remember { mutableStateOf<LoopBlock?>(null) }

    var showAddTaskDialog by remember { mutableStateOf(false) }
    var editingTask by remember { mutableStateOf<Task?>(null) }
    var pendingDeleteTask by remember { mutableStateOf<Task?>(null) }
    val expandedGroups = remember(profile.packageName, task.id) { mutableStateMapOf<String, Boolean>() }
    var mergingRuleIds by remember { mutableStateOf<Set<String>?>(null) }
    var renamingGroup by remember { mutableStateOf<Pair<String, Set<String>>?>(null) }
    val existingGroups = remember(task.rules) { task.rules.map { it.groupName }.filter { it.isNotBlank() }.distinct() }

    fun applyProfile(nextProfile: AppProfile) {
        onChange(nextProfile)
        AutomationRunner.updateProfile(nextProfile)
    }

    fun applyRules(next: List<ScreenRule>) {
        applyProfile(
            profile.copy(
                tasks = profile.tasks.map { if (it.id == task.id) it.copy(rules = next) else it },
            ),
        )
    }

    fun applyLoops(next: List<LoopBlock>) {
        applyProfile(
            profile.copy(
                tasks = profile.tasks.map { if (it.id == task.id) it.copy(loops = next) else it },
            ),
        )
    }

    fun moveRule(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in task.rules.indices || toIndex !in task.rules.indices || fromIndex == toIndex) return
        val next = task.rules.toMutableList()
        next.add(toIndex, next.removeAt(fromIndex))
        applyRules(next)
    }

    fun duplicateRule(src: ScreenRule) {
        val dupId = newId("rule")
        val copiedFiles = src.templateFiles.mapIndexedNotNull { idx, fileName ->
            val bmp = TemplateStore.loadNamed(context, fileName) ?: return@mapIndexedNotNull null
            val outName = "${dupId}_$idx.png"
            val ok = TemplateStore.saveNamed(context, outName, bmp)
            if (!bmp.isRecycled) bmp.recycle()
            if (ok) outName else null
        }
        val copiedScene = if (src.sceneTemplateFile.isNotBlank()) {
            val sb = TemplateStore.loadNamed(context, src.sceneTemplateFile)
            val sName = "${dupId}_scene.png"
            val ok = sb != null && TemplateStore.saveNamed(context, sName, sb)
            sb?.let { if (!it.isRecycled) it.recycle() }
            if (ok) sName else ""
        } else {
            ""
        }
        val copiedChain = src.chain.mapIndexed { idx, ca ->
            if (ca.templateFile.isNotBlank()) {
                val cb = TemplateStore.loadNamed(context, ca.templateFile)
                val cName = "${dupId}_chain_$idx.png"
                val ok = cb != null && TemplateStore.saveNamed(context, cName, cb)
                cb?.let { if (!it.isRecycled) it.recycle() }
                ca.copy(id = newId("ch"), templateFile = if (ok) cName else "")
            } else {
                ca.copy(id = newId("ch"))
            }
        }
        val dup = src.copy(
            id = dupId,
            name = (src.name.ifBlank { src.displayName }) + "（副本）",
            templateFiles = copiedFiles,
            sceneTemplateFile = copiedScene,
            chain = copiedChain,
        )
        val idx = task.rules.indexOfFirst { it.id == src.id }
        val next = task.rules.toMutableList()
        if (idx >= 0) next.add(idx + 1, dup) else next.add(dup)
        applyRules(next)
    }

    BackHandler(enabled = editorOpen || toolMode != ListToolMode.NORMAL) {
        when {
            editorOpen -> {
                editorOpen = false
                editorRule = null
            }
            toolMode != ListToolMode.NORMAL -> {
                toolMode = ListToolMode.NORMAL
                selected = emptySet()
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 顶栏（干净分工：普通 / 排序 / 多选）
            LspTopBar(
                title = when (toolMode) {
                    ListToolMode.SELECT -> "已选 ${selected.size} 项"
                    ListToolMode.REORDER -> "调整执行顺序"
                    ListToolMode.NORMAL -> profile.title
                },
                subtitle = when (toolMode) {
                    ListToolMode.SELECT -> "勾选步骤后可合并合集、设为循环或批量删除"
                    ListToolMode.REORDER -> "点击每步右侧 ↑ / ↓ 精准调整顺序"
                    ListToolMode.NORMAL -> "${task.name} · ${task.stepCount}/${task.rules.size} 步启用 · 长按卡片更多操作"
                },
                navigationIcon = if (toolMode != ListToolMode.NORMAL) Icons.Filled.Close else Icons.Filled.ArrowBack,
                onNavigationClick = {
                    if (toolMode != ListToolMode.NORMAL) {
                        toolMode = ListToolMode.NORMAL
                        selected = emptySet()
                    } else {
                        onBack()
                    }
                },
                actions = {
                    when (toolMode) {
                        ListToolMode.SELECT -> {
                            LspButton(
                                text = "合并合集",
                                kind = LspButtonKind.PRIMARY,
                                enabled = selected.isNotEmpty(),
                                height = 34.dp,
                                fontSize = 12,
                                onClick = { mergingRuleIds = selected },
                            )
                            LspButton(
                                text = "设为循环",
                                kind = LspButtonKind.TONAL,
                                enabled = selected.isNotEmpty(),
                                height = 34.dp,
                                fontSize = 12,
                                onClick = {
                                    val idxs = task.rules.mapIndexedNotNull { i, r -> if (r.id in selected) i else null }
                                    if (idxs.isNotEmpty()) {
                                        val sRule = task.rules[idxs.min()]
                                        val eRule = task.rules[idxs.max()]
                                        editingLoop = LoopBlock(
                                            id = newId("loop"),
                                            startRuleId = sRule.id,
                                            endRuleId = eRule.id,
                                            times = 0,
                                            untilRuleId = "",
                                        )
                                    }
                                },
                            )
                            LspButton(
                                text = "删除",
                                kind = LspButtonKind.DANGER,
                                enabled = selected.isNotEmpty(),
                                height = 34.dp,
                                fontSize = 12,
                                onClick = { pendingDeleteRules = selected },
                            )
                        }
                        ListToolMode.REORDER -> {
                            LspButton(
                                text = "完成",
                                kind = LspButtonKind.PRIMARY,
                                height = 34.dp,
                                fontSize = 12,
                                onClick = { toolMode = ListToolMode.NORMAL },
                            )
                        }
                        ListToolMode.NORMAL -> {
                            if (debugMode) {
                                LspBadge(
                                    text = "测试记录",
                                    bg = c.secondaryContainer,
                                    fg = c.onSecondaryContainer,
                                    onClick = { showTestRecords = true },
                                )
                            }
                            if (task.rules.size >= 2) {
                                LspBadge(
                                    text = "排序",
                                    bg = c.primaryContainer,
                                    fg = c.onPrimaryContainer,
                                    onClick = { toolMode = ListToolMode.REORDER },
                                )
                            }
                            if (task.rules.isNotEmpty()) {
                                LspBadge(
                                    text = "多选",
                                    bg = c.surfaceVariant,
                                    fg = c.onSurface,
                                    onClick = { toolMode = ListToolMode.SELECT },
                                )
                            }
                        }
                    }
                },
            )

            // 全新 LazyColumn 时间线列表（严格 key = rule.id，100% 根治卡片重叠 Bug！）
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 24.dp),
            ) {
                // 多流程切换条
                item(key = "__task_tabs__") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        profile.tasks.forEach { t ->
                            LspChip(
                                text = t.name,
                                subtitle = if (t.enabled) "${t.stepCount}步" else "已停",
                                selected = t.id == task.id,
                                onClick = {
                                    activeTaskId = t.id
                                    toolMode = ListToolMode.NORMAL
                                    selected = emptySet()
                                },
                            )
                        }
                        LspChip(
                            text = "新建流程",
                            selected = false,
                            leading = {
                                Icon(Icons.Filled.Add, contentDescription = null, tint = c.primary, modifier = Modifier.size(16.dp))
                            },
                            onClick = { showAddTaskDialog = true },
                        )
                    }
                }

                // 当前流程控制卡 + 新增一步按钮
                if (toolMode == ListToolMode.NORMAL) {
                    item(key = "__task_header__") {
                        Column(
                            modifier = Modifier.padding(bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            LspCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("当前流程：${task.name}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                                        Text(
                                            if (task.enabled) "自动运行时按下方顺序依次执行" else "此流程已暂停",
                                            fontSize = 11.sp,
                                            color = c.onSurfaceVariant,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(c.surfaceVariant)
                                            .clickable { editingTask = task },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(Icons.Filled.Edit, contentDescription = "重命名", tint = c.onSurface, modifier = Modifier.size(16.dp))
                                    }
                                    if (profile.tasks.size > 1) {
                                        Box(
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(c.errorContainer)
                                                .clickable { pendingDeleteTask = task },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(Icons.Filled.Delete, contentDescription = "删除流程", tint = c.onErrorContainer, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                    Switch(
                                        checked = task.enabled,
                                        onCheckedChange = { on ->
                                            applyProfile(
                                                profile.copy(tasks = profile.tasks.map { if (it.id == task.id) it.copy(enabled = on) else it }),
                                            )
                                        },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = c.onPrimary,
                                            checkedTrackColor = c.primary,
                                            uncheckedThumbColor = c.onSurfaceVariant,
                                            uncheckedTrackColor = c.surfaceSubtle,
                                            uncheckedBorderColor = Color.Transparent,
                                        ),
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                LspButton(
                                    text = "+ 新增一步",
                                    kind = LspButtonKind.PRIMARY,
                                    height = 46.dp,
                                    fontSize = 14,
                                    modifier = Modifier.weight(1.1f),
                                    onClick = {
                                        editorRule = null
                                        editorOpen = true
                                    },
                                )
                                LspButton(
                                    text = "🔴 录制示教",
                                    kind = LspButtonKind.TONAL,
                                    height = 46.dp,
                                    fontSize = 14,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val dispReady = VirtualScreenClient.state.value.displayId >= 0
                                        if (!dispReady) {
                                            Toast.makeText(context, "请先在首页启动副屏并打开目标应用，再开始录制示教", Toast.LENGTH_LONG).show()
                                        } else if (!OverlayPanel.canShow(context)) {
                                            Toast.makeText(context, "请先在设置开启悬浮窗权限，录制示教会在小窗画面里进行", Toast.LENGTH_LONG).show()
                                        } else {
                                            TeachRecorder.startRecording(profile.packageName)
                                            OverlayPanel.show(context, startExpanded = true)
                                            Toast.makeText(context, "已开始示教录制，直接在悬浮小窗副屏画面里正常点一遍即可！", Toast.LENGTH_LONG).show()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                // 空步骤提示
                if (task.rules.isEmpty()) {
                    item(key = "__empty_steps__") {
                        LspCard(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Image(
                                    painter = painterResource(R.drawable.link_pixel),
                                    contentDescription = "空步骤",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.size(56.dp),
                                )
                                Text("这个流程还没有步骤", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                                Text(
                                    "点上方「+ 新增一步」，上传一张游戏/App 整屏截图，即可一站式框出「页面特征 + 目标按钮」。",
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = c.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                // 流程时间线步骤卡片（支持规则合集折叠、循环块标识与平滑排序）
                val timelineItems = buildTimelineItems(task.rules, flatMode = toolMode != ListToolMode.NORMAL)
                itemsIndexed(timelineItems, key = { _, item -> item.key }) { itemPos, item ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(),
                    ) {
                        if (itemPos > 0) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 24.dp, top = 2.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(2.dp)
                                        .height(14.dp)
                                        .background(c.primary.copy(alpha = 0.35f)),
                                )
                                Text("↓", fontSize = 11.sp, color = c.onSurfaceVariant.copy(alpha = 0.55f))
                            }
                        }

                        when (item) {
                            is TimelineItem.Single -> {
                                val index = item.index
                                val rule = item.rule
                                val startingLoop = task.loops.firstOrNull { it.startRuleId == rule.id }
                                val inLoop = task.loops.any { lp ->
                                    val s = task.rules.indexOfFirst { it.id == lp.startRuleId }
                                    val e = task.rules.indexOfFirst { it.id == lp.endRuleId }
                                    s >= 0 && e >= s && index in s..e
                                }
                                if (startingLoop != null) {
                                    val endIdx = task.rules.indexOfFirst { it.id == startingLoop.endRuleId }
                                    val untilName = startingLoop.untilRuleId
                                        .takeIf { it.isNotBlank() }
                                        ?.let { uid -> task.rules.firstOrNull { it.id == uid }?.displayName }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 6.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(c.primaryContainer.copy(alpha = 0.72f))
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = buildString {
                                                append("🔁 循环 第 ${index + 1}~${if (endIdx >= 0) endIdx + 1 else index + 1} 步 · ")
                                                append(if (startingLoop.times <= 0) "不限次" else "${startingLoop.times}次")
                                                if (!untilName.isNullOrBlank()) append(" · 见「$untilName」停")
                                            },
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = c.onPrimaryContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        LspBadge(
                                            text = "编辑",
                                            bg = c.surface,
                                            fg = c.onSurface,
                                            onClick = { editingLoop = startingLoop },
                                        )
                                        LspBadge(
                                            text = "解除",
                                            bg = c.errorContainer,
                                            fg = c.onErrorContainer,
                                            onClick = { pendingDeleteLoop = startingLoop },
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (inLoop) {
                                        Box(
                                            modifier = Modifier
                                                .width(3.dp)
                                                .height(64.dp)
                                                .clip(RoundedCornerShape(2.dp))
                                                .background(c.primary),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    Box(modifier = Modifier.weight(1f)) {
                                        FlowStepCard(
                                            index = index + 1,
                                            total = task.rules.size,
                                            rule = rule,
                                            globalThreshold = globalThreshold,
                                            running = auto.running && auto.taskId == task.id &&
                                                (auto.stepRuleId == rule.id || (auto.stepRuleId.isBlank() && auto.stepName == rule.displayName)),
                                            score = analysis.scoreOf(rule.id),
                                            toolMode = toolMode,
                                            selected = rule.id in selected,
                                            onEdit = {
                                                editorRule = rule
                                                editorOpen = true
                                            },
                                            onLongPress = { quickActionRule = rule },
                                            onQuickRepeat = { quickRepeatRule = rule },
                                            onSelectToggle = {
                                                selected = if (rule.id in selected) selected - rule.id else selected + rule.id
                                            },
                                            onMoveUp = { moveRule(index, index - 1) },
                                            onMoveDown = { moveRule(index, index + 1) },
                                            onToggle = { on ->
                                                applyRules(task.rules.map { if (it.id == rule.id) it.copy(enabled = on) else it })
                                            },
                                        )
                                    }
                                }
                            }

                            is TimelineItem.Collection -> {
                                val expanded = expandedGroups[item.key] == true
                                val memberIds = item.members.map { it.value.id }.toSet()
                                val anyRunning = auto.running && auto.taskId == task.id &&
                                    item.members.any { (_, r) ->
                                        auto.stepRuleId == r.id || (auto.stepRuleId.isBlank() && auto.stepName == r.displayName)
                                    }
                                RuleCollectionCard(
                                    groupName = item.groupName,
                                    members = item.members,
                                    totalRules = task.rules.size,
                                    expanded = expanded,
                                    anyRunning = anyRunning,
                                    globalThreshold = globalThreshold,
                                    auto = auto,
                                    taskId = task.id,
                                    analysis = analysis,
                                    onToggleExpand = { expandedGroups[item.key] = !expanded },
                                    onToggleAll = { on ->
                                        applyRules(task.rules.map { if (it.id in memberIds) it.copy(enabled = on) else it })
                                    },
                                    onRename = { renamingGroup = item.groupName to memberIds },
                                    onUngroup = {
                                        applyRules(task.rules.map { if (it.id in memberIds) it.copy(groupName = "") else it })
                                        Toast.makeText(context, "已拆散合集「${item.groupName}」", Toast.LENGTH_SHORT).show()
                                    },
                                    onEditRule = { r ->
                                        editorRule = r
                                        editorOpen = true
                                    },
                                    onLongPressRule = { r -> quickActionRule = r },
                                    onQuickRepeatRule = { r -> quickRepeatRule = r },
                                    onToggleRule = { r, on ->
                                        applyRules(task.rules.map { if (it.id == r.id) it.copy(enabled = on) else it })
                                    },
                                )
                            }
                        }
                    }
                }

                // 底部删除应用按钮
                item(key = "__delete_app__") {
                    Spacer(Modifier.height(18.dp))
                    LspButton(
                        text = "删除「${profile.title}」的全部配置",
                        kind = LspButtonKind.DANGER,
                        height = 42.dp,
                        fontSize = 13,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { confirmDeleteApp = true },
                    )
                }
            }
        }

        // 全屏专业步骤编辑器（丝滑右滑过渡动画）
        AnimatedVisibility(
            visible = editorOpen,
            modifier = Modifier.fillMaxSize().zIndex(8f),
            enter = slideInHorizontally(tween(240)) { it / 3 } + fadeIn(tween(190)),
            exit = slideOutHorizontally(tween(200)) { it / 3 } + fadeOut(tween(150)),
        ) {
            val stepNum = editorRule?.let { cur ->
                val idx = task.rules.indexOfFirst { it.id == cur.id }
                if (idx >= 0) idx + 1 else task.rules.size + 1
            } ?: (task.rules.size + 1)
            RuleEditorScreen(
                packageName = profile.packageName,
                taskId = task.id,
                stepNumber = stepNum,
                rule = editorRule,
                globalThreshold = globalThreshold,
                debugMode = debugMode,
                existingGroups = existingGroups,
                onOpenTestRecords = { showTestRecords = true },
                onBack = {
                    editorOpen = false
                    editorRule = null
                },
                onSave = { saved ->
                    val exists = task.rules.any { it.id == saved.id }
                    if (exists) {
                        applyRules(task.rules.map { if (it.id == saved.id) saved else it })
                    } else {
                        applyRules(task.rules + saved)
                    }
                    editorOpen = false
                    editorRule = null
                },
                onDuplicate = editorRule?.let { cur ->
                    {
                        duplicateRule(cur)
                        editorOpen = false
                        editorRule = null
                    }
                },
                onDelete = editorRule?.let { cur ->
                    {
                        editorOpen = false
                        editorRule = null
                        pendingDeleteRules = setOf(cur.id)
                    }
                },
            )
        }
    }

    // 长按步骤快捷操作弹窗（上移 / 下移 / 复制 / 删除）
    quickActionRule?.let { r ->
        val idx = task.rules.indexOfFirst { it.id == r.id }
        LspDialog(onDismissRequest = { quickActionRule = null }) {
            Text(r.displayName, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
            Text("第 ${idx + 1} 步 · ${r.describe()}", fontSize = 12.sp, color = c.onSurfaceVariant)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LspButton(
                    text = "↑ 上移",
                    kind = LspButtonKind.OUTLINED,
                    enabled = idx > 0,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        moveRule(idx, idx - 1)
                        quickActionRule = null
                    },
                )
                LspButton(
                    text = "↓ 下移",
                    kind = LspButtonKind.OUTLINED,
                    enabled = idx in 0 until task.rules.lastIndex,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        moveRule(idx, idx + 1)
                        quickActionRule = null
                    },
                )
            }
            if (r.isTapAction) {
                LspButton(
                    text = "🔁 设置单步重复（当前：${r.repeatBadgeText}）",
                    kind = LspButtonKind.TONAL,
                    height = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        quickActionRule = null
                        quickRepeatRule = r
                    },
                )
            }
            if (debugMode && r.enabled) {
                LspButton(
                    text = "⚡ 同步执行进度到第 ${idx + 1} 步",
                    kind = LspButtonKind.PRIMARY,
                    height = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val live = AutomationRunner.syncToRule(
                            context = context,
                            packageName = profile.packageName,
                            taskId = task.id,
                            ruleId = r.id,
                            alreadyActed = false,
                        )
                        Toast.makeText(
                            context,
                            if (live) "已实时将运行进度同步到第 ${idx + 1} 步「${r.displayName}」"
                            else "已保存断点至第 ${idx + 1} 步「${r.displayName}」（下次运行直接从此步开始）",
                            Toast.LENGTH_SHORT,
                        ).show()
                        quickActionRule = null
                    },
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LspButton(
                    text = if (r.groupName.isBlank()) "📁 加入合集" else "📁 修改合集",
                    kind = LspButtonKind.OUTLINED,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        quickActionRule = null
                        mergingRuleIds = setOf(r.id)
                    },
                )
                if (r.groupName.isNotBlank()) {
                    LspButton(
                        text = "移出合集",
                        kind = LspButtonKind.OUTLINED,
                        height = 40.dp,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            applyRules(task.rules.map { if (it.id == r.id) it.copy(groupName = "") else it })
                            quickActionRule = null
                        },
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LspButton(
                    text = "复制此步",
                    kind = LspButtonKind.TONAL,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        duplicateRule(r)
                        quickActionRule = null
                    },
                )
                LspButton(
                    text = "删除此步",
                    kind = LspButtonKind.DANGER,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        quickActionRule = null
                        pendingDeleteRules = setOf(r.id)
                    },
                )
            }
        }
    }

    if (showAddTaskDialog) {
        TaskNameDialog(
            title = "新建流程",
            initial = "流程 ${profile.tasks.size + 1}",
            confirmText = "创建",
            onDismiss = { showAddTaskDialog = false },
            onConfirm = { name ->
                val newTask = Task(id = newId("task"), name = name)
                applyProfile(profile.copy(tasks = profile.tasks + newTask))
                activeTaskId = newTask.id
                showAddTaskDialog = false
            },
        )
    }

    editingTask?.let { t ->
        TaskNameDialog(
            title = "重命名流程",
            initial = t.name,
            confirmText = "保存",
            onDismiss = { editingTask = null },
            onConfirm = { name ->
                applyProfile(profile.copy(tasks = profile.tasks.map { if (it.id == t.id) it.copy(name = name) else it }))
                editingTask = null
            },
        )
    }

    pendingDeleteTask?.let { t ->
        LspConfirmDialog(
            title = "删除流程「${t.name}」？",
            message = "该流程下的 ${t.rules.size} 条步骤和模板图会被一并删除，无法撤销 你确定吗",
            confirmText = "确认删除",
            onConfirm = {
                t.rules.forEach {
                    TemplateStore.delete(context, it.id)
                    TemplateMatcher.invalidate(it.id)
                }
                val remaining = profile.tasks.filterNot { it.id == t.id }
                applyProfile(profile.copy(tasks = remaining))
                activeTaskId = remaining.firstOrNull()?.id.orEmpty()
                pendingDeleteTask = null
            },
            onDismiss = { pendingDeleteTask = null },
        )
    }

    if (pendingDeleteRules.isNotEmpty()) {
        val names = task.rules.filter { it.id in pendingDeleteRules }.map { it.displayName }
        LspConfirmDialog(
            title = if (names.size == 1) "删除「${names.first()}」？" else "删除这 ${names.size} 条步骤？",
            message = "删除后无法撤销，对应场景图与模板图也会一并清理。",
            confirmText = "确认删除",
            onConfirm = {
                task.rules.filter { it.id in pendingDeleteRules }.forEach {
                    TemplateStore.delete(context, it.id)
                    TemplateMatcher.invalidate(it.id)
                }
                applyRules(task.rules.filterNot { it.id in pendingDeleteRules })
                pendingDeleteRules = emptySet()
                toolMode = ListToolMode.NORMAL
                selected = emptySet()
            },
            onDismiss = { pendingDeleteRules = emptySet() },
        )
    }

    if (confirmDeleteApp) {
        LspConfirmDialog(
            title = "删除「${profile.title}」的全部配置？",
            message = "该应用下的所有流程与步骤将全部清空，无法撤销。",
            confirmText = "确认删除",
            onConfirm = {
                confirmDeleteApp = false
                onDeleteApp()
            },
            onDismiss = { confirmDeleteApp = false },
        )
    }

    if (showTestRecords) {
        TestRecordsListDialog(onDismiss = { showTestRecords = false })
    }

    mergingRuleIds?.let { ids ->
        val firstRule = task.rules.firstOrNull { it.id in ids }
        MergeCollectionDialog(
            title = if (ids.size == 1) "设置所属合集" else "合并 ${ids.size} 步为规则合集",
            initialName = firstRule?.groupName.orEmpty(),
            existingGroups = existingGroups,
            onDismiss = { mergingRuleIds = null },
            onConfirm = { chosen ->
                val clean = chosen.trim()
                if (ids.size > 1) {
                    val firstIdx = task.rules.indexOfFirst { it.id in ids }.coerceAtLeast(0)
                    val picked = task.rules.filter { it.id in ids }.map { it.copy(groupName = clean) }
                    val before = task.rules.take(firstIdx).filter { it.id !in ids }
                    val after = task.rules.drop(firstIdx).filter { it.id !in ids }
                    applyRules(before + picked + after)
                } else {
                    applyRules(task.rules.map { if (it.id in ids) it.copy(groupName = clean) else it })
                }
                mergingRuleIds = null
                toolMode = ListToolMode.NORMAL
                selected = emptySet()
                Toast.makeText(context, "已归入合集「$clean」", Toast.LENGTH_SHORT).show()
            },
        )
    }

    renamingGroup?.let { (oldName, memberIds) ->
        MergeCollectionDialog(
            title = "重命名合集",
            initialName = oldName,
            existingGroups = existingGroups.filter { it != oldName },
            onDismiss = { renamingGroup = null },
            onConfirm = { nextName ->
                val clean = nextName.trim()
                applyRules(task.rules.map { if (it.id in memberIds) it.copy(groupName = clean) else it })
                renamingGroup = null
            },
        )
    }

    editingLoop?.let { lp ->
        LoopBlockDialog(
            initial = lp,
            rules = task.rules,
            onDismiss = { editingLoop = null },
            onConfirm = { saved ->
                val exists = task.loops.any { it.id == saved.id }
                val next = if (exists) task.loops.map { if (it.id == saved.id) saved else it } else task.loops + saved
                applyLoops(next)
                editingLoop = null
                toolMode = ListToolMode.NORMAL
                selected = emptySet()
            },
        )
    }

    quickRepeatRule?.let { r ->
        QuickRepeatDialog(
            rule = r,
            onDismiss = { quickRepeatRule = null },
            onSave = { mode, count, intervalMs ->
                applyRules(
                    task.rules.map {
                        if (it.id == r.id) it.copy(
                            repeatMode = mode,
                            repeatCount = count,
                            repeatIntervalMs = intervalMs,
                        ) else it
                    },
                )
                quickRepeatRule = null
            },
        )
    }

    pendingDeleteLoop?.let { lp ->
        LspConfirmDialog(
            title = "解除这个循环块？",
            message = "只会取消循环标记，里面的步骤本身不会被删除。",
            confirmText = "确认解除",
            danger = false,
            onConfirm = {
                applyLoops(task.loops.filterNot { it.id == lp.id })
                pendingDeleteLoop = null
            },
            onDismiss = { pendingDeleteLoop = null },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FlowStepCard(
    index: Int,
    total: Int,
    rule: ScreenRule,
    globalThreshold: Float,
    running: Boolean,
    score: RuleScore?,
    toolMode: ListToolMode,
    selected: Boolean,
    onEdit: () -> Unit,
    onLongPress: () -> Unit,
    onQuickRepeat: (() -> Unit)? = null,
    onSelectToggle: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val c = LspTheme.colors
    val context = LocalContext.current
    val firstTplFile = rule.templateFiles.firstOrNull().orEmpty()
    val sceneFile = rule.sceneTemplateFile

    val tplThumb by produceState<Bitmap?>(initialValue = null, firstTplFile, rule.id) {
        value = if (firstTplFile.isNotBlank()) withContext(Dispatchers.IO) { TemplateStore.loadNamed(context, firstTplFile) } else null
    }
    val sceneThumb by produceState<Bitmap?>(initialValue = null, sceneFile, rule.id) {
        value = if (sceneFile.isNotBlank()) withContext(Dispatchers.IO) { TemplateStore.loadNamed(context, sceneFile) } else null
    }

    LspCard(
        containerColor = if (running) c.primaryContainer.copy(alpha = 0.55f) else c.surface,
        contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (rule.enabled || toolMode != ListToolMode.NORMAL) 1f else 0.55f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (toolMode == ListToolMode.SELECT) {
                Checkbox(checked = selected, onCheckedChange = { onSelectToggle() })
            } else {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(if (running) c.primary else if (rule.enabled) c.primaryContainer else c.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "$index",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (running) c.onPrimary else if (rule.enabled) c.onPrimaryContainer else c.onSurfaceVariant,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(
                        when (toolMode) {
                            ListToolMode.SELECT -> Modifier.clickable(onClick = onSelectToggle)
                            ListToolMode.REORDER -> Modifier
                            ListToolMode.NORMAL -> Modifier.combinedClickable(onClick = onEdit, onLongClick = onLongPress)
                        },
                    ),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                // 标题 + 关键特性标签
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        rule.displayName,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = c.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (toolMode != ListToolMode.NORMAL && rule.groupName.isNotBlank()) {
                        LspBadge("📁 ${rule.groupName}", bg = c.surfaceVariant, fg = c.onSurfaceVariant)
                    }
                    if (rule.hasSceneGate) {
                        LspBadge("两段", bg = c.primaryContainer, fg = c.onPrimaryContainer)
                    }
                    if (rule.chain.isNotEmpty()) {
                        LspBadge("串联+${rule.chain.size}", bg = c.primaryContainer, fg = c.onPrimaryContainer)
                    }
                    if (rule.hasValidRoi) {
                        LspBadge("区域锁", bg = c.secondaryContainer, fg = c.onSecondaryContainer)
                    }
                    if (rule.act == RuleAct.NOTIFY_AND_TAP) {
                        LspBadge("通知+点击", bg = c.warningContainer, fg = c.onWarningContainer)
                    } else if (rule.act == RuleAct.NOTIFY) {
                        LspBadge("仅提醒", bg = c.warningContainer, fg = c.onWarningContainer)
                    }
                    if (rule.isTapAction && toolMode == ListToolMode.NORMAL && onQuickRepeat != null) {
                        val isMulti = rule.repeatMode != StepRepeatMode.TIMES || rule.repeatCount > 1
                        LspBadge(
                            text = rule.repeatBadgeText,
                            bg = if (isMulti) c.primary else c.surfaceVariant,
                            fg = if (isMulti) c.onPrimary else c.onSurfaceVariant,
                            onClick = onQuickRepeat,
                        )
                    }
                }

                // 缩略图 + 动作描述 + 置信度
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (sceneThumb != null && !sceneThumb!!.isRecycled) {
                        Image(
                            bitmap = sceneThumb!!.asImageBitmap(),
                            contentDescription = "页面特征图",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .size(width = 36.dp, height = 26.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF141618))
                                .border(0.8.dp, c.primary.copy(alpha = 0.6f), RoundedCornerShape(6.dp)),
                        )
                        if (tplThumb != null) {
                            Text("→", fontSize = 10.sp, color = c.onSurfaceVariant)
                        }
                    }
                    if (tplThumb != null && !tplThumb!!.isRecycled) {
                        Image(
                            bitmap = tplThumb!!.asImageBitmap(),
                            contentDescription = "目标按钮图",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .size(width = 42.dp, height = 26.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF141618))
                                .border(0.8.dp, c.divider, RoundedCornerShape(6.dp)),
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            rule.describe(),
                            fontSize = 11.sp,
                            color = c.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val thr = if (rule.customThreshold) rule.templateThreshold else globalThreshold
                            Text(
                                if (rule.templateFiles.isNotEmpty() || rule.hasSceneGate) {
                                    "阈值 ${(thr * 100).toInt()}%" + if (rule.templateFiles.size > 1) " · ${rule.templateFiles.size}张图" else ""
                                } else {
                                    rule.screenText.joinToString("+").ifBlank { "未配置条件" }
                                },
                                fontSize = 10.sp,
                                color = c.onSurfaceVariant.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (score != null) {
                                Text(
                                    "${(score.score * 100).toInt()}%",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (score.matched) c.primary else c.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 右侧控件：排序态显示清晰 ↑/↓ 按钮，普通态显示启用开关
            when (toolMode) {
                ListToolMode.REORDER -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ReorderIconBtn(
                            icon = Icons.Filled.KeyboardArrowUp,
                            desc = "上移",
                            enabled = index > 1,
                            onClick = onMoveUp,
                        )
                        ReorderIconBtn(
                            icon = Icons.Filled.KeyboardArrowDown,
                            desc = "下移",
                            enabled = index < total,
                            onClick = onMoveDown,
                        )
                    }
                }
                ListToolMode.NORMAL -> {
                    Switch(
                        checked = rule.enabled,
                        onCheckedChange = onToggle,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = c.onPrimary,
                            checkedTrackColor = c.primary,
                            uncheckedThumbColor = c.onSurfaceVariant,
                            uncheckedTrackColor = c.surfaceSubtle,
                            uncheckedBorderColor = Color.Transparent,
                        ),
                    )
                }
                ListToolMode.SELECT -> Unit
            }
        }
    }
}

@Composable
private fun ReorderIconBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val c = LspTheme.colors
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (enabled) c.surfaceVariant else c.surfaceSubtle.copy(alpha = 0.4f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            tint = if (enabled) c.onSurface else c.onSurfaceVariant.copy(alpha = 0.35f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun TaskNameDialog(
    title: String,
    initial: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val c = LspTheme.colors
    var name by remember { mutableStateOf(initial) }
    LspDialog(onDismissRequest = onDismiss) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        LspTextField(value = name, onValueChange = { name = it }, label = "流程名称", placeholder = "例如：每日签到 / 清体力")
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton(confirmText, kind = LspButtonKind.PRIMARY, enabled = name.isNotBlank(), modifier = Modifier.weight(1f), onClick = { onConfirm(name.trim()) })
        }
    }
}

// ---------------------------------------------------------------- 全屏专业步骤编辑器（两段识别 + ROI + 通知并点击）

@Composable
private fun RuleEditorScreen(
    packageName: String,
    taskId: String,
    stepNumber: Int,
    rule: ScreenRule?,
    globalThreshold: Float,
    debugMode: Boolean,
    existingGroups: List<String> = emptyList(),
    onOpenTestRecords: () -> Unit,
    onBack: () -> Unit,
    onSave: (ScreenRule) -> Unit,
    onDuplicate: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val c = LspTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var name by remember { mutableStateOf(rule?.name.orEmpty()) }
    var groupName by remember { mutableStateOf(rule?.groupName.orEmpty()) }
    var mode by remember {
        mutableStateOf(
            when {
                rule == null -> RuleMode.IMAGE
                rule.templateFiles.isNotEmpty() || rule.hasSceneGate -> RuleMode.IMAGE
                else -> RuleMode.TEXT
            },
        )
    }

    // ── 阶段 1：页面特征锚点 / 整屏宽松初筛（可选） ──
    var sceneBitmap by remember {
        mutableStateOf(
            rule?.sceneTemplateFile?.takeIf { it.isNotBlank() }?.let { TemplateStore.loadNamed(context, it) },
        )
    }
    var sceneFullScreen by remember { mutableStateOf(rule?.sceneFullScreen ?: false) }
    var sceneThreshold by remember { mutableFloatStateOf(rule?.sceneThreshold ?: 0.55f) }
    var confirmRemoveScene by remember { mutableStateOf(false) }

    // ── 阶段 2：目标按钮模板图 + ROI 区域锁 ──
    val templates = remember {
        mutableStateListOf<TemplateSlot>().apply {
            if (rule != null && rule.templateFiles.isNotEmpty()) {
                rule.templateFiles.forEachIndexed { idx, f ->
                    val bmp = TemplateStore.loadNamed(context, f)
                    if (bmp != null) add(TemplateSlot("init_$idx", bmp))
                }
            }
        }
    }
    var pendingDeleteTemplate by remember { mutableStateOf<TemplateSlot?>(null) }

    var useSearchRegion by remember { mutableStateOf(rule?.useSearchRegion ?: false) }
    var roiLeft by remember { mutableFloatStateOf(rule?.roiLeft ?: 0f) }
    var roiTop by remember { mutableFloatStateOf(rule?.roiTop ?: 0f) }
    var roiRight by remember { mutableFloatStateOf(rule?.roiRight ?: 1f) }
    var roiBottom by remember { mutableFloatStateOf(rule?.roiBottom ?: 1f) }

    var customThreshold by remember { mutableStateOf(rule?.customThreshold ?: false) }
    var templateThreshold by remember { mutableFloatStateOf(rule?.templateThreshold ?: globalThreshold.coerceIn(0.4f, 0.95f)) }

    // ── 文字识别条件 ──
    var screen by remember { mutableStateOf(rule?.screenText?.joinToString(" ") ?: "") }
    var strict by remember { mutableStateOf((rule?.minCoverage ?: 1f) >= 1f) }

    // ── 执行动作 ──
    var act by remember { mutableStateOf(rule?.act ?: RuleAct.TAP) }
    var tapMode by remember { mutableStateOf(if ((rule?.fixedNx ?: -1f) >= 0f) TapMode.FIXED else TapMode.MATCHED) }
    var targetText by remember { mutableStateOf(rule?.targetText.orEmpty()) }
    var fixedNx by remember { mutableFloatStateOf(rule?.fixedNx ?: -1f) }
    var fixedNy by remember { mutableFloatStateOf(rule?.fixedNy ?: -1f) }
    var imageIndex by remember { mutableIntStateOf((rule?.imageIndex ?: 0).coerceAtLeast(0)) }
    var scrollToFind by remember { mutableStateOf(rule?.scrollToFind ?: false) }
    var scrollTimes by remember { mutableIntStateOf((rule?.scrollTimes ?: 3).coerceIn(1, 15)) }
    var notifyText by remember { mutableStateOf(rule?.notifyText.orEmpty()) }
    var maxTries by remember { mutableIntStateOf((rule?.maxTries ?: 3).coerceIn(0, 30)) }
    var repeatMode by remember { mutableStateOf(rule?.repeatMode ?: StepRepeatMode.TIMES) }
    var repeatCount by remember { mutableIntStateOf((rule?.repeatCount ?: 1).coerceIn(1, 99)) }
    var repeatIntervalMs by remember { mutableIntStateOf((rule?.repeatIntervalMs ?: 800).coerceIn(200, 10000)) }
    var rotateTemplates by remember { mutableStateOf(rule?.rotateTemplates ?: false) }

    // ── 连续动作链（同卡连续点击多个子按钮） ──
    val chainSlots = remember {
        mutableStateListOf<ChainSlot>().apply {
            rule?.chain?.forEachIndexed { idx, ca ->
                val bmp = ca.templateFile.takeIf { it.isNotBlank() }?.let { TemplateStore.loadNamed(context, it) }
                add(
                    ChainSlot(
                        uid = ca.id.ifBlank { "ch_$idx" },
                        name = ca.name,
                        bitmap = bmp,
                        fixedNx = ca.fixedNx,
                        fixedNy = ca.fixedNy,
                        useRoi = ca.useRoi,
                        roiLeft = ca.roiLeft,
                        roiTop = ca.roiTop,
                        roiRight = ca.roiRight,
                        roiBottom = ca.roiBottom,
                        waitMs = ca.waitMs,
                        timeoutMs = ca.timeoutMs,
                    ),
                )
            }
        }
    }
    var croppingChainSource by remember { mutableStateOf<Bitmap?>(null) }
    var chainPointPickerSource by remember { mutableStateOf<Bitmap?>(null) }

    // ── 各种框选器 / 选点器 / 调试模式即时验证 ──
    var twoStageSource by remember { mutableStateOf<Bitmap?>(null) }
    var croppingButtonSource by remember { mutableStateOf<Bitmap?>(null) }
    var croppingSceneSource by remember { mutableStateOf<Bitmap?>(null) }
    var pointPickerSource by remember { mutableStateOf<Bitmap?>(null) }
    var verifyMode by remember { mutableStateOf(RuleVerifier.VerifyMode.RECOGNIZE_ONLY) }
    var syncProgressOnSuccess by remember { mutableStateOf(rule != null) }
    var dryRunning by remember { mutableStateOf(false) }
    var dryResult by remember { mutableStateOf<RuleVerifier.VerifyOutcome?>(null) }
    var viewingRecord by remember { mutableStateOf<LabRecord?>(null) }

    val pickTwoStageGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                if (loaded.ok && loaded.bitmap != null) twoStageSource = loaded.bitmap
            }
        }
    }
    val pickDirectTemplate = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                val bmp = loaded.bitmap
                if (loaded.ok && bmp != null) {
                    val shrunk = shrinkTemplate(bmp)
                    if (shrunk !== bmp && !bmp.isRecycled) bmp.recycle()
                    templates.add(TemplateSlot(newId("tpl"), shrunk))
                    dryResult = null
                }
            }
        }
    }
    val pickButtonCropGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                if (loaded.ok && loaded.bitmap != null) croppingButtonSource = loaded.bitmap
            }
        }
    }
    val pickSceneCropGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                if (loaded.ok && loaded.bitmap != null) croppingSceneSource = loaded.bitmap
            }
        }
    }
    val pickSceneFullGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                val bmp = loaded.bitmap
                if (loaded.ok && bmp != null) {
                    val shrunk = shrinkScene(bmp)
                    if (shrunk !== bmp && !bmp.isRecycled) bmp.recycle()
                    sceneBitmap = shrunk
                    sceneFullScreen = true
                    dryResult = null
                }
            }
        }
    }
    val pickPointGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                if (loaded.ok && loaded.bitmap != null) pointPickerSource = loaded.bitmap
            }
        }
    }
    val pickChainCropGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                if (loaded.ok && loaded.bitmap != null) croppingChainSource = loaded.bitmap
            }
        }
    }
    val pickChainPointGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { LabImageLoader.loadFromUri(context, uri) }
                if (loaded.ok && loaded.bitmap != null) chainPointPickerSource = loaded.bitmap
            }
        }
    }

    val words = remember(screen) {
        screen.split(" ", "，", ",", "+", "、").map { it.trim() }.filter { it.isNotEmpty() }
    }
    val effectiveThreshold = if (customThreshold) templateThreshold else globalThreshold
    val conditionValid = if (mode == RuleMode.IMAGE) (templates.isNotEmpty() || sceneBitmap != null) else words.isNotEmpty()
    val isTapAction = act == RuleAct.TAP || act == RuleAct.NOTIFY_AND_TAP
    val isNotifyAction = act == RuleAct.NOTIFY || act == RuleAct.NOTIFY_AND_TAP
    val fixedValid = !isTapAction || tapMode != TapMode.FIXED || (fixedNx in 0f..1f && fixedNy in 0f..1f)
    val canSave = conditionValid && fixedValid

    suspend fun grabVirtualBitmap(): Bitmap? {
        if (VirtualScreenClient.state.value.displayId < 0) return null
        val direct = withContext(Dispatchers.IO) { VirtualScreenClient.grabLatestBitmap() }
        if (direct != null) return direct
        val bytes = withContext(Dispatchers.IO) { VirtualScreenClient.grabFrameForOcr(92) } ?: return null
        return withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
    }

    fun saveCurrent() {
        val id = rule?.id ?: newId("rule")
        TemplateStore.delete(context, id)

        val savedSceneName = if (mode == RuleMode.IMAGE && sceneBitmap != null) {
            val sName = "${id}_scene.png"
            if (TemplateStore.saveNamed(context, sName, sceneBitmap!!)) sName else ""
        } else {
            ""
        }

        val savedBtnNames = if (mode == RuleMode.IMAGE) {
            templates.mapIndexedNotNull { idx, slot ->
                val fName = if (templates.size == 1) "$id.png" else "${id}_$idx.png"
                if (TemplateStore.saveNamed(context, fName, slot.bitmap)) fName else null
            }
        } else {
            emptyList()
        }

        val savedChain = if (isTapAction) {
            chainSlots.mapIndexedNotNull { idx, slot ->
                val savedTpl = slot.bitmap?.takeIf { !it.isRecycled }?.let { bmp ->
                    val cName = "${id}_chain_$idx.png"
                    if (TemplateStore.saveNamed(context, cName, bmp)) cName else ""
                }.orEmpty()
                if (savedTpl.isBlank() && slot.fixedNx < 0f) return@mapIndexedNotNull null
                ChainAction(
                    id = slot.uid,
                    name = slot.name.trim(),
                    templateFile = savedTpl,
                    fixedNx = slot.fixedNx,
                    fixedNy = slot.fixedNy,
                    useRoi = slot.useRoi && (slot.roiRight - slot.roiLeft) > 0.02f && (slot.roiBottom - slot.roiTop) > 0.02f,
                    roiLeft = slot.roiLeft,
                    roiTop = slot.roiTop,
                    roiRight = slot.roiRight,
                    roiBottom = slot.roiBottom,
                    waitMs = slot.waitMs,
                    timeoutMs = slot.timeoutMs,
                )
            }
        } else {
            emptyList()
        }

        TemplateMatcher.invalidate(id)
        val useFixed = isTapAction && tapMode == TapMode.FIXED && fixedNx >= 0f && fixedNy >= 0f
        onSave(
            ScreenRule(
                id = id,
                name = name.trim(),
                screenText = if (mode == RuleMode.TEXT) words else emptyList(),
                targetText = if (isTapAction && mode == RuleMode.TEXT && !useFixed) targetText.trim() else "",
                act = act,
                notifyText = if (isNotifyAction) notifyText.trim() else "",
                minCoverage = if (strict) 1f else 0.6f,
                fixedNx = if (useFixed) fixedNx else -1f,
                fixedNy = if (useFixed) fixedNy else -1f,
                scrollToFind = isTapAction && mode == RuleMode.TEXT && !useFixed && scrollToFind && targetText.isNotBlank(),
                scrollTimes = scrollTimes,
                templateFiles = savedBtnNames,
                templateThreshold = templateThreshold,
                customThreshold = customThreshold,
                sceneTemplateFile = savedSceneName,
                sceneThreshold = sceneThreshold,
                sceneFullScreen = sceneFullScreen,
                useSearchRegion = mode == RuleMode.IMAGE && useSearchRegion && (roiRight - roiLeft) > 0.02f && (roiBottom - roiTop) > 0.02f,
                roiLeft = roiLeft,
                roiTop = roiTop,
                roiRight = roiRight,
                roiBottom = roiBottom,
                imageIndex = if (mode == RuleMode.IMAGE && !useFixed) imageIndex else 0,
                maxTries = maxTries,
                repeatMode = repeatMode,
                repeatCount = repeatCount,
                repeatIntervalMs = repeatIntervalMs,
                rotateTemplates = mode == RuleMode.IMAGE && templates.size > 1 && rotateTemplates,
                chain = savedChain,
                groupName = groupName.trim(),
                enabled = rule?.enabled ?: true,
            ),
        )
    }

    fun runInstantVerify() {
        if (dryRunning || !conditionValid) return
        dryRunning = true
        dryResult = null
        scope.launch {
            val useFixed = isTapAction && tapMode == TapMode.FIXED && fixedNx >= 0f && fixedNy >= 0f
            val draftRule = ScreenRule(
                id = rule?.id ?: "",
                name = name.trim().ifBlank { "第 $stepNumber 步" },
                screenText = if (mode == RuleMode.TEXT) words else emptyList(),
                targetText = if (isTapAction && mode == RuleMode.TEXT && !useFixed) targetText.trim() else "",
                act = act,
                notifyText = if (isNotifyAction) notifyText.trim() else "",
                minCoverage = if (strict) 1f else 0.6f,
                fixedNx = if (useFixed) fixedNx else -1f,
                fixedNy = if (useFixed) fixedNy else -1f,
                scrollToFind = isTapAction && mode == RuleMode.TEXT && !useFixed && scrollToFind && targetText.isNotBlank(),
                scrollTimes = scrollTimes,
                templateThreshold = templateThreshold,
                customThreshold = customThreshold,
                sceneThreshold = sceneThreshold,
                sceneFullScreen = sceneFullScreen,
                useSearchRegion = mode == RuleMode.IMAGE && useSearchRegion && (roiRight - roiLeft) > 0.02f && (roiBottom - roiTop) > 0.02f,
                roiLeft = roiLeft,
                roiTop = roiTop,
                roiRight = roiRight,
                roiBottom = roiBottom,
                imageIndex = if (mode == RuleMode.IMAGE && !useFixed) imageIndex else 0,
                maxTries = maxTries,
                enabled = rule?.enabled ?: true,
            )
            dryResult = RuleVerifier.verify(
                context = context,
                packageName = packageName,
                taskId = taskId,
                stepNumber = stepNumber,
                rule = draftRule,
                isImageMode = mode == RuleMode.IMAGE,
                sceneBitmap = sceneBitmap,
                buttonBitmaps = templates.map { it.bitmap },
                effectiveThreshold = effectiveThreshold,
                mode = verifyMode,
                syncProgressOnSuccess = syncProgressOnSuccess && rule != null,
                saveRecord = true,
            )
            dryRunning = false
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(c.background)) {
        LspTopBar(
            title = if (rule == null) "新建步骤" else "编辑步骤",
            subtitle = "先认页面特征，再精准点按钮，支持通知+点击",
            navigationIcon = Icons.Filled.ArrowBack,
            onNavigationClick = onBack,
            actions = {
                LspButton("保存", kind = LspButtonKind.PRIMARY, enabled = canSave, height = 36.dp, fontSize = 13, onClick = { saveCurrent() })
            },
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp),
        ) {
            // ── 分组 1：基础信息 ──
            LspSectionHeader("基础信息")
            LspCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                LspTextField(
                    label = "步骤名称",
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "例如：打开工作台 / 领取奖励",
                )
                LspTextField(
                    label = "所属规则合集（选填，相邻同合集自动折叠）",
                    value = groupName,
                    onValueChange = { groupName = it },
                    placeholder = "留空则独立显示，例如：前置准备 / 日常领取",
                )
                if (existingGroups.isNotEmpty() || groupName.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (groupName.isNotBlank()) {
                            LspBadge(
                                text = "不归组",
                                bg = c.surfaceVariant,
                                fg = c.onSurfaceVariant,
                                onClick = { groupName = "" },
                            )
                        }
                        existingGroups.forEach { g ->
                            val hit = groupName == g
                            LspBadge(
                                text = "📁 $g",
                                bg = if (hit) c.primaryContainer else c.surfaceVariant,
                                fg = if (hit) c.onPrimaryContainer else c.onSurface,
                                onClick = { groupName = g },
                            )
                        }
                    }
                }
            }

            // ── 分组 2：识别方式（两段精准识别） ──
            LspSectionHeader("识别条件")
            LspCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LspChip("图片找图（OpenCV）", mode == RuleMode.IMAGE, modifier = Modifier.weight(1f), onClick = { mode = RuleMode.IMAGE; dryResult = null })
                    LspChip("文字识别（OCR）", mode == RuleMode.TEXT, modifier = Modifier.weight(1f), onClick = { mode = RuleMode.TEXT; dryResult = null })
                }

                if (mode == RuleMode.IMAGE) {
                    // 一站式两段框选主入口！
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LspButton(
                            text = "一站式框选（副屏/截屏）",
                            kind = LspButtonKind.PRIMARY,
                            height = 42.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(1.25f),
                            onClick = {
                                scope.launch {
                                    val bmp = grabVirtualBitmap()
                                    if (bmp != null) twoStageSource = bmp
                                    else pickTwoStageGallery.launch("image/*")
                                }
                            },
                        )
                        LspButton(
                            text = "传相册整屏图",
                            kind = LspButtonKind.TONAL,
                            height = 42.dp,
                            fontSize = 13,
                            modifier = Modifier.weight(0.95f),
                            onClick = { pickTwoStageGallery.launch("image/*") },
                        )
                    }
                    Text(
                        "传一张当前页整屏截图：同屏先框「①页面特征（防跨页误点）」，再框「②目标按钮（自动锁定附近位置）」",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = c.onSurfaceVariant,
                    )

                    LspDivider()

                    // ── 阶段 1：页面判定（可选） ──
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("① 页面场景判定（可选）", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                            Text(
                                if (sceneBitmap != null) {
                                    if (sceneFullScreen) "整屏宽松初筛 · 阈值 ${(sceneThreshold * 100).toInt()}%"
                                    else "局部页面锚点 · 阈值 ${(sceneThreshold * 100).toInt()}%"
                                } else {
                                    "未设置（将直接查找按钮模板图）"
                                },
                                fontSize = 11.sp,
                                color = if (sceneBitmap != null) c.primary else c.onSurfaceVariant,
                            )
                        }
                        if (sceneBitmap != null) {
                            LspBadge("移除", bg = c.errorContainer, fg = c.onErrorContainer, onClick = { confirmRemoveScene = true })
                        }
                    }

                    if (sceneBitmap != null && !sceneBitmap!!.isRecycled) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.surfaceVariant)
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Image(
                                bitmap = sceneBitmap!!.asImageBitmap(),
                                contentDescription = "页面特征图",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .size(width = 76.dp, height = 46.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF141618)),
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    if (sceneFullScreen) "整屏宽松样板（自动降采样抗抖动）" else "局部固定锚点（${sceneBitmap!!.width}×${sceneBitmap!!.height}）",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = c.onSurface,
                                )
                                Text("通过页面判定后才找按钮，极大降低误触", fontSize = 10.sp, color = c.onSurfaceVariant)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("页面宽松阈值", fontSize = 12.sp, color = c.onSurfaceVariant, modifier = Modifier.weight(1f))
                            LspBadge("${(sceneThreshold * 100).toInt()}%")
                        }
                        Slider(
                            value = sceneThreshold,
                            onValueChange = { sceneThreshold = it },
                            valueRange = 0.35f..0.85f,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            LspButton("框选页面特征", kind = LspButtonKind.OUTLINED, height = 36.dp, fontSize = 12, modifier = Modifier.weight(1f), onClick = { pickSceneCropGallery.launch("image/*") })
                            LspButton("选整屏作样板", kind = LspButtonKind.OUTLINED, height = 36.dp, fontSize = 12, modifier = Modifier.weight(1f), onClick = { pickSceneFullGallery.launch("image/*") })
                        }
                    }

                    LspDivider()

                    // ── 阶段 2：目标按钮模板图 + ROI 区域锁 ──
                    Text("② 目标按钮模板图（支持多张）", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)

                    if (templates.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.surfaceVariant)
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (sceneBitmap != null) "未选按钮图（若只需「到该页提醒/点固定坐标」可直接保存）"
                                else "请点上方「一站式框选」或下方按钮添加目标按钮图",
                                fontSize = 11.sp,
                                color = c.onSurfaceVariant,
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            templates.forEachIndexed { idx, slot ->
                                Box(
                                    modifier = Modifier
                                        .width(104.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(c.surfaceVariant)
                                        .padding(6.dp),
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(60.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Color(0xFF141618)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Image(
                                                bitmap = slot.bitmap.asImageBitmap(),
                                                contentDescription = "按钮图 ${idx + 1}",
                                                contentScale = ContentScale.Fit,
                                                modifier = Modifier.fillMaxSize().padding(2.dp),
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(3.dp)
                                                    .size(20.dp)
                                                    .clip(CircleShape)
                                                    .background(Color.Black.copy(alpha = 0.68f))
                                                    .clickable { pendingDeleteTemplate = slot },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(Icons.Filled.Close, contentDescription = "移除", tint = Color.White, modifier = Modifier.size(12.dp))
                                            }
                                        }
                                        Text("#${idx + 1} · ${slot.bitmap.width}×${slot.bitmap.height}", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = c.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LspButton(
                            text = "框副屏按钮",
                            kind = LspButtonKind.OUTLINED,
                            height = 36.dp,
                            fontSize = 12,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                scope.launch {
                                    val bmp = grabVirtualBitmap()
                                    if (bmp != null) croppingButtonSource = bmp
                                    else pickButtonCropGallery.launch("image/*")
                                }
                            },
                        )
                        LspButton("框相册按钮", kind = LspButtonKind.OUTLINED, height = 36.dp, fontSize = 12, modifier = Modifier.weight(1f), onClick = { pickButtonCropGallery.launch("image/*") })
                        LspButton("直选小图", kind = LspButtonKind.OUTLINED, height = 36.dp, fontSize = 12, modifier = Modifier.weight(0.85f), onClick = { pickDirectTemplate.launch("image/*") })
                    }

                    if (templates.size >= 2) {
                        LspDivider()
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("多图按轮次轮换匹配", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                                Text(
                                    "开启后第 1 轮找第 1 张、第 2 轮找第 2 张…适合每轮轮换点击不同条目",
                                    fontSize = 11.sp,
                                    color = if (rotateTemplates) c.primary else c.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = rotateTemplates,
                                onCheckedChange = { rotateTemplates = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = c.onPrimary,
                                    checkedTrackColor = c.primary,
                                    uncheckedThumbColor = c.onSurfaceVariant,
                                    uncheckedTrackColor = c.surfaceSubtle,
                                    uncheckedBorderColor = Color.Transparent,
                                ),
                            )
                        }
                    }

                    // ROI 区域锁开关
                    if ((roiRight - roiLeft) > 0.02f && (roiBottom - roiTop) > 0.02f && (roiLeft > 0f || roiTop > 0f || roiRight < 1f || roiBottom < 1f)) {
                        LspDivider()
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("仅在原位置附近找图（区域锁）", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                                Text(
                                    "区域 X:${(roiLeft * 100).toInt()}%~${(roiRight * 100).toInt()}% Y:${(roiTop * 100).toInt()}%~${(roiBottom * 100).toInt()}%（5倍速且防误点）",
                                    fontSize = 11.sp,
                                    color = if (useSearchRegion) c.primary else c.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = useSearchRegion,
                                onCheckedChange = { useSearchRegion = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = c.onPrimary,
                                    checkedTrackColor = c.primary,
                                    uncheckedThumbColor = c.onSurfaceVariant,
                                    uncheckedTrackColor = c.surfaceSubtle,
                                    uncheckedBorderColor = Color.Transparent,
                                ),
                            )
                        }
                    }

                    LspDivider()

                    // 单步独立阈值
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("本步独立按钮阈值", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                            Text(
                                if (customThreshold) "当前单独使用 ${(templateThreshold * 100).toInt()}%"
                                else "跟随全局设置（当前 ${(globalThreshold * 100).toInt()}%）",
                                fontSize = 11.sp,
                                color = c.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = customThreshold,
                            onCheckedChange = { customThreshold = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = c.onPrimary,
                                checkedTrackColor = c.primary,
                                uncheckedThumbColor = c.onSurfaceVariant,
                                uncheckedTrackColor = c.surfaceSubtle,
                                uncheckedBorderColor = Color.Transparent,
                            ),
                        )
                    }
                    AnimatedVisibility(visible = customThreshold, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Slider(value = templateThreshold, onValueChange = { templateThreshold = it }, valueRange = 0.40f..0.95f, modifier = Modifier.fillMaxWidth())
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(0.60f to "60%", 0.72f to "72%", 0.82f to "82%", 0.90f to "90%").forEach { (v, lbl) ->
                                    LspChip(lbl, kotlin.math.abs(templateThreshold - v) < 0.02f, modifier = Modifier.weight(1f), onClick = { templateThreshold = v })
                                }
                            }
                        }
                    }
                } else {
                    LspTextField(
                        label = "界面一定会出现的词（空格分隔）",
                        value = screen,
                        onValueChange = { screen = it; dryResult = null },
                        placeholder = "例如：奖励 领取 今日签到",
                    )
                    Text(
                        when {
                            words.isEmpty() -> "请至少输入一个判定词"
                            words.size == 1 -> "当前 1 个词，建议输入 2 个以上的词避免误触"
                            else -> "已解析 ${words.size} 个判定词"
                        },
                        fontSize = 11.sp,
                        color = if (words.isEmpty()) c.error else c.onSurfaceVariant,
                    )
                    LspDivider()
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("必须全部词同时出现", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                            Text(if (strict) "所有词都认出来才命中" else "命中 60% 以上判定词即可", fontSize = 11.sp, color = c.onSurfaceVariant)
                        }
                        Switch(
                            checked = strict,
                            onCheckedChange = { strict = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = c.onPrimary,
                                checkedTrackColor = c.primary,
                                uncheckedThumbColor = c.onSurfaceVariant,
                                uncheckedTrackColor = c.surfaceSubtle,
                                uncheckedBorderColor = Color.Transparent,
                            ),
                        )
                    }
                }

                // ── 调试模式专属：即时验证（仅识别测试 / 识别并点击 + 写入日志 + 保存标注记录 + 同步进度） ──
                if (debugMode) {
                    LspDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("即时验证（调试模式）", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                            Text("结果自动写入「日志」并留存带框标注测试记录", fontSize = 11.sp, color = c.onSurfaceVariant)
                        }
                        LspBadge(
                            text = "测试记录",
                            bg = c.secondaryContainer,
                            fg = c.onSecondaryContainer,
                            onClick = onOpenTestRecords,
                        )
                    }

                    // 双模式选择芯片（与上方「图片找图 / 文字识别」样式完全一致！）
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RuleVerifier.VerifyMode.entries.forEach { vm ->
                            LspChip(
                                text = vm.label,
                                selected = verifyMode == vm,
                                modifier = Modifier.weight(1f),
                                onClick = { verifyMode = vm; dryResult = null },
                            )
                        }
                    }
                    Text(
                        verifyMode.desc,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = c.onSurfaceVariant,
                    )

                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("测通后自动同步进度到第 $stepNumber 步", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                            Text(
                                if (rule != null) "例如当前停在第 1 步，在第 $stepNumber 步测试成功直接推进到第 $stepNumber 步"
                                else "请先保存此步骤后即可支持进度同步",
                                fontSize = 11.sp,
                                color = c.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = syncProgressOnSuccess && rule != null,
                            enabled = rule != null,
                            onCheckedChange = { syncProgressOnSuccess = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = c.onPrimary,
                                checkedTrackColor = c.primary,
                                uncheckedThumbColor = c.onSurfaceVariant,
                                uncheckedTrackColor = c.surfaceSubtle,
                                uncheckedBorderColor = Color.Transparent,
                            ),
                        )
                    }

                    LspButton(
                        text = when {
                            dryRunning -> "正在测试…"
                            verifyMode == RuleVerifier.VerifyMode.RECOGNIZE_AND_TAP -> "开始识别并点击副屏"
                            else -> "开始副屏仅识别测试"
                        },
                        kind = if (verifyMode == RuleVerifier.VerifyMode.RECOGNIZE_AND_TAP) LspButtonKind.PRIMARY else LspButtonKind.TONAL,
                        enabled = conditionValid && !dryRunning,
                        height = 40.dp,
                        fontSize = 13,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { runInstantVerify() },
                    )

                    dryResult?.let { res ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (res.ok) c.primaryContainer else c.warningContainer)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                res.title,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (res.ok) c.onPrimaryContainer else c.onWarningContainer,
                            )
                            Text(
                                res.detail,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = (if (res.ok) c.onPrimaryContainer else c.onWarningContainer).copy(alpha = 0.88f),
                            )
                            if (res.stepLogs.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(c.surface.copy(alpha = 0.55f))
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    res.stepLogs.takeLast(6).forEach { log ->
                                        Text(
                                            log.formatLine(),
                                            fontSize = 10.sp,
                                            lineHeight = 14.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = c.onSurface.copy(alpha = 0.85f),
                                        )
                                    }
                                }
                            }
                            res.savedRecord?.let { rec ->
                                LspButton(
                                    text = "查看本次绿框标注图与明细",
                                    kind = LspButtonKind.OUTLINED,
                                    height = 34.dp,
                                    fontSize = 12,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { viewingRecord = rec },
                                )
                            }
                        }
                    }
                }
            }

            // ── 分组 3：识别后执行（新增「通知并点击」！） ──
            LspSectionHeader("识别后执行")
            LspCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LspChip("点击目标", act == RuleAct.TAP, modifier = Modifier.weight(1f), onClick = { act = RuleAct.TAP })
                    LspChip("通知并点击", act == RuleAct.NOTIFY_AND_TAP, modifier = Modifier.weight(1f), onClick = { act = RuleAct.NOTIFY_AND_TAP })
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LspChip("仅发提醒并等待", act == RuleAct.NOTIFY, modifier = Modifier.weight(1f), onClick = { act = RuleAct.NOTIFY })
                    LspChip("仅记录不点", act == RuleAct.NOTHING, modifier = Modifier.weight(1f), onClick = { act = RuleAct.NOTHING })
                }

                if (isNotifyAction) {
                    LspDivider()
                    LspTextField(
                        label = if (act == RuleAct.NOTIFY_AND_TAP) "发送通知内容（同时自动点击目标）" else "发送通知内容（停住等待你处理）",
                        value = notifyText,
                        onValueChange = { notifyText = it },
                        placeholder = if (act == RuleAct.NOTIFY_AND_TAP) "例如：已进入大厅，正在点击开始" else "例如：检测到未登录，请在副屏小窗处理",
                    )
                }

                if (isTapAction) {
                    LspDivider()
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LspChip(
                            text = if (mode == RuleMode.IMAGE) "点命中的按钮图" else "点指定文字",
                            selected = tapMode == TapMode.MATCHED,
                            modifier = Modifier.weight(1f),
                            onClick = { tapMode = TapMode.MATCHED },
                        )
                        LspChip("点固定坐标", tapMode == TapMode.FIXED, modifier = Modifier.weight(1f), onClick = { tapMode = TapMode.FIXED })
                    }

                    if (tapMode == TapMode.FIXED) {
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("固定点击位置", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                                Text(
                                    if (fixedNx >= 0f && fixedNy >= 0f) "已选：(${"%.1f".format(fixedNx * 100)}%, ${"%.1f".format(fixedNy * 100)}%)"
                                    else "尚未选点，请点右侧按钮可视化选点",
                                    fontSize = 11.sp,
                                    color = if (fixedNx >= 0f) c.primary else c.error,
                                )
                            }
                            LspButton(
                                text = if (fixedNx >= 0f) "重选位置" else "在画面上选点",
                                kind = LspButtonKind.TONAL,
                                height = 36.dp,
                                fontSize = 12,
                                onClick = {
                                    scope.launch {
                                        val bmp = grabVirtualBitmap()
                                        if (bmp != null) pointPickerSource = bmp
                                        else pickPointGallery.launch("image/*")
                                    }
                                },
                            )
                        }
                    } else if (mode == RuleMode.IMAGE) {
                        StepperRow(
                            title = "点第几个相同图标",
                            subtitle = "画面同时出现多个相同按钮时按从上到下编号",
                            valueText = "第 ${imageIndex + 1} 个",
                            canMinus = imageIndex > 0,
                            canPlus = imageIndex < 19,
                            onMinus = { imageIndex = (imageIndex - 1).coerceAtLeast(0) },
                            onPlus = { imageIndex = (imageIndex + 1).coerceAtMost(19) },
                        )
                    } else {
                        LspTextField(label = "要点哪个词", value = targetText, onValueChange = { targetText = it }, placeholder = "例如：领取 / 开始游戏")
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("一屏找不到时自动上滑", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
                                Text("适合目标按钮在长列表下方时使用", fontSize = 11.sp, color = c.onSurfaceVariant)
                            }
                            Switch(
                                checked = scrollToFind,
                                onCheckedChange = { scrollToFind = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = c.onPrimary,
                                    checkedTrackColor = c.primary,
                                    uncheckedThumbColor = c.onSurfaceVariant,
                                    uncheckedTrackColor = c.surfaceSubtle,
                                    uncheckedBorderColor = Color.Transparent,
                                ),
                            )
                        }
                        if (scrollToFind) {
                            StepperRow(
                                title = "最多连续上滑次数",
                                subtitle = "每次上滑后重新识别",
                                valueText = "$scrollTimes 次",
                                canMinus = scrollTimes > 1,
                                canPlus = scrollTimes < 15,
                                onMinus = { scrollTimes-- },
                                onPlus = { scrollTimes++ },
                            )
                        }
                    }

                    // ── 单步重复执行（紧凑四段式胶囊切换，单次时零冗余占行） ──
                    LspDivider()
                    StepRepeatSelector(
                        repeatMode = repeatMode,
                        repeatCount = repeatCount,
                        repeatIntervalMs = repeatIntervalMs,
                        onChange = { m, cnt, ms ->
                            repeatMode = m
                            repeatCount = cnt
                            repeatIntervalMs = ms
                        },
                    )

                    // ── 连续动作链（一张卡连续点击多步，减少卡片数！） ──
                    LspDivider()
                    Text("连续动作链（可选 · 同卡连点多下）", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                    Text(
                        "主点击执行完后自动按顺序查找并点下面这些按钮，适合「选择条目 → 确认 → 完成提交」合成一张卡。",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = c.onSurfaceVariant,
                    )
                    if (chainSlots.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            chainSlots.forEachIndexed { cIdx, slot ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(c.surfaceVariant)
                                        .padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(width = 44.dp, height = 34.dp)
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(Color(0xFF141618)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (slot.bitmap != null && !slot.bitmap.isRecycled) {
                                            Image(
                                                bitmap = slot.bitmap.asImageBitmap(),
                                                contentDescription = "串联按钮",
                                                contentScale = ContentScale.Fit,
                                                modifier = Modifier.fillMaxSize().padding(2.dp),
                                            )
                                        } else {
                                            Text("坐标", fontSize = 10.sp, color = Color(0xFF9CA3AF))
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = "串联 #${cIdx + 1} · " + slot.name.ifBlank {
                                                if (slot.bitmap != null) "找图点击${if (slot.useRoi) "(区域锁)" else ""}"
                                                else "固定点 (${(slot.fixedNx * 100).toInt()}%, ${(slot.fixedNy * 100).toInt()}%)"
                                            },
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = c.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            listOf(500 to "等0.5s", 800 to "等0.8s", 1200 to "等1.2s").forEach { (ms, lbl) ->
                                                LspBadge(
                                                    text = lbl,
                                                    bg = if (slot.waitMs == ms) c.primaryContainer else c.surface,
                                                    fg = if (slot.waitMs == ms) c.onPrimaryContainer else c.onSurfaceVariant,
                                                    onClick = { chainSlots[cIdx] = slot.copy(waitMs = ms) },
                                                )
                                            }
                                        }
                                    }
                                    LspBadge(
                                        text = "删",
                                        bg = c.errorContainer,
                                        fg = c.onErrorContainer,
                                        onClick = { chainSlots.removeAt(cIdx) },
                                    )
                                }
                            }
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LspButton(
                            text = "+ 框选下一下按钮",
                            kind = LspButtonKind.TONAL,
                            height = 36.dp,
                            fontSize = 12,
                            modifier = Modifier.weight(1.1f),
                            onClick = {
                                scope.launch {
                                    val bmp = grabVirtualBitmap()
                                    if (bmp != null) croppingChainSource = bmp
                                    else pickChainCropGallery.launch("image/*")
                                }
                            },
                        )
                        LspButton(
                            text = "+ 选下一下坐标",
                            kind = LspButtonKind.OUTLINED,
                            height = 36.dp,
                            fontSize = 12,
                            modifier = Modifier.weight(0.95f),
                            onClick = {
                                scope.launch {
                                    val bmp = grabVirtualBitmap()
                                    if (bmp != null) chainPointPickerSource = bmp
                                    else pickChainPointGallery.launch("image/*")
                                }
                            },
                        )
                    }
                }
            }

            // ── 分组 4：高级控制 ──
            LspSectionHeader("高级控制")
            LspCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                StepperRow(
                    title = "未离开页面最多补点次数",
                    subtitle = "仅单次执行模式生效；点击后若画面没切换，最多补点几次，0 = 跟随全局设置",
                    valueText = if (maxTries == 0) "全局" else "$maxTries 次",
                    canMinus = maxTries > 0,
                    canPlus = maxTries < 30,
                    onMinus = { maxTries = (maxTries - 1).coerceAtLeast(0) },
                    onPlus = { maxTries = (maxTries + 1).coerceAtMost(30) },
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LspButton("保存这一步", kind = LspButtonKind.PRIMARY, enabled = canSave, height = 48.dp, fontSize = 15, modifier = Modifier.fillMaxWidth(), onClick = { saveCurrent() })
                if (rule != null) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (onDuplicate != null) {
                            LspButton("复制为新步骤", kind = LspButtonKind.OUTLINED, height = 42.dp, fontSize = 13, modifier = Modifier.weight(1f), onClick = onDuplicate)
                        }
                        if (onDelete != null) {
                            LspButton("删除这一步", kind = LspButtonKind.DANGER, height = 42.dp, fontSize = 13, modifier = Modifier.weight(1f), onClick = onDelete)
                        }
                    }
                }
            }
        }
    }

    // 确认移除阶段 1 页面特征图
    if (confirmRemoveScene) {
        LspConfirmDialog(
            title = "移除页面场景特征图？",
            message = "移除后此步骤将跳过页面初筛，直接匹配目标按钮图。",
            confirmText = "确认移除",
            onConfirm = {
                sceneBitmap = null
                sceneFullScreen = false
                dryResult = null
                confirmRemoveScene = false
            },
            onDismiss = { confirmRemoveScene = false },
        )
    }

    // 确认移除单张按钮图
    pendingDeleteTemplate?.let { slot ->
        LspConfirmDialog(
            title = "移除这张按钮模板图？",
            message = "移除后点「保存」生效。",
            confirmText = "确认移除",
            onConfirm = {
                templates.remove(slot)
                dryResult = null
                pendingDeleteTemplate = null
            },
            onDismiss = { pendingDeleteTemplate = null },
        )
    }

    // 一站式两段框选弹窗
    if (twoStageSource != null) {
        TwoStageCropDialog(
            source = twoStageSource!!,
            onDismiss = { twoStageSource = null },
            onComplete = { res ->
                res.sceneBitmap?.let { sb ->
                    val shrunk = if (res.sceneFullScreen) shrinkScene(sb) else shrinkTemplate(sb)
                    if (shrunk !== sb && !sb.isRecycled) sb.recycle()
                    sceneBitmap = shrunk
                    sceneFullScreen = res.sceneFullScreen
                }
                res.buttonBitmap?.let { bb ->
                    val shrunk = shrinkTemplate(bb)
                    if (shrunk !== bb && !bb.isRecycled) bb.recycle()
                    templates.add(TemplateSlot(newId("tpl"), shrunk))
                }
                res.buttonRect?.let { br ->
                    val roi = br.expandToSearchRoi(0.14f)
                    roiLeft = roi.left
                    roiTop = roi.top
                    roiRight = roi.right
                    roiBottom = roi.bottom
                    useSearchRegion = true
                }
                dryResult = null
                twoStageSource = null
            },
        )
    }

    // 单步框选目标按钮（同时自动记录 ROI 区域！）
    if (croppingButtonSource != null) {
        TemplateCropDialog(
            source = croppingButtonSource!!,
            title = "框选目标按钮（自动记录位置）",
            confirmLabel = "加入按钮图",
            onDismiss = { croppingButtonSource = null },
            onConfirmWithRect = { cropped, rect ->
                val shrunk = shrinkTemplate(cropped)
                if (shrunk !== cropped && !cropped.isRecycled) cropped.recycle()
                templates.add(TemplateSlot(newId("tpl"), shrunk))
                val roi = rect.expandToSearchRoi(0.14f)
                roiLeft = roi.left
                roiTop = roi.top
                roiRight = roi.right
                roiBottom = roi.bottom
                useSearchRegion = true
                dryResult = null
                croppingButtonSource = null
            },
        )
    }

    // 单步框选页面特征锚点
    if (croppingSceneSource != null) {
        TemplateCropDialog(
            source = croppingSceneSource!!,
            title = "框选本页固定标志区域",
            confirmLabel = "设为页面特征",
            onDismiss = { croppingSceneSource = null },
            onConfirm = { cropped ->
                val shrunk = shrinkTemplate(cropped)
                if (shrunk !== cropped && !cropped.isRecycled) cropped.recycle()
                sceneBitmap = shrunk
                sceneFullScreen = false
                dryResult = null
                croppingSceneSource = null
            },
        )
    }

    // 可视化固定坐标选点弹窗
    if (pointPickerSource != null) {
        FixedPointPickerDialog(
            source = pointPickerSource!!,
            initialNx = fixedNx.takeIf { it in 0f..1f },
            initialNy = fixedNy.takeIf { it in 0f..1f },
            onDismiss = { pointPickerSource = null },
            onConfirm = { nx, ny ->
                fixedNx = nx
                fixedNy = ny
                pointPickerSource = null
            },
        )
    }

    if (croppingChainSource != null) {
        TemplateCropDialog(
            source = croppingChainSource!!,
            title = "框选串联下一下按钮（自动区域锁）",
            confirmLabel = "加入动作链",
            onDismiss = { croppingChainSource = null },
            onConfirmWithRect = { cropped, rect ->
                val shrunk = shrinkTemplate(cropped)
                if (shrunk !== cropped && !cropped.isRecycled) cropped.recycle()
                val roi = rect.expandToSearchRoi(0.14f)
                chainSlots.add(
                    ChainSlot(
                        uid = newId("ch"),
                        name = "子按钮#${chainSlots.size + 1}",
                        bitmap = shrunk,
                        useRoi = true,
                        roiLeft = roi.left,
                        roiTop = roi.top,
                        roiRight = roi.right,
                        roiBottom = roi.bottom,
                    ),
                )
                croppingChainSource = null
            },
        )
    }

    if (chainPointPickerSource != null) {
        FixedPointPickerDialog(
            source = chainPointPickerSource!!,
            initialNx = null,
            initialNy = null,
            onDismiss = { chainPointPickerSource = null },
            onConfirm = { nx, ny ->
                chainSlots.add(
                    ChainSlot(
                        uid = newId("ch"),
                        name = "固定点击#${chainSlots.size + 1}",
                        fixedNx = nx,
                        fixedNy = ny,
                    ),
                )
                chainPointPickerSource = null
            },
        )
    }

    viewingRecord?.let { rec ->
        TestRecordDetailDialog(
            record = rec,
            onDismiss = { viewingRecord = null },
        )
    }
}

@Composable
private fun StepperRow(
    title: String,
    subtitle: String,
    valueText: String,
    canMinus: Boolean,
    canPlus: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    val c = LspTheme.colors
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            if (subtitle.isNotBlank()) Text(subtitle, fontSize = 11.sp, color = c.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StepperBtn("−", enabled = canMinus, onClick = onMinus)
            Text(valueText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = c.onSurface, modifier = Modifier.padding(horizontal = 4.dp))
            StepperBtn("+", enabled = canPlus, onClick = onPlus)
        }
    }
}

@Composable
private fun StepperBtn(label: String, enabled: Boolean, onClick: () -> Unit) {
    val c = LspTheme.colors
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) c.surfaceVariant else c.surfaceSubtle.copy(alpha = 0.5f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = if (enabled) c.onSurface else c.onSurfaceVariant.copy(alpha = 0.4f))
    }
}

@Composable
private fun FixedPointPickerDialog(
    source: Bitmap,
    initialNx: Float?,
    initialNy: Float?,
    onDismiss: () -> Unit,
    onConfirm: (Float, Float) -> Unit,
) {
    val c = LspTheme.colors
    var nx by remember { mutableStateOf(initialNx) }
    var ny by remember { mutableStateOf(initialNy) }

    LspDialog(onDismissRequest = onDismiss, maxHeight = 680.dp) {
        Text("点击画面选择固定位置", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        Text(
            if (nx != null && ny != null) "已选中 (${"%.1f".format(nx!! * 100)}%, ${"%.1f".format(ny!! * 100)}%)"
            else "轻点下方画面中要点击的按钮中心",
            fontSize = 12.sp,
            color = if (nx != null) c.primary else c.onSurfaceVariant,
        )
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(360.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF141618)),
        ) {
            val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            val imgRatio = source.width.toFloat() / source.height.coerceAtLeast(1)
            val boxRatio = boxW / boxH
            val drawW = if (imgRatio > boxRatio) boxW else boxH * imgRatio
            val drawH = if (imgRatio > boxRatio) boxW / imgRatio else boxH
            val left = (boxW - drawW) / 2f
            val top = (boxH - drawH) / 2f

            Image(
                bitmap = source.asImageBitmap(),
                contentDescription = "固定选点画面",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(source, boxW, boxH) {
                        detectTapGestures { pos ->
                            if (pos.x in left..(left + drawW) && pos.y in top..(top + drawH)) {
                                nx = ((pos.x - left) / drawW).coerceIn(0f, 1f)
                                ny = ((pos.y - top) / drawH).coerceIn(0f, 1f)
                            }
                        }
                    },
            )
            Canvas(modifier = Modifier.fillMaxSize()) {
                val px = nx
                val py = ny
                if (px != null && py != null) {
                    val cx = left + px * drawW
                    val cy = top + py * drawH
                    drawCircle(color = Color(0x4410B981), radius = 26f, center = Offset(cx, cy))
                    drawCircle(color = Color(0xFF10B981), radius = 26f, center = Offset(cx, cy), style = Stroke(width = 3.5f))
                    drawLine(Color(0xFF10B981), Offset(cx - 34f, cy), Offset(cx + 34f, cy), strokeWidth = 2.5f)
                    drawLine(Color(0xFF10B981), Offset(cx, cy - 34f), Offset(cx, cy + 34f), strokeWidth = 2.5f)
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton("使用该坐标", kind = LspButtonKind.PRIMARY, enabled = nx != null && ny != null, modifier = Modifier.weight(1f), onClick = { onConfirm(nx!!, ny!!) })
        }
    }
}

@Composable
private fun StepRepeatSelector(
    repeatMode: StepRepeatMode,
    repeatCount: Int,
    repeatIntervalMs: Int,
    onChange: (StepRepeatMode, Int, Int) -> Unit,
) {
    val c = LspTheme.colors
    val activeTab = when {
        repeatMode == StepRepeatMode.TIMES && repeatCount <= 1 -> 0
        repeatMode == StepRepeatMode.TIMES -> 1
        repeatMode == StepRepeatMode.UNTIL_GONE -> 2
        else -> 3
    }
    val tabs = listOf("单次", "指定遍数", "点到消失", "一直重复")

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("单步重复", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
            Text(
                when (activeTab) {
                    0 -> "执行一次"
                    1 -> "重识别并点 ${repeatCount} 遍"
                    2 -> "点到目标消失"
                    else -> "持续重识别点击"
                },
                fontSize = 11.sp,
                color = if (activeTab == 0) c.onSurfaceVariant else c.primary,
                fontWeight = if (activeTab == 0) FontWeight.Normal else FontWeight.Medium,
            )
        }

        // 四段式紧凑胶囊分段条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(c.surfaceSubtle)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            tabs.forEachIndexed { idx, label ->
                val selected = activeTab == idx
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) c.primaryContainer else Color.Transparent)
                        .clickable {
                            when (idx) {
                                0 -> onChange(StepRepeatMode.TIMES, 1, repeatIntervalMs)
                                1 -> onChange(StepRepeatMode.TIMES, if (repeatCount <= 1) 3 else repeatCount, repeatIntervalMs)
                                2 -> onChange(StepRepeatMode.UNTIL_GONE, repeatCount, repeatIntervalMs)
                                else -> onChange(StepRepeatMode.INFINITE, repeatCount, repeatIntervalMs)
                            }
                        }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) c.onPrimaryContainer else c.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }

        // 仅在非「单次」时展开极简内联参数行
        AnimatedVisibility(
            visible = activeTab != 0,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceVariant.copy(alpha = 0.55f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (activeTab == 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        listOf(2, 3, 5, 10).forEach { n ->
                            val hit = repeatCount == n
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(if (hit) c.primaryContainer else c.surface)
                                    .clickable { onChange(StepRepeatMode.TIMES, n, repeatIntervalMs) }
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "${n}遍",
                                    fontSize = 11.sp,
                                    fontWeight = if (hit) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (hit) c.onPrimaryContainer else c.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        // 紧凑内联步进器
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(c.surface)
                                    .clickable(enabled = repeatCount > 2) {
                                        onChange(StepRepeatMode.TIMES, (repeatCount - 1).coerceAtLeast(2), repeatIntervalMs)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("−", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (repeatCount > 2) c.onSurface else c.onSurfaceVariant.copy(alpha = 0.35f))
                            }
                            Text(
                                "${repeatCount}遍",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.onSurface,
                            )
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(c.surface)
                                    .clickable(enabled = repeatCount < 99) {
                                        onChange(StepRepeatMode.TIMES, (repeatCount + 1).coerceAtMost(99), repeatIntervalMs)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("+", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (repeatCount < 99) c.onSurface else c.onSurfaceVariant.copy(alpha = 0.35f))
                            }
                        }
                    }
                } else {
                    Text(
                        text = if (activeTab == 2) "每次重识别并点击，画面不再出现该目标后自动进入下一步" else "每次重识别并持续点击，直到手动停止",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = c.onSurfaceVariant,
                    )
                }

                // 紧凑单行重识别间隔
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("重识别间隔", fontSize = 11.sp, color = c.onSurfaceVariant, modifier = Modifier.weight(1f))
                    listOf(400 to "0.4s", 800 to "0.8s", 1500 to "1.5s", 3000 to "3s").forEach { (ms, lbl) ->
                        val hit = repeatIntervalMs == ms
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (hit) c.primaryContainer else c.surface)
                                .clickable { onChange(repeatMode, repeatCount, ms) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                lbl,
                                fontSize = 11.sp,
                                fontWeight = if (hit) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (hit) c.onPrimaryContainer else c.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickRepeatDialog(
    rule: ScreenRule,
    onDismiss: () -> Unit,
    onSave: (StepRepeatMode, Int, Int) -> Unit,
) {
    val c = LspTheme.colors
    var mode by remember(rule.id) { mutableStateOf(rule.repeatMode) }
    var count by remember(rule.id) { mutableIntStateOf(rule.repeatCount.coerceIn(1, 99)) }
    var intervalMs by remember(rule.id) { mutableIntStateOf(rule.repeatIntervalMs.coerceIn(200, 10000)) }

    LspDialog(onDismissRequest = onDismiss) {
        Text("重复设置 · ${rule.displayName}", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        StepRepeatSelector(
            repeatMode = mode,
            repeatCount = count,
            repeatIntervalMs = intervalMs,
            onChange = { m, cnt, ms ->
                mode = m
                count = cnt
                intervalMs = ms
            },
        )
        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton("保存", kind = LspButtonKind.PRIMARY, modifier = Modifier.weight(1.2f), onClick = { onSave(mode, count, intervalMs) })
        }
    }
}

@Composable
private fun LoopBlockDialog(
    initial: LoopBlock,
    rules: List<ScreenRule>,
    onDismiss: () -> Unit,
    onConfirm: (LoopBlock) -> Unit,
) {
    val c = LspTheme.colors
    val startIdx = rules.indexOfFirst { it.id == initial.startRuleId }.coerceAtLeast(0)
    val endIdx = rules.indexOfFirst { it.id == initial.endRuleId }.coerceAtLeast(startIdx)
    var times by remember { mutableIntStateOf(initial.times.coerceAtLeast(0)) }
    var untilRuleId by remember { mutableStateOf(initial.untilRuleId) }

    LspDialog(onDismissRequest = onDismiss) {
        Text("设置循环区间", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        Text(
            "将重复执行第 ${startIdx + 1} 步「${rules.getOrNull(startIdx)?.displayName.orEmpty()}」到第 ${endIdx + 1} 步「${rules.getOrNull(endIdx)?.displayName.orEmpty()}」",
            fontSize = 12.sp,
            color = c.onSurfaceVariant,
        )

        Text("循环次数", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0 to "不限", 2 to "2次", 3 to "3次", 5 to "5次", 10 to "10次").forEach { (v, lbl) ->
                LspChip(lbl, selected = times == v, modifier = Modifier.weight(1f), onClick = { times = v })
            }
        }
        StepperRow(
            title = "自定义次数（0 = 不限）",
            subtitle = "",
            valueText = if (times <= 0) "不限" else "$times 次",
            canMinus = times > 0,
            canPlus = times < 99,
            onMinus = { times = (times - 1).coerceAtLeast(0) },
            onPlus = { times = (times + 1).coerceAtMost(99) },
        )

        Text("停止条件（可选 · 出现该画面即跳出循环）", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LspChip("不设停止条件", selected = untilRuleId.isBlank(), onClick = { untilRuleId = "" })
            rules.forEachIndexed { idx, r ->
                LspChip(
                    text = "${idx + 1}. ${r.displayName}",
                    selected = untilRuleId == r.id,
                    onClick = { untilRuleId = r.id },
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton(
                "保存循环",
                kind = LspButtonKind.PRIMARY,
                modifier = Modifier.weight(1.2f),
                onClick = { onConfirm(initial.copy(times = times, untilRuleId = untilRuleId)) },
            )
        }
    }
}

@Composable
private fun EmptyHint(text: String, onBack: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text, fontSize = 14.sp, color = LspTheme.colors.onSurfaceVariant)
        LspButton("返回列表", kind = LspButtonKind.OUTLINED, onClick = onBack)
    }
}

private fun newId(prefix: String): String = prefix + "_" + System.currentTimeMillis().toString(36)

private fun shrinkTemplate(src: Bitmap): Bitmap {
    val max = 960
    if (src.width <= max && src.height <= max) return src
    val scale = max.toFloat() / maxOf(src.width, src.height)
    return Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true)
}

/** 整屏场景样板图存 480px 长边即可，既省磁盘又能给 160px 结构初筛提供充足细节。 */
private fun shrinkScene(src: Bitmap): Bitmap {
    val max = 480
    if (src.width <= max && src.height <= max) return src
    val scale = max.toFloat() / maxOf(src.width, src.height)
    return Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true)
}

suspend fun loadAppsForPicker(context: android.content.Context): List<AppEntry> =
    withContext(Dispatchers.IO) { runCatching { AppCatalog.load(context) }.getOrDefault(emptyList()) }

private sealed class TimelineItem {
    abstract val key: String

    data class Single(val index: Int, val rule: ScreenRule) : TimelineItem() {
        override val key: String get() = rule.id
    }

    data class Collection(val groupName: String, val members: List<IndexedValue<ScreenRule>>) : TimelineItem() {
        override val key: String get() = "grp_${groupName}_${members.first().value.id}"
    }
}

private fun buildTimelineItems(rules: List<ScreenRule>, flatMode: Boolean): List<TimelineItem> {
    if (flatMode) return rules.mapIndexed { idx, r -> TimelineItem.Single(idx, r) }
    val out = mutableListOf<TimelineItem>()
    var i = 0
    while (i < rules.size) {
        val g = rules[i].groupName.trim()
        if (g.isBlank()) {
            out.add(TimelineItem.Single(i, rules[i]))
            i++
        } else {
            val members = mutableListOf<IndexedValue<ScreenRule>>()
            while (i < rules.size && rules[i].groupName.trim() == g) {
                members.add(IndexedValue(i, rules[i]))
                i++
            }
            out.add(TimelineItem.Collection(g, members))
        }
    }
    return out
}

@Composable
private fun RuleCollectionCard(
    groupName: String,
    members: List<IndexedValue<ScreenRule>>,
    totalRules: Int,
    expanded: Boolean,
    anyRunning: Boolean,
    globalThreshold: Float,
    auto: AutomationRunner.State,
    taskId: String,
    analysis: Analyzer.Snapshot,
    onToggleExpand: () -> Unit,
    onToggleAll: (Boolean) -> Unit,
    onRename: () -> Unit,
    onUngroup: () -> Unit,
    onEditRule: (ScreenRule) -> Unit,
    onLongPressRule: (ScreenRule) -> Unit,
    onQuickRepeatRule: (ScreenRule) -> Unit,
    onToggleRule: (ScreenRule, Boolean) -> Unit,
) {
    val c = LspTheme.colors
    val enabledCount = members.count { it.value.enabled }
    val firstStep = members.first().index + 1
    val lastStep = members.last().index + 1
    val allEnabled = enabledCount == members.size && members.isNotEmpty()
    val rangeLabel = if (firstStep == lastStep) "第 ${firstStep} 步" else "第 ${firstStep}~${lastStep} 步"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (anyRunning) c.primaryContainer.copy(alpha = 0.25f) else c.surfaceVariant.copy(alpha = 0.45f))
            .border(
                width = if (anyRunning) 1.2.dp else 0.8.dp,
                color = if (anyRunning) c.primary else c.divider,
                shape = RoundedCornerShape(14.dp),
            )
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 合集顶栏（点击展开或收起）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onToggleExpand)
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (anyRunning) c.primary else c.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text("📁", fontSize = 15.sp)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = groupName,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    LspBadge(
                        text = "$rangeLabel · $enabledCount/${members.size}",
                        bg = c.surface,
                        fg = c.onSurfaceVariant,
                    )
                    if (anyRunning) {
                        LspBadge(text = "运行中", bg = c.primary, fg = c.onPrimary)
                    }
                }
                if (!expanded) {
                    Text(
                        text = members.joinToString(" → ") { it.value.displayName },
                        fontSize = 11.sp,
                        color = c.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Switch(
                checked = allEnabled,
                onCheckedChange = onToggleAll,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = c.onPrimary,
                    checkedTrackColor = c.primary,
                    uncheckedThumbColor = c.onSurfaceVariant,
                    uncheckedTrackColor = c.surfaceSubtle,
                    uncheckedBorderColor = Color.Transparent,
                ),
            )
        }

        // 合集操作条（展开/收起 + 重命名 + 拆散）
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LspBadge(
                text = if (expanded) "收起步骤 ▴" else "展开 ${members.size} 步 ▾",
                bg = c.primaryContainer,
                fg = c.onPrimaryContainer,
                onClick = onToggleExpand,
            )
            LspBadge(
                text = "重命名",
                bg = c.surface,
                fg = c.onSurfaceVariant,
                onClick = onRename,
            )
            LspBadge(
                text = "拆散合集",
                bg = c.surface,
                fg = c.onSurfaceVariant,
                onClick = onUngroup,
            )
        }

        // 展开后的组内步骤卡片
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
                Box(
                    modifier = Modifier
                        .padding(start = 6.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
                        .width(2.dp)
                        .background(c.primary.copy(alpha = 0.3f)),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    members.forEach { (idx, r) ->
                        FlowStepCard(
                            index = idx + 1,
                            total = totalRules,
                            rule = r,
                            globalThreshold = globalThreshold,
                            running = auto.running && auto.taskId == taskId &&
                                (auto.stepRuleId == r.id || (auto.stepRuleId.isBlank() && auto.stepName == r.displayName)),
                            score = analysis.scoreOf(r.id),
                            toolMode = ListToolMode.NORMAL,
                            selected = false,
                            onEdit = { onEditRule(r) },
                            onLongPress = { onLongPressRule(r) },
                            onQuickRepeat = { onQuickRepeatRule(r) },
                            onSelectToggle = {},
                            onMoveUp = {},
                            onMoveDown = {},
                            onToggle = { on -> onToggleRule(r, on) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MergeCollectionDialog(
    title: String,
    initialName: String,
    existingGroups: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val c = LspTheme.colors
    var name by remember(initialName) { mutableStateOf(initialName) }
    val presets = remember(existingGroups) {
        (existingGroups + listOf("前置准备", "进入目标页", "领取与确认", "收尾退出")).distinct()
    }

    LspDialog(onDismissRequest = onDismiss) {
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        Text("同名相邻步骤会自动折叠成一个规则合集，让长流程清爽易管。", fontSize = 12.sp, color = c.onSurfaceVariant)
        LspTextField(
            label = "合集名称",
            value = name,
            onValueChange = { name = it },
            placeholder = "例如：前置准备 / 日常领取",
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            presets.forEach { p ->
                val hit = name == p
                LspBadge(
                    text = p,
                    bg = if (hit) c.primaryContainer else c.surfaceVariant,
                    fg = if (hit) c.onPrimaryContainer else c.onSurface,
                    onClick = { name = p },
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LspButton("取消", kind = LspButtonKind.OUTLINED, modifier = Modifier.weight(1f), onClick = onDismiss)
            LspButton("确定", kind = LspButtonKind.PRIMARY, enabled = name.isNotBlank(), modifier = Modifier.weight(1.2f), onClick = { onConfirm(name.trim()) })
        }
    }
}
