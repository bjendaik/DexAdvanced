package com.dexadvanced.shizuku

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Base process diagnostic sink. Only explicit, bounded diagnostics are written; no logcat or uploads. */
object DiagnosticLog {
    private const val MAX_RECORDS = 36
    private const val MAX_BYTES = 256 * 1024
    private const val MAX_TRACE = 24_000
    private val recent = ArrayDeque<String>()
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val writer = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { runnable -> Thread(runnable, "lab-diagnostics") }, ThreadPoolExecutor.DiscardPolicy()).apply {
        allowCoreThreadTimeOut(true)
    }
    @Volatile private var buildContext: ((String) -> JSONObject)? = null

    fun initialize(snapshot: (String) -> JSONObject) { buildContext = snapshot }

    @JvmStatic @JvmOverloads
    fun report(context: Context, module: String, feature: String, error: Throwable, coroutine: String? = null) {
        if (error is CancellationException) return
        val app = context.applicationContext
        val thread = Thread.currentThread().name
        val timestamp = System.currentTimeMillis()
        writer.execute { record(app, module, feature, error, thread = thread, coroutine = coroutine, timestamp = timestamp) }
    }

    @JvmStatic @Synchronized
    fun event(module: String, event: String) {
        if (!event.matches(Regex("[a-zA-Z0-9_.:-]{1,100}"))) return
        if (recent.size == 16) recent.removeFirst()
        recent.addLast("${System.currentTimeMillis()} $module:$event")
    }

    @JvmStatic @JvmOverloads
    fun record(
        context: Context,
        module: String,
        feature: String,
        error: Throwable,
        severity: String = "error",
        thread: String = Thread.currentThread().name,
        coroutine: String? = null,
        timestamp: Long = System.currentTimeMillis(),
    ): String? {
        if (error is CancellationException) return null
        return guarded {
            val type = error.javaClass.name
            val frame = generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
                .take(20).flatMap { it.stackTrace.asSequence() }
                .firstOrNull { ownerOf(it.className) == module && it.fileName != null }
                ?: error.stackTrace.firstOrNull()
            val message = redact(error.message.orEmpty()).take(2_048)
            val trace = redact(error.stackTraceToString()).let {
                if (it.length <= MAX_TRACE) it else it.take(MAX_TRACE * 3 / 4) + "\n[truncated]\n" + it.takeLast(MAX_TRACE / 4)
            }
            recordEntry(context, module, feature, JSONObject().put("severity", severity)
                .put("exceptionType", type).put("exceptionMessage", message)
                .put("stackTrace", trace).put("thread", redact(thread).take(120))
                .put("coroutine", coroutine?.let { redact(it).take(200) })
                .put("class", frame?.className).put("method", frame?.methodName)
                .put("file", frame?.fileName).put("line", frame?.lineNumber),
                "$type|$message|$frame", timestamp)
        }
    }

    @JvmStatic @JvmOverloads
    fun detail(
        context: Context, module: String, feature: String, type: String, detail: String,
        time: Long = System.currentTimeMillis(), identity: String? = null, historical: Boolean = false,
    ): String? = guarded {
        val safe = redact(detail).take(MAX_TRACE)
        recordEntry(context, module, feature, JSONObject()
            .put("severity", "error").put("exceptionType", type).put("detail", safe),
            identity ?: "$type|${safe.take(2048)}", time, historical, once = identity != null)
    }

    @Synchronized
    private fun recordEntry(
        context: Context, module: String, feature: String, details: JSONObject, key: String,
        time: Long = System.currentTimeMillis(), historical: Boolean = false, once: Boolean = false,
    ): String {
        val state = if (historical) JSONObject().put("source", "legacy record; build not recorded separately")
            else buildContext?.invoke(module) ?: JSONObject()
        val build = state.optString("buildId").ifBlank { state.optString("hostVersion") }
        val fingerprint = hash("$build|$module|$feature|$key")
        val entries = read(context).toMutableList()
        val previous = entries.firstOrNull { it.optString("fingerprint") == fingerprint }
        if (once && previous != null) return previous.getString("id")
        val id = previous?.getString("id") ?: UUID.randomUUID().toString()
        details.put("id", id).put("fingerprint", fingerprint)
            .put("timestamp", maxOf(time, previous?.optLong("timestamp", time) ?: time))
            .put("firstTimestamp", minOf(time, previous?.optLong("firstTimestamp", time) ?: time))
            .put("occurrences", (previous?.optLong("occurrences", 0) ?: 0) + 1)
            .put("moduleId", module).put("feature", feature).put("build", state)
            .put("precedingEvents", JSONArray(recent.toList()))
        entries.remove(previous)
        entries.add(0, details)
        val output = JSONArray()
        var length = 2
        for (entry in entries.take(MAX_RECORDS)) {
            length += entry.toString().toByteArray(Charsets.UTF_8).size + 1
            if (length > MAX_BYTES) break
            output.put(entry)
        }
        val file = file(context)
        val stream = file.startWrite()
        try {
            stream.write(output.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
            revision.value++
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
        return id
    }

    @Synchronized fun read(context: Context): List<JSONObject> = guarded {
        val bytes = try { file(context).readFully() } catch (_: java.io.FileNotFoundException) { return@guarded emptyList() }
        if (bytes.size > MAX_BYTES) return@guarded emptyList()
        val data = JSONArray(bytes.toString(Charsets.UTF_8))
        List(data.length()) { data.getJSONObject(it) }
    }.orEmpty()

    @Synchronized fun clear(context: Context) {
        guarded { file(context).delete() }
        recent.clear()
        revision.value++
    }

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "lab_diagnostics.json"))

    private inline fun <T> guarded(action: () -> T): T? = try { action() } catch (_: Throwable) {
        // Do not log the original payload to logcat or interfere with the caller's recovery.
        Log.w("LabDiagnostics", "Diagnostic storage unavailable")
        null
    }

    @JvmStatic fun ownerOf(name: String): String = when {
        name.startsWith("com.nhb.sda.") || name.contains(".displaycontrol.") -> "displaycontrol"
        name.startsWith("vn.spenairmouse.") -> "spen"
        name.startsWith("dev.dexweb.") || name.contains(".dexweb.") -> "dexweb"
        name.contains(".multimonitor.") -> "multimonitor"
        name.contains(".bypass.") || name.startsWith("com.chargingdisplay.") -> "bypass"
        name.contains(".phonemirror.") -> "phonemirror"
        name.startsWith("com.dexadvanced.lab.") -> "host"
        name.startsWith("com.dexadvanced.") -> "core"
        else -> "unknown"
    }

    private val credential = Regex(
        """(?i)\b(authorization|cookie|password|passwd|token|api[_-]?key|secret|session[_-]?id|pairing[_-]?code|lab_keystore_(?:base64|password)|lab_key_password)(["']?\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\r\n,;&}]+)""",
    )
    private val privateKey = Regex("""-----BEGIN ([A-Z0-9 ]*PRIVATE KEY)-----[\s\S]*?(?:-----END \1-----|\z)""")
    private val authorization = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._+/=-]+""")
    private val urls = Regex("""(?i)\b(?:https?|wss?|content)://[^\s"'<>]+""")
    private val ipv4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val email = Regex("""\b[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}\b""")
    private val userFiles = Regex("""(?i)(?:/storage/|/sdcard/|/data/user/)[^\s"':]+""")
    private val mac = Regex("""(?i)\b(?:[a-f0-9]{2}:){5}[a-f0-9]{2}\b""")
    private val ipv6 = Regex("""(?i)(?<![\w:])(?=[a-f0-9:]*:)[a-f0-9]{0,4}(?::[a-f0-9]{0,4}){2,}(?:%[\w.-]+)?(?![\w:])""")

    @JvmStatic fun redact(text: String): String = text
        .replace(privateKey, "[private key redacted]")
        .replace(credential) { "${it.groupValues[1]}${it.groupValues[2]}[redacted]" }
        .replace(authorization, "$1 [redacted]")
        .replace(urls, "[url]")
        .replace(ipv4, "[address]")
        .replace(mac, "[address]")
        .replace(ipv6, "[address]")
        .replace(email, "[email]")
        .replace(userFiles, "[private path]")

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
}
