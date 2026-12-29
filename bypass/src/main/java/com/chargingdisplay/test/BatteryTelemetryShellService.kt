package com.chargingdisplay.test

import android.os.Process

// Strictly read-only battery telemetry reader running under authorized Shizuku ADB shell (UID 2000).
class BatteryTelemetryShellService : IBatteryTelemetryShell.Stub() {
    @Synchronized
    override fun dumpBattery(): String {
        if (Process.myUid() != 2000) {
            throw SecurityException("Đọc thông số pin qua Shizuku yêu cầu UID ADB shell 2000.")
        }
        val result = runAdbCommand(listOf("/system/bin/dumpsys", "battery"))
        if (result.denied) throw SecurityException(result.output.take(500))
        check(result.code == 0) { "dumpsys battery trả mã ${result.code}" }
        return result.output
    }

    override fun destroy() {
        Process.killProcess(Process.myPid())
    }
}
