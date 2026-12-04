package com.chargingdisplay.test

import com.chargingdisplay.display.Evidence

internal data class ProtectionReport(val evidence: Evidence, val detail: String, val appliedLimit: Int? = null)

internal enum class ProtectionSetting(val id: Int, val key: String, val values: IntRange) {
    RECHARGE(1, "battery_protection_recharge_level", 0..100),
    LIMIT(2, "battery_protection_threshold", 1..100),
    MODE(3, "protect_battery", 0..4),
}

internal data class ProtectionChange(val setting: ProtectionSetting, val original: Int, val desired: Int)

internal class BatteryProtectionLease(
    private val readJournal: () -> List<ProtectionChange>,
    private val saveJournal: (List<ProtectionChange>) -> Unit,
) {
    fun enable(shell: IBypassShell, limit: Int): ProtectionReport {
        require(limit in LIMITS)
        check(readJournal().isEmpty()) { "Cần hoàn nguyên giới hạn sạc của phiên trước." }
        val mode = read(shell, ProtectionSetting.MODE)
        val threshold = read(shell, ProtectionSetting.LIMIT)
        if (mode == null || threshold == null) {
            return ProtectionReport(Evidence.UNSUPPORTED,
                "Chưa đọc được chế độ và ngưỡng Bảo vệ pin. Kiểm tra Bảo vệ pin Tối đa trong cài đặt Samsung.")
        }
        val recharge = read(shell, ProtectionSetting.RECHARGE)
        // Samsung resumes around two percentage points below the Maximum limit.
        val resumeAt = limit - 2
        val changes = listOfNotNull(
            recharge?.takeIf { it > resumeAt }?.let { ProtectionChange(ProtectionSetting.RECHARGE, it, resumeAt) },
            threshold.takeUnless { it == limit }?.let { ProtectionChange(ProtectionSetting.LIMIT, it, limit) },
            mode.takeUnless { it == MAXIMUM }?.let { ProtectionChange(ProtectionSetting.MODE, it, MAXIMUM) },
        )
        if (changes.isEmpty()) {
            return ProtectionReport(Evidence.API_OK, "Bảo vệ pin Tối đa đang đặt ở $limit%.", limit)
        }

        var pending = emptyList<ProtectionChange>()
        try {
            for (change in changes) {
                pending = pending + change
                saveJournal(pending)
                if (!shell.setProtectionSettingIfUnchanged(change.setting.id, change.original, change.desired)) {
                    saveJournal(pending.dropLast(1))
                    error("${change.setting.key} vừa đổi bên ngoài trong lúc áp dụng ngưỡng.")
                }
            }
            check(read(shell, ProtectionSetting.MODE) == MAXIMUM && read(shell, ProtectionSetting.LIMIT) == limit) {
                "Kết quả đọc lại không khớp chế độ Tối đa và ngưỡng $limit%."
            }
        } catch (error: Exception) {
            try {
                restore(shell)
            } catch (restoreError: Exception) {
                error.addSuppressed(restoreError)
            }
            throw error
        }
        return ProtectionReport(Evidence.SENT, "Đã đọc lại Bảo vệ pin Tối đa ở $limit%.", limit)
    }

    fun restore(shell: IBypassShell): ProtectionReport {
        var remaining = readJournal()
        var failure: Exception? = null
        for (change in remaining.asReversed()) {
            try {
                val current = checkNotNull(read(shell, change.setting)) {
                    "Chưa đọc được ${change.setting.key} để khôi phục."
                }
                if (current == change.desired &&
                    !shell.setProtectionSettingIfUnchanged(change.setting.id, change.desired, change.original)
                ) {
                    val latest = read(shell, change.setting)
                    check(latest != null && latest != change.desired) { "Chưa khôi phục được ${change.setting.key}." }
                }
                val next = remaining - change
                saveJournal(next)
                remaining = next
            } catch (error: Exception) {
                if (failure == null) failure = error
            }
        }
        failure?.let { throw it }
        return ProtectionReport(Evidence.API_OK, "Đã xử lý hoàn nguyên các giá trị Bảo vệ pin do phiên này đổi.")
    }

    private fun read(shell: IBypassShell, setting: ProtectionSetting): Int? =
        shell.readProtectionSetting(setting.id).toIntOrNull()?.takeIf { it in setting.values }

    companion object {
        val LIMITS = 20..100
        private const val MAXIMUM = 1
    }
}
