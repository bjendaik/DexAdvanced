package com.chargingdisplay.test

import android.os.Process

// Fixed operations on Samsung charging settings, using the authorized Shizuku shell UID.
class BypassShellService : IBypassShell.Stub() {
    @Synchronized
    override fun restoreLegacyPassThrough(): Boolean {
        if (settings("get", "system", "pass_through") != "1") return false
        settings("put", "system", "pass_through", "0")
        check(settings("get", "system", "pass_through") == "0") { "Chưa xác minh được hoàn nguyên pass_through." }
        return true
    }

    @Synchronized
    override fun readProtectionSetting(settingId: Int): String = settings("get", "global", protectionSetting(settingId).key)

    @Synchronized
    override fun setProtectionSettingIfUnchanged(settingId: Int, expected: Int, desired: Int): Boolean {
        val setting = protectionSetting(settingId)
        require(expected in setting.values && desired in setting.values)
        if (readProtectionSetting(settingId).toIntOrNull() != expected) return false
        settings("put", "global", setting.key, desired.toString())
        check(readProtectionSetting(settingId).toIntOrNull() == desired) { "Đọc lại ${setting.key} không khớp giá trị vừa ghi." }
        return true
    }

    private fun protectionSetting(id: Int): ProtectionSetting = requireNotNull(ProtectionSetting.entries.find { it.id == id })

    private fun settings(operation: String, namespace: String, key: String, value: String? = null): String {
        if (Process.myUid() != 2000) throw SecurityException("Điều khiển sạc yêu cầu Shizuku chạy với UID ADB shell 2000.")
        // The app makes this feature available in the main Android user only.
        val command = listOf("/system/bin/settings", "--user", "0", operation, namespace, key)
        val result = runAdbCommand(if (value == null) command else command + value)
        if (result.denied) throw SecurityException(result.output.take(500))
        check(result.code == 0) { "settings trả mã ${result.code} · ${result.output.take(500)}" }
        return result.output
    }

    override fun destroy() { Process.killProcess(Process.myPid()) }
}
