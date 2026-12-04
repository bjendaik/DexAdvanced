package com.dexadvanced.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONObject

enum class MenuPosition(val labelRes: Int) { AUTO(R.string.menu_auto), BOTTOM(R.string.menu_bottom), LEFT(R.string.menu_left) }
enum class AppTheme(val labelRes: Int) {
    SYSTEM(R.string.theme_system), LIGHT(R.string.theme_light), DARK(R.string.theme_dark);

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
