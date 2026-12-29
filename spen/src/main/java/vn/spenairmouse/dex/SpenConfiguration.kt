package vn.spenairmouse.dex

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

class SpenConfiguration(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(MouseSettings(context).prefs)

    private val sensitivityPercent: Int
        get() = normalizeSpenSensitivity(prefs.getInt("sensitivity", SPEN_SENSITIVITY_RANGE.first))

    fun export(): JSONObject = JSONObject().apply {
        exportMap().forEach { (key, value) -> put(key, value) }
    }

    internal fun exportMap(): Map<String, Any> = LinkedHashMap<String, Any>().apply {
        val saved = prefs.all
        (booleanKeys + intRanges.keys + floatRanges.keys).forEach { key ->
            if (key in saved) {
                val value = if (key == "sensitivity") sensitivityPercent else saved[key]
                if (value != null) put(key, value)
            }
        }
        for (trigger in PenButtonTrigger.entries) {
            val raw = saved[trigger.prefKey] as? String ?: continue
            val valid = PenButtonAction.fromKeyOrNull(raw) ?: continue
            put(trigger.prefKey, valid.key)
        }
    }

    fun prepareRestore(data: JSONObject): SharedPreferences.Editor {
        val map = LinkedHashMap<String, Any?>()
        val keys = data.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = data.get(key)
        }
        return prepareRestoreMap(map)
    }

    internal fun prepareRestoreMap(data: Map<String, Any?>): SharedPreferences.Editor {
        val editor = prefs.edit()
        for (key in booleanKeys) {
            if (key !in data) editor.remove(key)
            else editor.putBoolean(key, data[key] as? Boolean ?: invalid(key))
        }
        for ((key, range) in intRanges) {
            if (key !in data) editor.remove(key)
            else {
                val value = data[key] as? Int ?: invalid(key)
                require(value in range) { "Giá trị S Pen nằm ngoài phạm vi: $key" }
                editor.putInt(key, if (key == "sensitivity") normalizeSpenSensitivity(value) else value)
            }
        }
        for ((key, range) in floatRanges) {
            if (key !in data) editor.remove(key)
            else {
                val value = (data[key] as? Number)?.toFloat() ?: invalid(key)
                require(value.isFinite() && value in range) { "Giá trị S Pen nằm ngoài phạm vi: $key" }
                editor.putFloat(key, value)
            }
        }
        for (trigger in PenButtonTrigger.entries) {
            val key = trigger.prefKey
            if (key !in data) {
                editor.remove(key)
            } else {
                val raw = data[key] as? String ?: invalid(key)
                val action = PenButtonAction.fromKeyOrNull(raw)
                    ?: throw IllegalArgumentException("Giá trị S Pen nằm ngoài phạm vi: $key")
                editor.putString(key, action.key)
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
