package com.xiaoti.auto.settings

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 基于 GitHub Releases 官方 API 的轻量应用内检查更新器（零自有服务器、纯本地校验）。
 */
object UpdateChecker {

    private const val LATEST_RELEASE_API = "https://api.github.com/repos/yuctrlv/XiaoTI/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/yuctrlv/XiaoTI/releases"

    data class UpdateInfo(
        val latestVersion: String,
        val currentVersion: String,
        val title: String,
        val notes: String,
        val downloadUrl: String,
        val pageUrl: String,
    )

    sealed class CheckResult {
        data class HasUpdate(val info: UpdateInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    private val _availableUpdate = MutableStateFlow<UpdateInfo?>(null)
    val availableUpdate: StateFlow<UpdateInfo?> = _availableUpdate.asStateFlow()

    @Volatile
    private var checkedOnLaunch = false

    fun dismissPrompt() {
        _availableUpdate.value = null
    }

    /** 应用启动后静默检查一次（仅发现新版时弹窗，网络不通静默忽略不打扰） */
    suspend fun checkSilentlyOnce(context: Context) {
        if (checkedOnLaunch) return
        checkedOnLaunch = true
        val res = checkNow(context)
        if (res is CheckResult.HasUpdate) {
            _availableUpdate.value = res.info
        }
    }

    /** 手动触发检查更新（用于「设置 → 关于小替 → 检查更新」） */
    suspend fun checkNow(context: Context): CheckResult = withContext(Dispatchers.IO) {
        val current = readCurrentVersion(context)
        runCatching {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "XiaoTi-Auto/$current")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    return@withContext CheckResult.Failed("GitHub 接口返回 HTTP $code")
                }
                val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(raw)
                val tag = json.optString("tag_name", "").trim()
                if (tag.isBlank()) {
                    return@withContext CheckResult.UpToDate(current)
                }
                val pageUrl = json.optString("html_url", RELEASES_PAGE_URL).ifBlank { RELEASES_PAGE_URL }
                var apkUrl = pageUrl
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        val url = a.optString("browser_download_url", "")
                        if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                            apkUrl = url
                            break
                        }
                    }
                }
                if (isNewerVersion(tag, current)) {
                    val rawBody = json.optString("body", "").trim()
                    val cleanNotes = cleanMarkdownForDialog(rawBody).ifBlank { "包含体验优化与问题修复，建议更新。" }
                    val info = UpdateInfo(
                        latestVersion = if (tag.startsWith("v", ignoreCase = true)) tag else "v$tag",
                        currentVersion = if (current.startsWith("v", ignoreCase = true)) current else "v$current",
                        title = json.optString("name", tag).ifBlank { tag },
                        notes = cleanNotes,
                        downloadUrl = apkUrl,
                        pageUrl = pageUrl,
                    )
                    _availableUpdate.value = info
                    CheckResult.HasUpdate(info)
                } else {
                    CheckResult.UpToDate(if (current.startsWith("v", ignoreCase = true)) current else "v$current")
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { e ->
            CheckResult.Failed(e.message ?: "网络连接超时")
        }
    }

    private fun readCurrentVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty().ifBlank { "1.0.0" }
    }.getOrDefault("1.0.0")

    /** 语义化版本对比（如 "v1.1.0" > "1.0.0" 返回 true） */
    internal fun isNewerVersion(remote: String, current: String): Boolean {
        fun parse(v: String): List<Int> = v.trim()
            .removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val r = parse(remote)
        val c = parse(current)
        val n = maxOf(r.size, c.size)
        for (i in 0 until n) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    /** 将 GitHub Release 的 Markdown 正文清洗为适合弹窗阅读的清爽文本 */
    private fun cleanMarkdownForDialog(md: String): String {
        if (md.isBlank()) return ""
        return md.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#") -> trimmed.trimStart('#').trim()
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> "• " + trimmed.drop(2).trim()
                else -> trimmed
            }.replace("**", "").replace("`", "")
        }.replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
