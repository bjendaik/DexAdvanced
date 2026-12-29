package com.dexadvanced.cursorfx

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.math.ceil

/**
 * Pure JVM-testable policy, external-cursor guard, reflection signature selector,
 * and structured IPC result codec for the Cursor Effects POC.
 */
object CursorFxPolicy {
    const val MODULE_ID = "cursorfx"
    const val RESOURCE_POINTER_ICON = "input.dex.pointer_icon"

    const val TOOL_TYPE_MOUSE = 3
    const val AUTO_RESTORE_MS = 15_000L

    /** Standard AOSP PointerIcon type constants. */
    const val TYPE_CUSTOM = -1
    const val TYPE_NULL = 0
    const val TYPE_ARROW = 1000
    const val TYPE_DEFAULT = 1000

    /**
     * Samsung stock default mouse/stylus pointer icon type IDs observed on One UI.
     * Any other non-null active type (e.g. TYPE_CUSTOM=-1, TYPE_CROSSHAIR=1007)
     * when not owned by this POC is treated as belonging to another app.
     */
    private val STOCK_DEFAULT_TYPES = setOf(
        TYPE_NULL,
        TYPE_ARROW,
        10101, // SEM_TYPE_MOUSE_ARROW / Samsung default mouse family
        10121, // SEM_TYPE_MOUSE_DEFAULT
    )

    data class PointerIconSnapshot(
        val present: Boolean,
        val type: Int? = null,
        val hasBitmap: Boolean = false,
        val bitmapWidth: Int = 0,
        val bitmapHeight: Int = 0,
        val hotspotX: Float? = null,
        val hotspotY: Float? = null,
        val equalsExpected: Boolean? = null,
        val rawSummary: String = "null",
    ) {
        fun isCustomBitmap(): Boolean = type == TYPE_CUSTOM || hasBitmap

        fun isStockDefault(): Boolean {
            if (!present) return true
            if (hasBitmap || type == TYPE_CUSTOM) return false
            return type == null || type in STOCK_DEFAULT_TYPES
        }

        fun formatShort(): String = buildString {
            if (!present) {
                append("null")
                return@buildString
            }
            append("type=").append(type?.toString() ?: "?")
            if (hasBitmap) {
                append(",bmp=").append(bitmapWidth).append('x').append(bitmapHeight)
            }
            if (hotspotX != null && hotspotY != null) {
                append(",hot=(").append(hotspotX).append(',').append(hotspotY).append(')')
            }
            if (equalsExpected != null) {
                append(",matchesApplied=").append(equalsExpected)
            }
        }
    }

    sealed interface GuardDecision {
        data object Allow : GuardDecision
        data class Block(val reasonCode: String, val detail: String) : GuardDecision
    }

    /**
     * Refuses to overwrite an active custom or forced pointer icon set by another app/tool.
     */
    fun evaluateOverwriteGuard(
        defaultBefore: PointerIconSnapshot,
        forcedBefore: PointerIconSnapshot,
        alreadyOwnedByUs: Boolean,
    ): GuardDecision {
        if (forcedBefore.present && !forcedBefore.isStockDefault()) {
            return GuardDecision.Block(
                reasonCode = "EXTERNAL_FORCED_CURSOR",
                detail = "Active forced pointer icon detected (${forcedBefore.formatShort()}); refusing to overwrite.",
            )
        }
        if (!alreadyOwnedByUs && defaultBefore.present && !defaultBefore.isStockDefault()) {
            return GuardDecision.Block(
                reasonCode = "EXTERNAL_DEFAULT_CURSOR",
                detail = "Active non-default pointer icon detected (${defaultBefore.formatShort()}); refusing to overwrite.",
            )
        }
        return GuardDecision.Allow
    }

    /**
     * Checks whether auto-restore should run without clobbering a cursor taken over by another app.
     */
    fun shouldAutoRestore(
        currentDefault: PointerIconSnapshot,
        currentForced: PointerIconSnapshot,
        sessionOwnedByUs: Boolean,
        matchesOurCustomIcon: Boolean?,
    ): Boolean {
        if (!sessionOwnedByUs) return false
        if (currentForced.present && !currentForced.isStockDefault()) return false
        if (matchesOurCustomIcon == true) return true
        // If another app replaced our custom icon with a different non-stock icon, do not clobber it.
        if (currentDefault.present && !currentDefault.isStockDefault() && matchesOurCustomIcon == false) {
            return false
        }
        return true
    }

    /**
     * Selects the best matching reflective method by signature without any hardcoded Binder transaction IDs.
     */
    fun selectMethod(
        methods: Array<Method>,
        name: String,
        preferredParamTypeNames: List<List<String>>,
        requireStatic: Boolean = false,
    ): Method? {
        val candidates = methods.filter { m ->
            m.name == name && (!requireStatic || Modifier.isStatic(m.modifiers))
        }
        if (candidates.isEmpty()) return null
        for (signature in preferredParamTypeNames) {
            val match = candidates.firstOrNull { m ->
                val actual = m.parameterTypes.map { it.name }
                actual == signature
            }
            if (match != null) return match
        }
        return null
    }

    fun remainingSeconds(remainingMs: Long): Int {
        if (remainingMs <= 0L) return 0
        return ceil(remainingMs / 1000.0).toInt()
    }

    /**
     * Structured key-value wire format for AIDL responses.
     * Single-line header fields separated by '\n', followed by `---DIAG---` and multi-line diagnostics.
     */
    data class ServiceReply(
        val ok: Boolean,
        val code: String,
        val active: Boolean = false,
        val apiUsed: String = "",
        val binderStatus: String = "",
        val readbackBefore: String = "",
        val readbackAfter: String = "",
        val bitmapVerified: Boolean = false,
        val cursorPos: String = "",
        val remainingMs: Long = 0L,
        val detail: String = "",
        val diagnostics: String = "",
    ) {
        fun encode(): String = buildString {
            appendLine("ok=$ok")
            appendLine("code=${sanitizeLine(code)}")
            appendLine("active=$active")
            appendLine("apiUsed=${sanitizeLine(apiUsed)}")
            appendLine("binderStatus=${sanitizeLine(binderStatus)}")
            appendLine("readbackBefore=${sanitizeLine(readbackBefore)}")
            appendLine("readbackAfter=${sanitizeLine(readbackAfter)}")
            appendLine("bitmapVerified=$bitmapVerified")
            appendLine("cursorPos=${sanitizeLine(cursorPos)}")
            appendLine("remainingMs=$remainingMs")
            appendLine("detail=${sanitizeLine(detail)}")
            appendLine(DIAG_MARKER)
            append(diagnostics)
        }

        companion object {
            private const val DIAG_MARKER = "---DIAG---"

            private fun sanitizeLine(value: String): String =
                value.replace('\r', ' ').replace('\n', ' ').trim()

            fun decode(raw: String): ServiceReply {
                if (raw.isBlank()) {
                    return ServiceReply(ok = false, code = "EMPTY_REPLY", detail = "Empty response from service")
                }
                val markerIndex = raw.indexOf("\n$DIAG_MARKER\n")
                val headerPart: String
                val diagPart: String
                if (markerIndex >= 0) {
                    headerPart = raw.substring(0, markerIndex)
                    diagPart = raw.substring(markerIndex + DIAG_MARKER.length + 2)
                } else if (raw.contains(DIAG_MARKER)) {
                    val idx = raw.indexOf(DIAG_MARKER)
                    headerPart = raw.substring(0, idx)
                    diagPart = raw.substring(idx + DIAG_MARKER.length).trimStart('\n', '\r')
                } else {
                    return ServiceReply(ok = false, code = "RAW_ERROR", detail = raw.trim(), diagnostics = raw.trim())
                }
                val map = mutableMapOf<String, String>()
                for (line in headerPart.lineSequence()) {
                    val eq = line.indexOf('=')
                    if (eq > 0) {
                        map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
                    }
                }
                if (!map.containsKey("code")) {
                    return ServiceReply(ok = false, code = "MALFORMED_REPLY", detail = raw.take(180), diagnostics = raw)
                }
                return ServiceReply(
                    ok = map["ok"] == "true",
                    code = map["code"].orEmpty(),
                    active = map["active"] == "true",
                    apiUsed = map["apiUsed"].orEmpty(),
                    binderStatus = map["binderStatus"].orEmpty(),
                    readbackBefore = map["readbackBefore"].orEmpty(),
                    readbackAfter = map["readbackAfter"].orEmpty(),
                    bitmapVerified = map["bitmapVerified"] == "true",
                    cursorPos = map["cursorPos"].orEmpty(),
                    remainingMs = map["remainingMs"]?.toLongOrNull() ?: 0L,
                    detail = map["detail"].orEmpty(),
                    diagnostics = diagPart,
                )
            }
        }
    }
}
