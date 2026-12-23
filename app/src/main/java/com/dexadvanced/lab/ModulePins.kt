package com.dexadvanced.lab

import android.content.Context
import android.content.pm.PackageManager

/** Navigation pins chosen on this device. */
internal object ModulePins {
    private const val PREFS = "lab"
    private const val KEY_PINNED = "pinned_modules"
    private const val KEY_ORDER = "pinned_module_order"
    private const val KEY_INITIALIZED = "pinned_initialized"

    fun pinned(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val registryOrder = ModuleRegistry.ALL.map { it.id }
        val knownIds = (ModuleRegistry.specs(context).map { it.id } + ModuleRegistry.installedIds(context)).toSet()
        val ids = prefs.getStringSet(KEY_PINNED, emptySet()).orEmpty()
            .filter { it in knownIds || CatalogPolicy.validSplitId(it) }
            .toSet()
        val order = prefs.getString(KEY_ORDER, null)?.split(',').orEmpty()
        // Older builds only stored membership; preserve original registry order first, then dynamically discovered modules.
        return (order + registryOrder + ids.sorted()).filter { it in ids }.distinct()
    }

    fun migrateLegacyPins(context: Context, installed: List<ModuleRegistry.Spec>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_INITIALIZED, false)) return
        val packageInfo = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return
        }
        val editor = prefs.edit().putBoolean(KEY_INITIALIZED, true)
        if (!prefs.contains(KEY_PINNED) && packageInfo.lastUpdateTime > packageInfo.firstInstallTime) {
            // Older Lab builds showed installed feature pages before navigation had pins.
            val legacyIds = installed.filter { it.entryClass != null }.map { it.id }.toSet()
            editor.putStringSet(KEY_PINNED, legacyIds)
        }
        editor.apply()
    }

    fun retainInstalled(context: Context, installedIds: Set<String>): List<String> {
        val current = pinned(context)
        val retained = current.filter { it in installedIds }
        if (retained != current) save(context, retained)
        return retained
    }

    fun toggle(context: Context, id: String) {
        val current = pinned(context)
        save(context, if (id in current) current - id else current + id)
    }

    @JvmStatic fun pinOnInstall(context: Context, id: String) {
        val current = pinned(context)
        val updated = append(current, id)
        if (updated != current) save(context, updated)
    }

    fun append(ids: List<String>, id: String): List<String> =
        if (id in ids) ids else ids + id

    fun move(context: Context, id: String, targetId: String): List<String> {
        val current = pinned(context)
        val reordered = reorder(current, id, targetId)
        if (reordered != current) save(context, reordered)
        return reordered
    }

    fun reorder(ids: List<String>, id: String, targetId: String): List<String> {
        val from = ids.indexOf(id)
        val to = ids.indexOf(targetId)
        if (from < 0 || to < 0 || from == to) return ids
        return ids.toMutableList().apply { add(to, removeAt(from)) }
    }

    private fun save(context: Context, ids: List<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_PINNED, ids.toSet())
            .putString(KEY_ORDER, ids.joinToString(","))
            .apply()
    }
}
