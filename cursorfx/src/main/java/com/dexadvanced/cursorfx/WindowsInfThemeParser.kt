package com.dexadvanced.cursorfx

import java.util.Locale

/**
 * Strictly passive text parser for Windows cursor `.inf` and `.theme` metadata files,
 * plus safe filename heuristic role mapping and executable/script rejection.
 *
 * Never executes any command, installer directive, script, or binary.
 */
object WindowsInfThemeParser {

    data class ParsedMetadata(
        val schemeName: String?,
        val roleToFilename: Map<CursorRole, String>,
    )

    private val FORBIDDEN_EXTENSIONS = setOf(
        "exe", "msi", "bat", "cmd", "ps1", "vbs", "vbe", "js", "jse", "wsf",
        "sh", "dll", "scr", "com", "reg", "lnk", "pif", "jar", "apk", "dex", "so",
    )

    private val SUPPORTED_CURSOR_EXTENSIONS = setOf("cur", "ani", "png", "webp")

    fun isForbiddenExtension(filename: String): Boolean {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in FORBIDDEN_EXTENSIONS
    }

    fun isSupportedCursorFile(filename: String): Boolean {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in SUPPORTED_CURSOR_EXTENSIONS
    }

    /**
     * Passively parses a Windows `.inf` cursor installer text file.
     * Extracts `[Strings]` variables and `[Scheme.Reg]` comma-separated cursor paths.
     */
    fun parseInf(content: String): ParsedMetadata {
        val sections = parseIniSections(content)
        val strings = linkedMapOf<String, String>()
        for ((k, v) in sections["strings"].orEmpty()) {
            strings[k.lowercase(Locale.ROOT)] = stripQuotes(v)
        }

        var schemeName: String? = strings["scheme_name"]
            ?: strings["schemename"]
            ?: strings["cur_dir"]

        val mapping = linkedMapOf<CursorRole, String>()

        // 1. Check standard [Scheme.Reg] 15-slot registry scheme line.
        val regEntries = sections.filterKeys { it.contains("reg") || it.contains("scheme") }.values.flatten()
        for ((_, rawVal) in regEntries) {
            if (!rawVal.contains("Control Panel\\Cursors\\Schemes", ignoreCase = true) &&
                !rawVal.contains(",")
            ) {
                continue
            }
            val expanded = expandVars(rawVal, strings)
            // Find the quoted comma-separated list of cursor file paths (last quoted field with >= 3 commas).
            val quotedParts = Regex("\"([^\"]*)\"").findAll(expanded).map { it.groupValues[1] }.toList()
            val schemeList = quotedParts.lastOrNull { it.count { ch -> ch == ',' } >= 3 }
            if (schemeList != null) {
                val items = schemeList.split(',')
                items.forEachIndexed { idx, path ->
                    val role = CursorRole.fromWindowsRegIndex(idx) ?: return@forEachIndexed
                    val base = extractBasename(path)
                    if (base.isNotEmpty() && isSupportedCursorFile(base)) {
                        mapping.putIfAbsent(role, base)
                    }
                }
            }
            if (schemeName.isNullOrBlank() && quotedParts.size >= 2) {
                val candidate = quotedParts[1].trim()
                if (candidate.isNotEmpty() && !candidate.contains("\\") && !candidate.contains(",")) {
                    schemeName = candidate
                }
            }
        }

        // 2. Fallback: direct [Strings] variable names commonly used in Windows cursor INFs.
        val stringKeyToRole = mapOf(
            "pointer" to CursorRole.NORMAL,
            "arrow" to CursorRole.NORMAL,
            "normal" to CursorRole.NORMAL,
            "help" to CursorRole.HELP,
            "work" to CursorRole.WORKING_BG,
            "working" to CursorRole.WORKING_BG,
            "appstarting" to CursorRole.WORKING_BG,
            "busy" to CursorRole.BUSY,
            "wait" to CursorRole.BUSY,
            "cross" to CursorRole.PRECISION,
            "crosshair" to CursorRole.PRECISION,
            "precision" to CursorRole.PRECISION,
            "text" to CursorRole.TEXT,
            "ibeam" to CursorRole.TEXT,
            "beam" to CursorRole.TEXT,
            "unavailiable" to CursorRole.UNAVAILABLE, // classic Windows INF typo
            "unavailable" to CursorRole.UNAVAILABLE,
            "no" to CursorRole.UNAVAILABLE,
            "vert" to CursorRole.RESIZE_NS,
            "sizens" to CursorRole.RESIZE_NS,
            "horz" to CursorRole.RESIZE_EW,
            "sizewe" to CursorRole.RESIZE_EW,
            "dgn1" to CursorRole.RESIZE_NWSE,
            "sizenwse" to CursorRole.RESIZE_NWSE,
            "dgn2" to CursorRole.RESIZE_NESW,
            "sizenesw" to CursorRole.RESIZE_NESW,
            "move" to CursorRole.MOVE,
            "sizeall" to CursorRole.MOVE,
            "link" to CursorRole.LINK,
            "hand" to CursorRole.LINK,
        )
        for ((k, v) in strings) {
            val role = stringKeyToRole[k] ?: continue
            val base = extractBasename(v)
            if (base.isNotEmpty() && isSupportedCursorFile(base)) {
                mapping.putIfAbsent(role, base)
            }
        }

        return ParsedMetadata(
            schemeName = schemeName?.trim()?.ifBlank { null },
            roleToFilename = mapping,
        )
    }

    /** Passively parses a Windows `.theme` file's `[Theme]` and `[Control Panel\Cursors]` sections. */
    fun parseTheme(content: String): ParsedMetadata {
        val sections = parseIniSections(content)
        var schemeName: String? = null
        for ((k, v) in sections["theme"].orEmpty()) {
            if (k.equals("DisplayName", ignoreCase = true)) {
                schemeName = stripQuotes(v).ifBlank { null }
            }
        }
        val mapping = linkedMapOf<CursorRole, String>()
        for ((k, v) in sections["control panel\\cursors"].orEmpty()) {
            if (k.equals("DefaultValue", ignoreCase = true) && schemeName.isNullOrBlank()) {
                schemeName = stripQuotes(v).ifBlank { null }
                continue
            }
            val role = CursorRole.fromThemeKey(k) ?: continue
            val base = extractBasename(stripQuotes(v))
            if (base.isNotEmpty() && isSupportedCursorFile(base)) {
                mapping[role] = base
            }
        }
        return ParsedMetadata(schemeName = schemeName, roleToFilename = mapping)
    }

    /** Infers the most likely [CursorRole] from a cursor file's name when no INF/theme entry exists. */
    fun inferRoleFromFilename(filename: String): CursorRole? {
        val stem = extractBasename(filename)
            .substringBeforeLast('.')
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        if (stem.isEmpty()) return null
        val tokens = stem.split(' ').filter { it.isNotEmpty() }.toSet()

        return when {
            "nwse" in stem || "dgn1" in stem || "diag1" in stem || "diagonal 1" in stem -> CursorRole.RESIZE_NWSE
            "nesw" in stem || "dgn2" in stem || "diag2" in stem || "diagonal 2" in stem -> CursorRole.RESIZE_NESW
            "sizewe" in stem || "horz" in stem || "horizontal" in stem || "ew" in tokens -> CursorRole.RESIZE_EW
            "sizens" in stem || "vert" in stem || "vertical" in stem || "ns" in tokens -> CursorRole.RESIZE_NS
            "sizeall" in stem || "move" in tokens || "all scroll" in stem -> CursorRole.MOVE
            "appstarting" in stem || "working" in stem || "background" in stem || "work" in tokens -> CursorRole.WORKING_BG
            "busy" in tokens || "wait" in tokens || "hourglass" in stem || "loading" in stem -> CursorRole.BUSY
            "unavailable" in stem || "unavailiable" in stem || "forbidden" in stem || "nodrop" in stem || "no" in tokens -> CursorRole.UNAVAILABLE
            "crosshair" in stem || "precision" in stem || "cross" in tokens -> CursorRole.PRECISION
            "ibeam" in stem || "text" in tokens || "beam" in tokens -> CursorRole.TEXT
            "help" in tokens || "question" in stem -> CursorRole.HELP
            "link" in tokens || "hand" in tokens || "pointer hand" in stem -> CursorRole.LINK
            "grabbing" in stem -> CursorRole.GRABBING
            "grab" in tokens -> CursorRole.GRAB
            "zoom in" in stem || "zoomin" in stem -> CursorRole.ZOOM_IN
            "zoom out" in stem || "zoomout" in stem -> CursorRole.ZOOM_OUT
            "copy" in tokens -> CursorRole.COPY
            "context" in stem -> CursorRole.CONTEXT_MENU
            "normal" in tokens || "arrow" in tokens || "pointer" in tokens || "default" in tokens || "select" in tokens -> CursorRole.NORMAL
            else -> null
        }
    }

    /** Normalizes archive/path separators and returns only the safe final filename. */
    fun extractBasename(rawPath: String): String {
        val cleaned = stripQuotes(rawPath).trim()
        if (cleaned.isEmpty()) return ""
        val normalized = cleaned.replace('\\', '/')
        return normalized.substringAfterLast('/').trim()
    }

    private fun parseIniSections(content: String): Map<String, List<Pair<String, String>>> {
        val result = linkedMapOf<String, MutableList<Pair<String, String>>>()
        var current = ""
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                current = line.substring(1, line.length - 1).trim().lowercase(Locale.ROOT)
                result.putIfAbsent(current, mutableListOf())
                continue
            }
            val eq = line.indexOf('=')
            if (eq > 0) {
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                result.getOrPut(current) { mutableListOf() }.add(key to value)
            } else {
                result.getOrPut(current) { mutableListOf() }.add("" to line)
            }
        }
        return result
    }

    private fun expandVars(input: String, strings: Map<String, String>): String =
        Regex("%([^%]+)%").replace(input) { m ->
            val key = m.groupValues[1].lowercase(Locale.ROOT)
            strings[key] ?: m.value
        }

    private fun stripQuotes(s: String): String {
        val t = s.trim()
        return if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            t.substring(1, t.length - 1)
        } else {
            t
        }
    }
}
