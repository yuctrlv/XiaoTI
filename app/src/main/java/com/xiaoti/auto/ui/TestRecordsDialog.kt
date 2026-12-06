package com.xiaoti.auto.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.vision.LabRecord
import com.xiaoti.auto.vision.LabRecordStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class RecordImageTab(val label: String) {
    ANNOTATED("标注图"),
    FRAME("原始帧"),
    TEMPLATE("模板图"),
}

/**
 * 规则内集成的「已保存的测试记录」弹窗（原实验室中最实用的记录回看功能，保留删除二次确认）。
 */
@Composable
fun TestRecordsListDialog(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = LspTheme.colors
    val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.US) }

    var records by remember { mutableStateOf<List<LabRecord>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<LabRecord?>(null) }
    var pendingDelete by remember { mutableStateOf<LabRecord?>(null) }

    LaunchedEffect(Unit) {
        records = withContext(Dispatchers.IO) { LabRecordStore.listRecords(context) }
        loaded = true
    }

    LspDialog(onDismissRequest = onDismiss, maxHeight = 640.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("已保存的测试记录", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                Text("共 ${records.size} 条 · 点击查看绿框标注图与点击坐标明细", fontSize = 11.sp, color = c.onSurfaceVariant)
            }
            LspBadge("关闭", bg = c.surfaceVariant, fg = c.onSurface, onClick = onDismiss)
        }

        if (!loaded) {
            Text("正在读取测试记录…", fontSize = 12.sp, color = c.onSurfaceVariant)
        } else if (records.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.surfaceVariant)
                    .padding(18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "暂无测试记录。编辑任意步骤并点「开始测试」后，系统会自动留存带识别框与靶心的记录。",
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = c.onSurfaceVariant,
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                records.forEach { rec ->
                    val thumb by produceState<Bitmap?>(initialValue = null, rec.id) {
                        value = withContext(Dispatchers.IO) {
                            runCatching {
                                val f = if (rec.annotatedFile.isFile) rec.annotatedFile else rec.frameFile
                                if (f.isFile) {
                                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                    BitmapFactory.decodeFile(f.absolutePath, opts)
                                } else null
                            }.getOrNull()
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(c.surfaceVariant)
                            .clickable { viewing = rec }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 58.dp, height = 44.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF121417)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (thumb != null && !thumb!!.isRecycled) {
                                Image(
                                    bitmap = thumb!!.asImageBitmap(),
                                    contentDescription = "标注缩略图",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Text("图", fontSize = 11.sp, color = Color(0xFF9CA3AF))
                            }
                        }

                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = rec.sourceLabel,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = c.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                LspBadge(
                                    text = "${(rec.bestScore * 100).toInt()}%",
                                    bg = if (rec.matched) c.primaryContainer else c.warningContainer,
                                    fg = if (rec.matched) c.onPrimaryContainer else c.onWarningContainer,
                                )
                            }
                            Text(
                                text = "${rec.modeLabel} · ${timeFmt.format(Date(rec.savedAt))} · ${rec.elapsedMs}ms",
                                fontSize = 10.sp,
                                color = c.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (rec.tapDesc.isNotBlank() && rec.tapDesc != "未计算") {
                                Text(
                                    text = rec.tapDesc,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = c.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        LspBadge(
                            text = "删",
                            bg = c.errorContainer,
                            fg = c.onErrorContainer,
                            onClick = { pendingDelete = rec },
                        )
                    }
                }
            }
        }
    }

    viewing?.let { rec ->
        TestRecordDetailDialog(
            record = rec,
            onDismiss = { viewing = null },
            onDelete = {
                viewing = null
                pendingDelete = rec
            },
        )
    }

    pendingDelete?.let { rec ->
        LspConfirmDialog(
            title = "删除这条测试记录？",
            message = "${rec.sourceLabel}\n删除后本地标注图与明细不可恢复。",
            confirmText = "确认删除",
            onConfirm = {
                pendingDelete = null
                scope.launch {
                    withContext(Dispatchers.IO) { LabRecordStore.deleteRecord(context, rec.id) }
                    records = withContext(Dispatchers.IO) { LabRecordStore.listRecords(context) }
                }
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

@Composable
fun TestRecordDetailDialog(
    record: LabRecord,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val c = LspTheme.colors
    var imgTab by remember(record.id) { mutableStateOf(RecordImageTab.ANNOTATED) }
    val timeFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US) }

    val bmp by produceState<Bitmap?>(initialValue = null, record.id, imgTab) {
        value = withContext(Dispatchers.IO) {
            val f = when (imgTab) {
                RecordImageTab.ANNOTATED -> record.annotatedFile
                RecordImageTab.FRAME -> record.frameFile
                RecordImageTab.TEMPLATE -> record.templateFile
            }
            if (f.isFile) runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() else null
        }
    }

    LspDialog(onDismissRequest = onDismiss, maxHeight = 680.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(record.sourceLabel, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${record.modeLabel} · ${record.statusLabel} · ${timeFmt.format(Date(record.savedAt))}",
                    fontSize = 11.sp,
                    color = c.onSurfaceVariant,
                )
            }
            LspBadge(
                text = "${(record.bestScore * 100).toInt()}% / 阈值${(record.threshold * 100).toInt()}%",
                bg = if (record.matched) c.primaryContainer else c.warningContainer,
                fg = if (record.matched) c.onPrimaryContainer else c.onWarningContainer,
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RecordImageTab.entries.forEach { t ->
                LspChip(t.label, imgTab == t, modifier = Modifier.weight(1f), onClick = { imgTab = t })
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(230.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF0E1012))
                .border(0.8.dp, c.divider, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null && !bmp!!.isRecycled) {
                Image(
                    bitmap = bmp!!.asImageBitmap(),
                    contentDescription = imgTab.label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(4.dp),
                )
            } else {
                Text("图片不可用", fontSize = 12.sp, color = Color(0xFF9CA3AF))
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(c.surfaceVariant)
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text("画面：${record.frameWidth}×${record.frameHeight} · 耗时 ${record.elapsedMs}ms", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = c.onSurface)
            Text("识别框：${record.rawBoxDesc}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = c.onSurfaceVariant)
            Text("中心点：${record.centerDesc}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = c.onSurfaceVariant)
            Text("点击回执：${record.tapDesc}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = c.primary)
            if (record.reason.isNotBlank()) {
                Text("说明：${record.reason}", fontSize = 11.sp, color = c.warning)
            }
        }

        if (record.stepLines.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceVariant)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("执行步骤日志", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                record.stepLines.forEach { line ->
                    Text(line, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace, color = c.onSurfaceVariant)
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onDelete != null) {
                LspButton("删除记录", kind = LspButtonKind.DANGER, height = 40.dp, modifier = Modifier.weight(0.9f), onClick = onDelete)
            }
            LspButton("关闭", kind = LspButtonKind.PRIMARY, height = 40.dp, modifier = Modifier.weight(1.1f), onClick = onDismiss)
        }
    }
}
