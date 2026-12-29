package com.dexadvanced.lab

import android.content.Context
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.shizuku.DiagnosticLog
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal data class BugReportTarget(
    val id: String,
    val displayName: String,
    val installed: Boolean,
    val installedVersion: String?,
    val channel: String,
    val initFailed: Boolean,
    val otaTasks: List<String> = emptyList(),
)

internal data class BugReportModuleDescriptor(
    val id: String,
    val displayName: String,
    val expectsFeatureEntry: Boolean,
)

internal data class BugReportOtaRecord(
    val id: String,
    val moduleId: String?,
    val action: String?,
    val outcome: String?,
    val title: String?,
    val diagnosticId: String?,
    val time: Long,
    val summary: String?,
)

/**
 * Pure helper for dynamic module discovery, redacted TXT report generation, and manual GitHub
 * issue creation links. Never performs network calls, authentication, or automatic posting.
 */
internal object GitHubBugReport {
    const val HOST_TARGET_ID = "host"
    const val GITHUB_NEW_ISSUE_URL = "https://github.com/bjendaik/DexAdvanced/issues/new"

    private val FILENAME_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US).withZone(ZoneOffset.UTC)
    private val ISO_SANITIZE = Regex("[^A-Za-z0-9._-]+")

    fun discoverTargets(
        context: Context,
        features: List<ModularFeature>,
        errors: List<JSONObject>,
        otaEntries: List<PackageActivityLog.Entry>,
    ): List<BugReportTarget> {
        val specs = ModuleRegistry.specs(context)
        val descriptors = LinkedHashMap<String, BugReportModuleDescriptor>()
        for (spec in specs) {
            descriptors[spec.id] = BugReportModuleDescriptor(
                id = spec.id,
                displayName = spec.title(context),
                expectsFeatureEntry = spec.entryClass != null,
            )
        }
        val dual = ModuleCatalog.cachedDualModuleIndex(context)
        val baseline = ModuleCatalog.cachedCurrentBuildCatalog(context)
        listOfNotNull(baseline, dual?.stable()?.catalog(), dual?.dev()?.catalog()).forEach { catalog ->
            for (entry in catalog.modules.values) {
                descriptors.putIfAbsent(
                    entry.id,
                    BugReportModuleDescriptor(
                        id = entry.id,
                        displayName = entry.localizedTitle(context),
                        expectsFeatureEntry = entry.entryClass != null && entry.entryClass.isNotBlank(),
                    ),
                )
            }
        }
        val installedIds = ModuleRegistry.installedIds(context)
        val revisions = installedIds.mapNotNull { id ->
            ModuleRegistry.installedRevision(context, id)?.let { id to it }
        }.toMap()
        val otaRecords = otaEntries.map {
            BugReportOtaRecord(
                id = it.id,
                moduleId = it.moduleId,
                action = it.action,
                outcome = it.outcome,
                title = it.title,
                diagnosticId = it.diagnosticId,
                time = it.time,
                summary = it.detailSummary,
            )
        }
        return discoverTargetsFromInputs(
            hostDisplayName = context.getString(R.string.bug_report_target_host),
            hostVersion = BuildConfig.VERSION_NAME,
            descriptors = descriptors.values.toList(),
            installedIds = installedIds,
            installedRevisions = revisions,
            loadedFeatureIds = features.map { it.id }.toSet(),
            errorModuleIds = errors.mapNotNull { it.optString("moduleId").ifBlank { null } },
            otaRecords = otaRecords,
        )
    }

    internal sealed class GitHubSaveOutcome {
        data object Cancelled : GitHubSaveOutcome()
        data class SaveFailed(val reason: String) : GitHubSaveOutcome()
        data object SavedAndOpened : GitHubSaveOutcome()
        data object SavedNoBrowser : GitHubSaveOutcome()
    }

    internal suspend fun completeGitHubSaveFlow(
        resultOk: Boolean,
        hasUri: Boolean,
        writeReport: suspend () -> Result<Unit>,
        openGitHub: () -> Boolean,
    ): GitHubSaveOutcome {
        if (!resultOk || !hasUri) return GitHubSaveOutcome.Cancelled
        val writeResult = writeReport()
        if (writeResult.isFailure) {
            return GitHubSaveOutcome.SaveFailed(writeResult.exceptionOrNull()?.message ?: "IO error")
        }
        return if (openGitHub()) GitHubSaveOutcome.SavedAndOpened else GitHubSaveOutcome.SavedNoBrowser
    }

    internal fun hasRelevantOtaFailure(records: List<BugReportOtaRecord>): Boolean {
        if (records.isEmpty()) return false
        val latest = records.maxByOrNull { it.time } ?: return false
        if (latest.action.equals("REMOVE", ignoreCase = true) && latest.outcome.equals("SUCCESS", ignoreCase = true)) {
            return false
        }
        return records.any { rec ->
            rec.outcome.equals("FAILED", ignoreCase = true) ||
                rec.outcome.equals("DEX_ACTIVE", ignoreCase = true) ||
                !rec.diagnosticId.isNullOrBlank()
        }
    }

    internal fun discoverTargetsFromInputs(
        hostDisplayName: String,
        hostVersion: String,
        descriptors: List<BugReportModuleDescriptor>,
        installedIds: Set<String>,
        installedRevisions: Map<String, CatalogPolicy.ModuleRevision>,
        loadedFeatureIds: Set<String>,
        errorModuleIds: List<String>,
        otaRecords: List<BugReportOtaRecord>,
    ): List<BugReportTarget> {
        // Catalog / registry descriptors are used strictly for metadata lookup, never to populate
        // uninstalled modules that have no errors or OTA failures.
        val metadataById = LinkedHashMap<String, BugReportModuleDescriptor>()
        for (descriptor in descriptors) {
            if (descriptor.id.isNotBlank() && descriptor.id != HOST_TARGET_ID) {
                metadataById[descriptor.id] = descriptor
            }
        }

        val otaByModule = otaRecords.groupBy { it.moduleId ?: HOST_TARGET_ID }
        val otaTitleById = LinkedHashMap<String, String>()
        for (record in otaRecords) {
            val id = record.moduleId
            val title = record.title?.trim()
            if (!id.isNullOrBlank() && !title.isNullOrBlank()) {
                otaTitleById.putIfAbsent(id, title)
            }
        }

        val eligibleIds = LinkedHashSet<String>()
        for (id in installedIds) {
            if (id.isNotBlank() && id != HOST_TARGET_ID) eligibleIds.add(id)
        }
        for (id in loadedFeatureIds) {
            if (id.isNotBlank() && id != HOST_TARGET_ID) eligibleIds.add(id)
        }
        for (id in errorModuleIds) {
            if (id.isNotBlank() && id != HOST_TARGET_ID && id != "unknown") eligibleIds.add(id)
        }
        for ((id, records) in otaByModule) {
            if (id.isNotBlank() && id != HOST_TARGET_ID && id != "unknown" && hasRelevantOtaFailure(records)) {
                eligibleIds.add(id)
            }
        }

        fun formatOta(records: List<BugReportOtaRecord>?): List<String> =
            records.orEmpty().take(6).map { rec ->
                val ts = runCatching { Instant.ofEpochMilli(rec.time).toString() }.getOrDefault(rec.time.toString())
                val parts = listOfNotNull(
                    ts,
                    rec.action,
                    rec.outcome,
                    rec.diagnosticId?.let { "diag=$it" },
                    rec.summary?.let { DiagnosticLog.redact(it) },
                )
                parts.joinToString(" | ")
            }

        val targets = ArrayList<BugReportTarget>(eligibleIds.size + 1)
        targets.add(
            BugReportTarget(
                id = HOST_TARGET_ID,
                displayName = hostDisplayName,
                installed = true,
                installedVersion = hostVersion,
                channel = "Base/Core",
                initFailed = false,
                otaTasks = formatOta(otaByModule[HOST_TARGET_ID]),
            ),
        )
        for (id in eligibleIds) {
            val installed = id in installedIds
            val meta = metadataById[id]
            val displayName = meta?.displayName?.ifBlank { null }
                ?: otaTitleById[id]
                ?: id
            val expectsFeatureEntry = meta?.expectsFeatureEntry ?: installed
            val revision = installedRevisions[id]
            val channel = when {
                revision != null -> channelLabel(revision.releaseState())
                installed -> "Unknown"
                else -> "Not installed"
            }
            val initFailed = installed && expectsFeatureEntry && id !in loadedFeatureIds
            targets.add(
                BugReportTarget(
                    id = id,
                    displayName = displayName,
                    installed = installed,
                    installedVersion = revision?.version(),
                    channel = channel,
                    initFailed = initFailed,
                    otaTasks = formatOta(otaByModule[id]),
                ),
            )
        }
        return targets
    }

    internal fun channelLabel(state: ModuleReleaseState): String = when (state) {
        ModuleReleaseState.STABLE -> "Stable"
        ModuleReleaseState.DEV -> "DEV"
        ModuleReleaseState.ALPHA -> "ALPHA"
        ModuleReleaseState.BETA -> "BETA"
        ModuleReleaseState.RC -> "RC"
    }

    internal fun resolveInitialTargetId(
        requestedError: String?,
        errors: List<JSONObject>,
        otaRecords: List<BugReportOtaRecord>,
        targets: List<BugReportTarget>,
    ): String {
        val validIds = targets.map { it.id }.toSet()
        if (!requestedError.isNullOrBlank() && requestedError != "report") {
            val matchedOta = otaRecords.firstOrNull { it.id == requestedError || it.diagnosticId == requestedError }
            val otaMod = matchedOta?.moduleId
            if (otaMod != null && otaMod in validIds) return otaMod
            val diagId = matchedOta?.diagnosticId ?: requestedError
            val matchedError = errors.firstOrNull { it.optString("id") == diagId }
            val errMod = matchedError?.optString("moduleId")?.ifBlank { null }
            if (errMod != null && errMod in validIds) return errMod
            if (requestedError in validIds) return requestedError
        }
        val latestMod = errors.firstOrNull()?.optString("moduleId")?.ifBlank { null }
        if (latestMod != null && latestMod in validIds) return latestMod
        return HOST_TARGET_ID
    }

    internal fun buildReportFilename(
        target: BugReportTarget,
        hostVersion: String,
        exportedAt: Instant = Instant.now(),
    ): String {
        val safeModule = sanitizeSegment(target.id.ifBlank { HOST_TARGET_ID })
        val rawVersion = target.installedVersion?.ifBlank { null }
            ?: if (target.id == HOST_TARGET_ID) hostVersion else "uninstalled"
        val safeVersion = sanitizeSegment(rawVersion)
        val ts = FILENAME_TIME.format(exportedAt)
        return "DexAdvanced-$safeModule-$safeVersion-report-$ts.txt"
    }

    private fun sanitizeSegment(raw: String): String =
        raw.trim().replace(ISO_SANITIZE, "_").trim('_').ifBlank { "unknown" }.take(40)

    internal fun buildGitHubIssueUrl(
        target: BugReportTarget,
        baseVersion: String,
        baseBuildId: String,
        coreVersion: String,
        coreApi: Int,
        deviceSummary: String,
        filename: String,
        vietnamese: Boolean,
    ): String {
        val versionPart = target.installedVersion ?: if (target.id == HOST_TARGET_ID) baseVersion else "not installed"
        val body = if (vietnamese) {
            buildString {
                appendLine("### Thông tin thành phần")
                appendLine("- Module: `${target.id}` (${target.displayName})")
                appendLine("- Phiên bản: `$versionPart` (${target.channel})")
                if (target.initFailed) appendLine("- Trạng thái khởi tạo: Lỗi khởi tạo module")
                appendLine("- Base / Core: `$baseVersion` (`$baseBuildId`) · Core `$coreVersion` (API `$coreApi`)")
                appendLine("- Thiết bị: ${DiagnosticLog.redact(deviceSummary)}")
                appendLine()
                appendLine("### Mô tả lỗi (người dùng tự điền)")
                appendLine("<!-- Mô tả ngắn gọn lỗi xảy ra -->")
                appendLine()
                appendLine("### Các bước tái hiện")
                appendLine("1. ")
                appendLine("2. ")
                appendLine()
                appendLine("### Kết quả mong đợi / Kết quả thực tế")
                appendLine("- Mong đợi: ")
                appendLine("- Thực tế: ")
                appendLine()
                appendLine("### File báo cáo chẩn đoán TXT")
                appendLine("<!-- Vui lòng đính kèm file TXT đã lưu: $filename -->")
            }
        } else {
            buildString {
                appendLine("### Component information")
                appendLine("- Module: `${target.id}` (${target.displayName})")
                appendLine("- Version: `$versionPart` (${target.channel})")
                if (target.initFailed) appendLine("- Init status: Module initialization failed")
                appendLine("- Base / Core: `$baseVersion` (`$baseBuildId`) · Core `$coreVersion` (API `$coreApi`)")
                appendLine("- Device: ${DiagnosticLog.redact(deviceSummary)}")
                appendLine()
                appendLine("### What happened (fill in)")
                appendLine("<!-- Describe the issue you experienced -->")
                appendLine()
                appendLine("### Steps to reproduce")
                appendLine("1. ")
                appendLine("2. ")
                appendLine()
                appendLine("### Expected vs Actual behavior")
                appendLine("- Expected: ")
                appendLine("- Actual: ")
                appendLine()
                appendLine("### Diagnostic TXT report")
                appendLine("<!-- Please attach the saved TXT report file: $filename -->")
            }
        }
        val encoded = URLEncoder.encode(body, StandardCharsets.UTF_8.name())
        return "$GITHUB_NEW_ISSUE_URL?body=$encoded"
    }

    internal fun buildTextReport(
        target: BugReportTarget,
        report: JSONObject,
        allOtaTasks: List<String>,
        titleHeading: String,
        environmentHeading: String,
        observationsHeading: String,
    ): String = buildString {
        val env = report.optJSONObject("environmentAtExport") ?: JSONObject()
        val exportedAt = report.optString("exportedAt")
        appendLine("=== $titleHeading ===")
        appendLine("Exported at: $exportedAt")
        appendLine()
        appendLine("=== Selected Module / Component ===")
        appendLine("Module ID: ${target.id}")
        appendLine("Module Name: ${DiagnosticLog.redact(target.displayName)}")
        appendLine("Installed: ${target.installed}")
        appendLine("Installed Version: ${target.installedVersion ?: "not installed"}")
        appendLine("Channel: ${target.channel}")
        if (target.initFailed) appendLine("Initialization: FAILED (split installed but not loaded)")
        appendLine()
        appendLine("=== Device & App Summary ===")
        appendLine("Device: ${env.optString("manufacturer")} ${env.optString("model")}".trim())
        appendLine("Android: ${env.optString("androidVersion")} (API ${env.optInt("androidApi")})")
        val oneUi = env.opt("oneUiPlatformVersion")
        appendLine("One UI Platform: ${if (oneUi == null || oneUi == JSONObject.NULL) "n/a" else oneUi}")
        appendLine("Base: ${env.optString("hostVersion")} (versionCode=${env.optInt("versionCode")}, buildId=${env.optString("buildId")})")
        appendLine("Core: ${env.optString("coreVersion")} (API ${env.optInt("coreApi")})")
        appendLine("Shizuku: ${env.optString("shizuku")}")
        val dexMode = env.opt("samsungDexMode")
        appendLine("Samsung DeX Mode: ${if (dexMode == null || dexMode == JSONObject.NULL) "n/a" else dexMode}")
        val displayCount = env.opt("displayCount")
        appendLine("Display Count: ${if (displayCount == null || displayCount == JSONObject.NULL) "n/a" else displayCount}")
        appendLine()

        val otaLines = if (target.otaTasks.isNotEmpty()) target.otaTasks else allOtaTasks
        if (otaLines.isNotEmpty()) {
            appendLine("=== Recent Module / OTA Operations ===")
            for (line in otaLines) {
                appendLine("- ${DiagnosticLog.redact(line)}")
            }
            appendLine()
        }

        val recovery = env.optJSONArray("recovery")
        if (recovery != null && recovery.length() > 0) {
            appendLine("=== System Recovery State ===")
            appendLine(DiagnosticLog.redact(recovery.toString(2)))
            appendLine()
        }

        appendLine("=== $environmentHeading ===")
        appendLine(DiagnosticLog.redact(env.toString(2)))
        appendLine()

        val errors = report.optJSONArray("errors") ?: JSONArray()
        val matchingErrors = ArrayList<JSONObject>()
        val otherErrors = ArrayList<JSONObject>()
        for (index in 0 until errors.length()) {
            val item = errors.getJSONObject(index)
            if (target.id == HOST_TARGET_ID || item.optString("moduleId") == target.id) {
                matchingErrors.add(item)
            } else {
                otherErrors.add(item)
            }
        }

        appendLine("=== Error Logs (${target.id}: ${matchingErrors.size}, other: ${otherErrors.size}) ===")
        fun appendErrorList(list: List<JSONObject>) {
            for (error in list) {
                appendLine("${error.optString("id")} · ${error.optString("moduleId")} · ${error.optString("feature")}")
                val metadata = JSONObject(error.toString())
                metadata.remove("stackTrace")
                metadata.remove("detail")
                appendLine(DiagnosticLog.redact(metadata.toString(2)))
                val trace = error.optString("stackTrace").ifBlank { error.optString("detail") }
                appendLine(DiagnosticLog.redact(trace))
                appendLine()
            }
        }
        if (matchingErrors.isEmpty()) {
            appendLine("(No recorded errors for ${target.id})")
            appendLine()
        } else {
            appendErrorList(matchingErrors)
        }
        if (otherErrors.isNotEmpty()) {
            appendLine("=== Other Recorded Errors ===")
            appendErrorList(otherErrors)
        }

        appendLine("=== $observationsHeading ===")
        val observations = report.optJSONObject("moduleObservations") ?: JSONObject()
        append(DiagnosticLog.redact(observations.toString(2)))
    }
}
