package com.dexadvanced.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BugReportContent(analyze: suspend (Context) -> BugReport) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<BugReport?>(null) }

    Text(stringResource(R.string.bug_report_hint), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(
        onClick = {
            working = true
            failed = false
            scope.launch {
                try {
                    report = analyze(context)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    failed = true
                } finally {
                    working = false
                }
            }
        },
        enabled = !working,
    ) {
        Text(stringResource(if (working) R.string.bug_analyzing else R.string.bug_analyze))
    }
    if (failed) Text(stringResource(R.string.bug_analyze_failed), color = MaterialTheme.colorScheme.error)

    report?.let { draft ->
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text(stringResource(R.string.bug_report_title)) },
            text = {
                Column {
                    SelectionContainer(Modifier.weight(1f, fill = false).heightIn(max = 340.dp)) {
                        Text(draft.summary, Modifier.verticalScroll(rememberScrollState()))
                    }
                    TextButton(onClick = { copyReport(context, draft) }) {
                        Text(stringResource(R.string.bug_copy))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { report = null }) {
                    Text(stringResource(R.string.bug_close))
                }
            },
            confirmButton = {
                TextButton(onClick = { openGitHubDraft(context, draft) }) {
                    Text(stringResource(R.string.bug_open_github))
                }
            },
        )
    }
}

private fun copyReport(context: Context, report: BugReport, message: Int = R.string.bug_copied) {
    context.getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText(report.title, report.body))
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

private fun openGitHubDraft(context: Context, report: BugReport) {
    val issue = Uri.parse("https://github.com/${ReleaseUpdates.REPOSITORY}/issues/new")
    val titled = issue.buildUpon().appendQueryParameter("title", report.title).build()
    val draft = titled.buildUpon().appendQueryParameter("body", report.body).build()
    val needsPaste = draft.toString().length > 7_000
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, if (needsPaste) titled else draft))
        if (needsPaste) copyReport(context, report, R.string.bug_paste_github)
    } catch (_: ActivityNotFoundException) {
        copyReport(context, report, R.string.bug_browser_unavailable)
    }
}
