package com.dexadvanced.taskmanager

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-timeout shell command executor with bounded output capture.
 *
 * Unlike blocking `reader.read()` before `waitFor()`, this starts the deadline immediately
 * upon process launch, reads stdout on a dedicated daemon thread, enforces the deadline via
 * `process.waitFor(remainingMs, MILLISECONDS)`, destroys stalled processes forcibly,
 * reports output truncation explicitly, and closes all streams in `finally`.
 */
object BoundedShellRunner {
    const val EXIT_EXCEPTION = -1
    const val EXIT_TIMEOUT = -2

    data class ShellResult(
        val exitCode: Int,
        val output: String,
        val truncated: Boolean = false,
        val timedOut: Boolean = false,
        val elapsedMs: Long = 0L,
    )

    fun run(
        timeoutMs: Long,
        maxChars: Int,
        vararg command: String,
    ): ShellResult {
        val startNs = System.nanoTime()
        val deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(100L))
        var process: java.lang.Process? = null
        var readerThread: Thread? = null
        val truncated = AtomicBoolean(false)
        val readError = AtomicReference<Throwable?>(null)
        val buffer = StringBuilder(minOf(maxChars, 16 * 1024).coerceAtLeast(256))

        return try {
            process = ProcessBuilder(*command)
                .redirectErrorStream(true)
                .start()
            val proc = process
            readerThread = Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8), 8192).use { reader ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val n = reader.read(chunk)
                            if (n <= 0) break
                            synchronized(buffer) {
                                val remaining = maxChars - buffer.length
                                if (remaining > 0) {
                                    buffer.append(chunk, 0, minOf(n, remaining))
                                    if (n > remaining) truncated.set(true)
                                } else {
                                    truncated.set(true)
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    readError.set(t)
                }
            }, "tm-shell-reader").apply {
                isDaemon = true
                start()
            }

            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()).coerceAtLeast(1L)
            val finished = proc.waitFor(remainingMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.waitFor(300L, TimeUnit.MILLISECONDS) }
                runCatching { readerThread.join(250L) }
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
                val partial = synchronized(buffer) { buffer.toString() }
                return ShellResult(
                    exitCode = EXIT_TIMEOUT,
                    output = partial,
                    truncated = truncated.get(),
                    timedOut = true,
                    elapsedMs = elapsed,
                )
            }

            // Wait briefly for reader thread to flush buffered bytes after process exit.
            val joinMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()).coerceIn(50L, 400L)
            runCatching { readerThread.join(joinMs) }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
            val text = synchronized(buffer) { buffer.toString() }
            ShellResult(
                exitCode = proc.exitValue(),
                output = text,
                truncated = truncated.get(),
                timedOut = false,
                elapsedMs = elapsed,
            )
        } catch (t: Throwable) {
            runCatching { process?.destroyForcibly() }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
            ShellResult(
                exitCode = EXIT_EXCEPTION,
                output = "${t.javaClass.simpleName}: ${t.message.orEmpty()}",
                truncated = truncated.get(),
                timedOut = false,
                elapsedMs = elapsed,
            )
        } finally {
            runCatching { process?.inputStream?.close() }
            runCatching { process?.outputStream?.close() }
            runCatching { process?.errorStream?.close() }
        }
    }
}
