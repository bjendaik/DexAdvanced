package com.chargingdisplay.test

import android.os.Process
import java.util.zip.ZipFile
import org.json.JSONObject

enum class Probe(val id: Int, val description: String, val command: List<String>) {
    ONE_UI(1, "Thuộc tính phiên bản One UI",
        listOf("/system/bin/getprop", "ro.build.version.oneui")),
    SYSTEM_UI(2, "Đường dẫn APK SystemUI",
        listOf("/system/bin/pm", "path", "com.android.systemui")),
    SERVICES(3, "Danh mục dịch vụ pin, nguồn, hiển thị",
        listOf("/system/bin/dumpsys", "-l")),
    SETTINGS(4, "Settings Provider · lock_screen_show_notifications",
        listOf("/system/bin/settings", "get", "secure", "lock_screen_show_notifications")),
    OVERLAYS(5, "Overlay Manager · SystemUI và android",
        listOf("/system/bin/cmd", "overlay", "list", "--user", "current")),
    SAMSUNG_AOD(6, "Khả kiến gói Samsung AOD",
        listOf("/system/bin/pm", "list", "packages", "com.samsung.android.app.aodservice")),
}

// Instantiated by the official Shizuku UserService API in the separate ADB shell process.
class ChargingProbeService : IChargingProbe.Stub() {
    override fun processUid() = Process.myUid()

    override fun runReadOnly(probe: Int): String {
        require(processUid() == 2000) { "Khảo sát chỉ dùng UID ADB shell 2000." }
        val selection = requireNotNull(Probe.entries.find { it.id == probe })
        val result = runAdbCommand(selection.command)
        val raw = result.output
        val value = when {
            result.denied || result.code != 0 -> raw.take(500)
            selection == Probe.SYSTEM_UI -> listSystemUiResources(raw)
            selection == Probe.SERVICES -> raw.lineSequence()
                .map(String::trim)
                .filter { it.matches(Regex("[A-Za-z0-9_.-]+")) && SERVICE_WORDS.containsMatchIn(it) }
                .joinToString(", ").ifBlank { "Không tìm thấy tên liên quan trong danh mục." }
            selection == Probe.OVERLAYS -> raw.lineSequence()
                .filter { it == "android" || it.contains("systemui", true) || it.contains("charging", true) || it.contains("aod", true) }
                .take(25).joinToString("\n").ifBlank { "Không tìm thấy mục liên quan trong phần kết quả đọc được." }
            else -> raw
        }
        return JSONObject().put("code", result.code).put("denied", result.denied).put("value", value.take(2200)).toString()
    }

    override fun destroy() { Process.killProcess(Process.myPid()) }

    private fun listSystemUiResources(packagePaths: String): String {
        val paths = packagePaths.lineSequence().mapNotNull { line ->
            line.removePrefix("package:").takeIf { line.startsWith("package:/") && it.endsWith(".apk") }
        }.take(4)
        return paths.joinToString("\n") { path ->
            val entries = try {
                ZipFile(path).use { apk ->
                    apk.entries().asSequence().map { it.name }
                        .filter { it.startsWith("res/") && RESOURCE_WORDS.containsMatchIn(it.substringAfterLast('/')) }
                        .take(20).joinToString()
                }.ifBlank { "không có tên tệp res/ khớp từ khóa" }
            } catch (error: Exception) {
                "${error.javaClass.simpleName} · ${error.message.orEmpty()}"
            }
            "$path · ZIP metadata · $entries"
        }.ifBlank { "Không có đường dẫn APK trong kết quả pm path." }
    }

    private companion object {
        val SERVICE_WORDS = Regex("battery|charg|power|display|dex", RegexOption.IGNORE_CASE)
        val RESOURCE_WORDS = Regex("charg|battery|keyguard|doze", RegexOption.IGNORE_CASE)
    }
}
