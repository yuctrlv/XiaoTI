package com.xiaoti.auto.account

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.xiaoti.auto.account.AccountSwitchPolicy.QqAccountEntry
import com.xiaoti.auto.settings.AppSettings
import com.xiaoti.auto.settings.AppSettings.DfmStationConfig
import com.xiaoti.auto.settings.PrefsCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 多号档案本地持久化仓库（独立存于 `xiaoti_accounts`，与单号默认配置完全解耦）。
 *
 * 特点：
 * 1. 通过 [state] 实时向 Compose UI 推送最新账号列表与激活态；
 * 2. 每个账号拥有独立的 4 台配置与倒计时（[loadAccountStations] / [saveAccountStations]），互不串味；
 * 3. 单号用户默认 `enabled = false`，零侵入现有单号逻辑。
 */
object AccountStore {

    private const val PREFS = "xiaoti_accounts"
    private const val KEY_ENABLED = "multi_account_enabled"
    private const val KEY_ACTIVE_ID = "active_account_id"
    private const val KEY_ACCOUNTS_JSON = "accounts_json"

    private val _state = MutableStateFlow(MultiAccountConfig())
    val state: StateFlow<MultiAccountConfig> = _state.asStateFlow()

    @Volatile
    private var initialized = false

    private fun prefs(context: Context): SharedPreferences =
        PrefsCompat.open(context, PREFS, "accounts")

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            _state.value = loadFromDisk(context)
            initialized = true
        }
    }

    @Synchronized
    fun reload(context: Context): MultiAccountConfig {
        val cfg = loadFromDisk(context)
        _state.value = cfg
        initialized = true
        return cfg
    }

    fun setMultiAccountEnabled(context: Context, enabled: Boolean) {
        update(context) { it.copy(enabled = enabled) }
    }

    fun returnAccountId(context: Context): String = prefs(context).getString("return_account", "").orEmpty()

    fun setReturnAccount(context: Context, id: String) {
        prefs(context).edit().putString("return_account", id).apply()
    }

    /** 持久化首页当前选中的预览/执行账号，供后台定时服务与前台保持 100% 一致 */
    fun selectedHomeAccountId(context: Context): String =
        prefs(context).getString("selected_home_account", "").orEmpty()

    fun setSelectedHomeAccountId(context: Context, id: String) {
        prefs(context).edit().putString("selected_home_account", id).apply()
    }

    /** 定时上线唤醒策略（默认：单号启用台全造好再上线） */
    fun wakePolicy(context: Context): WakePolicy {
        val raw = prefs(context).getString("wake_policy", WakePolicy.PER_ACCOUNT_ALL_READY.name)
        return runCatching { WakePolicy.valueOf(raw ?: "") }.getOrDefault(WakePolicy.PER_ACCOUNT_ALL_READY)
    }

    fun setWakePolicy(context: Context, policy: WakePolicy) {
        prefs(context).edit().putString("wake_policy", policy.name).apply()
    }

    fun setActiveAccount(context: Context, accountId: String) {
        update(context) { cfg ->
            if (accountId.isBlank() || cfg.findById(accountId) != null) {
                cfg.copy(activeAccountId = accountId)
            } else {
                cfg
            }
        }
    }

    /** 将扫描录制到的 QQ 账号批量导入/合并入库 */
    fun upsertFromScan(
        context: Context,
        scanned: List<QqAccountEntry>,
        selectedQqNumbers: Set<String> = emptySet(),
    ): List<AccountProfile> {
        var merged = emptyList<AccountProfile>()
        update(context) { cfg ->
            merged = AccountProfilePolicy.mergeScannedAccounts(
                existing = cfg.accounts,
                scanned = scanned,
                selectedQqNumbers = selectedQqNumbers,
            )
            val active = cfg.activeAccountId.takeIf { id -> merged.any { it.id == id } }
                ?: merged.firstOrNull()?.id.orEmpty()
            cfg.copy(accounts = merged, activeAccountId = active)
        }
        return merged
    }

    /** 手动添加或更新单个 QQ 账号 */
    fun addOrUpdateManualAccount(
        context: Context,
        qqNumber: String,
        nickname: String = "",
    ): AccountProfile? {
        val cleanQq = qqNumber.filter { it.isDigit() }
        if (cleanQq.length < 5) return null
        val entry = QqAccountEntry(
            qqNumber = cleanQq,
            nickname = nickname.trim(),
            tapPoint = AccountSwitchPolicy.NormPoint(0.5f, 0.5f),
            qqBox = AccountSwitchPolicy.OcrBox(cleanQq, 0f, 0f, 0f, 0f),
        )
        val merged = upsertFromScan(context, listOf(entry))
        return merged.firstOrNull { it.qqNumber == cleanQq }
    }

    fun updateNickname(context: Context, accountId: String, nickname: String) {
        update(context) { cfg ->
            cfg.copy(
                accounts = cfg.accounts.map { acc ->
                    if (acc.id == accountId) acc.copy(nickname = nickname.trim()) else acc
                },
            )
        }
    }

    fun setAccountEnabled(context: Context, accountId: String, enabled: Boolean) {
        update(context) { cfg ->
            cfg.copy(
                accounts = cfg.accounts.map { acc ->
                    if (acc.id == accountId) acc.copy(enabled = enabled) else acc
                },
            )
        }
    }

    fun removeAccount(context: Context, accountId: String) {
        if (returnAccountId(context) == accountId) setReturnAccount(context, "")
        update(context) { cfg ->
            val kept = cfg.accounts
                .filterNot { it.id == accountId }
                .sortedBy { it.order }
                .mapIndexed { idx, acc -> acc.copy(order = idx) }
            val nextActive = if (cfg.activeAccountId == accountId) {
                kept.firstOrNull()?.id.orEmpty()
            } else {
                cfg.activeAccountId
            }
            cfg.copy(accounts = kept, activeAccountId = nextActive)
        }
    }

    /** 绑定稳定 CN UID（内置冲突拦截，绝不把两个 QQ 号绑到同一个游戏 UID） */
    fun bindCnUid(context: Context, accountId: String, cnUid: String): BindUidResult {
        init(context)
        val current = _state.value
        val res = AccountProfilePolicy.bindCnUid(current.accounts, accountId, cnUid)
        if (res is BindUidResult.Bound) {
            val nextCfg = current.copy(accounts = res.updatedAccounts)
            persist(context, nextCfg)
            _state.value = nextCfg
        }
        return res
    }

    /** 读取指定账号独立的 4 台配置（首次沿用单号配置，不继承计时） */
    fun loadAccountStations(context: Context, accountId: String): List<DfmStationConfig> {
        init(context)
        val raw = _state.value.findById(accountId)?.stationsJson.orEmpty()
        val stations = if (raw.isBlank()) {
            AppSettings.load(context).dfmStations.map { it.copy(finishAtMs = 0L) }
        } else AppSettings.parseStations(raw)
        val profits = com.xiaoti.auto.profit.ProfitRepository.state.value
        return stations.map { station ->
            if (!station.autoProfit) return@map station
            val names = profits.rankedForStation(station.id, station.level, station.excludedItems)
                .take(8).map { it.name }
            if (names.isEmpty()) station else station.copy(recommendedItems = names)
        }
    }

    /** 保存指定账号独立的 4 台配置，并自动刷新该账号最早到期倒计时 [AccountProfile.nextReadyAtMs] */
    fun saveAccountStations(context: Context, accountId: String, stations: List<DfmStationConfig>) {
        val encoded = AppSettings.encodeStations(stations)
        val earliest = stations
            .filter { it.enabled && it.finishAtMs > 0L }
            .minOfOrNull { it.finishAtMs }
            ?: 0L
        update(context) { cfg ->
            cfg.copy(
                accounts = cfg.accounts.map { acc ->
                    if (acc.id == accountId) {
                        acc.copy(stationsJson = encoded, nextReadyAtMs = earliest)
                    } else {
                        acc
                    }
                },
            )
        }
    }

    fun markAccountRunCompleted(context: Context, accountId: String, completedAtMs: Long = System.currentTimeMillis()) {
        update(context) { cfg ->
            cfg.copy(
                accounts = cfg.accounts.map { acc ->
                    if (acc.id == accountId) acc.copy(lastRunAtMs = completedAtMs) else acc
                },
            )
        }
    }

    @Synchronized
    private fun update(context: Context, transform: (MultiAccountConfig) -> MultiAccountConfig) {
        init(context)
        val next = transform(_state.value)
        persist(context, next)
        _state.value = next
    }

    private fun loadFromDisk(context: Context): MultiAccountConfig {
        val p = prefs(context)
        val enabled = p.getBoolean(KEY_ENABLED, false)
        val activeId = p.getString(KEY_ACTIVE_ID, "").orEmpty()
        val rawJson = p.getString(KEY_ACCOUNTS_JSON, "").orEmpty()
        val accounts = decodeAccounts(rawJson)
        return MultiAccountConfig(
            enabled = enabled,
            activeAccountId = activeId.takeIf { id -> accounts.any { it.id == id } }
                ?: accounts.firstOrNull()?.id.orEmpty(),
            accounts = accounts,
        )
    }

    private fun persist(context: Context, cfg: MultiAccountConfig) {
        prefs(context).edit {
            putBoolean(KEY_ENABLED, cfg.enabled)
                .putString(KEY_ACTIVE_ID, cfg.activeAccountId)
                .putString(KEY_ACCOUNTS_JSON, encodeAccounts(cfg.accounts))
        }
    }

    private fun decodeAccounts(raw: String): List<AccountProfile> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id", "").trim()
                val qq = o.optString("qqNumber", "").filter { it.isDigit() }
                if (id.isBlank() || qq.length < 5) return@mapNotNull null
                val platform = runCatching {
                    LoginPlatform.valueOf(o.optString("platform", LoginPlatform.QQ.name))
                }.getOrDefault(LoginPlatform.QQ)
                AccountProfile(
                    id = id,
                    platform = platform,
                    qqNumber = qq,
                    nickname = o.optString("nickname", "").trim(),
                    cnUid = o.optString("cnUid", "").trim(),
                    enabled = o.optBoolean("enabled", true),
                    order = o.optInt("order", i),
                    stationsJson = o.optString("stationsJson", ""),
                    lastRunAtMs = o.optLong("lastRunAtMs", 0L).coerceAtLeast(0L),
                    nextReadyAtMs = o.optLong("nextReadyAtMs", 0L).coerceAtLeast(0L),
                )
            }.sortedBy { it.order }
        }.getOrDefault(emptyList())
    }

    private fun encodeAccounts(list: List<AccountProfile>): String {
        val arr = JSONArray()
        list.sortedBy { it.order }.forEachIndexed { idx, acc ->
            arr.put(
                JSONObject()
                    .put("id", acc.id)
                    .put("platform", acc.platform.name)
                    .put("qqNumber", acc.qqNumber)
                    .put("nickname", acc.nickname)
                    .put("cnUid", acc.cnUid)
                    .put("enabled", acc.enabled)
                    .put("order", idx)
                    .put("stationsJson", acc.stationsJson)
                    .put("lastRunAtMs", acc.lastRunAtMs)
                    .put("nextReadyAtMs", acc.nextReadyAtMs),
            )
        }
        return arr.toString()
    }
}
