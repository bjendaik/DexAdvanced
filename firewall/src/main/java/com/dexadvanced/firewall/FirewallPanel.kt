package com.dexadvanced.firewall

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.tutorialAnchor
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.launch
import java.util.Locale

private val CARD_BORDER_LIGHT = Color(0xFFCBD5E1)
private val CARD_BORDER_DARK = Color(0xFF3B4454)
private val CARD_CORNER = 12.dp
private val CARD_BORDER_WIDTH = 1.dp
private val CARD_PADDING = 18.dp
private val CARD_VERTICAL_SPACING = 14.dp
private val COLUMN_HORIZONTAL_SPACING = 24.dp
private val TWO_COLUMN_BREAKPOINT = 700.dp

private val COLOR_ALLOWED_LIGHT = Color(0xFF15803D)
private val COLOR_ALLOWED_DARK = Color(0xFF4ADE80)
private val COLOR_BLOCKED_LIGHT = Color(0xFFB91C1C)
private val COLOR_BLOCKED_DARK = Color(0xFFF87171)
private val COLOR_WARN_LIGHT = Color(0xFFB45309)
private val COLOR_WARN_DARK = Color(0xFFFBBF24)

@Composable
internal fun FirewallPanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dark: Boolean = isSystemInDarkTheme(),
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    heading: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by FirewallController.uiState.collectAsStateWithLifecycle()
    val cardBorder = if (dark) CARD_BORDER_DARK else CARD_BORDER_LIGHT

    var showRestoreConfirm by remember { mutableStateOf(false) }
    var showProfilesDialog by remember { mutableStateOf(false) }
    var editingProfileApps by remember { mutableStateOf<FirewallProfile?>(null) }
    var showRoutinesDialog by remember { mutableStateOf(false) }
    var durationTargetApp by remember { mutableStateOf<FirewallAppEntry?>(null) }

    LaunchedEffect(shizuku) {
        FirewallController.ensureInitialized(context)
        FirewallController.refreshAsync(context)
    }

    val controlsEnabled = state.probe.supportState.controlsEnabled && !state.store.corrupted && !state.isBusy
    val blockedCount = state.blockedCount
    val allowedCount = state.apps.count { it.networkState == NetworkAccessState.ALLOWED }
    val isVietnamese = remember(context) {
        context.resources.configuration.locales[0]?.language == "vi"
    }

    val filteredApps = remember(state.apps, state.searchQuery, state.filter) {
        val q = state.searchQuery.trim().lowercase(Locale.ROOT)
        state.apps.filter { app ->
            val matchesFilter = when (state.filter) {
                FirewallAppFilter.ALL -> true
                FirewallAppFilter.BLOCKED -> app.networkState == NetworkAccessState.BLOCKED
                FirewallAppFilter.ALLOWED -> app.networkState == NetworkAccessState.ALLOWED
            }
            val matchesQuery = q.isEmpty() ||
                app.label.lowercase(Locale.ROOT).contains(q) ||
                app.packageName.lowercase(Locale.ROOT).contains(q)
            matchesFilter && matchesQuery
        }
    }

    fun handleToggle(app: FirewallAppEntry, wantBlocked: Boolean) {
        scope.launch {
            val res = FirewallController.toggleApp(context, app.packageName, wantBlocked)
            val msg = when {
                res.success && wantBlocked -> context.getString(R.string.fw_msg_blocked_ok, app.label)
                res.success && !wantBlocked -> context.getString(R.string.fw_msg_allowed_ok, app.label)
                res.detail.startsWith("kept_by_profile:") ->
                    context.getString(R.string.fw_msg_kept_by_profile, app.label, res.detail.removePrefix("kept_by_profile:"))
                else -> context.getString(R.string.fw_msg_action_failed, res.detail)
            }
            host.showMessage(msg)
        }
    }

    if (showRestoreConfirm) {
        AlertDialog(
            onDismissRequest = { showRestoreConfirm = false },
            title = { Text(stringResource(R.string.fw_restore_dialog_title)) },
            text = { Text(stringResource(R.string.fw_restore_dialog_body, state.ownedRuleCount)) },
            confirmButton = {
                Button(onClick = {
                    showRestoreConfirm = false
                    scope.launch {
                        val outcome = FirewallController.restoreAllOwnedRules(context)
                        val msg = when {
                            outcome.restoredCount == 0 && outcome.failedCount == 0 ->
                                context.getString(R.string.fw_msg_restore_empty)
                            outcome.success ->
                                context.getString(R.string.fw_msg_restore_ok, outcome.restoredCount)
                            else ->
                                context.getString(
                                    R.string.fw_msg_restore_partial,
                                    outcome.restoredCount,
                                    outcome.failedCount,
                                    outcome.message,
                                )
                        }
                        host.showMessage(msg)
                    }
                }) {
                    Text(stringResource(R.string.fw_action_confirm_restore))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreConfirm = false }) {
                    Text(stringResource(R.string.fw_action_cancel))
                }
            },
        )
    }

    durationTargetApp?.let { target ->
        DurationPickerDialog(
            app = target,
            isActiveTempBlock = target.uid in state.store.tempBlocks.keys,
            onDismiss = { durationTargetApp = null },
            onApplyDuration = { mins ->
                durationTargetApp = null
                scope.launch {
                    val res = FirewallController.applyBlockWithDuration(context, target.packageName, mins)
                    val msg = if (res.success) {
                        if (mins != null) context.getString(R.string.fw_msg_temp_blocked_ok, target.label, mins)
                        else context.getString(R.string.fw_msg_blocked_ok, target.label)
                    } else {
                        context.getString(R.string.fw_msg_action_failed, res.detail)
                    }
                    host.showMessage(msg)
                }
            },
            onUnblockNow = {
                durationTargetApp = null
                handleToggle(target, false)
            },
        )
    }

    if (showProfilesDialog) {
        ProfilesManagerDialog(
            store = state.store,
            onDismiss = { showProfilesDialog = false },
            onCreate = { name ->
                val res = FirewallController.createProfile(context, name, emptySet())
                res.onSuccess { p ->
                    host.showMessage(context.getString(R.string.fw_msg_profile_created, p.name))
                }.onFailure { err ->
                    host.showMessage(context.getString(R.string.fw_msg_action_failed, err.message ?: "error"))
                }
            },
            onRename = { id, name ->
                FirewallController.renameProfile(context, id, name)
            },
            onEditApps = { profile ->
                showProfilesDialog = false
                editingProfileApps = profile
            },
            onDuplicate = { id ->
                FirewallController.duplicateProfile(context, id)
            },
            onDelete = { id ->
                scope.launch {
                    val out = FirewallController.deleteProfile(context, id)
                    host.showMessage(
                        if (out.success) context.getString(R.string.fw_msg_profile_deleted)
                        else context.getString(R.string.fw_msg_profile_partial, out.added, out.removed, out.failed),
                    )
                }
            },
            onApply = { id ->
                scope.launch {
                    val out = FirewallController.applyProfile(context, id)
                    host.showMessage(
                        if (out.success) context.getString(R.string.fw_msg_profile_applied, out.added, out.removed)
                        else context.getString(R.string.fw_msg_profile_partial, out.added, out.removed, out.failed),
                    )
                }
            },
        )
    }

    editingProfileApps?.let { profile ->
        ProfileAppPickerDialog(
            profile = profile,
            apps = state.apps,
            onDismiss = { editingProfileApps = null },
            onSave = { pkgs ->
                editingProfileApps = null
                scope.launch {
                    val out = FirewallController.updateProfileApps(context, profile.id, pkgs)
                    host.showMessage(
                        if (out.success) context.getString(R.string.fw_msg_profile_saved, profile.name)
                        else context.getString(R.string.fw_msg_profile_partial, out.added, out.removed, out.failed),
                    )
                }
            },
        )
    }

    if (showRoutinesDialog) {
        ModesRoutinesDialog(
            state = state,
            onDismiss = { showRoutinesDialog = false },
            onUpdateConfig = { updater -> FirewallController.updateRoutineConfig(context, updater) },
        )
    }

    state.pendingRoutineConfirmation?.let { pending ->
        RoutineConfirmationDialog(
            pending = pending,
            store = state.store,
            onConfirm = {
                scope.launch {
                    val res = FirewallController.confirmPendingRoutine(context)
                    host.showMessage(res)
                }
            },
            onDismiss = { FirewallController.dismissPendingRoutine() },
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        val isWide = maxWidth >= TWO_COLUMN_BREAKPOINT
        val horizontalPadding = if (maxWidth >= 680.dp) 32.dp else 18.dp
        Column(
            modifier = Modifier
                .widthIn(max = 1050.dp)
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
        ) {
            heading()

            CompactStatusCard(
                state = state,
                shizuku = shizuku,
                dark = dark,
                borderColor = cardBorder,
                onRefresh = { FirewallController.refreshAsync(context) },
                onRestoreAll = { showRestoreConfirm = true },
                onManageShizuku = { host.manageShizuku() },
                onApplyProfile = { id ->
                    scope.launch {
                        val out = FirewallController.applyProfile(context, id)
                        host.showMessage(
                            if (out.success) context.getString(R.string.fw_msg_profile_applied, out.added, out.removed)
                            else context.getString(R.string.fw_msg_profile_partial, out.added, out.removed, out.failed),
                        )
                    }
                },
                onOpenProfilesManager = { showProfilesDialog = true },
                onOpenModesRoutines = { showRoutinesDialog = true },
            )

            // Primary apps card: search, filters, and per-app switches with temp-block timer button.
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(CARD_CORNER),
                border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(CARD_PADDING),
                    verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                ) {
                    if (isWide) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(COLUMN_HORIZONTAL_SPACING),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SearchField(
                                query = state.searchQuery,
                                onQueryChange = FirewallController::updateSearchQuery,
                                modifier = Modifier
                                    .weight(1f)
                                    .tutorialAnchor(FirewallTutorial.ANCHOR_SEARCH),
                            )
                            FilterChipsRow(
                                activeFilter = state.filter,
                                totalCount = state.apps.size,
                                blockedCount = blockedCount,
                                allowedCount = allowedCount,
                                onSelect = FirewallController::updateFilter,
                                modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_FILTERS),
                            )
                        }
                    } else {
                        SearchField(
                            query = state.searchQuery,
                            onQueryChange = FirewallController::updateSearchQuery,
                            modifier = Modifier
                                .fillMaxWidth()
                                .tutorialAnchor(FirewallTutorial.ANCHOR_SEARCH),
                        )
                        FilterChipsRow(
                            activeFilter = state.filter,
                            totalCount = state.apps.size,
                            blockedCount = blockedCount,
                            allowedCount = allowedCount,
                            onSelect = FirewallController::updateFilter,
                            modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_FILTERS),
                        )
                    }

                    HorizontalDivider(color = cardBorder.copy(alpha = 0.6f))

                    if (state.apps.isEmpty() && state.isBusy) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .tutorialAnchor(FirewallTutorial.ANCHOR_APP_STATE)
                                .tutorialAnchor(FirewallTutorial.ANCHOR_TEMP_BLOCK)
                                .tutorialAnchor(FirewallTutorial.ANCHOR_APP_TOGGLE)
                                .padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(
                                stringResource(R.string.fw_apps_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else if (filteredApps.isEmpty()) {
                        Text(
                            text = stringResource(R.string.fw_apps_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .tutorialAnchor(FirewallTutorial.ANCHOR_APP_STATE)
                                .tutorialAnchor(FirewallTutorial.ANCHOR_TEMP_BLOCK)
                                .tutorialAnchor(FirewallTutorial.ANCHOR_APP_TOGGLE)
                                .padding(vertical = 12.dp),
                        )
                    } else if (isWide) {
                        val tourTempTargetPkg = filteredApps.firstOrNull { !it.isProtected }?.packageName
                        Column(verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING)) {
                            filteredApps.chunked(2).forEachIndexed { rowIdx, pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(COLUMN_HORIZONTAL_SPACING),
                                ) {
                                    pair.forEachIndexed { colIdx, app ->
                                        val isRowBusy = state.busyPackage == app.packageName
                                        val switchEnabled = controlsEnabled && !app.isProtected && !isRowBusy
                                        Box(Modifier.weight(1f)) {
                                            AppRuleRow(
                                                app = app,
                                                dark = dark,
                                                borderColor = cardBorder,
                                                isVietnamese = isVietnamese,
                                                switchEnabled = switchEnabled,
                                                isBusy = isRowBusy,
                                                isTourTarget = rowIdx == 0 && colIdx == 0,
                                                isTempTourTarget = app.packageName == tourTempTargetPkg,
                                                onOpenTimer = { durationTargetApp = app },
                                                onToggle = { wantBlocked -> handleToggle(app, wantBlocked) },
                                            )
                                        }
                                    }
                                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    } else {
                        val tourTempTargetPkg = filteredApps.firstOrNull { !it.isProtected }?.packageName
                        Column(verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING)) {
                            filteredApps.forEachIndexed { index, app ->
                                val isRowBusy = state.busyPackage == app.packageName
                                val switchEnabled = controlsEnabled && !app.isProtected && !isRowBusy
                                AppRuleRow(
                                    app = app,
                                    dark = dark,
                                    borderColor = cardBorder,
                                    isVietnamese = isVietnamese,
                                    switchEnabled = switchEnabled,
                                    isBusy = isRowBusy,
                                    isTourTarget = index == 0,
                                    isTempTourTarget = app.packageName == tourTempTargetPkg,
                                    onOpenTimer = { durationTargetApp = app },
                                    onToggle = { wantBlocked -> handleToggle(app, wantBlocked) },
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
private fun CompactStatusCard(
    state: FirewallUiState,
    shizuku: ShizukuStatus,
    dark: Boolean,
    borderColor: Color,
    onRefresh: () -> Unit,
    onRestoreAll: () -> Unit,
    onManageShizuku: () -> Unit,
    onApplyProfile: (String?) -> Unit,
    onOpenProfilesManager: () -> Unit,
    onOpenModesRoutines: () -> Unit,
) {
    val probe = state.probe
    val okColor = if (dark) COLOR_ALLOWED_DARK else COLOR_ALLOWED_LIGHT
    val errColor = if (dark) COLOR_BLOCKED_DARK else COLOR_BLOCKED_LIGHT
    val warnColor = if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT
    var profileMenuExpanded by remember { mutableStateOf(false) }

    val isReady = probe.supportState == FirewallSupportState.READY && !state.store.corrupted
    val statusColor = when {
        state.store.pausedByRoutine -> warnColor
        isReady -> okColor
        probe.supportState == FirewallSupportState.PROBING -> MaterialTheme.colorScheme.primary
        else -> warnColor
    }
    val statusLabel = when {
        state.store.corrupted -> stringResource(R.string.fw_overview_unavailable)
        state.store.pausedByRoutine -> stringResource(R.string.fw_state_paused)
        probe.supportState == FirewallSupportState.READY -> stringResource(R.string.fw_overview_ready)
        probe.supportState == FirewallSupportState.PROBING -> "…"
        else -> stringResource(R.string.fw_overview_unavailable)
    }

    val errorWarningText: String? = when {
        state.store.corrupted -> stringResource(R.string.fw_notice_corrupted_journal)
        probe.supportState == FirewallSupportState.READY || probe.supportState == FirewallSupportState.PROBING -> null
        probe.supportState == FirewallSupportState.SHIZUKU_DISCONNECTED ->
            stringResource(R.string.fw_support_shizuku_disconnected)
        probe.supportState == FirewallSupportState.SHIZUKU_PERMISSION_NEEDED ->
            stringResource(R.string.fw_support_shizuku_permission)
        probe.supportState == FirewallSupportState.SHIZUKU_UNSUPPORTED_VERSION ->
            stringResource(R.string.fw_support_shizuku_version)
        probe.supportState == FirewallSupportState.SHIZUKU_UNSUPPORTED_UID ->
            stringResource(R.string.fw_support_shizuku_uid)
        probe.supportState == FirewallSupportState.SHIZUKU_UNAVAILABLE ->
            stringResource(R.string.fw_support_shizuku_unavailable)
        probe.supportState == FirewallSupportState.SERVICE_BIND_FAILED ->
            stringResource(R.string.fw_support_bind_failed, probe.detail)
        probe.supportState == FirewallSupportState.COMMANDS_UNSUPPORTED ->
            stringResource(R.string.fw_support_commands_unsupported)
        probe.supportState == FirewallSupportState.CHAIN_STATE_UNREADABLE ->
            stringResource(R.string.fw_support_chain_unreadable)
        probe.supportState == FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE ->
            stringResource(R.string.fw_support_tc_unreadable)
        probe.supportState == FirewallSupportState.FOREIGN_RULES_CONFLICT ->
            stringResource(R.string.fw_support_foreign_conflict, probe.foreignBlockedUids.size)
        else -> null
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, borderColor),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tutorialAnchor(FirewallTutorial.ANCHOR_STATUS),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    StatePill(
                        text = statusLabel,
                        color = statusColor,
                        background = statusColor.copy(alpha = 0.14f),
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    Text(
                        text = stringResource(R.string.fw_status_blocked_summary, state.blockedCount),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    if (state.isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(16.dp)
                                .align(Alignment.CenterVertically),
                            strokeWidth = 2.dp,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box {
                        OutlinedButton(
                            onClick = { profileMenuExpanded = true },
                            modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_PROFILE),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_fw_profile),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = state.store.activeProfile?.name ?: stringResource(R.string.fw_profile_default),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DropdownMenu(
                            expanded = profileMenuExpanded,
                            onDismissRequest = { profileMenuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(R.string.fw_profile_default),
                                        fontWeight = if (state.store.activeProfileId == null) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                onClick = {
                                    profileMenuExpanded = false
                                    onApplyProfile(null)
                                },
                            )
                            state.store.profiles.forEach { profile ->
                                val active = profile.id == state.store.activeProfileId
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = profile.name,
                                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    onClick = {
                                        profileMenuExpanded = false
                                        onApplyProfile(profile.id)
                                    },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.fw_profile_manager_title)) },
                                onClick = {
                                    profileMenuExpanded = false
                                    onOpenProfilesManager()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.fw_routines_title)) },
                                onClick = {
                                    profileMenuExpanded = false
                                    onOpenModesRoutines()
                                },
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onRefresh,
                        enabled = !state.isBusy,
                        modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_REFRESH),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_fw_refresh),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.fw_action_refresh))
                    }
                    Button(
                        onClick = onRestoreAll,
                        enabled = !state.isBusy && (
                            state.ownedRuleCount > 0 ||
                                state.store.moduleActivatedChain3 ||
                                state.tempBlockCount > 0 ||
                                state.store.activeProfileId != null
                            ),
                        modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_RESTORE),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_fw_restore),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.fw_action_restore_all))
                    }
                }
            }

            if (errorWarningText != null) {
                WarningBanner(
                    text = errorWarningText,
                    color = if (state.store.corrupted) errColor else warnColor,
                    actionLabel = if (shizuku != ShizukuStatus.READY) stringResource(R.string.fw_action_manage_shizuku) else null,
                    onAction = if (shizuku != ShizukuStatus.READY) onManageShizuku else null,
                )
            }
            if (state.pendingTempRestoreCount > 0) {
                WarningBanner(
                    text = stringResource(R.string.fw_notice_temp_pending_restore, state.pendingTempRestoreCount),
                    color = warnColor,
                )
            }
            if (state.bootResetDetected) {
                WarningBanner(text = stringResource(R.string.fw_notice_boot_reset), color = warnColor)
            }
            if (probe.foreignBlockedUids.isNotEmpty() && probe.chain3Enabled == true) {
                WarningBanner(
                    text = stringResource(R.string.fw_notice_foreign_active, probe.foreignBlockedUids.size),
                    color = warnColor,
                )
            }
        }
    }
}

@Composable
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier,
        singleLine = true,
        placeholder = { Text(stringResource(R.string.fw_search_hint)) },
        leadingIcon = {
            Icon(
                painter = painterResource(R.drawable.ic_fw_search),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        painter = painterResource(R.drawable.ic_fw_close),
                        contentDescription = stringResource(R.string.fw_cd_clear_search),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterChipsRow(
    activeFilter: FirewallAppFilter,
    totalCount: Int,
    blockedCount: Int,
    allowedCount: Int,
    onSelect: (FirewallAppFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FilterChip(
            selected = activeFilter == FirewallAppFilter.ALL,
            onClick = { onSelect(FirewallAppFilter.ALL) },
            label = { Text(stringResource(R.string.fw_filter_all, totalCount)) },
        )
        FilterChip(
            selected = activeFilter == FirewallAppFilter.BLOCKED,
            onClick = { onSelect(FirewallAppFilter.BLOCKED) },
            label = { Text(stringResource(R.string.fw_filter_blocked, blockedCount)) },
        )
        FilterChip(
            selected = activeFilter == FirewallAppFilter.ALLOWED,
            onClick = { onSelect(FirewallAppFilter.ALLOWED) },
            label = { Text(stringResource(R.string.fw_filter_allowed, allowedCount)) },
        )
    }
}

@Composable
private fun AppRuleRow(
    app: FirewallAppEntry,
    dark: Boolean,
    borderColor: Color,
    isVietnamese: Boolean,
    switchEnabled: Boolean,
    isBusy: Boolean,
    isTourTarget: Boolean,
    isTempTourTarget: Boolean,
    onOpenTimer: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var iconBitmap by remember(app.packageName) {
        mutableStateOf<ImageBitmap?>(FirewallController.cachedIcon(app.packageName))
    }
    LaunchedEffect(app.packageName, app.userId) {
        if (iconBitmap == null) {
            iconBitmap = FirewallController.loadIconIfNeeded(context, app.packageName, app.userId)
        }
    }

    val stateColor = when (app.networkState) {
        NetworkAccessState.ALLOWED -> if (dark) COLOR_ALLOWED_DARK else COLOR_ALLOWED_LIGHT
        NetworkAccessState.BLOCKED -> if (dark) COLOR_BLOCKED_DARK else COLOR_BLOCKED_LIGHT
        NetworkAccessState.UNVERIFIED -> if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT
    }
    val stateText = when (app.networkState) {
        NetworkAccessState.ALLOWED -> stringResource(R.string.fw_state_allowed)
        NetworkAccessState.BLOCKED -> stringResource(R.string.fw_state_blocked)
        NetworkAccessState.UNVERIFIED -> stringResource(R.string.fw_state_unverified)
    }

    val protectionLabel = when (app.protectionReason) {
        ProtectionReason.NONE -> null
        ProtectionReason.SELF -> stringResource(R.string.fw_protect_self)
        ProtectionReason.SHIZUKU -> stringResource(R.string.fw_protect_shizuku)
        ProtectionReason.SYSTEM_UID -> stringResource(R.string.fw_protect_system_uid, app.uid)
        ProtectionReason.CRITICAL_PACKAGE -> stringResource(R.string.fw_protect_critical)
        ProtectionReason.PERSISTENT_APP -> stringResource(R.string.fw_protect_persistent)
        ProtectionReason.SHARED_UID -> {
            val others = app.sharedUidPackages.filter { it != app.packageName }.take(2).joinToString(", ")
            stringResource(R.string.fw_protect_shared_uid, others.ifEmpty { "UID ${app.uid}" })
        }
        ProtectionReason.MULTI_USER_AMBIGUOUS -> stringResource(R.string.fw_protect_multi_user)
        ProtectionReason.NO_INTERNET_PERMISSION -> stringResource(R.string.fw_protect_no_internet)
        ProtectionReason.FOREIGN_RULE -> stringResource(R.string.fw_protect_foreign)
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor.copy(alpha = 0.75f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (iconBitmap != null) {
                Image(
                    bitmap = iconBitmap!!,
                    contentDescription = null,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            if (app.isProtected) R.drawable.ic_fw_lock else R.drawable.ic_firewall,
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                // Compact remaining countdown line for temporary blocks.
                if (app.tempBlockPendingRestore) {
                    Text(
                        text = stringResource(R.string.fw_temp_pending_restore),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT,
                        fontWeight = FontWeight.Medium,
                    )
                } else if (app.tempBlockRemainingMs != null) {
                    Text(
                        text = stringResource(
                            R.string.fw_temp_remaining,
                            FirewallRulePolicy.formatRemainingCompact(app.tempBlockRemainingMs, isVietnamese),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }

                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    StatePill(
                        text = stateText,
                        color = stateColor,
                        background = stateColor.copy(alpha = 0.14f),
                        modifier = if (isTourTarget) Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_APP_STATE) else Modifier,
                    )
                    if (RuleSource.TEMPORARY in app.sources) {
                        StatePill(
                            text = stringResource(R.string.fw_source_temp),
                            color = MaterialTheme.colorScheme.primary,
                            background = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                        )
                    }
                    if (RuleSource.PROFILE in app.sources || RuleSource.AUTOMATION in app.sources) {
                        StatePill(
                            text = stringResource(
                                if (RuleSource.AUTOMATION in app.sources) R.string.fw_source_routine
                                else R.string.fw_source_profile,
                            ),
                            color = MaterialTheme.colorScheme.secondary,
                            background = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                        )
                    }
                    if (RuleSource.MANUAL in app.sources && app.managedByModule) {
                        StatePill(
                            text = stringResource(R.string.fw_source_manual),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            background = MaterialTheme.colorScheme.surfaceVariant,
                        )
                    }
                    if (app.foreignRule) {
                        StatePill(
                            text = stringResource(R.string.fw_badge_foreign),
                            color = if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT,
                            background = (if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT).copy(alpha = 0.14f),
                        )
                    }
                    if (app.isSystemApp) {
                        StatePill(
                            text = stringResource(R.string.fw_badge_system),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            background = MaterialTheme.colorScheme.surfaceVariant,
                        )
                    }
                    when (app.userBadge) {
                        UserProfileBadge.WORK_PROFILE -> StatePill(
                            text = stringResource(R.string.fw_badge_work),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            background = MaterialTheme.colorScheme.surfaceVariant,
                        )
                        UserProfileBadge.SECURE_FOLDER -> StatePill(
                            text = stringResource(R.string.fw_badge_secure_folder),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            background = MaterialTheme.colorScheme.surfaceVariant,
                        )
                        UserProfileBadge.CLONE_OR_SECONDARY -> StatePill(
                            text = stringResource(R.string.fw_badge_secondary, app.userId),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            background = MaterialTheme.colorScheme.surfaceVariant,
                        )
                        UserProfileBadge.PRIMARY -> Unit
                    }
                }

                if (protectionLabel != null) {
                    Text(
                        text = protectionLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (app.lastError.isNotEmpty()) {
                    Text(
                        text = app.lastError,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (dark) COLOR_BLOCKED_DARK else COLOR_BLOCKED_LIGHT,
                    )
                }
            }

            if (isBusy) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!app.isProtected) {
                        IconButton(
                            onClick = onOpenTimer,
                            enabled = switchEnabled,
                            modifier = (if (isTempTourTarget) Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_TEMP_BLOCK) else Modifier)
                                .size(36.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_fw_timer),
                                contentDescription = stringResource(R.string.fw_cd_temp_block),
                                tint = if (RuleSource.TEMPORARY in app.sources) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    Switch(
                        checked = app.networkState == NetworkAccessState.BLOCKED,
                        onCheckedChange = onToggle,
                        enabled = switchEnabled,
                        modifier = if (isTourTarget) Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_APP_TOGGLE) else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun WarningBanner(
    text: String,
    color: Color,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = color.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_fw_warning),
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (actionLabel != null && onAction != null) {
                OutlinedButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
private fun StatePill(text: String, color: Color, background: Color, modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = background,
        modifier = modifier,
    ) {
        Text(
            text = text,
            color = color,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
