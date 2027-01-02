package com.dexadvanced.firewall

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * Atomic module-private persistence for the Firewall ownership journal and recovery audit log.
 * Corrupt JSON is flagged explicitly instead of silently discarded so recovery checks fail safe.
 */
object FirewallStore {
    private const val DIR_NAME = "firewall"
    private const val FILE_NAME = "journal.json"
    private const val MAX_STORE_BYTES = 512 * 1024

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
            val file = storeFile(context)
            file.delete()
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
                    .put("verified", rule.verified),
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
                    rulesMap[uid] = OwnedRule(
                        uid = uid,
                        userId = item.optInt("userId", FirewallSafetyPolicy.userIdOf(uid)),
                        packageName = pkg,
                        label = item.optString("label", pkg).ifBlank { pkg },
                        initialEnabled = item.optBoolean("initialEnabled", true),
                        appliedAtMs = item.optLong("appliedAtMs", 0L),
                        verified = item.optBoolean("verified", true),
                    )
                }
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
