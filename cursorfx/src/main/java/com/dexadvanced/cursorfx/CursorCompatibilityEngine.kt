package com.dexadvanced.cursorfx

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * DEV.4 Samsung Compatibility Engine & Automatic Backend Selection Engine.
 *
 * Design principles:
 * - Zero hardcoded device allowlists as the sole mechanism; every capability is evaluated from
 *   actual firmware APIs, Binder descriptors, permissions, and safe read-only probes.
 * - Never claims [CapabilityStatus.SUPPORTED] merely from a reflected method name; reflection-only
 *   signatures are classified as [CapabilityStatus.PARTIALLY_SUPPORTED] until runtime-verified.
 * - Caches per-firmware capability profiles keyed by `Build.FINGERPRINT` and automatically
 *   invalidates on OS / One UI updates.
 * - Never allows a manual backend override to activate a backend whose safety prerequisites fail.
 */
object CursorCompatibilityEngine {
    private const val PREFS_NAME = "cursorfx_compat_cache"
    private const val KEY_PROFILE_JSON = "capability_profile_json"

    enum class CapabilityStatus(val key: String, val enLabel: String, val viLabel: String) {
        SUPPORTED("supported", "Supported", "Hỗ trợ"),
        PARTIALLY_SUPPORTED("partially_supported", "Partially supported", "Hỗ trợ một phần"),
        UNSUPPORTED("unsupported", "Unsupported", "Không hỗ trợ"),
        NOT_TESTED("not_tested", "Not tested", "Chưa kiểm tra"),
        FAILED("failed", "Failed", "Thất bại");

        companion object {
            fun fromKey(key: String?): CapabilityStatus =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: NOT_TESTED
        }
    }

    enum class CursorBackend(val key: String, val enLabel: String, val viLabel: String) {
        FULL_CURSOR_OVERLAY("full_cursor_overlay", "Backend A — Full Cursor Overlay", "Backend A — Full Cursor Overlay"),
        NATIVE_BITMAP_EFFECTS("native_bitmap_effects", "Backend B — Native Bitmap + Effects", "Backend B — Native Bitmap + Hiệu ứng"),
        EFFECTS_ONLY("effects_only", "Backend C — Effects Only", "Backend C — Chỉ hiệu ứng"),
        UNSUPPORTED("unsupported", "Backend D — Unsupported", "Backend D — Không hỗ trợ");

        companion object {
            fun fromKey(key: String?): CursorBackend? =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
        }
    }

    data class DeviceCapabilityProfile(
        val manufacturer: String = "",
        val model: String = "",
        val androidVersion: String = "",
        val sdkInt: Int = 0,
        val oneUiVersion: String = "",
        val buildFingerprint: String = "",
        val shizukuAvailable: Boolean = false,
        val shizukuUid: Int = -1,
        val dexDisplayAvailable: Boolean = false,
        val overlayPermissionGranted: Boolean = false,
        val nativeBitmap: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val logicalCursorPos: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val physicalCursorPos: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val contextualPointerType: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val pointerIconListener: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val multiControlService: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val forceHideCursor: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val overlayWindow: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val watchdog: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val taskbarCoverage: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val multiControlConflict: String = "unknown",
        val probedAtMs: Long = 0L,
        val notes: List<String> = emptyList(),
        val transientFailure: Boolean = false,
        val failureCode: String = "",
    ) {
        fun toJson(): JSONObject {
            val notesArr = JSONArray()
            notes.forEach { notesArr.put(it) }
            return JSONObject()
                .put("manufacturer", manufacturer)
                .put("model", model)
                .put("androidVersion", androidVersion)
                .put("sdkInt", sdkInt)
                .put("oneUiVersion", oneUiVersion)
                .put("buildFingerprint", buildFingerprint)
                .put("shizukuAvailable", shizukuAvailable)
                .put("shizukuUid", shizukuUid)
                .put("dexDisplayAvailable", dexDisplayAvailable)
                .put("overlayPermissionGranted", overlayPermissionGranted)
                .put("nativeBitmap", nativeBitmap.key)
                .put("logicalCursorPos", logicalCursorPos.key)
                .put("physicalCursorPos", physicalCursorPos.key)
                .put("contextualPointerType", contextualPointerType.key)
                .put("pointerIconListener", pointerIconListener.key)
                .put("multiControlService", multiControlService.key)
                .put("forceHideCursor", forceHideCursor.key)
                .put("overlayWindow", overlayWindow.key)
                .put("watchdog", watchdog.key)
                .put("taskbarCoverage", taskbarCoverage.key)
                .put("multiControlConflict", multiControlConflict)
                .put("probedAtMs", probedAtMs)
                .put("notes", notesArr)
        }

        companion object {
            fun fromJson(obj: JSONObject?): DeviceCapabilityProfile? {
                if (obj == null) return null
                val notesList = mutableListOf<String>()
                val arr = obj.optJSONArray("notes")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "")
                        if (s.isNotBlank()) notesList.add(s)
                    }
                }
                return DeviceCapabilityProfile(
                    manufacturer = obj.optString("manufacturer", ""),
                    model = obj.optString("model", ""),
                    androidVersion = obj.optString("androidVersion", ""),
                    sdkInt = obj.optInt("sdkInt", 0),
                    oneUiVersion = obj.optString("oneUiVersion", ""),
                    buildFingerprint = obj.optString("buildFingerprint", ""),
                    shizukuAvailable = obj.optBoolean("shizukuAvailable", false),
                    shizukuUid = obj.optInt("shizukuUid", -1),
                    dexDisplayAvailable = obj.optBoolean("dexDisplayAvailable", false),
                    overlayPermissionGranted = obj.optBoolean("overlayPermissionGranted", false),
                    nativeBitmap = CapabilityStatus.fromKey(obj.optString("nativeBitmap")),
                    logicalCursorPos = CapabilityStatus.fromKey(obj.optString("logicalCursorPos")),
                    physicalCursorPos = CapabilityStatus.fromKey(obj.optString("physicalCursorPos")),
                    contextualPointerType = CapabilityStatus.fromKey(obj.optString("contextualPointerType")),
                    pointerIconListener = CapabilityStatus.fromKey(obj.optString("pointerIconListener")),
                    multiControlService = CapabilityStatus.fromKey(obj.optString("multiControlService")),
                    forceHideCursor = CapabilityStatus.fromKey(obj.optString("forceHideCursor")),
                    overlayWindow = CapabilityStatus.fromKey(obj.optString("overlayWindow")),
                    watchdog = CapabilityStatus.fromKey(obj.optString("watchdog")),
                    taskbarCoverage = CapabilityStatus.fromKey(obj.optString("taskbarCoverage")),
                    multiControlConflict = obj.optString("multiControlConflict", "unknown"),
                    probedAtMs = obj.optLong("probedAtMs", 0L),
                    notes = notesList,
                )
            }
        }
    }

    data class BackendSelection(
        val selected: CursorBackend,
        val recommended: CursorBackend,
        val manualOverrideApplied: Boolean,
        val reason: String,
        val blockedReason: String = "",
        val isTransientFailure: Boolean = false,
    )

    /**
     * Parses the structured JSON returned by `CursorFxUserService.probeCapabilities` into an honest
     * [DeviceCapabilityProfile]. Reflection-only hits are marked [CapabilityStatus.PARTIALLY_SUPPORTED],
     * never [CapabilityStatus.SUPPORTED].
     */
    fun buildProfileFromProbe(
        probeReply: CursorFxPolicy.ServiceReply,
        shizukuAvailable: Boolean,
        dexDisplayAvailable: Boolean,
        overlayPermissionGranted: Boolean,
        fallbackManufacturer: String = "",
        fallbackModel: String = "",
        fallbackAndroid: String = "",
        fallbackSdk: Int = 0,
        fallbackFingerprint: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): DeviceCapabilityProfile {
        val notes = mutableListOf<String>()
        if (!shizukuAvailable) {
            notes.add("Shizuku UID 2000 is not ready; privileged Binder probes cannot run.")
            return DeviceCapabilityProfile(
                manufacturer = fallbackManufacturer,
                model = fallbackModel,
                androidVersion = fallbackAndroid,
                sdkInt = fallbackSdk,
                buildFingerprint = fallbackFingerprint,
                shizukuAvailable = false,
                dexDisplayAvailable = dexDisplayAvailable,
                overlayPermissionGranted = overlayPermissionGranted,
                overlayWindow = if (overlayPermissionGranted) CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                probedAtMs = nowMs,
                notes = notes,
                transientFailure = true,
                failureCode = "SHIZUKU_NOT_READY",
            )
        }

        val json = runCatching { JSONObject(probeReply.detail) }.getOrNull()
        if (json == null || !probeReply.ok) {
            val isSec = probeReply.code.contains("SECURITY", ignoreCase = true)
            val failCode = probeReply.code.ifBlank { if (json == null) "INVALID_PROBE_JSON" else "TRANSIENT_PROBE_FAILED" }
            // Never stamp a firmware as UNSUPPORTED when a probe fails transiently (Binder dead/timeout/IPC error).
            val failStatus = CapabilityStatus.FAILED
            val isTransient = !isSec
            notes.add("Probe failed ($failCode, transient=$isTransient): ${probeReply.detail.take(120)}")
            return DeviceCapabilityProfile(
                manufacturer = fallbackManufacturer,
                model = fallbackModel,
                androidVersion = fallbackAndroid,
                sdkInt = fallbackSdk,
                buildFingerprint = fallbackFingerprint,
                shizukuAvailable = true,
                dexDisplayAvailable = dexDisplayAvailable,
                overlayPermissionGranted = overlayPermissionGranted,
                nativeBitmap = failStatus,
                logicalCursorPos = failStatus,
                physicalCursorPos = failStatus,
                contextualPointerType = failStatus,
                pointerIconListener = failStatus,
                multiControlService = failStatus,
                forceHideCursor = failStatus,
                overlayWindow = if (overlayPermissionGranted) CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                watchdog = failStatus,
                taskbarCoverage = CapabilityStatus.NOT_TESTED,
                probedAtMs = nowMs,
                notes = notes,
                transientFailure = isTransient,
                failureCode = failCode,
            )
        }

        val inputAlive = json.optBoolean("inputBinderAlive", false)
        val nativeProbe = json.optString("nativeBitmap", "unsupported")
        val nativeRuntimeOk = json.optBoolean("nativeBitmapRuntimeVerified", false)
        val nativeStatus = when {
            !inputAlive -> CapabilityStatus.FAILED
            nativeRuntimeOk -> CapabilityStatus.SUPPORTED
            nativeProbe == "verified_api" || nativeProbe == "signature_only" -> CapabilityStatus.PARTIALLY_SUPPORTED
            else -> CapabilityStatus.UNSUPPORTED
        }

        val logMethod = json.optBoolean("logicalPosMethod", false)
        val logLive = json.optBoolean("logicalPosLive", false)
        val logicalStatus = when {
            !inputAlive -> CapabilityStatus.FAILED
            logLive -> CapabilityStatus.SUPPORTED
            logMethod -> CapabilityStatus.PARTIALLY_SUPPORTED
            else -> CapabilityStatus.UNSUPPORTED
        }

        val physMethod = json.optBoolean("physicalPosMethod", false)
        val physLive = json.optBoolean("physicalPosLive", false)
        val physicalStatus = when {
            !inputAlive -> CapabilityStatus.FAILED
            physLive -> CapabilityStatus.SUPPORTED
            physMethod -> CapabilityStatus.PARTIALLY_SUPPORTED
            else -> CapabilityStatus.UNSUPPORTED
        }

        val ptrMethod = json.optBoolean("pointerTypeMethod", false)
        val ptrLive = json.optBoolean("pointerTypeLive", false)
        val contextualStatus = when {
            !inputAlive -> CapabilityStatus.FAILED
            ptrLive -> CapabilityStatus.SUPPORTED
            ptrMethod -> CapabilityStatus.PARTIALLY_SUPPORTED
            else -> CapabilityStatus.UNSUPPORTED
        }

        val listenerMethod = json.optBoolean("listenerMethod", false)
        val listenerActive = json.optBoolean("listenerActive", false)
        val listenerCallbacks = json.optLong("listenerCallbacks", 0L)
        val listenerStatus = when {
            !inputAlive -> CapabilityStatus.FAILED
            listenerActive && listenerCallbacks > 0L -> CapabilityStatus.SUPPORTED
            listenerMethod -> CapabilityStatus.PARTIALLY_SUPPORTED
            else -> CapabilityStatus.UNSUPPORTED
        }

        val mcServiceAlive = json.optBoolean("multiControlService", false)
        val mcDescOk = json.optBoolean("multiControlDescriptorOk", false)
        val mcStatus = when {
            mcServiceAlive && mcDescOk -> CapabilityStatus.SUPPORTED
            mcServiceAlive -> CapabilityStatus.PARTIALLY_SUPPORTED
            else -> CapabilityStatus.UNSUPPORTED
        }

        val forceHideMethod = json.optBoolean("forceHideMethod", false)
        val forceHideRuntime = json.optBoolean("forceHideRuntimeVerified", false)
        val forceHideStatus = when {
            mcServiceAlive && mcDescOk && forceHideMethod && forceHideRuntime -> CapabilityStatus.SUPPORTED
            mcServiceAlive && mcDescOk && forceHideMethod -> CapabilityStatus.PARTIALLY_SUPPORTED
            else -> CapabilityStatus.UNSUPPORTED
        }

        val watchdogStatus = if (json.optBoolean("watchdogSupported", false) && shizukuAvailable) {
            CapabilityStatus.SUPPORTED
        } else {
            CapabilityStatus.UNSUPPORTED
        }

        val overlayStatus = when {
            !overlayPermissionGranted -> CapabilityStatus.UNSUPPORTED
            dexDisplayAvailable -> CapabilityStatus.SUPPORTED
            else -> CapabilityStatus.PARTIALLY_SUPPORTED
        }

        val taskbarStatus = when {
            !overlayPermissionGranted || !dexDisplayAvailable -> CapabilityStatus.NOT_TESTED
            forceHideStatus == CapabilityStatus.SUPPORTED || forceHideStatus == CapabilityStatus.PARTIALLY_SUPPORTED ->
                CapabilityStatus.PARTIALLY_SUPPORTED // Full-display insets + Auto System Region Native Fallback
            else -> CapabilityStatus.UNSUPPORTED
        }

        val conflict = json.optString("multiControlConflict", "unknown")
        if (forceHideStatus == CapabilityStatus.PARTIALLY_SUPPORTED) {
            notes.add("IMultiControlManager.forceHideCursor(boolean) signature & descriptor matched; run timed hide test or Full Overlay to runtime-verify.")
        }
        if (logicalStatus == CapabilityStatus.PARTIALLY_SUPPORTED && !dexDisplayAvailable) {
            notes.add("Connect Samsung DeX with a mouse active to live-verify cursor position readback.")
        }
        if (conflict.startsWith("ACTIVE", ignoreCase = true)) {
            notes.add("Samsung Multi Control appears active ($conflict); Full Overlay native hide paused to avoid conflict.")
        }

        return DeviceCapabilityProfile(
            manufacturer = json.optString("manufacturer", fallbackManufacturer),
            model = json.optString("model", fallbackModel),
            androidVersion = json.optString("android", fallbackAndroid),
            sdkInt = json.optInt("sdk", fallbackSdk),
            oneUiVersion = json.optString("oneui", ""),
            buildFingerprint = json.optString("fingerprint", fallbackFingerprint),
            shizukuAvailable = true,
            shizukuUid = json.optInt("uid", -1),
            dexDisplayAvailable = dexDisplayAvailable,
            overlayPermissionGranted = overlayPermissionGranted,
            nativeBitmap = nativeStatus,
            logicalCursorPos = logicalStatus,
            physicalCursorPos = physicalStatus,
            contextualPointerType = contextualStatus,
            pointerIconListener = listenerStatus,
            multiControlService = mcStatus,
            forceHideCursor = forceHideStatus,
            overlayWindow = overlayStatus,
            watchdog = watchdogStatus,
            taskbarCoverage = taskbarStatus,
            multiControlConflict = conflict,
            probedAtMs = nowMs,
            notes = notes,
            transientFailure = !inputAlive,
            failureCode = if (!inputAlive) "INPUT_BINDER_NOT_ALIVE" else "",
        )
    }

    /** Checks whether [backend] satisfies all hard safety prerequisites for [profile]. */
    fun checkBackendSafety(profile: DeviceCapabilityProfile, backend: CursorBackend): String? {
        return when (backend) {
            CursorBackend.FULL_CURSOR_OVERLAY -> {
                if (!profile.shizukuAvailable) return "Shizuku UID 2000 is not active."
                if (!profile.dexDisplayAvailable) return "Samsung DeX external display is not connected."
                if (!profile.overlayPermissionGranted) return "Overlay permission (SYSTEM_ALERT_WINDOW) is not granted."
                val posOk = profile.logicalCursorPos == CapabilityStatus.SUPPORTED ||
                    profile.physicalCursorPos == CapabilityStatus.SUPPORTED ||
                    profile.logicalCursorPos == CapabilityStatus.PARTIALLY_SUPPORTED ||
                    profile.physicalCursorPos == CapabilityStatus.PARTIALLY_SUPPORTED
                if (!posOk) {
                    return if (profile.transientFailure || profile.logicalCursorPos == CapabilityStatus.FAILED) {
                        "Cursor position API is temporarily unavailable (${profile.failureCode.ifBlank { "Binder/IPC error" }})."
                    } else {
                        "Cursor position API (logical/physical) is unsupported on this firmware."
                    }
                }
                val hideOk = profile.forceHideCursor == CapabilityStatus.SUPPORTED ||
                    profile.forceHideCursor == CapabilityStatus.PARTIALLY_SUPPORTED
                if (!hideOk) return "MultiControl forceHideCursor(boolean) is unavailable on this firmware."
                if (profile.watchdog != CapabilityStatus.SUPPORTED) return "Shizuku lease watchdog is unavailable."
                val ctxOk = profile.contextualPointerType == CapabilityStatus.SUPPORTED ||
                    profile.contextualPointerType == CapabilityStatus.PARTIALLY_SUPPORTED
                if (!ctxOk) {
                    return if (profile.transientFailure || profile.contextualPointerType == CapabilityStatus.FAILED) {
                        "Contextual Pointer Type API is temporarily unavailable."
                    } else {
                        "Contextual Pointer Type API is unsupported."
                    }
                }
                if (profile.multiControlConflict.startsWith("ACTIVE", ignoreCase = true)) {
                    return "Samsung Multi Control is currently active (${profile.multiControlConflict})."
                }
                null
            }
            CursorBackend.NATIVE_BITMAP_EFFECTS -> {
                if (!profile.shizukuAvailable) return "Shizuku UID 2000 is not active."
                val natOk = profile.nativeBitmap == CapabilityStatus.SUPPORTED ||
                    profile.nativeBitmap == CapabilityStatus.PARTIALLY_SUPPORTED
                if (!natOk) {
                    return if (profile.transientFailure || profile.nativeBitmap == CapabilityStatus.FAILED) {
                        val reason = profile.failureCode.ifBlank { "Binder/IPC error" }
                        "Native Bitmap PointerIcon API is temporarily unavailable ($reason)."
                    } else {
                        "Native Bitmap PointerIcon API is unsupported on this firmware."
                    }
                }
                null
            }
            CursorBackend.EFFECTS_ONLY -> {
                if (!profile.shizukuAvailable) return "Shizuku UID 2000 is not active."
                if (!profile.dexDisplayAvailable) return "Samsung DeX external display is not connected."
                if (!profile.overlayPermissionGranted) return "Overlay permission (SYSTEM_ALERT_WINDOW) is not granted."
                val posOk = profile.logicalCursorPos == CapabilityStatus.SUPPORTED ||
                    profile.physicalCursorPos == CapabilityStatus.SUPPORTED ||
                    profile.logicalCursorPos == CapabilityStatus.PARTIALLY_SUPPORTED
                if (!posOk) {
                    return if (profile.transientFailure || profile.logicalCursorPos == CapabilityStatus.FAILED) {
                        "Cursor position API is temporarily unavailable."
                    } else {
                        "Cursor position API is unsupported on this firmware."
                    }
                }
                null
            }
            CursorBackend.UNSUPPORTED -> null
        }
    }

    /**
     * Selects the highest safe backend automatically from [profile], or applies a manual override
     * ONLY if every safety prerequisite for the requested backend passes.
     */
    fun selectBackend(
        profile: DeviceCapabilityProfile,
        manualPreferenceKey: String = "auto",
    ): BackendSelection {
        val fullBlock = checkBackendSafety(profile, CursorBackend.FULL_CURSOR_OVERLAY)
        val nativeBlock = checkBackendSafety(profile, CursorBackend.NATIVE_BITMAP_EFFECTS)
        val effectsBlock = checkBackendSafety(profile, CursorBackend.EFFECTS_ONLY)

        val recommended = when {
            fullBlock == null -> CursorBackend.FULL_CURSOR_OVERLAY
            nativeBlock == null -> CursorBackend.NATIVE_BITMAP_EFFECTS
            effectsBlock == null -> CursorBackend.EFFECTS_ONLY
            else -> CursorBackend.UNSUPPORTED
        }

        val isTransient = recommended == CursorBackend.UNSUPPORTED &&
            (profile.transientFailure || profile.nativeBitmap == CapabilityStatus.FAILED)

        val recommendedReason = when (recommended) {
            CursorBackend.FULL_CURSOR_OVERLAY -> "Full Overlay prerequisites satisfied (coordinates + MultiControl forceHideCursor + watchdog + contextual type)."
            CursorBackend.NATIVE_BITMAP_EFFECTS -> "Native Bitmap available; Full Overlay unavailable ($fullBlock)."
            CursorBackend.EFFECTS_ONLY -> "Overlay + coordinates available; native/MultiControl cursor APIs unavailable ($nativeBlock)."
            CursorBackend.UNSUPPORTED -> if (isTransient) {
                "Cursor APIs are temporarily unavailable ($nativeBlock)."
            } else {
                "Required cursor APIs unavailable ($nativeBlock)."
            }
        }

        val requested = if (manualPreferenceKey.equals("auto", ignoreCase = true)) {
            null
        } else {
            CursorBackend.fromKey(manualPreferenceKey)
        }

        if (requested == null) {
            return BackendSelection(
                selected = recommended,
                recommended = recommended,
                manualOverrideApplied = false,
                reason = recommendedReason,
                isTransientFailure = isTransient,
            )
        }

        val overrideBlock = checkBackendSafety(profile, requested)
        return if (overrideBlock == null) {
            BackendSelection(
                selected = requested,
                recommended = recommended,
                manualOverrideApplied = true,
                reason = "Manual override active (${requested.enLabel}); all safety checks passed.",
            )
        } else {
            BackendSelection(
                selected = recommended,
                recommended = recommended,
                manualOverrideApplied = false,
                reason = recommendedReason,
                blockedReason = "Manual override to ${requested.enLabel} blocked: $overrideBlock",
                isTransientFailure = isTransient,
            )
        }
    }

    /**
     * Prevents a transient probe/Binder error from overwriting an already verified compatible
     * capability profile for the same `Build.FINGERPRINT`.
     * Never used to bypass safety checks on the live [selectBackend] call.
     */
    fun shouldOverwriteCachedProfile(
        existing: DeviceCapabilityProfile?,
        candidate: DeviceCapabilityProfile,
    ): Boolean {
        if (candidate.buildFingerprint.isBlank()) return false
        if (existing != null && existing.buildFingerprint == candidate.buildFingerprint) {
            val existingVerified = existing.nativeBitmap == CapabilityStatus.SUPPORTED ||
                existing.nativeBitmap == CapabilityStatus.PARTIALLY_SUPPORTED
            val candidateFailed = candidate.transientFailure || candidate.nativeBitmap == CapabilityStatus.FAILED
            if (existingVerified && candidateFailed) return false
        }
        return true
    }

    /**
     * Loads cached firmware capability profile ONLY if `buildFingerprint` matches the current OS build.
     * Automatically invalidates on firmware/One UI updates.
     */
    fun loadCachedIfMatchingFingerprint(
        context: Context,
        currentFingerprint: String = Build.FINGERPRINT,
    ): DeviceCapabilityProfile? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PROFILE_JSON, null) ?: return null
        val parsed = runCatching { DeviceCapabilityProfile.fromJson(JSONObject(raw)) }.getOrNull() ?: return null
        if (parsed.buildFingerprint.isBlank() || parsed.buildFingerprint != currentFingerprint) {
            prefs.edit().remove(KEY_PROFILE_JSON).apply()
            return null
        }
        return parsed
    }

    fun saveCached(context: Context, profile: DeviceCapabilityProfile) {
        if (profile.buildFingerprint.isBlank()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROFILE_JSON, profile.toJson().toString())
            .apply()
    }

    fun isCacheValidForFingerprint(cached: DeviceCapabilityProfile?, currentFingerprint: String): Boolean {
        if (cached == null || cached.buildFingerprint.isBlank()) return false
        return cached.buildFingerprint == currentFingerprint
    }

    fun formatDiagnosticsReport(
        profile: DeviceCapabilityProfile,
        selection: BackendSelection,
    ): String = buildString {
        appendLine("=== Device Compatibility Profile (DEV.4) ===")
        appendLine("device=${profile.manufacturer} ${profile.model}")
        appendLine("os=Android ${profile.androidVersion} (SDK ${profile.sdkInt}) OneUI=${profile.oneUiVersion.ifBlank { "unknown" }}")
        appendLine("shizuku=${profile.shizukuAvailable} uid=${profile.shizukuUid} dex=${profile.dexDisplayAvailable} overlayPerm=${profile.overlayPermissionGranted}")
        appendLine("backend.selected=${selection.selected.key} recommended=${selection.recommended.key} manual=${selection.manualOverrideApplied}")
        appendLine("backend.reason=${selection.reason}")
        if (selection.blockedReason.isNotBlank()) appendLine("backend.blocked=${selection.blockedReason}")
        appendLine("cap.nativeBitmap=${profile.nativeBitmap.enLabel}")
        appendLine("cap.logicalCursorPos=${profile.logicalCursorPos.enLabel}")
        appendLine("cap.physicalCursorPos=${profile.physicalCursorPos.enLabel}")
        appendLine("cap.contextualType=${profile.contextualPointerType.enLabel}")
        appendLine("cap.pointerListener=${profile.pointerIconListener.enLabel}")
        appendLine("cap.multiControl=${profile.multiControlService.enLabel} (conflict=${profile.multiControlConflict})")
        appendLine("cap.forceHideCursor=${profile.forceHideCursor.enLabel}")
        appendLine("cap.overlayWindow=${profile.overlayWindow.enLabel}")
        appendLine("cap.taskbarCoverage=${profile.taskbarCoverage.enLabel}")
        appendLine("cap.watchdog=${profile.watchdog.enLabel}")
        if (profile.notes.isNotEmpty()) {
            appendLine("notes:")
            profile.notes.forEach { appendLine("  - $it") }
        }
    }.trimEnd()
}
