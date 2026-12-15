package com.xiaoti.auto.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.BuildConfig
import com.xiaoti.auto.R
import com.xiaoti.auto.automation.LogExporter
import com.xiaoti.auto.automation.RunLog
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text

private enum class LogFilter(val label: String) {
    ALL("全部"),
    RECOGNIZE("识别"),
    ACTION("动作"),
    SYSTEM("系统"),
}


/**
 * 独立「日志」页（对标 LSPosed LogsFragment）：
 * - 分类 Tab（全部 / 识别 / 动作 / 系统）+ 关键词搜索
 * - 顶栏工具：导出 txt、复制全部、自动换行开关、一键置顶/置底
 * - 单条点击或长按快速复制
 * - 清空日志强制二次确认弹窗，杜绝误触丢失排查记录
 */
@Composable
fun LogPage(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val all by RunLog.entries.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = LspTheme.colors
    val listState = rememberLazyListState()

    var filter by remember { mutableStateOf(LogFilter.ALL) }
    var query by remember { mutableStateOf("") }
    var wordWrap by remember { mutableStateOf(true) }
    var confirmClear by remember { mutableStateOf(false) }
    var viewingSnapshot by remember { mutableStateOf<RunLog.Entry?>(null) }
    var statusTip by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { RunLog.reload() }

    val shown = remember(all, filter, query) {
        val byKind = when (filter) {
            LogFilter.ALL -> all
            LogFilter.RECOGNIZE -> all.filter { it.kind == RunLog.Kind.MATCH || it.kind == RunLog.Kind.OCR }
            LogFilter.ACTION -> all.filter { it.kind == RunLog.Kind.ACT || it.kind == RunLog.Kind.SCROLL }
            LogFilter.SYSTEM -> all.filter { it.kind == RunLog.Kind.TASK || it.kind == RunLog.Kind.SYS }
        }
        val q = query.trim()
        if (q.isEmpty()) byKind
        else byKind.filter {
            it.text.contains(q, ignoreCase = true) ||
                it.ruleId.contains(q, ignoreCase = true) ||
                it.kind.label.contains(q, ignoreCase = true)
        }
    }

    LaunchedEffect(shown.size) {
        if (shown.isNotEmpty() && listState.firstVisibleItemIndex <= 1) {
            listState.animateScrollToItem(0)
        }
    }

    fun copyText(label: String, text: String, toast: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
    }

    Column(modifier = modifier.fillMaxSize()) {
        // 顶栏（对标 LSPosed LogsFragment Toolbar）
        LspTopBar(
            title = "日志",
            subtitle = if (enabled) "记录中 · 共 ${all.size} 条" else "已关闭 · 前往设置开启",
            actions = {
                LspBadge(
                    text = "导出",
                    bg = c.primaryContainer,
                    fg = c.onPrimaryContainer,
                    onClick = if (all.isNotEmpty()) {
                        {
                            statusTip = LogExporter.export(context)
                            Toast.makeText(context, statusTip, Toast.LENGTH_LONG).show()
                        }
                    } else null,
                )
                LspBadge(
                    text = "复制",
                    bg = c.surfaceVariant,
                    fg = c.onSurface,
                    onClick = if (shown.isNotEmpty()) {
                        {
                            val text = shown.joinToString("\n") { formatSingleLine(it) }
                            copyText("dfm-log", text, "已复制 ${shown.size} 条日志")
                        }
                    } else null,
                )
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (all.isNotEmpty()) c.errorContainer else c.surfaceVariant)
                        .let { mod ->
                            if (all.isNotEmpty()) mod.combinedClickable(onClick = { confirmClear = true }) else mod
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "清空日志",
                        tint = if (all.isNotEmpty()) c.onErrorContainer else c.onSurfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier.size(17.dp),
                    )
                }
            },
        )

        // 分类标签栏（对标 LSPosed TabLayout）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LogFilter.entries.forEach { tab ->
                LspChip(
                    text = tab.label,
                    selected = filter == tab,
                    onClick = { filter = tab },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // 搜索框 + 换行 / 置顶 / 置底工具条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LspTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = "按关键词 / 规则 ID 筛选…",
                modifier = Modifier.weight(1f),
            )
            LspBadge(
                text = if (wordWrap) "换行" else "单行",
                bg = if (wordWrap) c.primaryContainer else c.surfaceVariant,
                fg = if (wordWrap) c.onPrimaryContainer else c.onSurfaceVariant,
                onClick = { wordWrap = !wordWrap },
            )
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceVariant)
                    .combinedClickable(
                        onClick = {
                            if (shown.isNotEmpty()) scope.launch { listState.animateScrollToItem(0) }
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "置顶", tint = c.onSurface, modifier = Modifier.size(18.dp))
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceVariant)
                    .combinedClickable(
                        onClick = {
                            if (shown.isNotEmpty()) scope.launch { listState.animateScrollToItem(shown.lastIndex) }
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "置底", tint = c.onSurface, modifier = Modifier.size(18.dp))
            }
        }

        if (statusTip.isNotBlank()) {
            Text(
                text = statusTip,
                fontSize = 11.sp,
                color = c.primary,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp),
            )
        }

        LspDivider()

        if (shown.isEmpty()) {
            LspCard(
                modifier = Modifier.padding(16.dp),
                containerColor = c.surfaceVariant,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = "空日志",
                        tint = c.primary,
                        modifier = Modifier.size(36.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (all.isEmpty()) "暂无运行日志" else "没有匹配的日志记录",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.onSurface,
                        )
                        Text(
                            if (all.isEmpty()) {
                                "运行后这里会实时记录每帧识别分数、动作执行与系统状态。\n" +
                                    "本地路径：Android/data/${BuildConfig.APPLICATION_ID}/files/run.log（超过 512KB 自动滚动）。"
                            } else {
                                "请尝试切换分类标签或清空搜索关键词。"
                            },
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = c.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            Text(
                "显示 ${shown.size} / ${all.size} 条 · 点击任意日志可复制该条",
                fontSize = 11.sp,
                color = c.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
            )
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 20.dp),
            ) {
                items(shown, key = { it.seq }) { entry ->
                    LogEntryRow(
                        entry = entry,
                        wordWrap = wordWrap,
                        onCopy = {
                            copyText("dfm-log-line", formatSingleLine(entry), "已复制该条日志")
                        },
                        onViewSnapshot = if (entry.imagePath.isNotBlank() && File(entry.imagePath).isFile) {
                            { viewingSnapshot = entry }
                        } else null,
                    )
                }
            }
        }
    }

    if (confirmClear) {
        LspConfirmDialog(
            title = "清空全部运行日志？",
            message = "当前共有 ${all.size} 条日志记录，清空后将同时删除本地 run.log 文件，无法撤销。如需留档请先点「导出」。",
            confirmText = "确认清空",
            onConfirm = {
                confirmClear = false
                RunLog.clear()
                statusTip = "已清空全部运行日志"
            },
            onDismiss = { confirmClear = false },
        )
    }

    viewingSnapshot?.let { entry ->
        val bmp = remember(entry.imagePath) { BitmapFactory.decodeFile(entry.imagePath) }
        LspDialog(onDismissRequest = { viewingSnapshot = null }) {
            Text("报错现场截图", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
            Text(
                "${RunLog.formatTime(entry.at)} · ${entry.text}",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = c.onSurfaceVariant,
            )
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "现场截图",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black),
                )
            } else {
                Text("截图文件已清理或无法读取", fontSize = 12.sp, color = c.error)
            }
            LspButton(
                text = "关闭",
                kind = LspButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
                onClick = { viewingSnapshot = null },
            )
        }
    }
}

private fun formatSingleLine(e: RunLog.Entry): String = buildString {
    append("[").append(RunLog.formatTime(e.at)).append("] ")
    append("[").append(e.kind.label).append("] ")
    if (e.ruleId.isNotBlank()) append(e.ruleId).append(" ")
    if (e.score >= 0f) append("${(e.score * 100).toInt()}% ")
    append(e.text)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LogEntryRow(
    entry: RunLog.Entry,
    wordWrap: Boolean,
    onCopy: () -> Unit,
    onViewSnapshot: (() -> Unit)? = null,
) {
    val c = LspTheme.colors
    val accent = when (entry.kind) {
        RunLog.Kind.MATCH -> c.primary
        RunLog.Kind.ACT -> c.warning
        RunLog.Kind.SCROLL -> Color(0xFF06B6D4)
        RunLog.Kind.TASK -> Color(0xFF3B82F6)
        RunLog.Kind.OCR -> Color(0xFF8B5CF6)
        else -> c.onSurfaceVariant
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onCopy, onLongClick = onCopy),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 3.dp)
                    .width(3.dp)
                    .height(28.dp)
                    .background(accent, RoundedCornerShape(2.dp)),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        RunLog.formatTime(entry.at),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = c.onSurfaceVariant,
                    )
                    Text(entry.kind.label, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = accent)
                    if (entry.ruleId.isNotBlank()) {
                        Text(entry.ruleId, fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = c.onSurfaceVariant, maxLines = 1)
                    }
                    if (entry.score >= 0f) {
                        Text("${(entry.score * 100).toInt()}%", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = accent)
                    }
                }
                val textMod = if (wordWrap) Modifier.fillMaxWidth()
                else Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                Box(modifier = textMod) {
                    Text(
                        text = entry.text,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 16.sp,
                        color = c.onSurface,
                        maxLines = if (wordWrap) Int.MAX_VALUE else 1,
                    )
                }
                if (onViewSnapshot != null) {
                    LspBadge(
                        text = "🖼 查看现场截图",
                        bg = c.errorContainer,
                        fg = c.onErrorContainer,
                        onClick = onViewSnapshot,
                    )
                }
            }
        }
        LspDivider()
    }
}
