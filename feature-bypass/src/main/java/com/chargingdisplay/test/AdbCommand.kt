package com.chargingdisplay.test

import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal data class AdbCommandResult(val code: Int, val output: String) {
    val denied: Boolean get() = listOf("Permission Denial", "Permission denied", "SecurityException", "not allowed")
        .any { output.contains(it, ignoreCase = true) }
}

internal fun runAdbCommand(command: List<String>): AdbCommandResult {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val output = StringBuilder()
    val reader = thread(name = "charging-adb-output", isDaemon = true) {
        runCatching {
            process.inputStream.bufferedReader().use { stream ->
                val chunk = CharArray(1024)
                while (true) {
                    val size = stream.read(chunk)
                    if (size < 0) break
                    val remaining = (32_768 - output.length).coerceAtLeast(0)
                    output.append(chunk, 0, size.coerceAtMost(remaining))
                }
            }
        }
    }
    val complete = process.waitFor(4, TimeUnit.SECONDS)
    if (!complete) process.destroyForcibly()
    reader.join(500)
    check(!reader.isAlive) { "Chưa đọc xong kết quả lệnh ADB." }
    return if (complete) AdbCommandResult(process.exitValue(), output.toString().trim())
    else AdbCommandResult(-1, "Hết thời gian chờ lệnh (4 giây)")
}
