package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * App-private persistent storage for Cursor Effects profiles, scheme slots, imported assets,
 * and module settings. Stored under `filesDir/cursorfx/` so all user profiles and imported
 * cursor assets survive module OTA updates seamlessly.
 */
object CursorFxProfileStore {
    private const val ROOT_DIR = "cursorfx"
    private const val ASSETS_DIR = "assets"
    private const val STORE_FILE = "store.json"

    data class StoreSnapshot(
        val settings: CursorFxSettings,
        val profiles: List<CursorProfile>,
    ) {
        fun activeProfile(): CursorProfile =
            profiles.firstOrNull { it.id == settings.activeProfileId }
                ?: profiles.firstOrNull { it.id == settings.defaultProfileId }
                ?: profiles.first()

        fun defaultProfile(): CursorProfile =
            profiles.firstOrNull { it.id == settings.defaultProfileId }
                ?: profiles.first()
    }

    fun defaultStoreSnapshot(): StoreSnapshot {
        val defaultProfile = CursorProfile(
            id = CursorFxSettings.DEFAULT_PROFILE_ID,
            name = "Neon Arrow",
            appearance = CursorAppearanceConfig(),
            effect = MotionEffectConfig(enabled = false, type = MotionEffectType.TRAIL),
        )
        return StoreSnapshot(
            settings = CursorFxSettings(),
            profiles = listOf(defaultProfile),
        )
    }

    /** Pure JVM-testable JSON encoder/decoder for the complete store snapshot. */
    fun serializeStore(snapshot: StoreSnapshot): JSONObject {
        val arr = JSONArray()
        snapshot.profiles.forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("schemaVersion", 1)
            .put("settings", snapshot.settings.toJson())
            .put("profiles", arr)
    }

    fun deserializeStore(json: JSONObject?): StoreSnapshot {
        if (json == null) return defaultStoreSnapshot()
        val settings = CursorFxSettings.fromJson(json.optJSONObject("settings"))
        val profiles = mutableListOf<CursorProfile>()
        val arr = json.optJSONArray("profiles")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { CursorProfile.fromJson(it) }?.let { profiles.add(it) }
            }
        }
        if (profiles.isEmpty()) {
            return defaultStoreSnapshot().copy(settings = settings)
        }
        val validIds = profiles.map { it.id }.toSet()
        val fixedSettings = settings.copy(
            defaultProfileId = if (settings.defaultProfileId in validIds) settings.defaultProfileId else profiles.first().id,
            activeProfileId = if (settings.activeProfileId in validIds) settings.activeProfileId else profiles.first().id,
        )
        return StoreSnapshot(fixedSettings, profiles)
    }

    fun load(context: Context): StoreSnapshot {
        val file = storeFile(context)
        if (!file.isFile) return defaultStoreSnapshot()
        return runCatching {
            deserializeStore(JSONObject(file.readText(Charsets.UTF_8)))
        }.getOrElse { defaultStoreSnapshot() }
    }

    fun save(context: Context, snapshot: StoreSnapshot) {
        val file = storeFile(context)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "$STORE_FILE.tmp")
        tmp.writeText(serializeStore(snapshot).toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun saveAssetBytes(context: Context, prefix: String, ext: String, bytes: ByteArray): String {
        val cleanExt = ext.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "").ifBlank { "bin" }
        val cleanPrefix = prefix.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_-]"), "_").take(24).ifBlank { "cur" }
        val relName = "${cleanPrefix}_${UUID.randomUUID().toString().take(8)}.$cleanExt"
        val dir = assetsDir(context).apply { mkdirs() }
        File(dir, relName).writeBytes(bytes)
        return relName
    }

    fun readAssetBytes(context: Context, assetFile: String?): ByteArray? {
        if (assetFile.isNullOrBlank()) return null
        val file = resolveAssetFile(context, assetFile) ?: return null
        return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
    }

    fun decodeAssetStaticBitmap(context: Context, assetFile: String?, preferredSizePx: Int = 64): Bitmap? {
        val bytes = readAssetBytes(context, assetFile) ?: return null
        val ext = assetFile.orEmpty().substringAfterLast('.', "").lowercase(Locale.ROOT)
        return runCatching {
            when (ext) {
                "cur" -> WindowsCurDecoder.decode(bytes, preferredSizePx).bitmap
                "ani" -> {
                    val ani = WindowsAniDecoder.decode(bytes, preferredSizePx)
                    val first = ani.frames.first().bitmap
                    for (i in 1 until ani.frames.size) {
                        if (!ani.frames[i].bitmap.isRecycled) ani.frames[i].bitmap.recycle()
                    }
                    first
                }
                else -> CursorBitmapFactory.decodeSafeImage(bytes, maxEdgePx = 256)
            }
        }.getOrNull()
    }

    fun decodeAssetAni(context: Context, assetFile: String?, preferredSizePx: Int = 64): WindowsAniDecoder.DecodedAni? {
        val bytes = readAssetBytes(context, assetFile) ?: return null
        if (!assetFile.orEmpty().lowercase(Locale.ROOT).endsWith(".ani")) return null
        return runCatching { WindowsAniDecoder.decode(bytes, preferredSizePx) }.getOrNull()
    }

    /** Imports a single image/CUR/ANI file from SAF into app-private storage and returns a [SchemeSlotEntry]. */
    fun importSingleCursorUri(context: Context, uri: Uri, role: CursorRole): SchemeSlotEntry {
        val name = CursorZipImporter.resolveDisplayName(context, uri)
        if (WindowsInfThemeParser.isForbiddenExtension(name)) {
            throw SecurityException("Executable or script files cannot be imported")
        }
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val raw = CursorZipImporter.readBoundedUri(context, uri, CursorZipImporter.MAX_ENTRY_BYTES)

        val width: Int
        val height: Int
        val hxNorm: Float
        val hyNorm: Float
        val frameCount: Int
        val storedFormat: String
        val storedBytes: ByteArray

        when (ext) {
            "cur" -> {
                val decoded = WindowsCurDecoder.decode(raw, 64)
                width = decoded.bitmap.width.coerceAtLeast(1)
                height = decoded.bitmap.height.coerceAtLeast(1)
                hxNorm = (decoded.hotspotX / (width - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                hyNorm = (decoded.hotspotY / (height - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                decoded.bitmap.recycle()
                frameCount = 1
                storedFormat = "cur"
                storedBytes = raw
            }
            "ani" -> {
                val decoded = WindowsAniDecoder.decode(raw, 64)
                val first = decoded.frames.first()
                width = first.bitmap.width.coerceAtLeast(1)
                height = first.bitmap.height.coerceAtLeast(1)
                hxNorm = (first.hotspotX / (width - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                hyNorm = (first.hotspotY / (height - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                frameCount = decoded.frames.size
                decoded.recycle()
                storedFormat = "ani"
                storedBytes = raw
            }
            else -> {
                val bmp = CursorBitmapFactory.decodeSafeImage(raw, maxEdgePx = 256)
                    ?: throw IllegalArgumentException("Unsupported or invalid image file")
                width = bmp.width
                height = bmp.height
                hxNorm = 0f
                hyNorm = 0f
                frameCount = 1
                storedFormat = "png"
                storedBytes = CursorBitmapFactory.encodePng(bmp)
                bmp.recycle()
            }
        }

        val relAsset = saveAssetBytes(context, role.key, storedFormat, storedBytes)
        return SchemeSlotEntry(
            role = role,
            assetFile = relAsset,
            displayName = name,
            format = storedFormat,
            hotspotNormX = hxNorm,
            hotspotNormY = hyNorm,
            originalWidth = width,
            originalHeight = height,
            frameCount = frameCount,
        )
    }

    /** Commits a user-reviewed Windows cursor pack or DexAdvanced profile ZIP as a new [CursorProfile]. */
    fun commitStagedImport(
        context: Context,
        pending: CursorZipImporter.PendingPackImport,
        profileName: String,
        roleOverrides: Map<String, CursorRole?>,
    ): CursorProfile {
        val cleanName = profileName.trim().ifBlank { pending.suggestedName }.ifBlank { "Imported Scheme" }

        if (pending.isDexAdvancedProfileZip && !pending.rawProfileJson.isNullOrBlank()) {
            val baseObj = runCatching { JSONObject(pending.rawProfileJson) }.getOrNull()
            val imported = baseObj?.let { CursorProfile.fromJson(it) }
            if (imported != null) {
                val assetMap = mutableMapOf<String, String>()
                for (item in pending.items) {
                    val saved = saveAssetBytes(context, "imp", item.format, item.rawBytes)
                    assetMap[item.fileName] = saved
                }
                val remappedSlots = imported.schemeSlots.mapValues { (_, slot) ->
                    val base = slot.assetFile.substringAfterLast('/')
                    slot.copy(assetFile = assetMap[base] ?: slot.assetFile)
                }
                val remappedAppearance = imported.appearance.copy(
                    assetFile = imported.appearance.assetFile?.let { old ->
                        assetMap[old.substringAfterLast('/')] ?: old
                    },
                )
                return imported.copy(
                    id = "prof_${UUID.randomUUID().toString().take(8)}",
                    name = cleanName,
                    appearance = remappedAppearance,
                    schemeSlots = remappedSlots,
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
        }

        val slots = linkedMapOf<CursorRole, SchemeSlotEntry>()
        for (item in pending.items) {
            val chosenRole = if (roleOverrides.containsKey(item.id)) roleOverrides[item.id] else item.assignedRole
            if (chosenRole == null) continue
            val savedFile = saveAssetBytes(context, chosenRole.key, item.format, item.rawBytes)
            slots[chosenRole] = SchemeSlotEntry(
                role = chosenRole,
                assetFile = savedFile,
                displayName = item.fileName,
                format = item.format,
                hotspotNormX = item.hotspotNormX,
                hotspotNormY = item.hotspotNormY,
                originalWidth = item.width,
                originalHeight = item.height,
                frameCount = item.frameCount,
            )
        }

        val normalSlot = slots[CursorRole.NORMAL] ?: slots.values.firstOrNull()
        val appearance = if (normalSlot != null) {
            CursorAppearanceConfig(
                sourceKind = if (normalSlot.format == "ani") CursorSourceKind.IMPORTED_ANI else CursorSourceKind.IMPORTED_STATIC,
                assetFile = normalSlot.assetFile,
                sizePx = normalSlot.originalWidth.coerceIn(32, 96),
                borderEnabled = false,
                tintImported = false,
                hotspotNormX = normalSlot.hotspotNormX,
                hotspotNormY = normalSlot.hotspotNormY,
            )
        } else {
            CursorAppearanceConfig()
        }

        return CursorProfile(
            id = "prof_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            appearance = appearance,
            schemeSlots = slots,
            effect = MotionEffectConfig(enabled = false),
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    /** Deletes unreferenced asset files safely so storage never grows unbounded. */
    fun garbageCollectAssets(context: Context, snapshot: StoreSnapshot) {
        val referenced = mutableSetOf<String>()
        for (p in snapshot.profiles) {
            p.appearance.assetFile?.let { referenced.add(it) }
            p.schemeSlots.values.forEach { referenced.add(it.assetFile) }
        }
        val dir = assetsDir(context)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in referenced) {
                runCatching { file.delete() }
            }
        }
    }

    fun clearAllForRemoval(context: Context) {
        runCatching { File(rootDir(context), STORE_FILE).delete() }
        runCatching { assetsDir(context).deleteRecursively() }
    }

    private fun resolveAssetFile(context: Context, assetFile: String): File? {
        if (!CursorZipImporter.isSafeZipEntryPath(assetFile)) return null
        val dir = assetsDir(context).canonicalFile
        val target = File(dir, assetFile.substringAfterLast('/')).canonicalFile
        return if (target.path.startsWith(dir.path + File.separator)) target else null
    }

    private fun rootDir(context: Context): File =
        File((context.applicationContext ?: context).filesDir, ROOT_DIR)

    private fun assetsDir(context: Context): File = File(rootDir(context), ASSETS_DIR)

    private fun storeFile(context: Context): File = File(rootDir(context), STORE_FILE)
}
