package com.dexadvanced.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONObject

enum class MenuPosition(val label: String) { AUTO("Tự động"), BOTTOM("Menu dưới"), LEFT("Menu trái") }
enum class AppTheme(val label: String) {
    SYSTEM("Theo hệ thống"), LIGHT("Sáng"), DARK("Tối");

    companion object {
        fun fromStorage(name: String?): AppTheme? =
            if (name == "AMOLED") DARK else entries.firstOrNull { it.name == name }
    }
}

data class Appearance(
    val theme: AppTheme = AppTheme.SYSTEM,
    val menu: MenuPosition = MenuPosition.AUTO,
) {
    fun export() = JSONObject()
        .put("theme", theme.name)
        .put("menu", menu.name)
        .put("accent", "BLUE") // Keep the existing backup format readable by earlier versions.

    companion object {
        fun read(data: JSONObject) = Appearance(
            requireNotNull(AppTheme.fromStorage(data.getString("theme"))) { "Giao diện không hợp lệ." },
            MenuPosition.valueOf(data.getString("menu")),
        )
    }
}

class AppearanceSettings(context: Context) {
    private val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)

    fun load() = Appearance(
        AppTheme.fromStorage(prefs.getString("theme", null)) ?: AppTheme.SYSTEM,
        MenuPosition.entries.firstOrNull { it.name == prefs.getString("menu", null) } ?: MenuPosition.AUTO,
    )

    fun save(value: Appearance) {
        prefs.edit {
            putString("theme", value.theme.name)
            putString("menu", value.menu.name)
            remove("accent")
        }
    }

    fun observe(onChange: (Appearance) -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange(load()) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
