package com.dexadvanced.workspace

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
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
internal fun WorkspacePanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dark: Boolean = isSystemInDarkTheme(),
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    heading: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by WorkspaceController.uiState.collectAsStateWithLifecycle()
    val cardBorder = if (dark) CARD_BORDER_DARK else CARD_BORDER_LIGHT

    LaunchedEffect(shizuku) {
        WorkspaceController.ensureInitialized(context)
    }

    // Dialog states
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<WorkspaceProfile?>(null) }
    var deletingProfile by remember { mutableStateOf<WorkspaceProfile?>(null) }
    var showAppPicker by remember { mutableStateOf(false) }
    var assigningSlotIndex by remember { mutableStateOf<Int?>(null) }
    var editingCustomBoundsApp by remember { mutableStateOf<WorkspaceAppEntry?>(null) }
    var disconnectedDialogState by remember {
        mutableStateOf<WorkspaceLauncher.LaunchPreflightResult.DisplayUnavailable?>(null)
    }
    var overflowDialogState by remember {
        mutableStateOf<WorkspaceLauncher.LaunchPreflightResult.LayoutOverflow?>(null)
    }
    var appLimitDialogState by remember {
        mutableStateOf<WorkspaceLauncher.LaunchPreflightResult.AppLimitExceeded?>(null)
    }
    var captureSelectionApps by remember {
        mutableStateOf<List<WorkspaceAppEntry>?>(null)
    }
    var showShizukuDialog by remember { mutableStateOf(false) }
    var launchSummaryReport by remember { mutableStateOf<WorkspaceLaunchReport?>(null) }

    val selectedProfile = state.selectedProfile
    val layoutPlan = remember(selectedProfile?.layoutType, selectedProfile?.apps) {
        selectedProfile?.let { WorkspaceLayoutEngine.buildPlan(it) }
    }

    fun triggerLaunch() {
        val currentProfile = state.selectedProfile ?: return
        if (state.isLaunching) {
            host.showMessage(context.getString(R.string.ws_launch_already_running))
            return
        }
        scope.launch {
            when (val exec = WorkspaceController.launchCurrentProfile(context)) {
                is WorkspaceLauncher.LaunchExecutionResult.Blocked -> {
                    when (val reason = exec.reason) {
                        WorkspaceLauncher.LaunchPreflightResult.NoApps ->
                            host.showMessage(context.getString(R.string.ws_launch_no_apps))
                        is WorkspaceLauncher.LaunchPreflightResult.AppLimitExceeded ->
                            appLimitDialogState = reason
                        WorkspaceLauncher.LaunchPreflightResult.AlreadyRunning ->
                            host.showMessage(context.getString(R.string.ws_launch_already_running))
                        WorkspaceLauncher.LaunchPreflightResult.ShizukuRequired ->
                            showShizukuDialog = true
                        is WorkspaceLauncher.LaunchPreflightResult.LayoutOverflow ->
                            overflowDialogState = reason
                        is WorkspaceLauncher.LaunchPreflightResult.DisplayUnavailable ->
                            disconnectedDialogState = reason
                        is WorkspaceLauncher.LaunchPreflightResult.Ready -> Unit
                    }
                }
                is WorkspaceLauncher.LaunchExecutionResult.Completed -> {
                    val report = exec.report
                    if (report.allPlacedCleanly) {
                        host.showMessage(
                            context.getString(
                                R.string.ws_launch_all_success,
                                report.results.size,
                                report.targetDisplayName,
                            ),
                        )
                    } else {
                        launchSummaryReport = report
                    }
                }
            }
        }
    }

    fun triggerSaveLayout() {
        WorkspaceController.saveCurrentLayout(context)
            .onSuccess { host.showMessage(context.getString(R.string.ws_layout_saved)) }
            .onFailure { host.showMessage(context.getString(R.string.ws_layout_save_failed)) }
    }

    fun triggerCaptureLayout() {
        scope.launch {
            when (val result = WorkspaceController.captureCurrentLayoutIntoDraft(context)) {
                WorkspaceLauncher.CaptureLayoutResult.ShizukuRequired -> showShizukuDialog = true
                WorkspaceLauncher.CaptureLayoutResult.Unsupported ->
                    host.showMessage(context.getString(R.string.ws_capture_unsupported))
                is WorkspaceLauncher.CaptureLayoutResult.DisplayUnavailable -> {
                    disconnectedDialogState = WorkspaceLauncher.LaunchPreflightResult.DisplayUnavailable(
                        status = result.status,
                        availableDisplays = state.liveDisplays.filter { it.stateOn },
                    )
                }
                WorkspaceLauncher.CaptureLayoutResult.NoActiveWindows ->
                    host.showMessage(context.getString(R.string.ws_capture_empty))
                is WorkspaceLauncher.CaptureLayoutResult.TooManyWindows ->
                    captureSelectionApps = result.capturedApps
                is WorkspaceLauncher.CaptureLayoutResult.Captured ->
                    host.showMessage(context.getString(R.string.ws_capture_success, result.apps.size))
            }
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

            val profilesPane: @Composable (Modifier) -> Unit = { paneModifier ->
                ProfilesListCard(
                    modifier = paneModifier,
                    profiles = state.store.profiles,
                    selectedProfileId = selectedProfile?.id,
                    autoLaunchProfileId = state.store.autoLaunchProfileId,
                    draftAppCountOverride = selectedProfile?.let { it.id to it.apps.size },
                    cardBorder = cardBorder,
                    tooltip = tooltip,
                    onSelectProfile = { WorkspaceController.selectProfile(context, it) },
                    onToggleAutoLaunch = { profileId, enabled ->
                        WorkspaceController.setAutoLaunchProfile(context, profileId, enabled)
                    },
                    onCreateProfile = { showCreateDialog = true },
                )
            }

            val appsPane: @Composable (Modifier) -> Unit = { paneModifier ->
                WorkspaceAppsCard(
                    modifier = paneModifier,
                    profile = selectedProfile,
                    layoutPlan = layoutPlan,
                    appStatuses = state.appInstallStatuses,
                    cardBorder = cardBorder,
                    tooltip = tooltip,
                    onCommitAppOrder = { orderedKeys ->
                        WorkspaceController.reorderAppsByKeys(context, orderedKeys)
                    },
                    onSlotClick = { slotIdx -> assigningSlotIndex = slotIdx },
                    onEditCustomBounds = { app -> editingCustomBoundsApp = app },
                    onRemoveApp = { key -> WorkspaceController.removeApp(context, key) },
                    onOpenAppPicker = {
                        val current = state.selectedProfile ?: return@WorkspaceAppsCard
                        if (current.apps.size >= MAX_APPS_PER_PROFILE) {
                            host.showMessage(context.getString(R.string.ws_app_limit_message))
                            return@WorkspaceAppsCard
                        }
                        WorkspaceController.refreshInstalledCatalog(context)
                        showAppPicker = true
                    },
                )
            }

            val detailPane: @Composable (Modifier) -> Unit = { paneModifier ->
                ProfileDetailCard(
                    modifier = paneModifier,
                    profile = selectedProfile,
                    layoutPlan = layoutPlan,
                    liveDisplays = state.liveDisplays,
                    appStatuses = state.appInstallStatuses,
                    canCaptureCurrentLayout = state.canCaptureCurrentLayout,
                    isLaunching = state.isLaunching,
                    launchProgressIndex = state.launchProgressIndex,
                    launchProgressTotal = state.launchProgressTotal,
                    cardBorder = cardBorder,
                    tooltip = tooltip,
                    onCreateProfile = { showCreateDialog = true },
                    onEditProfile = { editingProfile = it },
                    onDuplicateProfile = { profile ->
                        val copyName = context.getString(R.string.ws_copy_suffix, profile.name)
                        WorkspaceController.duplicateProfile(context, profile.id, copyName)
                    },
                    onCaptureCurrentLayout = ::triggerCaptureLayout,
                    onDeleteProfile = { deletingProfile = it },
                    onSelectDisplayConfig = { WorkspaceController.setTargetDisplay(context, it) },
                    onSelectLayoutType = { WorkspaceController.setLayoutType(context, it) },
                    onSlotClick = { slotIdx -> assigningSlotIndex = slotIdx },
                    onEditCustomBounds = { app -> editingCustomBoundsApp = app },
                    onCustomBoundsChange = { key, rect ->
                        WorkspaceController.updateCustomBounds(context, key, rect)
                    },
                    onLaunchWorkspace = ::triggerLaunch,
                    onSaveLayout = ::triggerSaveLayout,
                )
            }

            if (isTwoColumn) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(COLUMN_HORIZONTAL_SPACING),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(0.38f),
                        verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                    ) {
                        profilesPane(Modifier.fillMaxWidth())
                        appsPane(Modifier.fillMaxWidth())
                    }
                    detailPane(Modifier.weight(0.62f))
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
                ) {
                    profilesPane(Modifier.fillMaxWidth())
                    appsPane(Modifier.fillMaxWidth())
                    detailPane(Modifier.fillMaxWidth())
                }
            }
        }
    }

    // --- Dialogs ---

    if (showCreateDialog) {
        ProfileEditorDialog(
            title = stringResource(R.string.ws_create_profile),
            initialName = "",
            initialIcon = WorkspaceIcon.GENERAL,
            cardBorder = cardBorder,
            onDismiss = { showCreateDialog = false },
            onConfirm = { name, icon ->
                WorkspaceController.createProfile(context, name, icon)
                showCreateDialog = false
            },
        )
    }

    editingProfile?.let { target ->
        ProfileEditorDialog(
            title = stringResource(R.string.ws_edit_profile),
            initialName = target.name,
            initialIcon = target.icon,
            cardBorder = cardBorder,
            onDismiss = { editingProfile = null },
            onConfirm = { name, icon ->
                WorkspaceController.updateProfileMetadata(context, target.id, name, icon)
                editingProfile = null
            },
        )
    }

    deletingProfile?.let { target ->
        DeleteProfileConfirmDialog(
            profileName = target.name,
            onDismiss = { deletingProfile = null },
            onConfirm = {
                WorkspaceController.deleteProfile(context, target.id)
                deletingProfile = null
            },
        )
    }

    if (showAppPicker && selectedProfile != null) {
        val existingKeys = remember(selectedProfile.apps) {
            selectedProfile.apps.mapTo(HashSet()) { it.componentKey }
        }
        val remainingSlots = WorkspaceStore.remainingAppCapacity(selectedProfile)
        AppPickerDialog(
            catalog = state.installedCatalog,
            loading = state.loadingCatalog,
            catalogComplete = state.catalogComplete,
            existingKeys = existingKeys,
            remainingSlots = remainingSlots,
            cardBorder = cardBorder,
            onManageShizuku = { host.manageShizuku() },
            onDismiss = { showAppPicker = false },
            onConfirm = { chosen ->
                WorkspaceController.addApps(context, chosen)
                showAppPicker = false
            },
        )
    }

    val activeSlotIdx = assigningSlotIndex
    if (activeSlotIdx != null && selectedProfile != null && layoutPlan != null) {
        val currentOccupant = layoutPlan.slots.firstOrNull { it.slotIndex == activeSlotIdx }?.app?.componentKey
        SlotAssignmentDialog(
            slotIndex = activeSlotIdx,
            currentAppKey = currentOccupant,
            apps = selectedProfile.apps,
            onDismiss = { assigningSlotIndex = null },
            onAssign = { key ->
                WorkspaceController.assignAppToSlot(context, activeSlotIdx, key)
                assigningSlotIndex = null
            },
        )
    }

    editingCustomBoundsApp?.let { targetApp ->
        val currentRect = targetApp.customBounds
            ?: layoutPlan?.slots?.firstOrNull { it.app?.componentKey == targetApp.componentKey }?.normalizedRect
            ?: NormalizedRect.FULL
        CustomBoundsDialog(
            app = targetApp,
            initialRect = currentRect,
            onDismiss = { editingCustomBoundsApp = null },
            onApply = { rect ->
                if (selectedProfile?.layoutType != WindowLayoutType.CUSTOM) {
                    WorkspaceController.setLayoutType(context, WindowLayoutType.CUSTOM)
                }
                WorkspaceController.updateCustomBounds(context, targetApp.componentKey, rect)
                editingCustomBoundsApp = null
            },
        )
    }

    disconnectedDialogState?.let { disc ->
        DisconnectedDisplayDialog(
            status = disc.status,
            availableDisplays = disc.availableDisplays,
            cardBorder = cardBorder,
            onDismiss = { disconnectedDialogState = null },
            onSelectDisplay = { chosen ->
                WorkspaceController.setTargetDisplay(context, WorkspaceDisplayResolver.toConfig(chosen))
                disconnectedDialogState = null
            },
        )
    }

    overflowDialogState?.let { overflow ->
        val recommended = WorkspaceLayoutEngine.recommendedLayoutForCount(overflow.appCount)
        LayoutOverflowDialog(
            appCount = overflow.appCount,
            slotCount = overflow.slotCount,
            recommendedLayout = recommended,
            onDismiss = { overflowDialogState = null },
            onSwitchToRecommended = {
                WorkspaceController.setLayoutType(context, recommended)
                overflowDialogState = null
            },
            onSwitchToCustom = {
                WorkspaceController.setLayoutType(context, WindowLayoutType.CUSTOM)
                overflowDialogState = null
            },
        )
    }

    appLimitDialogState?.let { limitErr ->
        AppLimitExceededDialog(
            appCount = limitErr.appCount,
            maxAllowed = limitErr.maxAllowed,
            onDismiss = { appLimitDialogState = null },
        )
    }

    captureSelectionApps?.let { capturedList ->
        CaptureWindowSelectionDialog(
            capturedApps = capturedList,
            maxAllowed = MAX_APPS_PER_PROFILE,
            onDismiss = { captureSelectionApps = null },
            onConfirm = { chosen ->
                if (WorkspaceController.applyCapturedApps(context, chosen)) {
                    host.showMessage(context.getString(R.string.ws_capture_success, chosen.size))
                }
                captureSelectionApps = null
            },
        )
    }

    if (showShizukuDialog) {
        ShizukuRequiredDialog(
            onDismiss = { showShizukuDialog = false },
            onOpenShizuku = {
                showShizukuDialog = false
                host.manageShizuku()
            },
        )
    }

    launchSummaryReport?.let { report ->
        LaunchSummaryDialog(
            report = report,
            onDismiss = { launchSummaryReport = null },
        )
    }
}

@Composable
private fun ProfilesListCard(
    modifier: Modifier,
    profiles: List<WorkspaceProfile>,
    selectedProfileId: String?,
    autoLaunchProfileId: String?,
    draftAppCountOverride: Pair<String, Int>?,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onSelectProfile: (String) -> Unit,
    onToggleAutoLaunch: (profileId: String, enabled: Boolean) -> Unit,
    onCreateProfile: () -> Unit,
) {
    val autoLaunchLabel = stringResource(R.string.ws_auto_launch_dex_tooltip)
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
                text = stringResource(R.string.ws_profiles),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            if (profiles.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.ws_empty_profiles_title),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    profiles.forEach { profile ->
                        val isSelected = profile.id == selectedProfileId
                        val isAutoLaunch = profile.id == autoLaunchProfileId
                        val appCount = if (draftAppCountOverride?.first == profile.id) {
                            draftAppCountOverride.second
                        } else {
                            profile.apps.size
                        }
                        val countLabel = when (appCount) {
                            0 -> stringResource(R.string.ws_app_count_zero)
                            1 -> stringResource(R.string.ws_app_count_one)
                            else -> stringResource(R.string.ws_app_count_many, appCount)
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onSelectProfile(profile.id) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                            border = BorderStroke(
                                width = if (isSelected) 1.5.dp else 1.dp,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else cardBorder,
                            ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(
                                            if (isSelected) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.secondaryContainer,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(profile.icon.drawableRes()),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = if (isSelected) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = profile.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = countLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                tooltip(autoLaunchLabel) {
                                    Switch(
                                        checked = isAutoLaunch,
                                        onCheckedChange = { checked ->
                                            onToggleAutoLaunch(profile.id, checked)
                                        },
                                        modifier = Modifier.semantics {
                                            contentDescription = "$autoLaunchLabel: ${profile.name}"
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onCreateProfile,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_ws_add),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.ws_create_profile),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceAppsCard(
    modifier: Modifier,
    profile: WorkspaceProfile?,
    layoutPlan: WorkspaceLayoutEngine.LayoutPlan?,
    appStatuses: Map<String, AppInstallStatus>,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onCommitAppOrder: (orderedKeys: List<String>) -> Unit,
    onSlotClick: (slotIndex: Int) -> Unit,
    onEditCustomBounds: (WorkspaceAppEntry) -> Unit,
    onRemoveApp: (componentKey: String) -> Unit,
    onOpenAppPicker: () -> Unit,
) {
    val appCount = profile?.apps?.size ?: 0
    val exceedsLimit = appCount > MAX_APPS_PER_PROFILE
    val canAddApps = profile != null && appCount < MAX_APPS_PER_PROFILE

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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.ws_apps),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$appCount/$MAX_APPS_PER_PROFILE",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (exceedsLimit) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                )
            }

            if (exceedsLimit) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_ws_warning),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = stringResource(R.string.ws_app_limit_message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            when {
                profile == null -> {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                        border = BorderStroke(1.dp, cardBorder),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 20.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.ws_select_profile_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                profile.apps.isEmpty() -> {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                        border = BorderStroke(1.dp, cardBorder),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 18.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.ws_empty_apps),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                else -> {
                    val slotIndexByKey = remember(layoutPlan) {
                        layoutPlan?.assignedApps
                            ?.mapNotNull { slot -> slot.app?.componentKey?.let { it to slot.slotIndex } }
                            ?.toMap()
                            .orEmpty()
                    }
                    ReorderableAppList(
                        profileId = profile.id,
                        apps = profile.apps,
                        layoutType = profile.layoutType,
                        slotIndexByKey = slotIndexByKey,
                        appStatuses = appStatuses,
                        cardBorder = cardBorder,
                        tooltip = tooltip,
                        onCommitOrder = onCommitAppOrder,
                        onEditRegion = { app ->
                            if (profile.layoutType == WindowLayoutType.CUSTOM) {
                                onEditCustomBounds(app)
                            } else {
                                val currentSlot = slotIndexByKey[app.componentKey] ?: 0
                                onSlotClick(currentSlot)
                            }
                        },
                        onRemove = onRemoveApp,
                    )
                }
            }

            OutlinedButton(
                onClick = onOpenAppPicker,
                enabled = canAddApps,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_ws_add),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.ws_add_apps),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ProfileDetailCard(
    modifier: Modifier,
    profile: WorkspaceProfile?,
    layoutPlan: WorkspaceLayoutEngine.LayoutPlan?,
    liveDisplays: List<LiveDisplayInfo>,
    appStatuses: Map<String, AppInstallStatus>,
    canCaptureCurrentLayout: Boolean,
    isLaunching: Boolean,
    launchProgressIndex: Int,
    launchProgressTotal: Int,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onCreateProfile: () -> Unit,
    onEditProfile: (WorkspaceProfile) -> Unit,
    onDuplicateProfile: (WorkspaceProfile) -> Unit,
    onCaptureCurrentLayout: () -> Unit,
    onDeleteProfile: (WorkspaceProfile) -> Unit,
    onSelectDisplayConfig: (TargetDisplayConfig) -> Unit,
    onSelectLayoutType: (WindowLayoutType) -> Unit,
    onSlotClick: (slotIndex: Int) -> Unit,
    onEditCustomBounds: (WorkspaceAppEntry) -> Unit,
    onCustomBoundsChange: (componentKey: String, NormalizedRect) -> Unit,
    onLaunchWorkspace: () -> Unit,
    onSaveLayout: () -> Unit,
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
        if (profile == null || layoutPlan == null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(CARD_PADDING)
                    .padding(vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.ws_select_profile_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onCreateProfile,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ws_add),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.ws_create_profile))
                }
            }
            return@Card
        }

        val resolvedDisplay = remember(profile.targetDisplay, liveDisplays) {
            WorkspaceDisplayResolver.resolveTargetDisplay(profile.targetDisplay, liveDisplays)
        }
        val previewAspectRatio = resolvedDisplay.display?.aspectRatio ?: profile.targetDisplay.previewAspectRatio

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
        ) {
            // 1. Profile name + Edit name button + Options menu
            var menuExpanded by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(profile.icon.drawableRes()),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                tooltip(stringResource(R.string.ws_edit_name_tooltip)) {
                    IconButton(onClick = { onEditProfile(profile) }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_ws_edit),
                            contentDescription = stringResource(R.string.ws_edit_profile),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Box {
                    tooltip(stringResource(R.string.ws_options_tooltip)) {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ws_more),
                                contentDescription = stringResource(R.string.ws_options_tooltip),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ws_edit_profile)) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_edit),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onEditProfile(profile)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ws_duplicate_profile)) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_copy),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDuplicateProfile(profile)
                            },
                        )
                        if (canCaptureCurrentLayout) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ws_capture_current_layout)) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_ws_layout),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    onCaptureCurrentLayout()
                                },
                            )
                        }
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.ws_delete_profile),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_delete),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDeleteProfile(profile)
                            },
                        )
                    }
                }
            }

            // 2. Target display (left) + Window layout dropdown (right) in one 50:50 row
            val fontScale = LocalDensity.current.fontScale
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val sideBySide = maxWidth >= 320.dp && fontScale < 1.35f
                if (sideBySide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        TargetDisplaySelector(
                            modifier = Modifier.weight(1f),
                            config = profile.targetDisplay,
                            resolved = resolvedDisplay,
                            liveDisplays = liveDisplays,
                            cardBorder = cardBorder,
                            onSelect = onSelectDisplayConfig,
                        )
                        WindowLayoutSelector(
                            modifier = Modifier.weight(1f),
                            layoutType = profile.layoutType,
                            cardBorder = cardBorder,
                            onSelect = onSelectLayoutType,
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TargetDisplaySelector(
                            modifier = Modifier.fillMaxWidth(),
                            config = profile.targetDisplay,
                            resolved = resolvedDisplay,
                            liveDisplays = liveDisplays,
                            cardBorder = cardBorder,
                            onSelect = onSelectDisplayConfig,
                        )
                        WindowLayoutSelector(
                            modifier = Modifier.fillMaxWidth(),
                            layoutType = profile.layoutType,
                            cardBorder = cardBorder,
                            onSelect = onSelectLayoutType,
                        )
                    }
                }
            }

            // 3. Aspect-ratio-accurate window layout preview
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                WorkspaceLayoutPreview(
                    profile = profile,
                    plan = layoutPlan,
                    aspectRatio = previewAspectRatio,
                    cardBorder = cardBorder,
                    appStatuses = appStatuses,
                    onSlotClick = onSlotClick,
                    onCustomAppClick = onEditCustomBounds,
                    onCustomBoundsChange = onCustomBoundsChange,
                )

                if (layoutPlan.hasOverflow) {
                    val recommended = WorkspaceLayoutEngine.recommendedLayoutForCount(profile.apps.size)
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ws_warning),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.error,
                            )
                            Text(
                                text = stringResource(
                                    R.string.ws_overflow_notice,
                                    layoutPlan.overflowApps.size,
                                    profile.layoutType.slotCount,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onSelectLayoutType(recommended) }) {
                                Text(stringResource(R.string.ws_overflow_switch_layout))
                            }
                        }
                    }
                }
            }

            // 4. Action button row: Launch workspace (primary) + Save layout (outlined), equal width in one row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    tooltip(stringResource(R.string.ws_launch_workspace_tooltip)) {
                        Button(
                            onClick = onLaunchWorkspace,
                            enabled = !isLaunching && profile.apps.isNotEmpty(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                        ) {
                            if (isLaunching) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                                val progressLabel = if (launchProgressTotal > 0 && launchProgressIndex > 0) {
                                    "${stringResource(R.string.ws_launching)} ($launchProgressIndex/$launchProgressTotal)"
                                } else {
                                    stringResource(R.string.ws_launching)
                                }
                                Text(
                                    text = progressLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_launch),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.ws_launch_workspace),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f)) {
                    tooltip(stringResource(R.string.ws_save_layout_tooltip)) {
                        OutlinedButton(
                            onClick = onSaveLayout,
                            enabled = !isLaunching,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ws_save),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.ws_save_layout),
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

@Composable
private fun TargetDisplaySelector(
    modifier: Modifier = Modifier,
    config: TargetDisplayConfig,
    resolved: WorkspaceDisplayResolver.ResolveOutcome,
    liveDisplays: List<LiveDisplayInfo>,
    cardBorder: Color,
    onSelect: (TargetDisplayConfig) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    val selectedTitle = when (config.policy) {
        TargetDisplayPolicy.ACTIVE_DEX -> {
            val activeName = resolved.display?.name
            if (activeName != null) {
                "${stringResource(R.string.ws_display_active_dex)} · $activeName"
            } else {
                stringResource(R.string.ws_display_active_dex)
            }
        }
        TargetDisplayPolicy.SPECIFIC_DISPLAY -> {
            val active = resolved.display
            val baseName = active?.name ?: config.displayName.ifBlank { stringResource(config.kind.labelRes()) }
            if (resolved.status == WorkspaceDisplayResolver.ResolveStatus.RESOLVED && active != null) {
                "$baseName · ${active.widthPx}×${active.heightPx}"
            } else {
                "$baseName (${stringResource(R.string.ws_display_disconnected_suffix)})"
            }
        }
    }

    val isDisconnected = config.policy == TargetDisplayPolicy.SPECIFIC_DISPLAY &&
        resolved.status != WorkspaceDisplayResolver.ResolveStatus.RESOLVED

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.ws_target_display),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { expanded = true },
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isDisconnected) MaterialTheme.colorScheme.error else cardBorder,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        painter = painterResource(if (isDisconnected) R.drawable.ic_ws_warning else R.drawable.ic_ws_display),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = if (isDisconnected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = selectedTitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isDisconnected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        painter = painterResource(R.drawable.ic_ws_arrow_down),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(stringResource(R.string.ws_display_active_dex))
                            if (config.policy == TargetDisplayPolicy.ACTIVE_DEX) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(TargetDisplayConfig.DEFAULT_ACTIVE_DEX)
                    },
                )
                if (liveDisplays.isNotEmpty()) {
                    HorizontalDivider()
                    liveDisplays.forEach { display ->
                        val selected = config.policy == TargetDisplayPolicy.SPECIFIC_DISPLAY &&
                            resolved.display?.displayId == display.displayId
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = display.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                    Text(
                                        text = "${stringResource(display.kind.labelRes())} · ${display.widthPx}×${display.heightPx}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            trailingIcon = if (selected) {
                                {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_ws_check),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            } else null,
                            onClick = {
                                expanded = false
                                onSelect(WorkspaceDisplayResolver.toConfig(display))
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WindowLayoutSelector(
    modifier: Modifier = Modifier,
    layoutType: WindowLayoutType,
    cardBorder: Color,
    onSelect: (WindowLayoutType) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.ws_window_layout),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { expanded = true },
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    width = 1.dp,
                    color = cardBorder,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ws_layout),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(layoutType.labelRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        painter = painterResource(R.drawable.ic_ws_arrow_down),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                WindowLayoutType.entries.forEach { option ->
                    val selected = option == layoutType
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(option.labelRes()),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        },
                        trailingIcon = if (selected) {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        } else null,
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                    )
                }
            }
        }
    }
}

private val REORDER_ROW_SPACING = 8.dp
private val REORDER_SPRING = spring<Float>(
    dampingRatio = 0.88f,
    stiffness = 540f,
)

internal object AppReorderMath {
    fun computeTopOffsets(
        order: List<String>,
        heightsPx: Map<String, Int>,
        fallbackHeightPx: Int,
        spacingPx: Float,
    ): Map<String, Float> {
        val out = LinkedHashMap<String, Float>(order.size)
        val safeFallback = fallbackHeightPx.coerceAtLeast(1)
        var y = 0f
        for (i in order.indices) {
            val key = order[i]
            out[key] = y
            y += (heightsPx[key] ?: safeFallback).coerceAtLeast(1)
            if (i < order.lastIndex) y += spacingPx
        }
        return out
    }

    fun totalHeightPx(
        order: List<String>,
        heightsPx: Map<String, Int>,
        fallbackHeightPx: Int,
        spacingPx: Float,
    ): Float {
        if (order.isEmpty()) return 0f
        val safeFallback = fallbackHeightPx.coerceAtLeast(1)
        var total = 0f
        for (i in order.indices) {
            total += (heightsPx[order[i]] ?: safeFallback).coerceAtLeast(1)
            if (i < order.lastIndex) total += spacingPx
        }
        return total
    }

    fun clampDragOffset(
        draggedKey: String,
        baseTopPx: Float,
        rawOffsetY: Float,
        order: List<String>,
        heightsPx: Map<String, Int>,
        fallbackHeightPx: Int,
        spacingPx: Float,
        overshootPx: Float = 8f,
    ): Float {
        val draggedH = (heightsPx[draggedKey] ?: fallbackHeightPx).coerceAtLeast(1).toFloat()
        val listHeight = totalHeightPx(order, heightsPx, fallbackHeightPx, spacingPx)
        val minOffset = -baseTopPx - overshootPx
        val maxOffset = (listHeight - (baseTopPx + draggedH)).coerceAtLeast(0f) + overshootPx
        return rawOffsetY.coerceIn(minOffset, maxOffset)
    }

    fun computeTargetOrder(
        currentOrder: List<String>,
        draggedKey: String,
        baseTopPx: Float,
        dragOffsetY: Float,
        heightsPx: Map<String, Int>,
        fallbackHeightPx: Int,
        spacingPx: Float,
    ): List<String> {
        val startIdx = currentOrder.indexOf(draggedKey)
        if (startIdx < 0 || currentOrder.size <= 1) return currentOrder
        val safeFallback = fallbackHeightPx.coerceAtLeast(1)
        val draggedH = (heightsPx[draggedKey] ?: safeFallback).coerceAtLeast(1).toFloat()
        val draggedCenterY = baseTopPx + dragOffsetY + draggedH / 2f

        val working = currentOrder.toMutableList()
        var idx = startIdx

        while (idx < working.lastIndex) {
            val tops = computeTopOffsets(working, heightsPx, safeFallback, spacingPx)
            val nextKey = working[idx + 1]
            val nextH = (heightsPx[nextKey] ?: safeFallback).coerceAtLeast(1).toFloat()
            val nextCenterY = (tops[nextKey] ?: 0f) + nextH / 2f
            if (draggedCenterY > nextCenterY) {
                working[idx] = nextKey
                working[idx + 1] = draggedKey
                idx++
            } else {
                break
            }
        }

        while (idx > 0) {
            val tops = computeTopOffsets(working, heightsPx, safeFallback, spacingPx)
            val prevKey = working[idx - 1]
            val prevH = (heightsPx[prevKey] ?: safeFallback).coerceAtLeast(1).toFloat()
            val prevCenterY = (tops[prevKey] ?: 0f) + prevH / 2f
            if (draggedCenterY < prevCenterY) {
                working[idx] = prevKey
                working[idx - 1] = draggedKey
                idx--
            } else {
                break
            }
        }

        return working
    }

    fun moveOrderByDelta(order: List<String>, key: String, deltaIndex: Int): List<String> {
        val from = order.indexOf(key)
        if (from < 0 || order.size <= 1) return order
        val to = (from + deltaIndex).coerceIn(0, order.lastIndex)
        if (to == from) return order
        val next = order.toMutableList()
        val item = next.removeAt(from)
        next.add(to, item)
        return next
    }
}

@Composable
private fun ReorderableAppList(
    profileId: String,
    apps: List<WorkspaceAppEntry>,
    layoutType: WindowLayoutType,
    slotIndexByKey: Map<String, Int>,
    appStatuses: Map<String, AppInstallStatus>,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onCommitOrder: (orderedKeys: List<String>) -> Unit,
    onEditRegion: (WorkspaceAppEntry) -> Unit,
    onRemove: (componentKey: String) -> Unit,
) {
    val density = LocalDensity.current
    val spacingPx = with(density) { REORDER_ROW_SPACING.toPx() }
    val fallbackRowHeightPx = with(density) { 54.dp.roundToPx() }
    val scope = rememberCoroutineScope()

    val currentKeys = remember(apps) { apps.map { it.componentKey } }
    val latestKeys by rememberUpdatedState(currentKeys)
    val latestOnCommitOrder by rememberUpdatedState(onCommitOrder)

    val itemHeightsPx = remember(profileId) { mutableStateMapOf<String, Int>() }
    val itemOffsets = remember(profileId) { mutableMapOf<String, Animatable<Float, AnimationVector1D>>() }
    fun animFor(componentKey: String): Animatable<Float, AnimationVector1D> =
        itemOffsets.getOrPut(componentKey) { Animatable(0f) }

    var draggingKey by remember(profileId) { mutableStateOf<String?>(null) }
    var settlingKey by remember(profileId) { mutableStateOf<String?>(null) }
    var dragOffsetY by remember(profileId) { mutableFloatStateOf(0f) }
    var targetOrder by remember(profileId) { mutableStateOf<List<String>>(emptyList()) }
    var pendingCommitOrder by remember(profileId) { mutableStateOf<List<String>?>(null) }
    var pendingArrowOrder by remember(profileId) { mutableStateOf<List<String>?>(null) }
    var pendingArrowDeltas by remember(profileId) { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var settleJob by remember(profileId) { mutableStateOf<Job?>(null) }

    // Clean up removed keys or external list mutations safely.
    LaunchedEffect(profileId, currentKeys) {
        val keySet = currentKeys.toSet()
        itemHeightsPx.keys.retainAll(keySet)
        itemOffsets.keys.retainAll(keySet)
        if (draggingKey != null && draggingKey !in keySet) {
            draggingKey = null
            dragOffsetY = 0f
            targetOrder = emptyList()
        }
    }

    // Animate non-dragged rows smoothly into their temporary positions while dragging.
    LaunchedEffect(draggingKey, targetOrder) {
        val activeKey = draggingKey ?: return@LaunchedEffect
        val baseKeys = latestKeys
        if (targetOrder.size != baseKeys.size) return@LaunchedEffect
        val baseTops = AppReorderMath.computeTopOffsets(baseKeys, itemHeightsPx, fallbackRowHeightPx, spacingPx)
        val targetTops = AppReorderMath.computeTopOffsets(targetOrder, itemHeightsPx, fallbackRowHeightPx, spacingPx)
        baseKeys.forEach { key ->
            if (key != activeKey) {
                val desired = (targetTops[key] ?: 0f) - (baseTops[key] ?: 0f)
                launch {
                    animFor(key).animateTo(desired, REORDER_SPRING)
                }
            }
        }
    }

    // Zero-flicker handoff right after drag commit arrives in `apps`.
    val justCommittedDrag = pendingCommitOrder != null && pendingCommitOrder == currentKeys
    LaunchedEffect(currentKeys, pendingCommitOrder) {
        if (pendingCommitOrder != null && pendingCommitOrder == currentKeys) {
            itemOffsets.values.forEach { it.snapTo(0f) }
            pendingCommitOrder = null
            settlingKey = null
            targetOrder = emptyList()
            dragOffsetY = 0f
        }
    }

    // Zero-flicker spring slide animation when arrow buttons reorder items.
    LaunchedEffect(currentKeys, pendingArrowOrder) {
        if (pendingArrowOrder != null && pendingArrowOrder == currentKeys) {
            val deltas = pendingArrowDeltas
            pendingArrowOrder = null
            pendingArrowDeltas = emptyMap()
            deltas.forEach { (key, delta) ->
                launch {
                    val anim = animFor(key)
                    anim.snapTo(anim.value + delta)
                    anim.animateTo(0f, REORDER_SPRING)
                }
            }
        }
    }

    fun moveByArrow(componentKey: String, deltaIndex: Int) {
        if (draggingKey != null) return
        val baseKeys = if (settlingKey != null) {
            settleJob?.cancel()
            settleJob = null
            val resolved = pendingCommitOrder
                ?: targetOrder.takeIf { it.size == latestKeys.size }
                ?: latestKeys
            settlingKey = null
            pendingCommitOrder = null
            targetOrder = emptyList()
            dragOffsetY = 0f
            scope.launch { itemOffsets.values.forEach { it.snapTo(0f) } }
            resolved
        } else {
            pendingArrowOrder?.takeIf { it.size == latestKeys.size } ?: latestKeys
        }

        val nextOrder = AppReorderMath.moveOrderByDelta(baseKeys, componentKey, deltaIndex)
        if (nextOrder == baseKeys) return

        val oldTops = AppReorderMath.computeTopOffsets(baseKeys, itemHeightsPx, fallbackRowHeightPx, spacingPx)
        val newTops = AppReorderMath.computeTopOffsets(nextOrder, itemHeightsPx, fallbackRowHeightPx, spacingPx)
        val stepDeltas = HashMap<String, Float>()
        for (k in nextOrder) {
            val d = (oldTops[k] ?: 0f) - (newTops[k] ?: 0f)
            if (abs(d) > 0.5f) {
                stepDeltas[k] = d
            }
        }
        val merged = HashMap<String, Float>(pendingArrowDeltas)
        stepDeltas.forEach { (k, d) -> merged[k] = (merged[k] ?: 0f) + d }
        pendingArrowOrder = nextOrder
        pendingArrowDeltas = merged
        latestOnCommitOrder(nextOrder)
    }

    Column(verticalArrangement = Arrangement.spacedBy(REORDER_ROW_SPACING)) {
        apps.forEachIndexed { index, app ->
            key(app.componentKey) {
                val status = appStatuses[app.componentKey] ?: AppInstallStatus.INSTALLED
                val unavailable = status == AppInstallStatus.UNINSTALLED
                val isDragging = draggingKey == app.componentKey
                val isSettling = settlingKey == app.componentKey && !justCommittedDrag
                val isElevated = isDragging || isSettling
                val assignedSlot = slotIndexByKey[app.componentKey]
                val rowAnim = animFor(app.componentKey)

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { size ->
                            if (size.height > 0 && itemHeightsPx[app.componentKey] != size.height) {
                                itemHeightsPx[app.componentKey] = size.height
                            }
                        }
                        .zIndex(
                            when {
                                isElevated -> 2f
                                abs(rowAnim.value) > 0.5f -> 1f
                                else -> 0f
                            },
                        )
                        .graphicsLayer {
                            translationY = when {
                                justCommittedDrag -> 0f
                                isDragging -> dragOffsetY
                                else -> {
                                    val arrowOffset = if (pendingArrowOrder == currentKeys) {
                                        pendingArrowDeltas[app.componentKey] ?: 0f
                                    } else {
                                        0f
                                    }
                                    rowAnim.value + arrowOffset
                                }
                            }
                        },
                    shape = RoundedCornerShape(10.dp),
                    shadowElevation = if (isElevated) 6.dp else 0.dp,
                    color = when {
                        unavailable -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                        isElevated -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                    },
                    border = BorderStroke(
                        width = if (isElevated) 1.5.dp else 1.dp,
                        color = when {
                            unavailable -> MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                            isElevated -> MaterialTheme.colorScheme.primary
                            else -> cardBorder
                        },
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        // Drag-to-reorder handle (claims drag before parent verticalScroll)
                        tooltip(stringResource(R.string.ws_drag_reorder_tooltip)) {
                            Box(
                                modifier = Modifier
                                    .size(width = 32.dp, height = 36.dp)
                                    .pointerInput(profileId, app.componentKey) {
                                        detectDragGestures(
                                            onDragStart = {
                                                settleJob?.cancel()
                                                settleJob = null
                                                if (pendingCommitOrder != null) {
                                                    pendingCommitOrder = null
                                                }
                                                settlingKey = null
                                                pendingArrowOrder = null
                                                pendingArrowDeltas = emptyMap()
                                                scope.launch {
                                                    itemOffsets.values.forEach { it.snapTo(0f) }
                                                }
                                                draggingKey = app.componentKey
                                                dragOffsetY = 0f
                                                targetOrder = latestKeys
                                            },
                                            onDragEnd = {
                                                val activeKey = draggingKey ?: return@detectDragGestures
                                                val baseKeys = latestKeys
                                                val finalOrder = targetOrder.takeIf { it.size == baseKeys.size } ?: baseKeys
                                                val baseTops = AppReorderMath.computeTopOffsets(
                                                    baseKeys,
                                                    itemHeightsPx,
                                                    fallbackRowHeightPx,
                                                    spacingPx,
                                                )
                                                val targetTops = AppReorderMath.computeTopOffsets(
                                                    finalOrder,
                                                    itemHeightsPx,
                                                    fallbackRowHeightPx,
                                                    spacingPx,
                                                )
                                                val finalDelta = (targetTops[activeKey] ?: 0f) - (baseTops[activeKey] ?: 0f)
                                                val startOffset = dragOffsetY
                                                settlingKey = activeKey
                                                draggingKey = null
                                                dragOffsetY = 0f

                                                settleJob = scope.launch {
                                                    val dragAnim = animFor(activeKey)
                                                    dragAnim.snapTo(startOffset)
                                                    // Ensure sibling animations reach their exact targets before handoff
                                                    baseKeys.forEach { k ->
                                                        if (k != activeKey) {
                                                            val desired = (targetTops[k] ?: 0f) - (baseTops[k] ?: 0f)
                                                            launch { animFor(k).animateTo(desired, REORDER_SPRING) }
                                                        }
                                                    }
                                                    dragAnim.animateTo(finalDelta, REORDER_SPRING)
                                                    if (finalOrder != latestKeys) {
                                                        pendingCommitOrder = finalOrder
                                                        latestOnCommitOrder(finalOrder)
                                                    } else {
                                                        itemOffsets.values.forEach { it.snapTo(0f) }
                                                        settlingKey = null
                                                        targetOrder = emptyList()
                                                    }
                                                }
                                            },
                                            onDragCancel = {
                                                val activeKey = draggingKey ?: return@detectDragGestures
                                                val baseKeys = latestKeys
                                                val startOffset = dragOffsetY
                                                targetOrder = baseKeys
                                                settlingKey = activeKey
                                                draggingKey = null
                                                dragOffsetY = 0f

                                                settleJob = scope.launch {
                                                    val dragAnim = animFor(activeKey)
                                                    dragAnim.snapTo(startOffset)
                                                    baseKeys.forEach { k ->
                                                        if (k != activeKey) {
                                                            launch { animFor(k).animateTo(0f, REORDER_SPRING) }
                                                        }
                                                    }
                                                    dragAnim.animateTo(0f, REORDER_SPRING)
                                                    itemOffsets.values.forEach { it.snapTo(0f) }
                                                    settlingKey = null
                                                    targetOrder = emptyList()
                                                }
                                            },
                                            onDrag = { change, dragAmount ->
                                                change.consume()
                                                val activeKey = draggingKey ?: return@detectDragGestures
                                                val baseKeys = latestKeys
                                                val baseTops = AppReorderMath.computeTopOffsets(
                                                    baseKeys,
                                                    itemHeightsPx,
                                                    fallbackRowHeightPx,
                                                    spacingPx,
                                                )
                                                val baseTop = baseTops[activeKey] ?: 0f
                                                val clamped = AppReorderMath.clampDragOffset(
                                                    draggedKey = activeKey,
                                                    baseTopPx = baseTop,
                                                    rawOffsetY = dragOffsetY + dragAmount.y,
                                                    order = baseKeys,
                                                    heightsPx = itemHeightsPx,
                                                    fallbackHeightPx = fallbackRowHeightPx,
                                                    spacingPx = spacingPx,
                                                )
                                                dragOffsetY = clamped
                                                val currentWorking = targetOrder.takeIf { it.size == baseKeys.size } ?: baseKeys
                                                val nextTarget = AppReorderMath.computeTargetOrder(
                                                    currentOrder = currentWorking,
                                                    draggedKey = activeKey,
                                                    baseTopPx = baseTop,
                                                    dragOffsetY = clamped,
                                                    heightsPx = itemHeightsPx,
                                                    fallbackHeightPx = fallbackRowHeightPx,
                                                    spacingPx = spacingPx,
                                                )
                                                if (nextTarget != targetOrder) {
                                                    targetOrder = nextTarget
                                                }
                                            },
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_drag),
                                    contentDescription = stringResource(R.string.ws_drag_reorder_tooltip),
                                    modifier = Modifier.size(18.dp),
                                    tint = if (isElevated) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        AppIconImage(
                            packageName = app.packageName,
                            className = app.className,
                            label = app.label,
                            size = 30.dp,
                            unavailable = unavailable,
                        )

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = app.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (unavailable) MaterialTheme.colorScheme.onErrorContainer
                                else MaterialTheme.colorScheme.onSurface,
                            )
                            val subtitle = when {
                                unavailable -> stringResource(R.string.ws_app_unavailable)
                                layoutType.isPreset && assignedSlot != null ->
                                    stringResource(R.string.ws_slot_label, assignedSlot + 1)
                                layoutType.isPreset ->
                                    stringResource(R.string.ws_slot_unassigned)
                                else -> {
                                    val r = app.customBounds ?: WorkspaceLayoutEngine.defaultCustomRectForIndex(index, apps.size)
                                    "${(r.width * 100).roundToInt()}% × ${(r.height * 100).roundToInt()}%"
                                }
                            }
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (unavailable || (layoutType.isPreset && assignedSlot == null)) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (apps.size > 1) {
                            tooltip(stringResource(R.string.ws_move_up_tooltip)) {
                                IconButton(
                                    onClick = { moveByArrow(app.componentKey, -1) },
                                    enabled = index > 0 && draggingKey == null,
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_ws_arrow_up),
                                        contentDescription = stringResource(R.string.ws_move_up_tooltip),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            tooltip(stringResource(R.string.ws_move_down_tooltip)) {
                                IconButton(
                                    onClick = { moveByArrow(app.componentKey, +1) },
                                    enabled = index < apps.lastIndex && draggingKey == null,
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_ws_arrow_down),
                                        contentDescription = stringResource(R.string.ws_move_down_tooltip),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }

                        tooltip(stringResource(R.string.ws_edit_bounds_tooltip)) {
                            IconButton(
                                onClick = { onEditRegion(app) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_layout),
                                    contentDescription = stringResource(R.string.ws_edit_bounds_tooltip),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        tooltip(stringResource(R.string.ws_remove_app_tooltip)) {
                            IconButton(
                                onClick = { onRemove(app.componentKey) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ws_close),
                                    contentDescription = stringResource(R.string.ws_remove_app_tooltip),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
