package com.dexadvanced.lab

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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

internal data class ReportDraft(
    val report: JSONObject,
    val targets: List<BugReportTarget>,
    val initialTargetId: String,
    val allOtaTasks: List<String>,
)

private data class PendingGitHubExport(
    val filename: String,
    val txtContent: String,
    val githubUrl: String,
)

private fun buildReportDraft(context: Context, features: List<ModularFeature>, selected: String?): ReportDraft {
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
        .put("moduleChannels", JSONObject(ModuleRegistry.installedIds(context).associateWith {
            ModuleRegistry.installedRevision(context, it)?.releaseState()?.let(GitHubBugReport::channelLabel) ?: "Unknown"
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
    val otaEntries = PackageActivityLog.entries(context)
    val filtered = if (selected == null || selected == "report") errors else {
        val id = otaEntries.firstOrNull { it.id == selected }?.diagnosticId ?: selected
        errors.filter { it.optString("id") == id }
    }
    val report = JSONObject().put("formatVersion", 1).put("exportedAt", Instant.now().toString())
        .put("environmentAtExport", state).put("errors", JSONArray(filtered)).put("moduleObservations", observations)
    val targets = GitHubBugReport.discoverTargets(context, features, errors, otaEntries)
    val otaRecords = otaEntries.map {
        BugReportOtaRecord(it.id, it.moduleId, it.action, it.outcome, it.title, it.diagnosticId, it.time, it.detailSummary)
    }
    val initialTargetId = GitHubBugReport.resolveInitialTargetId(selected, errors, otaRecords, targets)
    val allOtaTasks = otaEntries.take(8).map { entry ->
        val ts = runCatching { Instant.ofEpochMilli(entry.time).toString() }.getOrDefault(entry.time.toString())
        listOfNotNull(
            ts,
            entry.moduleId,
            entry.action,
            entry.outcome,
            entry.diagnosticId?.let { "diag=$it" },
            entry.detailSummary?.let(DiagnosticLog::redact),
        ).joinToString(" | ")
    }
    return ReportDraft(report, targets, initialTargetId, allOtaTasks)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BugReportPanelActions(
    count: Int,
    working: Boolean,
    onPreview: () -> Unit,
    onClear: () -> Unit,
) {
    Text(stringResource(R.string.bug_error_count, count))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !working, onClick = onPreview) {
            Text(stringResource(if (working) R.string.bug_analyzing else R.string.bug_preview))
        }
        TextButton(onClick = onClear) {
            Text(stringResource(R.string.bug_clear))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BugReportPreviewDialog(
    targets: List<BugReportTarget>,
    selectedTargetId: String,
    txtContent: String,
    onSelectTarget: (String) -> Unit,
    onDismiss: () -> Unit,
    onReportOnGitHub: (BugReportTarget, String) -> Unit,
) {
    val activeTarget = targets.firstOrNull { it.id == selectedTargetId } ?: targets.first()
    val statusInitFailed = stringResource(R.string.bug_report_status_init_failed)
    val statusNotInstalled = stringResource(R.string.bug_report_status_not_installed)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bug_report_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.bug_report_public_warning), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.bug_report_module_selector), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 112.dp)
                        .verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    targets.forEach { target ->
                        val suffix = when {
                            target.initFailed -> " ($statusInitFailed)"
                            !target.installed -> " ($statusNotInstalled)"
                            target.id != GitHubBugReport.HOST_TARGET_ID && target.installedVersion != null ->
                                " · ${target.installedVersion}"
                            else -> ""
                        }
                        FilterChip(
                            selected = target.id == activeTarget.id,
                            onClick = { onSelectTarget(target.id) },
                            label = { Text("${target.displayName}$suffix") },
                        )
                    }
                }
                Surface(
                    tonalElevation = 1.dp,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 120.dp, max = 280.dp),
                ) {
                    SelectionContainer(Modifier.fillMaxWidth().padding(10.dp)) {
                        Text(
                            text = txtContent,
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.bug_close))
            }
        },
        confirmButton = {
            Button(onClick = { onReportOnGitHub(activeTarget, txtContent) }) {
                Text(stringResource(R.string.bug_report_github))
            }
        },
    )
}

@Composable
internal fun BugReportContent(features: List<ModularFeature>, requestedError: String?, onRequestOpened: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by DiagnosticLog.changes.collectAsStateWithLifecycle()
    var count by remember { mutableStateOf(0) }
    var draft by remember { mutableStateOf<ReportDraft?>(null) }
    var selectedTargetId by remember { mutableStateOf(GitHubBugReport.HOST_TARGET_ID) }
    var pendingGitHub by remember { mutableStateOf<PendingGitHubExport?>(null) }
    var fallbackMessage by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }

    fun notice(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun noticeText(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    suspend fun load(selected: String?) {
        working = true
        try {
            val loaded = withContext(Dispatchers.IO) { buildReportDraft(context, features, selected) }
            draft = loaded
            selectedTargetId = loaded.initialTargetId
            if (selected != null && selected != "report" && loaded.report.getJSONArray("errors").length() == 0) {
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
    val exportForGitHub = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = pendingGitHub
        pendingGitHub = null
        if (pending == null) return@rememberLauncherForActivityResult
        val uri = result.data?.data
        scope.launch {
            val outcome = GitHubBugReport.completeGitHubSaveFlow(
                resultOk = result.resultCode == Activity.RESULT_OK,
                hasUri = uri != null,
                writeReport = {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            requireNotNull(context.contentResolver.openOutputStream(checkNotNull(uri), "wt"))
                                .bufferedWriter().use { it.write(pending.txtContent) }
                        }.onFailure { DiagnosticLog.record(context, "host", "diagnostics.github-export", it) }
                    }
                },
                openGitHub = {
                    val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(pending.githubUrl))
                    runCatching { context.startActivity(openIntent) }.isSuccess
                },
            )
            when (outcome) {
                GitHubBugReport.GitHubSaveOutcome.Cancelled ->
                    notice(R.string.bug_report_github_save_cancelled)
                is GitHubBugReport.GitHubSaveOutcome.SaveFailed ->
                    noticeText(context.getString(R.string.bug_report_github_save_failed, outcome.reason))
                GitHubBugReport.GitHubSaveOutcome.SavedAndOpened ->
                    noticeText(context.getString(R.string.bug_report_github_saved_opening, pending.filename))
                GitHubBugReport.GitHubSaveOutcome.SavedNoBrowser ->
                    fallbackMessage = context.getString(
                        R.string.bug_report_github_no_browser,
                        pending.filename,
                        GitHubBugReport.GITHUB_NEW_ISSUE_URL,
                    )
            }
        }
    }

    BugReportPanelActions(
        count = count,
        working = working,
        onPreview = { scope.launch { load(null) } },
        onClear = { confirmClear = true },
    )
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
                    draft = null
                    count = 0
                }
            }) { Text(stringResource(R.string.bug_clear)) }
        },
    )
    fallbackMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { fallbackMessage = null },
            title = { Text(stringResource(R.string.bug_report_github)) },
            text = { SelectionContainer { Text(message) } },
            confirmButton = {
                TextButton(onClick = { fallbackMessage = null }) { Text(stringResource(R.string.bug_close)) }
            },
        )
    }

    draft?.let { loaded ->
        val activeTarget = loaded.targets.firstOrNull { it.id == selectedTargetId }
            ?: loaded.targets.first()
        val titleHeading = stringResource(R.string.bug_report_title)
        val envHeading = stringResource(R.string.bug_environment)
        val obsHeading = stringResource(R.string.bug_module_observations)
        val txtContent = remember(loaded, activeTarget, titleHeading, envHeading, obsHeading) {
            GitHubBugReport.buildTextReport(
                target = activeTarget,
                report = loaded.report,
                allOtaTasks = loaded.allOtaTasks,
                titleHeading = titleHeading,
                environmentHeading = envHeading,
                observationsHeading = obsHeading,
            )
        }
        BugReportPreviewDialog(
            targets = loaded.targets,
            selectedTargetId = activeTarget.id,
            txtContent = txtContent,
            onSelectTarget = { selectedTargetId = it },
            onDismiss = { draft = null },
            onReportOnGitHub = { target, content ->
                val filename = GitHubBugReport.buildReportFilename(target, BuildConfig.VERSION_NAME)
                val locale = context.resources.configuration.locales[0]
                val deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
                val githubUrl = GitHubBugReport.buildGitHubIssueUrl(
                    target = target,
                    baseVersion = BuildConfig.VERSION_NAME,
                    baseBuildId = BuildConfig.LAB_BUILD_ID,
                    coreVersion = CoreContract.CURRENT.version(),
                    coreApi = CoreContract.CURRENT.apiVersion(),
                    deviceSummary = deviceSummary,
                    filename = filename,
                    vietnamese = locale.language.equals("vi", ignoreCase = true),
                )
                pendingGitHub = PendingGitHubExport(filename, content, githubUrl)
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, filename)
                runCatching { exportForGitHub.launch(intent) }.onFailure {
                    pendingGitHub = null
                    noticeText(context.getString(R.string.bug_report_github_save_failed, it.message ?: "unavailable"))
                }
            },
        )
    }
}
