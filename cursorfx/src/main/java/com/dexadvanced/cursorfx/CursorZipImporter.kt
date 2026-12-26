package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Safe Windows cursor pack & DexAdvanced profile ZIP importer/exporter.
 *
 * Security invariants:
 * - Blocks ZIP path traversal (`..`, absolute paths, Windows drive letters, NUL bytes).
 * - Blocks all executable/script extensions (`.exe`, `.msi`, `.bat`, `.ps1`, `.sh`, etc.).
 * - Enforces strict entry count, per-entry uncompressed size, and total uncompressed size caps.
 * - Never executes `.inf` or `.theme` files; parses them as passive plain text only.
 */
object CursorZipImporter {
    const val MAX_ZIP_ENTRIES = 200
    const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 32 * 1024 * 1024
    const val MAX_TEXT_META_BYTES = 512 * 1024
    const val PROFILE_METADATA_ENTRY = "dexadvanced-cursorfx-profile.json"

    data class SafeArchiveEntry(
        val normalizedPath: String,
        val baseName: String,
        val bytes: ByteArray,
    )

    data class StagedCursorItem(
        val id: String,
        val fileName: String,
        val format: String,
        val rawBytes: ByteArray,
        val previewBitmap: Bitmap?,
        val width: Int,
        val height: Int,
        val hotspotNormX: Float,
        val hotspotNormY: Float,
        val frameCount: Int,
        val assignedRole: CursorRole?,
        val mappingSource: String,
    )

    data class PendingPackImport(
        val suggestedName: String,
        val items: List<StagedCursorItem>,
        val skippedFiles: List<String>,
        val isDexAdvancedProfileZip: Boolean = false,
        val rawProfileJson: String? = null,
    ) {
        fun recyclePreviews() {
            items.forEach { bmp ->
                bmp.previewBitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    /** Pure JVM-testable ZIP entry path guard against path traversal and malformed names. */
    fun isSafeZipEntryPath(rawName: String?): Boolean {
        if (rawName.isNullOrBlank()) return false
        if (rawName.indexOf('\u0000') >= 0) return false
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.startsWith("~")) return false
        if (normalized.length >= 2 && normalized[1] == ':') return false
        val segments = normalized.split('/')
        for (seg in segments) {
            if (seg == "..") return false
        }
        return true
    }

    /** Pure JVM-testable bounded ZIP extractor enforcing traversal, extension, and size limits. */
    fun extractSafeZipEntries(
        input: InputStream,
        maxEntries: Int = MAX_ZIP_ENTRIES,
        maxEntryBytes: Int = MAX_ENTRY_BYTES,
        maxTotalBytes: Int = MAX_TOTAL_BYTES,
    ): Pair<List<SafeArchiveEntry>, List<String>> {
        val accepted = mutableListOf<SafeArchiveEntry>()
        val skipped = mutableListOf<String>()
        var totalBytes = 0L
        var entryCount = 0

        ZipInputStream(input).use { zis ->
            while (true) {
                val entry: ZipEntry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > maxEntries) {
                    throw SecurityException("ZIP exceeds maximum entry count ($maxEntries)")
                }
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val rawName = entry.name
                if (!isSafeZipEntryPath(rawName)) {
                    throw SecurityException("Unsafe ZIP path rejected: $rawName")
                }
                val normalized = rawName.replace('\\', '/').trimStart('/')
                val baseName = normalized.substringAfterLast('/')
                if (baseName.isBlank() || baseName.startsWith("._") || normalized.startsWith("__MACOSX/")) {
                    zis.closeEntry()
                    continue
                }
                if (WindowsInfThemeParser.isForbiddenExtension(baseName)) {
                    skipped.add("$baseName (blocked executable/script)")
                    zis.closeEntry()
                    continue
                }
                val ext = baseName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val allowed = ext in setOf("cur", "ani", "png", "webp", "inf", "theme", "json")
                if (!allowed) {
                    skipped.add("$baseName (unsupported)")
                    zis.closeEntry()
                    continue
                }
                val limit = if (ext in setOf("inf", "theme", "json")) MAX_TEXT_META_BYTES else maxEntryBytes
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var entryRead = 0L
                while (true) {
                    val n = zis.read(buf)
                    if (n < 0) break
                    entryRead += n
                    totalBytes += n
                    if (entryRead > limit) {
                        throw SecurityException("ZIP entry too large: $baseName (> $limit bytes)")
                    }
                    if (totalBytes > maxTotalBytes) {
                        throw SecurityException("ZIP uncompressed size exceeds $maxTotalBytes bytes")
                    }
                    out.write(buf, 0, n)
                }
                zis.closeEntry()
                accepted.add(SafeArchiveEntry(normalized, baseName, out.toByteArray()))
            }
        }
        return accepted to skipped
    }

    /** Pure JVM-testable metadata + heuristic role assignment over extracted archive entries. */
    fun resolveRoleMappings(entries: List<SafeArchiveEntry>): Pair<String?, Map<String, Pair<CursorRole, String>>> {
        var schemeName: String? = null
        val filenameToRole = linkedMapOf<String, Pair<CursorRole, String>>()

        // 1. Parse .inf and .theme files passively first (highest confidence).
        for (entry in entries) {
            val ext = entry.baseName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext == "inf" || ext == "theme") {
                val text = entry.bytes.toString(Charsets.UTF_8)
                val meta = if (ext == "inf") {
                    WindowsInfThemeParser.parseInf(text)
                } else {
                    WindowsInfThemeParser.parseTheme(text)
                }
                if (schemeName.isNullOrBlank() && !meta.schemeName.isNullOrBlank()) {
                    schemeName = meta.schemeName
                }
                for ((role, targetName) in meta.roleToFilename) {
                    filenameToRole.putIfAbsent(targetName.lowercase(Locale.ROOT), role to ext.uppercase(Locale.ROOT))
                }
            }
        }

        // 2. Fallback to filename heuristics for remaining cursor files.
        val usedRoles = filenameToRole.values.map { it.first }.toMutableSet()
        for (entry in entries) {
            if (!WindowsInfThemeParser.isSupportedCursorFile(entry.baseName)) continue
            val key = entry.baseName.lowercase(Locale.ROOT)
            if (filenameToRole.containsKey(key)) continue
            val inferred = WindowsInfThemeParser.inferRoleFromFilename(entry.baseName)
            if (inferred != null && inferred !in usedRoles) {
                filenameToRole[key] = inferred to "filename"
                usedRoles.add(inferred)
            }
        }
        return schemeName to filenameToRole
    }

    /** Inspects one or more SAF URIs (ZIP pack, or multi-selected INF/THEME + CUR/ANI/PNG files) for user review. */
    fun stageFromUris(context: Context, uris: List<Uri>): PendingPackImport {
        require(uris.isNotEmpty()) { "No files selected" }
        val entries = mutableListOf<SafeArchiveEntry>()
        val skipped = mutableListOf<String>()
        var fallbackName = "Imported Scheme"

        for (uri in uris) {
            val displayName = resolveDisplayName(context, uri)
            val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext == "zip") {
                fallbackName = displayName.substringBeforeLast('.').ifBlank { fallbackName }
                val raw = readBoundedUri(context, uri, MAX_TOTAL_BYTES)
                val (zipEntries, zipSkipped) = extractSafeZipEntries(ByteArrayInputStream(raw))
                entries.addAll(zipEntries)
                skipped.addAll(zipSkipped)
            } else if (WindowsInfThemeParser.isForbiddenExtension(displayName)) {
                skipped.add("$displayName (blocked executable/script)")
            } else {
                val raw = readBoundedUri(context, uri, MAX_ENTRY_BYTES)
                entries.add(SafeArchiveEntry(displayName, displayName, raw))
                if (ext in setOf("inf", "theme")) {
                    fallbackName = displayName.substringBeforeLast('.').ifBlank { fallbackName }
                }
            }
        }

        // Check if this is a DexAdvanced exported Cursor Effects profile ZIP.
        val profileMeta = entries.firstOrNull { it.baseName == PROFILE_METADATA_ENTRY }
        if (profileMeta != null) {
            val jsonText = profileMeta.bytes.toString(Charsets.UTF_8)
            val parsed = runCatching { JSONObject(jsonText) }.getOrNull()
            val profName = parsed?.optString("name", "").orEmpty().ifBlank { fallbackName }
            val staged = stageCursorEntries(entries.filter { it.baseName != PROFILE_METADATA_ENTRY }, emptyMap(), skipped)
            return PendingPackImport(
                suggestedName = profName,
                items = staged,
                skippedFiles = skipped,
                isDexAdvancedProfileZip = true,
                rawProfileJson = jsonText,
            )
        }

        val (metaSchemeName, roleMap) = resolveRoleMappings(entries)
        val staged = stageCursorEntries(entries, roleMap, skipped)
        return PendingPackImport(
            suggestedName = metaSchemeName?.ifBlank { null } ?: fallbackName,
            items = staged,
            skippedFiles = skipped,
        )
    }

    /**
     * Imports a Windows Cursor Scheme folder selected via Android SAF `OpenDocumentTree`.
     * Bounded by [MAX_ZIP_ENTRIES] and [MAX_TOTAL_BYTES]; blocks all executables/scripts.
     */
    fun stageFromDocumentTree(context: Context, treeUri: Uri): PendingPackImport {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val fallbackName = rootDocId.substringAfterLast('/').substringAfterLast(':').ifBlank { "Windows Folder Scheme" }
        val entries = mutableListOf<SafeArchiveEntry>()
        val skipped = mutableListOf<String>()
        var totalBytes = 0L
        var visited = 0

        fun walk(dirDocId: String, depth: Int) {
            if (depth > 3 || visited >= MAX_ZIP_ENTRIES) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext() && visited < MAX_ZIP_ENTRIES) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1)?.trim().orEmpty()
                    val mime = cursor.getString(2).orEmpty()
                    if (name.isEmpty() || name.startsWith(".")) continue
                    visited++
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(docId, depth + 1)
                        continue
                    }
                    if (WindowsInfThemeParser.isForbiddenExtension(name)) {
                        skipped.add("$name (blocked executable/script)")
                        continue
                    }
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext !in setOf("cur", "ani", "png", "webp", "inf", "theme")) {
                        continue
                    }
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val limit = if (ext in setOf("inf", "theme")) MAX_TEXT_META_BYTES else MAX_ENTRY_BYTES
                    val bytes = runCatching { readBoundedUri(context, docUri, limit) }.getOrElse { err ->
                        skipped.add("$name (${err.message})")
                        null
                    } ?: continue
                    totalBytes += bytes.size
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        throw SecurityException("Selected folder exceeds $MAX_TOTAL_BYTES byte import limit")
                    }
                    entries.add(SafeArchiveEntry(name, name, bytes))
                }
            }
        }

        walk(rootDocId, depth = 0)
        val (metaSchemeName, roleMap) = resolveRoleMappings(entries)
        val staged = stageCursorEntries(entries, roleMap, skipped)
        return PendingPackImport(
            suggestedName = metaSchemeName?.ifBlank { null } ?: fallbackName,
            items = staged,
            skippedFiles = skipped,
        )
    }

    private fun stageCursorEntries(
        entries: List<SafeArchiveEntry>,
        roleMap: Map<String, Pair<CursorRole, String>>,
        skipped: MutableList<String>,
    ): List<StagedCursorItem> {
        val items = mutableListOf<StagedCursorItem>()
        var idx = 0
        for (entry in entries) {
            if (!WindowsInfThemeParser.isSupportedCursorFile(entry.baseName)) continue
            val ext = entry.baseName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val decoded = runCatching { decodeForStaging(entry.bytes, ext) }.getOrElse { err ->
                skipped.add("${entry.baseName} (${err.javaClass.simpleName}: ${err.message})")
                null
            } ?: continue
            val mapped = roleMap[entry.baseName.lowercase(Locale.ROOT)]
            items.add(
                StagedCursorItem(
                    id = "item_${idx++}_${entry.baseName.hashCode()}",
                    fileName = entry.baseName,
                    format = ext,
                    rawBytes = entry.bytes,
                    previewBitmap = decoded.preview,
                    width = decoded.width,
                    height = decoded.height,
                    hotspotNormX = decoded.hotspotNormX,
                    hotspotNormY = decoded.hotspotNormY,
                    frameCount = decoded.frameCount,
                    assignedRole = mapped?.first,
                    mappingSource = mapped?.second ?: "unassigned",
                ),
            )
        }
        return items
    }

    private data class DecodedStageInfo(
        val preview: Bitmap,
        val width: Int,
        val height: Int,
        val hotspotNormX: Float,
        val hotspotNormY: Float,
        val frameCount: Int,
    )

    private fun decodeForStaging(bytes: ByteArray, ext: String): DecodedStageInfo {
        return when (ext) {
            "cur" -> {
                val cur = WindowsCurDecoder.decode(bytes, preferredSizePx = 64)
                val w = cur.bitmap.width.coerceAtLeast(1)
                val h = cur.bitmap.height.coerceAtLeast(1)
                DecodedStageInfo(
                    preview = cur.bitmap,
                    width = w,
                    height = h,
                    hotspotNormX = (cur.hotspotX / (w - 1).coerceAtLeast(1)).coerceIn(0f, 1f),
                    hotspotNormY = (cur.hotspotY / (h - 1).coerceAtLeast(1)).coerceIn(0f, 1f),
                    frameCount = 1,
                )
            }
            "ani" -> {
                val ani = WindowsAniDecoder.decode(bytes, preferredSizePx = 64)
                val first = ani.frames.first()
                val w = first.bitmap.width.coerceAtLeast(1)
                val h = first.bitmap.height.coerceAtLeast(1)
                // Recycle secondary frames right away to keep staging memory lean.
                for (i in 1 until ani.frames.size) {
                    if (!ani.frames[i].bitmap.isRecycled) ani.frames[i].bitmap.recycle()
                }
                DecodedStageInfo(
                    preview = first.bitmap,
                    width = w,
                    height = h,
                    hotspotNormX = (first.hotspotX / (w - 1).coerceAtLeast(1)).coerceIn(0f, 1f),
                    hotspotNormY = (first.hotspotY / (h - 1).coerceAtLeast(1)).coerceIn(0f, 1f),
                    frameCount = ani.frames.size,
                )
            }
            else -> {
                val bmp = CursorBitmapFactory.decodeSafeImage(bytes, maxEdgePx = 256)
                    ?: throw IllegalArgumentException("Unsupported or oversized image")
                DecodedStageInfo(
                    preview = bmp,
                    width = bmp.width,
                    height = bmp.height,
                    hotspotNormX = 0f,
                    hotspotNormY = 0f,
                    frameCount = 1,
                )
            }
        }
    }

    /** Writes a portable DexAdvanced profile ZIP (metadata JSON + all referenced asset files). */
    fun writeProfileZip(
        profile: CursorProfile,
        assetResolver: (String) -> ByteArray?,
        output: java.io.OutputStream,
    ) {
        ZipOutputStream(output).use { zos ->
            zos.putNextEntry(ZipEntry(PROFILE_METADATA_ENTRY))
            zos.write(profile.toJson().toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            val assetNames = linkedSetOf<String>()
            profile.appearance.assetFile?.let { assetNames.add(it) }
            profile.schemeSlots.values.forEach { assetNames.add(it.assetFile) }

            for (asset in assetNames) {
                val safeName = asset.replace('\\', '/').trimStart('/')
                if (!isSafeZipEntryPath(safeName)) continue
                val bytes = assetResolver(safeName) ?: continue
                zos.putNextEntry(ZipEntry("assets/$safeName"))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    fun readBoundedUri(context: Context, uri: Uri, maxBytes: Int): ByteArray {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot open URI")
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw SecurityException("File exceeds maximum allowed size ($maxBytes bytes)")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "cursor.bin" } ?: "cursor.bin"
    }
}
