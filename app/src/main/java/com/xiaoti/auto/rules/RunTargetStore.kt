package com.xiaoti.auto.rules

import android.content.Context
import com.xiaoti.auto.settings.PrefsCompat

/** 记住首页当前选中的目标应用包名 */
object RunTargetStore {
    private const val PREFS = "xiaoti_run_target"
    private const val KEY_PACKAGE = "active_package"

    fun load(context: Context): String =
        PrefsCompat.open(context, PREFS, "run_target")
            .getString(KEY_PACKAGE, "")
            .orEmpty()

    fun save(context: Context, packageName: String) {
        PrefsCompat.open(context, PREFS, "run_target")
            .edit()
            .putString(KEY_PACKAGE, packageName)
            .apply()
    }
}
