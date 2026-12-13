package com.xiaoti.auto.rules

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * 模板图匹配的结果。
 *
 * OpenCV 在 [TemplateMatcher] 里算，这里只放结果。
 * nx/ny 是模板中心点在副屏里的相对位置，0~1。
 */
data class TemplateHit(
    val ruleId: String,
    val score: Float,
    val matched: Boolean,
    /** 兼容旧逻辑：第一个（最上面）命中点的中心，0~1 */
    val nx: Float,
    val ny: Float,
    /** 所有命中点（nx, ny，0~1），已按 Y 轴从上到下排序 */
    val points: List<Pair<Float, Float>> = emptyList(),
    // ---- P1 诊断字段：让「没反应」能说清是哪一环、什么尺寸、花了多久 ----
    /** 参与匹配的原帧像素尺寸；0 表示这次没拿到帧 */
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    /** 最高分那处命中的像素矩形（基于原帧）；-1 表示无 */
    val bestLeft: Int = -1,
    val bestTop: Int = -1,
    val bestRight: Int = -1,
    val bestBottom: Int = -1,
    /** 实际试过的缩放档 */
    val scalesTried: List<Float> = emptyList(),
    /** 这次匹配花了多少毫秒 */
    val elapsedMs: Long = 0,
    /** 失败/未命中原因，命中时为空串 */
    val reason: String = "",
)

/**
 * 模板图存哪儿。
 *
 * 不塞进 SharedPreferences / JSON：图片是二进制，而且可能不小。
 * 每条规则一个文件，规则里只记文件名；规则删了记得调 [delete]。
 */
object TemplateStore {

    private const val DIR = "templates"

    fun dir(context: Context): File = File(context.filesDir, DIR)

    fun file(context: Context, ruleId: String): File = File(dir(context), "$ruleId.png")

    /**
     * 按文件名取模板。名字只允许是纯文件名，防止规则 JSON 里写 ../ 跑到私有目录外面。
     * 返回 null 表示名字不合法。
     */
    fun fileNamed(context: Context, fileName: String): File? {
        val name = fileName.trim().substringAfterLast('/').substringAfterLast('\\')
        if (name.isBlank() || name == "." || name == "..") return null
        return File(dir(context), name)
    }

    fun save(context: Context, ruleId: String, bitmap: Bitmap): Boolean =
        saveNamed(context, "$ruleId.png", bitmap)

    fun saveNamed(context: Context, fileName: String, bitmap: Bitmap): Boolean = runCatching {
        val f = fileNamed(context, fileName) ?: return false
        f.parentFile?.mkdirs()
        f.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        true
    }.getOrDefault(false)

    fun load(context: Context, ruleId: String): Bitmap? =
        loadNamed(context, "$ruleId.png")

    fun loadNamed(context: Context, fileName: String): Bitmap? = runCatching {
        val name = fileName.trim().substringAfterLast('/').substringAfterLast('\\')
        if (name.isBlank() || name == "." || name == "..") return@runCatching null
        // 1. 优先外部热更模板目录（电脑标注台 adb push 直接生效，免重装）
        val ext = context.getExternalFilesDir(null)?.let { File(it, "templates/$name") }
        if (ext != null && ext.isFile) {
            return@runCatching BitmapFactory.decodeFile(ext.absolutePath)
        }
        // 2. 应用私有模板目录
        val f = fileNamed(context, name)
        if (f != null && f.isFile) {
            return@runCatching BitmapFactory.decodeFile(f.absolutePath)
        }
        // 3. 内置 assets/dfm/templates/
        context.assets.open("dfm/templates/$name").use { BitmapFactory.decodeStream(it) }
    }.getOrNull()

    fun delete(context: Context, ruleId: String) {
        runCatching {
            // 旧版只有 <ruleId>.png；新版可能有多张 <ruleId>_0.png、<ruleId>_1.png。
            dir(context).listFiles()?.forEach { f ->
                if (f.name == "$ruleId.png" || f.name.startsWith("${ruleId}_")) f.delete()
            }
        }
    }

    fun deleteNamed(context: Context, fileName: String) {
        runCatching { fileNamed(context, fileName)?.delete() }
    }
}
