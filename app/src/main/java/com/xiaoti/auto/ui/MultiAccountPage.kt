package com.xiaoti.auto.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.account.AccountProfile
import com.xiaoti.auto.account.AccountProfilePolicy
import com.xiaoti.auto.account.AccountRecorder
import com.xiaoti.auto.account.AccountStore
import com.xiaoti.auto.account.BindUidResult
import com.xiaoti.auto.automation.HarvestScheduler
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text

/**
 * 设置 → 多号轮换与录制子页面（QQ 多号管理 + 一键扫描/伴随录制 + CN UID 自动绑定）。
 */
@Composable
fun MultiAccountSubPage() {
    val context = LocalContext.current
    val c = LspTheme.colors
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        AccountStore.init(context)
    }

    // 离开页面时自动停止后台持续伴随录制，防止浪费电量
    DisposableEffect(Unit) {
        onDispose {
            if (AccountRecorder.state.value.watching) {
                AccountRecorder.stopWatchRecording()
            }
        }
    }

    val cfg by AccountStore.state.collectAsState()
    val rec by AccountRecorder.state.collectAsState()

    var manualQq by remember { mutableStateOf("") }
    var manualNick by remember { mutableStateOf("") }
    var selectedScanQqs by remember { mutableStateOf(setOf<String>()) }
    var deleteTarget by remember { mutableStateOf<AccountProfile?>(null) }

    // 新扫出账号时默认全选，方便用户一键导入
    LaunchedEffect(rec.discoveredAccounts) {
        if (rec.discoveredAccounts.isNotEmpty()) {
            val freshQqs = rec.discoveredAccounts.map { it.qqNumber }.toSet()
            selectedScanQqs = selectedScanQqs + freshQqs
        }
    }

    LspSectionHeader("轮换开关")
    LspGroupCard {
        LspSwitchRow(
            title = "启用多号自动轮换（QQ）",
            summary = if (cfg.enabled) {
                "已启用 · 当前勾选 ${cfg.enabledAccounts.size} 个账号（≥2 个时启动自动切换轮收）"
            } else {
                "关闭时保持单号运行，互不干扰；开启并录入 ≥2 个 QQ 号后生效"
            },
            icon = Icons.Filled.AccountCircle,
            checked = cfg.enabled,
            onCheckedChange = { on ->
                AccountStore.setMultiAccountEnabled(context, on)
                if (on && cfg.enabledAccounts.size < 2) {
                    Toast.makeText(context, "已开启开关，请至少录入并启用 2 个 QQ 号即可自动轮换", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    LspSectionHeader("一键录制 QQ 号与 CN UID（免手抄）")
    LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "方式 A：点「开始伴随录制」，然后直接在副屏小窗正常切一次号，路过 QQ 账号列表和大厅时自动采集；\n" +
                    "方式 B：在副屏打开对应页面后，点下方单次扫描按钮。",
                fontSize = 12.sp,
                color = c.onSurfaceVariant,
            )

            LspCard(containerColor = c.surfaceVariant) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("录制状态", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                        LspBadge(
                            text = when {
                                rec.watching -> "伴随录制中"
                                rec.scanning -> "识别中…"
                                else -> "空闲"
                            },
                            bg = if (rec.watching) c.primaryContainer else c.secondaryContainer,
                            fg = if (rec.watching) c.onPrimaryContainer else c.onSecondaryContainer,
                        )
                    }
                    Text(rec.statusMessage, fontSize = 12.sp, color = c.onSurfaceVariant)
                    if (rec.detectedCnUid.isNotBlank()) {
                        Text(
                            "最近采集 CN UID：${AccountProfilePolicy.maskUidForLog(rec.detectedCnUid)}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.primary,
                        )
                    }
                }
            }

            LspButton(
                text = if (rec.watching) "停止伴随录制" else "开始伴随录制（边切号边自动记）",
                kind = if (rec.watching) LspButtonKind.DANGER else LspButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (rec.watching) {
                        AccountRecorder.stopWatchRecording()
                    } else {
                        AccountRecorder.startWatchRecording(context)
                    }
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LspButton(
                    text = "扫描 QQ 列表",
                    kind = LspButtonKind.TONAL,
                    enabled = !rec.scanning,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        scope.launch {
                            AccountRecorder.scanQqAccountsOnce()
                        }
                    },
                )
                LspButton(
                    text = "识别大厅 CN UID",
                    kind = LspButtonKind.OUTLINED,
                    enabled = !rec.scanning,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        scope.launch {
                            AccountRecorder.scanAndBindCnUidOnce(context)
                        }
                    },
                )
            }

            if (rec.discoveredAccounts.isNotEmpty()) {
                LspDivider()
                Text(
                    "已扫到 ${rec.discoveredAccounts.size} 个 QQ 账号（点击勾选要导入的账号）：",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.onSurface,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    rec.discoveredAccounts.forEach { entry ->
                        val checked = entry.qqNumber in selectedScanQqs
                        LspChip(
                            text = buildString {
                                if (entry.nickname.isNotBlank()) append("${entry.nickname} · ")
                                append("QQ ${AccountProfilePolicy.maskQqForLog(entry.qqNumber)}")
                            },
                            selected = checked,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                selectedScanQqs = if (checked) {
                                    selectedScanQqs - entry.qqNumber
                                } else {
                                    selectedScanQqs + entry.qqNumber
                                }
                            },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LspButton(
                        text = "导入已选（${selectedScanQqs.size}）",
                        kind = LspButtonKind.PRIMARY,
                        enabled = selectedScanQqs.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val imported = AccountStore.upsertFromScan(
                                context = context,
                                scanned = rec.discoveredAccounts,
                                selectedQqNumbers = selectedScanQqs,
                            )
                            Toast.makeText(context, "已导入，当前共 ${imported.size} 个账号", Toast.LENGTH_SHORT).show()
                        },
                    )
                    LspButton(
                        text = "清空缓存",
                        kind = LspButtonKind.OUTLINED,
                        onClick = {
                            selectedScanQqs = emptySet()
                            AccountRecorder.resetDiscovered()
                        },
                    )
                }
            }
        }
    }

    LspSectionHeader("手动添加 QQ 账号")
    LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LspTextField(
                value = manualQq,
                onValueChange = { manualQq = it.filter { ch -> ch.isDigit() }.take(12) },
                label = "QQ 号（5~12 位数字）",
                placeholder = "用于账号列表精准定位，CN UID 首次登录自动绑定",
                numeric = true,
            )
            LspTextField(
                value = manualNick,
                onValueChange = { manualNick = it.take(20) },
                label = "备注名（可选）",
                placeholder = "例如：大号 / 小号1",
            )
            LspButton(
                text = "添加到轮换列表",
                kind = LspButtonKind.TONAL,
                enabled = manualQq.length >= 5,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val added = AccountStore.addOrUpdateManualAccount(context, manualQq, manualNick)
                    if (added != null) {
                        manualQq = ""
                        manualNick = ""
                        Toast.makeText(context, "已添加「${added.displayName}」", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }

    LspSectionHeader("已录入账号（${cfg.accounts.size}）")
    if (cfg.accounts.isEmpty()) {
        LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Text(
                "暂未录入任何账号。可在上方点「开始伴随录制」或手动输入 QQ 号添加。",
                fontSize = 13.sp,
                color = c.onSurfaceVariant,
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            cfg.accounts.forEachIndexed { idx, acc ->
                LspCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        "${idx + 1}. ${acc.displayName}",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = c.onSurface,
                                    )
                                    if (acc.id == cfg.activeAccountId) {
                                        LspBadge("当前")
                                    }
                                }
                                Text(
                                    "QQ：${AccountProfilePolicy.maskQqForLog(acc.qqNumber)} · " +
                                        if (acc.cnUid.isNotBlank()) {
                                            "UID：${AccountProfilePolicy.maskUidForLog(acc.cnUid)}"
                                        } else {
                                            "UID：首次登录自动绑定"
                                        },
                                    fontSize = 12.sp,
                                    color = c.onSurfaceVariant,
                                )
                                if (acc.nextReadyAtMs > 0L) {
                                    Text(
                                        "预计最早可收：${HarvestScheduler.formatTriggerTime(acc.nextReadyAtMs)}",
                                        fontSize = 11.sp,
                                        color = c.primary,
                                    )
                                }
                            }
                            Switch(
                                checked = acc.enabled,
                                onCheckedChange = { on ->
                                    AccountStore.setAccountEnabled(context, acc.id, on)
                                },
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (rec.detectedCnUid.isNotBlank() && rec.detectedCnUid != acc.cnUid) {
                                LspButton(
                                    text = "绑定已采集 UID",
                                    kind = LspButtonKind.TONAL,
                                    height = 36.dp,
                                    fontSize = 12,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        when (val res = AccountStore.bindCnUid(context, acc.id, rec.detectedCnUid)) {
                                            is BindUidResult.Bound ->
                                                Toast.makeText(context, "已绑定 UID 到「${acc.displayName}」", Toast.LENGTH_SHORT).show()
                                            is BindUidResult.Conflict ->
                                                Toast.makeText(
                                                    context,
                                                    "冲突：该 UID 已绑定给「${res.conflictAccount.displayName}」",
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            is BindUidResult.NotFound ->
                                                Toast.makeText(context, res.reason, Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                )
                            } else {
                                LspButton(
                                    text = "识别并绑定当前大厅 UID",
                                    kind = LspButtonKind.OUTLINED,
                                    enabled = !rec.scanning,
                                    height = 36.dp,
                                    fontSize = 12,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            val uid = AccountRecorder.scanAndBindCnUidOnce(context, acc.id)
                                            if (!uid.isNullOrBlank()) {
                                                Toast.makeText(context, AccountRecorder.state.value.statusMessage, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                )
                            }
                            LspButton(
                                text = "删除",
                                kind = LspButtonKind.DANGER,
                                height = 36.dp,
                                fontSize = 12,
                                onClick = { deleteTarget = acc },
                            )
                        }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(24.dp))

    deleteTarget?.let { target ->
        LspConfirmDialog(
            title = "删除账号「${target.displayName}」？",
            message = "仅从小替轮换列表移除（不影响手机 QQ 登录态），该账号独立保存的 4 台配置也会一并清除。",
            confirmText = "确认删除",
            danger = true,
            onDismiss = { deleteTarget = null },
            onConfirm = {
                AccountStore.removeAccount(context, target.id)
                deleteTarget = null
            },
        )
    }
}
