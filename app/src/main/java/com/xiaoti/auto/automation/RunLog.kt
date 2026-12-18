package com.xiaoti.auto.automation

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 运行日志。排查问题的唯一依靠。
 *
 * 两条通道：
 *   内存 —— 给界面看，最多 400 条，滚出界面的自动丢
 *   文件 —— 给事后看，超过 512KB 就滚一次（只留上一份），不会把手机塞满
 *
 * 默认关着。关着的时候 record() 直接 return，连字符串都不拼。
 */
object RunLog {

    enum class Kind(val label: String) {
        SYS("系统"),
        FRAME("抓帧"),
        OCR("识别"),
        MATCH("匹配"),
        SCROLL("滚动"),
        ACT("动作"),
        TASK("任务"),
    }

    /** 一条日志。[taskId]/[ruleId] 是给你对照规则看的，没有就空 */
    data class Entry(
        val at: Long,
        val kind: Kind,
        val taskId: String = "",
        val ruleId: String = "",
        val text: String = "",
        /** < 0 表示这条没有分数 */
        val score: Float = -1f,
        val seq: Long = 0,
        /** 未知位置报错现场截图路径（空表示无截图） */
        val imagePath: String = "",
    ) {
        val isIncident: Boolean get() = imagePath.isNotBlank() ||
            listOf("失败", "超时", "🛑", "中断", "未找到", "❌").any { it in text }
    }

    data class Round(val start: Long, val events: List<Entry>)
    private val _rounds = MutableStateFlow<List<Round>>(emptyList())
    val rounds = _rounds.asStateFlow()
    private var active = 0L
    private var location = ""
    private var loaded = false
    private const val KEEP_ROUNDS = 30
    private const val MAX_EVENTS = 500
    private const val MAX_ENTRIES = 400
    private const val MAX_FILE_BYTES = 512L * 1024L
    private const val FILE_NAME = "run.log"

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    // 写日志的线程可能不止一条（识别在 Dispatchers.Default、执行器在 IO），
    // 之前用 listOf(e) + _entries.value 这种「读-改-写」会互相覆盖，丢日志。
    // 一个锁 + 自增序号就够，日志量很小，不用担心性能。
    private val lock = Any()
    private var seqCounter = 0L

    @Volatile
    var enabled: Boolean = false
        private set

    // 写文件不能卡住识别循环，丢到一个后台线程慢慢写
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dfm-runlog").apply { isDaemon = true }
    }
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var appContext: Context? = null

    fun init(context: Context, on: Boolean) {
        appContext = context.applicationContext
        enabled = on
        // 重启后把上一次的日志读回来；内存里空着不代表文件里没有。
        synchronized(lock) {
            if (!loaded) {
                loadFromFile()
                _rounds.value = historyFiles().take(KEEP_ROUNDS).mapNotNull { f ->
                    val start = f.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
                    val events = runCatching { f.readLines().mapNotNull(::parseFileLine) }.getOrNull()
                    if (events.isNullOrEmpty()) null else Round(start, events)
                }
                loaded = true
            }
        }
    }

    private fun historyDir() = appContext?.let { File(it.filesDir, "rounds") }
    private fun historyFiles() = historyDir()?.listFiles { f -> f.extension == "log" }
        ?.sortedByDescending { it.name } ?: emptyList()

    fun beginRound(number: Int) = synchronized(lock) {
        active = maxOf(System.currentTimeMillis(), (_rounds.value.firstOrNull()?.start ?: 0L) + 1)
        location = ""
        record(Kind.TASK, text = "开始第 ${number} 轮")
    }

    fun locate(label: String) = synchronized(lock) { location = label }

    fun finishRound(result: String) = synchronized(lock) {
        if (active != 0L) {
            location = ""
            record(Kind.TASK, text = result)
            active = 0L
        }
    }

    // 在同一把锁内登记内存事件并排队写盘，避免清空后出现旧记录。
    private fun archive(e: Entry) {
        if (active == 0L || e.kind !in setOf(Kind.TASK, Kind.ACT, Kind.SCROLL) && e.imagePath.isBlank()) return
        val start = active
        val rounds = _rounds.value
        val current = rounds.firstOrNull()?.takeIf { it.start == start }
        val events = current?.events.orEmpty()
        val item = if (location.isBlank()) e else e.copy(text = "$location · ${e.text}")
        if (events.lastOrNull()?.text == item.text && item.imagePath.isBlank()) return
        // 保留开头、首次异常和最近的动作。达到上限后分批压缩，避免频繁改写。
        val compact = events.size >= MAX_EVENTS
        val retained = if (compact) {
            val older = events.dropLast(350)
            (older.take(1) + older.filter { it.isIncident }.take(10) + events.takeLast(350)).distinctBy { it.seq }
        } else events
        val updated = Round(start, retained + item)
        _rounds.value = listOf(updated) + rounds.drop(if (current == null) 0 else 1).take(KEEP_ROUNDS - 1)
        io.execute {
            val dir = historyDir() ?: return@execute
            runCatching {
                dir.mkdirs()
                val file = File(dir, "$start.log")
                if (compact) {
                    val temp = File(dir, "$start.tmp")
                    temp.bufferedWriter().use { writer ->
                        updated.events.forEach { writer.appendLine(fileLine(it)) }
                    }
                    if (!temp.renameTo(file)) temp.delete()
                } else file.appendText(fileLine(item) + "\n")
                if (current == null) historyFiles().drop(KEEP_ROUNDS).forEach { it.delete() }
            }
        }
    }

    fun setEnabled(context: Context, on: Boolean) {
        appContext = context.applicationContext
        enabled = on
        record(Kind.SYS, text = if (on) "日志已打开" else "日志已关闭")
    }

    /**
     * 启动时从文件建立内存日志。
     * 内存空着就整体装入；内存里已经有记录（init 被调第二次）就走合并，绝不吞掉新日志。
     */
    private fun loadFromFile() {
        val parsed = readFile() ?: return
        synchronized(lock) {
            if (_entries.value.isNotEmpty()) {
                val known = _entries.value.mapTo(HashSet()) { it.seq }
                val older = parsed.filter { it.seq !in known }
                _entries.value = (_entries.value + older.asReversed()).take(MAX_ENTRIES)
            } else {
                // 文件是旧的在前，界面要新的在前
                _entries.value = parsed.asReversed()
            }
            // 自增序号要从文件里的最大值接着走，否则重启后会从 1 开始，
            // 和读回来的老序号撞上，LazyColumn 又是 key 重复。
            val maxSeq = parsed.maxOfOrNull { it.seq } ?: 0L
            if (maxSeq > seqCounter) seqCounter = maxSeq
        }
    }

    fun record(
        kind: Kind,
        taskId: String = "",
        ruleId: String = "",
        text: String = "",
        score: Float = -1f,
        imagePath: String = "",
    ) {
        if (!enabled) return
        val e: Entry
        synchronized(lock) {
            seqCounter++
            e = Entry(System.currentTimeMillis(), kind, taskId, ruleId, text.replace("\n", " ⏎ "), score, seqCounter, imagePath)
            _entries.value = (listOf(e) + _entries.value).take(MAX_ENTRIES)
            archive(e)
            writeFile(e)
        }
    }

    /**
     * 从文件补日志。
     *
     * 关键：不是「用文件内容覆盖内存」，而是「把文件里内存没有的旧记录接在末尾」。
     * 原来直接 _entries.value = 文件内容，进日志页那一刻把还没落盘的最新几行冲掉，
     * 表现为「刚跑出来的日志一闪就没了」。（io 线程是异步写的，这个窗口真实存在。）
     */
    fun reload() {
        val parsed = readFile() ?: return
        synchronized(lock) {
            val known = _entries.value.mapTo(HashSet()) { it.seq }
            val older = parsed.filter { it.seq !in known }
            if (older.isEmpty()) return
            // 文件里是按时间正序的，内存是倒序（新的在最前），接在后面正好。
            _entries.value = (_entries.value + older.asReversed()).take(MAX_ENTRIES)
        }
    }

    /** 一键清空：内存和文件一起清 */
    fun clear() = synchronized(lock) {
        _entries.value = emptyList()
        _rounds.value = emptyList()
        io.execute {
            historyFiles().forEach { it.delete() }
            file()?.let { File(it.parentFile, "$FILE_NAME.1").delete() }
            runCatching { file()?.delete() }
            runCatching { file()?.createNewFile() }
            runCatching { externalMirrorFile()?.delete() }
            appContext?.let { ErrorSnapshotStore.clear(it) }
        }
        record(Kind.SYS, text = "日志已清空")
    }

    /** 导出成纯文本，塞进剪贴板或者分享 */
    fun exportText(): String = buildString {
        appendLine("DFM 运行日志 · ${formatTime(System.currentTimeMillis())}")
        _rounds.value.forEach { round ->
            appendLine("任务 · ${Date(round.start)}")
            round.events.forEach { appendLine(line(it)) }
        }
        appendLine("实时日志 · 共 ${_entries.value.size} 条")
        appendLine()
        _entries.value.reversed().forEach { appendLine(line(it)) }
    }

    fun line(e: Entry): String = buildString {
        append(formatTime(e.at))
        append(" | ")
        append(e.kind.label)
        if (e.taskId.isNotBlank()) { append(" | "); append(e.taskId) }
        if (e.ruleId.isNotBlank()) { append(" | "); append(e.ruleId) }
        if (e.score >= 0f) { append(" | "); append(String.format(Locale.US, "%.2f", e.score)) }
        if (e.text.isNotBlank()) { append(" | "); append(e.text) }
    }

    fun formatTime(at: Long): String = synchronized(clock) { clock.format(Date(at)) }

    private fun file(): File? = appContext?.let { File(it.filesDir, FILE_NAME) }

    /** 外部应用专属目录镜像（/sdcard/Android/data/com.xiaoti.auto/files/run.log），无需权限且方便 adb 排查 */
    private fun externalMirrorFile(): File? = appContext?.getExternalFilesDir(null)?.let { File(it, FILE_NAME) }

    /**
     * 文件里存的不是给人看的那行，而是带 epoch 的稳定格式：
     *   1|at|seq|KIND|taskId|ruleId|score|text
     * 这样重启后才能解析回来。旧版本的人类可读行没有这个前缀，读的时候直接跳过。
     * 第三段（seq）是后加的，老文件的第三段是 KIND —— 解析时按「能不能转成数字」区分。
     * ⚠️ text 里可能有换行，写入前已经替换成「 ⏎ 」，所以按 "|" 切是安全的。
     */
    private fun fileLine(e: Entry): String =
        "2|${e.at}|${e.seq}|${e.kind.name}|${e.taskId}|${e.ruleId}|${e.score}|${e.imagePath}|${e.text}"

    private fun parseFileLine(line: String): Entry? {
        if (line.startsWith("2|")) {
            val p = line.split("|", limit = 9)
            if (p.size != 9) return null
            return runCatching {
                Entry(
                    at = p[1].toLong(),
                    seq = p[2].toLong(),
                    kind = Kind.valueOf(p[3]),
                    taskId = p[4],
                    ruleId = p[5],
                    score = p[6].toFloat(),
                    imagePath = p[7],
                    text = p[8],
                )
            }.getOrNull()
        }
        if (!line.startsWith("1|")) return null
        val p = line.split("|", limit = 8)
        // 8 段 = 新格式；7 段 = 老格式（没有 seq），两种都认，否则升级后历史日志全丢。
        val isNew = p.size == 8 && p[2].toLongOrNull() != null
        if (!isNew && p.size != 7) return null
        return runCatching {
            if (isNew) {
                Entry(
                    at = p[1].toLong(),
                    kind = Kind.valueOf(p[3]),
                    taskId = p[4],
                    ruleId = p[5],
                    score = p[6].toFloat(),
                    text = p[7],
                    seq = p[2].toLong(),
                )
            } else {
                Entry(
                    at = p[1].toLong(),
                    kind = Kind.valueOf(p[2]),
                    taskId = p[3],
                    ruleId = p[4],
                    score = p[5].toFloat(),
                    text = p[6],
                )
            }
        }.getOrNull()
    }

    /**
     * 读文件里最近的那些行。
     * seq <= 0 的是老格式记录（文件里本来没有这个字段），这里按行号补一个负数：
     * 既保证 LazyColumn 的 key 唯一，又保证它们（越旧越小）永远排在内存里新记录后面。
     */
    private fun readFile(): List<Entry>? {
        val f = file() ?: return null
        if (!f.isFile) return null
        return runCatching {
            f.readLines().takeLast(MAX_ENTRIES).mapNotNull(::parseFileLine).mapIndexed { i, e ->
                if (e.seq > 0) e else e.copy(seq = -(i + 1L))
            }
        }.getOrNull()
    }

    private fun writeFile(e: Entry) {
        io.execute {
            val f = file() ?: return@execute
            runCatching {
                if (f.length() > MAX_FILE_BYTES) {
                    val old = File(f.parentFile, "$FILE_NAME.1")
                    old.delete()
                    f.renameTo(old)
                }
                f.appendText(fileLine(e) + "\n")
            }
            val mirror = externalMirrorFile() ?: return@execute
            runCatching {
                if (mirror.length() > MAX_FILE_BYTES) {
                    mirror.writeText("")
                }
                mirror.appendText(line(e) + "\n")
            }
        }
    }
}
