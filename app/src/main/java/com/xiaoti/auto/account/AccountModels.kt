package com.xiaoti.auto.account

import com.xiaoti.auto.account.AccountSwitchPolicy.QqAccountEntry

/**
 * 多号轮换的数据模型与纯业务逻辑（零 Android 依赖，可直接在 JVM 下单测）。
 */
enum class LoginPlatform(val label: String) {
    QQ("QQ"),
}

/** 定时上线唤醒策略（可在「设置 → 多号轮换」中随时切换） */
enum class WakePolicy(val label: String, val desc: String) {
    PER_ACCOUNT_ALL_READY("单号全造好", "同一账号启用台全部造完再上线，多号各自独立"),
    ALL_ACCOUNTS_READY("全号全造好", "等所有参与轮换的账号全部造完，统一上线一次全收"),
    ANY_STATION_READY("任一台到期", "任意一个制造台造好立刻上线，不浪费冷却"),
}

/** 单个游戏账号档案（含独立 4 台制造配置与倒计时） */
data class AccountProfile(
    /** 稳定唯一标识，格式：qq_<qqNumber> */
    val id: String,
    val platform: LoginPlatform = LoginPlatform.QQ,
    /** 纯数字 QQ 号（账号列表页唯一匹配凭据） */
    val qqNumber: String,
    /** 昵称 / 备注（扫描时自动带出，用户可自定义） */
    val nickname: String = "",
    /** 游戏左下角稳定 CN UID（已剥离时间戳，首次登录自动绑定，后续防登错核对） */
    val cnUid: String = "",
    /** 是否参与多号轮换 */
    val enabled: Boolean = true,
    /** 轮换顺序（越小越先执行） */
    val order: Int = 0,
    /** 该账号独立的 4 台配置与倒计时 JSON（空串表示沿用默认模板） */
    val stationsJson: String = "",
    /** 最近一次完成收菜时间戳（毫秒） */
    val lastRunAtMs: Long = 0L,
    /** 该账号 4 台里最早预计完成时间戳（毫秒，0 = 未知） */
    val nextReadyAtMs: Long = 0L,
) {
    val displayName: String
        get() = nickname.ifBlank { "QQ ${AccountProfilePolicy.maskQqForLog(qqNumber)}" }
}

/** 全局多号配置快照 */
data class MultiAccountConfig(
    /** 总开关：默认 false，单号老用户 0 影响 */
    val enabled: Boolean = false,
    /** 当前已激活 / 正在操作的账号 ID */
    val activeAccountId: String = "",
    /** 按 order 排序的账号列表 */
    val accounts: List<AccountProfile> = emptyList(),
) {
    val enabledAccounts: List<AccountProfile>
        get() = accounts.filter { it.enabled }.sortedBy { it.order }

    /** 首页和执行器共用同一组轮换账号。浏览配置不改变登录状态。 */
    val rotationAccounts: List<AccountProfile>
        get() = if (enabled) enabledAccounts else emptyList()

    /** 首页立即切号独立于自动任务的参与名单。 */
    val loginTargets: List<AccountProfile> get() = accounts.sortedBy { it.order }

    /** 首页用于本地预览倒计时与独立制造配置的账号栏：开轮换看轮换名单，关轮换看全部已导入账号。 */
    val previewAccounts: List<AccountProfile>
        get() = if (enabled) rotationAccounts else loginTargets

    val missingTarget: Boolean get() = enabled && accounts.none { it.enabled }

    fun viewedAccount(selectedId: String): AccountProfile? {
        val rotation = rotationAccounts
        return rotation.firstOrNull { it.id == selectedId }
            ?: rotation.firstOrNull { it.id == activeAccountId }
            ?: rotation.firstOrNull()
    }

    /** 首页当前选中的预览账号（不改变登录状态；关轮换时也支持浏览任意已导入账号的独立计时）。 */
    fun previewAccount(selectedId: String): AccountProfile? {
        val list = previewAccounts
        return list.firstOrNull { it.id == selectedId }
            ?: list.firstOrNull { it.id == activeAccountId }
            ?: list.firstOrNull()
    }

    /** 实际点击「开始运行」时应执行的账号名单：开轮换按勾选名单，关轮换按首页当前选中的账号。 */
    fun resolveExecutionTargets(selectedId: String): List<AccountProfile> {
        if (enabled) return rotationAccounts
        return listOfNotNull(previewAccount(selectedId))
    }

    fun findById(id: String): AccountProfile? = accounts.firstOrNull { it.id == id }

    fun findByQq(qqNumber: String): AccountProfile? {
        val clean = qqNumber.filter { it.isDigit() }
        return accounts.firstOrNull { it.qqNumber == clean }
    }

    fun findByCnUid(cnUid: String): AccountProfile? {
        val clean = cnUid.trim()
        if (clean.isEmpty()) return null
        return accounts.firstOrNull { it.cnUid == clean }
    }
}

/** CN UID 绑定结果 */
sealed class BindUidResult {
    data class Bound(val updatedAccounts: List<AccountProfile>, val boundAccount: AccountProfile) : BindUidResult()
    data class Conflict(val conflictAccount: AccountProfile) : BindUidResult()
    data class NotFound(val reason: String) : BindUidResult()
}

/** 登录后 CN UID 核对结论 */
enum class UidVerifyOutcome {
    /** 目标账号尚未绑定 UID，本次可直接自动绑定 */
    FIRST_BIND_NEEDED,
    /** 核对一致，确认登录在正确账号 */
    MATCHED,
    /** 严重不匹配：实际登录的账号与目标账号不一致 */
    MISMATCH,
    /** 本帧未识别到有效 CN UID */
    UNREADABLE,
}

/** 多号管理与录制相关的纯逻辑规则 */
object AccountProfilePolicy {
    /** 未建立任何计时的账号首次检查。停用全部制造台的账号不参与。 */
    @JvmOverloads
    fun dueForInspection(
        enabledFinishTimes: List<Long>,
        now: Long,
        policy: WakePolicy = WakePolicy.ANY_STATION_READY,
    ): Boolean {
        if (enabledFinishTimes.isEmpty()) return false
        val timed = enabledFinishTimes.filter { it > 0L }
        if (timed.isEmpty()) return true
        return when (policy) {
            WakePolicy.ANY_STATION_READY -> timed.any { it <= now }
            WakePolicy.PER_ACCOUNT_ALL_READY,
            WakePolicy.ALL_ACCOUNTS_READY -> timed.all { it <= now }
        }
    }

    /**
     * 按唤醒策略筛选本次需要切号执行的账号：
     * - ANY_STATION_READY：任意在造台到期即执行该号；
     * - PER_ACCOUNT_ALL_READY：该号所有在造台都造好即执行该号；
     * - ALL_ACCOUNTS_READY：仅当全部轮换账号的在造台都造好（或有首次未建计时的号）时才统一上线执行全部到期号。
     */
    fun selectDueAccounts(
        accountTimes: List<Pair<AccountProfile, List<Long>>>,
        now: Long,
        policy: WakePolicy,
    ): List<AccountProfile> {
        if (accountTimes.isEmpty()) return emptyList()
        val eligible = accountTimes.filter { (_, times) -> times.isNotEmpty() }
        if (eligible.isEmpty()) return emptyList()
        if (policy == WakePolicy.ALL_ACCOUNTS_READY) {
            val allReady = eligible.all { (_, times) -> dueForInspection(times, now, policy) }
            return if (allReady) eligible.map { it.first } else emptyList()
        }
        return eligible
            .filter { (_, times) -> dueForInspection(times, now, policy) }
            .map { it.first }
    }

    /**
     * 手动点击「开始轮换」时的三层智能挑号：
     * 1. 先按用户配置的唤醒策略挑到期账号；
     * 2. 若策略下暂无全好号（例如「单号全造好」下星空已好 3/4 台），优先只执行「任一台已造好」的账号，直接跳过未到期的账号；
     * 3. 若全部账号所有台子都未到期，才全部巡检同步一次最新倒计时。
     */
    fun selectAccountsForManualRun(
        accountTimes: List<Pair<AccountProfile, List<Long>>>,
        now: Long,
        policy: WakePolicy,
    ): List<AccountProfile> {
        val byPolicy = selectDueAccounts(accountTimes, now, policy)
        if (byPolicy.isNotEmpty()) return byPolicy
        val anyReady = selectDueAccounts(accountTimes, now, WakePolicy.ANY_STATION_READY)
        if (anyReady.isNotEmpty()) return anyReady
        return accountTimes.map { it.first }
    }

    /**
     * 对待执行的多号列表做「就近优先」排序：
     * 若列表包含多个账号，优先把首页当前选中或游戏内已登录的账号排到第 1 位，
     * 其余账号保持原有顺序，既符合直觉又能少切一次号。
     */
    fun prioritizeExecutionOrder(
        dueAccounts: List<AccountProfile>,
        vararg preferredAccountIds: String?,
    ): List<AccountProfile> {
        if (dueAccounts.size <= 1) return dueAccounts
        val preferred = preferredAccountIds
            .asSequence()
            .mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
            .mapNotNull { id -> dueAccounts.firstOrNull { it.id == id } }
            .firstOrNull()
            ?: return dueAccounts
        if (dueAccounts.first().id == preferred.id) return dueAccounts
        return listOf(preferred) + dueAccounts.filterNot { it.id == preferred.id }
    }

    fun nextAlarmMs(finishTimes: List<Long>, now: Long): Long =
        finishTimes.filter { it > now }.minOrNull()?.plus(120_000L) ?: 0L

    /**
     * 按唤醒策略计算下一次定时闹钟时间戳（+2 分钟缓冲）：
     * - ANY_STATION_READY：所有账号所有未到期台子中取最早（min）；
     * - PER_ACCOUNT_ALL_READY：每个账号先取自身所有在造台子的最晚完成时间（max），再在所有账号未到期的全好时间里取最早（min）；
     * - ALL_ACCOUNTS_READY：取所有账号所有未到期台子的最晚完成时间（max）。
     */
    fun nextAlarmMsByPolicy(
        accountFinishGroups: List<List<Long>>,
        now: Long,
        policy: WakePolicy,
    ): Long {
        val validGroups = accountFinishGroups.map { grp -> grp.filter { it > 0L } }.filter { it.isNotEmpty() }
        if (validGroups.isEmpty()) return 0L
        val raw = when (policy) {
            WakePolicy.ANY_STATION_READY ->
                validGroups.flatten().filter { it > now }.minOrNull()

            WakePolicy.PER_ACCOUNT_ALL_READY ->
                validGroups.mapNotNull { grp -> grp.maxOrNull()?.takeIf { it > now } }.minOrNull()

            WakePolicy.ALL_ACCOUNTS_READY ->
                validGroups.flatten().maxOrNull()?.takeIf { it > now }
        }
        return raw?.plus(120_000L) ?: 0L
    }


    fun buildAccountId(platform: LoginPlatform, qqNumber: String): String {
        val clean = qqNumber.filter { it.isDigit() }
        return "${platform.name.lowercase()}_$clean"
    }

    /**
     * 将「一键扫描/录制」得到的 QQ 账号合并进现有账号列表：
     * - 已存在的 QQ 号：保留原有 cnUid、enabled、4 台配置与倒计时，仅在原昵称为空或扫描有新昵称时补全；
     * - 新增的 QQ 号：自动按顺序追加到末尾；
     * - 若 selectedQqNumbers 非空，仅导入用户勾选的那些 QQ 号。
     */
    fun mergeScannedAccounts(
        existing: List<AccountProfile>,
        scanned: List<QqAccountEntry>,
        selectedQqNumbers: Set<String> = emptySet(),
    ): List<AccountProfile> {
        val byQq = LinkedHashMap<String, AccountProfile>()
        existing.sortedBy { it.order }.forEach { acc ->
            byQq[acc.qqNumber] = acc
        }
        var nextOrder = (existing.maxOfOrNull { it.order } ?: -1) + 1

        for (entry in scanned) {
            val cleanQq = entry.qqNumber.filter { it.isDigit() }
            if (cleanQq.length < 5) continue
            if (selectedQqNumbers.isNotEmpty() && cleanQq !in selectedQqNumbers) continue

            val old = byQq[cleanQq]
            if (old != null) {
                val mergedNick = old.nickname.ifBlank { entry.nickname.trim() }
                byQq[cleanQq] = old.copy(nickname = mergedNick)
            } else {
                byQq[cleanQq] = AccountProfile(
                    id = buildAccountId(LoginPlatform.QQ, cleanQq),
                    platform = LoginPlatform.QQ,
                    qqNumber = cleanQq,
                    nickname = entry.nickname.trim(),
                    enabled = true,
                    order = nextOrder++,
                )
            }
        }
        return byQq.values.sortedBy { it.order }.mapIndexed { idx, acc -> acc.copy(order = idx) }
    }

    /**
     * 为指定账号绑定稳定 CN UID，带「防重复绑定到不同账号」护栏。
     */
    fun bindCnUid(
        accounts: List<AccountProfile>,
        targetAccountId: String,
        rawCnUid: String,
    ): BindUidResult {
        val cleanUid = rawCnUid.trim()
        if (!AccountSwitchPolicy.isCompleteUid(cleanUid)) {
            return BindUidResult.NotFound("CN UID 格式无效")
        }
        val target = accounts.firstOrNull { it.id == targetAccountId }
            ?: return BindUidResult.NotFound("目标账号不存在")

        val conflict = accounts.firstOrNull { it.id != targetAccountId && it.cnUid == cleanUid }
        if (conflict != null) {
            return BindUidResult.Conflict(conflict)
        }

        val updatedTarget = target.copy(cnUid = cleanUid)
        val updatedList = accounts.map { if (it.id == targetAccountId) updatedTarget else it }
        return BindUidResult.Bound(updatedList, updatedTarget)
    }

    /** 核对登录进游戏后的 CN UID 是否与预期账号一致 */
    fun verifyLoggedInUid(expected: AccountProfile, detectedCnUid: String?): UidVerifyOutcome {
        val clean = detectedCnUid?.trim().orEmpty()
        if (!AccountSwitchPolicy.isCompleteUid(clean)) return UidVerifyOutcome.UNREADABLE
        if (expected.cnUid.isBlank()) return UidVerifyOutcome.FIRST_BIND_NEEDED
        return if (expected.cnUid == clean) UidVerifyOutcome.MATCHED else UidVerifyOutcome.MISMATCH
    }

    /**
     * 计算所有已启用账号中「最早到期的下一次收菜时间」：
     * - 忽略未启用账号与 nextReadyAtMs <= 0 的未知项；
     * - 返回最早时间戳（毫秒），无有效值时返回 0L。
     */
    fun computeEarliestNextReadyMs(accounts: List<AccountProfile>): Long {
        return accounts
            .filter { it.enabled && it.nextReadyAtMs > 0L }
            .minOfOrNull { it.nextReadyAtMs }
            ?: 0L
    }

    /** 日志/UI 脱敏显示 QQ 号（例：100010001 -> 100****01），绝不泄露完整隐私 */
    fun maskQqForLog(qqNumber: String): String {
        val clean = qqNumber.filter { it.isDigit() }
        return when {
            clean.length <= 4 -> "****"
            clean.length <= 6 -> "${clean.take(2)}***${clean.takeLast(1)}"
            else -> "${clean.take(3)}****${clean.takeLast(2)}"
        }
    }

}
