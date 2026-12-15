package com.xiaoti.auto.profit

import android.content.Context
import android.util.Log
import com.xiaoti.auto.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToLong

/**
 * 特勤处制造利润推荐仓库（接入 moligod.com/crafting 实时快照 + 本地缓存 + 离线默认清单兜底）。
 *
 * 严格实现 [AppSettings.CraftRecommendationSource]，直接与首页 4 制造台及 AutomationRunner 联动。
 */
object ProfitRepository : AppSettings.CraftRecommendationSource {

    private const val TAG = "XiaoTi-Profit"
    private const val SNAPSHOT_URL = "https://moligod.com/api/market/special-ops-snapshot"
    private const val SNAPSHOT_AAD = "special-ops-snapshot-v1"
    private const val SNAPSHOT_VERSION: Byte = 1
    private const val GCM_NONCE_LEN = 12
    private const val GCM_TAG_LEN = 16
    private const val CACHE_FILE = "moligod_profit_cache.json"

    private val DEFAULT_EXCLUDES = setOf("金.300blk", "紫.300blk", "蓝.300blk", ".300 blk")

    enum class DataSource(val label: String) {
        LIVE("实时物价"),
        CACHE("本地缓存"),
        FALLBACK("离线兜底"),
    }

    data class CraftItemProfit(
        val stationId: String,
        val name: String,
        val requiredLevel: Int,
        val estimatedProfit: Long,
        val profitPerHour: Long,
        val periodText: String,
        val durationsByLevel: Map<Int, Int> = emptyMap(),
        val subcategory: String = "",
    ) {
        /** 按指定制造台等级动态折算耗时与每小时利润 */
        fun forLevel(level: Int): CraftItemProfit? {
            if (requiredLevel > level) return null
            val durSec = durationsByLevel[level]
                ?: durationsByLevel.entries.filter { it.key in requiredLevel..level }.maxByOrNull { it.key }?.value
                ?: return this
            if (durSec <= 0) return this
            val hours = durSec / 3600.0
            val pph = if (hours > 0) (estimatedProfit / hours).roundToLong() else profitPerHour
            return copy(profitPerHour = pph, periodText = formatDuration(durSec))
        }
    }

    data class SnapshotState(
        val itemsByStation: Map<String, List<CraftItemProfit>> = defaultFallbackMap(),
        val source: DataSource = DataSource.FALLBACK,
        val updatedAtMs: Long = 0L,
        val refreshing: Boolean = false,
        val error: String = "",
    ) {
        fun formattedTime(): String {
            if (updatedAtMs <= 0L) return "内置默认"
            return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(updatedAtMs))
        }

        /** 按台子 ID、制造台等级和拉黑列表过滤并按每小时利润降序返回推荐清单 */
        fun rankedForStation(
            stationId: String,
            level: Int = 3,
            excludedNames: Collection<String> = emptyList(),
        ): List<CraftItemProfit> {
            val excl = (DEFAULT_EXCLUDES + excludedNames.map { cleanName(it).lowercase() }).toSet()
            return itemsByStation[stationId].orEmpty()
                .mapNotNull { it.forLevel(level.coerceIn(1, 3)) }
                .filter { cleanName(it.name).lowercase() !in excl }
                .sortedByDescending { it.profitPerHour }
        }
    }

    private val _state = MutableStateFlow(SnapshotState())
    val state: StateFlow<SnapshotState> = _state.asStateFlow()

    @Volatile
    private var initialized = false

    /** 初始化：优先加载上次联网保存的本地缓存，无缓存时使用内置离线兜底 */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val cached = loadCache(context)
        if (cached != null) {
            _state.value = cached
        }
    }

    override suspend fun recommendItems(stationId: String): List<String> =
        _state.value.rankedForStation(stationId).map { it.name }

    /**
     * 联机刷新 moligod.com 特勤处实时制造快照，失败时自动保留本地缓存或内置兜底。
     * 返回刷新后的 [SnapshotState]。
     */
    suspend fun refresh(context: Context): SnapshotState = withContext(Dispatchers.IO) {
        init(context)
        _state.value = _state.value.copy(refreshing = true, error = "")
        runCatching {
            val rawJson = fetchAndDecodeSnapshot()
            val grouped = parseRecipesToMap(rawJson)
            if (grouped.values.all { it.isEmpty() }) {
                error("接口返回的制造清单为空")
            }
            val now = System.currentTimeMillis()
            saveCache(context, grouped, now)
            val liveState = SnapshotState(
                itemsByStation = grouped,
                source = DataSource.LIVE,
                updatedAtMs = now,
                refreshing = false,
                error = "",
            )
            _state.value = liveState
            syncRecommendedNamesToSettings(context, liveState)
            liveState
        }.getOrElse { e ->
            Log.w(TAG, "拉取 moligod.com 实时利润失败，回退本地兜底", e)
            val fallback = _state.value.copy(
                refreshing = false,
                error = "实时刷新失败（${e.message?.take(40) ?: "网络不可用"}），已使用${_state.value.source.label}",
            )
            _state.value = fallback
            syncRecommendedNamesToSettings(context, fallback)
            fallback
        }
    }

    /** 把当前各制造台的 Top 推荐名同步写入 AppSettings，供后台定时收菜离线读取 */
    fun syncRecommendedNamesToSettings(context: Context, snapshot: SnapshotState = _state.value) {
        val cfg = AppSettings.load(context)
        val updatedStations = cfg.dfmStations.map { st ->
            val topNames = snapshot.rankedForStation(st.id, st.level, st.excludedItems)
                .take(8)
                .map { it.name }
            st.copy(recommendedItems = topNames)
        }
        if (updatedStations != cfg.dfmStations) {
            AppSettings.save(context, cfg.copy(dfmStations = updatedStations))
        }
    }

    private fun fetchAndDecodeSnapshot(): JSONObject {
        val conn = (URL(SNAPSHOT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
            setRequestProperty("Accept", "application/octet-stream, */*")
            setRequestProperty("Referer", "https://moligod.com/crafting")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code")
            val wireKey = conn.getHeaderField("x-special-ops-key").orEmpty().trim()
            if (wireKey.isBlank()) error("缺少 x-special-ops-key 响应头")
            val raw = conn.inputStream.use { it.readBytes() }
            return decodeSnapshotPayload(raw, wireKey)
        } finally {
            conn.disconnect()
        }
    }

    /** 与 fetch_crafting_profits.py 完全一致的 AES-256-GCM + Gzip 解包逻辑 */
    internal fun decodeSnapshotPayload(raw: ByteArray, wireKey: String): JSONObject {
        if (raw.size <= 1 + GCM_NONCE_LEN + GCM_TAG_LEN || raw[0] != SNAPSHOT_VERSION) {
            error("快照格式版本不支持 (${raw.firstOrNull()})")
        }
        val iv = raw.copyOfRange(1, 1 + GCM_NONCE_LEN)
        val ctAndTag = raw.copyOfRange(1 + GCM_NONCE_LEN, raw.size)
        val aesKey = MessageDigest.getInstance("SHA-256").digest(wireKey.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_LEN * 8, iv))
        cipher.updateAAD(SNAPSHOT_AAD.toByteArray(Charsets.UTF_8))
        val compressed = cipher.doFinal(ctAndTag)
        val jsonText = GZIPInputStream(ByteArrayInputStream(compressed)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return JSONObject(jsonText)
    }

    private fun parseRecipesToMap(root: JSONObject): Map<String, List<CraftItemProfit>> {
        val buckets = linkedMapOf(
            "tech" to mutableListOf<CraftItemProfit>(),
            "workbench" to mutableListOf<CraftItemProfit>(),
            "pharmacy" to mutableListOf<CraftItemProfit>(),
            "armor" to mutableListOf<CraftItemProfit>(),
        )
        val arr = root.optJSONArray("recipes") ?: return buckets
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val place = mapPlaceToStationId(o.optString("place", "")) ?: continue
            val rawName = o.optString("output_display_name", "").ifBlank { o.optString("name", "") }
            val name = cleanName(rawName)
            if (name.isBlank()) continue
            val reqLv = o.optInt("required_level", 1).coerceIn(1, 3)
            val estProfit = o.optDouble("estimated_profit", Double.NaN)
            if (estProfit.isNaN() || estProfit.isInfinite()) continue
            val durMap = mutableMapOf<Int, Int>()
            o.optJSONObject("durations_by_level")?.let { dl ->
                val keys = dl.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val lv = k.toIntOrNull() ?: continue
                    val sec = dl.optJSONObject(k)?.optInt("duration_seconds", 0) ?: 0
                    if (sec > 0) durMap[lv] = sec
                }
            }
            val periodHours = o.optDouble("period_hours", 0.0)
            val bestSec = durMap[3] ?: durMap.values.minOrNull() ?: (periodHours * 3600.0).toInt()
            val effHours = if (bestSec > 0) bestSec / 3600.0 else periodHours
            val pph = if (effHours > 0.0) (estProfit / effHours).roundToLong() else 0L
            val subcat = o.optString("output_subcategory", "").trim()
            buckets[place]?.add(
                CraftItemProfit(
                    stationId = place,
                    name = name,
                    requiredLevel = reqLv,
                    estimatedProfit = estProfit.roundToLong(),
                    profitPerHour = pph,
                    periodText = formatDuration(bestSec),
                    durationsByLevel = durMap,
                    subcategory = subcat,
                ),
            )
        }
        return buckets.mapValues { (_, list) -> list.sortedByDescending { it.profitPerHour } }
    }

    private fun mapPlaceToStationId(place: String): String? = when (place.trim().lowercase()) {
        "tech", "技术中心" -> "tech"
        "workbench", "work", "工作台" -> "workbench"
        "pharmacy", "medical", "制药台" -> "pharmacy"
        "armory", "armor", "防具台" -> "armor"
        else -> null
    }

    /** 清洗 moligod 名称中的零宽字符、（全新）后缀，并将网站旧名直接更正为手游内真实名称 */
    fun cleanName(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\u200b-\\u200f\\u202a-\\u202e\\u2060\\ufeff]"), "")
            .replace('\u00a0', ' ')
            .replace('\u3000', ' ')
            .replace(Regex("\\s+"), " ")
            .replace(Regex("[（(]全新[）)]\\s*$"), "")
            .trim()
        return when (cleaned) {
            "灵眼3/7测距狙击瞄准镜" -> "灵眼3/7弹道计算狙击镜"
            "SCARH战斗步枪" -> "SCAR-H战斗步枪"
            else -> cleaned
        }
    }

    private fun formatDuration(seconds: Int): String {
        if (seconds <= 0) return "--"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        return when {
            h > 0 && m > 0 -> "${h}h${m}m"
            h > 0 -> "${h}h"
            m > 0 -> "${m}m"
            else -> "${seconds}s"
        }
    }

    private fun saveCache(context: Context, map: Map<String, List<CraftItemProfit>>, updatedAtMs: Long) {
        runCatching {
            val root = JSONObject().put("updatedAtMs", updatedAtMs)
            val stationsObj = JSONObject()
            map.forEach { (stId, items) ->
                val arr = JSONArray()
                items.forEach { it ->
                    val dlObj = JSONObject()
                    it.durationsByLevel.forEach { (lv, sec) -> dlObj.put(lv.toString(), sec) }
                    arr.put(
                        JSONObject()
                            .put("name", it.name)
                            .put("requiredLevel", it.requiredLevel)
                            .put("estimatedProfit", it.estimatedProfit)
                            .put("profitPerHour", it.profitPerHour)
                            .put("periodText", it.periodText)
                            .put("subcategory", it.subcategory)
                            .put("durationsByLevel", dlObj),
                    )
                }
                stationsObj.put(stId, arr)
            }
            root.put("stations", stationsObj)
            File(context.filesDir, CACHE_FILE).writeText(root.toString(), Charsets.UTF_8)
        }
    }

    private fun loadCache(context: Context): SnapshotState? {
        val f = File(context.filesDir, CACHE_FILE)
        if (!f.isFile) return null
        return runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val updatedAt = root.optLong("updatedAtMs", 0L)
            val stationsObj = root.optJSONObject("stations") ?: return null
            val map = linkedMapOf<String, List<CraftItemProfit>>()
            for (stId in listOf("tech", "workbench", "pharmacy", "armor")) {
                val arr = stationsObj.optJSONArray(stId) ?: continue
                val list = mutableListOf<CraftItemProfit>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val durMap = mutableMapOf<Int, Int>()
                    o.optJSONObject("durationsByLevel")?.let { dl ->
                        val ks = dl.keys()
                        while (ks.hasNext()) {
                            val k = ks.next()
                            val lv = k.toIntOrNull() ?: continue
                            val sec = dl.optInt(k, 0)
                            if (sec > 0) durMap[lv] = sec
                        }
                    }
                    list.add(
                        CraftItemProfit(
                            stationId = stId,
                            name = cleanName(o.optString("name", "")),
                            requiredLevel = o.optInt("requiredLevel", 1),
                            estimatedProfit = o.optLong("estimatedProfit", 0L),
                            profitPerHour = o.optLong("profitPerHour", 0L),
                            periodText = o.optString("periodText", "--"),
                            durationsByLevel = durMap,
                            subcategory = o.optString("subcategory", "").trim(),
                        ),
                    )
                }
                map[stId] = list
            }
            if (map.values.all { it.isEmpty() }) null
            else SnapshotState(itemsByStation = map, source = DataSource.CACHE, updatedAtMs = updatedAt)
        }.getOrNull()
    }

    /**
     * 解析目标道具在游戏内制造台「全部类型」下拉框中对应的分类标签词。
     * 优先使用 moligod 接口返回的 output_subcategory，离线兜底时结合名称关键词推断。
     */
    fun resolveDropdownCategoryLabel(stationId: String, itemName: String): String? {
        val clean = cleanName(itemName)
        if (clean.isBlank()) return null
        val subcat = _state.value.itemsByStation[stationId]
            ?.firstOrNull { it.name.equals(clean, ignoreCase = true) }
            ?.subcategory
            .orEmpty()
        return when (stationId) {
            "tech" -> when (subcat) {
                "gunRifle" -> "突击步枪"
                "gunSMG" -> "冲锋枪"
                "gunSniper" -> "狙击枪"
                "gunShotgun" -> "霰弹枪"
                "gunMP" -> "精确射手步枪"
                "gunLMG" -> "机枪"
                "special" -> "特殊武器"
                "accScope" -> "瞄具"
                "accMuzzle" -> "枪口"
                "accStock" -> "枪托"
                "accForeGrip" -> "前握把"
                "accBackGrip" -> "后握把"
                "accFunctional" -> "战术配件"
                else -> when {
                    clean.contains("瞄准镜") || clean.contains("狙击镜") || clean.contains("红点") || clean.contains("全息") -> "瞄具"
                    clean.contains("消音") || clean.contains("消焰") || clean.contains("补偿器") || clean.contains("抑制器") || clean.contains("制退器") -> "枪口"
                    clean.contains("前握把") -> "前握把"
                    clean.contains("后握把") -> "后握把"
                    clean.contains("枪托") -> "枪托"
                    clean.contains("导气") || clean.contains("手电") || clean.contains("镭指") || clean.contains("激光") || clean.contains("遮光罩") -> "战术配件"
                    else -> null
                }
            }
            "armor" -> when (subcat) {
                "helmet" -> "头盔"
                "armor" -> "护甲"
                "chest" -> "胸挂"
                "bag" -> "背包"
                else -> when {
                    clean.contains("头盔") -> "头盔"
                    clean.contains("防弹衣") || clean.contains("装甲") || clean.contains("防弹背心") -> "护甲"
                    clean.contains("胸挂") || clean.contains("战术背心") -> "胸挂"
                    clean.contains("背包") || clean.contains("登山包") -> "背包"
                    else -> null
                }
            }
            "pharmacy" -> if (clean.contains("维修")) "维修插板" else "药品"
            "workbench" -> when (subcat) {
                "ammo5.56x45" -> "5.56x45mm"
                "ammo7.62x39" -> "7.62x39mm"
                "ammo5.45x39" -> "5.45x39mm"
                "ammo5.8x42" -> "5.8x42mm"
                "ammo7.62x51" -> "7.62x51mm"
                "ammo7.62x54" -> "7.62x54R"
                "ammo6.8x51" -> "6.8x51mm"
                "ammo9x19" -> "9x19mm"
                "ammo9x39" -> "9x39mm"
                "ammo12.7x55" -> "12.7x55mm"
                "ammo4.6x30" -> "4.6x30mm"
                "ammo5.7x28" -> "5.7x28mm"
                "ammo12" -> "12 Gauge"
                "ammo.338" -> ".338"
                "ammo.357" -> ".357"
                "ammo.45" -> ".45"
                "ammo.45-70" -> "45-70"
                "ammo.50" -> ".50 AE"
                "ammo.50BMG" -> ".50 BMG"
                ".300" -> ".300"
                "ammoArrow" -> "箭矢"
                else -> null
            }
            else -> null
        }
    }

    /** 内置离线兜底推荐表：确保断网/首次无缓存时首页 4 个制造台依然有常见高收益道具可选 */
    fun defaultFallbackMap(): Map<String, List<CraftItemProfit>> = linkedMapOf(
        "tech" to listOf(
            CraftItemProfit("tech", "实用光学瞄准镜", 2, 18000, 3000, "6h"),
            CraftItemProfit("tech", "轻型消音器", 2, 15000, 2500, "6h"),
            CraftItemProfit("tech", "战术激光指示器", 1, 10000, 2000, "5h"),
        ),
        "workbench" to listOf(
            CraftItemProfit("workbench", "7.62x51mm M62", 3, 45000, 5600, "8h"),
            CraftItemProfit("workbench", "5.56x45mm M855A1", 2, 32000, 4000, "8h"),
            CraftItemProfit("workbench", "9x19mm RIP", 1, 18000, 3000, "6h"),
        ),
        "pharmacy" to listOf(
            CraftItemProfit("pharmacy", "战地医疗箱", 3, 36000, 4500, "8h"),
            CraftItemProfit("pharmacy", "野战急救包", 2, 22000, 3600, "6h"),
            CraftItemProfit("pharmacy", "止血带", 1, 9000, 2200, "4h"),
        ),
        "armor" to listOf(
            CraftItemProfit("armor", "FS复合防弹衣", 3, 52000, 5200, "10h"),
            CraftItemProfit("armor", "GT1战术头盔", 2, 28000, 3500, "8h"),
            CraftItemProfit("armor", "防弹插板", 1, 14000, 2800, "5h"),
        ),
    )
}
