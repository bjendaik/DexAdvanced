package com.dexadvanced.lab

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import com.dexadvanced.shizuku.DiagnosticLog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal object CrashReport {
    private fun legacy(context: Context) = File(context.noBackupFilesDir, "last_app_crash.txt")

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        val recording = AtomicBoolean()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (recording.compareAndSet(false, true)) {
                    val frames = generateSequence(error) { it.cause }.take(20).flatMap { it.stackTrace.asSequence() }
                    val module = frames.map { DiagnosticLog.ownerOf(it.className) }.firstOrNull { it != "unknown" } ?: "unknown"
                    DiagnosticLog.record(context, module, "uncaught", error, "fatal", thread.name)
                }
            } finally {
                previous.uncaughtException(thread, error)
            }
        }
    }

    fun importLegacy(context: Context) {
        val file = legacy(context)
        if (!file.isFile) return
        val saved = file.bufferedReader().use { reader ->
            val chars = CharArray(24_000)
            String(chars, 0, reader.read(chars).coerceAtLeast(0))
        }
        if (DiagnosticLog.detail(context, "unknown", "uncaught", "LegacyCrash", saved,
                file.lastModified(), "legacy-crash:${file.lastModified()}", historical = true) != null) {
            file.delete()
        }
    }

    fun collectExits(context: Context) {
        val prefs = context.getSharedPreferences("diagnostic_exits", Context.MODE_PRIVATE)
        val newest = prefs.getLong("through", 0L)
        val exits = context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, 0, 12).filter { it.timestamp > newest }
        for (exit in exits.sortedBy { it.timestamp }) {
            val reason = when (exit.reason) {
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "NativeCrash"
                else -> continue // Uncaught Java/Kotlin failures already use the in-process handler.
            }
            val frames = runCatching { exit.traceInputStream?.use { input ->
                // ANR traces can include many processes. Preserve only the first process section.
                val chars = CharArray(64 * 1024)
                val text = input.bufferedReader().let { String(chars, 0, it.read(chars).coerceAtLeast(0)) }
                if (reason == "ANR") text.substringBefore("----- end ").lineSequence()
                    .filter { it.trimStart().startsWith("at ") || it.trimStart().startsWith("native: #") }
                    .take(120).joinToString("\n")
                else text.lineSequence().filter { it.trimStart().matches(Regex("#\\d+\\s+pc\\s+.*")) }
                    .take(80).joinToString("\n")
            } }.getOrNull()
            val detail = "reason=${exit.reason}; status=${exit.status}; importance=${exit.importance}" +
                "\n" + (frames?.takeIf(String::isNotBlank) ?: "[No textual frames exposed by Android]")
            DiagnosticLog.detail(context, "unknown", "android.process.exit", reason, detail,
                exit.timestamp, "$reason:${exit.timestamp}:${exit.pid}", historical = true)
        }
        exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("through", it).apply() }
    }
}
