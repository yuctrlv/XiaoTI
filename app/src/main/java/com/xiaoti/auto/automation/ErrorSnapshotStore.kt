package com.xiaoti.auto.automation

import android.content.Context
import java.io.File

/**
 * 未知位置报错现场截图存储：
 * 环形保留最近 [MAX_SNAPSHOTS] 张 JPEG，自动清理旧图，防止占满手机存储空间。
 */
object ErrorSnapshotStore {

    private const val DIR_NAME = "error_snapshots"
    private const val MAX_SNAPSHOTS = 20

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    fun save(context: Context, jpegBytes: ByteArray?): String {
        if (jpegBytes == null || jpegBytes.isEmpty()) return ""
        return runCatching {
            val d = dir(context)
            d.mkdirs()
            val out = File(d, "err_${System.currentTimeMillis()}.jpg")
            out.writeBytes(jpegBytes)
            // 环形清理：只保留最新的 MAX_SNAPSHOTS 张
            val all = d.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
            all.drop(MAX_SNAPSHOTS).forEach { runCatching { it.delete() } }
            out.absolutePath
        }.getOrDefault("")
    }

    fun clear(context: Context) {
        runCatching { dir(context).deleteRecursively() }
    }
}
