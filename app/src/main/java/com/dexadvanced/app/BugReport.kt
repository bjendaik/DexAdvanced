package com.dexadvanced.app

import android.content.Context
import android.os.Build
import com.chargingdisplay.test.BatteryProtectionStatus
import com.chargingdisplay.test.LogEntry
import com.dexadvanced.multimonitor.readMultiMonitorProblems
import com.dexadvanced.shizuku.ShizukuStatus
import com.nhb.sda.DisplayModule
import dev.dexweb.DexWeb
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import vn.spenairmouse.dex.SpenStatus

internal data class BugReport(val title: String, val summary: String, val body: String)

internal suspend fun analyzeBugReport(
    context: Context,
    shizuku: ShizukuStatus,
    externalDisplays: Int,
    displayProblem: DisplayModule.Operation?,
    dexScreenOffFailed: Boolean,
    pen: SpenStatus?,
    protection: BatteryProtectionStatus,
    chargingLog: List<LogEntry>,
): BugReport = withContext(Dispatchers.IO) {
    val findings = buildList {
        if (shizuku != ShizukuStatus.READY) {
            add("Shizuku — ${shizuku.getLabel(context)}")
        } else {
            val feature = context.getString(R.string.nav_multi_monitor)
            for (problem in readMultiMonitorProblems()) {
                val reason = problem.samsungReason?.let {
                    " (${context.getString(R.string.bug_samsung_reason, it)})"
                }.orEmpty()
                add("$feature — ${context.getString(problem.message)}$reason")
            }
        }
        if (displayProblem != null) {
            val operation = when (displayProblem) {
                DisplayModule.Operation.HIGH_REFRESH -> R.string.bug_display_high_refresh
                DisplayModule.Operation.MODE_TRIAL -> R.string.bug_display_mode
                DisplayModule.Operation.SCALE -> R.string.bug_display_scale
                DisplayModule.Operation.APP_PACING -> R.string.bug_display_pacing
            }
            val description = context.getString(R.string.bug_display_failed, context.getString(operation))
            add("${context.getString(R.string.nav_display)} — $description")
        }
        val webProblem = when (DexWeb.lastSessionFailure()) {
            DexWeb.SessionFailure.PHONE_LOCKED -> dev.dexweb.R.string.web_unlock_required
            DexWeb.SessionFailure.SHIZUKU_DISCONNECTED -> dev.dexweb.R.string.web_shizuku_disconnected
            DexWeb.SessionFailure.WIRELESS_BUSY -> dev.dexweb.R.string.web_wireless_display_busy
            DexWeb.SessionFailure.START -> R.string.bug_web_start_failed
            DexWeb.SessionFailure.VIDEO -> R.string.bug_web_video_failed
            DexWeb.SessionFailure.INPUT -> R.string.bug_web_input_failed
            else -> null
        }
        if (webProblem != null) {
            add("${context.getString(R.string.nav_dex_web)} — ${context.getString(webProblem)}")
        }
        if (dexScreenOffFailed) {
            add("${context.getString(R.string.nav_phone_mirror)} — ${context.getString(R.string.bug_screen_off_failed)}")
        }
        val penProblem = when {
            pen == null -> null
            !pen.sdkAvailable -> R.string.pen_missing_sdk
            pen.sessionRunning && !pen.pointerReady -> R.string.bug_spen_waiting
            else -> null
        }
        if (penProblem != null) {
            add("${context.getString(R.string.nav_spen)} — ${context.getString(penProblem)}")
        }
        if (protection.restorePending && !protection.running && !protection.stopping) {
            add("${context.getString(R.string.nav_charging)} — ${context.getString(R.string.bug_charging_restore)}")
        }
        val latestChargingEvents = chargingLog.associateBy(LogEntry::scope).values
        if (latestChargingEvents.any(LogEntry::isFailure)) {
            add("${context.getString(R.string.nav_charging)} — ${context.getString(R.string.bug_charging_failed)}")
        }
    }
    val crash = CrashReport.read(context)
    val analysis = findings.ifEmpty { listOf(context.getString(R.string.bug_no_findings)) }.joinToString("\n") { "- $it" }
    val title = "DeX Advanced ${BuildConfig.VERSION_NAME} · ${context.getString(R.string.bug_report_title)}"
    val environment = buildString {
        appendLine("- DeX Advanced ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("- ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("- Shizuku — ${shizuku.name}")
        appendLine("- ${context.getString(R.string.bug_external_displays, externalDisplays)}")
        append("- ${Instant.now()}")
    }
    val summary = buildString {
        appendLine(analysis)
        if (crash != null) {
            appendLine()
            appendLine(context.getString(R.string.bug_last_crash))
            appendLine(crash)
        }
        appendLine()
        appendLine(context.getString(R.string.bug_environment))
        append(environment)
    }
    val body = buildString {
        appendLine("## ${context.getString(R.string.bug_reproduce)}")
        appendLine()
        appendLine("<!-- ${context.getString(R.string.bug_reproduce_hint)} -->")
        appendLine()
        appendLine("## ${context.getString(R.string.bug_analysis)}")
        appendLine(analysis)
        if (crash != null) {
            appendLine()
            appendLine("### ${context.getString(R.string.bug_last_crash)}")
            appendLine("```")
            appendLine(crash)
            appendLine("```")
        }
        appendLine()
        appendLine("## ${context.getString(R.string.bug_environment)}")
        append(environment)
    }
    BugReport(title, summary, body)
}
