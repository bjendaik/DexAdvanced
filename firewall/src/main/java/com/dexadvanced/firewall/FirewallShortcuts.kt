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
 * DEV8 publishes ONLY two shortcut types:
 * 1. `fw_firewall` — Firewall (explicit START phase; no blind toggle).
 * 2. `fw_profile_<id>` — One shortcut per user profile (stable ID, auto-synced on create/rename/delete).
 *
 * Safety invariants:
 * - Only manages shortcuts prefixed with `fw_`. Never removes or overwrites other modules' shortcuts.
 * - Computes available slot budget AFTER counting existing non-`fw_` shortcuts and reports overflow.
 * - Always removes legacy DEV4–DEV7 shortcuts (`fw_enable`, `fw_pause`, `fw_restore_prev`, `fw_restore_all`).
 */
object FirewallShortcuts {

    fun isAvailable(context: Context): Boolean =
        context.getSystemService(ShortcutManager::class.java) != null

    /**
     * Synchronizes dynamic shortcuts matching the current Firewall & Profile configuration.
     * Returns detailed slot accounting so UI warns cleanly when Android's shortcut cap is exceeded.
     */
    fun sync(context: Context, store: FirewallStoreState): ShortcutSyncStatus {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return ShortcutSyncStatus()
        val app = context.applicationContext ?: context
        val config = store.routineConfig
        val maxCount = manager.maxShortcutCountPerActivity

        val existing = runCatching { manager.dynamicShortcuts }.getOrDefault(emptyList())
        val existingFwIds = existing
            .map { it.id }
            .filter { FirewallRoutinePolicy.isFirewallShortcutId(it) }
        val otherCount = existing.count { !FirewallRoutinePolicy.isFirewallShortcutId(it.id) }

        if (!config.enabled || config.shortcutToken.isBlank()) {
            if (existingFwIds.isNotEmpty()) {
                runCatching { manager.removeDynamicShortcuts(existingFwIds) }
            }
            return FirewallRoutinePolicy.computeSyncStatus(
                desiredCount = 0,
                publishedCount = 0,
                maxPerActivity = maxCount,
                otherModuleCount = otherCount,
            )
        }

        val launchComponent = resolveHostActivity(app) ?: return ShortcutSyncStatus(
            maxPerActivity = maxCount,
            otherModuleCount = otherCount,
        )
        val candidates = mutableListOf<ShortcutInfo>()

        // Type 1: Firewall shortcut (explicit START phase).
        if (config.allowFirewallShortcut) {
            val shortLabel = app.getString(R.string.fw_shortcut_firewall_short).take(24)
            val longLabel = app.getString(R.string.fw_shortcut_firewall_long).take(60)
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.SHORTCUT_FIREWALL)
                    .setShortLabel(shortLabel)
                    .setLongLabel(longLabel)
                    .setIcon(Icon.createWithResource(app, R.drawable.ic_firewall))
                    .setIntent(
                        buildRoutineIntent(
                            app, launchComponent,
                            RoutineActionType.FIREWALL, RoutineEventPhase.START,
                            config.shortcutToken, null,
                        ),
                    )
                    .build(),
            )
        }

        // Type 2: One shortcut per user-created profile (stable ID independent of name).
        for (profile in store.profiles) {
            if (profile.id in config.disabledProfileIds) continue
            val shortLabel = app.getString(R.string.fw_shortcut_profile_short, profile.name).take(24)
            val longLabel = app.getString(R.string.fw_shortcut_profile_long, profile.name).take(60)
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.profileShortcutId(profile.id))
                    .setShortLabel(shortLabel)
                    .setLongLabel(longLabel)
                    .setIcon(Icon.createWithResource(app, R.drawable.ic_fw_profile))
                    .setIntent(
                        buildRoutineIntent(
                            app, launchComponent,
                            RoutineActionType.PROFILE, RoutineEventPhase.START,
                            config.shortcutToken, profile.id,
                        ),
                    )
                    .build(),
            )
        }

        val allowedIds = FirewallRoutinePolicy.selectShortcutSlots(
            desiredIds = candidates.map { it.id },
            maxPerActivity = maxCount,
            otherModuleShortcutCount = otherCount,
        ).toSet()

        val toPublish = candidates.filter { it.id in allowedIds }
        val toRemove = (existingFwIds + FirewallRoutinePolicy.LEGACY_SHORTCUT_IDS)
            .distinct()
            .filter { it !in allowedIds }
        if (toRemove.isNotEmpty()) {
            runCatching { manager.removeDynamicShortcuts(toRemove) }
        }
        if (toPublish.isNotEmpty()) {
            runCatching { manager.addDynamicShortcuts(toPublish) }
        }
        return FirewallRoutinePolicy.computeSyncStatus(
            desiredCount = candidates.size,
            publishedCount = toPublish.size,
            maxPerActivity = maxCount,
            otherModuleCount = otherCount,
        )
    }

    /** Removes ONLY Firewall-owned dynamic shortcuts, leaving every other module untouched. */
    fun removeAllFirewallShortcuts(context: Context) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val fwIds = runCatching { manager.dynamicShortcuts }.getOrDefault(emptyList())
            .map { it.id }
            .filter { FirewallRoutinePolicy.isFirewallShortcutId(it) }
            .plus(FirewallRoutinePolicy.LEGACY_SHORTCUT_IDS)
            .distinct()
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

    private fun buildRoutineIntent(
        context: Context,
        component: ComponentName,
        action: RoutineActionType,
        phase: RoutineEventPhase,
        token: String,
        profileId: String?,
    ): Intent = Intent(FirewallRoutinePolicy.ACTION_ROUTINE)
        .setPackage(context.packageName)
        .setComponent(component)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        .putExtra(FirewallRoutinePolicy.EXTRA_ROUTINE_ACTION, action.key)
        .putExtra(FirewallRoutinePolicy.EXTRA_ROUTINE_PHASE, phase.key)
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
