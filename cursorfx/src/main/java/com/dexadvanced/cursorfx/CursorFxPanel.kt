package com.dexadvanced.cursorfx

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private enum class CursorFxTab {
    THEME,
    ROLES,
    RENDERING,
    EFFECTS,
    DIAGNOSTICS,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CursorFxPanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dexDisplayId: Int,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    heading: @Composable () -> Unit,
) {
    val context = host.activity
    val scope = rememberCoroutineScope()
    LaunchedEffect(context) {
        CursorFxController.ensureInitialized(context)
        if (shizuku == ShizukuStatus.READY && CursorFxController.uiState.value.multiControlAvailable == null) {
            CursorFxController.probeCapabilities(context, dexDisplayId)
        }
    }

    val state by CursorFxController.uiState.collectAsStateWithLifecycle()
    val profile = state.activeProfile
    val appearance = profile.appearance
    val effect = profile.effect
    val settings = state.settings
    val shizukuReady = shizuku == ShizukuStatus.READY
    val overlayAllowed = Settings.canDrawOverlays(context)
    val isVi = Locale.getDefault().language.equals("vi", ignoreCase = true)

    var activeTab by remember { mutableStateOf(CursorFxTab.THEME) }
    var pendingSingleImportRole by remember { mutableStateOf(CursorRole.NORMAL) }
    var pendingExportProfileId by remember { mutableStateOf<String?>(null) }
    var showCreateProfileDialog by remember { mutableStateOf(false) }
    var renameTargetProfile by remember { mutableStateOf<CursorProfile?>(null) }
    var editHotspotSlot by remember { mutableStateOf<SchemeSlotEntry?>(null) }
    var multiRoleSourceSlot by remember { mutableStateOf<SchemeSlotEntry?>(null) }
    var oemOverrideTarget by remember { mutableStateOf<CursorRoleRegistry.OemTypeDescriptor?>(null) }

    val singleCursorLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val role = pendingSingleImportRole
        scope.launch {
            val res = CursorFxController.importSingleCursor(context, uri, role, dexDisplayId)
            host.showMessage(if (res.startsWith("OK:")) context.getString(R.string.cfx_msg_imported, res.removePrefix("OK:")) else res.removePrefix("ERROR:"))
        }
    }

    val packImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.stagePackImport(context, uris)
            if (res.startsWith("ERROR:")) host.showMessage(res.removePrefix("ERROR:"))
        }
    }

    val folderImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.stageFolderImport(context, treeUri)
            if (res.startsWith("ERROR:")) host.showMessage(res.removePrefix("ERROR:"))
        }
    }

    val exportProfileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val targetId = pendingExportProfileId
        pendingExportProfileId = null
        if (uri == null || targetId == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.exportProfileZip(context, targetId, uri)
            host.showMessage(if (res.startsWith("OK:")) context.getString(R.string.cfx_msg_exported, res.removePrefix("OK:")) else res.removePrefix("ERROR:"))
        }
    }

    val statusText = when {
        state.busy -> stringResource(R.string.cfx_status_working)
        state.phase == CursorFxPhase.FULL_OVERLAY_ACTIVE -> stringResource(R.string.cfx_status_full_overlay_active)
        state.phase == CursorFxPhase.ACTIVE && state.isTimedPreview -> stringResource(R.string.cfx_status_active, state.remainingSeconds)
        state.phase == CursorFxPhase.ACTIVE -> stringResource(R.string.cfx_status_active_persistent)
        state.phase == CursorFxPhase.RESTORED -> stringResource(R.string.cfx_status_restored)
        state.phase == CursorFxPhase.BLOCKED -> stringResource(R.string.cfx_status_blocked)
        state.phase == CursorFxPhase.ERROR -> stringResource(R.string.cfx_status_error)
        else -> stringResource(R.string.cfx_status_idle)
    }

    val dexText = if (dexDisplayId > 0) stringResource(R.string.cfx_dex_connected, dexDisplayId)
    else stringResource(R.string.cfx_dex_disconnected)

    val modeLabel = if (settings.renderingMode == RenderingMode.FULL_OVERLAY_EXPERIMENTAL) {
        stringResource(R.string.cfx_mode_full_overlay_short)
    } else {
        stringResource(R.string.cfx_mode_native_short)
    }

    @Composable
    fun ActionSummaryPane(modifier: Modifier = Modifier) {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    InteractiveCursorPreviewCard(
                        context = context,
                        appearance = appearance,
                        onHotspotChanged = { nx, ny ->
                            CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                                val nextApp = p.appearance.copy(hotspotNormX = nx, hotspotNormY = ny)
                                val normal = p.schemeSlots[CursorRole.NORMAL]
                                val nextSlots = if (normal != null && normal.assetFile == nextApp.assetFile) {
                                    p.schemeSlots + (CursorRole.NORMAL to normal.copy(hotspotNormX = nx, hotspotNormY = ny))
                                } else {
                                    p.schemeSlots
                                }
                                p.copy(appearance = nextApp, schemeSlots = nextSlots)
                            }
                        },
                    )
                    HorizontalDivider()
                    StatusRow(stringResource(R.string.cfx_label_profile), profile.name)
                    StatusRow(stringResource(R.string.cfx_label_render_mode), modeLabel)
                    StatusRow(stringResource(R.string.cfx_label_cursor_state), statusText)
                    StatusRow(stringResource(R.string.cfx_label_dex), dexText)

                    if (!shizukuReady) {
                        Text(
                            text = stringResource(R.string.cfx_shizuku_required),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(onClick = { host.manageShizuku() }) { Text(stringResource(R.string.cfx_btn_manage_shizuku)) }
                    }

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        tooltip(stringResource(R.string.tip_cfx_apply)) {
                            Button(
                                onClick = { scope.launch { CursorFxController.applyProfile(context, dexDisplayId, timed15s = false) } },
                                enabled = shizukuReady && !state.busy,
                            ) { Text(stringResource(R.string.cfx_btn_apply)) }
                        }
                        tooltip(stringResource(R.string.tip_cfx_test)) {
                            OutlinedButton(
                                onClick = { scope.launch { CursorFxController.applyProfile(context, dexDisplayId, timed15s = true) } },
                                enabled = shizukuReady && !state.busy,
                            ) { Text(stringResource(R.string.cfx_btn_test_15s)) }
                        }
                        tooltip(stringResource(R.string.tip_cfx_restore)) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        CursorFxController.restoreSamsungCursor(context, reason = "manual_button", forceRestore = true)
                                    }
                                },
                                enabled = shizukuReady && !state.busy,
                            ) { Text(stringResource(R.string.cfx_btn_restore)) }
                        }
                    }

                    if ((state.phase == CursorFxPhase.ACTIVE || state.phase == CursorFxPhase.FULL_OVERLAY_ACTIVE) && state.isTimedPreview && state.remainingSeconds > 0) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.cfx_auto_restore_countdown, state.remainingSeconds),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            LinearProgressIndicator(progress = { state.remainingFraction }, modifier = Modifier.fillMaxWidth())
                        }
                    } else if (state.busy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (state.lastDetail.isNotBlank()) {
                        Text(
                            text = if (state.lastCode.isNotBlank()) "[${state.lastCode}] ${state.lastDetail}" else state.lastDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.phase == CursorFxPhase.ERROR || state.phase == CursorFxPhase.BLOCKED) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }

    @Composable
    fun TabSelectorBar() {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = activeTab == CursorFxTab.THEME, onClick = { activeTab = CursorFxTab.THEME }, label = { Text(stringResource(R.string.cfx_tab_theme)) })
            FilterChip(selected = activeTab == CursorFxTab.ROLES, onClick = { activeTab = CursorFxTab.ROLES }, label = { Text(stringResource(R.string.cfx_tab_roles)) })
            FilterChip(selected = activeTab == CursorFxTab.RENDERING, onClick = { activeTab = CursorFxTab.RENDERING }, label = { Text(stringResource(R.string.cfx_tab_rendering)) })
            FilterChip(selected = activeTab == CursorFxTab.EFFECTS, onClick = { activeTab = CursorFxTab.EFFECTS }, label = { Text(stringResource(R.string.cfx_tab_effects)) })
            FilterChip(selected = activeTab == CursorFxTab.DIAGNOSTICS, onClick = { activeTab = CursorFxTab.DIAGNOSTICS }, label = { Text(stringResource(R.string.cfx_tab_diagnostics)) })
        }
    }

    @Composable
    fun ActiveTabBody() {
        when (activeTab) {
            CursorFxTab.THEME -> ThemeTabContent(
                context = context,
                store = state.store,
                appearance = appearance,
                shizukuReady = shizukuReady,
                busy = state.busy,
                onSelectProfile = { id -> CursorFxController.selectProfile(context, id, dexDisplayId) },
                onApplyProfile = { id -> scope.launch { CursorFxController.applyProfile(context, dexDisplayId, timed15s = false, profileId = id) } },
                onSetDefault = { id -> CursorFxController.setDefaultProfile(context, id, dexDisplayId) },
                onCreateProfile = { showCreateProfileDialog = true },
                onRenameProfile = { p -> renameTargetProfile = p },
                onDuplicateProfile = { id -> CursorFxController.duplicateProfile(context, id) },
                onDeleteProfile = { id -> CursorFxController.deleteProfile(context, id, dexDisplayId) },
                onExportProfile = { p ->
                    pendingExportProfileId = p.id
                    val safeName = p.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "cursor_theme" }
                    exportProfileLauncher.launch("$safeName.zip")
                },
                onImportSingle = {
                    pendingSingleImportRole = CursorRole.NORMAL
                    singleCursorLauncher.launch(arrayOf("*/*"))
                },
                onImportZip = { packImportLauncher.launch(arrayOf("*/*")) },
                onImportFolder = { folderImportLauncher.launch(null) },
                onUpdateAppearance = { transform ->
                    CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                        p.copy(appearance = transform(p.appearance).clamped())
                    }
                },
            )
            CursorFxTab.ROLES -> RolesTabContent(
                context = context,
                profile = profile,
                isVi = isVi,
                onPickSlotFile = { role ->
                    pendingSingleImportRole = role
                    singleCursorLauncher.launch(arrayOf("*/*"))
                },
                onEditSlotHotspot = { slot -> editHotspotSlot = slot },
                onMultiRoleApply = { slot -> multiRoleSourceSlot = slot },
                onRestoreRoleDefault = { role ->
                    CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                        val nextApp = if (role == CursorRole.NORMAL) p.appearance.copy(sourceKind = CursorSourceKind.BUILTIN, assetFile = null) else p.appearance
                        p.copy(appearance = nextApp, schemeSlots = p.schemeSlots - role)
                    }
                },
                onPickOemOverride = { oem -> oemOverrideTarget = oem },
            )
            CursorFxTab.RENDERING -> RenderingModeTabContent(
                settings = settings,
                appearance = appearance,
                overlayAllowed = overlayAllowed,
                multiControlAvailable = state.multiControlAvailable,
                capabilitySummary = state.capabilitySummary,
                backendSelection = state.backendSelection,
                isVi = isVi,
                onUpdateSettings = { transform -> CursorFxController.updateSettings(context, dexDisplayId, transform) },
                onOpenOverlaySettings = {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                    }
                },
                onProbeCapabilities = { scope.launch { CursorFxController.probeCapabilities(context, dexDisplayId) } },
            )
            CursorFxTab.EFFECTS -> EffectsTabContent(
                effect = effect,
                overlayAllowed = overlayAllowed,
                overlayRunning = state.overlayRunning,
                onUpdate = { transform ->
                    CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                        p.copy(effect = transform(p.effect).clamped())
                    }
                },
                onOpenOverlaySettings = {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                    }
                },
            )
            CursorFxTab.DIAGNOSTICS -> CursorFxDiagnosticsSection(
                context = context,
                host = host,
                shizuku = shizuku,
                dexDisplayId = dexDisplayId,
                state = state,
                isVi = isVi,
                onToggleCalibrationDebug = { enabled ->
                    CursorFxController.updateSettings(context, dexDisplayId) { it.copy(calibrationDebugEnabled = enabled) }
                },
                onSelectCoordinateSpace = { space ->
                    CursorFxController.updateSettings(context, dexDisplayId) { it.copy(coordinateSpace = space) }
                },
                onProbeCapabilities = { scope.launch { CursorFxController.probeCapabilities(context, dexDisplayId) } },
                onProbeStatus = { scope.launch { CursorFxController.probeCurrentState(context, dexDisplayId) } },
                onProbeExtended = { scope.launch { CursorFxController.probeExtendedApis(context, dexDisplayId) } },
                onTimedHideTest = { scope.launch { CursorFxController.runTimedNativeHideTest(context, durationSec = 5) } },
                onEmergencyRestore = {
                    scope.launch {
                        CursorFxController.restoreSamsungCursor(context, reason = "emergency_button", forceRestore = true)
                    }
                },
            )
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val wideLayout = maxWidth >= 760.dp
        if (wideLayout) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                heading()
                Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(
                        modifier = Modifier
                            .width(320.dp)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ActionSummaryPane()
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TabSelectorBar()
                        ActiveTabBody()
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                heading()
                TabSelectorBar()
                if (activeTab == CursorFxTab.THEME || activeTab == CursorFxTab.RENDERING) {
                    ActionSummaryPane()
                }
                ActiveTabBody()
            }
        }
    }

    // Dialogs
    state.pendingImport?.let { pending ->
        PackImportReviewDialog(
            pending = pending,
            onDismiss = { CursorFxController.cancelPendingImport() },
            onConfirm = { name, overrides ->
                scope.launch {
                    val res = CursorFxController.commitPendingImport(context, name, overrides, dexDisplayId)
                    host.showMessage(if (res.startsWith("OK:")) context.getString(R.string.cfx_msg_imported, res.removePrefix("OK:")) else res.removePrefix("ERROR:"))
                }
            },
        )
    }

    if (showCreateProfileDialog) {
        ProfileNameDialog(
            title = stringResource(R.string.cfx_dialog_create_profile),
            initialValue = "",
            confirmLabel = stringResource(R.string.cfx_btn_create),
            onDismiss = { showCreateProfileDialog = false },
            onConfirm = { name -> showCreateProfileDialog = false; CursorFxController.createProfile(context, name, dexDisplayId) },
        )
    }

    renameTargetProfile?.let { target ->
        ProfileNameDialog(
            title = stringResource(R.string.cfx_dialog_rename_profile),
            initialValue = target.name,
            confirmLabel = stringResource(R.string.cfx_btn_save),
            onDismiss = { renameTargetProfile = null },
            onConfirm = { name -> renameTargetProfile = null; CursorFxController.renameProfile(context, target.id, name) },
        )
    }

    editHotspotSlot?.let { slot ->
        SlotHotspotEditDialog(
            context = context,
            slot = slot,
            onDismiss = { editHotspotSlot = null },
            onSave = { hx, hy, scale, animate ->
                editHotspotSlot = null
                CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                    val updated = slot.copy(hotspotNormX = hx, hotspotNormY = hy, sizeScale = scale, animateInOverlay = animate)
                    val nextSlots = p.schemeSlots + (slot.role to updated)
                    val nextApp = if (slot.role == CursorRole.NORMAL && p.appearance.assetFile == slot.assetFile) {
                        p.appearance.copy(hotspotNormX = hx, hotspotNormY = hy)
                    } else {
                        p.appearance
                    }
                    p.copy(appearance = nextApp, schemeSlots = nextSlots)
                }
            },
        )
    }

    multiRoleSourceSlot?.let { slot ->
        ApplyToMultipleRolesDialog(
            sourceSlot = slot,
            onDismiss = { multiRoleSourceSlot = null },
            onApply = { targets ->
                multiRoleSourceSlot = null
                CursorFxController.applySlotToMultipleRoles(context, slot, targets, dexDisplayId)
            },
        )
    }

    oemOverrideTarget?.let { oem ->
        OemRoleOverrideDialog(
            oem = oem,
            currentOverride = profile.oemRoleOverrides[oem.typeId],
            onDismiss = { oemOverrideTarget = null },
            onSave = { chosen ->
                oemOverrideTarget = null
                CursorFxController.setOemRoleOverride(context, oem.typeId, chosen, dexDisplayId)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThemeTabContent(
    context: android.content.Context,
    store: CursorFxProfileStore.StoreSnapshot,
    appearance: CursorAppearanceConfig,
    shizukuReady: Boolean,
    busy: Boolean,
    onSelectProfile: (String) -> Unit,
    onApplyProfile: (String) -> Unit,
    onSetDefault: (String) -> Unit,
    onCreateProfile: () -> Unit,
    onRenameProfile: (CursorProfile) -> Unit,
    onDuplicateProfile: (String) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onExportProfile: (CursorProfile) -> Unit,
    onImportSingle: () -> Unit,
    onImportZip: () -> Unit,
    onImportFolder: () -> Unit,
    onUpdateAppearance: ((CursorAppearanceConfig) -> CursorAppearanceConfig) -> Unit,
) {
    val active = store.activeProfile()

    // 1. Theme Library & Import/Export Card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_profiles), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCreateProfile) { Text(stringResource(R.string.cfx_btn_new_profile)) }
                OutlinedButton(onClick = onImportZip) { Text(stringResource(R.string.cfx_btn_import_windows_pack)) }
                OutlinedButton(onClick = onImportFolder) { Text(stringResource(R.string.cfx_btn_import_folder)) }
                OutlinedButton(onClick = onImportSingle) { Text(stringResource(R.string.cfx_btn_import_file)) }
            }

            for (prof in store.profiles) {
                val isSelected = prof.id == active.id
                val isDefault = prof.id == store.settings.defaultProfileId
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    tonalElevation = if (isSelected) 4.dp else 1.dp,
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(prof.name + if (isDefault) " ★" else "", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = stringResource(R.string.cfx_profile_slots_count, prof.schemeSlots.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!isSelected) OutlinedButton(onClick = { onSelectProfile(prof.id) }) { Text(stringResource(R.string.cfx_btn_edit)) }
                            Button(onClick = { onApplyProfile(prof.id) }, enabled = shizukuReady && !busy) { Text(stringResource(R.string.cfx_btn_apply)) }
                            if (!isDefault) TextButton(onClick = { onSetDefault(prof.id) }) { Text(stringResource(R.string.cfx_btn_set_default)) }
                            TextButton(onClick = { onRenameProfile(prof) }) { Text(stringResource(R.string.cfx_btn_rename)) }
                            TextButton(onClick = { onDuplicateProfile(prof.id) }) { Text(stringResource(R.string.cfx_btn_duplicate)) }
                            TextButton(onClick = { onExportProfile(prof) }) { Text(stringResource(R.string.cfx_btn_export_zip)) }
                            if (store.profiles.size > 1) {
                                TextButton(onClick = { onDeleteProfile(prof.id) }) {
                                    Text(stringResource(R.string.cfx_btn_delete), color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Built-in Cursor Styles
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_source), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (style in BuiltInCursorStyle.entries) {
                    val selected = appearance.sourceKind == CursorSourceKind.BUILTIN && appearance.builtInStyle == style
                    FilterChip(
                        selected = selected,
                        onClick = {
                            onUpdateAppearance {
                                it.copy(
                                    sourceKind = CursorSourceKind.BUILTIN,
                                    builtInStyle = style,
                                    fillColorArgb = style.defaultFillArgb,
                                    hotspotNormX = style.defaultHotspotNormX,
                                    hotspotNormY = style.defaultHotspotNormY,
                                    borderEnabled = true,
                                    rotationDegrees = 0f,
                                )
                            }
                        },
                        label = { Text(builtInStyleLabel(style)) },
                    )
                }
            }
        }
    }

    // 3. ANI Playback Controls (when active cursor is .ani)
    if (appearance.sourceKind == CursorSourceKind.IMPORTED_ANI) {
        val aniInfo = remember(appearance.assetFile) { CursorFxProfileStore.decodeAssetAni(context, appearance.assetFile, 64) }
        DisposableEffect(aniInfo) { onDispose { aniInfo?.recycle() } }
        val frameCount = aniInfo?.frames?.size ?: 1
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.cfx_section_ani), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.cfx_ani_notice), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = appearance.aniPlaybackMode == AniPlaybackMode.ANIMATED_SYSTEM,
                        onClick = { onUpdateAppearance { it.copy(aniPlaybackMode = AniPlaybackMode.ANIMATED_SYSTEM) } },
                        label = { Text(stringResource(R.string.cfx_ani_mode_animated)) },
                    )
                    FilterChip(
                        selected = appearance.aniPlaybackMode == AniPlaybackMode.STATIC_FRAME,
                        onClick = { onUpdateAppearance { it.copy(aniPlaybackMode = AniPlaybackMode.STATIC_FRAME) } },
                        label = { Text(stringResource(R.string.cfx_ani_mode_static)) },
                    )
                }
                if (appearance.aniPlaybackMode == AniPlaybackMode.ANIMATED_SYSTEM) {
                    LabeledSlider(stringResource(R.string.cfx_ani_max_fps, appearance.aniMaxFps), appearance.aniMaxFps.toFloat(), 4f..20f) { v ->
                        onUpdateAppearance { it.copy(aniMaxFps = v.roundToInt()) }
                    }
                } else if (frameCount > 1) {
                    LabeledSlider(
                        stringResource(R.string.cfx_ani_static_frame, appearance.aniStaticFrameIndex + 1, frameCount),
                        appearance.aniStaticFrameIndex.coerceIn(0, frameCount - 1).toFloat(),
                        0f..(frameCount - 1).toFloat(),
                    ) { v -> onUpdateAppearance { it.copy(aniStaticFrameIndex = v.roundToInt()) } }
                }
            }
        }
    }

    // 4. Geometry & Style Customization (DEV.2 preserved)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_section_geometry), style = MaterialTheme.typography.titleMedium)
            LabeledSlider(stringResource(R.string.cfx_label_size_px, appearance.sizePx), appearance.sizePx.toFloat(), 24f..128f) { v ->
                onUpdateAppearance { it.copy(sizePx = v.roundToInt()) }
            }
            SwitchRow(stringResource(R.string.cfx_label_keep_aspect), appearance.keepAspectRatio) { keep ->
                onUpdateAppearance { it.copy(keepAspectRatio = keep) }
            }
            if (!appearance.keepAspectRatio) {
                LabeledSlider(stringResource(R.string.cfx_label_width_scale, (appearance.widthScale * 100f).roundToInt()), appearance.widthScale, 0.5f..1.5f) { v ->
                    onUpdateAppearance { it.copy(widthScale = v) }
                }
                LabeledSlider(stringResource(R.string.cfx_label_height_scale, (appearance.heightScale * 100f).roundToInt()), appearance.heightScale, 0.5f..1.5f) { v ->
                    onUpdateAppearance { it.copy(heightScale = v) }
                }
            }
            LabeledSlider(stringResource(R.string.cfx_label_rotation, appearance.rotationDegrees.roundToInt()), appearance.rotationDegrees, -180f..180f) { v ->
                onUpdateAppearance { it.copy(rotationDegrees = v) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (deg in listOf(0f, 45f, 90f, -45f)) {
                    FilterChip(
                        selected = appearance.rotationDegrees.roundToInt() == deg.roundToInt(),
                        onClick = { onUpdateAppearance { it.copy(rotationDegrees = deg) } },
                        label = { Text("${deg.roundToInt()}°") },
                    )
                }
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_style), style = MaterialTheme.typography.titleMedium)
            if (appearance.sourceKind != CursorSourceKind.BUILTIN) {
                SwitchRow(stringResource(R.string.cfx_label_tint_imported), appearance.tintImported) { tint ->
                    onUpdateAppearance { it.copy(tintImported = tint) }
                }
            }
            if (appearance.sourceKind == CursorSourceKind.BUILTIN || appearance.tintImported) {
                Text(stringResource(R.string.cfx_label_fill_color), style = MaterialTheme.typography.labelMedium)
                ColorSwatchRow(selectedArgb = appearance.fillColorArgb, onSelect = { c -> onUpdateAppearance { it.copy(fillColorArgb = c) } })
            }
            LabeledSlider(stringResource(R.string.cfx_label_opacity, (appearance.opacity * 100f).roundToInt()), appearance.opacity, 0.2f..1.0f) { v ->
                onUpdateAppearance { it.copy(opacity = v) }
            }
            SwitchRow(stringResource(R.string.cfx_label_border), appearance.borderEnabled) { en ->
                onUpdateAppearance { it.copy(borderEnabled = en) }
            }
            if (appearance.borderEnabled) {
                ColorSwatchRow(selectedArgb = appearance.borderColorArgb, onSelect = { c -> onUpdateAppearance { it.copy(borderColorArgb = c) } })
                LabeledSlider(stringResource(R.string.cfx_label_border_width, appearance.borderWidthPx), appearance.borderWidthPx, 0.5f..8f) { v ->
                    onUpdateAppearance { it.copy(borderWidthPx = v) }
                }
            }
            SwitchRow(stringResource(R.string.cfx_label_shadow), appearance.shadowEnabled) { en ->
                onUpdateAppearance { it.copy(shadowEnabled = en) }
            }
            if (appearance.shadowEnabled) {
                LabeledSlider(stringResource(R.string.cfx_label_shadow_radius, appearance.shadowRadiusPx), appearance.shadowRadiusPx, 1f..12f) { v ->
                    onUpdateAppearance { it.copy(shadowRadiusPx = v) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RolesTabContent(
    context: android.content.Context,
    profile: CursorProfile,
    isVi: Boolean,
    onPickSlotFile: (CursorRole) -> Unit,
    onEditSlotHotspot: (SchemeSlotEntry) -> Unit,
    onMultiRoleApply: (SchemeSlotEntry) -> Unit,
    onRestoreRoleDefault: (CursorRole) -> Unit,
    onPickOemOverride: (CursorRoleRegistry.OemTypeDescriptor) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_scheme_slots, profile.name), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.cfx_scheme_support_notice), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            for (role in CursorRole.entries) {
                val slot = profile.schemeSlots[role]
                val mappedIds = CursorRoleRegistry.pointerTypeIdsForRole(role, profile.oemRoleOverrides)
                RolePreviewRow(
                    context = context,
                    role = role,
                    slot = slot,
                    baseAppearance = profile.appearance,
                    mappedIds = mappedIds,
                    isVi = isVi,
                    onPick = { onPickSlotFile(role) },
                    onEditHotspot = { slot?.let(onEditSlotHotspot) },
                    onMultiApply = { slot?.let(onMultiRoleApply) },
                    onRestoreDefault = { onRestoreRoleDefault(role) },
                )
            }
        }
    }

    // Samsung OEM Pointer Type Manual Mapping (unverified resize/variant IDs)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_oem_section_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.cfx_oem_section_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val configurableOems = remember {
                CursorRoleRegistry.SAMSUNG_OEM_CATALOG.filter { !it.hideCursor && !it.directionVerified }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (oem in configurableOems) {
                    val override = profile.oemRoleOverrides[oem.typeId]
                    val suffix = override?.let { " → ${if (isVi) it.viLabel else it.enLabel}" }.orEmpty()
                    FilterChip(
                        selected = override != null,
                        onClick = { onPickOemOverride(oem) },
                        label = { Text("${oem.typeId}$suffix") },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RolePreviewRow(
    context: android.content.Context,
    role: CursorRole,
    slot: SchemeSlotEntry?,
    baseAppearance: CursorAppearanceConfig,
    mappedIds: List<Int>,
    isVi: Boolean,
    onPick: () -> Unit,
    onEditHotspot: () -> Unit,
    onMultiApply: () -> Unit,
    onRestoreDefault: () -> Unit,
) {
    val thumb = remember(slot?.assetFile, baseAppearance.builtInStyle, baseAppearance.fillColorArgb, baseAppearance.borderColorArgb) {
        if (slot != null) {
            CursorFxProfileStore.decodeAssetStaticBitmap(context, slot.assetFile, 48)
        } else {
            CursorBitmapFactory.renderBuiltInRoleCursor(role, baseAppearance.copy(sizePx = 48)).bitmap
        }
    }
    val thumbImage = remember(thumb) { thumb?.asImageBitmap() }
    DisposableEffect(thumb) {
        onDispose { thumb?.let { if (!it.isRecycled) it.recycle() } }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF161C26)),
                contentAlignment = Alignment.Center,
            ) {
                if (thumbImage != null) {
                    Image(bitmap = thumbImage, contentDescription = role.enLabel, filterQuality = FilterQuality.None, modifier = Modifier.size(36.dp))
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(if (isVi) role.viLabel else role.enLabel, style = MaterialTheme.typography.bodyMedium)
                val idText = if (mappedIds.isEmpty()) "Windows scheme" else "IDs: ${mappedIds.joinToString(", ")}"
                Text(
                    text = "$idText · " + when {
                        role.applySupported -> stringResource(R.string.cfx_slot_verified_apply)
                        role.overlayContextSupported -> stringResource(R.string.cfx_slot_overlay_context)
                        else -> stringResource(R.string.cfx_slot_preview_only)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (role.applySupported || role.overlayContextSupported) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (slot != null) {
                    val fSuffix = if (slot.frameCount > 1) " · ${slot.frameCount}f" else ""
                    Text(
                        text = "${slot.displayName.ifBlank { slot.assetFile }} (${slot.format.uppercase(Locale.ROOT)}$fSuffix)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onPick) { Text(stringResource(if (slot == null) R.string.cfx_btn_choose else R.string.cfx_btn_replace)) }
            if (slot != null) {
                TextButton(onClick = onEditHotspot) { Text(stringResource(R.string.cfx_btn_hotspot)) }
                TextButton(onClick = onMultiApply) { Text(stringResource(R.string.cfx_btn_apply_multi)) }
                TextButton(onClick = onRestoreDefault) { Text(stringResource(R.string.cfx_btn_restore_role)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderingModeTabContent(
    settings: CursorFxSettings,
    appearance: CursorAppearanceConfig,
    overlayAllowed: Boolean,
    multiControlAvailable: Boolean?,
    capabilitySummary: String,
    backendSelection: CursorCompatibilityEngine.BackendSelection?,
    isVi: Boolean,
    onUpdateSettings: ((CursorFxSettings) -> CursorFxSettings) -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onProbeCapabilities: () -> Unit,
) {
    // 1. Rendering Mode & Taskbar Coverage Mode
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_rendering_mode), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = settings.renderingMode == RenderingMode.NATIVE,
                    onClick = { onUpdateSettings { it.copy(renderingMode = RenderingMode.NATIVE) } },
                    label = { Text(stringResource(R.string.cfx_mode_native)) },
                )
                FilterChip(
                    selected = settings.renderingMode == RenderingMode.FULL_OVERLAY_EXPERIMENTAL && settings.autoSystemRegionFallback,
                    onClick = {
                        onUpdateSettings {
                            it.copy(
                                renderingMode = RenderingMode.FULL_OVERLAY_EXPERIMENTAL,
                                autoSystemRegionFallback = true,
                            )
                        }
                    },
                    label = { Text(stringResource(R.string.cfx_mode_auto_region_fallback)) },
                )
                FilterChip(
                    selected = settings.renderingMode == RenderingMode.FULL_OVERLAY_EXPERIMENTAL && !settings.autoSystemRegionFallback,
                    onClick = {
                        onUpdateSettings {
                            it.copy(
                                renderingMode = RenderingMode.FULL_OVERLAY_EXPERIMENTAL,
                                autoSystemRegionFallback = false,
                            )
                        }
                    },
                    label = { Text(stringResource(R.string.cfx_mode_full_overlay)) },
                )
            }
            Text(
                text = when {
                    settings.renderingMode == RenderingMode.NATIVE -> stringResource(R.string.cfx_mode_native_desc)
                    settings.autoSystemRegionFallback -> stringResource(R.string.cfx_mode_auto_region_fallback_desc)
                    else -> stringResource(R.string.cfx_mode_full_overlay_desc)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (settings.renderingMode == RenderingMode.NATIVE && appearance.sourceKind == CursorSourceKind.IMPORTED_ANI) {
                Text(
                    text = stringResource(R.string.cfx_ani_native_limit_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (settings.renderingMode == RenderingMode.FULL_OVERLAY_EXPERIMENTAL && !overlayAllowed) {
                Text(stringResource(R.string.cfx_overlay_perm_needed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onOpenOverlaySettings) { Text(stringResource(R.string.cfx_btn_grant_overlay)) }
            }
        }
    }

    // 2. Low Latency Pipeline & Coordinate Tuning
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_perf_pipeline), style = MaterialTheme.typography.titleMedium)

            Text(stringResource(R.string.cfx_label_render_backend), style = MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = settings.renderBackend == RenderBackend.HARDWARE_VIEW,
                    onClick = { onUpdateSettings { it.copy(renderBackend = RenderBackend.HARDWARE_VIEW) } },
                    label = { Text(stringResource(R.string.cfx_backend_hw_view)) },
                )
                FilterChip(
                    selected = settings.renderBackend == RenderBackend.HARDWARE_SURFACE_VIEW,
                    onClick = { onUpdateSettings { it.copy(renderBackend = RenderBackend.HARDWARE_SURFACE_VIEW) } },
                    label = { Text(stringResource(R.string.cfx_backend_hw_surface)) },
                )
            }

            Text(stringResource(R.string.cfx_label_sampling_hz), style = MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (hz in listOf(0, 60, 90, 120)) {
                    FilterChip(
                        selected = settings.samplingTargetHz == hz,
                        onClick = { onUpdateSettings { it.copy(samplingTargetHz = hz) } },
                        label = { Text(if (hz == 0) "Auto" else "$hz Hz") },
                    )
                }
            }

            Text(stringResource(R.string.cfx_label_coord_space), style = MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = settings.coordinateSpace == CursorCoordinateMapper.CoordinateSpace.LOGICAL,
                    onClick = { onUpdateSettings { it.copy(coordinateSpace = CursorCoordinateMapper.CoordinateSpace.LOGICAL) } },
                    label = { Text(stringResource(R.string.cfx_coord_logical)) },
                )
                FilterChip(
                    selected = settings.coordinateSpace == CursorCoordinateMapper.CoordinateSpace.PHYSICAL,
                    onClick = { onUpdateSettings { it.copy(coordinateSpace = CursorCoordinateMapper.CoordinateSpace.PHYSICAL) } },
                    label = { Text(stringResource(R.string.cfx_coord_physical)) },
                )
                FilterChip(
                    selected = settings.coordinateSpace == CursorCoordinateMapper.CoordinateSpace.TOPOLOGY_DP,
                    onClick = { onUpdateSettings { it.copy(coordinateSpace = CursorCoordinateMapper.CoordinateSpace.TOPOLOGY_DP) } },
                    label = { Text(stringResource(R.string.cfx_coord_topology_dp)) },
                )
            }

            if (settings.renderingMode == RenderingMode.FULL_OVERLAY_EXPERIMENTAL) {
                SwitchRow(stringResource(R.string.cfx_setting_auto_region_fallback), settings.autoSystemRegionFallback) { v ->
                    onUpdateSettings { it.copy(autoSystemRegionFallback = v) }
                }
                Text(stringResource(R.string.cfx_label_safety_timeout), style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((sec, label) in listOf(0 to stringResource(R.string.cfx_timeout_watchdog), 15 to "15s", 60 to "60s")) {
                        FilterChip(
                            selected = settings.fullOverlayTimedSafetySec == sec,
                            onClick = { onUpdateSettings { it.copy(fullOverlayTimedSafetySec = sec) } },
                            label = { Text(label) },
                        )
                    }
                }
            }
        }
    }

    // 3. DeX Lifecycle & Safe Backend Selection Engine
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_section_dex_safety), style = MaterialTheme.typography.titleMedium)
            SwitchRow(stringResource(R.string.cfx_setting_auto_apply_dex), settings.autoApplyOnDexConnect) { v ->
                onUpdateSettings { it.copy(autoApplyOnDexConnect = v) }
            }
            SwitchRow(stringResource(R.string.cfx_setting_restore_disconnect), settings.restoreOnDisconnect) { v ->
                onUpdateSettings { it.copy(restoreOnDisconnect = v) }
            }
            HorizontalDivider()
            Text(stringResource(R.string.cfx_label_backend_override), style = MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val options = listOf(
                    "auto" to stringResource(R.string.cfx_backend_auto),
                    CursorCompatibilityEngine.CursorBackend.FULL_CURSOR_OVERLAY.key to "Backend A",
                    CursorCompatibilityEngine.CursorBackend.NATIVE_BITMAP_EFFECTS.key to "Backend B",
                    CursorCompatibilityEngine.CursorBackend.EFFECTS_ONLY.key to "Backend C",
                )
                for ((key, label) in options) {
                    FilterChip(
                        selected = settings.manualBackendPreference.equals(key, ignoreCase = true),
                        onClick = { onUpdateSettings { it.copy(manualBackendPreference = key) } },
                        label = { Text(label) },
                    )
                }
            }
            if (backendSelection != null) {
                StatusRow(
                    stringResource(R.string.cfx_compat_current_backend),
                    if (isVi) backendSelection.selected.viLabel else backendSelection.selected.enLabel,
                )
                if (backendSelection.blockedReason.isNotBlank()) {
                    Text(
                        text = backendSelection.blockedReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            StatusRow(
                stringResource(R.string.cfx_cap_multicontrol),
                when (multiControlAvailable) {
                    true -> "Verified (forceHideCursor)"
                    false -> "Unavailable (Native fallback)"
                    null -> "Not probed yet"
                },
            )
            if (capabilitySummary.isNotBlank()) {
                Text(capabilitySummary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(onClick = onProbeCapabilities) { Text(stringResource(R.string.cfx_btn_run_compat_test)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EffectsTabContent(
    effect: MotionEffectConfig,
    overlayAllowed: Boolean,
    overlayRunning: Boolean,
    onUpdate: ((MotionEffectConfig) -> MotionEffectConfig) -> Unit,
    onOpenOverlaySettings: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_effects), style = MaterialTheme.typography.titleMedium)
            InteractiveEffectPreviewBox(config = effect)

            SwitchRow(stringResource(R.string.cfx_label_effect_enable), effect.enabled) { en ->
                onUpdate { it.copy(enabled = en) }
            }
            Text(
                text = stringResource(if (overlayRunning) R.string.cfx_effect_overlay_running else R.string.cfx_effect_overlay_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!overlayAllowed) {
                Text(stringResource(R.string.cfx_overlay_perm_needed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onOpenOverlaySettings) { Text(stringResource(R.string.cfx_btn_grant_overlay)) }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (type in MotionEffectType.entries) {
                    FilterChip(selected = effect.type == type, onClick = { onUpdate { it.copy(type = type) } }, label = { Text(effectTypeLabel(type)) })
                }
            }

            if (effect.type != MotionEffectType.NONE) {
                Text(stringResource(R.string.cfx_label_effect_quality), style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (q in EffectQualityMode.entries) {
                        FilterChip(
                            selected = effect.quality == q,
                            onClick = { onUpdate { it.copy(quality = q) } },
                            label = { Text(effectQualityLabel(q)) },
                        )
                    }
                }
            }

            if (effect.type != MotionEffectType.NONE && effect.type != MotionEffectType.RAINBOW) {
                Text(stringResource(R.string.cfx_label_effect_color), style = MaterialTheme.typography.labelMedium)
                ColorSwatchRow(selectedArgb = effect.colorArgb, onSelect = { c -> onUpdate { it.copy(colorArgb = c) } })
            }

            if (effect.type != MotionEffectType.NONE) {
                LabeledSlider(stringResource(R.string.cfx_label_effect_size, effect.sizeDp.roundToInt()), effect.sizeDp, 6f..48f) { v -> onUpdate { it.copy(sizeDp = v) } }
                LabeledSlider(stringResource(R.string.cfx_label_effect_density, (effect.particleDensity * 100f).roundToInt()), effect.particleDensity, 0.2f..2.0f) { v -> onUpdate { it.copy(particleDensity = v) } }
                LabeledSlider(stringResource(R.string.cfx_label_effect_trail, effect.trailLength), effect.trailLength.toFloat(), 6f..40f) { v -> onUpdate { it.copy(trailLength = v.roundToInt()) } }
                LabeledSlider(stringResource(R.string.cfx_label_effect_lifetime, effect.lifetimeMs), effect.lifetimeMs.toFloat(), 200f..1500f) { v -> onUpdate { it.copy(lifetimeMs = v.roundToInt()) } }
                LabeledSlider(stringResource(R.string.cfx_label_opacity, (effect.opacity * 100f).roundToInt()), effect.opacity, 0.15f..1.0f) { v -> onUpdate { it.copy(opacity = v) } }
                LabeledSlider(stringResource(R.string.cfx_label_effect_speed, (effect.animationSpeed * 100f).roundToInt()), effect.animationSpeed, 0.4f..2.0f) { v -> onUpdate { it.copy(animationSpeed = v) } }
                LabeledSlider(stringResource(R.string.cfx_label_effect_fps, effect.targetFps), effect.targetFps.toFloat(), 30f..60f) { v -> onUpdate { it.copy(targetFps = v.roundToInt()) } }
            }
        }
    }
}

@Composable
private fun builtInStyleLabel(style: BuiltInCursorStyle): String = when (style) {
    BuiltInCursorStyle.NEON_ARROW -> stringResource(R.string.cfx_style_neon_arrow)
    BuiltInCursorStyle.CYBER_ARROW -> stringResource(R.string.cfx_style_cyber_arrow)
    BuiltInCursorStyle.MINIMAL_TRIANGLE -> stringResource(R.string.cfx_style_minimal)
    BuiltInCursorStyle.CROSSHAIR_TARGET -> stringResource(R.string.cfx_style_crosshair)
    BuiltInCursorStyle.RING_DOT -> stringResource(R.string.cfx_style_ring_dot)
    BuiltInCursorStyle.PIXEL_RETRO -> stringResource(R.string.cfx_style_pixel)
}

@Composable
private fun effectTypeLabel(type: MotionEffectType): String = when (type) {
    MotionEffectType.NONE -> stringResource(R.string.cfx_effect_none)
    MotionEffectType.TRAIL -> stringResource(R.string.cfx_effect_trail)
    MotionEffectType.SPARKLES -> stringResource(R.string.cfx_effect_sparkles)
    MotionEffectType.NEON_GLOW -> stringResource(R.string.cfx_effect_neon_glow)
    MotionEffectType.RAINBOW -> stringResource(R.string.cfx_effect_rainbow)
    MotionEffectType.BUBBLES -> stringResource(R.string.cfx_effect_bubbles)
    MotionEffectType.HIGHLIGHT_RING -> stringResource(R.string.cfx_effect_highlight_ring)
}

@Composable
private fun effectQualityLabel(q: EffectQualityMode): String = when (q) {
    EffectQualityMode.HIGH -> stringResource(R.string.cfx_quality_high)
    EffectQualityMode.BALANCED -> stringResource(R.string.cfx_quality_balanced)
    EffectQualityMode.LOW_OVERHEAD -> stringResource(R.string.cfx_quality_low)
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column {
        Text(text = label, style = MaterialTheme.typography.bodySmall)
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 12.dp))
        Text(text = value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
}
