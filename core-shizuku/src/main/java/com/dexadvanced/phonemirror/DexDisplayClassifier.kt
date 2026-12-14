package com.dexadvanced.phonemirror

import android.view.Display

/** Classifies whether an active Android secondary display represents a real DeX / external desktop display. */
object DexDisplayClassifier {
    const val TYPE_INTERNAL = 1
    const val TYPE_EXTERNAL = 2
    const val TYPE_WIFI = 3
    const val TYPE_OVERLAY = 4
    const val TYPE_VIRTUAL = 5

    private val DEX_VIRTUAL_PACKAGES = setOf(
        "com.sec.android.app.desktoplauncher",
        "com.sec.android.desktopmode.uiservice",
        "com.sec.android.app.dexonpc",
    )

    fun priorityFor(
        displayId: Int,
        ownMirrorDisplayId: Int,
        type: Int,
        state: Int,
        name: String,
        ownerPackageName: String,
        layerStack: Int = displayId,
        defaultLayerStack: Int = Display.DEFAULT_DISPLAY,
    ): Int {
        if (displayId <= Display.DEFAULT_DISPLAY || displayId == ownMirrorDisplayId) return 0
        if (state != Display.STATE_ON) return 0
        // Mirror-only external/wireless displays share the default display's layerStack and are NOT DeX desktop mode.
        if (layerStack >= 0 && defaultLayerStack >= 0 && layerStack == defaultLayerStack) return 0
        return when (type) {
            TYPE_EXTERNAL -> 3
            TYPE_WIFI -> 2
            TYPE_VIRTUAL -> {
                val lowerName = name.trim().lowercase()
                val lowerPkg = ownerPackageName.trim().lowercase()
                if (lowerName.contains("phonemirror")) return 0
                val isDexWeb = lowerName == "dex web desktop" || lowerName.startsWith("dex web")
                val isSamsungDexVirtual = lowerPkg in DEX_VIRTUAL_PACKAGES ||
                    lowerName.contains("samsung dex") ||
                    lowerName == "dex"
                if (isDexWeb || isSamsungDexVirtual) 1 else 0
            }
            else -> 0
        }
    }
}
