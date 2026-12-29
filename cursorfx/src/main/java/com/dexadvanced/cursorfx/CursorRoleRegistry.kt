package com.dexadvanced.cursorfx

/**
 * Extensible contextual pointer role registry mapping Android standard PointerIcon type IDs
 * and Samsung One UI OEM pointer type IDs (`10100..10127`) to [CursorRole].
 *
 * Design guarantees:
 * - Respects hidden cursor types (`0 = TYPE_NULL`, `10119 = Samsung transparent`).
 * - Does not blindly assume `-1 (TYPE_CUSTOM)` is always `NORMAL`.
 * - Does not hardcode unverified Samsung OEM resize/variant directions; exposes them for
 *   live inspection and manual user overrides with safe fallback.
 */
object CursorRoleRegistry {
    const val TYPE_CUSTOM = -1
    const val TYPE_NULL = 0
    const val TYPE_NOT_SPECIFIED = 1

    const val TYPE_ARROW = 1000
    const val TYPE_CONTEXT_MENU = 1001
    const val TYPE_HAND = 1002
    const val TYPE_HELP = 1003
    const val TYPE_WAIT = 1004
    const val TYPE_CELL = 1006
    const val TYPE_CROSSHAIR = 1007
    const val TYPE_TEXT = 1008
    const val TYPE_VERTICAL_TEXT = 1009
    const val TYPE_ALIAS = 1010
    const val TYPE_COPY = 1011
    const val TYPE_NO_DROP = 1012
    const val TYPE_ALL_SCROLL = 1013
    const val TYPE_HORIZONTAL_DOUBLE_ARROW = 1014
    const val TYPE_VERTICAL_DOUBLE_ARROW = 1015
    const val TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW = 1016
    const val TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW = 1017
    const val TYPE_ZOOM_IN = 1018
    const val TYPE_ZOOM_OUT = 1019
    const val TYPE_GRAB = 1020
    const val TYPE_GRABBING = 1021
    const val TYPE_HANDWRITING = 1022

    // Samsung OEM PointerIcon IDs
    const val SEM_TYPE_CUSTOM = 10100
    const val SEM_TYPE_DEFAULT = 10101
    const val SEM_TYPE_CURSOR = 10102
    const val SEM_TYPE_MOVE = 10105
    const val SEM_TYPE_MORE = 10110
    const val SEM_TYPE_TRANSPARENT = 10119
    const val SEM_TYPE_DRAWING = 10120
    const val SEM_TYPE_KNOX_DESKTOP_DEFAULT = 10121

    data class OemTypeDescriptor(
        val typeId: Int,
        val name: String,
        val defaultRole: CursorRole?,
        val hideCursor: Boolean = false,
        val directionVerified: Boolean = false,
    )

    sealed interface RoleResolution {
        /** App or Samsung system requested the cursor to be hidden (e.g., TYPE_NULL or 10119). */
        data class Hidden(val rawType: Int, val reason: String) : RoleResolution

        /** Resolved to a concrete [CursorRole]. */
        data class Mapped(
            val rawType: Int,
            val role: CursorRole,
            val source: String,
            val isOem: Boolean = false,
            val isCustomAppIcon: Boolean = false,
            val isUnverifiedOemFallback: Boolean = false,
        ) : RoleResolution
    }

    private val ANDROID_STANDARD_MAP: Map<Int, CursorRole> = mapOf(
        TYPE_ARROW to CursorRole.NORMAL,
        TYPE_CONTEXT_MENU to CursorRole.CONTEXT_MENU,
        TYPE_HAND to CursorRole.LINK,
        TYPE_HELP to CursorRole.HELP,
        TYPE_WAIT to CursorRole.BUSY,
        TYPE_CELL to CursorRole.CELL,
        TYPE_CROSSHAIR to CursorRole.PRECISION,
        TYPE_TEXT to CursorRole.TEXT,
        TYPE_VERTICAL_TEXT to CursorRole.VERTICAL_TEXT,
        TYPE_ALIAS to CursorRole.ALIAS,
        TYPE_COPY to CursorRole.COPY,
        TYPE_NO_DROP to CursorRole.UNAVAILABLE,
        TYPE_ALL_SCROLL to CursorRole.MOVE,
        TYPE_HORIZONTAL_DOUBLE_ARROW to CursorRole.RESIZE_EW,
        TYPE_VERTICAL_DOUBLE_ARROW to CursorRole.RESIZE_NS,
        TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW to CursorRole.RESIZE_NESW,
        TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW to CursorRole.RESIZE_NWSE,
        TYPE_ZOOM_IN to CursorRole.ZOOM_IN,
        TYPE_ZOOM_OUT to CursorRole.ZOOM_OUT,
        TYPE_GRAB to CursorRole.GRAB,
        TYPE_GRABBING to CursorRole.GRABBING,
        TYPE_HANDWRITING to CursorRole.HANDWRITING,
    )

    val SAMSUNG_OEM_CATALOG: List<OemTypeDescriptor> = listOf(
        OemTypeDescriptor(10100, "Samsung Custom (10100)", null, directionVerified = false),
        OemTypeDescriptor(10101, "Samsung Default (10101)", CursorRole.NORMAL, directionVerified = true),
        OemTypeDescriptor(10102, "Samsung Cursor (10102)", CursorRole.NORMAL, directionVerified = true),
        OemTypeDescriptor(10103, "Samsung Split A (10103)", null, directionVerified = false),
        OemTypeDescriptor(10104, "Samsung Split B (10104)", null, directionVerified = false),
        OemTypeDescriptor(10105, "Samsung Move (10105)", CursorRole.MOVE, directionVerified = true),
        OemTypeDescriptor(10106, "Samsung Resize A (10106)", null, directionVerified = false),
        OemTypeDescriptor(10107, "Samsung Resize B (10107)", null, directionVerified = false),
        OemTypeDescriptor(10108, "Samsung Resize C (10108)", null, directionVerified = false),
        OemTypeDescriptor(10109, "Samsung Resize D (10109)", null, directionVerified = false),
        OemTypeDescriptor(10110, "Samsung More (10110)", null, directionVerified = false),
        OemTypeDescriptor(10111, "Samsung Pointer Variant (10111)", null, directionVerified = false),
        OemTypeDescriptor(10112, "Samsung Pointer Variant (10112)", null, directionVerified = false),
        OemTypeDescriptor(10113, "Samsung Pointer Variant (10113)", null, directionVerified = false),
        OemTypeDescriptor(10114, "Samsung Pointer Variant (10114)", null, directionVerified = false),
        OemTypeDescriptor(10115, "Samsung Pointer Variant (10115)", null, directionVerified = false),
        OemTypeDescriptor(10116, "Samsung Pointer Variant (10116)", null, directionVerified = false),
        OemTypeDescriptor(10117, "Samsung Pointer Variant (10117)", null, directionVerified = false),
        OemTypeDescriptor(10118, "Samsung Pointer Variant (10118)", null, directionVerified = false),
        OemTypeDescriptor(10119, "Samsung Transparent (10119)", null, hideCursor = true, directionVerified = true),
        OemTypeDescriptor(10120, "Samsung Drawing (10120)", CursorRole.HANDWRITING, directionVerified = true),
        OemTypeDescriptor(10121, "Knox Desktop Default (10121)", CursorRole.NORMAL, directionVerified = true),
        OemTypeDescriptor(10122, "Knox Desktop Resize A (10122)", null, directionVerified = false),
        OemTypeDescriptor(10123, "Knox Desktop Resize B (10123)", null, directionVerified = false),
        OemTypeDescriptor(10124, "Knox Desktop Resize C (10124)", null, directionVerified = false),
        OemTypeDescriptor(10125, "Knox Desktop Resize D (10125)", null, directionVerified = false),
        OemTypeDescriptor(10126, "Knox Desktop Variant A (10126)", null, directionVerified = false),
        OemTypeDescriptor(10127, "Knox Desktop Variant B (10127)", null, directionVerified = false),
    )

    private val SAMSUNG_OEM_BY_ID: Map<Int, OemTypeDescriptor> = SAMSUNG_OEM_CATALOG.associateBy { it.typeId }

    /**
     * Resolves a raw Android or Samsung pointer icon type ID into a [RoleResolution].
     * Manual [oemOverrides] take priority for OEM/custom IDs so users can bind unverified
     * firmware resize IDs cleanly without hardcoding assumptions.
     */
    fun resolve(
        pointerTypeId: Int,
        oemOverrides: Map<Int, CursorRole> = emptyMap(),
        respectTransparentHide: Boolean = true,
    ): RoleResolution {
        // 1. Respect explicit hidden cursor types by default.
        if (pointerTypeId == TYPE_NULL && respectTransparentHide) {
            return RoleResolution.Hidden(pointerTypeId, "TYPE_NULL")
        }
        if (pointerTypeId == SEM_TYPE_TRANSPARENT && respectTransparentHide) {
            return RoleResolution.Hidden(pointerTypeId, "SAMSUNG_TRANSPARENT_10119")
        }

        // 2. Manual user override for OEM/custom IDs (e.g., 10106..10109, 10122..10125, -1, 10100).
        oemOverrides[pointerTypeId]?.let { overrideRole ->
            return RoleResolution.Mapped(
                rawType = pointerTypeId,
                role = overrideRole,
                source = "manual_override",
                isOem = pointerTypeId in 10100..10199,
                isCustomAppIcon = pointerTypeId == TYPE_CUSTOM || pointerTypeId == SEM_TYPE_CUSTOM,
            )
        }

        // 3. Special Android types.
        if (pointerTypeId == TYPE_NOT_SPECIFIED) {
            return RoleResolution.Mapped(
                rawType = pointerTypeId,
                role = CursorRole.NORMAL,
                source = "not_specified_fallback",
            )
        }
        if (pointerTypeId == TYPE_CUSTOM) {
            return RoleResolution.Mapped(
                rawType = pointerTypeId,
                role = CursorRole.NORMAL,
                source = "custom_pointer_fallback",
                isCustomAppIcon = true,
            )
        }

        // 4. Standard Android PointerIcon types (1000..1022).
        ANDROID_STANDARD_MAP[pointerTypeId]?.let { role ->
            return RoleResolution.Mapped(
                rawType = pointerTypeId,
                role = role,
                source = "android_standard",
            )
        }

        // 5. Samsung OEM PointerIcon catalog (10100..10127).
        SAMSUNG_OEM_BY_ID[pointerTypeId]?.let { oem ->
            if (oem.hideCursor && respectTransparentHide) {
                return RoleResolution.Hidden(pointerTypeId, oem.name)
            }
            if (oem.defaultRole != null && oem.directionVerified) {
                return RoleResolution.Mapped(
                    rawType = pointerTypeId,
                    role = oem.defaultRole,
                    source = "samsung_oem_verified",
                    isOem = true,
                )
            }
            // Unverified OEM shape/resize direction: fallback cleanly to NORMAL without guessing direction.
            return RoleResolution.Mapped(
                rawType = pointerTypeId,
                role = CursorRole.NORMAL,
                source = "samsung_oem_unverified_fallback",
                isOem = true,
                isCustomAppIcon = pointerTypeId == SEM_TYPE_CUSTOM,
                isUnverifiedOemFallback = true,
            )
        }

        return RoleResolution.Mapped(
            rawType = pointerTypeId,
            role = CursorRole.NORMAL,
            source = "unknown_fallback",
            isOem = pointerTypeId >= 10000,
            isUnverifiedOemFallback = pointerTypeId >= 10000,
        )
    }

    /** Returns all known Android + verified Samsung Pointer Type IDs that map to [role]. */
    fun pointerTypeIdsForRole(role: CursorRole, oemOverrides: Map<Int, CursorRole> = emptyMap()): List<Int> {
        val ids = linkedSetOf<Int>()
        ANDROID_STANDARD_MAP.forEach { (id, r) -> if (r == role) ids.add(id) }
        SAMSUNG_OEM_CATALOG.forEach { oem ->
            if (oem.directionVerified && oem.defaultRole == role) ids.add(oem.typeId)
        }
        oemOverrides.forEach { (id, r) -> if (r == role) ids.add(id) }
        return ids.toList().sorted()
    }

    /** Human-readable description of any Android or Samsung Pointer Type ID for Diagnostics. */
    fun describePointerType(typeId: Int): String = when (typeId) {
        TYPE_CUSTOM -> "TYPE_CUSTOM (-1)"
        TYPE_NULL -> "TYPE_NULL (0 · hidden)"
        TYPE_NOT_SPECIFIED -> "TYPE_NOT_SPECIFIED (1)"
        else -> {
            ANDROID_STANDARD_MAP[typeId]?.let { "${it.enLabel} ($typeId)" }
                ?: SAMSUNG_OEM_BY_ID[typeId]?.name
                ?: "Unknown ($typeId)"
        }
    }
}
