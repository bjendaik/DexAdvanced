package com.dexadvanced.workspace

import kotlin.math.roundToInt

/**
 * Pure window layout geometry engine for Workspace Manager.
 * Handles all six approved layouts, slot assignments, overflow detection,
 * normalized-to-pixel conversion against usable display work area, and custom drag/resize math.
 */
object WorkspaceLayoutEngine {
    const val WINDOWING_MODE_FULLSCREEN = 1
    const val WINDOWING_MODE_FREEFORM = 5
    const val MIN_CUSTOM_FRACTION = NormalizedRect.MIN_SIZE_FRACTION
    const val MIN_PIXEL_EDGE = 200

    data class SlotPlacement(
        val slotIndex: Int,
        val normalizedRect: NormalizedRect,
        val app: WorkspaceAppEntry?,
    )

    data class LayoutPlan(
        val layoutType: WindowLayoutType,
        val slots: List<SlotPlacement>,
        val assignedApps: List<SlotPlacement>,
        val overflowApps: List<WorkspaceAppEntry>,
    ) {
        val hasOverflow: Boolean get() = overflowApps.isNotEmpty()
    }

    fun presetSlotRects(layoutType: WindowLayoutType): List<NormalizedRect> = when (layoutType) {
        WindowLayoutType.FULLSCREEN -> listOf(
            NormalizedRect(0f, 0f, 1f, 1f),
        )
        WindowLayoutType.TWO_COLUMNS -> listOf(
            NormalizedRect(0f, 0f, 0.5f, 1f),
            NormalizedRect(0.5f, 0f, 1f, 1f),
        )
        WindowLayoutType.THREE_COLUMNS -> listOf(
            NormalizedRect(0f, 0f, 1f / 3f, 1f),
            NormalizedRect(1f / 3f, 0f, 2f / 3f, 1f),
            NormalizedRect(2f / 3f, 0f, 1f, 1f),
        )
        WindowLayoutType.ONE_MAIN_TWO_SECONDARY -> listOf(
            NormalizedRect(0f, 0f, 0.6f, 1f),
            NormalizedRect(0.6f, 0f, 1f, 0.5f),
            NormalizedRect(0.6f, 0.5f, 1f, 1f),
        )
        WindowLayoutType.FOUR_WINDOWS -> listOf(
            NormalizedRect(0f, 0f, 0.5f, 0.5f),
            NormalizedRect(0.5f, 0f, 1f, 0.5f),
            NormalizedRect(0f, 0.5f, 0.5f, 1f),
            NormalizedRect(0.5f, 0.5f, 1f, 1f),
        )
        WindowLayoutType.CUSTOM -> emptyList()
    }

    /**
     * Resolves every app in [profile] into explicit slot placements and overflow apps.
     * Never silently discards or stacks overflow apps in preset layouts.
     */
    fun buildPlan(profile: WorkspaceProfile): LayoutPlan = buildPlan(profile.layoutType, profile.apps)

    fun buildPlan(layoutType: WindowLayoutType, apps: List<WorkspaceAppEntry>): LayoutPlan {
        if (layoutType == WindowLayoutType.CUSTOM) {
            val customPlacements = apps.mapIndexed { index, app ->
                val rect = (app.customBounds ?: defaultCustomRectForIndex(index, apps.size)).clamped()
                SlotPlacement(slotIndex = index, normalizedRect = rect, app = app)
            }
            return LayoutPlan(
                layoutType = WindowLayoutType.CUSTOM,
                slots = customPlacements,
                assignedApps = customPlacements,
                overflowApps = emptyList(),
            )
        }

        val slotRects = presetSlotRects(layoutType)
        val slotCount = slotRects.size
        val assignedBySlot = arrayOfNulls<WorkspaceAppEntry>(slotCount)
        val remaining = mutableListOf<WorkspaceAppEntry>()

        // 1. Honor explicit valid slot assignments first.
        for (app in apps) {
            val slot = app.slotIndex
            if (slot != null && slot in 0 until slotCount && assignedBySlot[slot] == null) {
                assignedBySlot[slot] = app
            } else {
                remaining.add(app)
            }
        }

        // 2. Fill empty slots in profile app order.
        val overflow = mutableListOf<WorkspaceAppEntry>()
        var nextFreeSlot = 0
        for (app in remaining) {
            while (nextFreeSlot < slotCount && assignedBySlot[nextFreeSlot] != null) {
                nextFreeSlot++
            }
            if (nextFreeSlot < slotCount) {
                assignedBySlot[nextFreeSlot] = app
                nextFreeSlot++
            } else {
                overflow.add(app)
            }
        }

        val slots = slotRects.mapIndexed { index, rect ->
            SlotPlacement(slotIndex = index, normalizedRect = rect, app = assignedBySlot[index])
        }
        return LayoutPlan(
            layoutType = layoutType,
            slots = slots,
            assignedApps = slots.filter { it.app != null },
            overflowApps = overflow,
        )
    }

    /**
     * Generates clean, non-overlapping default normalized bounds when switching to Custom
     * or adding new apps while in Custom mode.
     */
    fun defaultCustomRectForIndex(index: Int, totalCount: Int): NormalizedRect {
        val count = totalCount.coerceAtLeast(1)
        return when {
            count == 1 -> NormalizedRect(0.05f, 0.05f, 0.95f, 0.95f)
            count == 2 -> presetSlotRects(WindowLayoutType.TWO_COLUMNS)[index.coerceIn(0, 1)]
            count == 3 -> presetSlotRects(WindowLayoutType.ONE_MAIN_TWO_SECONDARY)[index.coerceIn(0, 2)]
            count == 4 -> presetSlotRects(WindowLayoutType.FOUR_WINDOWS)[index.coerceIn(0, 3)]
            else -> {
                val cols = if (count <= 6) 3 else 4
                val rows = ((count + cols - 1) / cols).coerceAtLeast(2)
                val col = index % cols
                val row = (index / cols).coerceAtMost(rows - 1)
                val cellW = 1f / cols
                val cellH = 1f / rows
                NormalizedRect(
                    left = col * cellW,
                    top = row * cellH,
                    right = (col + 1) * cellW,
                    bottom = (row + 1) * cellH,
                ).clamped()
            }
        }
    }

    /**
     * Ensures every app in [apps] has initialized custom bounds when entering Custom mode,
     * preserving existing custom bounds or seeding from the previous preset layout.
     */
    fun seedCustomBounds(previousLayout: WindowLayoutType, apps: List<WorkspaceAppEntry>): List<WorkspaceAppEntry> {
        if (apps.isEmpty()) return apps
        val prevPlan = if (previousLayout.isPreset) buildPlan(previousLayout, apps) else null
        val prevRectByKey = prevPlan?.assignedApps
            ?.mapNotNull { slot -> slot.app?.componentKey?.let { it to slot.normalizedRect } }
            ?.toMap()
            .orEmpty()
        return apps.mapIndexed { index, app ->
            val rect = app.customBounds
                ?: prevRectByKey[app.componentKey]
                ?: defaultCustomRectForIndex(index, apps.size)
            app.copy(customBounds = rect.clamped())
        }
    }

    /**
     * Assigns [appComponentKey] (or null to clear) to [targetSlotIndex] in a preset layout,
     * swapping cleanly if another app already occupies [targetSlotIndex].
     */
    fun assignAppToSlot(
        layoutType: WindowLayoutType,
        apps: List<WorkspaceAppEntry>,
        targetSlotIndex: Int,
        appComponentKey: String?,
    ): List<WorkspaceAppEntry> {
        if (!layoutType.isPreset || targetSlotIndex !in 0 until layoutType.slotCount) return apps
        val currentPlan = buildPlan(layoutType, apps)
        val slotByKey = mutableMapOf<String, Int>()
        currentPlan.slots.forEach { slot ->
            slot.app?.let { slotByKey[it.componentKey] = slot.slotIndex }
        }
        val previousOccupantKey = currentPlan.slots.firstOrNull { it.slotIndex == targetSlotIndex }?.app?.componentKey
        if (appComponentKey == null) {
            if (previousOccupantKey != null) slotByKey.remove(previousOccupantKey)
        } else {
            val previousSlotOfTargetApp = slotByKey[appComponentKey]
            slotByKey[appComponentKey] = targetSlotIndex
            if (previousOccupantKey != null && previousOccupantKey != appComponentKey) {
                if (previousSlotOfTargetApp != null) {
                    slotByKey[previousOccupantKey] = previousSlotOfTargetApp
                } else {
                    slotByKey.remove(previousOccupantKey)
                }
            }
        }
        return apps.map { app ->
            app.copy(slotIndex = slotByKey[app.componentKey])
        }
    }

    fun recommendedLayoutForCount(appCount: Int): WindowLayoutType = when {
        appCount <= 1 -> WindowLayoutType.FULLSCREEN
        appCount == 2 -> WindowLayoutType.TWO_COLUMNS
        appCount == 3 -> WindowLayoutType.ONE_MAIN_TWO_SECONDARY
        appCount == 4 -> WindowLayoutType.FOUR_WINDOWS
        else -> WindowLayoutType.CUSTOM
    }

    /**
     * Converts a normalized `[0..1]` rectangle to exact pixel bounds strictly inside [workArea].
     * Never exceeds [workArea] bounds (which already exclude taskbar, navigation bar, and insets).
     */
    fun toPixelRect(normalized: NormalizedRect, workArea: PixelRect): PixelRect {
        val safe = normalized.clamped()
        val workW = workArea.width.coerceAtLeast(1)
        val workH = workArea.height.coerceAtLeast(1)
        val minW = MIN_PIXEL_EDGE.coerceAtMost(workW)
        val minH = MIN_PIXEL_EDGE.coerceAtMost(workH)

        var left = workArea.left + (safe.left * workW).roundToInt()
        var top = workArea.top + (safe.top * workH).roundToInt()
        var right = workArea.left + (safe.right * workW).roundToInt()
        var bottom = workArea.top + (safe.bottom * workH).roundToInt()

        left = left.coerceIn(workArea.left, workArea.right - minW)
        top = top.coerceIn(workArea.top, workArea.bottom - minH)
        right = right.coerceIn(left + minW, workArea.right)
        bottom = bottom.coerceIn(top + minH, workArea.bottom)

        return PixelRect(left, top, right, bottom)
    }

    /**
     * Normalizes observed pixel window bounds relative to [workArea] for Capture Current Layout.
     * Returns null if the observed rectangle is invalid or completely outside [workArea].
     */
    fun normalizeFromPixelRect(pixel: PixelRect, workArea: PixelRect): NormalizedRect? {
        if (!pixel.isValid || !workArea.isValid) return null
        val clippedLeft = pixel.left.coerceIn(workArea.left, workArea.right)
        val clippedTop = pixel.top.coerceIn(workArea.top, workArea.bottom)
        val clippedRight = pixel.right.coerceIn(workArea.left, workArea.right)
        val clippedBottom = pixel.bottom.coerceIn(workArea.top, workArea.bottom)
        if (clippedRight <= clippedLeft || clippedBottom <= clippedTop) return null

        val workW = workArea.width.toFloat()
        val workH = workArea.height.toFloat()
        return NormalizedRect(
            left = (clippedLeft - workArea.left) / workW,
            top = (clippedTop - workArea.top) / workH,
            right = (clippedRight - workArea.left) / workW,
            bottom = (clippedBottom - workArea.top) / workH,
        ).clamped()
    }

    /** Moves a custom normalized rect by `(dxFrac, dyFrac)` without leaving `[0..1]`. */
    fun moveCustomRect(rect: NormalizedRect, dxFrac: Float, dyFrac: Float): NormalizedRect {
        val safe = rect.clamped()
        val w = safe.width
        val h = safe.height
        val newLeft = (safe.left + dxFrac).coerceIn(0f, (1f - w).coerceAtLeast(0f))
        val newTop = (safe.top + dyFrac).coerceIn(0f, (1f - h).coerceAtLeast(0f))
        return NormalizedRect(
            left = newLeft,
            top = newTop,
            right = (newLeft + w).coerceAtMost(1f),
            bottom = (newTop + h).coerceAtMost(1f),
        )
    }

    /** Resizes the right/bottom edges of a custom normalized rect, clamped strictly inside `[0..1]`. */
    fun resizeCustomRect(
        rect: NormalizedRect,
        dRightFrac: Float,
        dBottomFrac: Float,
        minFraction: Float = MIN_CUSTOM_FRACTION,
    ): NormalizedRect {
        val safe = rect.clamped(minFraction)
        val newRight = (safe.right + dRightFrac).coerceIn(safe.left + minFraction, 1f)
        val newBottom = (safe.bottom + dBottomFrac).coerceIn(safe.top + minFraction, 1f)
        return NormalizedRect(safe.left, safe.top, newRight, newBottom)
    }

    /** Updates custom bounds from explicit percentages (0..100) in the fine-tune dialog. */
    fun fromPercentages(leftPct: Int, topPct: Int, widthPct: Int, heightPct: Int): NormalizedRect {
        val minPct = (MIN_CUSTOM_FRACTION * 100f).roundToInt()
        val w = widthPct.coerceIn(minPct, 100)
        val h = heightPct.coerceIn(minPct, 100)
        val l = leftPct.coerceIn(0, 100 - w)
        val t = topPct.coerceIn(0, 100 - h)
        return NormalizedRect(
            left = l / 100f,
            top = t / 100f,
            right = (l + w) / 100f,
            bottom = (t + h) / 100f,
        ).clamped()
    }

    fun targetWindowingMode(layoutType: WindowLayoutType, targetDisplayKind: DisplayKind): Int {
        // On Samsung DeX / external desktop displays, freeform keeps windows properly tiled inside the work area
        // without hiding the DeX taskbar even for Fullscreen (which fills 100% of the work area).
        // On phone display, Fullscreen uses standard fullscreen mode; multi-window layouts request freeform.
        return if (layoutType == WindowLayoutType.FULLSCREEN && targetDisplayKind == DisplayKind.PHONE) {
            WINDOWING_MODE_FULLSCREEN
        } else {
            WINDOWING_MODE_FREEFORM
        }
    }
}
