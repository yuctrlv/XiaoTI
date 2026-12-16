package com.xiaoti.auto.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.xiaoti.auto.account.AccountSwitchPolicy.AccountScreen
import com.xiaoti.auto.account.AccountSwitchPolicy.QqAccountEntry
import com.xiaoti.auto.automation.RunLog
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 多号「一键扫描 / 边操作边录制」控制器。
 *
 * 两种录制用法（均零手动抄写 10 位 QQ 号或 21 位 CN UID）：
 * 1. **单次按需扫描**：
 *    - [scanQqAccountsOnce]：用户在副屏打开「选择要登录的账号」页后点一下，扫出全部 QQ 号供打勾导入；
 *    - [scanAndBindCnUidOnce]：进入游戏大厅/设置页后点一下，自动 3x 放大读出左下角稳定 CN UID 并绑定到指定账号。
 * 2. **持续静默伴随录制（[startWatchRecording] / [stopWatchRecording]）**：
 *    - 用户点「开始录制」后，只需要自己在副屏里正常操作切一次号；
 *    - 控制器每 1.2s 静默识别一帧：路过 QQ 账号列表自动收齐全部 QQ 号，进入大厅自动抓出 CN UID 提示一键绑定。
 */
object AccountRecorder {

    private const val WATCH_INTERVAL_MS = 1200L

    data class RecordState(
        /** 是否正在持续伴随录制中 */
        val watching: Boolean = false,
        /** 是否正在执行单次扫描 */
        val scanning: Boolean = false,
        /** 最近识别到的界面类型 */
        val lastScreen: AccountScreen = AccountScreen.UNKNOWN,
        /** 本次录制累计扫到的 QQ 账号候选列表（按 QQ 号去重） */
        val discoveredAccounts: List<QqAccountEntry> = emptyList(),
        /** 最近一次在大厅/设置页扫到的稳定 CN UID */
        val detectedCnUid: String = "",
        /** 面向用户的中文状态与引导文案 */
        val statusMessage: String = "未开始录制",
        val lastUpdatedAtMs: Long = 0L,
    )

    private val _state = MutableStateFlow(RecordState())
    val state: StateFlow<RecordState> = _state.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var watchJob: Job? = null

    /** 清空本次录制暂存的候选结果 */
    fun resetDiscovered() {
        _state.value = _state.value.copy(
            discoveredAccounts = emptyList(),
            detectedCnUid = "",
            lastScreen = AccountScreen.UNKNOWN,
            statusMessage = "已清空本次录制缓存",
            lastUpdatedAtMs = System.currentTimeMillis(),
        )
    }

    /**
     * 单次扫描当前副屏上的 QQ 账号列表（用于「一键扫描 QQ 号」按钮）。
     */
    suspend fun scanQqAccountsOnce(): List<QqAccountEntry> = withContext(Dispatchers.Default) {
        _state.value = _state.value.copy(scanning = true, statusMessage = "正在识别副屏画面...")
        val bmp = acquireFrameBitmap()
        if (bmp == null) {
            _state.value = _state.value.copy(
                scanning = false,
                statusMessage = "未获取到副屏画面，请先启动虚拟屏并打开游戏",
                lastUpdatedAtMs = System.currentTimeMillis(),
            )
            return@withContext emptyList()
        }
        try {
            val report = AccountSwitchVision.inspectFrame(bmp, readCnUidIfLoggedIn = false)
            val screen = report.detection.screen
            if (screen == AccountScreen.QQ_ACCOUNT_PICKER) {
                val merged = mergeDiscovered(_state.value.discoveredAccounts, report.qqAccounts)
                val msg = if (report.qqAccounts.isNotEmpty()) {
                    "已扫到 ${report.qqAccounts.size} 个 QQ 账号，请勾选需要轮换的账号导入"
                } else {
                    "已在账号列表页，但暂未识别到清晰 QQ 号，请稍候重试"
                }
                _state.value = _state.value.copy(
                    scanning = false,
                    lastScreen = screen,
                    discoveredAccounts = merged,
                    statusMessage = msg,
                    lastUpdatedAtMs = System.currentTimeMillis(),
                )
                if (report.qqAccounts.isNotEmpty()) {
                    RunLog.record(
                        RunLog.Kind.SYS,
                        text = "录制扫描到 ${report.qqAccounts.size} 个 QQ 账号：" +
                            report.qqAccounts.joinToString("、") { AccountProfilePolicy.maskQqForLog(it.qqNumber) },
                    )
                }
                return@withContext merged
            } else {
                val hint = when (screen) {
                    AccountScreen.LOGIN_PAGE -> "当前在游戏登录页，请先点「QQ登录」→「切换账号」进入账号列表后再扫描"
                    AccountScreen.QQ_AUTH_CONFIRM -> "当前在 QQ 授权页，请先点下方「切换账号」打开账号列表后再扫描"
                    AccountScreen.GAME_LOBBY -> "当前已在游戏大厅，请先去设置退出登录再打开 QQ 账号列表（或直接点「识别 CN UID」）"
                    AccountScreen.GAME_SETTINGS -> "当前在游戏设置页，请点右下角「退出登录」后重新打开 QQ 账号列表"
                    else -> "当前未处于 QQ「选择要登录的账号」页，请先在副屏打开账号列表"
                }
                _state.value = _state.value.copy(
                    scanning = false,
                    lastScreen = screen,
                    statusMessage = hint,
                    lastUpdatedAtMs = System.currentTimeMillis(),
                )
                return@withContext emptyList()
            }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * 单次扫描当前副屏左下角稳定 `CN UID`；若传入了 [targetAccountId] 则自动校验并绑定入库。
     */
    suspend fun scanAndBindCnUidOnce(
        context: Context,
        targetAccountId: String = "",
    ): String? = withContext(Dispatchers.Default) {
        _state.value = _state.value.copy(scanning = true, statusMessage = "正在局部放大识别左下角 CN UID...")
        val bmp = acquireFrameBitmap()
        if (bmp == null) {
            _state.value = _state.value.copy(
                scanning = false,
                statusMessage = "未获取到副屏画面，请先启动虚拟屏并进入游戏大厅",
                lastUpdatedAtMs = System.currentTimeMillis(),
            )
            return@withContext null
        }
        try {
            val report = AccountSwitchVision.inspectFrame(bmp, readCnUidIfLoggedIn = true)
            val uid = report.cnUid ?: AccountSwitchVision.recognizeCnUid(bmp)
            if (uid.isNullOrBlank()) {
                _state.value = _state.value.copy(
                    scanning = false,
                    lastScreen = report.detection.screen,
                    statusMessage = "未识别到左下角 CN UID，请确认已进入游戏大厅或设置页",
                    lastUpdatedAtMs = System.currentTimeMillis(),
                )
                return@withContext null
            }

            val masked = AccountProfilePolicy.maskUidForLog(uid)
            val msg = if (targetAccountId.isNotBlank()) {
                when (val bindRes = AccountStore.bindCnUid(context, targetAccountId, uid)) {
                    is BindUidResult.Bound ->
                        "已识别并绑定 CN UID（$masked）到「${bindRes.boundAccount.displayName}」"
                    is BindUidResult.Conflict ->
                        "CN UID（$masked）已绑定给「${bindRes.conflictAccount.displayName}」，未覆盖，请核对当前登录账号"
                    is BindUidResult.NotFound ->
                        "已识别 CN UID（$masked），但${bindRes.reason}"
                }
            } else {
                "已识别左下角 CN UID（$masked），可选择对应 QQ 账号一键绑定"
            }

            _state.value = _state.value.copy(
                scanning = false,
                lastScreen = report.detection.screen,
                detectedCnUid = uid,
                statusMessage = msg,
                lastUpdatedAtMs = System.currentTimeMillis(),
            )
            RunLog.record(RunLog.Kind.SYS, text = msg)
            return@withContext uid
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * 启动「边操作边自动录制」模式：
     * 用户只需自己在副屏切一次号，录制器自动抓出沿途出现的 QQ 账号列表与大厅 CN UID。
     */
    fun startWatchRecording(context: Context) {
        if (watchJob?.isActive == true) return
        val appCtx = context.applicationContext
        _state.value = _state.value.copy(
            watching = true,
            statusMessage = "录制中：请在副屏正常切一次号，经过账号列表与大厅时将自动采集 QQ 号和 CN UID",
            lastUpdatedAtMs = System.currentTimeMillis(),
        )
        watchJob = scope.launch {
            while (isActive) {
                val bmp = acquireFrameBitmap()
                if (bmp != null) {
                    try {
                        val report = AccountSwitchVision.inspectFrame(bmp, readCnUidIfLoggedIn = true)
                        val cur = _state.value
                        var nextDiscovered = cur.discoveredAccounts
                        var nextUid = cur.detectedCnUid
                        var msg = cur.statusMessage

                        when (report.detection.screen) {
                            AccountScreen.QQ_ACCOUNT_PICKER -> {
                                if (report.qqAccounts.isNotEmpty()) {
                                    nextDiscovered = mergeDiscovered(cur.discoveredAccounts, report.qqAccounts)
                                    msg = "录制中：已自动采集 ${nextDiscovered.size} 个 QQ 账号，可继续进大厅采集 CN UID 或点完成"
                                }
                            }

                            AccountScreen.GAME_LOBBY, AccountScreen.GAME_SETTINGS -> {
                                val uid = report.cnUid
                                if (!uid.isNullOrBlank()) {
                                    nextUid = uid
                                    val masked = AccountProfilePolicy.maskUidForLog(uid)
                                    val existing = AccountStore.reload(appCtx).findByCnUid(uid)
                                    msg = if (existing != null) {
                                        "录制中：识别到大厅 CN UID（$masked），已对应「${existing.displayName}」"
                                    } else {
                                        "录制中：已采集到大厅 CN UID（$masked），可在页面中一键绑定到目标账号"
                                    }
                                }
                            }

                            else -> Unit
                        }

                        _state.value = cur.copy(
                            lastScreen = report.detection.screen,
                            discoveredAccounts = nextDiscovered,
                            detectedCnUid = nextUid,
                            statusMessage = msg,
                            lastUpdatedAtMs = System.currentTimeMillis(),
                        )
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
                delay(WATCH_INTERVAL_MS)
            }
        }
    }

    /** 停止持续伴随录制 */
    fun stopWatchRecording() {
        watchJob?.cancel()
        watchJob = null
        val cur = _state.value
        _state.value = cur.copy(
            watching = false,
            statusMessage = "已停止录制（共采集 ${cur.discoveredAccounts.size} 个 QQ 账号）",
            lastUpdatedAtMs = System.currentTimeMillis(),
        )
    }

    /** 优先零 IPC 取原尺寸扶正图，不可用时兜底拉 JPEG 解码 */
    private fun acquireFrameBitmap(): Bitmap? {
        VirtualScreenClient.grabLatestBitmap()?.let { return it }
        val jpeg = VirtualScreenClient.grabFrameForOcr() ?: return null
        if (jpeg.isEmpty()) return null
        return runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
    }

    private fun mergeDiscovered(
        old: List<QqAccountEntry>,
        fresh: List<QqAccountEntry>,
    ): List<QqAccountEntry> {
        val map = LinkedHashMap<String, QqAccountEntry>()
        old.forEach { map[it.qqNumber] = it }
        fresh.forEach { entry ->
            val prev = map[entry.qqNumber]
            if (prev == null || (prev.nickname.isBlank() && entry.nickname.isNotBlank())) {
                map[entry.qqNumber] = entry
            }
        }
        return map.values.toList()
    }
}
