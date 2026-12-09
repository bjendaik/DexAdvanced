package com.dexadvanced.app

import android.content.Context
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.chargingdisplay.test.BatteryProtectionStatus
import com.chargingdisplay.test.LogEntry
import com.dexadvanced.multimonitor.multiMonitorOverviewStatus
import com.dexadvanced.notifications.HoverTooltips
import com.dexadvanced.phonemirror.PhoneMirrorOverlayService
import com.dexadvanced.phonemirror.R as PhoneMirrorResources
import com.dexadvanced.shizuku.ShizukuStatus
import com.nhb.sda.DisplayModule
import dev.dexweb.DexWeb
import java.util.Locale
import kotlinx.coroutines.delay
import vn.spenairmouse.dex.SpenStatus

@Composable
fun OverviewPage(
    displays: DisplayStatus,
    displayControls: DisplayModule.State?,
    battery: BatteryStatus,
    protection: BatteryProtectionStatus,
    pen: SpenStatus?,
    shizuku: ShizukuStatus,
    onToggleDisplay: () -> Unit,
    onToggleSpen: () -> Unit,
    onToggleProtection: () -> Unit,
    onShizuku: () -> Unit,
    onOpenFeature: (Destination) -> Unit,
) {
    val context = LocalContext.current
    val unknown = stringResource(R.string.unknown_status)
    var confirmExternalDisable by remember { mutableStateOf(false) }
    var readOnlyNoticeBackend by remember { mutableStateOf<String?>(null) }
    Page(Destination.OVERVIEW) {
        PairedPanels(
            first = {
                Panel(stringResource(R.string.nav_display)) {
                    StatusLine(
                        stringResource(R.string.phone_display),
                        displays.phone?.refreshLabel ?: stringResource(R.string.unknown_status),
                        stringResource(R.string.tip_overview_phone),
                    )
                    if (displays.external.isEmpty()) {
                        StatusLine(
                            stringResource(R.string.external_display),
                            stringResource(R.string.unknown_status),
                            stringResource(R.string.tip_overview_external),
                        )
                    }
                    displays.external.forEach { external ->
                        val refresh = external.refreshLabel ?: unknown
                        StatusLine(
                            "${external.name} · #${external.id}",
                            "${external.resolution} · $refresh (Android)",
                            stringResource(R.string.tip_overview_external),
                        )
                        displayControls?.signal()?.takeIf { it.displayId() == external.id }?.let { signal ->
                            val rate = String.format(Locale.getDefault(), "%.2f Hz", signal.rate())
                            StatusLine(
                                stringResource(R.string.qualcomm_signal),
                                "${signal.width()} × ${signal.height()} · $rate",
                                stringResource(R.string.tip_overview_qualcomm),
                            )
                        }
                    }
                    displayControls?.takeIf { displays.external.isNotEmpty() || it.highRefreshOn() }?.let { controls ->
                        val stateText = when (controls.highRefreshSystemState()) {
                            "ON" -> when (controls.highRefreshOwnership()) {
                                "EXTERNAL" -> "${stringResource(R.string.high_refresh_state_on)} · ${stringResource(R.string.high_refresh_external_badge)}"
                                "MANAGED" -> "${stringResource(R.string.high_refresh_state_on)} · ${stringResource(R.string.high_refresh_managed_badge)}"
                                else -> stringResource(R.string.high_refresh_state_on)
                            }
                            "OFF" -> stringResource(R.string.high_refresh_state_off)
                            else -> if (controls.highRefreshCapability() == "SUPPORTED") {
                                stringResource(R.string.high_refresh_state_ready)
                            } else {
                                stringResource(R.string.high_refresh_state_unknown)
                            }
                        }
                        StatusLine(
                            stringResource(R.string.high_refresh_status_label),
                            stateText,
                            stringResource(R.string.tip_overview_high_refresh),
                        )
                        val baseSourceLabel = when (controls.pacingSource()) {
                            "EXTERNAL_MONITOR" -> stringResource(R.string.pacing_source_external)
                            "PHONE_PANEL" -> stringResource(R.string.pacing_source_phone)
                            else -> if (controls.pacingExternal()) {
                                stringResource(R.string.pacing_source_another_app)
                            } else {
                                stringResource(R.string.pacing_source_none)
                            }
                        }
                        val sourceLabel = if (controls.pacingExternal() && controls.pacingSource() != "NONE") {
                            baseSourceLabel + stringResource(R.string.pacing_source_another_app_suffix)
                        } else {
                            baseSourceLabel
                        }
                        StatusLine(
                            stringResource(R.string.pacing_source_label),
                            sourceLabel,
                            stringResource(R.string.tip_overview_pacing_source),
                        )
                    }
                    if (displayControls?.canToggle() == true) {
                        val backendLabel = when (displayControls.highRefreshBackend()) {
                            "SAMSUNG_BINDER" -> stringResource(R.string.high_refresh_backend_binder)
                            "LEGACY_PROVIDER" -> stringResource(R.string.high_refresh_backend_provider)
                            else -> stringResource(R.string.high_refresh_backend_unknown)
                        }
                        HoverTooltip(stringResource(R.string.tip_overview_toggle_hr)) {
                            OutlinedButton(onClick = {
                                if (displayControls.highRefreshOn() && displayControls.highRefreshExternal()) {
                                    if (displayControls.highRefreshCapability() == "READ_ONLY") {
                                        readOnlyNoticeBackend = backendLabel
                                    } else {
                                        confirmExternalDisable = true
                                    }
                                } else {
                                    onToggleDisplay()
                                }
                            }) {
                                Text(
                                    when {
                                        displayControls.highRefreshOn() && displayControls.highRefreshExternal() ->
                                            stringResource(R.string.high_refresh_off_external)
                                        displayControls.highRefreshOn() ->
                                            stringResource(R.string.high_refresh_off)
                                        else -> stringResource(R.string.high_refresh_on)
                                    }
                                )
                            }
                        }
                    }
                    if (confirmExternalDisable) {
                        val backendLabel = when (displayControls?.highRefreshBackend()) {
                            "SAMSUNG_BINDER" -> stringResource(R.string.high_refresh_backend_binder)
                            "LEGACY_PROVIDER" -> stringResource(R.string.high_refresh_backend_provider)
                            else -> stringResource(R.string.high_refresh_backend_unknown)
                        }
                        AlertDialog(
                            onDismissRequest = { confirmExternalDisable = false },
                            title = { Text(stringResource(R.string.high_refresh_external_confirm_title)) },
                            text = { Text(stringResource(R.string.high_refresh_external_confirm_body, backendLabel)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    confirmExternalDisable = false
                                    onToggleDisplay()
                                }) {
                                    Text(stringResource(R.string.high_refresh_external_confirm_action))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { confirmExternalDisable = false }) {
                                    Text(stringResource(R.string.high_refresh_cancel))
                                }
                            },
                        )
                    }
                    readOnlyNoticeBackend?.let { backendLabel ->
                        AlertDialog(
                            onDismissRequest = { readOnlyNoticeBackend = null },
                            title = { Text(stringResource(R.string.high_refresh_external_confirm_title)) },
                            text = { Text(stringResource(R.string.high_refresh_readonly_notice, backendLabel)) },
                            confirmButton = {
                                TextButton(onClick = { readOnlyNoticeBackend = null }) {
                                    Text(stringResource(R.string.high_refresh_ok))
                                }
                            },
                        )
                    }
                }
            },
            second = {
                Panel(stringResource(R.string.battery_charging)) {
                    StatusLine(stringResource(R.string.battery_level), battery.percentLabel ?: unknown, stringResource(R.string.tip_overview_battery))
                    StatusLine(stringResource(R.string.charging_status), stringResource(battery.state), stringResource(R.string.tip_overview_battery))
                    StatusLine(stringResource(R.string.nav_charging), protection.sessionLabel(), stringResource(R.string.tip_overview_protection))
                    protection.appliedLimit?.let { StatusLine(stringResource(R.string.verified_limit), "$it%", stringResource(R.string.tip_overview_protection)) }
                    HoverTooltip(stringResource(R.string.tip_overview_protection)) {
                        OutlinedButton(onToggleProtection, enabled = !protection.stopping) {
                            Text(if (protection.running || protection.restorePending) stringResource(R.string.restore_charging) else stringResource(R.string.enable_protection))
                        }
                    }
                }
            }
        )
        val shizukuPanel: @Composable () -> Unit = {
            HoverTooltip(stringResource(R.string.tip_overview_shizuku)) {
                Panel("Shizuku") {
                    Text(shizuku.getLabel(context))
                    val actionLabel = when (shizuku) {
                        ShizukuStatus.READY -> null
                        ShizukuStatus.PERMISSION_NEEDED -> R.string.grant_shizuku
                        else -> R.string.setup_shizuku
                    }
                    if (actionLabel != null) {
                        OutlinedButton(onShizuku) { Text(stringResource(actionLabel)) }
                    }
                }
            }
        }
        if (pen == null) shizukuPanel()
        else PairedPanels(
            first = {
                Panel("S Pen Air Mouse") {
                    StatusLine(stringResource(R.string.pointer_session), pen.sessionLabel(), stringResource(R.string.tip_overview_spen))
                    StatusLine(stringResource(R.string.nav_spen), pen.connectionLabel(), stringResource(R.string.tip_overview_spen))
                    HoverTooltip(stringResource(R.string.tip_overview_spen)) {
                        Button(onToggleSpen, enabled = pen.sdkAvailable || pen.sessionRunning) {
                            Text(if (pen.sessionRunning) stringResource(R.string.stop_air_mouse) else stringResource(R.string.start_air_mouse))
                        }
                    }
                }
            },
            second = shizukuPanel,
        )
        if (DexWeb.isSupported()) {
            var status by remember(context) { mutableStateOf(DexWeb.sessionStatus(context)) }
            DisposableEffect(context) {
                val observer = DexWeb.observeSession { status = DexWeb.sessionStatus(context) }
                status = DexWeb.sessionStatus(context)
                onDispose { observer.close() }
            }
            OverviewFeaturePanel(
                title = stringResource(R.string.nav_dex_web),
                status = status,
                actionLabel = stringResource(R.string.open_dex_web),
                tooltip = stringResource(R.string.tip_overview_dex_web),
                onOpen = { onOpenFeature(Destination.DEX_WEB) },
            )
        }
        PairedPanels(
            first = {
                val pinned by PhoneMirrorOverlayService.activeFlow.collectAsState()
                val status = when {
                    pinned -> stringResource(R.string.overview_phone_mirror_pinned)
                    shizuku != ShizukuStatus.READY -> shizuku.getLabel(context)
                    else -> stringResource(PhoneMirrorResources.string.pm_idle_title)
                }
                OverviewFeaturePanel(
                    title = stringResource(R.string.nav_phone_mirror),
                    status = status,
                    actionLabel = stringResource(R.string.open_phone_mirror),
                    tooltip = stringResource(R.string.tip_overview_phone_mirror),
                    onOpen = { onOpenFeature(Destination.PHONE_MIRROR) },
                )
            },
            second = {
                OverviewFeaturePanel(
                    title = stringResource(R.string.nav_multi_monitor),
                    status = multiMonitorOverviewStatus(shizuku, displays.external.map(ScreenStatus::id).toSet()),
                    actionLabel = stringResource(R.string.open_multi_monitor),
                    tooltip = stringResource(R.string.tip_overview_multi_monitor),
                    onOpen = { onOpenFeature(Destination.MULTI_MONITOR) },
                )
            },
        )
    }
}

@Composable
private fun OverviewFeaturePanel(
    title: String,
    status: String,
    actionLabel: String,
    tooltip: String,
    onOpen: () -> Unit,
) {
    Panel(title) {
        Text(status)
        HoverTooltip(tooltip) {
            OutlinedButton(onOpen) { Text(actionLabel) }
        }
    }
}

@Composable
internal fun SettingsPage(
    appearance: Appearance,
    shizuku: ShizukuStatus,
    notificationsEnabled: Boolean,
    display: DisplayModule.State?,
    activityLog: List<String>,
    chargingLog: List<LogEntry>,
    onAppearance: (Appearance) -> Unit,
    onLanguage: (AppLanguage) -> Unit,
    onShizuku: () -> Unit,
    onRevokeShizuku: () -> Unit,
    onNotificationSettings: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    updateState: UpdateState,
    onSoftwareUpdate: () -> Unit,
    onAnalyzeBug: suspend (Context) -> BugReport,
) {
    var showLog by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val installedNotes = remember(context) { ReleaseUpdates.installedNotes(context) }
    Page(Destination.SETTINGS) {
        HoverTooltip(stringResource(R.string.tip_settings_language)) {
            Panel(stringResource(R.string.app_language)) {
                val selected = AppLanguage.current(context)
                Choices(AppLanguage.entries, selected, { it.nativeName }) {
                    if (it != selected) onLanguage(it)
                }
            }
        }
        Panel(stringResource(R.string.software_update)) {
            StatusLine(stringResource(R.string.current_version), BuildConfig.VERSION_NAME, stringResource(R.string.tip_settings_update))
            if (updateState.message.isNotEmpty()) Text(updateState.message)
            val notes = updateState.notes.ifBlank { installedNotes }
            if (notes.isNotEmpty()) {
                val title = if (updateState.notes.isNotBlank()) stringResource(R.string.new_release_notes) else stringResource(R.string.installed_release_notes)
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(notes, style = MaterialTheme.typography.bodySmall)
            }
            HoverTooltip(stringResource(R.string.tip_settings_update)) {
                OutlinedButton(onSoftwareUpdate, enabled = !updateState.busy) {
                    Text(when {
                        updateState.readyToInstall -> stringResource(R.string.update_install)
                        updateState.availableVersion != null -> stringResource(R.string.update_download)
                        else -> stringResource(R.string.update_check)
                    })
                }
            }
        }
        HoverTooltip(stringResource(R.string.tip_settings_shizuku)) {
            Panel("Shizuku") {
                Text(shizuku.getLabel(context))
                if (shizuku == ShizukuStatus.READY) {
                    Text(stringResource(R.string.revoke_shizuku_hint),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onRevokeShizuku) { Text(stringResource(R.string.revoke_shizuku)) }
                } else {
                    OutlinedButton(onShizuku) { Text(stringResource(R.string.manage_shizuku)) }
                }
            }
        }
        HoverTooltip(stringResource(R.string.tip_settings_notifications)) {
            Panel(stringResource(R.string.notifications)) {
                Text(if (notificationsEnabled) stringResource(R.string.notifications_on) else stringResource(R.string.notifications_off))
                OutlinedButton(onNotificationSettings) { Text(stringResource(R.string.notifications_settings)) }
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
            }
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
                OutlinedButton(onExport) { Text(stringResource(R.string.backup_export)) }
                OutlinedButton(onImport) { Text(stringResource(R.string.backup_import)) }
            }
        }
        Panel(stringResource(R.string.bug_report_title)) {
            BugReportContent(onAnalyzeBug)
        }
        Panel(stringResource(R.string.activity_log)) {
            HoverTooltip(stringResource(R.string.tip_settings_log)) {
                TextButton({ showLog = !showLog }) { Text(if (showLog) stringResource(R.string.hide_log) else stringResource(R.string.show_log)) }
            }
            if (showLog) {
                val displayEvents = display?.events().orEmpty()
                if (displayEvents.isEmpty() && activityLog.isEmpty() && chargingLog.isEmpty()) {
                    Text(stringResource(R.string.empty_log))
                }
                if (displayEvents.isNotEmpty()) {
                    Text(stringResource(R.string.nav_display), style = MaterialTheme.typography.labelLarge)
                    displayEvents.asReversed().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (activityLog.isNotEmpty()) {
                    Text(stringResource(R.string.nav_spen), style = MaterialTheme.typography.labelLarge)
                    activityLog.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (chargingLog.isNotEmpty()) {
                    Text(stringResource(R.string.nav_charging), style = MaterialTheme.typography.labelLarge)
                    chargingLog.takeLast(30).asReversed().forEach {
                        Text(it.toString(), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun BatteryProtectionStatus.sessionLabel(): String = when {
    stopping -> stringResource(R.string.charging_restoring)
    running -> requestedLimit?.let { stringResource(R.string.charging_monitoring_limit, it) } ?: stringResource(R.string.charging_monitoring)
    restorePending -> stringResource(R.string.charging_restore_pending)
    else -> stringResource(R.string.charging_monitoring_off)
}

@Composable
private fun SpenStatus.sessionLabel() = when {
    !sdkAvailable -> stringResource(R.string.pen_missing_sdk)
    pointerReady -> stringResource(R.string.pen_ready)
    sessionRunning -> stringResource(R.string.pen_starting)
    else -> stringResource(R.string.pen_off)
}

@Composable
private fun SpenStatus.connectionLabel() =
    if (sdkAvailable) connectionMessage else stringResource(R.string.pen_unsupported)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HoverTooltip(tip: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(HoverTooltips.isEnabled(context)) }
    DisposableEffect(context) {
        val observer = HoverTooltips.observe(context) { enabled = it }
        enabled = HoverTooltips.isEnabled(context)
        onDispose { observer.close() }
    }
    var hovering by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, hovering, tip) {
        visible = false
        if (enabled && hovering && tip.isNotEmpty()) {
            delay(HoverTooltips.HOVER_DELAY_MS)
            visible = true
        }
    }
    val positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider()
    Box(
        modifier = modifier.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    when (event.type) {
                        PointerEventType.Enter -> hovering = true
                        PointerEventType.Exit, PointerEventType.Press -> {
                            hovering = false
                            visible = false
                        }
                    }
                }
            }
        },
        propagateMinConstraints = true,
    ) {
        content()
        if (visible && enabled) {
            Popup(
                popupPositionProvider = positionProvider,
                properties = PopupProperties(
                    focusable = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shadowElevation = 4.dp,
                    modifier = Modifier.widthIn(max = 260.dp),
                ) {
                    Text(
                        text = tip,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String, tooltip: String? = null) {
    val line: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
            Text(value, style = MaterialTheme.typography.bodyLarge)
        }
    }
    if (tooltip != null) HoverTooltip(tooltip) { line() } else line()
}

@Composable
private fun Page(destination: Destination, content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter
    ) {
        val padding = if (maxWidth >= 680.dp) 32.dp else 18.dp
        Column(
            Modifier.widthIn(max = 1050.dp).fillMaxWidth().padding(horizontal = padding, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            PageHeading(destination)
            content()
        }
    }
}

@Composable
internal fun PageHeading(destination: Destination) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(destination.icon), contentDescription = null,
                modifier = Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onPrimary)
        }
        Text(stringResource(destination.labelRes), color = MaterialTheme.colorScheme.onBackground,
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp),
            fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun PairedPanels(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 610.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.weight(1f)) { first() }
                Column(Modifier.weight(1f)) { second() }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                first()
                second()
            }
        }
    }
}

@Composable
private fun <T> Choices(values: List<T>, selected: T, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    Column(Modifier.selectableGroup()) {
        values.forEach { choice ->
            Row(
                Modifier.fillMaxWidth()
                    .selectable(selected = choice == selected, role = Role.RadioButton, onClick = { onSelect(choice) })
                    .padding(vertical = 13.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = choice == selected, onClick = null)
                Text(label(choice))
            }
        }
    }
}
