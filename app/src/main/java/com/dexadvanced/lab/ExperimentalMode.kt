package com.dexadvanced.lab

import android.content.Context

internal object ExperimentalMode {
    private const val KEY = "experimental_modules"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("lab", Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun toggle(context: Context): Boolean {
        val enabled = !enabled(context)
        context.getSharedPreferences("lab", Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).commit()
        return enabled
    }
}
