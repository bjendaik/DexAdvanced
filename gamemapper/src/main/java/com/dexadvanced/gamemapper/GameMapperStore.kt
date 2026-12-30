package com.dexadvanced.gamemapper

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Atomic JSON storage for Game Mapper profiles inside the module's private data directory.
 *
 * Invariants:
 * - Never generates fake or sample profiles/games.
 * - Preserves all profiles across independent module OTA updates.
 * - Supports full DexAdvanced backup export and validated restore.
 */
data class GameMapperStoreState(
    val schemaVersion: Int = GameMapperConstants.STORE_SCHEMA_VERSION,
    val selectedProfileId: String? = null,
    val profiles: List<GameProfile> = emptyList(),
) {
    val selectedProfile: GameProfile?
        get() = profiles.firstOrNull { it.id == selectedProfileId } ?: profiles.firstOrNull()

    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", schemaVersion)
        .put("selectedProfileId", selectedProfileId ?: "")
        .put("profiles", JSONArray().apply { profiles.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(obj: JSONObject?): GameMapperStoreState {
            if (obj == null) return GameMapperStoreState()
            val arr = obj.optJSONArray("profiles")
            val seenIds = HashSet<String>()
            val parsed = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val profile = GameProfile.fromJson(arr.optJSONObject(i)) ?: continue
                        if (seenIds.add(profile.id)) add(profile)
                    }
                }
            }
            val rawSel = obj.optString("selectedProfileId", "").trim()
            val resolvedSel = rawSel.takeIf { id -> parsed.any { it.id == id } } ?: parsed.firstOrNull()?.id
            return GameMapperStoreState(
                schemaVersion = GameMapperConstants.STORE_SCHEMA_VERSION,
                selectedProfileId = resolvedSel,
                profiles = parsed,
            )
        }
    }
}

class GameMapperStore(private val storageFile: File) {

    @Synchronized
    fun load(): GameMapperStoreState {
        if (!storageFile.isFile) return GameMapperStoreState()
        return runCatching {
            val text = storageFile.readText(StandardCharsets.UTF_8)
            if (text.isBlank()) GameMapperStoreState() else GameMapperStoreState.fromJson(JSONObject(text))
        }.getOrDefault(GameMapperStoreState())
    }

    @Synchronized
    fun save(state: GameMapperStoreState): Result<GameMapperStoreState> = runCatching {
        val parent = storageFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val normalized = state.copy(
            schemaVersion = GameMapperConstants.STORE_SCHEMA_VERSION,
            selectedProfileId = state.selectedProfileId
                ?.takeIf { id -> state.profiles.any { it.id == id } }
                ?: state.profiles.firstOrNull()?.id,
        )
        val payload = normalized.toJson().toString(2).toByteArray(StandardCharsets.UTF_8)
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(payload)
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (storageFile.exists() && !tmp.renameTo(storageFile)) {
            storageFile.writeBytes(payload)
            tmp.delete()
        } else if (!storageFile.exists()) {
            tmp.renameTo(storageFile)
        }
        normalized
    }

    @Synchronized
    fun exportBackup(): JSONObject = load().toJson()

    @Synchronized
    fun restoreBackup(data: JSONObject): Result<GameMapperStoreState> {
        val parsed = GameMapperStoreState.fromJson(data)
        return save(parsed)
    }

    companion object {
        fun createProfile(
            state: GameMapperStoreState,
            name: String,
            game: InstalledGameApp?,
            nowMs: Long = System.currentTimeMillis(),
        ): GameMapperStoreState {
            val cleanName = name.trim().ifEmpty { game?.label?.trim().orEmpty() }.ifEmpty { "Profile" }
            val created = GameProfile(
                name = cleanName,
                packageName = game?.packageName.orEmpty(),
                activityClassName = game?.className.orEmpty(),
                appLabel = game?.label.orEmpty(),
                targetDisplay = TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
                controls = emptyList(),
                updatedAtMs = nowMs,
            )
            return state.copy(
                selectedProfileId = created.id,
                profiles = state.profiles + created,
            )
        }

        fun renameProfile(
            state: GameMapperStoreState,
            profileId: String,
            newName: String,
            nowMs: Long = System.currentTimeMillis(),
        ): GameMapperStoreState {
            val clean = newName.trim()
            if (clean.isEmpty()) return state
            return state.copy(
                profiles = state.profiles.map { p ->
                    if (p.id == profileId) p.copy(name = clean, updatedAtMs = nowMs) else p
                },
            )
        }

        fun deleteProfile(state: GameMapperStoreState, profileId: String): GameMapperStoreState {
            val remaining = state.profiles.filterNot { it.id == profileId }
            val nextSelected = if (state.selectedProfileId == profileId) {
                remaining.firstOrNull()?.id
            } else {
                state.selectedProfileId
            }
            return state.copy(
                selectedProfileId = nextSelected,
                profiles = remaining,
            )
        }

        fun updateProfile(
            state: GameMapperStoreState,
            profileId: String,
            nowMs: Long = System.currentTimeMillis(),
            transform: (GameProfile) -> GameProfile,
        ): GameMapperStoreState = state.copy(
            profiles = state.profiles.map { p ->
                if (p.id == profileId) transform(p).copy(updatedAtMs = nowMs) else p
            },
        )
    }
}
