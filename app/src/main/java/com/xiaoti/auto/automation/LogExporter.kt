package com.xiaoti.auto.automation

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 将运行日志（run.log）与报错现场截图（error_snapshots 目录下的 jpg）一并打包为 .zip 导出到「下载/XiaoTi」。
 *
 * Android 10（API 29）以上走 MediaStore 无需存储权限；Android 8~9 退到 App 外部目录。
 */
object LogExporter {

    private const val TAG = "XiaoTi-Export"
    private const val FOLDER = "XiaoTi"

    /** @return 给人看的结果文案，成功时包含保存位置与附带截图数 */
    fun export(context: Context): String {
        val text = RunLog.exportText()
        val snapshots = ErrorSnapshotStore.dir(context)
            .listFiles { f -> f.isFile && (f.name.endsWith(".jpg") || f.name.endsWith(".png")) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (text.isBlank() && snapshots.isEmpty()) return "没有日志或现场截图可导"

        val name = "xiaoti-log-${SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())}.zip"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportMediaStore(context, name, text, snapshots)
        } else {
            exportLegacy(context, name, text, snapshots)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportMediaStore(
        context: Context,
        name: String,
        text: String,
        snapshots: List<File>,
    ): String = runCatching {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching "建文件失败，请重试"
        val imgCount = resolver.openOutputStream(uri)?.use { out ->
            writeZip(out, text, snapshots)
        } ?: 0
        Log.i(TAG, "已导出日志包 $uri（含 $imgCount 张现场截图）")
        "已保存到「下载/$FOLDER/$name」（含 $imgCount 张现场截图）"
    }.getOrElse {
        Log.e(TAG, "导出失败", it)
        "导出失败：${it.message}"
    }

    private fun exportLegacy(
        context: Context,
        name: String,
        text: String,
        snapshots: List<File>,
    ): String = runCatching {
        val dir = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }
        val f = File(dir, name)
        val imgCount = f.outputStream().use { out -> writeZip(out, text, snapshots) }
        Log.i(TAG, "已导出日志包 ${f.absolutePath}（含 $imgCount 张现场截图）")
        "已保存到 ${f.absolutePath}（含 $imgCount 张现场截图）"
    }.getOrElse {
        Log.e(TAG, "导出失败", it)
        "导出失败：${it.message}"
    }

    private fun writeZip(out: OutputStream, logText: String, snapshots: List<File>): Int {
        var imgCount = 0
        ZipOutputStream(out).use { zos ->
            if (logText.isNotBlank()) {
                zos.putNextEntry(ZipEntry("run.log"))
                zos.write(logText.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            for (img in snapshots) {
                if (!img.isFile) continue
                zos.putNextEntry(ZipEntry("error_snapshots/${img.name}"))
                img.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
                imgCount++
            }
        }
        return imgCount
    }
}
