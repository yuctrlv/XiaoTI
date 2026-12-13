package com.xiaoti.auto.rules

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 单应用规则包（.zip）导入/导出工具：
 * 打包单个 AppProfile 的全部流程、规则与引用的模板截图，方便跨设备分享或单独备份。
 */
object SingleAppPack {

    data class ImportResult(val profile: AppProfile, val imageCount: Int)

    fun exportToUri(context: Context, profile: AppProfile, uri: Uri): Result<Int> = runCatching {
        val jsonStr = AppStore.exportJson(listOf(profile))
        val imagePaths = collectTemplatePaths(profile)
        var imageCount = 0
        context.contentResolver.openOutputStream(uri)?.use { out ->
            ZipOutputStream(out).use { zos ->
                val meta = JSONObject()
                    .put("format", "xiaoti_app_pack_v1")
                    .put("appsJson", jsonStr)
                zos.putNextEntry(ZipEntry("app_pack.json"))
                zos.write(meta.toString(2).toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                val writtenNames = HashSet<String>()
                for (path in imagePaths) {
                    val f = File(path).takeIf { it.isAbsolute && it.isFile }
                        ?: TemplateStore.fileNamed(context, path)
                        ?: continue
                    if (!f.exists() || !f.isFile) continue
                    val entryName = "templates/${f.name}"
                    if (!writtenNames.add(entryName)) continue
                    zos.putNextEntry(ZipEntry(entryName))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                    imageCount++
                }
            }
        } ?: error("无法打开导出文件")
        imageCount
    }

    const val DEFAULT_ASSET_PACK = "default_dfm_pack.zip"

    fun importFromAssets(context: Context, assetName: String = DEFAULT_ASSET_PACK): Result<ImportResult> = runCatching {
        context.assets.open(assetName).use { input ->
            importFromStream(context, input)
        }
    }

    fun importFromUri(context: Context, uri: Uri): Result<ImportResult> = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            importFromStream(context, input)
        } ?: error("无法读取规则包文件")
    }

    private fun importFromStream(context: Context, input: java.io.InputStream): ImportResult {
        val templateDir = File(context.filesDir, "templates").apply { mkdirs() }
        var packJson: JSONObject? = null
        val extracted = HashMap<String, String>() // filename -> new local path

        ZipInputStream(input).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory) {
                    if (name == "app_pack.json") {
                        packJson = JSONObject(zis.readBytes().toString(Charsets.UTF_8))
                    } else if (name.startsWith("templates/") && !name.contains("..")) {
                        val fileName = File(name).name
                        if (fileName.isNotBlank()) {
                            val target = File(templateDir, fileName)
                            target.outputStream().use { out -> zis.copyTo(out) }
                            extracted[fileName] = target.absolutePath
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val root = packJson ?: error("无效的规则包：缺少 app_pack.json")
        var appsJson = root.optString("appsJson", "")
        if (appsJson.isBlank()) error("无效的规则包：缺少 appsJson 数据")
        for ((fileName, newPath) in extracted) {
            // Replace any old absolute path ending with /fileName or \fileName in JSON
            val escaped = Regex.escape(fileName)
            appsJson = appsJson.replace(Regex("""[^"]*[/\\]$escaped"""), JSONObject.quote(newPath).trim('"'))
        }
        val imported = AppStore.importJson(appsJson).firstOrNull() ?: error("规则包中没有有效的应用数据")
        return ImportResult(imported, extracted.size)
    }

    private fun collectTemplatePaths(profile: AppProfile): Set<String> {
        val set = LinkedHashSet<String>()
        val json = AppStore.exportJson(listOf(profile))
        for (m in Regex(""""([^"]+\.(?:png|jpg|jpeg|webp))"""").findAll(json)) {
            val p = m.groupValues[1]
            if (p.isNotBlank()) set.add(p)
        }
        return set
    }
}
