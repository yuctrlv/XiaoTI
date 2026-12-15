package com.xiaoti.auto.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * 本地配置存储兼容层：首次升级时自动将早期版本的 SharedPreferences 迁移到新名称，
 * 保证已有用户的规则、进度与设置无感保留。
 */
internal object PrefsCompat {
    private const val LEGACY_PREFIX = "dfm_"

    @Suppress("UNCHECKED_CAST")
    fun open(context: Context, name: String, legacySuffix: String): SharedPreferences {
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        if (prefs.all.isEmpty()) {
            val legacy = context.getSharedPreferences(LEGACY_PREFIX + legacySuffix, Context.MODE_PRIVATE)
            val entries = legacy.all
            if (entries.isNotEmpty()) {
                prefs.edit(commit = true) {
                    for ((k, v) in entries) {
                        when (v) {
                            is String -> putString(k, v)
                            is Int -> putInt(k, v)
                            is Long -> putLong(k, v)
                            is Float -> putFloat(k, v)
                            is Boolean -> putBoolean(k, v)
                            is Set<*> -> putStringSet(k, v.filterIsInstance<String>().toSet())
                        }
                    }
                }
            }
        }
        return prefs
    }
}
