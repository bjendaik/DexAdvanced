package com.dexadvanced.cursorfx

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private const val UI_PREFS_NAME = "cursorfx_ui_prefs"
private const val KEY_QUICK_START_SHOWN = "quick_start_shown"

private enum class CursorFxTab {
    THEMES,
    CURSOR,
    EFFECTS,
}

/**
 * CursorFX 0.1.0 Stable Material 3 interface:
 * - General Settings (Enable CursorFX, Auto-apply on DeX connect, Quick Start Guide button, real-size preview)
 * - Modern browser-style connected horizontal tabs seamlessly joined to the content panel below:
 *   - Cursor Theme (Windows ZIP / folder / file import, theme library with Apply action)
 *   - Cursor Customization (contextual role images & hotspot editor; size auto-synced with Samsung at fixed 90%)
 *   - Effects (reusable HSV Color Picker + palette + HEX, motion effects)
 * - Bilingual hover + long-press tooltips reusing DexAdvanced's HoverTooltip and Light/Dark theme tokens.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CursorFxPanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dexDisplayId: Int,
    systemDarkTheme: Boolean = isSystemInDarkTheme(),
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    heading: @Composable () -> Unit,
) {
    val context = host.activity
    val scope = rememberCoroutineScope()
    LaunchedEffect(context) {
        CursorFxController.ensureInitialized(context)
        CursorFxController.startSamsungSizeObserver(context)
    }

    val state by CursorFxController.uiState.collectAsStateWithLifecycle()
    val profile = state.activeProfile
    val settings = state.settings
    val effectiveSizePx = settings.overlaySizePreset.targetSizePx()
    val targetDexDensityDpi = remember(context, dexDisplayId) {
        CursorFxController.detectDexDisplayDensityDpi(context, dexDisplayId)
    }
    val cleanAppearance = remember(profile.appearance, effectiveSizePx) {
        profile.appearance.normalizedForDev5(effectiveSizePx)
    }
    val effect = profile.effect
    val shizukuReady = shizuku == ShizukuStatus.READY
    val overlayAllowed = Settings.canDrawOverlays(context)
    val isVi = Locale.getDefault().language.equals("vi", ignoreCase = true)

    val uiPrefs = remember(context) { context.applicationContext.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE) }
    var showQuickStart by remember(context) { mutableStateOf(!uiPrefs.getBoolean(KEY_QUICK_START_SHOWN, false)) }
    val dismissQuickStart: () -> Unit = {
        showQuickStart = false
        uiPrefs.edit().putBoolean(KEY_QUICK_START_SHOWN, true).apply()
    }
    val smartTooltip: @Composable (String, @Composable () -> Unit) -> Unit = { text, content ->
        CursorFxTooltip(tip = text, hoverTooltip = tooltip, content = content)
    }

    var activeTab by remember { mutableStateOf(CursorFxTab.THEMES) }
    var pendingSingleImportRole by remember { mutableStateOf(CursorRole.NORMAL) }
    var pendingExportProfileId by remember { mutableStateOf<String?>(null) }
    var renameTargetProfile by remember { mutableStateOf<CursorProfile?>(null) }
    var editHotspotSlot by remember { mutableStateOf<SchemeSlotEntry?>(null) }
    var multiRoleSourceSlot by remember { mutableStateOf<SchemeSlotEntry?>(null) }

    val singleCursorLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        CursorFxEffectOverlay.requestImmediateVisibilityCheck()
        if (uri == null) return@rememberLauncherForActivityResult
        val role = pendingSingleImportRole
        scope.launch {
            val res = CursorFxController.importSingleCursor(context, uri, role, dexDisplayId)
            host.showMessage(if (res.startsWith("OK:")) context.getString(R.string.cfx_msg_imported, res.removePrefix("OK:")) else res.removePrefix("ERROR:"))
        }
    }

    val packImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        CursorFxEffectOverlay.requestImmediateVisibilityCheck()
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.stagePackImport(context, uris)
            if (res.startsWith("ERROR:")) host.showMessage(res.removePrefix("ERROR:"))
        }
    }

    val folderImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        CursorFxEffectOverlay.requestImmediateVisibilityCheck()
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.stageFolderImport(context, treeUri)
            if (res.startsWith("ERROR:")) host.showMessage(res.removePrefix("ERROR:"))
        }
    }

    val exportProfileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        CursorFxEffectOverlay.requestImmediateVisibilityCheck()
        val targetId = pendingExportProfileId
        pendingExportProfileId = null
        if (uri == null || targetId == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = CursorFxController.exportProfileZip(context, targetId, uri)
            host.showMessage(if (res.startsWith("OK:")) context.getString(R.string.cfx_msg_exported, res.removePrefix("OK:")) else res.removePrefix("ERROR:"))
        }
    }

    @Composable
    fun GeneralSettingsPane(modifier: Modifier = Modifier) {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.cfx_section_general),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        smartTooltip(stringResource(R.string.cfx_tip_quick_guide)) {
                            TextButton(onClick = { showQuickStart = true }) {
                                Text(stringResource(R.string.cfx_btn_quick_guide))
                            }
                        }
                    }

                    smartTooltip(stringResource(R.string.cfx_tip_enable_cursorfx)) {
                        SwitchRow(
                            label = stringResource(R.string.cfx_setting_enable_cursorfx),
                            checked = state.isActive || settings.enabled,
                            enabled = shizukuReady && !state.busy,
                        ) { turnOn ->
                            scope.launch { CursorFxController.setCursorFxEnabled(context, dexDisplayId, turnOn) }
                        }
                    }

                    smartTooltip(stringResource(R.string.cfx_tip_auto_apply_dex)) {
                        SwitchRow(
                            label = stringResource(R.string.cfx_setting_auto_apply_dex),
                            checked = settings.autoApplyOnDexConnect,
                        ) { auto ->
                            CursorFxController.updateSettings(context, dexDisplayId) { it.copy(autoApplyOnDexConnect = auto) }
                        }
                    }

                    HorizontalDivider()

                    if (cleanAppearance.sourceKind != CursorSourceKind.BUILTIN && !cleanAppearance.assetFile.isNullOrBlank()) {
                        InteractiveCursorPreviewCard(
                            context = context,
                            appearance = cleanAppearance,
                            targetDisplayDensityDpi = targetDexDensityDpi,
                            systemDarkTheme = systemDarkTheme,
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
                    }

                    StatusRow(stringResource(R.string.cfx_label_profile), profile.name)

                    if (!shizukuReady) {
                        Text(
                            text = stringResource(R.string.cfx_shizuku_required),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(onClick = { host.manageShizuku() }) { Text(stringResource(R.string.cfx_btn_manage_shizuku)) }
                    }

                    if (!overlayAllowed) {
                        Text(
                            text = stringResource(R.string.cfx_overlay_perm_needed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                                }
                            },
                        ) { Text(stringResource(R.string.cfx_btn_grant_overlay)) }
                    }

                    if (state.busy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if ((state.phase == CursorFxPhase.ERROR || state.phase == CursorFxPhase.BLOCKED) && state.lastDetail.isNotBlank()) {
                        Text(
                            text = state.lastDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }

    @Composable
    fun BrowserTabSection() {
        CursorFxBrowserTabContainer(
            activeTab = activeTab,
            systemDarkTheme = systemDarkTheme,
            tooltip = smartTooltip,
            onSelectTab = { activeTab = it },
        ) {
            when (activeTab) {
                CursorFxTab.THEMES -> ThemesSectionContent(
                    store = state.store,
                    shizukuReady = shizukuReady,
                    busy = state.busy,
                    tooltip = smartTooltip,
                    onApplyProfile = { id -> scope.launch { CursorFxController.applyProfile(context, dexDisplayId, timed15s = false, profileId = id) } },
                    onSetDefault = { id -> CursorFxController.setDefaultProfile(context, id, dexDisplayId) },
                    onRenameProfile = { p -> renameTargetProfile = p },
                    onDuplicateProfile = { id -> CursorFxController.duplicateProfile(context, id) },
                    onDeleteProfile = { id -> CursorFxController.deleteProfile(context, id, dexDisplayId) },
                    onExportProfile = { p ->
                        pendingExportProfileId = p.id
                        val safeName = p.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "cursor_theme" }
                        exportProfileLauncher.launch("$safeName.zip")
                    },
                    onImportZip = { packImportLauncher.launch(arrayOf("*/*")) },
                    onImportFolder = { folderImportLauncher.launch(null) },
                    onImportSingle = {
                        pendingSingleImportRole = CursorRole.NORMAL
                        singleCursorLauncher.launch(arrayOf("*/*"))
                    },
                )
                CursorFxTab.CURSOR -> CursorCustomizationContent(
                    context = context,
                    profile = profile,
                    selectedOverlaySizePreset = settings.overlaySizePreset,
                    isVi = isVi,
                    tooltip = smartTooltip,
                    onSelectOverlaySizePreset = { preset ->
                        CursorFxController.setOverlaySizePreset(context, dexDisplayId, preset)
                    },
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
                )
                CursorFxTab.EFFECTS -> EffectsSectionContent(
                    effect = effect,
                    effectivePointerSizePx = effectiveSizePx,
                    overlayAllowed = overlayAllowed,
                    systemDarkTheme = systemDarkTheme,
                    tooltip = smartTooltip,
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
            }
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
                        GeneralSettingsPane()
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        BrowserTabSection()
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
                GeneralSettingsPane()
                BrowserTabSection()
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
            effectiveSizePx = effectiveSizePx,
            targetDisplayDensityDpi = targetDexDensityDpi,
            systemDarkTheme = systemDarkTheme,
            onDismiss = { editHotspotSlot = null },
            onSave = { hx, hy ->
                editHotspotSlot = null
                CursorFxController.updateActiveProfile(context, dexDisplayId) { p ->
                    val updated = slot.copy(hotspotNormX = hx, hotspotNormY = hy)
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

    if (showQuickStart) {
        CursorFxQuickStartDialog(
            onDismiss = dismissQuickStart,
            onDone = dismissQuickStart,
        )
    }
}

/**
 * Modern browser-style horizontal tab container tailored for DexAdvanced:
 * - Three tabs always stay on a single horizontal row with soft modern rounded top corners.
 * - Active tab shares the exact background color of the content panel below and merges seamlessly
 *   with zero gap or horizontal divider across the active tab's span.
 * - Inactive tabs use a neutral muted surface slightly stepped down for clear hierarchy.
 * - No close/new-tab buttons, no detached pills/cards, no underline-only indicator.
 * - Automatically adapts to system Light/Dark theme.
 */
/**
 * Reusable tooltip wrapper for CursorFX 0.1.0 Stable:
 * - Reuses DexAdvanced's existing HoverTooltip lambda for mouse hover (respecting app settings,
 *   hover delay, auto-dismiss, focusable=false, and Light/Dark theme tokens).
 * - Adds lightweight, non-consuming touchscreen long-press support (never intercepts clicks or
 *   starts overlays/services/polling).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CursorFxTooltip(
    tip: String,
    hoverTooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    content: @Composable () -> Unit,
) {
    if (tip.isBlank()) {
        content()
        return
    }
    var touchPressing by remember { mutableStateOf(false) }
    var showTouchTip by remember { mutableStateOf(false) }
    val longPressMs = androidx.compose.ui.platform.LocalViewConfiguration.current.longPressTimeoutMillis

    LaunchedEffect(touchPressing, tip) {
        if (touchPressing) {
            delay(longPressMs)
            showTouchTip = true
        } else if (showTouchTip) {
            delay(1_800L)
            showTouchTip = false
        }
    }

    val positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider()
    hoverTooltip(tip) {
        Box(
            modifier = Modifier.pointerInput(tip) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val isTouch = event.changes.any { it.type == PointerType.Touch }
                        when (event.type) {
                            PointerEventType.Press -> if (isTouch) {
                                touchPressing = true
                            } else {
                                touchPressing = false
                                showTouchTip = false
                            }
                            PointerEventType.Release, PointerEventType.Exit -> {
                                touchPressing = false
                            }
                            PointerEventType.Move -> if (isTouch && event.changes.any {
                                val dx = it.position.x - it.previousPosition.x
                                val dy = it.position.y - it.previousPosition.y
                                (dx * dx + dy * dy) > 100f
                            }) {
                                touchPressing = false
                                showTouchTip = false
                            }
                        }
                    }
                }
            },
            propagateMinConstraints = true,
        ) {
            content()
            if (showTouchTip) {
                Popup(
                    popupPositionProvider = positionProvider,
                    properties = PopupProperties(
                        focusable = false,
                        dismissOnBackPress = false,
                        dismissOnClickOutside = true,
                    ),
                    onDismissRequest = {
                        touchPressing = false
                        showTouchTip = false
                    },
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
}

@Composable
private fun CursorFxBrowserTabContainer(
    activeTab: CursorFxTab,
    systemDarkTheme: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onSelectTab: (CursorFxTab) -> Unit,
    content: @Composable () -> Unit,
) {
    val tabs = CursorFxTab.entries
    val activeIndex = tabs.indexOf(activeTab).coerceAtLeast(0)
    val activeBg = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val inactiveBg = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surface
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val tabGap = 4.dp
    val tabTopRadius = 14.dp
    val panelRadius = 16.dp
    val strokeWidth = 1.dp

    Column(modifier = Modifier.fillMaxWidth()) {
        // Horizontal tab strip (always 1 row, 3 equal-width soft rounded tabs)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(tabGap),
            verticalAlignment = Alignment.Bottom,
        ) {
            tabs.forEachIndexed { index, tab ->
                val isSelected = index == activeIndex
                val label = when (tab) {
                    CursorFxTab.THEMES -> stringResource(R.string.cfx_tab_theme)
                    CursorFxTab.CURSOR -> stringResource(R.string.cfx_tab_cursor)
                    CursorFxTab.EFFECTS -> stringResource(R.string.cfx_tab_effects)
                }
                val tabTip = when (tab) {
                    CursorFxTab.THEMES -> stringResource(R.string.cfx_tip_tab_theme)
                    CursorFxTab.CURSOR -> stringResource(R.string.cfx_tip_tab_cursor)
                    CursorFxTab.EFFECTS -> stringResource(R.string.cfx_tip_tab_effects)
                }
                val shape = RoundedCornerShape(
                    topStart = tabTopRadius,
                    topEnd = tabTopRadius,
                    bottomStart = 0.dp,
                    bottomEnd = 0.dp,
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(top = if (isSelected) 0.dp else 4.dp),
                ) {
                    tooltip(tabTip) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .defaultMinSize(minHeight = if (isSelected) 46.dp else 42.dp)
                                .clip(shape)
                                .background(if (isSelected) activeBg else inactiveBg)
                                .drawWithContent {
                                    drawContent()
                                    val strokePx = strokeWidth.toPx()
                                    val half = strokePx * 0.5f
                                    val r = tabTopRadius.toPx().coerceAtMost(size.width * 0.4f).coerceAtMost(size.height * 0.8f)
                                    val strokeColor = if (isSelected) borderColor else borderColor.copy(alpha = 0.55f)
                                    val path = Path().apply {
                                        moveTo(half, size.height)
                                        lineTo(half, r + half)
                                        arcTo(
                                            rect = Rect(half, half, half + r * 2f, half + r * 2f),
                                            startAngleDegrees = 180f,
                                            sweepAngleDegrees = 90f,
                                            forceMoveTo = false,
                                        )
                                        lineTo(size.width - r - half, half)
                                        arcTo(
                                            rect = Rect(size.width - r * 2f - half, half, size.width - half, half + r * 2f),
                                            startAngleDegrees = 270f,
                                            sweepAngleDegrees = 90f,
                                            forceMoveTo = false,
                                        )
                                        lineTo(size.width - half, size.height)
                                    }
                                    drawPath(path = path, color = strokeColor, style = Stroke(width = strokePx))
                                }
                                .semantics { selected = isSelected }
                                .clickable(role = Role.Tab) { onSelectTab(tab) }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontSize = 12.5.sp,
                                    lineHeight = 15.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        // Seamless connected content panel sharing activeBg and skipping the top border under active tab
        val panelTopStart = if (activeIndex == 0) 0.dp else panelRadius
        val panelTopEnd = if (activeIndex == tabs.lastIndex) 0.dp else panelRadius
        val panelShape = RoundedCornerShape(
            topStart = panelTopStart,
            topEnd = panelTopEnd,
            bottomStart = panelRadius,
            bottomEnd = panelRadius,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    val strokePx = strokeWidth.toPx()
                    val half = strokePx * 0.5f
                    val gapPx = tabGap.toPx()
                    val tabW = (size.width - gapPx * (tabs.size - 1)) / tabs.size
                    val seamLeft = activeIndex * (tabW + gapPx)
                    val seamRight = seamLeft + tabW
                    // Bridge the 1px vertical transition between the active tab and content panel cleanly
                    drawRect(
                        color = activeBg,
                        topLeft = Offset(seamLeft + half, -strokePx),
                        size = Size((seamRight - seamLeft - strokePx).coerceAtLeast(0f), strokePx * 2.5f),
                    )
                }
                .clip(panelShape)
                .background(activeBg)
                .drawWithContent {
                    drawContent()
                    val strokePx = strokeWidth.toPx()
                    val half = strokePx * 0.5f
                    val gapPx = tabGap.toPx()
                    val tabW = (size.width - gapPx * (tabs.size - 1)) / tabs.size
                    val seamLeft = (activeIndex * (tabW + gapPx)).coerceIn(0f, size.width)
                    val seamRight = (seamLeft + tabW).coerceIn(seamLeft, size.width)
                    val rTL = panelTopStart.toPx()
                    val rTR = panelTopEnd.toPx()
                    val rB = panelRadius.toPx()

                    val borderPath = Path().apply {
                        // Start right after active tab seam and trace clockwise around right, bottom, left, and back to seamLeft
                        moveTo(seamRight - half, half)
                        if (rTR > 0f) {
                            lineTo(size.width - rTR - half, half)
                            arcTo(
                                rect = Rect(size.width - rTR * 2f - half, half, size.width - half, half + rTR * 2f),
                                startAngleDegrees = 270f,
                                sweepAngleDegrees = 90f,
                                forceMoveTo = false,
                            )
                        } else {
                            // Flush with rightmost tab's right edge
                            lineTo(size.width - half, half)
                        }
                        lineTo(size.width - half, size.height - rB - half)
                        arcTo(
                            rect = Rect(size.width - rB * 2f - half, size.height - rB * 2f - half, size.width - half, size.height - half),
                            startAngleDegrees = 0f,
                            sweepAngleDegrees = 90f,
                            forceMoveTo = false,
                        )
                        lineTo(rB + half, size.height - half)
                        arcTo(
                            rect = Rect(half, size.height - rB * 2f - half, half + rB * 2f, size.height - half),
                            startAngleDegrees = 90f,
                            sweepAngleDegrees = 90f,
                            forceMoveTo = false,
                        )
                        if (rTL > 0f) {
                            lineTo(half, rTL + half)
                            arcTo(
                                rect = Rect(half, half, half + rTL * 2f, half + rTL * 2f),
                                startAngleDegrees = 180f,
                                sweepAngleDegrees = 90f,
                                forceMoveTo = false,
                            )
                            lineTo(seamLeft + half, half)
                        } else {
                            // Flush with leftmost tab's left edge
                            lineTo(half, 0f)
                        }
                    }
                    drawPath(path = borderPath, color = borderColor, style = Stroke(width = strokePx))
                }
                .padding(14.dp),
        ) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    content()
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThemesSectionContent(
    store: CursorFxProfileStore.StoreSnapshot,
    shizukuReady: Boolean,
    busy: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onApplyProfile: (String) -> Unit,
    onSetDefault: (String) -> Unit,
    onRenameProfile: (CursorProfile) -> Unit,
    onDuplicateProfile: (String) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onExportProfile: (CursorProfile) -> Unit,
    onImportZip: () -> Unit,
    onImportFolder: () -> Unit,
    onImportSingle: () -> Unit,
) {
    val active = store.activeProfile()
    val importedProfiles = store.profiles.filter { p ->
        p.schemeSlots.isNotEmpty() || p.appearance.sourceKind != CursorSourceKind.BUILTIN
    }
    val itemSurface = MaterialTheme.colorScheme.surfaceContainer

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.cfx_section_profiles),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tooltip(stringResource(R.string.cfx_tip_import_zip)) {
                Button(onClick = onImportZip) { Text(stringResource(R.string.cfx_btn_import_windows_pack)) }
            }
            tooltip(stringResource(R.string.cfx_tip_import_folder)) {
                OutlinedButton(onClick = onImportFolder) { Text(stringResource(R.string.cfx_btn_import_folder)) }
            }
            tooltip(stringResource(R.string.cfx_tip_import_file)) {
                OutlinedButton(onClick = onImportSingle) { Text(stringResource(R.string.cfx_btn_import_file)) }
            }
        }

        if (importedProfiles.isEmpty()) {
            Text(
                text = stringResource(R.string.cfx_themes_empty_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            for (prof in importedProfiles) {
                val isSelected = prof.id == active.id
                val isDefault = prof.id == store.settings.defaultProfileId
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outlineVariant,
                            shape = RoundedCornerShape(12.dp),
                        ),
                    shape = RoundedCornerShape(12.dp),
                    color = itemSurface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                text = prof.name + if (isDefault) " ★" else "",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.cfx_profile_slots_count, prof.schemeSlots.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            tooltip(stringResource(R.string.cfx_tip_apply)) {
                                Button(onClick = { onApplyProfile(prof.id) }, enabled = shizukuReady && !busy) { Text(stringResource(R.string.cfx_btn_apply)) }
                            }
                            if (!isDefault) {
                                tooltip(stringResource(R.string.cfx_tip_set_default)) {
                                    TextButton(onClick = { onSetDefault(prof.id) }) { Text(stringResource(R.string.cfx_btn_set_default)) }
                                }
                            }
                            tooltip(stringResource(R.string.cfx_tip_rename)) {
                                TextButton(onClick = { onRenameProfile(prof) }) { Text(stringResource(R.string.cfx_btn_rename)) }
                            }
                            tooltip(stringResource(R.string.cfx_tip_duplicate)) {
                                TextButton(onClick = { onDuplicateProfile(prof.id) }) { Text(stringResource(R.string.cfx_btn_duplicate)) }
                            }
                            tooltip(stringResource(R.string.cfx_tip_export_zip)) {
                                TextButton(onClick = { onExportProfile(prof) }) { Text(stringResource(R.string.cfx_btn_export_zip)) }
                            }
                            if (store.profiles.size > 1) {
                                tooltip(stringResource(R.string.cfx_tip_delete)) {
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
    }
}

@Composable
private fun CursorCustomizationContent(
    context: android.content.Context,
    profile: CursorProfile,
    selectedOverlaySizePreset: OverlaySizePreset,
    isVi: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onSelectOverlaySizePreset: (OverlaySizePreset) -> Unit,
    onPickSlotFile: (CursorRole) -> Unit,
    onEditSlotHotspot: (SchemeSlotEntry) -> Unit,
    onMultiRoleApply: (SchemeSlotEntry) -> Unit,
    onRestoreRoleDefault: (CursorRole) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // DEV.6 Independent Overlay Cursor Size (Normal / Large only — zero slider, zero manual input)
        OverlaySizeSelectorSection(
            selected = selectedOverlaySizePreset,
            tooltip = tooltip,
            onSelect = onSelectOverlaySizePreset,
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

        Text(
            text = stringResource(R.string.cfx_section_scheme_slots, profile.name),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )

        for (role in CursorRole.entries) {
            val slot = profile.schemeSlots[role]
            RolePreviewRow(
                context = context,
                role = role,
                slot = slot,
                isVi = isVi,
                tooltip = tooltip,
                onPick = { onPickSlotFile(role) },
                onEditHotspot = { slot?.let(onEditSlotHotspot) },
                onMultiApply = { slot?.let(onMultiRoleApply) },
                onRestoreDefault = { onRestoreRoleDefault(role) },
            )
        }
    }
}

@Composable
private fun OverlaySizeSelectorSection(
    selected: OverlaySizePreset,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onSelect: (OverlaySizePreset) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.cfx_overlay_size_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val options = listOf(
                Triple(OverlaySizePreset.NORMAL, R.string.cfx_overlay_size_normal, R.string.cfx_tip_overlay_size_normal),
                Triple(OverlaySizePreset.LARGE, R.string.cfx_overlay_size_large, R.string.cfx_tip_overlay_size_large),
            )
            for ((preset, labelRes, tipRes) in options) {
                val isSelected = selected == preset
                val containerColor = if (isSelected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                }
                val borderColor = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                }
                val contentColor = if (isSelected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
                val arrowFill = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
                val arrowOutline = MaterialTheme.colorScheme.surface
                val arrowBoxSize = if (preset == OverlaySizePreset.LARGE) 30.dp else 18.dp
                Box(modifier = Modifier.weight(1f)) {
                    tooltip(stringResource(tipRes)) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .border(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    color = borderColor,
                                    shape = RoundedCornerShape(14.dp),
                                )
                                .clickable(role = Role.RadioButton) { onSelect(preset) }
                                .semantics { this.selected = isSelected },
                            shape = RoundedCornerShape(14.dp),
                            color = containerColor,
                            contentColor = contentColor,
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp, horizontal = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier.size(36.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(arrowBoxSize)
                                            .drawBehind {
                                                val sx = size.width / 24f
                                                val sy = size.height / 24f
                                                val path = Path().apply {
                                                    moveTo(4f * sx, 2f * sy)
                                                    lineTo(4f * sx, 19f * sy)
                                                    lineTo(9f * sx, 14.5f * sy)
                                                    lineTo(12.8f * sx, 22f * sy)
                                                    lineTo(15.6f * sx, 20.6f * sy)
                                                    lineTo(11.9f * sx, 13.4f * sy)
                                                    lineTo(18.5f * sx, 13.4f * sy)
                                                    close()
                                                }
                                                drawPath(path, color = arrowOutline, style = Stroke(width = 2.6f * sx))
                                                drawPath(path, color = arrowFill)
                                            },
                                    )
                                }
                                Text(
                                    text = stringResource(labelRes),
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = contentColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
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
    isVi: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onPick: () -> Unit,
    onEditHotspot: () -> Unit,
    onMultiApply: () -> Unit,
    onRestoreDefault: () -> Unit,
) {
    val thumb = remember(slot?.assetFile) {
        slot?.let { CursorFxProfileStore.decodeAssetStaticBitmap(context, it.assetFile, 48) }
    }
    val thumbImage = remember(thumb) { thumb?.asImageBitmap() }
    DisposableEffect(thumb) {
        onDispose { thumb?.let { if (!it.isRecycled) it.recycle() } }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (thumbImage != null) {
                    Image(
                        bitmap = thumbImage,
                        contentDescription = role.enLabel,
                        filterQuality = FilterQuality.Low,
                        contentScale = ContentScale.Inside,
                        modifier = Modifier.size(34.dp),
                    )
                } else {
                    Text(
                        text = "—",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (isVi) role.viLabel else role.enLabel,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (slot != null) {
                    val fSuffix = if (slot.frameCount > 1) " · ANI" else ""
                    Text(
                        text = "${slot.displayName.ifBlank { slot.assetFile }}$fSuffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.cfx_role_samsung_fallback),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            tooltip(stringResource(R.string.cfx_tip_pick_role_file)) {
                TextButton(onClick = onPick) { Text(stringResource(if (slot == null) R.string.cfx_btn_choose else R.string.cfx_btn_replace)) }
            }
            if (slot != null) {
                tooltip(stringResource(R.string.cfx_tip_hotspot)) {
                    TextButton(onClick = onEditHotspot) { Text(stringResource(R.string.cfx_btn_hotspot)) }
                }
                tooltip(stringResource(R.string.cfx_tip_apply_multi)) {
                    TextButton(onClick = onMultiApply) { Text(stringResource(R.string.cfx_btn_apply_multi)) }
                }
                tooltip(stringResource(R.string.cfx_tip_restore_role)) {
                    TextButton(onClick = onRestoreDefault) { Text(stringResource(R.string.cfx_btn_restore_role)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EffectsSectionContent(
    effect: MotionEffectConfig,
    effectivePointerSizePx: Int,
    overlayAllowed: Boolean,
    systemDarkTheme: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onUpdate: ((MotionEffectConfig) -> MotionEffectConfig) -> Unit,
    onOpenOverlaySettings: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.cfx_section_effects),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
        InteractiveEffectPreviewBox(
            config = effect,
            effectivePointerSizePx = effectivePointerSizePx,
            systemDarkTheme = systemDarkTheme,
        )

        if (!overlayAllowed) {
            Text(stringResource(R.string.cfx_overlay_perm_needed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = onOpenOverlaySettings) { Text(stringResource(R.string.cfx_btn_grant_overlay)) }
        }

        // Direct effect selection: selecting any effect applies immediately; NONE turns off effects cleanly.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (type in MotionEffectType.selectableEntries) {
                FilterChip(
                    selected = effect.type == type,
                    onClick = { onUpdate { it.withSelectedType(type) } },
                    label = { Text(effectTypeLabel(type)) },
                    colors = FilterChipDefaults.filterChipColors(
                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                )
            }
        }

        if (effect.type != MotionEffectType.NONE && effect.type != MotionEffectType.CLICK_HIGHLIGHT) {
            if (effect.type != MotionEffectType.RAINBOW) {
                HorizontalDivider()
                CursorFxColorPickerControl(
                    label = stringResource(R.string.cfx_label_effect_color),
                    selectedArgb = effect.colorArgb,
                    systemDarkTheme = systemDarkTheme,
                    tooltip = tooltip,
                    onSelect = { c -> onUpdate { it.copy(colorArgb = c) } },
                )
                HorizontalDivider()
            }
            LabeledSlider(stringResource(R.string.cfx_label_effect_size, effect.sizeDp.roundToInt()), effect.sizeDp, 6f..48f) { v -> onUpdate { it.copy(sizeDp = v) } }
            LabeledSlider(stringResource(R.string.cfx_label_effect_density, (effect.particleDensity * 100f).roundToInt()), effect.particleDensity, 0.2f..2.0f) { v -> onUpdate { it.copy(particleDensity = v) } }
            LabeledSlider(stringResource(R.string.cfx_label_effect_trail, effect.trailLength), effect.trailLength.toFloat(), 6f..40f) { v -> onUpdate { it.copy(trailLength = v.roundToInt()) } }
            LabeledSlider(stringResource(R.string.cfx_label_effect_lifetime, effect.lifetimeMs), effect.lifetimeMs.toFloat(), 200f..1500f) { v -> onUpdate { it.copy(lifetimeMs = v.roundToInt()) } }
            LabeledSlider(stringResource(R.string.cfx_label_opacity, (effect.opacity * 100f).roundToInt()), effect.opacity, 0.15f..1.0f) { v -> onUpdate { it.copy(opacity = v) } }
            LabeledSlider(stringResource(R.string.cfx_label_effect_speed, (effect.animationSpeed * 100f).roundToInt()), effect.animationSpeed, 0.4f..2.0f) { v -> onUpdate { it.copy(animationSpeed = v) } }
        }
    }
}

@Composable
private fun effectTypeLabel(type: MotionEffectType): String = when (type) {
    MotionEffectType.NONE, MotionEffectType.CLICK_HIGHLIGHT -> stringResource(R.string.cfx_effect_none)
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
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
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
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 12.dp))
        Text(text = value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
}
