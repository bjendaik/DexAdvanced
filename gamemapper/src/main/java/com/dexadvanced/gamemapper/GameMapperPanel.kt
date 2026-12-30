package com.dexadvanced.gamemapper

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private val CARD_BORDER_LIGHT = Color(0xFFCBD5E1)
private val CARD_BORDER_DARK = Color(0xFF3B4454)
private val CARD_CORNER = 12.dp
private val CARD_BORDER_WIDTH = 1.dp
private val CARD_PADDING = 18.dp
private val CARD_VERTICAL_SPACING = 14.dp
private val COLUMN_HORIZONTAL_SPACING = 24.dp
private val TWO_COLUMN_BREAKPOINT = 700.dp

@Composable
internal fun GameMapperPanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dark: Boolean = isSystemInDarkTheme(),
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    heading: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by GameMapperController.uiState.collectAsStateWithLifecycle()
    val iconVersion by GameMapperController.iconVersion.collectAsStateWithLifecycle()
    val cardBorder = if (dark) CARD_BORDER_DARK else CARD_BORDER_LIGHT

    LaunchedEffect(shizuku) {
        GameMapperController.ensureInitialized(context)
    }

    var showCreateProfile by remember { mutableStateOf(false) }
    var renamingProfile by remember { mutableStateOf<GameProfile?>(null) }
    var deletingProfile by remember { mutableStateOf<GameProfile?>(null) }
    var showGamePickerForControl by remember { mutableStateOf(false) }
    var editingShortcutKind by remember { mutableStateOf<ShortcutEditTarget?>(null) }
    var showShizukuDialog by remember { mutableStateOf(false) }
    var showOverlayDialog by remember { mutableStateOf(false) }

    val selectedProfile = state.selectedProfile
    val conflicts = remember(selectedProfile) {
        selectedProfile?.let { ShortcutValidator.findConflicts(it) }.orEmpty()
    }

    fun handleBlocked(reason: GameMapperController.ActionBlockedReason?) {
        when (reason) {
            null -> Unit
            GameMapperController.ActionBlockedReason.NoProfile ->
                host.showMessage(context.getString(R.string.gm_msg_create_profile_first))
            GameMapperController.ActionBlockedReason.NoGameSelected ->
                host.showMessage(context.getString(R.string.gm_msg_select_game_first))
            GameMapperController.ActionBlockedReason.ShizukuRequired ->
                showShizukuDialog = true
            GameMapperController.ActionBlockedReason.OverlayRequired ->
                showOverlayDialog = true
            GameMapperController.ActionBlockedReason.DisplayUnavailable ->
                host.showMessage(context.getString(R.string.gm_msg_display_unavailable))
            is GameMapperController.ActionBlockedReason.InputUnavailable ->
                host.showMessage(context.getString(R.string.gm_msg_input_unavailable, reason.detail))
            is GameMapperController.ActionBlockedReason.StartFailed ->
                host.showMessage(context.getString(R.string.gm_msg_start_failed, reason.detail))
        }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val horizontalPad = if (maxWidth >= 680.dp) 24.dp else 14.dp
        val isTwoColumn = maxWidth >= TWO_COLUMN_BREAKPOINT

        Column(
            modifier = Modifier
                .widthIn(max = 1120.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPad, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
        ) {
            heading()

            val profilesCard: @Composable (Modifier) -> Unit = { mod ->
                ProfilesCard(
                    modifier = mod,
                    profiles = state.store.profiles,
                    selectedProfileId = selectedProfile?.id,
                    iconVersion = iconVersion,
                    cardBorder = cardBorder,
                    tooltip = tooltip,
                    onSelectProfile = { GameMapperController.selectProfile(context, it) },
                    onCreateProfile = {
                        GameMapperController.refreshInstalledApps(context)
                        showCreateProfile = true
                    },
                    onRenameProfile = { renamingProfile = it },
                    onDeleteProfile = { deletingProfile = it },
                )
            }

            val controlsCard: @Composable (Modifier) -> Unit = { mod ->
                ControlsCard(
                    modifier = mod,
                    profile = selectedProfile,
                    liveDisplays = state.liveDisplays,
                    session = state.session,
                    iconVersion = iconVersion,
                    cardBorder = cardBorder,
                    tooltip = tooltip,
                    onOpenGamePicker = {
                        GameMapperController.refreshInstalledApps(context)
                        showGamePickerForControl = true
                    },
                    onSelectDisplay = { GameMapperController.setTargetDisplay(context, it) },
                    onToggleStartStop = {
                        scope.launch {
                            if (state.isSessionActive) {
                                GameMapperController.stopSession(context, "user_stopped")
                            } else {
                                handleBlocked(GameMapperController.startSession(context))
                            }
                        }
                    },
                    onEditMappings = {
                        scope.launch {
                            handleBlocked(GameMapperController.openMappingEditor(context))
                        }
                    },
                )
            }

            val settingsCard: @Composable (Modifier) -> Unit = { mod ->
                SettingsCard(
                    modifier = mod,
                    profile = selectedProfile,
                    capabilities = state.capabilities,
                    session = state.session,
                    cardBorder = cardBorder,
                    tooltip = tooltip,
                    onSensitivityChanged = { GameMapperController.setMouseSensitivity(context, it) },
                    onShowMappingsChanged = { GameMapperController.setShowKeyMappings(context, it) },
                    onLockCursorChanged = { GameMapperController.setLockCursorDuringGameplay(context, it) },
                )
            }

            val shortcutsCard: @Composable (Modifier) -> Unit = { mod ->
                ShortcutsCard(
                    modifier = mod,
                    profile = selectedProfile,
                    conflicts = conflicts,
                    cardBorder = cardBorder,
                    tooltip = tooltip,
                    onEditToggleShortcut = { editingShortcutKind = ShortcutEditTarget.TOGGLE },
                    onEditReleaseShortcut = { editingShortcutKind = ShortcutEditTarget.RELEASE_CURSOR },
                )
            }

            if (isTwoColumn) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(COLUMN_HORIZONTAL_SPACING),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(0.44f),
                        verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                    ) {
                        profilesCard(Modifier.fillMaxWidth())
                        shortcutsCard(Modifier.fillMaxWidth())
                    }
                    Column(
                        modifier = Modifier.weight(0.56f),
                        verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                    ) {
                        controlsCard(Modifier.fillMaxWidth())
                        settingsCard(Modifier.fillMaxWidth())
                    }
                }
            } else {
                // Phone layout: Profiles -> Controls -> Settings -> Shortcuts
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                ) {
                    profilesCard(Modifier.fillMaxWidth())
                    controlsCard(Modifier.fillMaxWidth())
                    settingsCard(Modifier.fillMaxWidth())
                    shortcutsCard(Modifier.fillMaxWidth())
                }
            }
        }
    }

    // ---- Dialogs ----

    if (showCreateProfile) {
        CreateProfileDialog(
            apps = state.installedApps,
            loadingApps = state.loadingApps,
            iconVersion = iconVersion,
            cardBorder = cardBorder,
            onDismiss = { showCreateProfile = false },
            onConfirm = { name, app ->
                GameMapperController.createProfile(context, name, app)
                showCreateProfile = false
            },
        )
    }

    renamingProfile?.let { target ->
        RenameProfileDialog(
            initialName = target.name,
            onDismiss = { renamingProfile = null },
            onConfirm = { newName ->
                GameMapperController.renameProfile(context, target.id, newName)
                renamingProfile = null
            },
        )
    }

    deletingProfile?.let { target ->
        DeleteProfileDialog(
            profileName = target.name,
            onDismiss = { deletingProfile = null },
            onConfirm = {
                GameMapperController.deleteProfile(context, target.id)
                deletingProfile = null
            },
        )
    }

    if (showGamePickerForControl && selectedProfile != null) {
        GamePickerDialog(
            apps = state.installedApps,
            loading = state.loadingApps,
            selectedPackage = selectedProfile.packageName,
            iconVersion = iconVersion,
            cardBorder = cardBorder,
            onDismiss = { showGamePickerForControl = false },
            onSelect = { chosen ->
                GameMapperController.setProfileGame(context, chosen)
                showGamePickerForControl = false
            },
        )
    }

    editingShortcutKind?.let { target ->
        val currentBinding = when (target) {
            ShortcutEditTarget.TOGGLE -> selectedProfile?.toggleShortcut ?: InputBindings.F8
            ShortcutEditTarget.RELEASE_CURSOR -> selectedProfile?.releaseCursorShortcut ?: InputBindings.F9
        }
        ShortcutCaptureDialog(
            title = stringResource(
                if (target == ShortcutEditTarget.TOGGLE) R.string.gm_shortcut_toggle else R.string.gm_release_cursor,
            ),
            currentBinding = currentBinding,
            cardBorder = cardBorder,
            onDismiss = { editingShortcutKind = null },
            onConfirm = { bound ->
                when (target) {
                    ShortcutEditTarget.TOGGLE -> GameMapperController.setToggleShortcut(context, bound)
                    ShortcutEditTarget.RELEASE_CURSOR -> GameMapperController.setReleaseCursorShortcut(context, bound)
                }
                editingShortcutKind = null
            },
        )
    }

    if (showShizukuDialog) {
        ShizukuPromptDialog(
            onDismiss = { showShizukuDialog = false },
            onManageShizuku = {
                showShizukuDialog = false
                host.manageShizuku()
            },
        )
    }

    if (showOverlayDialog) {
        OverlayPermissionDialog(
            onDismiss = { showOverlayDialog = false },
            onOpenSettings = {
                showOverlayDialog = false
                GameMapperController.openOverlayPermissionSettings(context)
            },
        )
    }
}

private enum class ShortcutEditTarget { TOGGLE, RELEASE_CURSOR }

@Composable
private fun ProfilesCard(
    modifier: Modifier,
    profiles: List<GameProfile>,
    selectedProfileId: String?,
    iconVersion: Int,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onSelectProfile: (String) -> Unit,
    onCreateProfile: () -> Unit,
    onRenameProfile: (GameProfile) -> Unit,
    onDeleteProfile: (GameProfile) -> Unit,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.gm_profiles),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            if (profiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.gm_profiles_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    profiles.forEach { profile ->
                        val selected = profile.id == selectedProfileId
                        val bg = if (selected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        } else {
                            Color.Transparent
                        }
                        val borderColor = if (selected) MaterialTheme.colorScheme.primary else cardBorder
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onSelectProfile(profile.id) },
                            shape = RoundedCornerShape(10.dp),
                            color = bg,
                            border = BorderStroke(1.dp, borderColor),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                RealAppIcon(
                                    packageName = profile.packageName,
                                    className = profile.activityClassName,
                                    iconVersion = iconVersion,
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = profile.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val gameLabel = profile.appLabel.ifBlank {
                                        stringResource(R.string.gm_no_game_selected)
                                    }
                                    Text(
                                        text = "$gameLabel · ${stringResource(R.string.gm_mapping_count, profile.controls.size)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                tooltip(stringResource(R.string.gm_rename_profile)) {
                                    IconButton(
                                        onClick = { onRenameProfile(profile) },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_gm_edit),
                                            contentDescription = stringResource(R.string.gm_rename_profile),
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                tooltip(stringResource(R.string.gm_delete_profile)) {
                                    IconButton(
                                        onClick = { onDeleteProfile(profile) },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_gm_delete),
                                            contentDescription = stringResource(R.string.gm_delete_profile),
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onCreateProfile,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, cardBorder),
            ) {
                Icon(
                    painterResource(R.drawable.ic_gm_add),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.gm_create_profile))
            }
        }
    }
}

@Composable
private fun ControlsCard(
    modifier: Modifier,
    profile: GameProfile?,
    liveDisplays: List<LiveDisplayInfo>,
    session: SessionRuntimeSnapshot,
    iconVersion: Int,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onOpenGamePicker: () -> Unit,
    onSelectDisplay: (TargetDisplayConfig) -> Unit,
    onToggleStartStop: () -> Unit,
    onEditMappings: () -> Unit,
) {
    var displayMenuExpanded by remember { mutableStateOf(false) }
    val running = session.phase.isRunning
    val activeDexLabel = stringResource(R.string.gm_display_dex_auto)

    val selectedDisplayText = remember(profile?.targetDisplay, liveDisplays, activeDexLabel) {
        val cfg = profile?.targetDisplay ?: TargetDisplayConfig.DEFAULT_ACTIVE_DEX
        val resolved = GameDisplayResolver.resolveTargetDisplay(cfg, liveDisplays)
        when {
            cfg.policy == TargetDisplayPolicy.ACTIVE_DEX -> {
                val d = resolved.display
                if (d != null) "$activeDexLabel (${d.widthPx}×${d.heightPx})" else activeDexLabel
            }
            resolved.display != null -> {
                val d = resolved.display
                "${d.name} (${d.widthPx}×${d.heightPx})"
            }
            cfg.displayName.isNotBlank() -> cfg.displayName
            else -> activeDexLabel
        }
    }

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.gm_controls),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (running) {
                    val statusRes = when (session.phase) {
                        SessionPhase.ACTIVE -> R.string.gm_status_active
                        SessionPhase.PAUSED_USER -> R.string.gm_status_paused_user
                        SessionPhase.PAUSED_FOCUS -> R.string.gm_status_paused_focus
                        SessionPhase.PAUSED_EDITING -> R.string.gm_status_paused_editing
                        SessionPhase.PAUSED_BOUNDS -> R.string.gm_status_paused_bounds
                        SessionPhase.PAUSED_INPUT -> R.string.gm_status_paused_input
                        else -> R.string.gm_status_active
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (session.phase == SessionPhase.ACTIVE) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                    ) {
                        Text(
                            text = stringResource(statusRes),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            // Row 1: Game dropdown selector
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.gm_game),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.widthIn(min = 108.dp),
                )
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = profile != null && !running) { onOpenGamePicker() },
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, cardBorder),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (profile != null && profile.packageName.isNotBlank()) {
                            RealAppIcon(
                                packageName = profile.packageName,
                                className = profile.activityClassName,
                                iconVersion = iconVersion,
                                sizeDp = 22,
                            )
                        }
                        Text(
                            text = profile?.appLabel?.ifBlank { stringResource(R.string.gm_select_game) }
                                ?: stringResource(R.string.gm_select_game),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text("▼", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            // Row 2: Target display dropdown selector
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.gm_target_display),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.widthIn(min = 108.dp),
                )
                Box(modifier = Modifier.weight(1f)) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = profile != null && !running) { displayMenuExpanded = true },
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        border = BorderStroke(1.dp, cardBorder),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_gm_display),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = selectedDisplayText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text("▼", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    DropdownMenu(
                        expanded = displayMenuExpanded,
                        onDismissRequest = { displayMenuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(activeDexLabel) },
                            onClick = {
                                displayMenuExpanded = false
                                onSelectDisplay(TargetDisplayConfig.DEFAULT_ACTIVE_DEX)
                            },
                        )
                        liveDisplays.forEach { d ->
                            val kindTag = when (d.kind) {
                                DisplayKind.WIRED_DEX -> stringResource(R.string.gm_display_kind_wired)
                                DisplayKind.WIRELESS_DEX -> stringResource(R.string.gm_display_kind_wireless)
                                DisplayKind.VIRTUAL -> stringResource(R.string.gm_display_kind_virtual)
                                DisplayKind.PHONE -> stringResource(R.string.gm_display_kind_phone)
                                DisplayKind.UNKNOWN -> ""
                            }
                            DropdownMenuItem(
                                text = {
                                    Text("${d.name} · ${d.widthPx}×${d.heightPx}${if (kindTag.isNotEmpty()) " ($kindTag)" else ""}")
                                },
                                onClick = {
                                    displayMenuExpanded = false
                                    onSelectDisplay(GameDisplayResolver.toConfig(d))
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(2.dp))

            // Two primary buttons on ONE row: Start/Stop & Edit mappings
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                tooltip(stringResource(if (running) R.string.gm_tip_stop else R.string.gm_tip_start)) {
                    Button(
                        onClick = onToggleStartStop,
                        enabled = profile != null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = if (running) {
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            painterResource(if (running) R.drawable.ic_gm_stop else R.drawable.ic_gm_play),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(if (running) R.string.gm_stop else R.string.gm_start),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                tooltip(stringResource(R.string.gm_tip_edit_mappings)) {
                    OutlinedButton(
                        onClick = onEditMappings,
                        enabled = profile != null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, cardBorder),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_gm_tune),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.gm_edit_mappings),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    modifier: Modifier,
    profile: GameProfile?,
    capabilities: GameMapperCapabilities,
    session: SessionRuntimeSnapshot,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onSensitivityChanged: (Float) -> Unit,
    onShowMappingsChanged: (Boolean) -> Unit,
    onLockCursorChanged: (Boolean) -> Unit,
) {
    val sensitivity = profile?.mouseSensitivity ?: GameMapperConstants.DEFAULT_MOUSE_SENSITIVITY
    val showMappings = profile?.showKeyMappings ?: true
    val lockCursor = profile?.lockCursorDuringGameplay ?: false
    val lockState = capabilities.cursorLockCapabilityState
    val lockConfigurable = capabilities.cursorLockConfigurable

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.gm_settings),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            // Mouse sensitivity (0.1x .. 3.0x, step 0.1x)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.gm_mouse_sensitivity),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = String.format(Locale.US, "%.1f×", sensitivity),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = sensitivity,
                    onValueChange = { raw ->
                        val snapped = (raw * 10f).roundToInt() / 10f
                        onSensitivityChanged(snapped)
                    },
                    enabled = profile != null,
                    valueRange = GameMapperConstants.MIN_MOUSE_SENSITIVITY..GameMapperConstants.MAX_MOUSE_SENSITIVITY,
                    steps = 28, // 0.1..3.0 in 0.1 increments (30 values -> 28 inner steps)
                )
            }

            HorizontalDivider(thickness = 1.dp, color = cardBorder.copy(alpha = 0.6f))

            // Show key mappings toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.gm_show_key_mappings),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                tooltip(stringResource(R.string.gm_tip_show_mappings)) {
                    Switch(
                        checked = showMappings,
                        onCheckedChange = onShowMappingsChanged,
                        enabled = profile != null,
                    )
                }
            }

            // Lock cursor during gameplay toggle (honestly capability-gated without false permanent unsupported)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.gm_lock_cursor),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val subtitleRes = when {
                        session.phase.isRunning && session.cursorReleasedByUser -> R.string.gm_cursor_released_paused
                        lockState == CursorLockCapabilityState.WAITING_SHIZUKU -> R.string.gm_cursor_lock_requires_shizuku
                        lockState == CursorLockCapabilityState.WAITING_MOUSE -> R.string.gm_cursor_lock_waiting_mouse
                        lockState == CursorLockCapabilityState.TRANSIENT_ERROR -> R.string.gm_cursor_lock_transient
                        lockState == CursorLockCapabilityState.CONFLICT_ACTIVE -> R.string.gm_cursor_lock_conflict
                        lockState == CursorLockCapabilityState.READY_HIDE_ONLY -> R.string.gm_cursor_lock_hide_only
                        lockState == CursorLockCapabilityState.UNSUPPORTED -> R.string.gm_cursor_lock_unsupported
                        else -> null
                    }
                    if (subtitleRes != null) {
                        Text(
                            text = stringResource(subtitleRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (session.phase.isRunning && session.cursorReleasedByUser) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                tooltip(stringResource(R.string.gm_tip_lock_cursor)) {
                    Switch(
                        checked = lockConfigurable && lockCursor,
                        onCheckedChange = onLockCursorChanged,
                        enabled = profile != null && lockConfigurable,
                    )
                }
            }
        }
    }
}

@Composable
private fun ShortcutsCard(
    modifier: Modifier,
    profile: GameProfile?,
    conflicts: List<ShortcutConflict>,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onEditToggleShortcut: () -> Unit,
    onEditReleaseShortcut: () -> Unit,
) {
    val toggleKey = profile?.toggleShortcut ?: InputBindings.F8
    val releaseKey = profile?.releaseCursorShortcut ?: InputBindings.F9

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.gm_shortcuts),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            ShortcutRow(
                label = stringResource(R.string.gm_shortcut_toggle),
                keyLabel = toggleKey.label,
                enabled = profile != null,
                cardBorder = cardBorder,
                tooltipText = stringResource(R.string.gm_tip_rebind_shortcut),
                tooltip = tooltip,
                onClick = onEditToggleShortcut,
            )

            ShortcutRow(
                label = stringResource(R.string.gm_release_cursor),
                keyLabel = releaseKey.label,
                enabled = profile != null,
                cardBorder = cardBorder,
                tooltipText = stringResource(R.string.gm_tip_rebind_shortcut),
                tooltip = tooltip,
                onClick = onEditReleaseShortcut,
            )

            if (conflicts.isNotEmpty()) {
                val keys = conflicts.map { it.binding.label }.distinct().joinToString(", ")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_gm_warning),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = stringResource(R.string.gm_shortcut_conflict_warning, keys),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun ShortcutRow(
    label: String,
    keyLabel: String,
    enabled: Boolean,
    cardBorder: Color,
    tooltipText: String,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        tooltip(tooltipText) {
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = enabled) { onClick() },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                border = BorderStroke(1.dp, cardBorder),
            ) {
                Text(
                    text = keyLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
internal fun RealAppIcon(
    packageName: String,
    className: String,
    iconVersion: Int,
    sizeDp: Int = 34,
) {
    val context = LocalContext.current
    val bmp = remember(packageName, className, iconVersion) {
        GameMapperController.cachedAppIcon(context, packageName, className)
    }
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(RoundedCornerShape(8.dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.ic_gamemapper),
                contentDescription = null,
                modifier = Modifier.size((sizeDp * 0.58f).dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
