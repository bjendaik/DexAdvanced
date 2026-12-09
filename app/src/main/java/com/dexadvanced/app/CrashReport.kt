package com.dexadvanced.app

import android.content.Context
import android.os.Looper
import android.util.AtomicFile
import com.nhb.sda.DexApplication
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

class DeXAdvancedApplication : DexApplication() {
    override fun onCreate() {
        CrashReport.install(this)
        super.onCreate()
    }
}

internal object CrashReport {
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "last_app_crash.txt"))

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        val recording = AtomicBoolean()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (recording.compareAndSet(false, true)) {
                    runCatching {
                        val target = file(context)
                        val output = target.startWrite()
                        try {
                            val mainThread = thread == Looper.getMainLooper().thread
                            val header = "${BuildConfig.VERSION_NAME} · ${Instant.now()} · " +
                                if (mainThread) "main" else "background"
                            output.write("$header\n${formatCrash(error)}".toByteArray(Charsets.UTF_8))
                            target.finishWrite(output)
                        } catch (failed: Throwable) {
                            target.failWrite(output)
                            throw failed
                        }
                    }
                }
            } finally {
                previous.uncaughtException(thread, error)
            }
        }
    }

    fun read(context: Context): String? = runCatching {
        file(context).openRead().bufferedReader().use { it.readText().takeIf(String::isNotBlank) }
    }.getOrNull()
}

private val appPackages = listOf("com.dexadvanced.", "com.nhb.sda.", "dev.dexweb.", "vn.spenairmouse.", "com.chargingdisplay.")

internal fun formatCrash(error: Throwable): String {
    val causes = generateSequence(error) { it.cause }.take(4).toList().asReversed()
    val appFrame = causes.firstNotNullOfOrNull { cause ->
        cause.stackTrace.firstOrNull { frame -> appPackages.any { frame.className.startsWith(it) } }
    }
    return buildString {
        if (appFrame != null) appendLine(appFrame.codeLocation())
        for (cause in causes) {
            appendLine(cause.javaClass.name)
            cause.stackTrace.take(4).forEach { appendLine("  at ${it.codeLocation()}") }
        }
    }.trimEnd()
}

private val codeName = Regex("[A-Za-z0-9_.$<>-]+")

private fun StackTraceElement.codeLocation(): String {
    val owner = className.takeIf(codeName::matches)?.take(160) ?: "?"
    val method = methodName.takeIf(codeName::matches)?.take(100) ?: "?"
    val source = fileName?.takeIf(codeName::matches)?.take(80) ?: "?"
    return "$owner.$method($source:$lineNumber)"
}
