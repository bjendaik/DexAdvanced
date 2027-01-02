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
 * DEV9 publishes explicit ON/OFF pairs for only two shortcut types:
 * 1. Firewall: `fw_firewall_on` (START) and `fw_firewall_off` (STOP).
 * 2. Profile: `fw_profile_on_<id>` (START) and `fw_profile_off_<id>` (STOP) per enabled profile,
 *    auto-synced on profile create, rename, and delete using stable UUID IDs.
 *
 * Safety invariants:
 * - Only manages shortcuts prefixed with `fw_`. Never removes or overwrites other modules' shortcuts.
 * - Computes available slot budget AFTER counting existing non-`fw_` shortcuts and reports overflow.
 * - Always removes legacy DEV4–DEV8 shortcuts (`fw_enable`, `fw_pause`, `fw_restore_prev`,
 *   `fw_restore_all`, `fw_firewall`, and single `fw_profile_<id>`).
 */
object FirewallShortcuts {

    private const val MAX_SHORT_LABEL_LEN = 36
    private const val MAX_LONG_LABEL_LEN = 64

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

        // Type 1: Firewall explicit ON / OFF pair.
        if (config.allowFirewallShortcut) {
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.SHORTCUT_FIREWALL_ON)
                    .setShortLabel(app.getString(R.string.fw_shortcut_firewall_on_short).take(MAX_SHORT_LABEL_LEN))
                    .setLongLabel(app.getString(R.string.fw_shortcut_firewall_on_long).take(MAX_LONG_LABEL_LEN))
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
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.SHORTCUT_FIREWALL_OFF)
                    .setShortLabel(app.getString(R.string.fw_shortcut_firewall_off_short).take(MAX_SHORT_LABEL_LEN))
                    .setLongLabel(app.getString(R.string.fw_shortcut_firewall_off_long).take(MAX_LONG_LABEL_LEN))
                    .setIcon(Icon.createWithResource(app, R.drawable.ic_firewall))
                    .setIntent(
                        buildRoutineIntent(
                            app, launchComponent,
                            RoutineActionType.FIREWALL, RoutineEventPhase.STOP,
                            config.shortcutToken, null,
                        ),
                    )
                    .build(),
            )
        }

        // Type 2: Explicit ON / OFF pair per user-created profile (stable ID independent of name).
        for (profile in store.profiles) {
            if (profile.id in config.disabledProfileIds) continue
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.profileOnShortcutId(profile.id))
                    .setShortLabel(app.getString(R.string.fw_shortcut_profile_on_short, profile.name).take(MAX_SHORT_LABEL_LEN))
                    .setLongLabel(app.getString(R.string.fw_shortcut_profile_on_long, profile.name).take(MAX_LONG_LABEL_LEN))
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
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.profileOffShortcutId(profile.id))
                    .setShortLabel(app.getString(R.string.fw_shortcut_profile_off_short, profile.name).take(MAX_SHORT_LABEL_LEN))
                    .setLongLabel(app.getString(R.string.fw_shortcut_profile_off_long, profile.name).take(MAX_LONG_LABEL_LEN))
                    .setIcon(Icon.createWithResource(app, R.drawable.ic_fw_profile))
                    .setIntent(
                        buildRoutineIntent(
                            app, launchComponent,
                            RoutineActionType.PROFILE, RoutineEventPhase.STOP,
                            config.shortcutToken, profile.id,
                        ),
                    )
                    .build(),
            )
        }

        // Type 3: Opt-in explicit Enable / Restore pairs for user-enabled Private DNS configs.
        for (entry in config.dnsShortcuts) {
            if (!entry.enabled) continue
            if (PrivateDnsPolicy.resolveConfig(entry.config) == null) continue
            val dnsLabel = formatDnsShortcutLabel(app, entry.config.preset)
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.dnsOnShortcutId(entry.key))
                    .setShortLabel(app.getString(R.string.fw_shortcut_dns_on_short, dnsLabel).take(MAX_SHORT_LABEL_LEN))
                    .setLongLabel(app.getString(R.string.fw_shortcut_dns_on_long, dnsLabel).take(MAX_LONG_LABEL_LEN))
                    .setIcon(Icon.createWithResource(app, R.drawable.ic_fw_dns))
                    .setIntent(
                        buildRoutineIntent(
                            app, launchComponent,
                            RoutineActionType.DNS, RoutineEventPhase.START,
                            config.shortcutToken, profileId = null, dnsKey = entry.key,
                        ),
                    )
                    .build(),
            )
            candidates.add(
                ShortcutInfo.Builder(app, FirewallRoutinePolicy.dnsOffShortcutId(entry.key))
                    .setShortLabel(app.getString(R.string.fw_shortcut_dns_off_short, dnsLabel).take(MAX_SHORT_LABEL_LEN))
                    .setLongLabel(app.getString(R.string.fw_shortcut_dns_off_long, dnsLabel).take(MAX_LONG_LABEL_LEN))
                    .setIcon(Icon.createWithResource(app, R.drawable.ic_fw_dns))
                    .setIntent(
                        buildRoutineIntent(
                            app, launchComponent,
                            RoutineActionType.DNS, RoutineEventPhase.STOP,
                            config.shortcutToken, profileId = null, dnsKey = entry.key,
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
            manager.removeDynamicShortcuts(
                listOf(
                    FirewallRoutinePolicy.profileOnShortcutId(profileId),
                    FirewallRoutinePolicy.profileOffShortcutId(profileId),
                    FirewallRoutinePolicy.legacyProfileShortcutId(profileId),
                ),
            )
        }
    }

    private fun formatDnsShortcutLabel(context: Context, preset: PrivateDnsPreset): String = when (preset) {
        PrivateDnsPreset.OFF -> context.getString(R.string.fw_dns_preset_off)
        PrivateDnsPreset.AUTOMATIC -> context.getString(R.string.fw_dns_preset_auto)
        PrivateDnsPreset.CLOUDFLARE -> context.getString(R.string.fw_dns_preset_cloudflare)
        PrivateDnsPreset.GOOGLE -> context.getString(R.string.fw_dns_preset_google)
        PrivateDnsPreset.ADGUARD -> context.getString(R.string.fw_dns_preset_adguard)
        PrivateDnsPreset.QUAD9 -> context.getString(R.string.fw_dns_preset_quad9)
        PrivateDnsPreset.NEXTDNS -> context.getString(R.string.fw_dns_preset_nextdns)
        PrivateDnsPreset.CUSTOM -> context.getString(R.string.fw_dns_preset_custom)
    }

    private fun buildRoutineIntent(
        context: Context,
        component: ComponentName,
        action: RoutineActionType,
        phase: RoutineEventPhase,
        token: String,
        profileId: String?,
        dnsKey: String? = null,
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
            if (!dnsKey.isNullOrBlank()) {
                putExtra(FirewallRoutinePolicy.EXTRA_DNS_KEY, dnsKey)
            }
        }

    private fun resolveHostActivity(context: Context): ComponentName? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        return launch?.component
    }
}
