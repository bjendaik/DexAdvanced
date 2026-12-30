package com.dexadvanced.workspace

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/**
 * Module-private persistent profile storage with schema versioning, atomic writes,
 * and DexAdvanced backup/restore serialization.
 * Never fabricates default profiles when empty.
 */
object WorkspaceStore {
    private const val DIR_NAME = "workspace"
    private const val FILE_NAME = "profiles.json"
    private const val MAX_STORE_BYTES = 1024 * 1024 // 1 MiB safety cap

    private val lock = Any()

    fun load(context: Context): WorkspaceStoreState = synchronized(lock) {
        val file = storeFile(context)
        val raw = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return WorkspaceStoreState()
        } catch (_: Throwable) {
            return WorkspaceStoreState()
        }
        if (raw.size > MAX_STORE_BYTES) return WorkspaceStoreState()
        return decodeState(raw.toString(Charsets.UTF_8))
    }

    fun save(context: Context, state: WorkspaceStoreState): Result<Unit> = synchronized(lock) {
        runCatching {
            val encoded = encodeState(state).toString(2).toByteArray(Charsets.UTF_8)
            check(encoded.size <= MAX_STORE_BYTES) { "Workspace store exceeds size limit" }
            val file = storeFile(context)
            file.baseFile.parentFile?.mkdirs()
            val stream = file.startWrite()
            try {
                stream.write(encoded)
                stream.flush()
                file.finishWrite(stream)
            } catch (error: Throwable) {
                file.failWrite(stream)
                throw error
            }
        }
    }

    fun encodeState(state: WorkspaceStoreState): JSONObject {
        val normalizedSelected = state.selectedProfileId
            ?.takeIf { id -> state.profiles.any { it.id == id } }
            ?: state.profiles.firstOrNull()?.id
        val normalizedAutoLaunch = state.autoLaunchProfileId
            ?.takeIf { id -> state.profiles.any { it.id == id } }
        return JSONObject()
            .put("schemaVersion", WorkspaceStoreState.CURRENT_SCHEMA_VERSION)
            .put("selectedProfileId", normalizedSelected ?: JSONObject.NULL)
            .put("autoLaunchProfileId", normalizedAutoLaunch ?: JSONObject.NULL)
            .put("profiles", JSONArray().apply {
                state.profiles.forEach { put(it.toJson()) }
            })
    }

    fun decodeState(rawJson: String): WorkspaceStoreState {
        if (rawJson.isBlank()) return WorkspaceStoreState()
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return WorkspaceStoreState()
        return decodeJson(root)
    }

    fun decodeJson(root: JSONObject): WorkspaceStoreState {
        val rawVersion = root.optInt("schemaVersion", 1)
        val migrated = migrateSchema(root, rawVersion)
        val array = migrated.optJSONArray("profiles")
        val seenIds = HashSet<String>()
        val profiles = mutableListOf<WorkspaceProfile>()
        if (array != null) {
            for (i in 0 until array.length()) {
                val profile = WorkspaceProfile.fromJson(array.optJSONObject(i)) ?: continue
                if (seenIds.add(profile.id)) {
                    profiles.add(profile)
                }
            }
        }
        val selected = migrated.optString("selectedProfileId", "")
            .trim()
            .takeIf { it.isNotEmpty() && profiles.any { p -> p.id == it } }
            ?: profiles.firstOrNull()?.id
        val autoLaunch = if (migrated.isNull("autoLaunchProfileId")) {
            null
        } else {
            migrated.optString("autoLaunchProfileId", "")
                .trim()
                .takeIf { it.isNotEmpty() && profiles.any { p -> p.id == it } }
        }
        return WorkspaceStoreState(
            schemaVersion = WorkspaceStoreState.CURRENT_SCHEMA_VERSION,
            selectedProfileId = selected,
            autoLaunchProfileId = autoLaunch,
            profiles = profiles,
        )
    }

    /** Schema migration path: v1 -> v2 introduces explicit `autoLaunchProfileId = null` (all OFF by default). */
    internal fun migrateSchema(root: JSONObject, fromVersion: Int): JSONObject {
        if (fromVersion >= WorkspaceStoreState.CURRENT_SCHEMA_VERSION) return root
        val copy = JSONObject(root.toString())
        if (fromVersion < 2 && !copy.has("autoLaunchProfileId")) {
            copy.put("autoLaunchProfileId", JSONObject.NULL)
        }
        return copy.put("schemaVersion", WorkspaceStoreState.CURRENT_SCHEMA_VERSION)
    }

    // Pure state mutations (easy to unit test independently of Android Context)

    fun createProfile(
        state: WorkspaceStoreState,
        name: String,
        icon: WorkspaceIcon,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<WorkspaceStoreState, WorkspaceProfile> {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Profile name cannot be blank" }
        val profile = WorkspaceProfile(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            icon = icon,
            apps = emptyList(),
            targetDisplay = TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
            layoutType = WindowLayoutType.TWO_COLUMNS,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        )
        val next = state.copy(
            selectedProfileId = profile.id,
            profiles = state.profiles + profile,
        )
        return next to profile
    }

    fun updateProfile(
        state: WorkspaceStoreState,
        updated: WorkspaceProfile,
        nowMs: Long = System.currentTimeMillis(),
    ): WorkspaceStoreState {
        val stamped = updated.copy(updatedAtMs = nowMs)
        val replaced = state.profiles.map { if (it.id == stamped.id) stamped else it }
        return state.copy(profiles = replaced)
    }

    fun duplicateProfile(
        state: WorkspaceStoreState,
        sourceId: String,
        copyName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<WorkspaceStoreState, WorkspaceProfile>? {
        val source = state.profiles.firstOrNull { it.id == sourceId } ?: return null
        val clone = source.copy(
            id = UUID.randomUUID().toString(),
            name = copyName.trim().ifEmpty { source.name },
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        )
        // Duplicated profile is OFF by default; keep existing autoLaunchProfileId untouched.
        val next = state.copy(
            selectedProfileId = clone.id,
            profiles = state.profiles + clone,
        )
        return next to clone
    }

    fun deleteProfile(state: WorkspaceStoreState, profileId: String): WorkspaceStoreState {
        val remaining = state.profiles.filterNot { it.id == profileId }
        val nextSelected = if (state.selectedProfileId == profileId) {
            remaining.firstOrNull()?.id
        } else {
            state.selectedProfileId?.takeIf { id -> remaining.any { it.id == id } }
                ?: remaining.firstOrNull()?.id
        }
        val nextAutoLaunch = if (state.autoLaunchProfileId == profileId) {
            null
        } else {
            state.autoLaunchProfileId?.takeIf { id -> remaining.any { it.id == id } }
        }
        return state.copy(
            selectedProfileId = nextSelected,
            autoLaunchProfileId = nextAutoLaunch,
            profiles = remaining,
        )
    }

    fun selectProfile(state: WorkspaceStoreState, profileId: String): WorkspaceStoreState {
        if (state.profiles.none { it.id == profileId }) return state
        return state.copy(selectedProfileId = profileId)
    }

    /**
     * Exclusively enables or disables auto-launch on DeX entry for [profileId].
     * Turning ON [profileId] automatically turns OFF any previously enabled profile.
     * Turning OFF clears [WorkspaceStoreState.autoLaunchProfileId].
     */
    fun setAutoLaunchProfile(
        state: WorkspaceStoreState,
        profileId: String,
        enabled: Boolean,
    ): WorkspaceStoreState {
        if (state.profiles.none { it.id == profileId }) return state
        val nextId = when {
            enabled -> profileId
            state.autoLaunchProfileId == profileId -> null
            else -> state.autoLaunchProfileId
        }
        return state.copy(autoLaunchProfileId = nextId)
    }

    fun remainingAppCapacity(profile: WorkspaceProfile): Int =
        (MAX_APPS_PER_PROFILE - profile.apps.size).coerceAtLeast(0)

    fun addAppsToProfile(
        profile: WorkspaceProfile,
        additions: List<InstalledAppInfo>,
    ): WorkspaceProfile {
        if (additions.isEmpty()) return profile
        val remaining = remainingAppCapacity(profile)
        if (remaining <= 0) return profile
        val existingKeys = profile.apps.mapTo(HashSet()) { it.componentKey }
        val newEntries = mutableListOf<WorkspaceAppEntry>()
        for (app in additions) {
            if (newEntries.size >= remaining) break
            if (existingKeys.add(app.componentKey)) {
                newEntries.add(
                    WorkspaceAppEntry(
                        packageName = app.packageName,
                        className = app.className,
                        label = app.label,
                    ),
                )
            }
        }
        if (newEntries.isEmpty()) return profile
        val combined = profile.apps + newEntries
        val normalizedApps = if (profile.layoutType == WindowLayoutType.CUSTOM) {
            combined.mapIndexed { idx, entry ->
                entry.copy(customBounds = entry.customBounds ?: WorkspaceLayoutEngine.defaultCustomRectForIndex(idx, combined.size))
            }
        } else {
            combined
        }
        return profile.copy(apps = normalizedApps)
    }

    fun removeAppFromProfile(profile: WorkspaceProfile, componentKey: String): WorkspaceProfile {
        val filtered = profile.apps.filterNot { it.componentKey == componentKey }
        return profile.copy(apps = filtered)
    }

    fun reorderApp(profile: WorkspaceProfile, fromIndex: Int, toIndex: Int): WorkspaceProfile {
        if (fromIndex == toIndex || fromIndex !in profile.apps.indices || toIndex !in profile.apps.indices) {
            return profile
        }
        val list = profile.apps.toMutableList()
        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        // Reordering updates default slot order for preset layouts where slots weren't manually pinned,
        // or swaps explicit slot assignments so the visual order stays intuitive.
        val updated = if (profile.layoutType.isPreset) {
            list.mapIndexed { idx, entry ->
                entry.copy(slotIndex = if (idx < profile.layoutType.slotCount) idx else null)
            }
        } else {
            list
        }
        return profile.copy(apps = updated)
    }

    /**
     * Reorders [profile] apps atomically to match [orderedKeys] in a single update.
     * Refuses mismatched sizes, unknown keys, or duplicates so apps are never lost or duplicated.
     */
    fun reorderAppsByKeys(profile: WorkspaceProfile, orderedKeys: List<String>): WorkspaceProfile {
        if (orderedKeys.size != profile.apps.size || profile.apps.size <= 1) return profile
        val currentKeys = profile.apps.map { it.componentKey }
        if (orderedKeys == currentKeys) return profile
        val byKey = profile.apps.associateBy { it.componentKey }
        val seen = HashSet<String>(orderedKeys.size)
        val reordered = ArrayList<WorkspaceAppEntry>(orderedKeys.size)
        for (key in orderedKeys) {
            if (!seen.add(key)) return profile
            val entry = byKey[key] ?: return profile
            reordered.add(entry)
        }
        val updated = if (profile.layoutType.isPreset) {
            reordered.mapIndexed { idx, entry ->
                entry.copy(slotIndex = if (idx < profile.layoutType.slotCount) idx else null)
            }
        } else {
            reordered
        }
        return profile.copy(apps = updated)
    }

    private fun storeFile(context: Context): AtomicFile {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        return AtomicFile(File(dir, FILE_NAME))
    }
}
