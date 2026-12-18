package com.xiaoti.auto.automation

import android.content.Context
import android.os.SystemClock
import java.io.File

/** 复用副屏识别帧，按原始时间间隔回放。切号及未通过隐私检查的帧不入缓冲。 */
object ErrorSnapshotStore {
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val WINDOW = 15_000L
    private val sensitive = Regex("授权|二维码|验证码|密码|登录|登陆|手机号|切换账号|QQ账号|隐私政策|用户协议|微信支付")
    private data class Frame(val time: Long, val jpeg: ByteArray, val text: String)
    private val frames = ArrayDeque<Frame>()
    private var bytes = 0
    private var hidden = false

    fun dir(context: Context) = File(context.filesDir, "error_snapshots")

    @Synchronized fun reset() {
        frames.clear()
        bytes = 0
        hidden = false
    }

    private fun trim(now: Long) {
        while (frames.isNotEmpty() && (now - frames.first().time > WINDOW || bytes > MAX_BYTES)) {
            bytes -= frames.removeFirst().jpeg.size
        }
    }

    @Synchronized fun observe(jpeg: ByteArray, text: String) {
        if (!RunLog.enabled || text.isBlank() || sensitive.containsMatchIn(text.replace(" ", ""))) {
            reset()
            hidden = true
            return
        }
        hidden = false
        val now = SystemClock.elapsedRealtime()
        if (frames.isNotEmpty() && now - frames.last().time < 300) return
        frames.addLast(Frame(now, jpeg, text.take(600)))
        bytes += jpeg.size
        trim(now)
    }

    @Synchronized fun save(context: Context, jpegBytes: ByteArray? = null): String {
        if (hidden || !RunLog.enabled) return ""
        trim(SystemClock.elapsedRealtime())
        val image = jpegBytes ?: frames.lastOrNull()?.jpeg ?: return ""
        if (image.isEmpty()) return ""
        val root = dir(context)
        return runCatching {
            root.mkdirs()
            val out = File.createTempFile("err_", ".jpg", root)
            out.writeBytes(image)
            val folder = File(root, out.nameWithoutExtension)
            if (frames.isNotEmpty() && folder.mkdirs()) {
                for (frame in frames) {
                    File(folder, "${frame.time}.jpg").writeBytes(frame.jpeg)
                    File(folder, "${frame.time}.txt").writeText(frame.text)
                }
            }
            root.listFiles { f -> f.isFile && f.extension == "jpg" }.orEmpty()
                .sortedByDescending { it.lastModified() }.drop(10).forEach {
                    File(root, it.nameWithoutExtension).deleteRecursively()
                    it.delete()
                }
            out.absolutePath
        }.getOrDefault("")
    }

    fun replay(path: String): List<File> {
        val image = File(path)
        return File(image.parentFile, image.nameWithoutExtension)
            .listFiles { f -> f.extension == "jpg" && f.nameWithoutExtension.toLongOrNull() != null }
            .orEmpty().sortedBy { it.nameWithoutExtension.toLong() }
    }

    @Synchronized fun clear(context: Context) {
        reset()
        runCatching { dir(context).deleteRecursively() }
    }
}
