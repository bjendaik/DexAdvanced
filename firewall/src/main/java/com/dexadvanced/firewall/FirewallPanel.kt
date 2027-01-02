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
import androidx.compose.foundation.layout.height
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
import java.text.SimpleDateFormat
import java.util.Date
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

    LaunchedEffect(shizuku) {
        FirewallController.ensureInitialized(context)
        FirewallController.refreshAsync(context)
    }

    val controlsEnabled = state.probe.supportState.controlsEnabled && !state.store.corrupted && !state.isBusy

    val blockedCount = state.blockedCount
    val allowedCount = state.apps.count { it.networkState == NetworkAccessState.ALLOWED }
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

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        val horizontalPadding = if (maxWidth >= 680.dp) 32.dp else 18.dp
        Column(
            modifier = Modifier
                .widthIn(max = 1050.dp)
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
        ) {
            heading()

            // Top responsive two-column area on DeX / wide windows, single column on phone.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth >= TWO_COLUMN_BREAKPOINT) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(COLUMN_HORIZONTAL_SPACING),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                        ) {
                            StatusSummaryCard(
                                state = state,
                                shizuku = shizuku,
                                dark = dark,
                                borderColor = cardBorder,
                                onRefresh = { FirewallController.refreshAsync(context) },
                                onRestoreAll = { showRestoreConfirm = true },
                                onManageShizuku = { host.manageShizuku() },
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                        ) {
                            RecoveryJournalCard(
                                state = state,
                                dark = dark,
                                borderColor = cardBorder,
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                    ) {
                        StatusSummaryCard(
                            state = state,
                            shizuku = shizuku,
                            dark = dark,
                            borderColor = cardBorder,
                            onRefresh = { FirewallController.refreshAsync(context) },
                            onRestoreAll = { showRestoreConfirm = true },
                            onManageShizuku = { host.manageShizuku() },
                        )
                        RecoveryJournalCard(
                            state = state,
                            dark = dark,
                            borderColor = cardBorder,
                        )
                    }
                }
            }

            // Apps list card (spans full width for comfortable reading on phone and DeX).
            FirewallCard(
                title = stringResource(R.string.fw_section_apps),
                borderColor = cardBorder,
                trailing = {
                    if (state.isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        StatePill(
                            text = "${filteredApps.size} / ${state.apps.size}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            background = MaterialTheme.colorScheme.surfaceVariant,
                        )
                    }
                },
            ) {
                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = FirewallController::updateSearchQuery,
                    modifier = Modifier
                        .fillMaxWidth()
                        .tutorialAnchor(FirewallTutorial.ANCHOR_SEARCH),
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
                        if (state.searchQuery.isNotEmpty()) {
                            IconButton(onClick = { FirewallController.updateSearchQuery("") }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_fw_close),
                                    contentDescription = stringResource(R.string.fw_cd_clear_search),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                )

                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_FILTERS),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = state.filter == FirewallAppFilter.ALL,
                        onClick = { FirewallController.updateFilter(FirewallAppFilter.ALL) },
                        label = { Text(stringResource(R.string.fw_filter_all, state.apps.size)) },
                    )
                    FilterChip(
                        selected = state.filter == FirewallAppFilter.BLOCKED,
                        onClick = { FirewallController.updateFilter(FirewallAppFilter.BLOCKED) },
                        label = { Text(stringResource(R.string.fw_filter_blocked, blockedCount)) },
                    )
                    FilterChip(
                        selected = state.filter == FirewallAppFilter.ALLOWED,
                        onClick = { FirewallController.updateFilter(FirewallAppFilter.ALLOWED) },
                        label = { Text(stringResource(R.string.fw_filter_allowed, allowedCount)) },
                    )
                }

                HorizontalDivider(color = cardBorder.copy(alpha = 0.6f))

                if (state.apps.isEmpty() && state.isBusy) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .tutorialAnchor(FirewallTutorial.ANCHOR_APP_STATE)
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
                            .tutorialAnchor(FirewallTutorial.ANCHOR_APP_TOGGLE)
                            .padding(vertical = 12.dp),
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        filteredApps.forEachIndexed { index, app ->
                            val isRowBusy = state.busyPackage == app.packageName
                            val switchEnabled = controlsEnabled && !app.isProtected && !isRowBusy
                            AppRuleRow(
                                app = app,
                                dark = dark,
                                borderColor = cardBorder,
                                switchEnabled = switchEnabled,
                                isBusy = isRowBusy,
                                isTourTarget = index == 0,
                                onToggle = { wantBlocked ->
                                    scope.launch {
                                        val res = FirewallController.toggleApp(context, app.packageName, wantBlocked)
                                        val msg = when {
                                            res.success && wantBlocked ->
                                                context.getString(R.string.fw_msg_blocked_ok, app.label)
                                            res.success && !wantBlocked ->
                                                context.getString(R.string.fw_msg_allowed_ok, app.label)
                                            else ->
                                                context.getString(R.string.fw_msg_action_failed, res.detail)
                                        }
                                        host.showMessage(msg)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusSummaryCard(
    state: FirewallUiState,
    shizuku: ShizukuStatus,
    dark: Boolean,
    borderColor: Color,
    onRefresh: () -> Unit,
    onRestoreAll: () -> Unit,
    onManageShizuku: () -> Unit,
) {
    val probe = state.probe
    val okColor = if (dark) COLOR_ALLOWED_DARK else COLOR_ALLOWED_LIGHT
    val errColor = if (dark) COLOR_BLOCKED_DARK else COLOR_BLOCKED_LIGHT
    val warnColor = if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT

    val supportBannerColor = when {
        probe.supportState == FirewallSupportState.READY && !state.store.corrupted -> okColor
        probe.supportState == FirewallSupportState.PROBING -> MaterialTheme.colorScheme.primary
        else -> warnColor
    }

    val supportMessage = when (probe.supportState) {
        FirewallSupportState.PROBING -> stringResource(R.string.fw_support_probing)
        FirewallSupportState.READY -> stringResource(R.string.fw_support_ready)
        FirewallSupportState.SHIZUKU_DISCONNECTED -> stringResource(R.string.fw_support_shizuku_disconnected)
        FirewallSupportState.SHIZUKU_PERMISSION_NEEDED -> stringResource(R.string.fw_support_shizuku_permission)
        FirewallSupportState.SHIZUKU_UNSUPPORTED_VERSION -> stringResource(R.string.fw_support_shizuku_version)
        FirewallSupportState.SHIZUKU_UNSUPPORTED_UID -> stringResource(R.string.fw_support_shizuku_uid)
        FirewallSupportState.SHIZUKU_UNAVAILABLE -> stringResource(R.string.fw_support_shizuku_unavailable)
        FirewallSupportState.SERVICE_BIND_FAILED -> stringResource(R.string.fw_support_bind_failed, probe.detail)
        FirewallSupportState.COMMANDS_UNSUPPORTED -> stringResource(R.string.fw_support_commands_unsupported)
        FirewallSupportState.CHAIN_STATE_UNREADABLE -> stringResource(R.string.fw_support_chain_unreadable)
        FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE -> stringResource(R.string.fw_support_tc_unreadable)
        FirewallSupportState.FOREIGN_RULES_CONFLICT ->
            stringResource(R.string.fw_support_foreign_conflict, probe.foreignBlockedUids.size)
    }

    FirewallCard(
        title = stringResource(R.string.fw_section_status),
        borderColor = borderColor,
        trailing = {
            val pillLabel = when (probe.supportState) {
                FirewallSupportState.READY -> stringResource(R.string.fw_overview_ready)
                FirewallSupportState.PROBING -> "…"
                else -> stringResource(R.string.fw_overview_unavailable)
            }
            StatePill(
                text = pillLabel,
                color = supportBannerColor,
                background = supportBannerColor.copy(alpha = 0.14f),
            )
        },
    ) {
        // Support banner
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = supportBannerColor.copy(alpha = 0.10f),
            border = BorderStroke(1.dp, supportBannerColor.copy(alpha = 0.35f)),
            modifier = Modifier
                .fillMaxWidth()
                .tutorialAnchor(FirewallTutorial.ANCHOR_STATUS),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    painter = painterResource(
                        if (probe.supportState == FirewallSupportState.READY) R.drawable.ic_fw_check
                        else R.drawable.ic_fw_warning,
                    ),
                    contentDescription = null,
                    tint = supportBannerColor,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = supportMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        if (state.store.corrupted) {
            NoticeBanner(stringResource(R.string.fw_notice_corrupted_journal), errColor)
        }
        if (state.bootResetDetected) {
            NoticeBanner(stringResource(R.string.fw_notice_boot_reset), warnColor)
        }
        if (probe.foreignBlockedUids.isNotEmpty() && probe.chain3Enabled == true) {
            NoticeBanner(
                stringResource(R.string.fw_notice_foreign_active, probe.foreignBlockedUids.size),
                warnColor,
            )
        }

        KeyValueRow(
            label = stringResource(R.string.fw_label_shizuku),
            value = shizuku.getLabel(LocalContext.current),
            modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_SHIZUKU),
        )
        KeyValueRow(
            label = stringResource(R.string.fw_label_chain3),
            value = when (probe.chain3Enabled) {
                true -> stringResource(R.string.fw_state_on)
                false -> stringResource(R.string.fw_state_off)
                null -> stringResource(R.string.fw_state_unknown)
            },
        )
        KeyValueRow(
            label = stringResource(R.string.fw_label_bpf_map),
            value = if (probe.trafficController.readable) {
                stringResource(R.string.fw_state_readable, probe.trafficController.formatLabel)
            } else {
                stringResource(R.string.fw_state_unreadable)
            },
        )
        KeyValueRow(
            label = stringResource(R.string.fw_label_blocked_count),
            value = state.blockedCount.toString(),
        )
        KeyValueRow(
            label = stringResource(R.string.fw_label_owned_rules),
            value = state.ownedRuleCount.toString(),
        )
        if (probe.androidSdk > 0) {
            KeyValueRow(
                label = stringResource(R.string.fw_label_firmware),
                value = if (probe.oneUiPlatform > 0) {
                    "SDK ${probe.androidSdk} · One UI ${probe.oneUiPlatform}"
                } else {
                    "SDK ${probe.androidSdk}"
                },
            )
        }

        Text(
            text = stringResource(R.string.fw_notice_no_boot_reapply),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.fw_notice_privacy),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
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
                enabled = !state.isBusy && (state.ownedRuleCount > 0 || state.store.moduleActivatedChain3),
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
            if (shizuku != ShizukuStatus.READY) {
                OutlinedButton(onClick = onManageShizuku) {
                    Text(stringResource(R.string.fw_action_manage_shizuku))
                }
            }
        }
    }
}

@Composable
private fun RecoveryJournalCard(
    state: FirewallUiState,
    dark: Boolean,
    borderColor: Color,
) {
    val formatter = remember { SimpleDateFormat("HH:mm:ss dd/MM", Locale.getDefault()) }
    val okColor = if (dark) COLOR_ALLOWED_DARK else COLOR_ALLOWED_LIGHT
    val warnColor = if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT
    val errColor = if (dark) COLOR_BLOCKED_DARK else COLOR_BLOCKED_LIGHT

    FirewallCard(
        title = stringResource(R.string.fw_section_journal),
        borderColor = borderColor,
        trailing = {
            StatePill(
                text = state.store.events.size.toString(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                background = MaterialTheme.colorScheme.surfaceVariant,
            )
        },
    ) {
        if (state.store.events.isEmpty()) {
            Text(
                text = stringResource(R.string.fw_journal_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.store.events.take(8).forEach { ev ->
                    val statusColor = when (ev.result) {
                        "VERIFIED", "CLEARED_ON_REBOOT" -> okColor
                        "SAFE_KEEP" -> warnColor
                        else -> errColor
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = ev.action,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = ev.result,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (ev.packageName.isNotEmpty()) {
                                Text(
                                    text = ev.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val ts = if (ev.timestampMs > 0L) formatter.format(Date(ev.timestampMs)) else ""
                            val footer = listOf(ts, ev.detail).filter { it.isNotBlank() }.joinToString(" · ")
                            if (footer.isNotEmpty()) {
                                Text(
                                    text = footer,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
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

@Composable
private fun AppRuleRow(
    app: FirewallAppEntry,
    dark: Boolean,
    borderColor: Color,
    switchEnabled: Boolean,
    isBusy: Boolean,
    isTourTarget: Boolean,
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
            horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                    text = "${app.packageName} · UID ${app.uid}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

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
                    if (app.managedByModule) {
                        StatePill(
                            text = stringResource(R.string.fw_badge_owned),
                            color = MaterialTheme.colorScheme.primary,
                            background = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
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

@Composable
private fun FirewallCard(
    title: String,
    borderColor: Color,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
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
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (trailing != null) trailing()
            }
            content()
        }
    }
}

@Composable
private fun KeyValueRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun NoticeBanner(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = color.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(10.dp),
        )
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
