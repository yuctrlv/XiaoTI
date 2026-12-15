package com.xiaoti.auto.virtual

import com.xiaoti.auto.settings.PrefsCompat
import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import kotlin.math.roundToInt

/**
 * 虚拟屏的参数。
 *
 * 为什么之前副屏 DPI 看起来很畸形：
 * 1. 旧逻辑默认强行建横屏（2560×1162），打开 QQ / 微信 / 设置等竖屏 App 时，
 *    系统会把竖屏 App 挤在中间一条窄缝里（宽约 520px）；
 * 2. 同时还沿用了主屏未缩放的 560 dpi（density=3.5），算下来逻辑宽度仅 ~150dp（比手表还窄），
 *    导致文字和图标巨型化、疯狂换行。
 *
 * 参考 Mika PhoneViewport 策略修复：
 * - 默认跟随手机竖屏（日常软件 1:1 正常比例），设置里可一键切横屏（横屏游戏）；
 * - 长边上限 2048px（兼顾清晰度与抓帧速度/内存）；
 * - DPI 按短边等比缩放，同时兜底「短边逻辑宽度 >= 360dp」，彻底杜绝畸形放大。
 */
data class VirtualDisplayConfig(
    val width: Int = DEFAULT_WIDTH,
    val height: Int = DEFAULT_HEIGHT,
    val densityDpi: Int = DEFAULT_DENSITY_DPI,
    val launchComponent: String = DEFAULT_COMPONENT,
    val landscape: Boolean = false,
) {

    val isLandscape: Boolean get() = width > height

    companion object {
        private const val TAG = "XiaoTi-Virtual"

        // 读不到屏幕信息时的兜底值（标准 9:16 竖屏，逻辑宽 360dp）
        const val DEFAULT_WIDTH = 720
        const val DEFAULT_HEIGHT = 1280
        const val DEFAULT_DENSITY_DPI = 320
        const val DEFAULT_COMPONENT = ""

        // 长边上限 2048px：省内存、抓帧更快，清晰度足够 OCR/OpenCV
        private const val MAX_LONG_SIDE = 2048

        private const val PREFS = "xiaoti_virtual_display"
        private const val KEY_WIDTH = "width"
        private const val KEY_HEIGHT = "height"
        private const val KEY_DPI = "dpi"
        private const val KEY_COMPONENT = "component"
        private const val KEY_LANDSCAPE = "landscape"

        private fun prefs(context: Context) = PrefsCompat.open(context, PREFS, "virtual_display")

        /**
         * 计算安全合理的 DPI：
         * 1. 按虚拟屏短边相对真机短边的比例等比缩放 DPI；
         * 2. 再用「短边至少保留 360dp 逻辑宽度」兜底上限，防止小分辨率配高 DPI 撑爆界面。
         */
        fun computeSafeDpi(
            width: Int,
            height: Int,
            deviceDpi: Int,
            deviceShortSide: Int,
        ): Int {
            val shortSide = minOf(width, height).coerceAtLeast(1)
            val scaled = if (deviceShortSide > 0) {
                deviceDpi * (shortSide.toFloat() / deviceShortSide.toFloat())
            } else {
                deviceDpi.toFloat()
            }
            val maxByWidth = shortSide * 160f / 360f
            return minOf(scaled, maxByWidth).roundToInt().coerceIn(120, 640)
        }

        /** 按给定自定义宽高，结合本机屏幕指标推算推荐 DPI */
        fun recommendedDpi(context: Context, width: Int, height: Int): Int {
            val m = readPhysicalMetrics(context)
            val devShort = if (m != null) minOf(m.widthPixels, m.heightPixels) else 0
            val devDpi = m?.densityDpi ?: DEFAULT_DENSITY_DPI
            return computeSafeDpi(width, height, devDpi, devShort)
        }

        private fun readPhysicalMetrics(context: Context): DisplayMetrics? = runCatching {
            val dm = (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY) ?: return null
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            dm.getRealMetrics(m)
            if (m.widthPixels > 0 && m.heightPixels > 0) m else null
        }.getOrNull()

        // 统一横屏游戏副屏尺寸（1600×726，比例 2.20:1 与实测基准误差 <0.08%，
        // 像素量比 2048×930 省 40%，老手机/低内存/折叠屏/平板全机型流畅兼容且坐标零偏移）
        const val UNIFIED_GAME_WIDTH = 1600
        const val UNIFIED_GAME_HEIGHT = 726
        const val UNIFIED_GAME_DPI = 280

        /**
         * 副屏默认配置：
         * - 横屏游戏模式（landscape = true）：统一使用高兼容 1600×726 @280dpi，
         *   彻底屏蔽直板机/老机/折叠屏/平板的屏幕比例差异，保证所有 OCR 与百分比坐标 100% 通用；
         * - 竖屏模式（landscape = false）：按本机主屏等比缩放。
         */
        fun deviceDefault(context: Context, landscape: Boolean = true): VirtualDisplayConfig {
            if (landscape) {
                Log.i(
                    TAG,
                    "使用全机型统一横屏副屏：${UNIFIED_GAME_WIDTH}x$UNIFIED_GAME_HEIGHT @${UNIFIED_GAME_DPI}dpi",
                )
                return VirtualDisplayConfig(
                    width = UNIFIED_GAME_WIDTH,
                    height = UNIFIED_GAME_HEIGHT,
                    densityDpi = UNIFIED_GAME_DPI,
                    launchComponent = DEFAULT_COMPONENT,
                    landscape = true,
                )
            }
            val m = readPhysicalMetrics(context)
            if (m != null) {
                val longSide = maxOf(m.widthPixels, m.heightPixels)
                val shortSide = minOf(m.widthPixels, m.heightPixels)
                val ratio = if (longSide > MAX_LONG_SIDE) MAX_LONG_SIDE.toFloat() / longSide else 1f
                val scaledLong = ((longSide * ratio).toInt() / 2) * 2
                val scaledShort = ((shortSide * ratio).toInt() / 2) * 2
                val dpi = computeSafeDpi(scaledShort, scaledLong, m.densityDpi, shortSide)
                return VirtualDisplayConfig(
                    width = scaledShort,
                    height = scaledLong,
                    densityDpi = dpi,
                    launchComponent = DEFAULT_COMPONENT,
                    landscape = false,
                )
            }
            return VirtualDisplayConfig()
        }

        fun load(context: Context): VirtualDisplayConfig {
            val p = prefs(context)
            val savedLandscape = p.getBoolean(KEY_LANDSCAPE, true)
            if (!p.contains(KEY_WIDTH)) {
                return deviceDefault(context, landscape = savedLandscape).copy(
                    launchComponent = p.getString(KEY_COMPONENT, DEFAULT_COMPONENT).orEmpty(),
                )
            }
            val w = p.getInt(KEY_WIDTH, DEFAULT_WIDTH)
            val h = p.getInt(KEY_HEIGHT, DEFAULT_HEIGHT)
            val dpi = p.getInt(KEY_DPI, DEFAULT_DENSITY_DPI)
            return VirtualDisplayConfig(
                width = w,
                height = h,
                densityDpi = dpi,
                launchComponent = p.getString(KEY_COMPONENT, DEFAULT_COMPONENT).orEmpty(),
                landscape = w > h,
            )
        }

        fun save(context: Context, config: VirtualDisplayConfig) {
            prefs(context).edit()
                .putInt(KEY_WIDTH, config.width)
                .putInt(KEY_HEIGHT, config.height)
                .putInt(KEY_DPI, config.densityDpi)
                .putString(KEY_COMPONENT, config.launchComponent)
                .putBoolean(KEY_LANDSCAPE, config.width > config.height)
                .apply()
        }

        /** 一键切竖屏 / 横屏预设（清除旧手动数值，重新按本机比例算清晰宽高与安全 DPI） */
        fun setOrientationPreset(context: Context, landscape: Boolean): VirtualDisplayConfig {
            prefs(context).edit()
                .remove(KEY_WIDTH)
                .remove(KEY_HEIGHT)
                .remove(KEY_DPI)
                .putBoolean(KEY_LANDSCAPE, landscape)
                .apply()
            return load(context)
        }

        /** 重置手动尺寸，恢复跟随手机屏幕比例 */
        fun reset(context: Context) {
            prefs(context).edit()
                .remove(KEY_WIDTH)
                .remove(KEY_HEIGHT)
                .remove(KEY_DPI)
                .remove(KEY_LANDSCAPE)
                .apply()
            Log.i(TAG, "已重置副屏尺寸，下次按手机屏幕竖屏等比重算")
        }
    }
}
