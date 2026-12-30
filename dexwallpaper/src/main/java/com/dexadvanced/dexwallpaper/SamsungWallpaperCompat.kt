package com.dexadvanced.dexwallpaper

import android.os.Bundle
import android.os.IBinder
import java.lang.reflect.Method

/** Outcome classification for Samsung hidden WallpaperManager Binder API calls. */
enum class ApiCallStatus(val wire: String) {
    OK("ok"),
    API_MISSING("api_missing"),
    CALL_ERROR("call_error");

    companion object {
        fun fromWire(value: String?): ApiCallStatus? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/** Structured diagnostic result distinguishing API absence, invocation failure, and genuine return values. */
data class ApiCallResult<out T>(
    val status: ApiCallStatus,
    val value: T? = null,
    val signature: String = "none",
    val error: String = "",
    val availableSignatures: List<String> = emptyList(),
) {
    val isOk: Boolean get() = status == ApiCallStatus.OK
    val isApiMissing: Boolean get() = status == ApiCallStatus.API_MISSING
    val isCallError: Boolean get() = status == ApiCallStatus.CALL_ERROR

    fun toDiagnosticString(): String = when (status) {
        ApiCallStatus.OK -> "ok($signature)=$value"
        ApiCallStatus.API_MISSING -> {
            val avail = if (availableSignatures.isEmpty()) "none" else availableSignatures.joinToString(";")
            "api_missing($signature,avail=$avail)"
        }
        ApiCallStatus.CALL_ERROR -> "call_error($signature,$error)"
    }
}

/** Snapshot of IWallpaperManager API signatures discovered dynamically on the current device firmware. */
data class WallpaperApiProfile(
    val semGetWallpaperTypeSig: String,
    val setVideoWallpaperSig: String,
    val setVideoWallpaperSupported: Boolean,
    val setVideoWallpaperDetail: String,
    val clearWallpaperSig: String,
    val clearWallpaperSupported: Boolean,
    val getVideoFilePathSig: String,
    val semGetWallpaperComponentSig: String,
    val getDisplayIdSig: String,
    val isDesktopModeSig: String,
) {
    fun toCompactSummary(): String =
        "type=$semGetWallpaperTypeSig,setVideo=$setVideoWallpaperSig,clear=$clearWallpaperSig," +
            "vidPath=$getVideoFilePathSig,comp=$semGetWallpaperComponentSig,dispId=$getDisplayIdSig,dexMode=$isDesktopModeSig"
}

/**
 * Centralized compatibility layer for Samsung `IWallpaperManager` hidden Binder APIs.
 *
 * Guarantees:
 * - Dynamically inspects method names, parameter counts, and exact parameter types instead of assuming
 *   a fixed One UI version layout.
 * - Prefers `semGetWallpaperType(int which)` when present and supports `semGetWallpaperType(int which, int userId)`
 *   when provided by the firmware.
 * - Validates full parameter types and order for `setVideoWallpaper` and `clearWallpaper`; never guesses
 *   unverified overloads and never hardcodes Binder transaction codes.
 * - Restricts mutating operations (`setVideoWallpaper`, `clearDexWallpaper`) strictly to DeX (`which=9`)
 *   so phone wallpaper (`which=5`) is never touched.
 */
object SamsungWallpaperCompat {
    const val WHICH_PHONE_SYSTEM = 5 // FLAG_SYSTEM (1) | SEM_FLAG_PHONE (4)
    const val WHICH_DEX_SYSTEM = 9   // FLAG_SYSTEM (1) | SEM_FLAG_DEX (8)
    const val WALLPAPER_TYPE_IMAGE = 0
    const val WALLPAPER_TYPE_LIVE = 7
    const val WALLPAPER_TYPE_VIDEO = 8
    const val CALLING_PACKAGE_SHELL = "com.android.shell"
    const val DEFAULT_USER_ID = 0

    private val VERIFIED_SET_VIDEO_PARAMS: Array<Class<*>> = arrayOf(
        String::class.java,              // videoFilePath
        String::class.java,              // themePackage
        String::class.java,              // videoFileName
        String::class.java,              // callingPackage
        Int::class.javaPrimitiveType!!,  // userId
        Int::class.javaPrimitiveType!!,  // which
        Boolean::class.javaPrimitiveType!!, // allowBackup
        Bundle::class.java,              // extras
    )

    private val VERIFIED_CLEAR_PARAMS: Array<Class<*>> = arrayOf(
        String::class.java,              // callingPackage
        Int::class.javaPrimitiveType!!,  // which
        Int::class.javaPrimitiveType!!,  // userId
    )

    fun resolveIWallpaperManager(): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "wallpaper") as? IBinder ?: return null
        Class.forName("android.app.IWallpaperManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
    }.getOrNull()

    fun formatSignature(method: Method): String =
        "${method.name}(${method.parameterTypes.joinToString(",") { it.simpleName }})->${method.returnType.simpleName}"

    fun listMethodSignatures(target: Any, methodName: String): List<String> =
        target.javaClass.methods
            .filter { it.name == methodName }
            .map { formatSignature(it) }
            .distinct()
            .sorted()

    private fun findExactMethod(target: Any, methodName: String, vararg paramTypes: Class<*>): Method? =
        target.javaClass.methods.firstOrNull { method ->
            method.name == methodName && method.parameterTypes.contentEquals(paramTypes)
        }

    private fun isIntReturnType(type: Class<*>): Boolean =
        type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType

    private fun isBooleanReturnType(type: Class<*>): Boolean =
        type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType

    fun detectCapabilities(wm: Any): WallpaperApiProfile {
        val type1 = findExactMethod(wm, "semGetWallpaperType", Int::class.javaPrimitiveType!!)
            ?.takeIf { isIntReturnType(it.returnType) }
        val type2 = findExactMethod(wm, "semGetWallpaperType", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
            ?.takeIf { isIntReturnType(it.returnType) }
        val typeSig = when {
            type1 != null && type2 != null -> "1arg+2arg(prefer:1arg)"
            type1 != null -> "1arg(int)"
            type2 != null -> "2arg(int,int)"
            else -> "missing"
        }

        val setVideo = findExactMethod(wm, "setVideoWallpaper", *VERIFIED_SET_VIDEO_PARAMS)
        val setVideoAll = listMethodSignatures(wm, "setVideoWallpaper")
        val setVideoSig = when {
            setVideo != null -> "verified-8arg"
            setVideoAll.isNotEmpty() -> "unsupported(${setVideoAll.size})"
            else -> "missing"
        }
        val setVideoDetail = when {
            setVideo != null -> formatSignature(setVideo)
            setVideoAll.isNotEmpty() -> setVideoAll.joinToString(";")
            else -> "none"
        }

        val clear = findExactMethod(wm, "clearWallpaper", *VERIFIED_CLEAR_PARAMS)
        val clearAll = listMethodSignatures(wm, "clearWallpaper")
        val clearSig = when {
            clear != null -> "3arg(String,int,int)"
            clearAll.isNotEmpty() -> "unsupported(${clearAll.size})"
            else -> "missing"
        }

        val vidPath = findExactMethod(wm, "getVideoFilePath", Int::class.javaPrimitiveType!!)
        val vidPathSig = if (vidPath != null) "1arg(int)" else "missing"

        val comp2 = findExactMethod(wm, "semGetWallpaperComponent", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        val comp1 = findExactMethod(wm, "semGetWallpaperComponent", Int::class.javaPrimitiveType!!)
        val compSig = when {
            comp2 != null -> "2arg(int,int)"
            comp1 != null -> "1arg(int)"
            else -> "missing"
        }

        val dispId = findExactMethod(wm, "getDisplayId", Int::class.javaPrimitiveType!!)
        val dispIdSig = if (dispId != null) "1arg(int)" else "missing"

        val dexMode = findExactMethod(wm, "isDesktopMode")
        val dexModeSig = if (dexMode != null) "0arg" else "missing"

        return WallpaperApiProfile(
            semGetWallpaperTypeSig = typeSig,
            setVideoWallpaperSig = setVideoSig,
            setVideoWallpaperSupported = setVideo != null,
            setVideoWallpaperDetail = setVideoDetail,
            clearWallpaperSig = clearSig,
            clearWallpaperSupported = clear != null,
            getVideoFilePathSig = vidPathSig,
            semGetWallpaperComponentSig = compSig,
            getDisplayIdSig = dispIdSig,
            isDesktopModeSig = dexModeSig,
        )
    }

    fun hasSupportedSetVideoWallpaper(wm: Any): Boolean =
        findExactMethod(wm, "setVideoWallpaper", *VERIFIED_SET_VIDEO_PARAMS) != null

    fun hasSupportedClearWallpaper(wm: Any): Boolean =
        findExactMethod(wm, "clearWallpaper", *VERIFIED_CLEAR_PARAMS) != null

    /**
     * Reads Samsung wallpaper type for [which].
     * Automatically detects and prefers the 1-arg `semGetWallpaperType(int which)` signature
     * (One UI 6.1 / 7.0 / 8.0) and falls back to 2-arg `semGetWallpaperType(int which, int userId)`
     * (One UI 9.0) when provided by the firmware.
     */
    fun semGetWallpaperType(
        wm: Any,
        which: Int,
        userId: Int = DEFAULT_USER_ID,
    ): ApiCallResult<Int> {
        val available = listMethodSignatures(wm, "semGetWallpaperType")
        val oneArg = findExactMethod(wm, "semGetWallpaperType", Int::class.javaPrimitiveType!!)
            ?.takeIf { isIntReturnType(it.returnType) }
        val twoArg = findExactMethod(wm, "semGetWallpaperType", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
            ?.takeIf { isIntReturnType(it.returnType) }

        val (method, args) = when {
            oneArg != null -> oneArg to arrayOf<Any>(which)
            twoArg != null -> twoArg to arrayOf<Any>(which, userId)
            else -> return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "none",
                error = "semGetWallpaperType(int) and semGetWallpaperType(int,int) not found",
                availableSignatures = available,
            )
        }

        val sig = formatSignature(method)
        return try {
            val raw = method.invoke(wm, *args)
            val intVal = (raw as? Number)?.toInt()
            if (intVal != null) {
                ApiCallResult(
                    status = ApiCallStatus.OK,
                    value = intVal,
                    signature = sig,
                    availableSignatures = available,
                )
            } else {
                ApiCallResult(
                    status = ApiCallStatus.CALL_ERROR,
                    signature = sig,
                    error = "UnexpectedReturnType(${raw?.javaClass?.simpleName ?: "null"})",
                    availableSignatures = available,
                )
            }
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(
                status = ApiCallStatus.CALL_ERROR,
                signature = sig,
                error = "${cause.javaClass.simpleName}: ${cause.message}",
                availableSignatures = available,
            )
        }
    }

    fun getVideoFilePath(wm: Any, which: Int = WHICH_DEX_SYSTEM): ApiCallResult<String?> {
        val available = listMethodSignatures(wm, "getVideoFilePath")
        val method = findExactMethod(wm, "getVideoFilePath", Int::class.javaPrimitiveType!!)
            ?.takeIf { it.returnType == String::class.java }
            ?: return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "none",
                error = "getVideoFilePath(int) not found",
                availableSignatures = available,
            )
        val sig = formatSignature(method)
        return try {
            val res = method.invoke(wm, which) as? String
            ApiCallResult(
                status = ApiCallStatus.OK,
                value = res,
                signature = sig,
                availableSignatures = available,
            )
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(
                status = ApiCallStatus.CALL_ERROR,
                signature = sig,
                error = "${cause.javaClass.simpleName}: ${cause.message}",
                availableSignatures = available,
            )
        }
    }

    fun semGetWallpaperComponent(
        wm: Any,
        which: Int,
        userId: Int = DEFAULT_USER_ID,
    ): ApiCallResult<String?> {
        val available = listMethodSignatures(wm, "semGetWallpaperComponent")
        val twoArg = findExactMethod(wm, "semGetWallpaperComponent", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        val oneArg = findExactMethod(wm, "semGetWallpaperComponent", Int::class.javaPrimitiveType!!)
        val (method, args) = when {
            twoArg != null -> twoArg to arrayOf<Any>(which, userId)
            oneArg != null -> oneArg to arrayOf<Any>(which)
            else -> return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "none",
                error = "semGetWallpaperComponent not found",
                availableSignatures = available,
            )
        }
        val sig = formatSignature(method)
        return try {
            val res = method.invoke(wm, *args)?.toString()
            ApiCallResult(
                status = ApiCallStatus.OK,
                value = res,
                signature = sig,
                availableSignatures = available,
            )
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(
                status = ApiCallStatus.CALL_ERROR,
                signature = sig,
                error = "${cause.javaClass.simpleName}: ${cause.message}",
                availableSignatures = available,
            )
        }
    }

    /**
     * Applies a Samsung native video wallpaper strictly to the DeX slot (`which = 9`).
     * Validates the exact 8-parameter Binder signature:
     * `(String videoFilePath, String themePackage, String videoFileName, String callingPackage,
     *   int userId, int which, boolean allowBackup, Bundle extras)`.
     */
    fun setVideoWallpaper(
        wm: Any,
        videoFilePath: String,
        themePackage: String?,
        videoFileName: String?,
        callingPackage: String = CALLING_PACKAGE_SHELL,
        userId: Int = DEFAULT_USER_ID,
        which: Int = WHICH_DEX_SYSTEM,
        allowBackup: Boolean = false,
        extras: Bundle? = createDefaultExtras(),
    ): ApiCallResult<Unit> {
        if (which != WHICH_DEX_SYSTEM) {
            return ApiCallResult(
                status = ApiCallStatus.CALL_ERROR,
                signature = "refused",
                error = "Refused non-DeX wallpaper target which=$which",
            )
        }
        val available = listMethodSignatures(wm, "setVideoWallpaper")
        val method = findExactMethod(wm, "setVideoWallpaper", *VERIFIED_SET_VIDEO_PARAMS)
            ?: return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "unsupported",
                error = if (available.isEmpty()) {
                    "setVideoWallpaper not found on IWallpaperManager"
                } else {
                    "Unsupported setVideoWallpaper signature(s): ${available.joinToString(";")}"
                },
                availableSignatures = available,
            )
        val sig = formatSignature(method)
        return try {
            method.invoke(
                wm,
                videoFilePath,
                themePackage,
                videoFileName,
                callingPackage,
                userId,
                which,
                allowBackup,
                extras,
            )
            ApiCallResult(
                status = ApiCallStatus.OK,
                value = Unit,
                signature = sig,
                availableSignatures = available,
            )
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(
                status = ApiCallStatus.CALL_ERROR,
                signature = sig,
                error = "${cause.javaClass.simpleName}: ${cause.message}",
                availableSignatures = available,
            )
        }
    }

    /**
     * Clears strictly the DeX wallpaper slot (`which = 9`) via the verified
     * `clearWallpaper(String callingPackage, int which, int userId)` signature.
     */
    fun clearDexWallpaper(
        wm: Any,
        callingPackage: String = CALLING_PACKAGE_SHELL,
        which: Int = WHICH_DEX_SYSTEM,
        userId: Int = DEFAULT_USER_ID,
    ): ApiCallResult<Unit> {
        if (which != WHICH_DEX_SYSTEM) {
            return ApiCallResult(
                status = ApiCallStatus.CALL_ERROR,
                signature = "refused",
                error = "Refused non-DeX clear target which=$which",
            )
        }
        val available = listMethodSignatures(wm, "clearWallpaper")
        val method = findExactMethod(wm, "clearWallpaper", *VERIFIED_CLEAR_PARAMS)
            ?: return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "unsupported",
                error = if (available.isEmpty()) {
                    "clearWallpaper not found on IWallpaperManager"
                } else {
                    "Unsupported clearWallpaper signature(s): ${available.joinToString(";")}"
                },
                availableSignatures = available,
            )
        val sig = formatSignature(method)
        return try {
            method.invoke(wm, callingPackage, which, userId)
            ApiCallResult(
                status = ApiCallStatus.OK,
                value = Unit,
                signature = sig,
                availableSignatures = available,
            )
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(
                status = ApiCallStatus.CALL_ERROR,
                signature = sig,
                error = "${cause.javaClass.simpleName}: ${cause.message}",
                availableSignatures = available,
            )
        }
    }

    fun isDesktopMode(wm: Any): ApiCallResult<Boolean> = callNoArgBoolean(wm, "isDesktopMode")

    fun isDesktopModeEnabled(wm: Any, which: Int = WHICH_DEX_SYSTEM): ApiCallResult<Boolean> {
        val available = listMethodSignatures(wm, "isDesktopModeEnabled")
        val method = findExactMethod(wm, "isDesktopModeEnabled", Int::class.javaPrimitiveType!!)
            ?.takeIf { isBooleanReturnType(it.returnType) }
            ?: return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "none",
                error = "isDesktopModeEnabled(int) not found",
                availableSignatures = available,
            )
        val sig = formatSignature(method)
        return try {
            val res = method.invoke(wm, which) as? Boolean
            if (res != null) {
                ApiCallResult(ApiCallStatus.OK, res, sig, availableSignatures = available)
            } else {
                ApiCallResult(ApiCallStatus.CALL_ERROR, signature = sig, error = "NullBoolean", availableSignatures = available)
            }
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(ApiCallStatus.CALL_ERROR, signature = sig, error = "${cause.javaClass.simpleName}: ${cause.message}", availableSignatures = available)
        }
    }

    fun getDisplayId(wm: Any, which: Int = WHICH_DEX_SYSTEM): ApiCallResult<Int> {
        val available = listMethodSignatures(wm, "getDisplayId")
        val method = findExactMethod(wm, "getDisplayId", Int::class.javaPrimitiveType!!)
            ?.takeIf { isIntReturnType(it.returnType) }
            ?: return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "none",
                error = "getDisplayId(int) not found",
                availableSignatures = available,
            )
        val sig = formatSignature(method)
        return try {
            val res = (method.invoke(wm, which) as? Number)?.toInt()
            if (res != null) {
                ApiCallResult(ApiCallStatus.OK, res, sig, availableSignatures = available)
            } else {
                ApiCallResult(ApiCallStatus.CALL_ERROR, signature = sig, error = "NullInt", availableSignatures = available)
            }
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(ApiCallStatus.CALL_ERROR, signature = sig, error = "${cause.javaClass.simpleName}: ${cause.message}", availableSignatures = available)
        }
    }

    /** Diagnostic only: arg-less Samsung flag, never sole proof of DeX video wallpaper. */
    fun hasVideoWallpaper(wm: Any): ApiCallResult<Boolean> = callNoArgBoolean(wm, "hasVideoWallpaper")

    /** Diagnostic only: arg-less Samsung flag, never sole proof of DeX video wallpaper. */
    fun isVideoWallpaper(wm: Any): ApiCallResult<Boolean> = callNoArgBoolean(wm, "isVideoWallpaper")

    /** Reads a stable phone wallpaper (`which=5`) fingerprint to verify DeX operations never alter phone wallpaper. */
    fun readPhoneSummary(wm: Any): String {
        val typeRes = semGetWallpaperType(wm, WHICH_PHONE_SYSTEM)
        val compRes = semGetWallpaperComponent(wm, WHICH_PHONE_SYSTEM)
        val typeStr = when (typeRes.status) {
            ApiCallStatus.OK -> typeRes.value.toString()
            ApiCallStatus.API_MISSING -> "missing"
            ApiCallStatus.CALL_ERROR -> "err"
        }
        val compStr = when (compRes.status) {
            ApiCallStatus.OK -> compRes.value.orEmpty()
            ApiCallStatus.API_MISSING -> "missing"
            ApiCallStatus.CALL_ERROR -> "err"
        }
        return "type=$typeStr comp=$compStr"
    }

    /**
     * Verifies that the target video was genuinely applied to the DeX slot (`which=9`).
     * Never relies on arg-less `hasVideoWallpaper()` as sole proof.
     */
    fun isVideoAppliedForDex(
        afterType: ApiCallResult<Int>,
        afterPath: ApiCallResult<String?>,
        expectedPath: String,
    ): Boolean {
        val pathMatches = afterPath.isOk && afterPath.value == expectedPath
        val pathExplicitlyOther = afterPath.isOk && !afterPath.value.isNullOrBlank() && afterPath.value != expectedPath
        val typeIsVideo = afterType.isOk && afterType.value == WALLPAPER_TYPE_VIDEO
        val typeExplicitlyNonVideo = afterType.isOk &&
            afterType.value != null &&
            afterType.value != WALLPAPER_TYPE_VIDEO &&
            afterType.value != -1

        if (pathExplicitlyOther || typeExplicitlyNonVideo) return false
        if (typeIsVideo && pathMatches) return true
        if (pathMatches) return true
        if (typeIsVideo && !afterPath.isOk) return true
        return false
    }

    /**
     * Determines whether falling back to `clearWallpaper(which=9)` + `setVideoWallpaper` is safe and justified
     * after a direct no-clear `setVideoWallpaper` did not take effect.
     *
     * Refuses to clear when the previous wallpaper was a normal static wallpaper or unknown/incompatible API,
     * preventing unnecessary black flashes and loss of the user's existing DeX wallpaper.
     */
    fun shouldAttemptClearFallback(
        beforeState: ActiveVideoState,
        beforeComponent: String?,
        clearSupported: Boolean,
        phoneUnchanged: Boolean,
    ): Boolean {
        if (!clearSupported || !phoneUnchanged) return false
        if (beforeState.isManagedActive) return true
        if (beforeState.dexTypeStatus == ApiCallStatus.OK.wire && beforeState.dexType == WALLPAPER_TYPE_LIVE) {
            return true
        }
        val comp = beforeComponent?.trim().orEmpty()
        if (comp.isNotEmpty() && !comp.contains("ImageWallpaper", ignoreCase = true)) {
            return true
        }
        return false
    }

    private fun callNoArgBoolean(wm: Any, methodName: String): ApiCallResult<Boolean> {
        val available = listMethodSignatures(wm, methodName)
        val method = findExactMethod(wm, methodName)
            ?.takeIf { isBooleanReturnType(it.returnType) }
            ?: return ApiCallResult(
                status = ApiCallStatus.API_MISSING,
                signature = "none",
                error = "$methodName() not found",
                availableSignatures = available,
            )
        val sig = formatSignature(method)
        return try {
            val res = method.invoke(wm) as? Boolean
            if (res != null) {
                ApiCallResult(ApiCallStatus.OK, res, sig, availableSignatures = available)
            } else {
                ApiCallResult(ApiCallStatus.CALL_ERROR, signature = sig, error = "NullBoolean", availableSignatures = available)
            }
        } catch (t: Throwable) {
            val cause = unwrap(t)
            ApiCallResult(ApiCallStatus.CALL_ERROR, signature = sig, error = "${cause.javaClass.simpleName}: ${cause.message}", availableSignatures = available)
        }
    }

    private fun createDefaultExtras(): Bundle? = runCatching { Bundle() }.getOrNull()

    private fun unwrap(t: Throwable): Throwable {
        var cur = t
        while (cur is java.lang.reflect.InvocationTargetException && cur.targetException != null) {
            cur = cur.targetException
        }
        return cur
    }
}
