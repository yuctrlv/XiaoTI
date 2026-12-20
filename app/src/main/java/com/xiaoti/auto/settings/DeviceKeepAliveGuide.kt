package com.xiaoti.auto.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 按手机品牌定制的后台保活与自启动引导（纯规则可单测 + 多路安全跳转兜底）。
 */
object DeviceKeepAliveGuide {

    enum class RomBrand(val label: String) {
        COLOR_OS("ColorOS（OPPO / 一加 / 真我）"),
        HYPER_OS("HyperOS / MIUI（小米 / 红米）"),
        ORIGIN_OS("OriginOS（vivo / iQOO）"),
        MAGIC_OS("MagicOS（荣耀）"),
        HARMONY_OS("HarmonyOS / EMUI（华为）"),
        ONE_UI("One UI（三星）"),
        GENERIC("通用安卓设备"),
    }

    data class Guide(
        val brand: RomBrand,
        val steps: List<String>,
        val shizukuTip: String = "提示：无线调试启动的 Shizuku 若息屏断 Wi-Fi 会掉线，建议保持息屏不断网或使用 ADB/Root 保活 Shizuku。",
    )

    /** 纯函数品牌识别（零 Android 依赖，便于 JVM 单测） */
    fun detectBrand(manufacturer: String, brand: String): RomBrand {
        val m = "$manufacturer $brand".lowercase()
        return when {
            listOf("oppo", "oneplus", "realme", "oplus").any { m.contains(it) } -> RomBrand.COLOR_OS
            listOf("xiaomi", "redmi", "poco", "blackshark").any { m.contains(it) } -> RomBrand.HYPER_OS
            listOf("vivo", "iqoo").any { m.contains(it) } -> RomBrand.ORIGIN_OS
            m.contains("honor") -> RomBrand.MAGIC_OS
            m.contains("huawei") -> RomBrand.HARMONY_OS
            m.contains("samsung") -> RomBrand.ONE_UI
            else -> RomBrand.GENERIC
        }
    }

    fun guideFor(brand: RomBrand): Guide = when (brand) {
        RomBrand.COLOR_OS -> Guide(
            brand = brand,
            steps = listOf(
                "1. 应用详情 → 耗电管理：开启「允许完全后台行为」与「允许自启动」",
                "2. 最近任务卡片下滑或点右上角菜单，给「小替」加锁防清理",
            ),
        )
        RomBrand.HYPER_OS -> Guide(
            brand = brand,
            steps = listOf(
                "1. 开启「自启动」与「后台弹出界面」，省电策略选「无限制」",
                "2. 最近任务长按「小替」卡片点锁头加锁，避免锁屏后被杀后台",
            ),
        )
        RomBrand.ORIGIN_OS -> Guide(
            brand = brand,
            steps = listOf(
                "1. i 管家 → 权限管理 → 自启动：允许「小替」自启动，耗电选「允许后台高耗电」",
                "2. 最近任务卡片右上角将「小替」锁定在后台",
            ),
        )
        RomBrand.MAGIC_OS -> Guide(
            brand = brand,
            steps = listOf(
                "1. 手机管家 → 应用启动管理：关闭「自动管理」，手动打开允许自启动/后台活动",
                "2. 最近任务卡片下拉锁定「小替」，避免夜间休眠被清理",
            ),
        )
        RomBrand.HARMONY_OS -> Guide(
            brand = brand,
            steps = listOf(
                "1. 手机管家 → 应用启动管理：将「小替」改为手动管理并全开 3 项开关",
                "2. 最近任务卡片下拉加锁，确保定时闹钟准点拉起",
            ),
        )
        RomBrand.ONE_UI -> Guide(
            brand = brand,
            steps = listOf(
                "1. 智能管理器 → 电池 → 后台使用限制：把「小替」加入「从不自动休眠」",
                "2. 应用信息 → 电池选择「不受限制」，避免息屏深睡导致定时任务失效",
            ),
        )
        RomBrand.GENERIC -> Guide(
            brand = brand,
            steps = listOf(
                "1. 在应用详情 → 电池中选择「不受限制」，并允许应用自启动",
                "2. 在系统最近任务界面锁定「小替」，防止后台被清理",
            ),
        )
    }

    fun currentGuide(): Guide = guideFor(detectBrand(Build.MANUFACTURER.orEmpty(), Build.BRAND.orEmpty()))

    /**
     * 按品牌尝试一键跳转系统自启动/保活设置页；任意 ROM 路径不匹配或无权限时自动降级到应用详情页，绝不崩溃。
     * @return true 表示命中品牌专属页，false 表示已安全降级到应用详情页
     */
    fun openKeepAliveSettings(context: Context): Boolean {
        val brand = detectBrand(Build.MANUFACTURER.orEmpty(), Build.BRAND.orEmpty())
        val pkg = context.packageName
        val candidates = buildVendorIntents(brand, pkg)
        for (intent in candidates) {
            val launched = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        // 安全兜底：系统应用详情页（所有安卓机型 100% 可打开）
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        return false
    }

    private fun compIntent(pkg: String, cls: String): Intent =
        Intent().setComponent(ComponentName(pkg, cls))

    private fun buildVendorIntents(brand: RomBrand, appPkg: String): List<Intent> = when (brand) {
        RomBrand.COLOR_OS -> listOf(
            // ColorOS 14 ~ 17 新版自启动管理页
            compIntent("com.oplus.battery", "com.oplus.startupapp.view.StartupAppListActivity"),
            compIntent("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            compIntent("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            compIntent("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
        )
        RomBrand.HYPER_OS -> listOf(
            // HyperOS / MIUI 应用权限编辑页（含后台弹出界面与自启动入口）
            Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                putExtra("extra_pkgname", appPkg)
            },
            compIntent("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            compIntent("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity").apply {
                putExtra("package_name", appPkg)
            },
        )
        RomBrand.ORIGIN_OS -> listOf(
            compIntent("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            compIntent("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            compIntent("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
        )
        RomBrand.MAGIC_OS -> listOf(
            compIntent("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            compIntent("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        )
        RomBrand.HARMONY_OS -> listOf(
            compIntent("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            compIntent("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
        )
        RomBrand.ONE_UI -> listOf(
            compIntent("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            compIntent("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        )
        RomBrand.GENERIC -> emptyList()
    }
}
