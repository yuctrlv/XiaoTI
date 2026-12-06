package com.xiaoti.auto.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File

/**
 * 调试台专用安全图片读取器。
 *
 * 为什么要单独封装而不是直接 BitmapFactory.decodeStream：
 * 1. 相册里动辄 1200 万像素照片直接解码会占几十 MB 内存，连续选几张容易 OOM；
 *    这里用 inSampleSize 给超大照片兜底，同时把上限设在 2800px，
 *    常规手机截图（1080×2400 / 1600×900）保持 1:1 原像素不被缩小。
 * 2. 竖拍照片常带 EXIF 旋转标记，不按方向旋正会导致画面躺倒、OpenCV 永远匹配不上。
 * 3. 读取失败时返回明确原因，不再静默返回 null 让界面毫无反馈。
 */
object LabImageLoader {

    /** 超过这个长边才触发 2 的幂次降采样，避免 1080p/2K 截图被误压缩 */
    private const val MAX_DECODE_SIDE = 2800

    data class LoadedImage(
        val bitmap: Bitmap?,
        /** 原始文件宽高（若因超大照片降采样过，会大于 bitmap 实际宽高） */
        val rawWidth: Int = 0,
        val rawHeight: Int = 0,
        val downsampled: Boolean = false,
        val exifRotated: Boolean = false,
        val error: String = "",
    ) {
        val ok: Boolean get() = bitmap != null && error.isBlank()
    }

    /** 从系统相册/文件选择器返回的 Uri 安全读图 */
    fun loadFromUri(context: Context, uri: Uri): LoadedImage {
        val resolver = context.contentResolver
        return try {
            // 第一遍只读尺寸，不分配像素内存。
            // 注意：inJustDecodeBounds=true 时 decodeStream 本身恒返回 null，
            // 绝不能把它的返回值拿去做 ?: 判空，必须单独判 openInputStream 是否为 null。
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val probeStream = resolver.openInputStream(uri)
                ?: return LoadedImage(null, error = "无法打开所选图片（文件流为空或权限已失效）")
            probeStream.use { BitmapFactory.decodeStream(it, null, bounds) }

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return LoadedImage(null, error = "所选文件不是有效图片或已损坏")
            }

            // 读 EXIF 旋转角（PNG/部分截图没有 EXIF，失败直接当正常方向）
            val orientation = runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    ExifInterface(input).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val sampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_DECODE_SIDE)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return LoadedImage(null, error = "图片解码失败（格式不支持或内存不足）")

            finalizeBitmap(
                decoded = decoded,
                orientation = orientation,
                rawWidth = bounds.outWidth,
                rawHeight = bounds.outHeight,
                downsampled = sampleSize > 1,
            )
        } catch (t: OutOfMemoryError) {
            LoadedImage(null, error = "图片过大导致内存不足，请换一张分辨率小一点的图")
        } catch (t: Throwable) {
            LoadedImage(null, error = "读取图片异常：${t.javaClass.simpleName} ${t.message.orEmpty()}")
        }
    }

    /** 从本地文件（保存的测试记录或副屏样本）安全读图 */
    fun loadFromFile(file: File): LoadedImage {
        if (!file.isFile) {
            return LoadedImage(null, error = "图片文件不存在：${file.name}")
        }
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return LoadedImage(null, error = "本地图片已损坏：${file.name}")
            }
            val orientation = runCatching {
                ExifInterface(file.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val sampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_DECODE_SIDE)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, opts)
                ?: return LoadedImage(null, error = "本地图片解码失败：${file.name}")

            finalizeBitmap(
                decoded = decoded,
                orientation = orientation,
                rawWidth = bounds.outWidth,
                rawHeight = bounds.outHeight,
                downsampled = sampleSize > 1,
            )
        } catch (t: Throwable) {
            LoadedImage(null, error = "读取本地图片异常：${t.javaClass.simpleName} ${t.message.orEmpty()}")
        }
    }

    /** 从内存 JPEG 字节（副屏抓取）安全解码 */
    fun loadFromBytes(bytes: ByteArray): LoadedImage {
        if (bytes.isEmpty()) return LoadedImage(null, error = "截图字节为空")
        return try {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: return LoadedImage(null, error = "副屏截图解码失败（${bytes.size} 字节）")
            val argb = ensureArgb8888(decoded)
            LoadedImage(
                bitmap = argb,
                rawWidth = argb.width,
                rawHeight = argb.height,
            )
        } catch (t: Throwable) {
            LoadedImage(null, error = "副屏截图解码异常：${t.javaClass.simpleName} ${t.message.orEmpty()}")
        }
    }

    private fun finalizeBitmap(
        decoded: Bitmap,
        orientation: Int,
        rawWidth: Int,
        rawHeight: Int,
        downsampled: Boolean,
    ): LoadedImage {
        val oriented = applyExifOrientation(decoded, orientation)
        val rotated = oriented !== decoded
        val argb = ensureArgb8888(oriented)
        return LoadedImage(
            bitmap = argb,
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            downsampled = downsampled,
            exifRotated = rotated,
        )
    }

    private fun ensureArgb8888(src: Bitmap): Bitmap {
        if (src.config == Bitmap.Config.ARGB_8888) return src
        val copy = src.copy(Bitmap.Config.ARGB_8888, false)
        return if (copy != null) {
            src.recycle()
            copy
        } else {
            src
        }
    }

    private fun applyExifOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return src
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            if (rotated !== src) src.recycle()
            rotated
        }.getOrDefault(src)
    }

    private fun computeSampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        var longSide = maxOf(width, height)
        while (longSide / 2 >= maxSide) {
            sample *= 2
            longSide /= 2
        }
        return sample
    }
}
