package com.dexadvanced.lab

import android.content.Context
import androidx.core.content.edit
import java.time.LocalDate
import java.util.Locale
import org.json.JSONObject

internal class ReleaseNotes private constructor(
    val version: String,
    val releaseDate: LocalDate,
    private val translations: Map<String, Translation>,
    internal val json: String,
) {
    data class Translation(
        val features: List<String>,
        val fixes: List<String>,
        val improvements: List<String>,
    )

    fun localized(locale: Locale): Translation =
        translations[locale.toLanguageTag().lowercase(Locale.ROOT)]
            ?: translations[locale.language.lowercase(Locale.ROOT)]
            ?: translations.getValue("en")

    companion object {
        @JvmStatic
        fun parse(raw: JSONObject?, version: String): ReleaseNotes? {
            if (raw == null || !ModuleVersion.valid(version) || raw.opt("version") != version) return null
            val encoded = raw.toString()
            if (encoded.toByteArray(Charsets.UTF_8).size > 12_000) return null
            val date = runCatching { LocalDate.parse(raw.optString("releaseDate")) }.getOrNull() ?: return null
            val names = raw.optJSONObject("translations") ?: return null
            val translations = buildMap {
                for (tag in names.keys()) {
                    val text = names.optJSONObject(tag) ?: continue
                    val locale = Locale.forLanguageTag(tag).takeIf { it.language.isNotEmpty() } ?: continue
                    val translation = Translation(text.items("features"), text.items("fixes"), text.items("improvements"))
                    if (translation.features.isNotEmpty() || translation.fixes.isNotEmpty() || translation.improvements.isNotEmpty()) {
                        put(locale.toLanguageTag().lowercase(Locale.ROOT), translation)
                    }
                }
            }
            if ("en" !in translations) return null
            return ReleaseNotes(version, date, translations, encoded)
        }

        private fun JSONObject.items(key: String): List<String> {
            val array = optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).mapNotNull { (array.opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty) }
        }
    }
}

/** Cached metadata does not say what is installed. That comes from the running Base or the installed split. */
internal class ReleaseNotesStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("release_notes_history", Context.MODE_PRIVATE)

    fun save(scope: String, revision: String, state: ModuleReleaseState, notes: ReleaseNotes?) {
        if (notes == null) return
        val key = "$scope/${notes.version}/$revision"
        val record = JSONObject().put("state", state.name).put("notes", JSONObject(notes.json)).toString()
        // A package replacement may restart the process immediately after verification.
        if (prefs.getString(key, null) != record) prefs.edit(commit = true) { putString(key, record) }
    }

    fun find(scope: String, version: String, revision: String): ReleaseNotes? =
        prefs.getString("$scope/$version/$revision", null)?.let { stored ->
            runCatching { ReleaseNotes.parse(JSONObject(stored).optJSONObject("notes"), version) }.getOrNull()
        }

    fun history(scope: String, experimental: Boolean): List<ReleaseNotes> =
        prefs.all.asSequence().filter { (key, _) -> key.startsWith("$scope/") }.mapNotNull { (key, value) ->
            runCatching {
                val record = JSONObject(value as String)
                val state = ModuleReleaseState.valueOf(record.getString("state"))
                if (!state.visible(experimental, false)) return@mapNotNull null
                val version = key.substringAfter('/').substringBefore('/')
                ReleaseNotes.parse(record.optJSONObject("notes"), version)
            }.getOrNull()
        }.sortedByDescending { it.releaseDate }.distinctBy { it.version }.toList()

    fun installedBase(): ReleaseNotes? {
        val version = BuildConfig.VERSION_NAME
        val revision = BuildConfig.LAB_BUILD_ID
        val bundled = runCatching {
            context.assets.open("dexadvanced/base-release-notes.json").bufferedReader().use {
                ReleaseNotes.parse(JSONObject(it.readText()), version)
            }
        }.getOrNull()
        save(BASE, revision, ModuleReleaseState.STABLE, bundled)
        return bundled ?: find(BASE, version, revision)
    }

    fun installedModule(id: String): ReleaseNotes? = runCatching {
        val apk = ModuleRegistry.installedApk(context, id) ?: return@runCatching null
        val metadata = ModuleRegistry.readSplitContract(apk, id)
        val version = metadata.getString("version")
        val note = ReleaseNotes.parse(metadata.optJSONObject("releaseNotes"), version)
        val prefix = "$id/$version/"
        if (note == null && prefs.all.keys.none { it.startsWith(prefix) }) return@runCatching null
        val revision = ModuleCatalog.hash(apk)
        save(id, revision, ModuleReleaseState.parse(metadata.getString("releaseState")), note)
        note ?: find(id, version, revision)
    }.getOrNull()

    companion object {
        const val BASE = "base"

        @JvmStatic
        fun archive(context: Context, catalog: ModuleCatalog.CatalogSnapshot, baseNotes: ReleaseNotes?) {
            // Saving optional notes must not turn a valid catalog into a failed update check.
            runCatching {
                val store = ReleaseNotesStore(context)
                store.save(BASE, catalog.buildId, ModuleReleaseState.STABLE, baseNotes)
                for (entry in catalog.modules.values) {
                    if (entry.releaseNotes != null && entry.compatibleWith(catalog, android.os.Build.VERSION.SDK_INT)) {
                        store.save(entry.id, entry.sha256, entry.releaseState, entry.releaseNotes)
                    }
                }
            }
        }
    }
}
