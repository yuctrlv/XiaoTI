package com.xiaoti.auto.automation

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把日志导成 txt 放到手机的「下载」里。
 *
 * 为什么不用分享面板：分享要选应用、要等对方接手，日志这种几十 KB 的纯文本
 * 直接落到下载目录最省事——插上数据线能拷走，文件管理里也能直接打开。
 *
 * Android 10（API 29）以上走 MediaStore，不用任何权限；
 * Android 8~9 没有 MediaStore.Downloads，退到 App 自己的外部目录。
 */
object LogExporter {

    private const val TAG = "XiaoTi-Export"
    private const val FOLDER = "DFM"

    /** @return 给人看的结果文案，成功时是保存位置 */
    fun export(context: Context): String {
        val text = RunLog.exportText()
        if (text.isBlank()) return "没有日志可导"

        val name = "dfm-log-${SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())}.txt"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportMediaStore(context, name, text)
        } else {
            exportLegacy(context, name, text)
        }
    }

    // 调用点已经用 SDK_INT >= Q 判断过了，但 lint 看不穿函数边界，
    // 所以在这里显式声明要求，免得每次都报 NewApi。
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportMediaStore(context: Context, name: String, text: String): String = runCatching {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching "建文件失败，换个名字再试"
        resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
        Log.i(TAG, "已导出 $uri")
        "已保存到「下载/$FOLDER/$name」"
    }.getOrElse {
        Log.e(TAG, "导出失败", it)
        "导出失败：${it.message}"
    }

    private fun exportLegacy(context: Context, name: String, text: String): String = runCatching {
        val dir = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }
        val f = File(dir, name)
        f.writeText(text)
        Log.i(TAG, "已导出 ${f.absolutePath}")
        "已保存到 ${f.absolutePath}"
    }.getOrElse {
        Log.e(TAG, "导出失败", it)
        "导出失败：${it.message}"
    }
}
