package com.chargingdisplay.test

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.IBinder
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Base-resident recovery provider for battery protection journals so recovery remains possible
 * after crash, force-stop, or even if the optional bypass split was uninstalled.
 */
object BypassRecoveryProvider : RecoveryRegistry.Provider {
    private const val PREFS_CONTROL = "usb_bypass_journal"
    private const val KEY_LEGACY = "restore_pass_through_to_0"

    fun register() {
        CoreServices.recovery().register(this)
    }

    override fun moduleId(): String = "bypass"
    override fun canRecoverOnPackageChange(): Boolean = true

    override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
        val c = (context as? Context)?.applicationContext ?: return emptyList()
        val items = mutableListOf<RecoveryRegistry.Item>()
        val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY && BatteryTrial.supported()

        if (BatteryTrial.pending(c)) {
            items += RecoveryRegistry.Item(
                "bypass.trial",
                "bypass",
                "Battery Protection Trial",
                "Pending battery protection restoration in lab_battery_recovery_v1.",
                true,
                shizukuReady,
                false,
                "Connect Shizuku ADB shell or restore Samsung Battery Protection manually in Settings > Battery.",
            )
        }

        val controlPrefs = c.getSharedPreferences(PREFS_CONTROL, Context.MODE_PRIVATE)
        val changes = readControlJournal(controlPrefs)
        val legacy = controlPrefs.getBoolean(KEY_LEGACY, false)
        val corrupted = hasCorruptedControlEntries(controlPrefs)
        if (changes.isNotEmpty() || legacy || corrupted) {
            val detail = buildString {
                if (changes.isNotEmpty()) append("${changes.size} battery protection setting(s) pending restore. ")
                if (legacy) append("Legacy pass_through restore pending. ")
                if (corrupted) append("Corrupted journal entry detected.")
            }.trim()
            items += RecoveryRegistry.Item(
                "bypass.control",
                "bypass",
                "Battery Protection Session",
                detail,
                true,
                shizukuReady && !corrupted,
                corrupted,
                "Check Samsung Device Care > Battery > Battery protection in Settings if Shizuku is unavailable.",
            )
        }
        return items
    }

    override fun recover(context: Any?): String {
        val c = (context as? Context)?.applicationContext
            ?: error("Android Context required")
        check(BatteryTrial.supported()) { "Unsupported device or secondary Android user." }
        check(ShizukuAccess.status() == ShizukuStatus.READY) { "Shizuku ADB shell (UID 2000) is not ready." }

        val messages = mutableListOf<String>()
        if (BatteryTrial.pending(c)) {
            messages += restoreTrialSync(c)
        }

        val controlPrefs = c.getSharedPreferences(PREFS_CONTROL, Context.MODE_PRIVATE)
        val changes = readControlJournal(controlPrefs)
        val legacy = controlPrefs.getBoolean(KEY_LEGACY, false)
        if (changes.isNotEmpty() || legacy) {
            messages += restoreControlSync(c, controlPrefs)
        } else if (hasCorruptedControlEntries(controlPrefs)) {
            clearCorruptedControlEntries(controlPrefs)
            messages += "Cleared unreadable bypass journal entries; verify Samsung Battery Protection settings manually."
        }
        return if (messages.isEmpty()) "No pending battery protection recovery." else messages.joinToString(" · ")
    }

    fun readControlJournal(prefs: SharedPreferences): List<ProtectionChange> =
        ProtectionSetting.entries.mapNotNull { setting ->
            val encoded = prefs.getString(journalKey(setting), null) ?: return@mapNotNull null
            val original = encoded.substringBefore(',').toIntOrNull()
            val desired = encoded.substringAfter(',').toIntOrNull()
            if (original != null && original in setting.values && desired != null && desired in setting.values) {
                ProtectionChange(setting, original, desired)
            } else null
        }

    fun saveControlJournal(prefs: SharedPreferences, changes: List<ProtectionChange>) {
        val update = prefs.edit()
        for (setting in ProtectionSetting.entries) update.remove(journalKey(setting))
        for (change in changes) {
            update.putString(journalKey(change.setting), "${change.original},${change.desired}")
        }
        check(update.commit()) { "Không thể ghi nhật ký hoàn nguyên Bảo vệ pin." }
    }

    private fun hasCorruptedControlEntries(prefs: SharedPreferences): Boolean {
        for (setting in ProtectionSetting.entries) {
            val encoded = prefs.getString(journalKey(setting), null) ?: continue
            val parts = encoded.split(',')
            if (parts.size != 2) return true
            val original = parts[0].toIntOrNull()
            val desired = parts[1].toIntOrNull()
            if (original == null || desired == null || original !in setting.values || desired !in setting.values) {
                return true
            }
        }
        return false
    }

    private fun clearCorruptedControlEntries(prefs: SharedPreferences) {
        val edit = prefs.edit()
        for (setting in ProtectionSetting.entries) edit.remove(journalKey(setting))
        check(edit.commit()) { "Failed to clear corrupted journal." }
    }

    private fun journalKey(setting: ProtectionSetting) = "restore_${setting.key}"

    private fun restoreControlSync(context: Context, prefs: SharedPreferences): String =
        withBypassShell(context) { shell ->
            val details = mutableListOf<String>()
            if (readControlJournal(prefs).isNotEmpty()) {
                val lease = BatteryProtectionLease(
                    { readControlJournal(prefs) },
                    { saveControlJournal(prefs, it) },
                )
                details += lease.restore(shell).detail
            }
            if (prefs.getBoolean(KEY_LEGACY, false)) {
                check(prefs.edit().remove(KEY_LEGACY).commit()) { "Failed to clear legacy journal flag." }
                details += "Cleared legacy pass-through recovery marker."
            }
            details.joinToString(" ")
        }

    private fun restoreTrialSync(context: Context): String {
        val prefs = context.getSharedPreferences("lab_battery_recovery_v1", Context.MODE_PRIVATE)
        val raw = prefs.getString("changes", null)
        if (raw.isNullOrEmpty()) {
            check(prefs.edit().remove("session").remove("changes").commit()) { "Failed to clear trial marker." }
            return "Cleared empty battery trial session marker."
        }
        val parsed = runCatching {
            raw.split(';').map { row ->
                val fields = row.split(',')
                require(fields.size == 3)
                val setting = ProtectionSetting.valueOf(fields[0])
                val original = fields[1].toInt()
                val desired = fields[2].toInt()
                require(original in setting.values && desired in setting.values)
                ProtectionChange(setting, original, desired)
            }
        }.getOrElse {
            check(prefs.edit().remove("session").remove("changes").commit()) { "Failed to clear corrupted trial journal." }
            return "Cleared corrupted battery trial journal; verify Battery Protection manually."
        }
        return withBypassShell(context) { shell ->
            var current = parsed
            val lease = BatteryProtectionLease({ current }, { next ->
                current = next
                val edit = prefs.edit()
                if (next.isEmpty()) edit.remove("changes")
                else edit.putString("changes", next.joinToString(";") { "${it.setting.name},${it.original},${it.desired}" })
                check(edit.commit()) { "Failed to update battery trial journal." }
            })
            val report = lease.restore(shell)
            check(current.isEmpty())
            check(prefs.edit().remove("session").remove("changes").commit()) { "Failed to clear trial marker." }
            report.detail
        }
    }

    private fun withBypassShell(context: Context, block: (IBypassShell) -> String): String {
        val args = ShizukuAccess.service(ComponentName(context, BypassShellService::class.java), "lab_battery_recovery", 1)
        val latch = CountDownLatch(1)
        var binderRef: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                binderRef = binder
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {
                latch.countDown()
            }
        }
        try {
            ShizukuAccess.bind(args, connection)
            check(latch.await(8, TimeUnit.SECONDS)) { "Timed out connecting to BypassShellService." }
            val binder = checkNotNull(binderRef) { "BypassShellService did not return a binder." }
            return block(IBypassShell.Stub.asInterface(binder))
        } finally {
            runCatching { ShizukuAccess.unbind(args, connection) }
        }
    }
}
