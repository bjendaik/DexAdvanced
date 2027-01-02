package com.dexadvanced.firewall

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * Atomic module-private persistence for the Firewall ownership journal, temporary block timers,
 * profiles, Samsung Modes & Routines configuration, and recovery audit log.
 * Backward-compatibly migrates schema v1 -> v2.
 * Corrupt JSON is flagged explicitly instead of silently discarded so recovery checks fail safe.
 */
object FirewallStore {
    private const val DIR_NAME = "firewall"
    private const val FILE_NAME = "journal.json"
    private const val MAX_STORE_BYTES = 1024 * 1024

    private val lock = Any()

    fun load(context: Context): FirewallStoreState = synchronized(lock) {
        val file = storeFile(context)
        val raw = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return FirewallStoreState()
        } catch (_: Throwable) {
            return FirewallStoreState(corrupted = true)
        }
        if (raw.isEmpty()) return FirewallStoreState()
        if (raw.size > MAX_STORE_BYTES) return FirewallStoreState(corrupted = true)
        return decode(raw.toString(Charsets.UTF_8))
    }

    fun save(context: Context, state: FirewallStoreState): Result<Unit> = synchronized(lock) {
        runCatching {
            val encoded = encode(state).toString(2).toByteArray(Charsets.UTF_8)
            check(encoded.size <= MAX_STORE_BYTES) { "Firewall journal exceeds size limit" }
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

    fun clear(context: Context): Result<Unit> = synchronized(lock) {
        runCatching {
            storeFile(context).delete()
        }
    }

    fun encode(state: FirewallStoreState): JSONObject {
        val rulesObj = JSONObject()
        state.ownedRules.values.sortedBy { it.uid }.forEach { rule ->
            rulesObj.put(
                rule.uid.toString(),
                JSONObject()
                    .put("uid", rule.uid)
                    .put("userId", rule.userId)
                    .put("packageName", rule.packageName)
                    .put("label", rule.label)
                    .put("initialEnabled", rule.initialEnabled)
                    .put("appliedAtMs", rule.appliedAtMs)
                    .put("verified", rule.verified)
                    .put("sourceAppId", rule.effectiveAppId)
                    .put("affectedUids", JSONArray().apply {
                        rule.allOwnedUids.sorted().forEach { put(it) }
                    }),
            )
        }

        val manualArray = JSONArray().apply {
            state.manualBlockedUids.sorted().forEach { put(it) }
        }

        val tempObj = JSONObject()
        state.tempBlocks.values.sortedBy { it.uid }.forEach { rule ->
            tempObj.put(
                rule.uid.toString(),
                JSONObject()
                    .put("uid", rule.uid)
                    .put("userId", rule.userId)
                    .put("packageName", rule.packageName)
                    .put("label", rule.label)
                    .put("durationMinutes", rule.durationMinutes)
                    .put("startedAtElapsedMs", rule.startedAtElapsedMs)
                    .put("expiresAtElapsedMs", rule.expiresAtElapsedMs)
                    .put("expiresAtWallMs", rule.expiresAtWallMs)
                    .put("bootId", rule.bootId)
                    .put("pendingRestore", rule.pendingRestore),
            )
        }

        val profilesArray = JSONArray()
        state.profiles.take(FirewallStoreState.MAX_PROFILES).forEach { profile ->
            val pObj = JSONObject()
                .put("id", profile.id)
                .put("name", profile.name)
                .put("blockedPackages", JSONArray().apply {
                    profile.blockedPackages.sorted().forEach { put(it) }
                })
                .put("createdAtMs", profile.createdAtMs)
                .put("updatedAtMs", profile.updatedAtMs)
            profile.dnsConfig?.let { dc ->
                pObj.put(
                    "dnsConfig",
                    JSONObject()
                        .put("preset", dc.preset.key)
                        .put("customHostname", dc.customHostname),
                )
            }
            profilesArray.put(pObj)
        }

        val rc = state.routineConfig
        val dnsShortcutsArr = JSONArray()
        rc.dnsShortcuts.take(PrivateDnsPolicy.MAX_DNS_SHORTCUT_ENTRIES).forEach { entry ->
            dnsShortcutsArr.put(
                JSONObject()
                    .put("key", entry.key)
                    .put("enabled", entry.enabled)
                    .put("preset", entry.config.preset.key)
                    .put("customHostname", entry.config.customHostname),
            )
        }
        val routineObj = JSONObject()
            .put("enabled", rc.enabled)
            .put("allowFirewallShortcut", rc.allowFirewallShortcut)
            .put("disabledProfileIds", JSONArray().apply { rc.disabledProfileIds.sorted().forEach { put(it) } })
            .put("dnsShortcuts", dnsShortcutsArr)
            .put("shortcutToken", rc.shortcutToken)
            .put("lastActionSummary", rc.lastActionSummary)
            .put("lastActionAtMs", rc.lastActionAtMs)

        val dj = state.dnsJournal
        val dnsLeasesArr = JSONArray()
        dj.ownerStack.forEach { lease ->
            dnsLeasesArr.put(
                JSONObject()
                    .put("ownerKey", lease.ownerKey)
                    .put("mode", lease.mode)
                    .put("specifier", lease.specifier ?: JSONObject.NULL),
            )
        }
        val dnsJournalObj = JSONObject()
            .put("owned", dj.owned)
            .put("previousMode", dj.previousMode ?: JSONObject.NULL)
            .put("previousSpecifier", dj.previousSpecifier ?: JSONObject.NULL)
            .put("appliedMode", dj.appliedMode ?: JSONObject.NULL)
            .put("appliedSpecifier", dj.appliedSpecifier ?: JSONObject.NULL)
            .put("ownerStack", dnsLeasesArr)
            .put("pendingRestore", dj.pendingRestore)
            .put("externalConflictDetected", dj.externalConflictDetected)
            .put("updatedAtMs", dj.updatedAtMs)

        val ac = state.autoDnsConfig
        val autoRulesArr = JSONArray()
        ac.rules.take(AutoDnsConfig.MAX_RULES).forEach { rule ->
            autoRulesArr.put(
                JSONObject()
                    .put("packageName", rule.packageName)
                    .put("userId", rule.userId)
                    .put("label", rule.label)
                    .put("preset", rule.dnsConfig.preset.key)
                    .put("customHostname", rule.dnsConfig.customHostname),
            )
        }
        val autoDnsObj = JSONObject()
            .put("enabled", ac.enabled)
            .put("rules", autoRulesArr)
        ac.defaultDnsConfig?.let { dc ->
            autoDnsObj.put(
                "defaultDnsConfig",
                JSONObject()
                    .put("preset", dc.preset.key)
                    .put("customHostname", dc.customHostname),
            )
        }

        val eventsArray = JSONArray()
        state.events.take(FirewallStoreState.MAX_EVENTS).forEach { ev ->
            eventsArray.put(
                JSONObject()
                    .put("timestampMs", ev.timestampMs)
                    .put("action", ev.action)
                    .put("packageName", ev.packageName)
                    .put("uid", ev.uid)
                    .put("result", ev.result)
                    .put("detail", ev.detail),
            )
        }

        return JSONObject()
            .put("schemaVersion", FirewallStoreState.CURRENT_SCHEMA_VERSION)
            .put("bootId", state.bootId)
            .put("initialChain3Enabled", state.initialChain3Enabled ?: JSONObject.NULL)
            .put("moduleActivatedChain3", state.moduleActivatedChain3)
            .put("ownedRules", rulesObj)
            .put("manualBlockedUids", manualArray)
            .put("tempBlocks", tempObj)
            .put("profiles", profilesArray)
            .put("activeProfileId", state.activeProfileId ?: JSONObject.NULL)
            .put("previousProfileId", state.previousProfileId ?: JSONObject.NULL)
            .put("activeProfileAppliedByRoutine", state.activeProfileAppliedByRoutine)
            .put("pausedByRoutine", state.pausedByRoutine)
            .put("firewallRoutineActive", state.firewallRoutineActive)
            .put("activeProfileRoutineStack", JSONArray().apply { state.activeProfileRoutineStack.forEach { put(it) } })
            .put("preRoutineProfileId", state.preRoutineProfileId ?: JSONObject.NULL)
            .put("preRoutinePaused", state.preRoutinePaused)
            .put("routinePendingReconcile", state.routinePendingReconcile)
            .put("routineConfig", routineObj)
            .put("dnsJournal", dnsJournalObj)
            .put("autoDnsConfig", autoDnsObj)
            .put("events", eventsArray)
    }

    fun decode(rawJson: String): FirewallStoreState {
        if (rawJson.isBlank()) return FirewallStoreState()
        val root = try {
            JSONObject(rawJson)
        } catch (_: Throwable) {
            return FirewallStoreState(corrupted = true)
        }

        return try {
            val schema = root.optInt("schemaVersion", 1)
            if (schema < 1 || schema > FirewallStoreState.CURRENT_SCHEMA_VERSION + 1) {
                return FirewallStoreState(corrupted = true)
            }
            val bootId = root.optString("bootId", "").trim()
            val initialChain3 = if (!root.has("initialChain3Enabled") || root.isNull("initialChain3Enabled")) {
                null
            } else {
                root.getBoolean("initialChain3Enabled")
            }
            val activated = root.optBoolean("moduleActivatedChain3", false)

            val rulesMap = LinkedHashMap<Int, OwnedRule>()
            val rulesObj = root.optJSONObject("ownedRules")
            if (rulesObj != null) {
                val keys = rulesObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = rulesObj.optJSONObject(key) ?: continue
                    val uid = item.optInt("uid", key.toIntOrNull() ?: -1)
                    val pkg = item.optString("packageName", "").trim()
                    if (uid < 0 || !FirewallCommandParser.isValidPackageName(pkg)) continue
                    val sourceAppId = item.optInt("sourceAppId", FirewallSafetyPolicy.appIdOf(uid))
                    val affectedSet = LinkedHashSet<Int>()
                    val affArr = item.optJSONArray("affectedUids")
                    if (affArr != null) {
                        for (j in 0 until affArr.length()) {
                            val a = affArr.optInt(j, -1)
                            if (a >= 0 && FirewallSafetyPolicy.appIdOf(a) == sourceAppId) {
                                affectedSet.add(a)
                            }
                        }
                    }
                    // Migration from schema v1/v2 (DEV6): never auto-claim sibling UIDs!
                    affectedSet.add(uid)
                    rulesMap[uid] = OwnedRule(
                        uid = uid,
                        userId = item.optInt("userId", FirewallSafetyPolicy.userIdOf(uid)),
                        packageName = pkg,
                        label = item.optString("label", pkg).ifBlank { pkg },
                        initialEnabled = item.optBoolean("initialEnabled", true),
                        appliedAtMs = item.optLong("appliedAtMs", 0L),
                        verified = item.optBoolean("verified", true),
                        affectedUids = affectedSet,
                        sourceAppId = sourceAppId,
                    )
                }
            }

            // Schema v1 migration: treat existing owned rules as manual blocks.
            val manualUids = LinkedHashSet<Int>()
            if (root.has("manualBlockedUids")) {
                val manualArr = root.optJSONArray("manualBlockedUids")
                if (manualArr != null) {
                    for (i in 0 until manualArr.length()) {
                        val u = manualArr.optInt(i, -1)
                        if (u >= 0) manualUids.add(u)
                    }
                }
            } else if (schema == 1) {
                manualUids.addAll(rulesMap.keys)
            }

            val tempMap = LinkedHashMap<Int, TempBlockRule>()
            val tempObj = root.optJSONObject("tempBlocks")
            if (tempObj != null) {
                val keys = tempObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = tempObj.optJSONObject(key) ?: continue
                    val uid = item.optInt("uid", key.toIntOrNull() ?: -1)
                    val pkg = item.optString("packageName", "").trim()
                    if (uid < 0 || !FirewallCommandParser.isValidPackageName(pkg)) continue
                    tempMap[uid] = TempBlockRule(
                        uid = uid,
                        userId = item.optInt("userId", FirewallSafetyPolicy.userIdOf(uid)),
                        packageName = pkg,
                        label = item.optString("label", pkg).ifBlank { pkg },
                        durationMinutes = item.optInt("durationMinutes", 15).coerceAtLeast(1),
                        startedAtElapsedMs = item.optLong("startedAtElapsedMs", 0L),
                        expiresAtElapsedMs = item.optLong("expiresAtElapsedMs", 0L),
                        expiresAtWallMs = item.optLong("expiresAtWallMs", 0L),
                        bootId = item.optString("bootId", "").trim(),
                        pendingRestore = item.optBoolean("pendingRestore", false),
                    )
                }
            }

            val profilesList = mutableListOf<FirewallProfile>()
            val seenProfileIds = HashSet<String>()
            val profilesArr = root.optJSONArray("profiles")
            if (profilesArr != null) {
                val limit = minOf(profilesArr.length(), FirewallStoreState.MAX_PROFILES)
                for (i in 0 until limit) {
                    val o = profilesArr.optJSONObject(i) ?: continue
                    val pid = o.optString("id", "").trim()
                    val name = FirewallRulePolicy.sanitizeProfileName(o.optString("name", ""))
                    if (pid.isEmpty() || name.isEmpty() || !seenProfileIds.add(pid)) continue
                    val pkgSet = LinkedHashSet<String>()
                    val pkgsArr = o.optJSONArray("blockedPackages")
                    if (pkgsArr != null) {
                        for (j in 0 until pkgsArr.length()) {
                            val p = pkgsArr.optString(j, "").trim()
                            if (FirewallCommandParser.isValidPackageName(p)) pkgSet.add(p)
                        }
                    }
                    val dnsObj = o.optJSONObject("dnsConfig")
                    val dnsConfig = dnsObj?.let { d ->
                        val preset = PrivateDnsPreset.fromKey(d.optString("preset", ""))
                        val customHost = d.optString("customHostname", "").trim().lowercase()
                        if (preset != null) {
                            val candidate = PrivateDnsConfig(preset, customHost)
                            if (PrivateDnsPolicy.resolveConfig(candidate) != null) candidate else null
                        } else {
                            null
                        }
                    }
                    profilesList.add(
                        FirewallProfile(
                            id = pid,
                            name = name,
                            blockedPackages = pkgSet,
                            dnsConfig = dnsConfig,
                            createdAtMs = o.optLong("createdAtMs", 0L),
                            updatedAtMs = o.optLong("updatedAtMs", 0L),
                        ),
                    )
                }
            }

            val activeProfileId = if (!root.has("activeProfileId") || root.isNull("activeProfileId")) {
                null
            } else {
                root.optString("activeProfileId", "").trim().takeIf { id -> profilesList.any { it.id == id } }
            }
            val previousProfileId = if (!root.has("previousProfileId") || root.isNull("previousProfileId")) {
                null
            } else {
                root.optString("previousProfileId", "").trim().takeIf { id -> profilesList.any { it.id == id } }
            }

            val routineObj = root.optJSONObject("routineConfig")
            val routineConfig = if (routineObj != null) {
                val disabledIds = LinkedHashSet<String>()
                if (routineObj.has("disabledProfileIds")) {
                    val dArr = routineObj.optJSONArray("disabledProfileIds")
                    if (dArr != null) {
                        for (i in 0 until dArr.length()) {
                            val pid = dArr.optString(i, "").trim()
                            if (profilesList.any { it.id == pid }) disabledIds.add(pid)
                        }
                    }
                }
                val dnsShortcutsList = mutableListOf<DnsShortcutEntry>()
                val seenDnsKeys = HashSet<String>()
                val dnsArr = routineObj.optJSONArray("dnsShortcuts")
                if (dnsArr != null) {
                    val dLimit = minOf(dnsArr.length(), PrivateDnsPolicy.MAX_DNS_SHORTCUT_ENTRIES)
                    for (i in 0 until dLimit) {
                        val dObj = dnsArr.optJSONObject(i) ?: continue
                        val key = dObj.optString("key", "").trim().lowercase()
                        val preset = PrivateDnsPreset.fromKey(dObj.optString("preset", ""))
                        val customHost = dObj.optString("customHostname", "").trim().lowercase()
                        if (!PrivateDnsPolicy.isValidShortcutKey(key) || preset == null || !seenDnsKeys.add(key)) continue
                        val cfg = PrivateDnsConfig(preset, customHost)
                        if (PrivateDnsPolicy.resolveConfig(cfg) == null) continue
                        dnsShortcutsList.add(
                            DnsShortcutEntry(
                                key = key,
                                config = cfg,
                                enabled = dObj.optBoolean("enabled", false),
                            ),
                        )
                    }
                }
                RoutineIntegrationConfig(
                    enabled = routineObj.optBoolean("enabled", false),
                    allowFirewallShortcut = routineObj.optBoolean("allowFirewallShortcut", true),
                    disabledProfileIds = disabledIds,
                    dnsShortcuts = dnsShortcutsList,
                    shortcutToken = routineObj.optString("shortcutToken", "").trim(),
                    lastActionSummary = routineObj.optString("lastActionSummary", "").trim(),
                    lastActionAtMs = routineObj.optLong("lastActionAtMs", 0L),
                )
            } else {
                RoutineIntegrationConfig()
            }

            val dnsJournalObj = root.optJSONObject("dnsJournal")
            val dnsJournal = if (dnsJournalObj != null) {
                val leases = mutableListOf<PrivateDnsLease>()
                val lArr = dnsJournalObj.optJSONArray("ownerStack")
                if (lArr != null) {
                    for (i in 0 until lArr.length()) {
                        val lObj = lArr.optJSONObject(i) ?: continue
                        val ownerKey = lObj.optString("ownerKey", "").trim()
                        val mode = PrivateDnsPolicy.parsePrivateDnsMode(
                            if (lObj.isNull("mode")) null else lObj.optString("mode", ""),
                        )
                        val spec = PrivateDnsPolicy.parsePrivateDnsSpecifier(
                            if (lObj.isNull("specifier")) null else lObj.optString("specifier", ""),
                        )
                        if (ownerKey.isNotEmpty() && mode != null) {
                            leases.add(PrivateDnsLease(ownerKey, mode, spec))
                        }
                    }
                }
                PrivateDnsJournal(
                    owned = dnsJournalObj.optBoolean("owned", false),
                    previousMode = PrivateDnsPolicy.parsePrivateDnsMode(
                        if (dnsJournalObj.isNull("previousMode")) null else dnsJournalObj.optString("previousMode", ""),
                    ),
                    previousSpecifier = PrivateDnsPolicy.parsePrivateDnsSpecifier(
                        if (dnsJournalObj.isNull("previousSpecifier")) null else dnsJournalObj.optString("previousSpecifier", ""),
                    ),
                    appliedMode = PrivateDnsPolicy.parsePrivateDnsMode(
                        if (dnsJournalObj.isNull("appliedMode")) null else dnsJournalObj.optString("appliedMode", ""),
                    ),
                    appliedSpecifier = PrivateDnsPolicy.parsePrivateDnsSpecifier(
                        if (dnsJournalObj.isNull("appliedSpecifier")) null else dnsJournalObj.optString("appliedSpecifier", ""),
                    ),
                    ownerStack = leases,
                    pendingRestore = dnsJournalObj.optBoolean("pendingRestore", false),
                    externalConflictDetected = dnsJournalObj.optBoolean("externalConflictDetected", false),
                    updatedAtMs = dnsJournalObj.optLong("updatedAtMs", 0L),
                )
            } else {
                PrivateDnsJournal()
            }

            val autoDnsObj = root.optJSONObject("autoDnsConfig")
            val autoDnsConfig = if (autoDnsObj != null) {
                val defObj = autoDnsObj.optJSONObject("defaultDnsConfig")
                val defCfg = defObj?.let { d ->
                    val preset = PrivateDnsPreset.fromKey(d.optString("preset", ""))
                    val customHost = d.optString("customHostname", "").trim().lowercase()
                    if (preset != null) {
                        val candidate = PrivateDnsConfig(preset, customHost)
                        if (PrivateDnsPolicy.resolveConfig(candidate) != null) candidate else null
                    } else null
                }
                val ruleList = mutableListOf<AutoDnsRule>()
                val seenIds = HashSet<String>()
                val rArr = autoDnsObj.optJSONArray("rules")
                if (rArr != null) {
                    val limit = minOf(rArr.length(), AutoDnsConfig.MAX_RULES)
                    for (i in 0 until limit) {
                        val rObj = rArr.optJSONObject(i) ?: continue
                        val pkg = rObj.optString("packageName", "").trim()
                        val uid = rObj.optInt("userId", 0)
                        val label = rObj.optString("label", pkg).trim().ifBlank { pkg }
                        val preset = PrivateDnsPreset.fromKey(rObj.optString("preset", "")) ?: continue
                        val customHost = rObj.optString("customHostname", "").trim().lowercase()
                        if (!FirewallCommandParser.isValidPackageName(pkg) || uid < 0) continue
                        val cfg = PrivateDnsConfig(preset, customHost)
                        if (PrivateDnsPolicy.resolveConfig(cfg) == null) continue
                        val rule = AutoDnsRule(pkg, uid, label, cfg)
                        if (seenIds.add(rule.id)) ruleList.add(rule)
                    }
                }
                AutoDnsConfig(
                    enabled = autoDnsObj.optBoolean("enabled", false),
                    defaultDnsConfig = defCfg,
                    rules = ruleList,
                )
            } else {
                AutoDnsConfig()
            }

            val routineStack = mutableListOf<String>()
            val stackArr = root.optJSONArray("activeProfileRoutineStack")
            if (stackArr != null) {
                for (i in 0 until stackArr.length()) {
                    val pid = stackArr.optString(i, "").trim()
                    if (profilesList.any { it.id == pid } && pid !in routineStack) {
                        routineStack.add(pid)
                    }
                }
            }
            val preRoutineProfileId = if (!root.has("preRoutineProfileId") || root.isNull("preRoutineProfileId")) {
                null
            } else {
                root.optString("preRoutineProfileId", "").trim().takeIf { id -> profilesList.any { it.id == id } }
            }

            val eventsList = mutableListOf<FirewallAuditEvent>()
            val eventsArr = root.optJSONArray("events")
            if (eventsArr != null) {
                val limit = minOf(eventsArr.length(), FirewallStoreState.MAX_EVENTS)
                for (i in 0 until limit) {
                    val ev = eventsArr.optJSONObject(i) ?: continue
                    eventsList.add(
                        FirewallAuditEvent(
                            timestampMs = ev.optLong("timestampMs", 0L),
                            action = ev.optString("action", "INFO"),
                            packageName = ev.optString("packageName", ""),
                            uid = ev.optInt("uid", -1),
                            result = ev.optString("result", ""),
                            detail = ev.optString("detail", ""),
                        ),
                    )
                }
            }

            FirewallStoreState(
                schemaVersion = FirewallStoreState.CURRENT_SCHEMA_VERSION,
                bootId = bootId,
                initialChain3Enabled = initialChain3,
                moduleActivatedChain3 = activated,
                ownedRules = rulesMap,
                manualBlockedUids = manualUids,
                tempBlocks = tempMap,
                profiles = profilesList,
                activeProfileId = activeProfileId,
                previousProfileId = previousProfileId,
                activeProfileAppliedByRoutine = root.optBoolean("activeProfileAppliedByRoutine", false),
                pausedByRoutine = root.optBoolean("pausedByRoutine", false),
                firewallRoutineActive = root.optBoolean("firewallRoutineActive", false),
                activeProfileRoutineStack = routineStack,
                preRoutineProfileId = preRoutineProfileId,
                preRoutinePaused = root.optBoolean("preRoutinePaused", false),
                routinePendingReconcile = root.optBoolean("routinePendingReconcile", false),
                routineConfig = routineConfig,
                dnsJournal = dnsJournal,
                autoDnsConfig = autoDnsConfig,
                events = eventsList,
                corrupted = false,
            )
        } catch (_: Throwable) {
            FirewallStoreState(corrupted = true)
        }
    }

    private fun storeFile(context: Context): AtomicFile {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        return AtomicFile(File(dir, FILE_NAME))
    }
}
