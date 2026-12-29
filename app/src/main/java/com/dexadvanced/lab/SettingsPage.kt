package com.dexadvanced.lab

import android.app.Activity
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.sdk.CoreContract
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsPage(
    activity: Activity,
    appearance: Appearance,
    shizuku: ShizukuStatus,
    loadedFeatures: Map<String, ModularFeature>,
    onAppearance: (Appearance) -> Unit,
    onShizuku: () -> Unit,
    onRevokeShizuku: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    withInstallPermission: (() -> Unit) -> Unit,
    requestedError: String?,
    onReportOpened: () -> Unit,
    onReplay: (String) -> Unit,
) {
    val context = LocalContext.current
    var showGuides by rememberSaveable { mutableStateOf(false) }

    Page(stringResource(R.string.nav_settings), R.drawable.ic_settings) {
        SettingsUpdate(withInstallPermission)

        HoverTooltip(stringResource(R.string.tip_settings_language)) {
            Panel(stringResource(R.string.app_language)) {
                val selected = AppLocales.currentTag(context)
                Choices(
                    listOf(AppLocales.TAG_SYSTEM, AppLocales.TAG_VI, AppLocales.TAG_EN),
                    selected,
                    { tag ->
                        when (tag) {
                            AppLocales.TAG_VI -> "Tiếng Việt"
                            AppLocales.TAG_EN -> "English"
                            else -> stringResource(R.string.theme_system)
                        }
                    },
                ) { tag -> AppLocales.apply(context, tag, activity) }
            }
        }

        // Shizuku
        HoverTooltip(stringResource(R.string.tip_settings_shizuku)) {
            Panel(stringResource(R.string.shizuku_label)) {
                Text(shizuku.getLabel(context))
                if (shizuku == ShizukuStatus.READY) {
                    Text(stringResource(R.string.revoke_shizuku_hint), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onRevokeShizuku) { Text(stringResource(R.string.revoke_shizuku)) }
                } else {
                    OutlinedButton(onShizuku) { Text(stringResource(R.string.manage_shizuku)) }
                }
            }
        }

        PairedPanels(
            first = {
                HoverTooltip(stringResource(R.string.tip_settings_theme)) {
                    Panel(stringResource(R.string.appearance)) {
                        Choices(AppTheme.entries, appearance.theme, { stringResource(it.labelRes) }) {
                            onAppearance(appearance.copy(theme = it))
                        }
                    }
                }
            },
            second = {
                HoverTooltip(stringResource(R.string.tip_settings_menu)) {
                    Panel(stringResource(R.string.menu_position)) {
                        Choices(MenuPosition.entries, appearance.menu, { stringResource(it.labelRes) }) {
                            onAppearance(appearance.copy(menu = it))
                        }
                    }
                }
            },
        )

        Panel(stringResource(R.string.hover_tooltips_title)) {
            Row(
                Modifier.fillMaxWidth()
                    .toggleable(
                        value = appearance.hoverTooltips,
                        role = Role.Switch,
                        onValueChange = { enabled -> onAppearance(appearance.copy(hoverTooltips = enabled)) },
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.hover_tooltips_toggle), Modifier.weight(1f))
                Switch(checked = appearance.hoverTooltips, onCheckedChange = null)
            }
            Text(stringResource(R.string.hover_tooltips_hint), style = MaterialTheme.typography.bodySmall)
        }

        HoverTooltip(stringResource(R.string.tip_settings_backup)) {
            Panel(stringResource(R.string.backup_restore)) {
                Text(stringResource(R.string.backup_hint))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onExport) { Text(stringResource(R.string.backup_export)) }
                    OutlinedButton(onImport) { Text(stringResource(R.string.backup_import)) }
                }
            }
        }

        Panel(stringResource(R.string.bug_report_title), modifier = Modifier.tourAnchor("bug-report")) {
            BugReportContent(loadedFeatures.values.toList(), requestedError, onReportOpened)
        }
        Panel(stringResource(R.string.tour_settings)) {
            OutlinedButton(onClick = { showGuides = true }) { Text(stringResource(R.string.tour_replay)) }
        }
        if (showGuides) androidx.compose.material3.AlertDialog(
            onDismissRequest = { showGuides = false },
            title = { Text(stringResource(R.string.tour_settings)) },
            text = {
                androidx.compose.foundation.layout.Column {
                    TextButton(onClick = { showGuides = false; onReplay("general") }) {
                        Text(stringResource(R.string.tour_general))
                    }
                    loadedFeatures.values.filter { it.isSupported(context) && it.tutorial(context)?.steps
                        ?.any { step -> step.applicable(context) } == true }.forEach { feature ->
                        val spec = ModuleRegistry.find(context, feature.id)
                        if (spec != null) TextButton(onClick = { showGuides = false; onReplay(feature.id) }) {
                            Text(spec.title(context))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showGuides = false }) { Text(stringResource(R.string.bug_close)) }
            },
        )
    }
}

@Composable
private fun SettingsUpdate(withInstallPermission: (() -> Unit) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val operation by ModulePackageChange.operation.collectAsStateWithLifecycle()
    val update = operation?.takeIf { it.action == ModulePackageChange.Action.UPDATE && it.moduleId == null }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val latest by ModuleUpdates.latest.collectAsStateWithLifecycle()
    val info = latest?.takeIf { it.available }
    val currentNotes by produceState<ReleaseNotes?>(null, context) {
        value = withContext(Dispatchers.IO) { ReleaseNotesStore(context).installedBase() }
    }
    val tooltip = stringResource(R.string.tip_settings_update)
    val taps = remember { ExperimentalTaps() }
    var experimental by remember { mutableStateOf(ExperimentalMode.enabled(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, taps) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) taps.reset()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Panel(stringResource(R.string.software_update)) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().clickable {
            if (taps.tap(SystemClock.elapsedRealtime())) {
                val enabled = ExperimentalMode.toggle(context)
                experimental = enabled
                scope.launch {
                    withContext(Dispatchers.IO) {
                        ModuleUpdates.policyChanged(context)
                        if (enabled) runCatching { ModuleUpdates.check(context, force = true) }
                    }
                }
                Toast.makeText(context, if (enabled) R.string.experimental_enabled else R.string.experimental_disabled,
                    Toast.LENGTH_SHORT).show()
            }
        }) {
            StatusLine(stringResource(R.string.current_version), BuildConfig.VERSION_NAME, tooltip)
        }
        if (experimental) {
            Text(stringResource(R.string.experimental_enabled), style = MaterialTheme.typography.bodySmall)
        }
        Text(stringResource(R.string.core_version_info, CoreContract.CURRENT.version(), CoreContract.CURRENT.apiVersion()),
            style = MaterialTheme.typography.bodySmall)
        val status = when {
            update != null -> ""
            checking -> stringResource(R.string.update_checking)
            info != null && info.isAcceptance -> stringResource(R.string.update_acceptance_available, info.versionName)
            info != null -> stringResource(R.string.update_available, info.versionName)
            else -> message.ifEmpty { latest?.message.orEmpty() }
        }
        if (status.isNotEmpty()) Text(status)
        if (info != null) {
            val total = info.baseSize + info.matchedSplits.sumOf { info.catalog?.modules?.get(it)?.size ?: 0 }
            if (total > 0) Text(stringResource(R.string.release_notes_download_size,
                android.text.format.Formatter.formatFileSize(context, total)))
            Text(stringResource(R.string.release_notes_offer, info.versionName), style = MaterialTheme.typography.labelLarge)
            ReleaseNotesContent(info.releaseNotes)
        }
        Text(stringResource(R.string.release_notes_installed, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.labelLarge)
        ReleaseNotesContent(currentNotes)
        ReleaseHistoryButton(
            scopeId = ReleaseNotesStore.BASE,
            title = stringResource(R.string.app_name),
            experimental = experimental,
            installedVersion = BuildConfig.VERSION_NAME,
            availableVersion = info?.versionName,
            availableNotes = info?.releaseNotes,
        )
        HoverTooltip(tooltip) {
            OutlinedButton(
                enabled = !checking && operation == null && !ModuleInstaller.busy(context),
                onClick = {
                    if (info != null) {
                        withInstallPermission {
                            LabUpdateManager.installPairedFromCatalog(context, info)
                        }
                    } else {
                        checking = true
                        message = ""
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                 ModuleUpdates.check(context, force = true)
                            }
                            checking = false
                             result.onFailure {
                                 message = context.getString(R.string.lab_update_check_failed)
                             }
                        }
                    }
                },
            ) {
                val label = if (info != null) R.string.update_download else R.string.update_check
                OperationLabel(label, update)
            }
        }
        CancelPackageOperation(update)
    }
}
