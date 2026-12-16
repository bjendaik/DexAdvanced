package com.dexadvanced.lab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.sdk.CoreContract
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun diagnosticBuild(context: Context, module: String): JSONObject {
    val id = BuildConfig.LAB_BUILD_ID
    val installed = ModuleRegistry.installedIds(context)
    val version = ModuleRegistry.installedRevision(context, module)?.version()
    val configuration = context.resources.configuration
    return JSONObject().put("hostVersion", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
        .put("coreVersion", CoreContract.CURRENT.version()).put("coreApi", CoreContract.CURRENT.apiVersion())
        .put("gitCommit", id.substringBefore('-').takeIf { it.matches(Regex("[a-f0-9]{40}")) })
        .put("buildId", id).put("moduleVersion", version)
        .put("androidVersion", Build.VERSION.RELEASE).put("androidApi", Build.VERSION.SDK_INT)
        .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
        .put("oneUiPlatformVersion", runCatching { Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null) }.getOrNull())
        .put("shizuku", ShizukuAccess.status().name)
        .put("samsungDexMode", runCatching { configuration.javaClass.getField("dexMode").getInt(configuration) }.getOrNull())
        .put("displayCount", context.getSystemService(android.hardware.display.DisplayManager::class.java)?.displays?.size)
        .put("installedSplits", JSONArray(installed.sorted()))
        .put("resources", JSONObject(CoreServices.resources().snapshot()))
}

private enum class ReportFormat(val extension: String, val mime: String, val label: Int) {
    TEXT("txt", "text/plain", R.string.bug_format_text),
    JSON("json", "application/json", R.string.bug_format_json),
}

private fun buildReport(context: Context, features: List<ModularFeature>, selected: String?): JSONObject {
    val app = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
    val permissions = JSONObject()
    app.requestedPermissions.orEmpty().forEachIndexed { index, permission ->
        permissions.put(permission, (app.requestedPermissionsFlags?.getOrNull(index) ?: 0)
            and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED != 0)
    }
    val state = diagnosticBuild(context, "host")
    state.put("permissions", permissions)
        .put("moduleVersions", JSONObject(ModuleRegistry.installedIds(context).associateWith {
            ModuleRegistry.installedRevision(context, it)?.version()
        }))
        .put("capabilities", JSONObject(CoreContract.CURRENT.capabilities().mapValues { it.value.version() }))
        .put("recovery", JSONArray(CoreServices.recovery().inspectAll(context).map { item ->
            JSONObject().put("moduleId", item.moduleId()).put("id", item.id()).put("pending", item.pending())
                .put("recoverable", item.recoverableNow()).put("corrupted", item.corrupted())
                .put("detail", DiagnosticLog.redact(item.detail()).take(1_000))
        }))
    val observations = JSONObject()
    for (feature in features) {
        val lines = runCatching { feature.collectDiagnostics(context) }
            .onFailure { DiagnosticLog.record(context, feature.id, "diagnostics.snapshot", it) }.getOrDefault(emptyList())
        if (lines.isNotEmpty()) observations.put(feature.id, JSONArray(lines.takeLast(12).map {
            DiagnosticLog.redact(it).take(500)
        }))
    }
    val errors = DiagnosticLog.read(context)
    val filtered = if (selected == null || selected == "report") errors else {
        val id = PackageActivityLog.entries(context).firstOrNull { it.id == selected }?.diagnosticId ?: selected
        errors.filter { it.optString("id") == id }
    }
    return JSONObject().put("formatVersion", 1).put("exportedAt", Instant.now().toString())
        .put("environmentAtExport", state).put("errors", JSONArray(filtered)).put("moduleObservations", observations)
}

private fun readable(context: Context, report: JSONObject): String = buildString {
    appendLine(context.getString(R.string.bug_report_title))
    appendLine(report.getString("exportedAt"))
    appendLine()
    appendLine(context.getString(R.string.bug_environment))
    appendLine(report.getJSONObject("environmentAtExport").toString(2))
    appendLine()
    val errors = report.getJSONArray("errors")
    for (index in 0 until errors.length()) {
        val error = errors.getJSONObject(index)
        appendLine("${error.getString("id")} · ${error.getString("moduleId")} · ${error.getString("feature")}")
        val metadata = JSONObject(error.toString())
        metadata.remove("stackTrace")
        metadata.remove("detail")
        appendLine(metadata.toString(2))
        appendLine(error.optString("stackTrace").ifBlank { error.optString("detail") })
        appendLine()
    }
    appendLine(context.getString(R.string.bug_module_observations))
    append(report.getJSONObject("moduleObservations").toString(2))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BugReportContent(features: List<ModularFeature>, requestedError: String?, onRequestOpened: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by DiagnosticLog.changes.collectAsStateWithLifecycle()
    var count by remember { mutableStateOf(0) }
    var report by remember { mutableStateOf<JSONObject?>(null) }
    var format by remember { mutableStateOf(ReportFormat.TEXT) }
    var pendingExport by remember { mutableStateOf<Pair<ReportFormat, String>?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }

    fun notice(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    suspend fun load(selected: String?) {
        working = true
        try {
            report = withContext(Dispatchers.IO) { buildReport(context, features, selected) }
            if (selected != null && selected != "report" && report?.getJSONArray("errors")?.length() == 0) {
                notice(R.string.bug_error_unavailable)
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            withContext(Dispatchers.IO) { DiagnosticLog.record(context, "host", "diagnostics.preview", error) }
            notice(R.string.bug_analyze_failed)
        } finally {
            working = false
        }
    }
    LaunchedEffect(revision) {
        count = withContext(Dispatchers.IO) { DiagnosticLog.read(context).size }
    }
    LaunchedEffect(requestedError) {
        if (requestedError != null) {
            load(requestedError)
            onRequestOpened()
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val draft = pendingExport
        pendingExport = null
        val uri = result.data?.data
        if (draft != null && uri != null) scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
                        .bufferedWriter().use { it.write(draft.second) }
                }.onFailure { DiagnosticLog.record(context, "host", "diagnostics.export", it) }.isSuccess
            }
            notice(if (saved) R.string.bug_saved else R.string.bug_export_failed)
        }
    }

    Text(stringResource(R.string.bug_error_count, count))
    OutlinedButton(enabled = !working, onClick = { scope.launch { load(null) } }) {
        Text(stringResource(if (working) R.string.bug_analyzing else R.string.bug_preview))
    }
    TextButton(onClick = { confirmClear = true }) { Text(stringResource(R.string.bug_clear)) }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(R.string.bug_clear)) },
        text = { Text(stringResource(R.string.bug_clear_confirm)) },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            TextButton(onClick = {
                confirmClear = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        DiagnosticLog.clear(context)
                        File(context.cacheDir, "bug-reports").listFiles()?.forEach { it.delete() }
                    }
                    report = null
                    count = 0
                }
            }) { Text(stringResource(R.string.bug_clear)) }
        },
    )

    report?.let { draft ->
        val content = remember(draft, format) { if (format == ReportFormat.JSON) draft.toString(2) else readable(context, draft) }
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text(stringResource(R.string.bug_report_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.bug_review_before_share))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ReportFormat.entries.forEach { type ->
                            FilterChip(type == format, { format = type }, { Text(stringResource(type.label)) })
                        }
                    }
                    SelectionContainer(Modifier.weight(1f, fill = false).heightIn(max = 280.dp)) {
                        Text(content, Modifier.verticalScroll(rememberScrollState()))
                    }
                }
            },
            dismissButton = { TextButton(onClick = { report = null }) { Text(stringResource(R.string.bug_close)) } },
            confirmButton = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        runCatching {
                            val clip = ClipData.newPlainText(context.getString(R.string.bug_report_title), content)
                            clip.description.extras = android.os.PersistableBundle().apply {
                                putBoolean("android.content.extra.IS_SENSITIVE", true)
                            }
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                        }.onSuccess { notice(R.string.bug_copied) }.onFailure { notice(R.string.bug_export_failed) }
                    }) { Text(stringResource(R.string.bug_copy)) }
                    TextButton(onClick = {
                        pendingExport = format to content
                        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType(format.mime).putExtra(Intent.EXTRA_TITLE, "DeXAdvanced-report.${format.extension}")
                        runCatching { export.launch(intent) }.onFailure {
                            pendingExport = null
                            notice(R.string.bug_export_failed)
                        }
                    }) { Text(stringResource(R.string.bug_export)) }
                    TextButton(onClick = {
                        val chosen = format
                        scope.launch {
                            val share = withContext(Dispatchers.IO) {
                                runCatching {
                                    val folder = File(context.cacheDir, "bug-reports").apply { mkdirs() }
                                    val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000
                                    folder.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
                                    val file = File.createTempFile("DeXAdvanced-report-", ".${chosen.extension}", folder)
                                    file.writeText(content)
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.reports", file)
                                    Intent(Intent.ACTION_SEND).setType(chosen.mime).putExtra(Intent.EXTRA_STREAM, uri)
                                        .apply { clipData = ClipData.newRawUri(file.name, uri) }
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }.onFailure { DiagnosticLog.record(context, "host", "diagnostics.share", it) }.getOrNull()
                            }
                            if (share == null || runCatching { context.startActivity(Intent.createChooser(share, null)) }.isFailure) {
                                notice(R.string.bug_export_failed)
                            }
                        }
                    }) { Text(stringResource(R.string.bug_share)) }
                }
            },
        )
    }
}
