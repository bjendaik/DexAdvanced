package com.dexadvanced.lab

import androidx.annotation.StringRes

/**
 * Grouping used by Module Center and, indirectly, by navigation pinning.
 * Categories are presentation metadata only; they do not affect module identity or trust.
 */
internal enum class ModuleCategory(@StringRes val titleRes: Int) {
    ALL(R.string.category_all),
    DISPLAY(R.string.category_display),
    BATTERY(R.string.category_battery),
    PEN(R.string.category_pen),
    OTHER(R.string.category_other);

    companion object {
        fun fromCategoryKey(category: String?, specId: String): ModuleCategory = when (category?.lowercase()) {
            "display" -> DISPLAY
            "battery" -> BATTERY
            "pen" -> PEN
            "other" -> OTHER
            else -> of(specId)
        }

        fun of(spec: ModuleRegistry.Spec): ModuleCategory = fromCategoryKey(spec.category, spec.id)

        fun of(specId: String): ModuleCategory = when (specId) {
            "displaycontrol", "phonemirror", "multimonitor", "dexweb", "displayinventory" -> DISPLAY
            "bypass", "batterymonitor" -> BATTERY
            "spen" -> PEN
            "camera" -> OTHER
            else -> OTHER
        }
    }
}
