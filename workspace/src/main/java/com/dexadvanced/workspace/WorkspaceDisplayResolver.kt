package com.dexadvanced.workspace

/**
 * Pure display classification and stable target display resolution.
 * Never depends solely on volatile Android display IDs and never silently falls back to Phone Display 0
 * when a saved DeX or external display is disconnected.
 */
object WorkspaceDisplayResolver {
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

    /** Classifies a raw Android display into Workspace Manager's supported display kinds. */
    fun classifyDisplay(
        displayId: Int,
        type: Int,
        stateOn: Boolean,
        name: String,
        ownerPackageName: String,
        layerStack: Int,
        defaultLayerStack: Int,
    ): Pair<DisplayKind, Int>? {
        if (!stateOn) return null
        if (displayId == 0) return DisplayKind.PHONE to 0
        if (displayId < 0) return null
        // Mirror-only external displays share Display 0's layerStack and are not independent desktop displays.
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

    /**
     * Resolves a profile's saved [TargetDisplayConfig] against currently active displays.
     * - [TargetDisplayPolicy.ACTIVE_DEX] selects the highest-priority connected DeX display (Wired > Wireless > Virtual).
     * - [TargetDisplayPolicy.SPECIFIC_DISPLAY] matches first by stable [TargetDisplayConfig.uniqueId],
     *   then unambiguously by `(kind, displayName)`, and finally (for Phone) by Display 0.
     * - NEVER silently falls back to Phone Display 0 if a DeX / specific display is disconnected.
     */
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

        // SPECIFIC_DISPLAY:
        if (config.kind == DisplayKind.PHONE) {
            val phone = online.firstOrNull { it.displayId == 0 || it.kind == DisplayKind.PHONE }
            return if (phone != null) {
                ResolveOutcome(ResolveStatus.RESOLVED, phone, "phone_default")
            } else {
                ResolveOutcome(ResolveStatus.TARGET_DISCONNECTED, null, "phone_unavailable")
            }
        }

        // 1. Primary stable match: uniqueId (survives displayId changes across reconnects).
        if (config.uniqueId.isNotBlank()) {
            val byUnique = online.firstOrNull {
                it.uniqueId.isNotBlank() && it.uniqueId.equals(config.uniqueId, ignoreCase = true)
            }
            if (byUnique != null) {
                return ResolveOutcome(ResolveStatus.RESOLVED, byUnique, "unique_id")
            }
        }

        // 2. Secondary stable match: exact (kind + displayName) if unambiguous.
        if (config.displayName.isNotBlank()) {
            val byKindAndName = online.filter {
                it.kind == config.kind && it.name.equals(config.displayName, ignoreCase = true)
            }
            if (byKindAndName.size == 1) {
                return ResolveOutcome(ResolveStatus.RESOLVED, byKindAndName.first(), "kind_and_name")
            }
        }

        // 3. Do NOT match purely by stale displayId if another display reused that ID, and NEVER fall back to Phone!
        return ResolveOutcome(ResolveStatus.TARGET_DISCONNECTED, null, "disconnected")
    }

    /** Creates a stable [TargetDisplayConfig] snapshot from a live display selection. */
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
