package com.dexadvanced.gamemapper

/**
 * Pure display classifier and stable target display resolver for Game Mapper.
 *
 * Guarantees:
 * - Never sends events to the phone screen or another display by accident when a saved DeX display disconnects.
 * - Matches saved displays by stable `uniqueId` first, then unambiguous `(kind, displayName)`.
 */
object GameDisplayResolver {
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

    enum class ResolveStatus {
        RESOLVED,
        NO_ACTIVE_DEX,
        TARGET_DISCONNECTED,
    }

    data class ResolveOutcome(
        val status: ResolveStatus,
        val display: LiveDisplayInfo? = null,
        val matchedBy: String = "",
    )

    fun classifyDisplay(
        displayId: Int,
        type: Int,
        stateOn: Boolean,
        name: String,
        ownerPackageName: String,
        layerStack: Int,
        defaultLayerStack: Int,
    ): Pair<DisplayKind, Int>? {
        if (!stateOn || displayId < 0) return null
        if (displayId == 0) return DisplayKind.PHONE to 0
        // Mirror-only external display shares Display 0's layerStack and is not an independent DeX desktop.
        if (layerStack >= 0 && defaultLayerStack >= 0 && layerStack == defaultLayerStack) return null

        val lowerName = name.trim().lowercase()
        val lowerPkg = ownerPackageName.trim().lowercase()
        if (lowerName.contains("phonemirror") || lowerName.contains("scrcpy")) return null

        return when (type) {
            TYPE_EXTERNAL -> DisplayKind.WIRED_DEX to 3
            TYPE_WIFI -> DisplayKind.WIRELESS_DEX to 2
            TYPE_VIRTUAL -> {
                val isDexVirtual = lowerPkg in DEX_VIRTUAL_PACKAGES ||
                    lowerName.contains("samsung dex") ||
                    lowerName == "dex" ||
                    lowerName.startsWith("dex web") ||
                    lowerName.contains("desktop")
                if (isDexVirtual) DisplayKind.VIRTUAL to 1 else null
            }
            else -> null
        }
    }

    fun resolveTargetDisplay(
        config: TargetDisplayConfig,
        activeDisplays: List<LiveDisplayInfo>,
    ): ResolveOutcome {
        val online = activeDisplays.filter { it.stateOn }
        if (config.policy == TargetDisplayPolicy.ACTIVE_DEX) {
            val bestDex = online
                .filter { it.kind.isDexCapable && it.displayId > 0 }
                .maxWithOrNull(compareBy<LiveDisplayInfo> { it.dexPriority }.thenBy { it.displayId })
            return if (bestDex != null) {
                ResolveOutcome(ResolveStatus.RESOLVED, bestDex, "active_dex")
            } else {
                ResolveOutcome(ResolveStatus.NO_ACTIVE_DEX, null, "no_dex_display")
            }
        }

        if (config.kind == DisplayKind.PHONE) {
            val phone = online.firstOrNull { it.displayId == 0 || it.kind == DisplayKind.PHONE }
            return if (phone != null) {
                ResolveOutcome(ResolveStatus.RESOLVED, phone, "phone_default")
            } else {
                ResolveOutcome(ResolveStatus.TARGET_DISCONNECTED, null, "phone_unavailable")
            }
        }

        if (config.uniqueId.isNotBlank()) {
            val byUnique = online.firstOrNull {
                it.uniqueId.isNotBlank() && it.uniqueId.equals(config.uniqueId, ignoreCase = true)
            }
            if (byUnique != null) {
                return ResolveOutcome(ResolveStatus.RESOLVED, byUnique, "unique_id")
            }
        }

        if (config.displayName.isNotBlank()) {
            val byKindAndName = online.filter {
                it.kind == config.kind && it.name.equals(config.displayName, ignoreCase = true)
            }
            if (byKindAndName.size == 1) {
                return ResolveOutcome(ResolveStatus.RESOLVED, byKindAndName.first(), "kind_and_name")
            }
        }

        return ResolveOutcome(ResolveStatus.TARGET_DISCONNECTED, null, "disconnected")
    }

    fun toConfig(display: LiveDisplayInfo): TargetDisplayConfig = TargetDisplayConfig(
        policy = TargetDisplayPolicy.SPECIFIC_DISPLAY,
        uniqueId = display.uniqueId,
        displayName = display.name,
        kind = display.kind,
        lastKnownDisplayId = display.displayId,
        lastWidthPx = display.widthPx,
        lastHeightPx = display.heightPx,
    )
}
