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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoti.auto.account.AccountProfile
import com.xiaoti.auto.account.AccountSwitchPolicy
import com.xiaoti.auto.account.BindUidResult
import com.xiaoti.auto.account.WakePolicy
import com.xiaoti.auto.automation.AutomationRunner
import com.xiaoti.auto.account.AccountProfilePolicy
import com.xiaoti.auto.account.AccountRecorder
import com.xiaoti.auto.account.AccountStore
import com.xiaoti.auto.automation.HarvestScheduler
import top.yukonga.miuix.kmp.basic.Text

/**
 * 设置 → 多号轮换（QQ）极简页面：
 * 用户点一下「一键自动识别全部 QQ 账号」，小替全自动在虚拟屏里完成退号/拉起 QQ 账号列表/识别导入，
 * CN UID 在首次轮换登录每个号时全自动绑定，零手动录制负担。
 */
@Composable
fun MultiAccountSubPage() {
    val context = LocalContext.current
    val c = LspTheme.colors

    LaunchedEffect(Unit) {
        AccountStore.init(context)
    }

    val cfg by AccountStore.state.collectAsState()
    val rec by AccountRecorder.state.collectAsState()

    var manualQq by remember { mutableStateOf("") }
    var manualNick by remember { mutableStateOf("") }
    var showManualAdd by remember { mutableStateOf(false) }
    val runner by AutomationRunner.state.collectAsState()
    var returnId by remember { mutableStateOf(AccountStore.returnAccountId(context)) }
    var wakePolicy by remember { mutableStateOf(AccountStore.wakePolicy(context)) }
    var editUid by remember { mutableStateOf<AccountProfile?>(null) }
    var deleteTarget by remember { mutableStateOf<AccountProfile?>(null) }

    LspSectionHeader("轮换开关")
    LspGroupCard {
        LspSwitchRow(
            title = "启用多号自动轮换（QQ）",
            summary = if (cfg.enabled) {
                "已选 ${cfg.enabledAccounts.size} 个账号。单选时只执行指定账号，多选时按顺序执行。"
            } else {
                "关闭时执行游戏当前账号。开启后可指定一个或多个账号。"
            },
            icon = Icons.Filled.AccountCircle,
            checked = cfg.enabled,
            onCheckedChange = { on ->
                AccountStore.setMultiAccountEnabled(context, on)
                HarvestScheduler.rescheduleFromStoredTimers(context)
                if (on && cfg.enabledAccounts.isEmpty()) {
                    Toast.makeText(context, "请先添加并勾选至少一个账号", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    LspSectionHeader("定时上线唤醒策略")
    LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(wakePolicy.desc, fontSize = 12.sp, color = c.onSurfaceVariant)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                WakePolicy.entries.forEach { policy ->
                    LspChip(
                        text = policy.label,
                        selected = wakePolicy == policy,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            wakePolicy = policy
                            AccountStore.setWakePolicy(context, policy)
                            val nextMs = HarvestScheduler.rescheduleFromStoredTimers(context)
                            val tip = if (nextMs > 0L) {
                                "已切换为「${policy.label}」，下次预约：${HarvestScheduler.formatTriggerTime(nextMs)}"
                            } else {
                                "已切换为「${policy.label}」"
                            }
                            Toast.makeText(context, tip, Toast.LENGTH_SHORT).show()
                        },
                    )
                }
            }
        }
    }

    LspSectionHeader("一键自动识别 QQ 账号")
    LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            LspCard(containerColor = c.surfaceVariant) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("自动识别状态", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                        LspBadge(
                            text = if (rec.running) "全自动执行中…" else "就绪",
                            bg = if (rec.running) c.primaryContainer else c.secondaryContainer,
                            fg = if (rec.running) c.onPrimaryContainer else c.onSecondaryContainer,
                        )
                    }
                    Text(rec.statusMessage, fontSize = 12.sp, color = c.onSurfaceVariant)
                }
            }

            LspButton(
                text = if (rec.running) "停止自动识别" else "一键自动识别全部 QQ 账号",
                kind = if (rec.running) LspButtonKind.DANGER else LspButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (rec.running) {
                        AccountRecorder.stop()
                    } else {
                        AccountRecorder.startAutoScanAllQqAccounts(context)
                    }
                },
            )

            Text(
                "点一下即可：小替会自动打开副屏 → 退出当前号 → 展开 QQ 账号列表 → 3 倍放大识别并导入全部账号。大厅 CN UID 会在首次轮换时自动绑定，无需手动操作。",
                fontSize = 11.sp,
                color = c.onSurfaceVariant,
            )
        }
    }

    if (cfg.enabled && cfg.accounts.isNotEmpty()) {
        LspSectionHeader("轮换完成后登录")
        LspCard {
            cfg.loginTargets.forEach { account ->
                LspSwitchRow(
                    title = account.displayName,
                    summary = if (returnId == account.id) "关闭后保留最后执行的账号" else "设为完成后切回的账号",
                    checked = returnId == account.id,
                    enabled = !runner.running && !rec.running,
                    onCheckedChange = { on ->
                        returnId = if (on) account.id else ""
                        AccountStore.setReturnAccount(context, returnId)
                    },
                )
            }
        }
    }

    LspSectionHeader("已导入账号（${cfg.accounts.size}）")
    if (cfg.accounts.isEmpty()) {
        LspCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Text(
                "暂未导入账号，点击上方「一键自动识别全部 QQ 账号」即可自动拉取。",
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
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
                                "QQ：${AccountProfilePolicy.maskQqForLog(acc.qqNumber)}",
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (acc.enabled && !rec.running) {
                                LspButton(
                                    text = "只切号",
                                    kind = LspButtonKind.OUTLINED,
                                    height = 34.dp,
                                    fontSize = 12,
                                    onClick = { AccountRecorder.switchOnly(context, acc) },
                                )
                            }
                            Switch(
                                checked = acc.enabled,
                                onCheckedChange = { on ->
                                    AccountStore.setAccountEnabled(context, acc.id, on)
                                },
                            )
                            LspButton(
                                text = "删",
                                kind = LspButtonKind.DANGER,
                                height = 34.dp,
                                fontSize = 12,
                                onClick = { deleteTarget = acc },
                            )
                        }
                    }
                    Text(
                        "UID：${acc.cnUid.ifBlank { "首次自动绑定" }}",
                        fontSize = 13.sp, color = c.onSurface,
                    )
                    if (acc.cnUid.isNotBlank()) {
                        val invalid = !AccountSwitchPolicy.isCompleteUid(acc.cnUid)
                        LspButton(
                            text = if (invalid) "UID 不完整，点此修正" else "核对并修改 UID",
                            kind = LspButtonKind.OUTLINED,
                            enabled = !rec.running && !runner.running,
                            height = 34.dp, fontSize = 12,
                            onClick = { editUid = acc },
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(8.dp))
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        LspButton(
            text = if (showManualAdd) "收起手动添加" else "手动添加 QQ 号（备用）",
            kind = LspButtonKind.OUTLINED,
            height = 38.dp,
            fontSize = 12,
            modifier = Modifier.fillMaxWidth(),
            onClick = { showManualAdd = !showManualAdd },
        )
        if (showManualAdd) {
            Spacer(Modifier.height(8.dp))
            LspCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LspTextField(
                        value = manualQq,
                        onValueChange = { manualQq = it.filter { ch -> ch.isDigit() }.take(12) },
                        label = "QQ 号（5~12 位数字）",
                        placeholder = "输入 QQ 号",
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
        }
    }

    Spacer(Modifier.height(24.dp))

    editUid?.let { target ->
        var number by remember(target.id) { mutableStateOf("") }
        var confirm by remember(target.id) { mutableStateOf(false) }
        val canSave = !rec.running && !runner.running && number != target.cnUid &&
            AccountSwitchPolicy.isCompleteUid(number)
        LspDialog(onDismissRequest = { editUid = null }) {
            Text("核对 UID · ${target.displayName}", fontWeight = FontWeight.Bold, color = c.onSurface)
            Text("原绑定  ${target.cnUid}", fontSize = 13.sp, color = c.onSurfaceVariant)
            if (confirm) {
                Text("新绑定  $number", fontSize = 14.sp, color = c.onSurface)
                Text("请与游戏画面逐位核对。只更新绑定，不切号，不改变制造配置和倒计时。",
                    fontSize = 12.sp, color = c.onSurfaceVariant)
            } else {
                LspTextField(
                    value = number,
                    onValueChange = { number = it.trim() },
                    label = "输入游戏左下角完整 UID，不含时间戳",
                    placeholder = "20 或 21 位数字",
                    numeric = true,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LspButton(if (confirm) "返回" else "取消", kind = LspButtonKind.OUTLINED,
                    modifier = Modifier.weight(1f),
                    onClick = { if (confirm) confirm = false else editUid = null })
                LspButton(if (confirm) "确认修正" else "下一步", enabled = canSave,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!confirm) {
                            confirm = true
                        } else if (!AutomationRunner.isRunning() && !AccountRecorder.state.value.running &&
                            AccountStore.state.value.findById(target.id)?.cnUid == target.cnUid) {
                            val result = AccountStore.bindCnUid(context, target.id, number)
                            val message = when (result) {
                                is BindUidResult.Bound -> "已更新 UID"
                                is BindUidResult.Conflict -> "该 UID 已绑定其他账号"
                                is BindUidResult.NotFound -> result.reason
                            }
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                            if (result is BindUidResult.Bound) editUid = null
                        } else {
                            Toast.makeText(context, "账号状态有变化，请重新核对", Toast.LENGTH_SHORT).show()
                            editUid = null
                        }
                    })
            }
        }
    }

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
