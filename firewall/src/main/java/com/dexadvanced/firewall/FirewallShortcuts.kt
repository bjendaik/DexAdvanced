package com.dexadvanced.firewall

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon

/**
 * Publishes and cleans up Android Dynamic Shortcuts for Samsung Modes and Routines integration.
 *
 * Safety invariants:
 * - Only manages shortcuts prefixed with `fw_`. Never removes or overwrites other modules' shortcuts.
 * - Computes available slot budget AFTER counting existing non-`fw_` shortcuts.
 * - Builds explicit intents targeting DexAdvanced's launcher activity with a per-install secret token.
 */
object FirewallShortcuts {

    fun isAvailable(context: Context): Boolean =
        context.getSystemService(ShortcutManager::class.java) != null

    /**
     * Synchronizes dynamic shortcuts matching the user's enabled Modes & Routines actions and profiles.
     * Returns the number of Firewall shortcuts currently published.
     */
    fun sync(context: Context, store: FirewallStoreState): Int {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return 0
        val app = context.applicationContext ?: context
        val config = store.routineConfig

        val existing = runCatching { manager.dynamicShortcuts }.getOrDefault(emptyList())
        val existingFwIds = existing
            .map { it.id }
            .filter { FirewallRoutinePolicy.isFirewallShortcutId(it) }
        val otherCount = existing.count { !FirewallRoutinePolicy.isFirewallShortcutId(it.id) }

        if (!config.enabled || config.shortcutToken.isBlank()) {
            if (existingFwIds.isNotEmpty()) {
                runCatching { manager.removeDynamicShortcuts(existingFwIds) }
            }
            return 0
        }

        val launchComponent = resolveHostActivity(app) ?: return 0
        val candidates = mutableListOf<ShortcutInfo>()

        // Profile shortcuts prioritized first as requested.
        for (profile in store.profiles) {
            if (profile.id !in config.enabledProfileIds) continue
            val shortLabel = app.getString(R.string.fw_shortcut_profile_short, profile.name).take(24)
            val longLabel = app.getString(R.string.fw_shortcut_profile_long, profile.name).take(60)
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.profileShortcutId(profile.id))
                    .setShortLabel(shortLabel)
                    .setLongLabel(longLabel)
                    .setIcon(Icon.createWithResource(app, R.drawable.ic_firewall))
                    .setIntent(buildRoutineIntent(app, launchComponent, RoutineActionType.APPLY_PROFILE, config.shortcutToken, profile.id))
                    .build(),
            )
        }

        if (config.allowEnableResume) {
            candidates.add(
                buildActionShortcut(
                    app, launchComponent, FirewallRoutinePolicy.SHORTCUT_ENABLE,
                    R.string.fw_shortcut_enable_short, R.string.fw_shortcut_enable_long,
                    RoutineActionType.ENABLE_RESUME, config.shortcutToken,
                ),
            )
        }
        if (config.allowPause) {
            candidates.add(
                buildActionShortcut(
                    app, launchComponent, FirewallRoutinePolicy.SHORTCUT_PAUSE,
                    R.string.fw_shortcut_pause_short, R.string.fw_shortcut_pause_long,
                    RoutineActionType.PAUSE, config.shortcutToken,
                ),
            )
        }
        if (config.allowRestorePrevious) {
            candidates.add(
                buildActionShortcut(
                    app, launchComponent, FirewallRoutinePolicy.SHORTCUT_RESTORE_PREV,
                    R.string.fw_shortcut_prev_short, R.string.fw_shortcut_prev_long,
                    RoutineActionType.RESTORE_PREVIOUS_PROFILE, config.shortcutToken,
                ),
            )
        }
        if (config.allowRestoreAll) {
            candidates.add(
                buildActionShortcut(
                    app, launchComponent, FirewallRoutinePolicy.SHORTCUT_RESTORE_ALL,
                    R.string.fw_shortcut_restore_short, R.string.fw_shortcut_restore_long,
                    RoutineActionType.RESTORE_ALL, config.shortcutToken,
                ),
            )
        }

        val allowedIds = FirewallRoutinePolicy.selectShortcutSlots(
            desiredIds = candidates.map { it.id },
            maxPerActivity = manager.maxShortcutCountPerActivity,
            otherModuleShortcutCount = otherCount,
        ).toSet()

        val toPublish = candidates.filter { it.id in allowedIds }
        val toRemove = existingFwIds.filter { it !in allowedIds }
        if (toRemove.isNotEmpty()) {
            runCatching { manager.removeDynamicShortcuts(toRemove) }
        }
        if (toPublish.isNotEmpty()) {
            runCatching { manager.addDynamicShortcuts(toPublish) }
        }
        return toPublish.size
    }

    /** Removes ONLY Firewall-owned dynamic shortcuts, leaving every other module untouched. */
    fun removeAllFirewallShortcuts(context: Context) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val fwIds = runCatching { manager.dynamicShortcuts }.getOrDefault(emptyList())
            .map { it.id }
            .filter { FirewallRoutinePolicy.isFirewallShortcutId(it) }
        if (fwIds.isNotEmpty()) {
            runCatching { manager.removeDynamicShortcuts(fwIds) }
        }
    }

    fun removeProfileShortcut(context: Context, profileId: String) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        runCatching {
            manager.removeDynamicShortcuts(listOf(FirewallRoutinePolicy.profileShortcutId(profileId)))
        }
    }

    private fun buildActionShortcut(
        context: Context,
        component: ComponentName,
        id: String,
        shortRes: Int,
        longRes: Int,
        action: RoutineActionType,
        token: String,
    ): ShortcutInfo = ShortcutInfo.Builder(context, id)
        .setShortLabel(context.getString(shortRes).take(24))
        .setLongLabel(context.getString(longRes).take(60))
        .setIcon(Icon.createWithResource(context, R.drawable.ic_firewall))
        .setIntent(buildRoutineIntent(context, component, action, token, null))
        .build()

    private fun buildRoutineIntent(
        context: Context,
        component: ComponentName,
        action: RoutineActionType,
        token: String,
        profileId: String?,
    ): Intent = Intent(FirewallRoutinePolicy.ACTION_ROUTINE)
        .setPackage(context.packageName)
        .setComponent(component)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        .putExtra(FirewallRoutinePolicy.EXTRA_ROUTINE_ACTION, action.key)
        .putExtra(FirewallRoutinePolicy.EXTRA_TOKEN, token)
        .apply {
            if (!profileId.isNullOrBlank()) {
                putExtra(FirewallRoutinePolicy.EXTRA_PROFILE_ID, profileId)
            }
        }

    private fun resolveHostActivity(context: Context): ComponentName? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        return launch?.component
    }
}
