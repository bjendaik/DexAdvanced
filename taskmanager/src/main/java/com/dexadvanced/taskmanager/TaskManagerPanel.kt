package com.dexadvanced.taskmanager

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
private val TAB_INACTIVE_LIGHT = Color(0xFFE9EEF5)
private val TAB_INACTIVE_DARK = Color(0xFF1F2632)
private val CARD_CORNER = 12.dp
private val TAB_CORNER = 12.dp
private val CARD_BORDER_WIDTH = 1.dp
private val CARD_PADDING = 18.dp
private val CARD_VERTICAL_SPACING = 14.dp
private val TWO_COLUMN_BREAKPOINT = 700.dp

private val COLOR_OK_LIGHT = Color(0xFF15803D)
private val COLOR_OK_DARK = Color(0xFF4ADE80)
private val COLOR_WARN_LIGHT = Color(0xFFB45309)
private val COLOR_WARN_DARK = Color(0xFFFBBF24)
private val COLOR_ERR_LIGHT = Color(0xFFB91C1C)
private val COLOR_ERR_DARK = Color(0xFFF87171)

@Composable
internal fun TaskManagerPanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dark: Boolean = isSystemInDarkTheme(),
    heading: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val state by TaskManagerController.uiState.collectAsStateWithLifecycle()
    val cardBorder = if (dark) CARD_BORDER_DARK else CARD_BORDER_LIGHT

    var activeTab by remember { mutableStateOf(TaskTab.TASKS) }
    var detailApp by remember { mutableStateOf<AppTaskEntry?>(null) }
    var singleStopTarget by remember { mutableStateOf<AppTaskEntry?>(null) }
    var showBatchConfirm by remember { mutableStateOf(false) }
    var batchSummary by remember { mutableStateOf<BatchStopSummary?>(null) }
    var showOverlayPermDialog by remember { mutableStateOf(false) }
    var showOverlaySettingsDialog by remember { mutableStateOf(false) }
    var showAlertSettingsDialog by remember { mutableStateOf(false) }

    // Keep telemetry active while this screen is visible OR while the floating overlay is running.
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    TaskManagerController.refreshOverlayPermission(context)
                    TaskManagerController.startMonitoring(context)
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> TaskManagerController.onMainUiVisible(false)
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            TaskManagerController.startMonitoring(context)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            TaskManagerController.onMainUiVisible(false)
        }
    }

    LaunchedEffect(shizuku) {
        TaskManagerController.onShizukuChanged(context, shizuku)
    }

    LaunchedEffect(dark) {
        FloatingMonitorOverlay.setTheme(dark)
    }

    val filteredApps = remember(state.apps, state.searchQuery, state.sortField, state.appFilter) {
        TaskManagerParsers.filterAndSortApps(state.apps, state.searchQuery, state.sortField, state.appFilter)
    }
    val selectedTargets = remember(state.apps, state.selectedKeys) {
        state.apps.filter { it.stableKey in state.selectedKeys && !it.isProtected && it.processCount > 0 }
    }

    detailApp?.let { app ->
        val freshApp = state.apps.firstOrNull { it.stableKey == app.stableKey } ?: app
        AppDetailSheet(
            app = freshApp,
            shizukuReady = state.shizukuReady && state.connectionState == BinderConnectionState.READY,
            isOperating = state.isOperating,
            onForceStop = {
                detailApp = null
                singleStopTarget = freshApp
            },
            onDismiss = { detailApp = null },
        )
    }

    singleStopTarget?.let { target ->
        SingleForceStopDialog(
            app = target,
            onConfirm = {
                singleStopTarget = null
                scope.launch {
                    val res = TaskManagerController.forceStopSingle(context, target)
                    val msg = when (res.status) {
                        ForceStopStatus.SUCCESS_VERIFIED -> context.getString(R.string.tm_msg_stop_ok, target.label)
                        ForceStopStatus.STILL_RUNNING -> context.getString(R.string.tm_msg_stop_still_running, target.label)
                        ForceStopStatus.UNVERIFIED -> context.getString(R.string.tm_msg_stop_unverified, target.label)
                        ForceStopStatus.PROTECTED_SKIPPED -> context.getString(R.string.tm_msg_stop_protected, target.label)
                        ForceStopStatus.SHIZUKU_DISCONNECTED -> context.getString(R.string.tm_status_shizuku_lost)
                        ForceStopStatus.FAILED -> context.getString(R.string.tm_msg_stop_failed, target.label)
                    }
                    host.showMessage(msg)
                }
            },
            onDismiss = { singleStopTarget = null },
        )
    }

    if (showBatchConfirm) {
        BatchForceStopDialog(
            targets = selectedTargets,
            onConfirm = {
                showBatchConfirm = false
                val batch = selectedTargets
                scope.launch {
                    batchSummary = TaskManagerController.forceStopBatch(context, batch)
                }
            },
            onDismiss = { showBatchConfirm = false },
        )
    }

    batchSummary?.let { summary ->
        BatchStopSummaryDialog(
            summary = summary,
            onDismiss = { batchSummary = null },
        )
    }

    if (showOverlayPermDialog) {
        OverlayPermissionDialog(
            onGrant = {
                showOverlayPermDialog = false
                val intent = android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:${context.packageName}"),
                ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
                runCatching { context.startActivity(intent) }
            },
            onDismiss = { showOverlayPermDialog = false },
        )
    }

    if (showOverlaySettingsDialog) {
        OverlaySettingsDialog(
            prefs = state.overlayPrefs,
            overlayVisible = state.overlayVisible,
            onToggleVisible = {
                if (state.overlayVisible) {
                    FloatingMonitorOverlay.close(context)
                } else if (!android.provider.Settings.canDrawOverlays(context)) {
                    showOverlayPermDialog = true
                } else {
                    FloatingMonitorOverlay.show(context, dark)
                }
            },
            onUpdatePrefs = { TaskManagerController.updateOverlayPrefs(context, it) },
            onDismiss = { showOverlaySettingsDialog = false },
        )
    }

    if (showAlertSettingsDialog) {
        AlertSettingsDialog(
            config = state.alertConfig,
            onUpdate = { TaskManagerController.updateAlertConfig(context, it) },
            onDismiss = { showAlertSettingsDialog = false },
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

            StatusSummaryCard(
                state = state,
                shizuku = shizuku,
                dark = dark,
                borderColor = cardBorder,
                onTogglePause = { TaskManagerController.togglePause(context) },
                onToggleOverlay = {
                    if (state.overlayVisible) {
                        FloatingMonitorOverlay.close(context)
                    } else if (!android.provider.Settings.canDrawOverlays(context)) {
                        showOverlayPermDialog = true
                    } else {
                        FloatingMonitorOverlay.show(context, dark)
                    }
                },
                onOpenOverlaySettings = { showOverlaySettingsDialog = true },
                onRefresh = { TaskManagerController.refreshNow(context, forceHeavy = true) },
                onManageShizuku = { host.manageShizuku() },
            )

            // Seamless browser-style tab strip matching FirewallPanel.
            Column(modifier = Modifier.fillMaxWidth()) {
                BrowserTabStrip(
                    activeTab = activeTab,
                    dark = dark,
                    borderColor = cardBorder,
                    onSelectTab = {
                        activeTab = it
                        TaskManagerController.setActiveTab(it)
                    },
                )

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val strokePx = CARD_BORDER_WIDTH.toPx()
                            val half = strokePx / 2f
                            val radius = CARD_CORNER.toPx()
                            val diameter = radius * 2f
                            val path = Path().apply {
                                moveTo(half, 0f)
                                lineTo(half, size.height - radius)
                                arcTo(
                                    rect = Rect(half, size.height - diameter + half, diameter - half, size.height - half),
                                    startAngleDegrees = 180f,
                                    sweepAngleDegrees = -90f,
                                    forceMoveTo = false,
                                )
                                lineTo(size.width - radius, size.height - half)
                                arcTo(
                                    rect = Rect(
                                        size.width - diameter + half,
                                        size.height - diameter + half,
                                        size.width - half,
                                        size.height - half,
                                    ),
                                    startAngleDegrees = 90f,
                                    sweepAngleDegrees = -90f,
                                    forceMoveTo = false,
                                )
                                lineTo(size.width - half, 0f)
                            }
                            drawPath(path = path, color = cardBorder, style = Stroke(width = strokePx))
                        },
                    shape = RoundedCornerShape(
                        topStart = 0.dp,
                        topEnd = 0.dp,
                        bottomStart = CARD_CORNER,
                        bottomEnd = CARD_CORNER,
                    ),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(CARD_PADDING),
                    ) {
                        when (activeTab) {
                            TaskTab.TASKS -> TasksTabContent(
                                state = state,
                                apps = filteredApps,
                                selectedCount = selectedTargets.size,
                                isWide = isWide,
                                dark = dark,
                                borderColor = cardBorder,
                                onQueryChange = TaskManagerController::updateSearchQuery,
                                onFilterSelect = TaskManagerController::updateAppFilter,
                                onSortSelect = TaskManagerController::updateSortField,
                                onToggleMultiSelect = { TaskManagerController.setMultiSelectEnabled(!state.multiSelectEnabled) },
                                onCancelMultiSelect = { TaskManagerController.setMultiSelectEnabled(false) },
                                onTriggerBatchStop = { if (selectedTargets.isNotEmpty()) showBatchConfirm = true },
                                onToggleAppSelection = TaskManagerController::toggleSelection,
                                onOpenDetail = { detailApp = it },
                                onRequestForceStop = { singleStopTarget = it },
                            )

                            TaskTab.PERFORMANCE -> PerformanceTabHub(
                                state = state,
                                isWide = isWide,
                                dark = dark,
                                borderColor = cardBorder,
                                onHistoryWindowSelect = { TaskManagerController.updateHistoryWindow(context, it) },
                                onOpenAlerts = { showAlertSettingsDialog = true },
                            )

                            TaskTab.POWER -> PowerTabContent(
                                state = state,
                                isWide = isWide,
                                dark = dark,
                                borderColor = cardBorder,
                                onPowerSortSelect = TaskManagerController::updatePowerSortField,
                                onOpenDetail = { detailApp = it },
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
    state: TaskManagerUiState,
    shizuku: ShizukuStatus,
    dark: Boolean,
    borderColor: Color,
    onTogglePause: () -> Unit,
    onToggleOverlay: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRefresh: () -> Unit,
    onManageShizuku: () -> Unit,
) {
    val okColor = if (dark) COLOR_OK_DARK else COLOR_OK_LIGHT
    val warnColor = if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT
    val errColor = if (dark) COLOR_ERR_DARK else COLOR_ERR_LIGHT
    val ready = shizuku == ShizukuStatus.READY
    val statusColor = when {
        state.isPaused -> warnColor
        ready -> okColor
        else -> warnColor
    }
    val lastTimeText = remember(state.lastUpdatedMs) {
        if (state.lastUpdatedMs <= 0L) TaskFormat.DASH
        else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(state.lastUpdatedMs))
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .tutorialAnchor(TaskManagerTutorial.ANCHOR_STATUS),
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
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (ready) {
                            stringResource(R.string.tm_shizuku_ready)
                        } else {
                            shizuku.getLabel(LocalContext.current)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val runningAppsCount = state.runningAppCount
                    val taskText = when {
                        state.isPaused -> stringResource(R.string.tm_stage_paused)
                        ready && state.connectionState == BinderConnectionState.RECOVERING ->
                            stringResource(R.string.tm_conn_reconnecting)
                        ready && state.connectionState == BinderConnectionState.VERIFYING ->
                            stringResource(R.string.tm_conn_verifying)
                        ready && state.connectionState == BinderConnectionState.BACKOFF ->
                            stringResource(R.string.tm_conn_backoff)
                        ready && state.connectionState == BinderConnectionState.CONNECTING ->
                            stringResource(R.string.tm_conn_connecting)
                        ready && state.connectionState == BinderConnectionState.ERROR ->
                            stringResource(R.string.tm_conn_error)
                        state.loadStage == TaskLoadStage.CONNECTING -> stringResource(R.string.tm_conn_connecting)
                        state.loadStage == TaskLoadStage.LOADING && !state.hasValidProcessSnapshot -> stringResource(R.string.tm_stage_loading)
                        state.loadStage == TaskLoadStage.ERROR && !state.hasValidProcessSnapshot ->
                            stringResource(R.string.tm_conn_error)
                        runningAppsCount != null && state.runningProcessCount != null ->
                            stringResource(R.string.tm_running_tasks_count, runningAppsCount, state.runningProcessCount)
                        else -> stringResource(R.string.tm_running_tasks_unavailable)
                    }
                    val updateSuffix = when {
                        state.isPaused && state.lastUpdatedMs > 0L -> " · $lastTimeText"
                        state.isDataStale -> " · ${stringResource(R.string.tm_data_stale)}"
                        state.lastUpdatedMs > 0L -> " · $lastTimeText"
                        else -> ""
                    }
                    Text(
                        text = "$taskText$updateSuffix",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.isRefreshing || state.isOperating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(2.dp))
                }
                IconButton(
                    onClick = onTogglePause,
                    modifier = Modifier.size(36.dp).tutorialAnchor(TaskManagerTutorial.ANCHOR_PAUSE_RESUME),
                ) {
                    Icon(
                        painter = painterResource(if (state.isPaused) R.drawable.ic_tm_play else R.drawable.ic_tm_pause),
                        contentDescription = stringResource(if (state.isPaused) R.string.tm_action_resume else R.string.tm_action_pause),
                        tint = if (state.isPaused) warnColor else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(
                    onClick = onToggleOverlay,
                    modifier = Modifier.size(36.dp).tutorialAnchor(TaskManagerTutorial.ANCHOR_OVERLAY_TOGGLE),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tm_overlay),
                        contentDescription = stringResource(R.string.tm_overlay_title),
                        tint = if (state.overlayVisible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(
                    onClick = onOpenOverlaySettings,
                    modifier = Modifier.size(36.dp).tutorialAnchor(TaskManagerTutorial.ANCHOR_OVERLAY_CUSTOMIZE),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tm_tune),
                        contentDescription = stringResource(R.string.tm_overlay_settings_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(19.dp),
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = !state.isOperating,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tm_refresh),
                        contentDescription = stringResource(R.string.tm_action_refresh),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            if (state.activeAlerts.isNotEmpty() && !state.isPaused) {
                Text(
                    text = stringResource(R.string.tm_alerts_active_banner, state.activeAlerts.size),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = errColor,
                )
            }

            if (!ready) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.tm_shizuku_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onManageShizuku) {
                        Text(stringResource(R.string.tm_action_manage_shizuku), maxLines = 1)
                    }
                }
            }

            HorizontalDivider(color = borderColor.copy(alpha = 0.55f))

            // Three balanced metrics on ONE row: CPU | RAM | Battery Power
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tutorialAnchor(TaskManagerTutorial.ANCHOR_METRICS),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TopMetricTile(
                    label = stringResource(R.string.tm_metric_cpu),
                    value = TaskFormat.percent(state.cpu.usagePercent),
                    modifier = Modifier.weight(1f),
                )
                TopMetricTile(
                    label = stringResource(R.string.tm_metric_ram),
                    value = TaskFormat.percent(state.ram.usagePercent),
                    modifier = Modifier.weight(1f),
                )
                TopMetricTile(
                    label = stringResource(R.string.tm_metric_power),
                    value = TaskFormat.watts(state.battery.signedPowerWatts, showSign = true),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun TopMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(vertical = 10.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class TmTabSpec(
    val tab: TaskTab,
    val labelRes: Int,
    val iconRes: Int,
    val anchorId: String?,
)

@Composable
private fun BrowserTabStrip(
    activeTab: TaskTab,
    dark: Boolean,
    borderColor: Color,
    onSelectTab: (TaskTab) -> Unit,
) {
    val tabs = listOf(
        TmTabSpec(TaskTab.TASKS, R.string.tm_tab_tasks, R.drawable.ic_taskmanager, null),
        TmTabSpec(TaskTab.PERFORMANCE, R.string.tm_tab_performance, R.drawable.ic_tm_perf, TaskManagerTutorial.ANCHOR_TAB_PERFORMANCE),
        TmTabSpec(TaskTab.POWER, R.string.tm_tab_power, R.drawable.ic_tm_bolt, TaskManagerTutorial.ANCHOR_TAB_POWER),
    )
    val activeBg = MaterialTheme.colorScheme.surface
    val inactiveBg = if (dark) TAB_INACTIVE_DARK else TAB_INACTIVE_LIGHT
    val activeFg = MaterialTheme.colorScheme.primary
    val inactiveFg = MaterialTheme.colorScheme.onSurfaceVariant
    val tabShape = RoundedCornerShape(
        topStart = TAB_CORNER,
        topEnd = TAB_CORNER,
        bottomStart = 0.dp,
        bottomEnd = 0.dp,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        tabs.forEachIndexed { index, spec ->
            val isSelected = activeTab == spec.tab
            val fgColor = if (isSelected) activeFg else inactiveFg
            val bgColor = if (isSelected) activeBg else inactiveBg
            val showDividerAfter = !isSelected && index < tabs.lastIndex && tabs[index + 1].tab != activeTab

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .heightIn(min = 46.dp)
                        .clip(tabShape)
                        .background(bgColor)
                        .then(if (spec.anchorId != null) Modifier.tutorialAnchor(spec.anchorId) else Modifier)
                        .drawBehind {
                            val strokePx = CARD_BORDER_WIDTH.toPx()
                            val half = strokePx / 2f
                            val radius = TAB_CORNER.toPx()
                            val diameter = radius * 2f
                            if (isSelected) {
                                val path = Path().apply {
                                    moveTo(half, size.height)
                                    lineTo(half, radius)
                                    arcTo(
                                        rect = Rect(half, half, diameter - half, diameter - half),
                                        startAngleDegrees = 180f,
                                        sweepAngleDegrees = 90f,
                                        forceMoveTo = false,
                                    )
                                    lineTo(size.width - radius, half)
                                    arcTo(
                                        rect = Rect(size.width - diameter + half, half, size.width - half, diameter - half),
                                        startAngleDegrees = 270f,
                                        sweepAngleDegrees = 90f,
                                        forceMoveTo = false,
                                    )
                                    lineTo(size.width - half, size.height)
                                }
                                drawPath(path = path, color = borderColor, style = Stroke(width = strokePx))
                            } else {
                                val y = size.height - half
                                drawLine(
                                    color = borderColor,
                                    start = Offset(0f, y),
                                    end = Offset(size.width, y),
                                    strokeWidth = strokePx,
                                )
                                if (showDividerAfter) {
                                    val x = size.width - half
                                    drawLine(
                                        color = borderColor.copy(alpha = 0.5f),
                                        start = Offset(x, size.height * 0.25f),
                                        end = Offset(x, size.height * 0.75f),
                                        strokeWidth = strokePx,
                                    )
                                }
                            }
                        }
                        .semantics {
                            role = Role.Tab
                            selected = isSelected
                        }
                        .clickable { onSelectTab(spec.tab) }
                        .padding(horizontal = 6.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(spec.iconRes),
                            contentDescription = null,
                            tint = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = stringResource(spec.labelRes),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = fgColor,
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
private fun TasksTabContent(
    state: TaskManagerUiState,
    apps: List<AppTaskEntry>,
    selectedCount: Int,
    isWide: Boolean,
    dark: Boolean,
    borderColor: Color,
    onQueryChange: (String) -> Unit,
    onFilterSelect: (TaskAppFilter) -> Unit,
    onSortSelect: (TaskSortField) -> Unit,
    onToggleMultiSelect: () -> Unit,
    onCancelMultiSelect: () -> Unit,
    onTriggerBatchStop: () -> Unit,
    onToggleAppSelection: (AppTaskEntry) -> Unit,
    onOpenDetail: (AppTaskEntry) -> Unit,
    onRequestForceStop: (AppTaskEntry) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .tutorialAnchor(TaskManagerTutorial.ANCHOR_SEARCH_SORT),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onQueryChange,
                singleLine = true,
                placeholder = {
                    Text(
                        text = stringResource(R.string.tm_search_placeholder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_tm_search),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                trailingIcon = if (state.searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_tm_close),
                                contentDescription = stringResource(R.string.tm_action_clear),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                } else null,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            // Balanced 4-option filter row on ONE line.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .tutorialAnchor(TaskManagerTutorial.ANCHOR_APP_FILTER),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SortChip(
                    label = stringResource(R.string.tm_filter_all),
                    active = state.appFilter == TaskAppFilter.ALL,
                    borderColor = borderColor,
                    onClick = { onFilterSelect(TaskAppFilter.ALL) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SortChip(
                    label = stringResource(R.string.tm_filter_running),
                    active = state.appFilter == TaskAppFilter.RUNNING,
                    borderColor = borderColor,
                    onClick = { onFilterSelect(TaskAppFilter.RUNNING) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SortChip(
                    label = stringResource(R.string.tm_filter_background),
                    active = state.appFilter == TaskAppFilter.BACKGROUND,
                    borderColor = borderColor,
                    onClick = { onFilterSelect(TaskAppFilter.BACKGROUND) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SortChip(
                    label = stringResource(R.string.tm_filter_system),
                    active = state.appFilter == TaskAppFilter.SYSTEM,
                    borderColor = borderColor,
                    onClick = { onFilterSelect(TaskAppFilter.SYSTEM) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }

            // Five equal-width, equal-height sort options on ONE row (Name | CPU | RAM | Battery | Net).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SortChip(
                    label = stringResource(R.string.tm_sort_name),
                    active = state.sortField == TaskSortField.NAME,
                    borderColor = borderColor,
                    onClick = { onSortSelect(TaskSortField.NAME) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SortChip(
                    label = stringResource(R.string.tm_sort_cpu),
                    active = state.sortField == TaskSortField.CPU,
                    borderColor = borderColor,
                    onClick = { onSortSelect(TaskSortField.CPU) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SortChip(
                    label = stringResource(R.string.tm_sort_ram),
                    active = state.sortField == TaskSortField.RAM,
                    borderColor = borderColor,
                    onClick = { onSortSelect(TaskSortField.RAM) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SortChip(
                    label = stringResource(R.string.tm_sort_battery),
                    active = state.sortField == TaskSortField.BATTERY,
                    borderColor = borderColor,
                    onClick = { onSortSelect(TaskSortField.BATTERY) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SortChip(
                    label = stringResource(R.string.tm_sort_network),
                    active = state.sortField == TaskSortField.NETWORK,
                    borderColor = borderColor,
                    onClick = { onSortSelect(TaskSortField.NETWORK) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .tutorialAnchor(TaskManagerTutorial.ANCHOR_APP_NETWORK),
                )
            }
        }

        // Batch multi-select action bar.
        val connReady = state.shizukuReady && state.connectionState == BinderConnectionState.READY
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .tutorialAnchor(TaskManagerTutorial.ANCHOR_BATCH),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!state.multiSelectEnabled) {
                OutlinedButton(
                    onClick = onToggleMultiSelect,
                    enabled = connReady && apps.any { !it.isProtected && it.processCount > 0 },
                ) {
                    Text(stringResource(R.string.tm_action_select_multiple), maxLines = 1)
                }
                Text(
                    text = stringResource(R.string.tm_list_count, apps.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = stringResource(R.string.tm_selected_count, selectedCount),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onCancelMultiSelect) {
                        Text(stringResource(R.string.tm_action_cancel), maxLines = 1)
                    }
                    Button(
                        onClick = onTriggerBatchStop,
                        enabled = selectedCount > 0 && connReady && !state.isOperating,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text(stringResource(R.string.tm_action_force_stop_count, selectedCount), maxLines = 1)
                    }
                }
            }
        }

        if (!state.shizukuReady) {
            Text(
                text = stringResource(R.string.tm_empty_need_shizuku),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 20.dp),
            )
            return@Column
        }

        if (apps.isEmpty()) {
            val context = LocalContext.current
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val msg = when {
                    state.isPaused && !state.hasValidProcessSnapshot ->
                        stringResource(R.string.tm_stage_paused)
                    state.hasValidProcessSnapshot && (state.searchQuery.isNotBlank() || state.appFilter != TaskAppFilter.RUNNING) ->
                        stringResource(R.string.tm_empty_no_match)
                    state.connectionState == BinderConnectionState.RECOVERING ->
                        stringResource(R.string.tm_conn_reconnecting)
                    state.connectionState == BinderConnectionState.VERIFYING ->
                        stringResource(R.string.tm_conn_verifying)
                    state.connectionState == BinderConnectionState.BACKOFF ->
                        stringResource(R.string.tm_conn_backoff)
                    state.connectionState == BinderConnectionState.CONNECTING ->
                        stringResource(R.string.tm_conn_connecting)
                    state.connectionState == BinderConnectionState.ERROR ->
                        stringResource(R.string.tm_conn_error)
                    state.loadStage == TaskLoadStage.CONNECTING ->
                        stringResource(R.string.tm_conn_connecting)
                    state.loadStage == TaskLoadStage.ERROR ->
                        stringResource(R.string.tm_conn_error)
                    state.loadStage == TaskLoadStage.UNSUPPORTED ->
                        stringResource(R.string.tm_stage_unsupported)
                    state.loadStage == TaskLoadStage.STALE ->
                        stringResource(R.string.tm_data_stale)
                    state.loadStage == TaskLoadStage.LOADING || !state.hasValidProcessSnapshot ->
                        stringResource(R.string.tm_stage_loading)
                    else -> stringResource(R.string.tm_empty_no_data)
                }
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.connectionState == BinderConnectionState.ERROR ||
                    state.loadStage == TaskLoadStage.ERROR ||
                    state.loadStage == TaskLoadStage.STALE
                ) {
                    OutlinedButton(onClick = { TaskManagerController.refreshNow(context, forceHeavy = true) }) {
                        Text(stringResource(R.string.tm_action_retry))
                    }
                }
            }
            return@Column
        }

        if (isWide) {
            // Samsung DeX horizontal sortable table: App | CPU | RAM | Net | Power | Actions
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TableHeaderCell(stringResource(R.string.tm_col_app), state.sortField == TaskSortField.NAME, { onSortSelect(TaskSortField.NAME) }, Modifier.weight(2.4f), TextAlign.Start)
                TableHeaderCell(stringResource(R.string.tm_sort_cpu), state.sortField == TaskSortField.CPU, { onSortSelect(TaskSortField.CPU) }, Modifier.weight(0.9f), TextAlign.End)
                TableHeaderCell(stringResource(R.string.tm_sort_ram), state.sortField == TaskSortField.RAM, { onSortSelect(TaskSortField.RAM) }, Modifier.weight(1.1f), TextAlign.End)
                TableHeaderCell(stringResource(R.string.tm_sort_network), state.sortField == TaskSortField.NETWORK, { onSortSelect(TaskSortField.NETWORK) }, Modifier.weight(1.1f), TextAlign.End)
                TableHeaderCell(stringResource(R.string.tm_col_power), state.sortField == TaskSortField.BATTERY, { onSortSelect(TaskSortField.BATTERY) }, Modifier.weight(1.1f), TextAlign.End)
                Text(
                    text = stringResource(R.string.tm_col_action),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(0.8f),
                )
            }
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            apps.forEachIndexed { idx, app ->
                val isFirst = idx == 0
                val isFirstStoppable = apps.firstOrNull { !it.isProtected }?.stableKey == app.stableKey
                val isSelected = app.stableKey in state.selectedKeys
                if (isWide) {
                    DexAppTableRow(
                        app = app,
                        multiSelect = state.multiSelectEnabled,
                        selected = isSelected,
                        shizukuReady = connReady,
                        isOperating = state.isOperating,
                        dark = dark,
                        anchorRow = isFirst,
                        anchorStop = isFirstStoppable,
                        onToggleSelect = { onToggleAppSelection(app) },
                        onOpenDetail = { onOpenDetail(app) },
                        onForceStop = { onRequestForceStop(app) },
                    )
                } else {
                    PhoneAppRow(
                        app = app,
                        multiSelect = state.multiSelectEnabled,
                        selected = isSelected,
                        shizukuReady = connReady,
                        isOperating = state.isOperating,
                        dark = dark,
                        anchorRow = isFirst,
                        anchorStop = isFirstStoppable,
                        onToggleSelect = { onToggleAppSelection(app) },
                        onOpenDetail = { onOpenDetail(app) },
                        onForceStop = { onRequestForceStop(app) },
                    )
                }
                if (idx < apps.lastIndex) {
                    HorizontalDivider(color = borderColor.copy(alpha = 0.45f))
                }
            }
        }
    }
}

@Composable
private fun SortChip(
    label: String,
    active: Boolean,
    borderColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    val fg = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val border = if (active) MaterialTheme.colorScheme.primary else borderColor
    Surface(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TableHeaderCell(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
    align: TextAlign,
) {
    Text(
        text = if (active) "$label ↓" else label,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = align,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
    )
}

@Composable
private fun PhoneAppRow(
    app: AppTaskEntry,
    multiSelect: Boolean,
    selected: Boolean,
    shizukuReady: Boolean,
    isOperating: Boolean,
    dark: Boolean,
    anchorRow: Boolean,
    anchorStop: Boolean,
    onToggleSelect: () -> Unit,
    onOpenDetail: () -> Unit,
    onForceStop: () -> Unit,
) {
    val errColor = if (dark) COLOR_ERR_DARK else COLOR_ERR_LIGHT
    val ramSuffix = when (app.ramMetricType) {
        MemoryMetricType.PSS -> " PSS"
        MemoryMetricType.RSS -> " RSS"
        MemoryMetricType.NONE -> ""
    }
    val metricLine = buildString {
        append("CPU ").append(TaskFormat.percent(app.cpuPercent))
        append(" · RAM ").append(TaskFormat.bytes(app.ramBytes)).append(ramSuffix)
        app.networkStats?.totalBytesPerSec?.takeIf { it > 0.0 }?.let {
            append(" · ").append(stringResource(R.string.tm_sort_network)).append(" ").append(TaskFormat.speedBytesPerSec(it))
        }
        app.powerStats?.avgPowerMw?.let {
            append(" · ").append(stringResource(R.string.tm_sort_battery)).append(" ").append(TaskFormat.milliwatts(it))
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (anchorRow) Modifier.tutorialAnchor(TaskManagerTutorial.ANCHOR_APP_ROW) else Modifier)
            .clickable {
                if (multiSelect && !app.isProtected) onToggleSelect() else onOpenDetail()
            }
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (multiSelect && !app.isProtected) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggleSelect() },
                modifier = Modifier.padding(end = 4.dp),
            )
        }
        AppIconAvatar(packageName = app.packageName, userId = app.userId, size = 38.dp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = metricLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (app.isProtected) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_tm_lock),
                    contentDescription = stringResource(R.string.tm_protected_app),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else if (!multiSelect) {
            IconButton(
                onClick = onForceStop,
                enabled = shizukuReady && !isOperating,
                modifier = if (anchorStop) Modifier.tutorialAnchor(TaskManagerTutorial.ANCHOR_FORCE_STOP) else Modifier,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_tm_stop),
                    contentDescription = stringResource(R.string.tm_action_force_stop),
                    tint = errColor,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun DexAppTableRow(
    app: AppTaskEntry,
    multiSelect: Boolean,
    selected: Boolean,
    shizukuReady: Boolean,
    isOperating: Boolean,
    dark: Boolean,
    anchorRow: Boolean,
    anchorStop: Boolean,
    onToggleSelect: () -> Unit,
    onOpenDetail: () -> Unit,
    onForceStop: () -> Unit,
) {
    val errColor = if (dark) COLOR_ERR_DARK else COLOR_ERR_LIGHT
    val ramText = when (app.ramMetricType) {
        MemoryMetricType.PSS -> "${TaskFormat.bytes(app.ramBytes)} (PSS)"
        MemoryMetricType.RSS -> "${TaskFormat.bytes(app.ramBytes)} (RSS)"
        MemoryMetricType.NONE -> TaskFormat.DASH
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (anchorRow) Modifier.tutorialAnchor(TaskManagerTutorial.ANCHOR_APP_ROW) else Modifier)
            .clickable {
                if (multiSelect && !app.isProtected) onToggleSelect() else onOpenDetail()
            }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(2.4f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (multiSelect && !app.isProtected) {
                Checkbox(checked = selected, onCheckedChange = { onToggleSelect() })
            }
            AppIconAvatar(packageName = app.packageName, userId = app.userId, size = 32.dp)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = TaskFormat.percent(app.cpuPercent),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.9f),
        )
        Text(
            text = ramText,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1.1f),
        )
        Text(
            text = app.networkStats?.totalBytesPerSec?.let { TaskFormat.speedBytesPerSec(it) } ?: TaskFormat.DASH,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.weight(1.1f),
        )
        Text(
            text = TaskFormat.milliwatts(app.powerStats?.avgPowerMw),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1.1f),
        )
        Box(
            modifier = Modifier.weight(0.8f),
            contentAlignment = Alignment.CenterEnd,
        ) {
            if (app.isProtected) {
                Icon(
                    painter = painterResource(R.drawable.ic_tm_lock),
                    contentDescription = stringResource(R.string.tm_protected_app),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            } else if (!multiSelect) {
                IconButton(
                    onClick = onForceStop,
                    enabled = shizukuReady && !isOperating,
                    modifier = if (anchorStop) Modifier.tutorialAnchor(TaskManagerTutorial.ANCHOR_FORCE_STOP) else Modifier,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tm_stop),
                        contentDescription = stringResource(R.string.tm_action_force_stop),
                        tint = errColor,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PerformanceTabContent(
    state: TaskManagerUiState,
    isWide: Boolean,
    dark: Boolean,
    borderColor: Color,
) {
    val cpuColor = MaterialTheme.colorScheme.primary
    val ramColor = if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7)

    val cpuSourceText = when (state.cpu.source) {
        CpuSource.PROC_STAT_DELTA -> stringResource(R.string.tm_cpu_src_proc_stat)
        CpuSource.DUMPSYS_CPUINFO -> stringResource(R.string.tm_cpu_src_dumpsys)
        CpuSource.NONE -> stringResource(R.string.tm_metric_unavailable)
    }

    val cpuCard: @Composable (Modifier) -> Unit = { mod ->
        MetricSectionCard(title = stringResource(R.string.tm_perf_cpu_title), borderColor = borderColor, modifier = mod) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    text = TaskFormat.percent(state.cpu.usagePercent),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = cpuSourceText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            LiveMetricChart(
                points = state.cpuHistory,
                lineColor = cpuColor,
                minValue = 0.0,
                maxValue = 100.0,
                unitSuffix = "%",
                windowLabel = stringResource(R.string.tm_chart_window_60s),
                emptyLabel = stringResource(R.string.tm_chart_no_data),
            )
        }
    }

    val ramCard: @Composable (Modifier) -> Unit = { mod ->
        MetricSectionCard(title = stringResource(R.string.tm_perf_ram_title), borderColor = borderColor, modifier = mod) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    text = TaskFormat.percent(state.ram.usagePercent),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (state.ram.source == RamSource.PROC_MEMINFO) "/proc/meminfo" else "ActivityManager",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            LiveMetricChart(
                points = state.ramHistory,
                lineColor = ramColor,
                minValue = 0.0,
                maxValue = 100.0,
                unitSuffix = "%",
                windowLabel = stringResource(R.string.tm_chart_window_60s),
                emptyLabel = stringResource(R.string.tm_chart_no_data),
            )
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TopMetricTile(stringResource(R.string.tm_ram_total), TaskFormat.bytes(state.ram.totalBytes), Modifier.weight(1f))
                TopMetricTile(stringResource(R.string.tm_ram_used), TaskFormat.bytes(state.ram.usedBytes), Modifier.weight(1f))
                TopMetricTile(stringResource(R.string.tm_ram_avail), TaskFormat.bytes(state.ram.availableBytes), Modifier.weight(1f))
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (isWide) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                cpuCard(Modifier.weight(1f))
                ramCard(Modifier.weight(1f))
            }
        } else {
            cpuCard(Modifier.fillMaxWidth())
            ramCard(Modifier.fillMaxWidth())
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TopMetricTile(
                label = stringResource(R.string.tm_perf_temp),
                value = TaskFormat.temperatureC(state.battery.temperatureC),
                modifier = Modifier.weight(1f),
            )
            TopMetricTile(
                label = stringResource(R.string.tm_perf_processes),
                value = state.runningProcessCount?.toString() ?: TaskFormat.DASH,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun PowerTabContent(
    state: TaskManagerUiState,
    isWide: Boolean,
    dark: Boolean,
    borderColor: Color,
    onPowerSortSelect: (PowerSortField) -> Unit,
    onOpenDetail: (AppTaskEntry) -> Unit,
) {
    val okColor = if (dark) COLOR_OK_DARK else COLOR_OK_LIGHT
    val warnColor = if (dark) COLOR_WARN_DARK else COLOR_WARN_LIGHT
    val powerColor = when (state.battery.flowState) {
        PowerFlowState.CHARGING -> okColor
        PowerFlowState.DISCHARGING -> warnColor
        else -> MaterialTheme.colorScheme.primary
    }
    val flowLabel = when (state.battery.flowState) {
        PowerFlowState.CHARGING -> stringResource(R.string.tm_power_charging)
        PowerFlowState.DISCHARGING -> stringResource(R.string.tm_power_discharging)
        PowerFlowState.PLUGGED_IDLE -> stringResource(R.string.tm_power_plugged_idle)
        PowerFlowState.IDLE -> stringResource(R.string.tm_power_idle)
        PowerFlowState.UNKNOWN -> stringResource(R.string.tm_power_unknown)
    }

    val powerApps = remember(state.apps, state.powerSortField) {
        TaskManagerParsers.sortPowerApps(state.apps, state.powerSortField)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MetricSectionCard(title = stringResource(R.string.tm_power_live_title), borderColor = borderColor, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    text = TaskFormat.watts(state.battery.signedPowerWatts, showSign = true),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = powerColor,
                )
                Text(
                    text = flowLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = powerColor,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (state.battery.isPluggedZeroFlowNoteNeeded) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.tm_power_bypass_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = warnColor,
                )
            }
            Spacer(Modifier.height(10.dp))
            LiveMetricChart(
                points = state.powerHistory,
                lineColor = powerColor,
                minValue = -15.0,
                maxValue = null,
                unitSuffix = " W",
                windowLabel = state.historyWindow.labelShort,
                emptyLabel = stringResource(R.string.tm_chart_no_data),
                symmetricZero = true,
                windowMs = state.historyWindow.durationMs,
            )
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TopMetricTile(
                    stringResource(R.string.tm_power_voltage),
                    TaskFormat.voltageVolts(state.battery.voltageMv),
                    Modifier.weight(1f),
                )
                TopMetricTile(
                    stringResource(R.string.tm_power_current),
                    TaskFormat.currentMilliamps(state.battery.currentUa),
                    Modifier.weight(1f),
                )
                TopMetricTile(
                    stringResource(R.string.tm_power_level),
                    state.battery.percent?.let { "$it%" } ?: TaskFormat.DASH,
                    Modifier.weight(1f),
                )
            }
        }

        // Per-app BatteryStats section
        Column(
            modifier = Modifier.tutorialAnchor(TaskManagerTutorial.ANCHOR_POWER_APPS),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.tm_power_apps_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                state.batteryStatsWindowMs?.let {
                    Text(
                        text = stringResource(R.string.tm_power_window, TaskFormat.duration(it)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = stringResource(R.string.tm_power_estimate_disclaimer),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.batteryStatsResetNotice) {
                Text(
                    text = stringResource(R.string.tm_power_stats_reset),
                    style = MaterialTheme.typography.bodySmall,
                    color = warnColor,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SortChip(
                    label = stringResource(R.string.tm_power_sort_mw),
                    active = state.powerSortField == PowerSortField.AVG_POWER_MW,
                    borderColor = borderColor,
                    onClick = { onPowerSortSelect(PowerSortField.AVG_POWER_MW) },
                    modifier = Modifier.weight(1f),
                )
                SortChip(
                    label = stringResource(R.string.tm_power_sort_mah),
                    active = state.powerSortField == PowerSortField.ENERGY_MAH,
                    borderColor = borderColor,
                    onClick = { onPowerSortSelect(PowerSortField.ENERGY_MAH) },
                    modifier = Modifier.weight(1f),
                )
            }

            if (!state.batteryStatsAvailable || powerApps.isEmpty()) {
                val bsText = when {
                    !state.shizukuReady -> stringResource(R.string.tm_empty_need_shizuku)
                    state.connectionState == BinderConnectionState.RECOVERING -> stringResource(R.string.tm_conn_reconnecting)
                    state.connectionState == BinderConnectionState.VERIFYING -> stringResource(R.string.tm_conn_verifying)
                    state.connectionState == BinderConnectionState.BACKOFF -> stringResource(R.string.tm_conn_backoff)
                    state.connectionState == BinderConnectionState.CONNECTING -> stringResource(R.string.tm_conn_connecting)
                    state.connectionState == BinderConnectionState.ERROR -> stringResource(R.string.tm_conn_error)
                    state.loadStage == TaskLoadStage.CONNECTING -> stringResource(R.string.tm_conn_connecting)
                    state.batteryStatsStage == TaskLoadStage.IDLE || state.batteryStatsStage == TaskLoadStage.LOADING ->
                        stringResource(R.string.tm_power_loading)
                    state.batteryStatsStage == TaskLoadStage.ERROR ->
                        stringResource(R.string.tm_power_error, state.batteryStatsError ?: "error")
                    else -> stringResource(R.string.tm_power_unavailable)
                }
                Text(
                    text = bsText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 14.dp),
                )
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    powerApps.forEachIndexed { idx, app ->
                        val p = app.powerStats
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenDetail(app) }
                                .padding(vertical = 9.dp, horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppIconAvatar(packageName = app.packageName, userId = app.userId, size = if (isWide) 32.dp else 36.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val subText = when {
                                    p?.estimateMode == PowerEstimateMode.DELTA_INTERVAL && p.deltaWindowMs != null ->
                                        stringResource(R.string.tm_power_mode_delta, TaskFormat.duration(p.deltaWindowMs))
                                    p?.foregroundMs != null ->
                                        "${stringResource(R.string.tm_detail_foreground)}: ${TaskFormat.duration(p.foregroundMs)}"
                                    p?.statsWindowMs != null ->
                                        stringResource(R.string.tm_power_window, TaskFormat.duration(p.statsWindowMs))
                                    else -> TaskFormat.DASH
                                }
                                Text(
                                    text = subText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = TaskFormat.milliwatts(p?.avgPowerMw),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = TaskFormat.milliAmpHours(p?.consumedMah),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (idx < powerApps.lastIndex) {
                            HorizontalDivider(color = borderColor.copy(alpha = 0.45f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricSectionCard(
    title: String,
    borderColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, borderColor),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
}

@Composable
internal fun AppIconAvatar(
    packageName: String,
    userId: Int,
    size: Dp,
) {
    val context = LocalContext.current
    var bitmap by remember(packageName, userId) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(packageName, userId) {
        bitmap = TaskManagerController.loadAppIcon(context, packageName, userId)
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = null,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_taskmanager),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size * 0.55f),
            )
        }
    }
}
