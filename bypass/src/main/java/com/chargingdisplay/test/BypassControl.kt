package com.chargingdisplay.test

import android.annotation.SuppressLint
import android.content.Context
import com.chargingdisplay.display.Evidence
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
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
    val restorePending: Boolean
        get() = restorePassThrough || BypassRecoveryProvider.readControlJournal(journal).isNotEmpty()
    private val _state = MutableStateFlow(
        BatteryProtectionStatus(
            restorePending = restorePending,
            detail = if (restorePending) context.getString(R.string.charge_previous_pending)
            else context.getString(R.string.charge_limit_inactive),
        )
    )
    val state = _state.asStateFlow()

    private val protectionLease = BatteryProtectionLease(
        { BypassRecoveryProvider.readControlJournal(journal) },
        { BypassRecoveryProvider.saveControlJournal(journal, it) },
    )

    fun publish(
        running: Boolean,
        stopping: Boolean,
        report: ProtectionReport,
        battery: String = "",
        requestedLimit: Int? = _state.value.requestedLimit.takeIf { running },
    ) {
        if (_state.value.detail != report.detail) {
            TestState.record("Điều khiển sạc USB", report.evidence, report.detail)
        }
        _state.value = BatteryProtectionStatus(
            running,
            stopping,
            restorePending,
            report.detail,
            battery,
            requestedLimit,
            report.appliedLimit,
        )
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

    @SuppressLint("UseKtx")
    suspend fun restore(): ProtectionReport = transaction.withLock {
        if (!restorePending) {
            return@withLock ProtectionReport(Evidence.INFO, context.getString(R.string.charge_stopped))
        }
        callShell("Hoàn nguyên cấu hình sạc") { shell ->
            withContext(NonCancellable + Dispatchers.IO) {
                val details = buildList {
                    if (BypassRecoveryProvider.readControlJournal(journal).isNotEmpty()) {
                        add(protectionLease.restore(shell).detail)
                    }
                    if (restorePassThrough) {
                        check(journal.edit().remove(RESTORE).commit()) { "Không thể xóa nhật ký hoàn nguyên cũ." }
                        add("Đã xóa dấu hoàn nguyên cũ.")
                    }
                }
                ProtectionReport(Evidence.API_OK, details.joinToString(" "))
            }
        }
    }

    private suspend fun callShell(
        label: String,
        action: suspend (IBypassShell) -> ProtectionReport,
    ): ProtectionReport {
        val status = ShizukuAccess.status()
        if (status != ShizukuStatus.READY) {
            return ProtectionReport(Evidence.DENIED, "${status.getLabel(context)} · Điều khiển sạc cần ADB shell UID 2000.")
        }
        return try {
            useShizukuService(context, BypassShellService::class.java, "bypass_shell", version = 3) { binder ->
                action(IBypassShell.Stub.asInterface(binder))
            }
        } catch (error: TimeoutCancellationException) {
            com.dexadvanced.shizuku.DiagnosticLog.report(context, "bypass", "binder.timeout",
                java.io.IOException("Timed out waiting for Shizuku", error), "BypassControl.callShell")
            ProtectionReport(Evidence.ERROR, "$label · quá hạn kết nối Shizuku.")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            com.dexadvanced.shizuku.DiagnosticLog.report(context, "bypass", "binder.control", error, "BypassControl.callShell")
            val evidence = if (error is SecurityException) Evidence.DENIED else Evidence.ERROR
            val recovery = if (restorePending) " · Còn cấu hình cần hoàn nguyên." else ""
            ProtectionReport(evidence, context.getString(R.string.bypass_control_failed) + recovery)
        }
    }

    private companion object { const val RESTORE = "restore_pass_through_to_0" }
}
