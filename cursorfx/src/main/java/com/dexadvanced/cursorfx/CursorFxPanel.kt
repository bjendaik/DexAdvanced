package com.dexadvanced.cursorfx

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private enum class CursorFxTab {
    CURSOR,
    EFFECTS,
    SCHEMES,
    ADVANCED,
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
    LaunchedEffect(context) { CursorFxController.ensureInitialized(context) }

    val state by CursorFxController.uiState.collectAsStateWithLifecycle()
    val profile = state.activeProfile
    val appearance = profile.appearance
    val effect = profile.effect
    val settings = state.settings
    val shizukuReady = shizuku == ShizukuStatus.READY
    val overlayAllowed = Settings.canDrawOverlays(context)
    val isVi = Locale.getDefault().language.equals("vi", ignoreCase = true)

    var activeTab by remember { mutableStateOf(CursorFxTab.CURSOR) }
    var pendingSingleImportRole by remember { mutableStateOf(CursorRole.NORMAL) }
    var pendingExportProfileId by remember { mutableStateOf<String?>(null) }
    var showCreateProfileDialog by remember { mutableStateOf(false) }
    var renameTargetProfile by remember { mutableStateOf<CursorProfile?>(null) }
    var editHotspotSlot by remember { mutableStateOf<SchemeSlotEntry?>(null) }

    // SAF: Import single cursor file (PNG, WebP, CUR, ANI)
    val singleCursorLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val role = pendingSingleImportRole
        scope.launch {
            val res = CursorFxController.importSingleCursor(context, uri, role, dexDisplayId)
            if (res.startsWith("OK:")) {
                host.showMessage(context.getString(R.string.cfx_msg_imported, res.removePrefix("OK:")))
            } else {
                host.showMessage(res.removePrefix("ERROR:"))
            }
        }
    }

    // SAF: Import Windows cursor pack (ZIP, or multi-selected INF/THEME + CUR/ANI/PNG files)
    val packImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.stagePackImport(context, uris)
            if (res.startsWith("ERROR:")) {
                host.showMessage(res.removePrefix("ERROR:"))
            }
        }
    }

    // SAF: Export profile ZIP
    val exportProfileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val targetId = pendingExportProfileId
        pendingExportProfileId = null
        if (uri == null || targetId == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.exportProfileZip(context, targetId, uri)
            if (res.startsWith("OK:")) {
                host.showMessage(context.getString(R.string.cfx_msg_exported, res.removePrefix("OK:")))
            } else {
                host.showMessage(res.removePrefix("ERROR:"))
            }
        }
    }

    val statusText = when {
        state.busy -> stringResource(R.string.cfx_status_working)
        state.phase == CursorFxPhase.ACTIVE && state.isTimedPreview ->
            stringResource(R.string.cfx_status_active, state.remainingSeconds)
        state.phase == CursorFxPhase.ACTIVE ->
            stringResource(R.string.cfx_status_active_persistent)
        state.phase == CursorFxPhase.RESTORED -> stringResource(R.string.cfx_status_restored)
        state.phase == CursorFxPhase.BLOCKED -> stringResource(R.string.cfx_status_blocked)
        state.phase == CursorFxPhase.ERROR -> stringResource(R.string.cfx_status_error)
        else -> stringResource(R.string.cfx_status_idle)
    }

    val dexText = if (dexDisplayId > 0) {
        stringResource(R.string.cfx_dex_connected, dexDisplayId)
    } else {
        stringResource(R.string.cfx_dex_disconnected)
    }

    @Composable
    fun ActionSummaryPane(modifier: Modifier = Modifier) {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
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
                    StatusRow(stringResource(R.string.cfx_label_cursor_state), statusText)
                    StatusRow(stringResource(R.string.cfx_label_dex), dexText)

                    if (!shizukuReady) {
                        Text(
                            text = stringResource(R.string.cfx_shizuku_required),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(onClick = { host.manageShizuku() }) {
                            Text(stringResource(R.string.cfx_btn_manage_shizuku))
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        tooltip(stringResource(R.string.tip_cfx_apply)) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        CursorFxController.applyProfile(context, dexDisplayId, timed15s = false)
                                    }
                                },
                                enabled = shizukuReady && !state.busy,
                            ) {
                                Text(stringResource(R.string.cfx_btn_apply))
                            }
                        }
                        tooltip(stringResource(R.string.tip_cfx_test)) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        CursorFxController.applyProfile(context, dexDisplayId, timed15s = true)
                                    }
                                },
                                enabled = shizukuReady && !state.busy,
                            ) {
                                Text(stringResource(R.string.cfx_btn_test_15s))
                            }
                        }
                        tooltip(stringResource(R.string.tip_cfx_restore)) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        CursorFxController.restoreSamsungCursor(
                                            context = context,
                                            reason = "manual_button",
                                            forceRestore = true,
                                        )
                                    }
                                },
                                enabled = shizukuReady && !state.busy,
                            ) {
                                Text(stringResource(R.string.cfx_btn_restore))
                            }
                        }
                    }

                    if (state.phase == CursorFxPhase.ACTIVE && state.isTimedPreview && state.remainingSeconds > 0) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.cfx_auto_restore_countdown, state.remainingSeconds),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            LinearProgressIndicator(
                                progress = { state.remainingFraction },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else if (state.busy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }

    @Composable
    fun TabSelectorBar() {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = activeTab == CursorFxTab.CURSOR,
                onClick = { activeTab = CursorFxTab.CURSOR },
                label = { Text(stringResource(R.string.cfx_tab_cursor)) },
            )
            FilterChip(
                selected = activeTab == CursorFxTab.EFFECTS,
                onClick = { activeTab = CursorFxTab.EFFECTS },
                label = { Text(stringResource(R.string.cfx_tab_effects)) },
            )
            FilterChip(
                selected = activeTab == CursorFxTab.SCHEMES,
                onClick = { activeTab = CursorFxTab.SCHEMES },
                label = { Text(stringResource(R.string.cfx_tab_schemes)) },
            )
            FilterChip(
                selected = activeTab == CursorFxTab.ADVANCED,
                onClick = { activeTab = CursorFxTab.ADVANCED },
                label = { Text(stringResource(R.string.cfx_tab_advanced)) },
            )
        }
    }

    @Composable
    fun ActiveTabBody() {
        when (activeTab) {
            CursorFxTab.CURSOR -> CursorTabContent(
                context = context,
                appearance = appearance,
                onUpdate = { transform ->
                    CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                        p.copy(appearance = transform(p.appearance).clamped())
                    }
                },
                onImportSingle = {
                    pendingSingleImportRole = CursorRole.NORMAL
                    singleCursorLauncher.launch(arrayOf("*/*"))
                },
                onImportPack = {
                    packImportLauncher.launch(arrayOf("*/*"))
                },
            )
            CursorFxTab.EFFECTS -> EffectsTabContent(
                context = context,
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
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        )
                        context.startActivity(intent)
                    }
                },
            )
            CursorFxTab.SCHEMES -> SchemesTabContent(
                context = context,
                store = state.store,
                isVi = isVi,
                shizukuReady = shizukuReady,
                busy = state.busy,
                onSelectProfile = { id -> CursorFxController.selectProfile(context, id, dexDisplayId) },
                onApplyProfile = { id ->
                    scope.launch { CursorFxController.applyProfile(context, dexDisplayId, timed15s = false, profileId = id) }
                },
                onSetDefault = { id -> CursorFxController.setDefaultProfile(context, id, dexDisplayId) },
                onCreateProfile = { showCreateProfileDialog = true },
                onRenameProfile = { p -> renameTargetProfile = p },
                onDuplicateProfile = { id -> CursorFxController.duplicateProfile(context, id) },
                onDeleteProfile = { id -> CursorFxController.deleteProfile(context, id, dexDisplayId) },
                onExportProfile = { p ->
                    pendingExportProfileId = p.id
                    val safeName = p.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "cursor_profile" }
                    exportProfileLauncher.launch("$safeName.zip")
                },
                onImportPack = { packImportLauncher.launch(arrayOf("*/*")) },
                onPickSlotFile = { role ->
                    pendingSingleImportRole = role
                    singleCursorLauncher.launch(arrayOf("*/*"))
                },
                onEditSlotHotspot = { slot -> editHotspotSlot = slot },
                onClearSlot = { role ->
                    CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                        p.copy(schemeSlots = p.schemeSlots - role)
                    }
                },
            )
            CursorFxTab.ADVANCED -> AdvancedTabContent(
                context = context,
                host = host,
                shizuku = shizuku,
                dexText = dexText,
                statusText = statusText,
                state = state,
                settings = settings,
                onUpdateSettings = { transform ->
                    CursorFxController.updateSettings(context, dexDisplayId, transform)
                },
                onProbeStatus = {
                    scope.launch { CursorFxController.probeCurrentState(context, dexDisplayId) }
                },
                onProbeExtended = {
                    scope.launch { CursorFxController.probeExtendedApis(context, dexDisplayId) }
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
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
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
                if (activeTab == CursorFxTab.CURSOR) {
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
                    if (res.startsWith("OK:")) {
                        host.showMessage(context.getString(R.string.cfx_msg_imported, res.removePrefix("OK:")))
                    } else {
                        host.showMessage(res.removePrefix("ERROR:"))
                    }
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
            onConfirm = { name ->
                showCreateProfileDialog = false
                CursorFxController.createProfile(context, name, dexDisplayId)
            },
        )
    }

    renameTargetProfile?.let { target ->
        ProfileNameDialog(
            title = stringResource(R.string.cfx_dialog_rename_profile),
            initialValue = target.name,
            confirmLabel = stringResource(R.string.cfx_btn_save),
            onDismiss = { renameTargetProfile = null },
            onConfirm = { name ->
                renameTargetProfile = null
                CursorFxController.renameProfile(context, target.id, name)
            },
        )
    }

    editHotspotSlot?.let { slot ->
        SlotHotspotEditDialog(
            context = context,
            slot = slot,
            onDismiss = { editHotspotSlot = null },
            onSave = { hx, hy ->
                editHotspotSlot = null
                CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                    val updatedSlot = slot.copy(hotspotNormX = hx, hotspotNormY = hy)
                    val nextSlots = p.schemeSlots + (slot.role to updatedSlot)
                    val nextAppearance = if (slot.role == CursorRole.NORMAL && p.appearance.assetFile == slot.assetFile) {
                        p.appearance.copy(hotspotNormX = hx, hotspotNormY = hy)
                    } else {
                        p.appearance
                    }
                    p.copy(appearance = nextAppearance, schemeSlots = nextSlots)
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CursorTabContent(
    context: android.content.Context,
    appearance: CursorAppearanceConfig,
    onUpdate: ((CursorAppearanceConfig) -> CursorAppearanceConfig) -> Unit,
    onImportSingle: () -> Unit,
    onImportPack: () -> Unit,
) {
    // 1. Built-in presets & import
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_source), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (style in BuiltInCursorStyle.entries) {
                    val selected = appearance.sourceKind == CursorSourceKind.BUILTIN && appearance.builtInStyle == style
                    FilterChip(
                        selected = selected,
                        onClick = {
                            onUpdate {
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
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onImportSingle) {
                    Text(stringResource(R.string.cfx_btn_import_file))
                }
                OutlinedButton(onClick = onImportPack) {
                    Text(stringResource(R.string.cfx_btn_import_windows_pack))
                }
            }
        }
    }

    // 2. ANI Playback options (shown when an .ani asset is active)
    if (appearance.sourceKind == CursorSourceKind.IMPORTED_ANI) {
        val aniInfo = remember(appearance.assetFile) {
            CursorFxProfileStore.decodeAssetAni(context, appearance.assetFile, 64)
        }
        DisposableEffect(aniInfo) { onDispose { aniInfo?.recycle() } }
        val frameCount = aniInfo?.frames?.size ?: 1

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.cfx_section_ani), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = stringResource(R.string.cfx_ani_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = appearance.aniPlaybackMode == AniPlaybackMode.ANIMATED_SYSTEM,
                        onClick = { onUpdate { it.copy(aniPlaybackMode = AniPlaybackMode.ANIMATED_SYSTEM) } },
                        label = { Text(stringResource(R.string.cfx_ani_mode_animated)) },
                    )
                    FilterChip(
                        selected = appearance.aniPlaybackMode == AniPlaybackMode.STATIC_FRAME,
                        onClick = { onUpdate { it.copy(aniPlaybackMode = AniPlaybackMode.STATIC_FRAME) } },
                        label = { Text(stringResource(R.string.cfx_ani_mode_static)) },
                    )
                }
                if (appearance.aniPlaybackMode == AniPlaybackMode.ANIMATED_SYSTEM) {
                    LabeledSlider(
                        label = stringResource(R.string.cfx_ani_max_fps, appearance.aniMaxFps),
                        value = appearance.aniMaxFps.toFloat(),
                        valueRange = 4f..20f,
                        onValueChange = { v -> onUpdate { it.copy(aniMaxFps = v.roundToInt()) } },
                    )
                } else if (frameCount > 1) {
                    LabeledSlider(
                        label = stringResource(R.string.cfx_ani_static_frame, appearance.aniStaticFrameIndex + 1, frameCount),
                        value = appearance.aniStaticFrameIndex.coerceIn(0, frameCount - 1).toFloat(),
                        valueRange = 0f..(frameCount - 1).toFloat(),
                        onValueChange = { v -> onUpdate { it.copy(aniStaticFrameIndex = v.roundToInt()) } },
                    )
                }
            }
        }
    }

    // 3. Size, Aspect Ratio, Rotation
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_section_geometry), style = MaterialTheme.typography.titleMedium)
            LabeledSlider(
                label = stringResource(R.string.cfx_label_size_px, appearance.sizePx),
                value = appearance.sizePx.toFloat(),
                valueRange = 24f..128f,
                onValueChange = { v -> onUpdate { it.copy(sizePx = v.roundToInt()) } },
            )
            SwitchRow(
                label = stringResource(R.string.cfx_label_keep_aspect),
                checked = appearance.keepAspectRatio,
                onCheckedChange = { keep -> onUpdate { it.copy(keepAspectRatio = keep) } },
            )
            if (!appearance.keepAspectRatio) {
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_width_scale, (appearance.widthScale * 100f).roundToInt()),
                    value = appearance.widthScale,
                    valueRange = 0.5f..1.5f,
                    onValueChange = { v -> onUpdate { it.copy(widthScale = v) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_height_scale, (appearance.heightScale * 100f).roundToInt()),
                    value = appearance.heightScale,
                    valueRange = 0.5f..1.5f,
                    onValueChange = { v -> onUpdate { it.copy(heightScale = v) } },
                )
            }
            LabeledSlider(
                label = stringResource(R.string.cfx_label_rotation, appearance.rotationDegrees.roundToInt()),
                value = appearance.rotationDegrees,
                valueRange = -180f..180f,
                onValueChange = { v -> onUpdate { it.copy(rotationDegrees = v) } },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (deg in listOf(0f, 45f, 90f, -45f)) {
                    FilterChip(
                        selected = appearance.rotationDegrees.roundToInt() == deg.roundToInt(),
                        onClick = { onUpdate { it.copy(rotationDegrees = deg) } },
                        label = { Text("${deg.roundToInt()}°") },
                    )
                }
            }
        }
    }

    // 4. Color, Opacity, Border, Shadow
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_style), style = MaterialTheme.typography.titleMedium)

            if (appearance.sourceKind != CursorSourceKind.BUILTIN) {
                SwitchRow(
                    label = stringResource(R.string.cfx_label_tint_imported),
                    checked = appearance.tintImported,
                    onCheckedChange = { tint -> onUpdate { it.copy(tintImported = tint) } },
                )
            }
            if (appearance.sourceKind == CursorSourceKind.BUILTIN || appearance.tintImported) {
                Text(stringResource(R.string.cfx_label_fill_color), style = MaterialTheme.typography.labelMedium)
                ColorSwatchRow(
                    selectedArgb = appearance.fillColorArgb,
                    onSelect = { color -> onUpdate { it.copy(fillColorArgb = color) } },
                )
            }

            LabeledSlider(
                label = stringResource(R.string.cfx_label_opacity, (appearance.opacity * 100f).roundToInt()),
                value = appearance.opacity,
                valueRange = 0.2f..1.0f,
                onValueChange = { v -> onUpdate { it.copy(opacity = v) } },
            )

            SwitchRow(
                label = stringResource(R.string.cfx_label_border),
                checked = appearance.borderEnabled,
                onCheckedChange = { enabled -> onUpdate { it.copy(borderEnabled = enabled) } },
            )
            if (appearance.borderEnabled) {
                ColorSwatchRow(
                    selectedArgb = appearance.borderColorArgb,
                    onSelect = { color -> onUpdate { it.copy(borderColorArgb = color) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_border_width, appearance.borderWidthPx),
                    value = appearance.borderWidthPx,
                    valueRange = 0.5f..8f,
                    onValueChange = { v -> onUpdate { it.copy(borderWidthPx = v) } },
                )
            }

            SwitchRow(
                label = stringResource(R.string.cfx_label_shadow),
                checked = appearance.shadowEnabled,
                onCheckedChange = { enabled -> onUpdate { it.copy(shadowEnabled = enabled) } },
            )
            if (appearance.shadowEnabled) {
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_shadow_radius, appearance.shadowRadiusPx),
                    value = appearance.shadowRadiusPx,
                    valueRange = 1f..12f,
                    onValueChange = { v -> onUpdate { it.copy(shadowRadiusPx = v) } },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EffectsTabContent(
    context: android.content.Context,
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

            SwitchRow(
                label = stringResource(R.string.cfx_label_effect_enable),
                checked = effect.enabled,
                onCheckedChange = { en -> onUpdate { it.copy(enabled = en) } },
            )
            Text(
                text = stringResource(
                    if (overlayRunning) R.string.cfx_effect_overlay_running else R.string.cfx_effect_overlay_desc,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!overlayAllowed) {
                Text(
                    text = stringResource(R.string.cfx_overlay_perm_needed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(onClick = onOpenOverlaySettings) {
                    Text(stringResource(R.string.cfx_btn_grant_overlay))
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (type in MotionEffectType.entries) {
                    FilterChip(
                        selected = effect.type == type,
                        onClick = { onUpdate { it.copy(type = type) } },
                        label = { Text(effectTypeLabel(type)) },
                    )
                }
            }

            if (effect.type != MotionEffectType.NONE && effect.type != MotionEffectType.RAINBOW) {
                Text(stringResource(R.string.cfx_label_effect_color), style = MaterialTheme.typography.labelMedium)
                ColorSwatchRow(
                    selectedArgb = effect.colorArgb,
                    onSelect = { color -> onUpdate { it.copy(colorArgb = color) } },
                )
            }

            if (effect.type != MotionEffectType.NONE) {
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_effect_size, effect.sizeDp.roundToInt()),
                    value = effect.sizeDp,
                    valueRange = 6f..48f,
                    onValueChange = { v -> onUpdate { it.copy(sizeDp = v) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_effect_density, (effect.particleDensity * 100f).roundToInt()),
                    value = effect.particleDensity,
                    valueRange = 0.2f..2.0f,
                    onValueChange = { v -> onUpdate { it.copy(particleDensity = v) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_effect_trail, effect.trailLength),
                    value = effect.trailLength.toFloat(),
                    valueRange = 6f..40f,
                    onValueChange = { v -> onUpdate { it.copy(trailLength = v.roundToInt()) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_effect_lifetime, effect.lifetimeMs),
                    value = effect.lifetimeMs.toFloat(),
                    valueRange = 200f..1500f,
                    onValueChange = { v -> onUpdate { it.copy(lifetimeMs = v.roundToInt()) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_opacity, (effect.opacity * 100f).roundToInt()),
                    value = effect.opacity,
                    valueRange = 0.15f..1.0f,
                    onValueChange = { v -> onUpdate { it.copy(opacity = v) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_effect_speed, (effect.animationSpeed * 100f).roundToInt()),
                    value = effect.animationSpeed,
                    valueRange = 0.4f..2.0f,
                    onValueChange = { v -> onUpdate { it.copy(animationSpeed = v) } },
                )
                LabeledSlider(
                    label = stringResource(R.string.cfx_label_effect_fps, effect.targetFps),
                    value = effect.targetFps.toFloat(),
                    valueRange = 30f..60f,
                    onValueChange = { v -> onUpdate { it.copy(targetFps = v.roundToInt()) } },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SchemesTabContent(
    context: android.content.Context,
    store: CursorFxProfileStore.StoreSnapshot,
    isVi: Boolean,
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
    onImportPack: () -> Unit,
    onPickSlotFile: (CursorRole) -> Unit,
    onEditSlotHotspot: (SchemeSlotEntry) -> Unit,
    onClearSlot: (CursorRole) -> Unit,
) {
    val active = store.activeProfile()

    // 1. Profile Management Card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_profiles), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCreateProfile) { Text(stringResource(R.string.cfx_btn_new_profile)) }
                OutlinedButton(onClick = onImportPack) { Text(stringResource(R.string.cfx_btn_import_windows_pack)) }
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = prof.name + if (isDefault) " ★" else "",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = stringResource(R.string.cfx_profile_slots_count, prof.schemeSlots.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!isSelected) {
                                OutlinedButton(onClick = { onSelectProfile(prof.id) }) {
                                    Text(stringResource(R.string.cfx_btn_edit))
                                }
                            }
                            Button(
                                onClick = { onApplyProfile(prof.id) },
                                enabled = shizukuReady && !busy,
                            ) {
                                Text(stringResource(R.string.cfx_btn_apply))
                            }
                            if (!isDefault) {
                                TextButton(onClick = { onSetDefault(prof.id) }) {
                                    Text(stringResource(R.string.cfx_btn_set_default))
                                }
                            }
                            TextButton(onClick = { onRenameProfile(prof) }) {
                                Text(stringResource(R.string.cfx_btn_rename))
                            }
                            TextButton(onClick = { onDuplicateProfile(prof.id) }) {
                                Text(stringResource(R.string.cfx_btn_duplicate))
                            }
                            TextButton(onClick = { onExportProfile(prof) }) {
                                Text(stringResource(R.string.cfx_btn_export_zip))
                            }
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

    // 2. Windows / Android Cursor Scheme Slots Card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_section_scheme_slots, active.name), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(R.string.cfx_scheme_support_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            for (role in CursorRole.entries) {
                val slot = active.schemeSlots[role]
                SchemeSlotRow(
                    context = context,
                    role = role,
                    slot = slot,
                    isVi = isVi,
                    onPick = { onPickSlotFile(role) },
                    onEditHotspot = { slot?.let(onEditSlotHotspot) },
                    onClear = { onClearSlot(role) },
                )
            }
        }
    }
}

@Composable
private fun SchemeSlotRow(
    context: android.content.Context,
    role: CursorRole,
    slot: SchemeSlotEntry?,
    isVi: Boolean,
    onPick: () -> Unit,
    onEditHotspot: () -> Unit,
    onClear: () -> Unit,
) {
    val thumb = remember(slot?.assetFile) {
        slot?.assetFile?.let { CursorFxProfileStore.decodeAssetStaticBitmap(context, it, 48) }
    }
    val thumbImage = remember(thumb) { thumb?.asImageBitmap() }
    DisposableEffect(thumb) {
        onDispose { thumb?.let { if (!it.isRecycled) it.recycle() } }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
            .padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF161C26)),
            contentAlignment = Alignment.Center,
        ) {
            if (thumbImage != null) {
                Image(
                    bitmap = thumbImage,
                    contentDescription = role.enLabel,
                    filterQuality = FilterQuality.None,
                    modifier = Modifier.size(36.dp),
                )
            } else {
                Text(
                    text = "—",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                )
            }
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (isVi) role.viLabel else role.enLabel, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = if (role.applySupported) {
                    stringResource(R.string.cfx_slot_verified_apply)
                } else {
                    stringResource(R.string.cfx_slot_preview_only)
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (role.applySupported) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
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

        Column(horizontalAlignment = Alignment.End) {
            TextButton(onClick = onPick) {
                Text(stringResource(if (slot == null) R.string.cfx_btn_choose else R.string.cfx_btn_replace))
            }
            if (slot != null) {
                Row {
                    TextButton(onClick = onEditHotspot) {
                        Text(stringResource(R.string.cfx_btn_hotspot))
                    }
                    TextButton(onClick = onClear) {
                        Text(stringResource(R.string.cfx_btn_clear))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdvancedTabContent(
    context: android.content.Context,
    host: HostContext,
    shizuku: ShizukuStatus,
    dexText: String,
    statusText: String,
    state: CursorFxUiState,
    settings: CursorFxSettings,
    onUpdateSettings: ((CursorFxSettings) -> CursorFxSettings) -> Unit,
    onProbeStatus: () -> Unit,
    onProbeExtended: () -> Unit,
) {
    val shizukuReady = shizuku == ShizukuStatus.READY

    // 1. DeX Integration & Safety
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_section_dex_safety), style = MaterialTheme.typography.titleMedium)
            SwitchRow(
                label = stringResource(R.string.cfx_setting_auto_apply_dex),
                checked = settings.autoApplyOnDexConnect,
                onCheckedChange = { v -> onUpdateSettings { it.copy(autoApplyOnDexConnect = v) } },
            )
            SwitchRow(
                label = stringResource(R.string.cfx_setting_restore_disconnect),
                checked = settings.restoreOnDisconnect,
                onCheckedChange = { v -> onUpdateSettings { it.copy(restoreOnDisconnect = v) } },
            )
            Text(
                text = stringResource(R.string.cfx_safety_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // 2. Status & Verification
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.cfx_section_status), style = MaterialTheme.typography.titleMedium)
            StatusRow(stringResource(R.string.cfx_label_shizuku), shizuku.name)
            StatusRow(stringResource(R.string.cfx_label_dex), dexText)
            StatusRow(stringResource(R.string.cfx_label_cursor_state), statusText)
            StatusRow(
                stringResource(R.string.cfx_label_api_used),
                state.apiUsed.ifBlank { stringResource(R.string.cfx_value_none) },
            )
            StatusRow(
                stringResource(R.string.cfx_label_binder),
                state.binderSummary.ifBlank { stringResource(R.string.cfx_value_none) },
            )
            if (state.lastDetail.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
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

    // 3. Firmware Research & Diagnostics
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_section_diagnostics), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onProbeStatus, enabled = shizukuReady && !state.busy) {
                    Text(stringResource(R.string.cfx_btn_probe))
                }
                OutlinedButton(onClick = onProbeExtended, enabled = shizukuReady && !state.busy) {
                    Text(stringResource(R.string.cfx_btn_probe_extended))
                }
                OutlinedButton(
                    onClick = {
                        val report = state.diagnosticReport
                        if (report.isNotBlank()) {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("cursorfx_report", report))
                            host.showMessage(context.getString(R.string.cfx_copied))
                        }
                    },
                    enabled = state.diagnosticReport.isNotBlank(),
                ) {
                    Text(stringResource(R.string.cfx_btn_copy))
                }
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            ) {
                SelectionContainer {
                    Text(
                        text = state.diagnosticReport.ifBlank { stringResource(R.string.cfx_diagnostics_empty) },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.padding(10.dp),
                    )
                }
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
