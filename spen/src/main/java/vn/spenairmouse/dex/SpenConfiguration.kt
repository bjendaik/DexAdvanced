package vn.spenairmouse.dex

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

class SpenConfiguration(context: Context) {
    private val settings = MouseSettings(context)
    private val prefs = settings.prefs

    fun export(): JSONObject = JSONObject().apply {
        val saved = prefs.all
        (booleanKeys + intRanges.keys + floatRanges.keys).forEach { key ->
            if (key in saved) put(key, if (key == "sensitivity") settings.sensitivityPercent else saved.getValue(key))
        }
    }

    fun prepareRestore(data: JSONObject): SharedPreferences.Editor {
        val editor = prefs.edit()
        for (key in booleanKeys) {
            if (!data.has(key)) editor.remove(key)
            else editor.putBoolean(key, data.get(key) as? Boolean ?: invalid(key))
        }
        for ((key, range) in intRanges) {
            if (!data.has(key)) editor.remove(key)
            else {
                val value = data.get(key) as? Int ?: invalid(key)
                require(value in range) { "Giá trị S Pen nằm ngoài phạm vi: $key" }
                editor.putInt(key, if (key == "sensitivity") normalizeSpenSensitivity(value) else value)
            }
        }
        for ((key, range) in floatRanges) {
            if (!data.has(key)) editor.remove(key)
            else {
                val value = (data.get(key) as? Number)?.toFloat() ?: invalid(key)
                require(value.isFinite() && value in range) { "Giá trị S Pen nằm ngoài phạm vi: $key" }
                editor.putFloat(key, value)
            }
        }
        return editor
    }

    private fun invalid(key: String): Nothing = error("Kiểu dữ liệu S Pen không hợp lệ: $key")

    private companion object {
        val booleanKeys = setOf("autoPenSession", "invertX", "invertY")
        val intRanges = mapOf(
            "backend" to Backend.entries.indices,
            "sensitivity" to 30..SPEN_SENSITIVITY_RANGE.last, // Accept older backups below ×1.
            "smoothing" to 0..85,
            "deadZone" to 0..60
        )
        val floatRanges = mapOf("biasX" to -1f..1f, "biasY" to -1f..1f, "sweep90" to 0f..180f)
    }
}
