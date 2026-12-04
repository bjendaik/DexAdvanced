package com.chargingdisplay.test

import android.annotation.SuppressLint
import android.content.Context
import com.chargingdisplay.display.Evidence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class BatteryProtectionStatus(
    val running: Boolean = false,
    val stopping: Boolean = false,
    val restorePending: Boolean = false,
    val detail: String = "",
    val battery: String = "",
    val requestedLimit: Int? = null,
    val appliedLimit: Int? = null,
)

internal class BypassControl(context: Context) {
    private val context = context.applicationContext
    private val journal = this.context.getSharedPreferences("usb_bypass_journal", Context.MODE_PRIVATE)
    private val transaction = Mutex()
    private val restorePassThrough: Boolean get() = journal.getBoolean(RESTORE, false)
    val restorePending: Boolean get() = restorePassThrough || readProtectionJournal().isNotEmpty()
    private val _state = MutableStateFlow(BatteryProtectionStatus(restorePending = restorePending,
        detail = if (restorePending) context.getString(R.string.charge_previous_pending) else context.getString(R.string.charge_limit_inactive)))
    val state = _state.asStateFlow()

    private val protectionLease = BatteryProtectionLease(::readProtectionJournal, ::saveProtectionJournal)

    fun publish(
        running: Boolean,
        stopping: Boolean,
        report: ProtectionReport,
        battery: String = "",
        requestedLimit: Int? = _state.value.requestedLimit.takeIf { running },
    ) {
        if (_state.value.detail != report.detail) TestState.record("Điều khiển sạc USB", report.evidence, report.detail)
        _state.value = BatteryProtectionStatus(running, stopping, restorePending, report.detail, battery, requestedLimit, report.appliedLimit)
    }

    suspend fun request(limit: Int, stillEligible: () -> Boolean): ProtectionReport = transaction.withLock {
        callShell("Áp dụng Bảo vệ pin") { shell ->
            if (!stillEligible()) {
                ProtectionReport(Evidence.INFO, context.getString(R.string.charge_wait_cable))
            } else {
                withContext(NonCancellable + Dispatchers.IO) {
                    protectionLease.enable(shell, limit)
                }
            }
        }
    }

    @SuppressLint("UseKtx") // Check that clearing the completed recovery was persisted.
    suspend fun restore(): ProtectionReport = transaction.withLock {
        if (!restorePending) return@withLock ProtectionReport(Evidence.INFO, context.getString(R.string.charge_stopped))
        callShell("Hoàn nguyên cấu hình sạc") { shell ->
            withContext(NonCancellable + Dispatchers.IO) {
                val details = buildList {
                    if (readProtectionJournal().isNotEmpty()) add(protectionLease.restore(shell).detail)
                    if (restorePassThrough) {
                        val restored = shell.restoreLegacyPassThrough()
                        check(journal.edit().remove(RESTORE).commit()) { "Không thể xóa nhật ký hoàn nguyên cũ." }
                        add(if (restored) "Đã hoàn nguyên cấu hình sạc từ bản trước."
                            else "Cấu hình sạc từ bản trước đã được hoàn nguyên hoặc đổi bên ngoài.")
                    }
                }
                ProtectionReport(Evidence.API_OK, details.joinToString(" "))
            }
        }
    }

    private fun readProtectionJournal(): List<ProtectionChange> = ProtectionSetting.entries.mapNotNull { setting ->
        val encoded = journal.getString(protectionJournalKey(setting), null) ?: return@mapNotNull null
        val original = encoded.substringBefore(',').toIntOrNull()
        val desired = encoded.substringAfter(',').toIntOrNull()
        if (original != null && original in setting.values && desired != null && desired in setting.values) {
            ProtectionChange(setting, original, desired)
        } else null
    }

    @SuppressLint("UseKtx") // Persist the restoration values successfully before each settings write.
    private fun saveProtectionJournal(changes: List<ProtectionChange>) {
        val update = journal.edit()
        for (setting in ProtectionSetting.entries) update.remove(protectionJournalKey(setting))
        for (change in changes) {
            update.putString(protectionJournalKey(change.setting), "${change.original},${change.desired}")
        }
        check(update.commit()) { "Không thể ghi nhật ký hoàn nguyên Bảo vệ pin." }
    }

    private fun protectionJournalKey(setting: ProtectionSetting) = "restore_${setting.key}"

    private suspend fun callShell(
        label: String,
        action: suspend (IBypassShell) -> ProtectionReport,
    ): ProtectionReport {
        if (ShizukuChecks.status() != 2000) {
            return ProtectionReport(Evidence.DENIED, "${ShizukuChecks.state.value} · Điều khiển sạc cần ADB shell UID 2000.")
        }
        return try {
            useShizukuService(context, BypassShellService::class.java, "bypass_shell", version = 3) { binder ->
                action(IBypassShell.Stub.asInterface(binder))
            }
        } catch (error: TimeoutCancellationException) {
            ProtectionReport(Evidence.ERROR, "$label · quá hạn kết nối Shizuku.")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val evidence = if (error is SecurityException) Evidence.DENIED else Evidence.ERROR
            val recovery = if (restorePending) " · Còn cấu hình cần hoàn nguyên." else ""
            ProtectionReport(evidence, "$label · ${error.javaClass.simpleName} · ${error.message.orEmpty()}$recovery")
        }
    }

    private companion object { const val RESTORE = "restore_pass_through_to_0" }
}
