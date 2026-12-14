package com.dexadvanced.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import com.dexadvanced.bridge.tutorialAnchor
import kotlinx.coroutines.launch

private enum class PendingCameraAction {
    NONE,
    START_INLINE,
    START_OVERLAY,
}

class CameraPanel(private val host: ComponentActivity) {
    private val engine = CameraEngine.shared(host).apply { acquire() }
    private val prefs = CameraPreferences(host)
    private var released = false
    private var activePreviewView: CameraPreviewView? = null

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun Content(
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
        heading: @Composable () -> Unit,
    ) {
        val context = LocalContext.current
        val hostView = LocalView.current
        val scope = rememberCoroutineScope()
        val displayManager = remember { context.getSystemService(DisplayManager::class.java) }

        val engineState by engine.state.collectAsState()
        val overlayActive by CameraOverlayService.activeFlow.collectAsState()

        var hostStarted by remember {
            mutableStateOf(host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        var hostDisplayId by remember {
            mutableIntStateOf(hostView.display?.displayId ?: Display.DEFAULT_DISPLAY)
        }
        var displayRotationDegrees by remember {
            mutableIntStateOf(
                CameraGeometry.displayRotationDegrees(hostView.display?.rotation ?: Surface.ROTATION_0),
            )
        }
        var detectedDexId by remember { mutableIntStateOf(-1) }

        var hasCameraPermission by remember {
            mutableStateOf(
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED,
            )
        }
        var permissionDeniedOnce by remember { mutableStateOf(false) }
        var pendingAction by remember { mutableStateOf(PendingCameraAction.NONE) }
        var localError by remember { mutableStateOf("") }

        val sources = engineState.sources
        var selectedSourceId by remember {
            mutableStateOf(engine.resolvePreferredSource(sources)?.sourceId)
        }
        val selectedSource = sources.firstOrNull { it.sourceId == selectedSourceId }
            ?: engine.resolvePreferredSource(sources)

        var selectedResolution by remember(selectedSource?.sourceId) {
            mutableStateOf(
                selectedSource?.let { engine.resolvePreferredResolution(it) }
                    ?: CameraResolution(1280, 720),
            )
        }
        var userRotation by remember(selectedSource?.sourceId) {
            mutableIntStateOf(selectedSource?.let { prefs.rotationDegrees(it.sourceId) } ?: 0)
        }
        var flipH by remember(selectedSource?.sourceId) {
            mutableStateOf(selectedSource?.let { prefs.flipHorizontal(it.sourceId, it.isFrontFacing) } ?: false)
        }
        var flipV by remember(selectedSource?.sourceId) {
            mutableStateOf(selectedSource?.let { prefs.flipVertical(it.sourceId) } ?: false)
        }
        var scaleMode by remember { mutableStateOf(prefs.scaleMode()) }

        var userPaused by remember { mutableStateOf(true) }
        var zoomExpanded by remember { mutableStateOf(false) }
        var resolutionMenuOpen by remember { mutableStateOf(false) }
        var sessionNonce by remember { mutableIntStateOf(0) }

        var activeSurfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
        var activeSurface by remember { mutableStateOf<Surface?>(null) }
        var previewViewRef by remember { mutableStateOf<CameraPreviewView?>(null) }

        fun refreshDisplayInfo() {
            val viewDisplay = hostView.display
            if (viewDisplay != null) {
                hostDisplayId = viewDisplay.displayId
                displayRotationDegrees = CameraGeometry.displayRotationDegrees(viewDisplay.rotation)
            }
            previewViewRef?.let { view ->
                hostDisplayId = view.currentHostDisplayId()
                displayRotationDegrees = view.currentDisplayRotationDegrees()
            }
            detectedDexId = displayManager.displays
                .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
                ?.displayId ?: -1
        }

        suspend fun startFloatingOverlay() {
            host.lifecycle.withResumed { Unit }
            if (!Settings.canDrawOverlays(context)) {
                localError = context.getString(R.string.cam_pip_need_permission)
                return
            }
            val targetDisplay = hostDisplayId.takeIf { it != Display.DEFAULT_DISPLAY } ?: detectedDexId
            if (targetDisplay <= Display.DEFAULT_DISPLAY || displayManager.getDisplay(targetDisplay) == null) {
                localError = context.getString(R.string.cam_pip_dex_required)
                return
            }
            localError = ""
            userPaused = true
            engine.stopIfOwner(CameraOwnerMode.PANEL)
            CameraOverlayService.start(
                context = context,
                displayId = targetDisplay,
                sourceId = selectedSource?.sourceId,
            )
        }

        val overlayPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) {
            if (Settings.canDrawOverlays(context)) {
                scope.launch { startFloatingOverlay() }
            } else {
                localError = context.getString(R.string.cam_pip_need_permission)
            }
        }

        fun proceedAfterCameraPermissionGranted() {
            val action = pendingAction
            pendingAction = PendingCameraAction.NONE
            localError = ""
            when (action) {
                PendingCameraAction.START_INLINE -> {
                    userPaused = false
                    sessionNonce++
                }
                PendingCameraAction.START_OVERLAY -> {
                    if (Settings.canDrawOverlays(context)) {
                        scope.launch { startFloatingOverlay() }
                    } else {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.fromParts("package", context.packageName, null),
                        )
                        runCatching { overlayPermissionLauncher.launch(intent) }.onFailure {
                            localError = context.getString(R.string.cam_pip_need_permission)
                        }
                    }
                }
                PendingCameraAction.NONE -> Unit
            }
        }

        val cameraPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            hasCameraPermission = granted
            if (granted) {
                permissionDeniedOnce = false
                proceedAfterCameraPermissionGranted()
            } else {
                permissionDeniedOnce = true
                pendingAction = PendingCameraAction.NONE
                userPaused = true
                localError = context.getString(R.string.cam_err_permission)
            }
        }

        fun requestStartInline() {
            if (hasCameraPermission) {
                localError = ""
                userPaused = false
                sessionNonce++
            } else {
                pendingAction = PendingCameraAction.START_INLINE
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        fun requestStartOverlay() {
            if (overlayActive) {
                CameraOverlayService.stop(context)
                return
            }
            if (!hasCameraPermission) {
                pendingAction = PendingCameraAction.START_OVERLAY
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                return
            }
            if (Settings.canDrawOverlays(context)) {
                scope.launch { startFloatingOverlay() }
            } else {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.fromParts("package", context.packageName, null),
                )
                runCatching { overlayPermissionLauncher.launch(intent) }.onFailure {
                    localError = context.getString(R.string.cam_pip_need_permission)
                }
            }
        }

        fun syncFromPreferences(source: CameraSourceDescriptor?) {
            scaleMode = prefs.scaleMode()
            if (source == null) return
            selectedSourceId = source.sourceId
            selectedResolution = engine.resolvePreferredResolution(source) ?: selectedResolution
            userRotation = prefs.rotationDegrees(source.sourceId)
            flipH = prefs.flipHorizontal(source.sourceId, source.isFrontFacing)
            flipV = prefs.flipVertical(source.sourceId)
        }

        // Sync preferences back if user switched camera, rotated, or flipped inside the floating window.
        LaunchedEffect(overlayActive) {
            if (!overlayActive) {
                val updatedSources = engine.refreshSources()
                val preferred = engine.resolvePreferredSource(updatedSources)
                syncFromPreferences(preferred)
            }
        }

        DisposableEffect(host) {
            refreshDisplayInfo()
            engine.refreshSources()
            val lifecycleObserver = LifecycleEventObserver { _, _ ->
                hostStarted = host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                if (hasCameraPermission && !granted) {
                    userPaused = true
                    localError = context.getString(R.string.cam_err_permission)
                    scope.launch { engine.stopIfOwner(CameraOwnerMode.PANEL) }
                }
                hasCameraPermission = granted
            }
            val displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = refreshDisplayInfo()
                override fun onDisplayRemoved(displayId: Int) = refreshDisplayInfo()
                override fun onDisplayChanged(displayId: Int) = refreshDisplayInfo()
            }
            host.lifecycle.addObserver(lifecycleObserver)
            displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            onDispose {
                host.lifecycle.removeObserver(lifecycleObserver)
                displayManager.unregisterDisplayListener(displayListener)
                if (!CameraOverlayService.activeFlow.value) {
                    scope.launch { engine.stopIfOwner(CameraOwnerMode.PANEL) }
                }
            }
        }

        val totalRotation = CameraGeometry.totalRotation(
            sensorOrientation = selectedSource?.sensorOrientation ?: 90,
            displayRotationDegrees = displayRotationDegrees,
            onPhoneDisplay = hostDisplayId == Display.DEFAULT_DISPLAY,
            userRotationDegrees = userRotation,
        )

        LaunchedEffect(selectedResolution, totalRotation, flipH, flipV, scaleMode) {
            activeSurfaceTexture?.setDefaultBufferSize(selectedResolution.width, selectedResolution.height)
            previewViewRef?.updateTransform(
                streamWidth = selectedResolution.width,
                streamHeight = selectedResolution.height,
                totalRotationDegrees = totalRotation,
                flipHorizontal = flipH,
                flipVertical = flipV,
                scaleMode = scaleMode,
            )
        }

        // Start/stop inline camera session strictly on explicit user intent and active surface.
        LaunchedEffect(
            hostStarted,
            hasCameraPermission,
            userPaused,
            overlayActive,
            activeSurface,
            selectedSource?.sourceId,
            selectedResolution,
            sessionNonce,
        ) {
            val surface = activeSurface
            val st = activeSurfaceTexture
            val source = selectedSource
            if (!hostStarted || !hasCameraPermission || userPaused || overlayActive ||
                surface == null || st == null || !surface.isValid || source == null
            ) {
                if (!overlayActive) {
                    engine.stopIfOwner(CameraOwnerMode.PANEL)
                }
                return@LaunchedEffect
            }

            localError = ""
            previewViewRef?.updateTransform(
                streamWidth = selectedResolution.width,
                streamHeight = selectedResolution.height,
                totalRotationDegrees = totalRotation,
                flipHorizontal = flipH,
                flipVertical = flipV,
                scaleMode = scaleMode,
            )
            engine.startPreview(
                owner = CameraOwnerMode.PANEL,
                source = source,
                resolution = selectedResolution,
                surfaceTexture = st,
                surface = surface,
            )
        }

        val isPanelStreaming = !overlayActive &&
            engineState.owner == CameraOwnerMode.PANEL &&
            engineState.status == CameraStreamStatus.STREAMING
        val isPanelStarting = !overlayActive &&
            engineState.owner == CameraOwnerMode.PANEL &&
            engineState.status == CameraStreamStatus.STARTING
        val engineErrorText = engineState.error
            ?.takeIf { engineState.status == CameraStreamStatus.ERROR && !overlayActive }
            ?.let { formatCameraError(context, it) }
        val activeErrorText = localError.ifEmpty { engineErrorText.orEmpty() }

        val orientedSize = CameraGeometry.orientedSize(
            selectedResolution.width,
            selectedResolution.height,
            totalRotation,
        )

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val horizontalPad = if (maxWidth >= 680.dp) 24.dp else 14.dp
            val shortWindow = maxHeight < 480.dp
            Column(
                modifier = Modifier
                    .widthIn(max = 1120.dp)
                    .fillMaxSize()
                    .then(if (shortWindow) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                    .padding(horizontal = horizontalPad, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header & Primary Toolbar
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        heading()
                        val statusText = when {
                            overlayActive -> stringResource(
                                R.string.cam_status_overlay,
                                selectedSource?.localizedTitle(context) ?: "",
                            )
                            isPanelStreaming -> stringResource(
                                R.string.cam_status_streaming,
                                selectedSource?.localizedTitle(context) ?: "",
                                selectedResolution.width,
                                selectedResolution.height,
                                userRotation,
                            )
                            isPanelStarting -> stringResource(
                                R.string.cam_status_starting,
                                selectedSource?.localizedTitle(context) ?: "",
                            )
                            activeErrorText.isNotEmpty() -> activeErrorText
                            !hasCameraPermission -> stringResource(R.string.cam_need_permission_title)
                            else -> stringResource(R.string.cam_status_idle)
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (activeErrorText.isNotEmpty() && !isPanelStreaming && !overlayActive) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        tooltip(stringResource(R.string.tip_cam_switch)) {
                            OutlinedButton(
                                onClick = {
                                    val next = engine.nextSwitchableSource(selectedSource?.sourceId, sources)
                                        ?: return@OutlinedButton
                                    prefs.setSelectedSourceId(next.sourceId)
                                    syncFromPreferences(next)
                                    if (!userPaused && !overlayActive) sessionNonce++
                                },
                                enabled = sources.size > 1 && !overlayActive,
                                modifier = Modifier.focusProperties { canFocus = false },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_cam_switch),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.cam_switch))
                            }
                        }
                        tooltip(stringResource(R.string.tip_cam_zoom)) {
                            OutlinedButton(
                                onClick = { zoomExpanded = !zoomExpanded },
                                modifier = Modifier.focusProperties { canFocus = false },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_cam_expand),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    stringResource(
                                        if (zoomExpanded) R.string.cam_zoom_out else R.string.cam_zoom_in,
                                    ),
                                )
                            }
                        }
                        tooltip(stringResource(R.string.tip_cam_pip)) {
                            FilledTonalButton(
                                onClick = { requestStartOverlay() },
                                enabled = overlayActive ||
                                    (sources.isNotEmpty() &&
                                        (hostDisplayId != Display.DEFAULT_DISPLAY || detectedDexId > 0)),
                                modifier = Modifier
                                    .tutorialAnchor("camera:pip")
                                    .focusProperties { canFocus = false },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_cam_pip),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    stringResource(
                                        if (overlayActive) R.string.cam_pip_active_button
                                        else R.string.cam_pip_button,
                                    ),
                                )
                            }
                        }
                        tooltip(stringResource(R.string.tip_cam_start_stop)) {
                            FilledTonalButton(
                                onClick = {
                                    if (userPaused) {
                                        requestStartInline()
                                    } else {
                                        userPaused = true
                                    }
                                },
                                enabled = !overlayActive && sources.isNotEmpty(),
                                modifier = Modifier.focusProperties { canFocus = false },
                            ) {
                                Text(
                                    stringResource(
                                        if (userPaused) R.string.cam_start else R.string.cam_stop,
                                    ),
                                )
                            }
                        }
                    }
                }

                // Secondary Controls: Camera list, Resolution selector, Rotate, Flip H, Flip V
                if (!zoomExpanded) {
                    ComposeSurface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        FlowRow(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            sources.forEach { source ->
                                val selected = source.sourceId == selectedSource?.sourceId
                                FilterChip(
                                    selected = selected,
                                    enabled = !overlayActive,
                                    onClick = {
                                        if (!selected) {
                                            prefs.setSelectedSourceId(source.sourceId)
                                            syncFromPreferences(source)
                                            if (!userPaused) sessionNonce++
                                        }
                                    },
                                    label = { Text(source.localizedTitle(context)) },
                                    modifier = Modifier.focusProperties { canFocus = false },
                                )
                            }

                            Box {
                                val resLabel = if (selectedSource?.supportedResolutions.isNullOrEmpty()) {
                                    stringResource(R.string.cam_resolution_none)
                                } else {
                                    stringResource(R.string.cam_resolution_label, selectedResolution.label())
                                }
                                tooltip(stringResource(R.string.tip_cam_resolution)) {
                                    OutlinedButton(
                                        onClick = { resolutionMenuOpen = true },
                                        enabled = !overlayActive && !selectedSource?.supportedResolutions.isNullOrEmpty(),
                                        modifier = Modifier.focusProperties { canFocus = false },
                                    ) {
                                        Text(resLabel)
                                    }
                                }
                                DropdownMenu(
                                    expanded = resolutionMenuOpen,
                                    onDismissRequest = { resolutionMenuOpen = false },
                                ) {
                                    selectedSource?.supportedResolutions.orEmpty().forEach { res ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    if (res == selectedResolution) "${res.label()} ✓"
                                                    else res.label(),
                                                )
                                            },
                                            onClick = {
                                                resolutionMenuOpen = false
                                                selectedResolution = res
                                                selectedSource?.let { prefs.saveResolution(it.sourceId, res) }
                                                if (!userPaused) sessionNonce++
                                            },
                                        )
                                    }
                                }
                            }

                            tooltip(stringResource(R.string.tip_cam_rotate)) {
                                FilterChip(
                                    selected = userRotation != 0,
                                    enabled = !overlayActive,
                                    onClick = {
                                        val nextRot = CameraGeometry.nextRotation(userRotation)
                                        userRotation = nextRot
                                        selectedSource?.let { prefs.saveRotationDegrees(it.sourceId, nextRot) }
                                    },
                                    label = { Text(stringResource(R.string.cam_rotate_label, userRotation)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_cam_rotate),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    },
                                    modifier = Modifier.focusProperties { canFocus = false },
                                )
                            }

                            tooltip(stringResource(R.string.tip_cam_flip_h)) {
                                FilterChip(
                                    selected = flipH,
                                    enabled = !overlayActive,
                                    onClick = {
                                        val next = !flipH
                                        flipH = next
                                        selectedSource?.let { prefs.saveFlipHorizontal(it.sourceId, next) }
                                    },
                                    label = { Text(stringResource(R.string.cam_flip_h)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_cam_flip_h),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    },
                                    modifier = Modifier.focusProperties { canFocus = false },
                                )
                            }

                            tooltip(stringResource(R.string.tip_cam_flip_v)) {
                                FilterChip(
                                    selected = flipV,
                                    enabled = !overlayActive,
                                    onClick = {
                                        val next = !flipV
                                        flipV = next
                                        selectedSource?.let { prefs.saveFlipVertical(it.sourceId, next) }
                                    },
                                    label = { Text(stringResource(R.string.cam_flip_v)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_cam_flip_v),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    },
                                    modifier = Modifier.focusProperties { canFocus = false },
                                )
                            }

                            tooltip(stringResource(R.string.tip_cam_scale_mode)) {
                                FilterChip(
                                    selected = scaleMode != CameraScaleMode.FIT,
                                    enabled = !overlayActive,
                                    onClick = {
                                        val next = scaleMode.next()
                                        scaleMode = next
                                        prefs.saveScaleMode(next)
                                    },
                                    label = { Text(scaleModeLabel(context, scaleMode)) },
                                    modifier = Modifier.focusProperties { canFocus = false },
                                )
                            }
                        }
                    }
                }

                // Live Camera Viewport
                BoxWithConstraints(
                    modifier = if (shortWindow) {
                        Modifier.height(if (zoomExpanded) 340.dp else 240.dp).fillMaxWidth()
                    } else {
                        Modifier.weight(1f).fillMaxWidth()
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    if (maxWidth <= 0.dp || maxHeight <= 0.dp) return@BoxWithConstraints
                    val safeRatio = (orientedSize.width.toFloat() / orientedSize.height.coerceAtLeast(1).toFloat())
                        .coerceIn(0.25f, 4f)
                    val availW = maxWidth
                    val availH = maxHeight
                    val fittedW = if (availW / availH > safeRatio) availH * safeRatio else availW
                    val fittedH = fittedW / safeRatio

                    val surfaceModifier = if (scaleMode == CameraScaleMode.FIT) {
                        Modifier.size(fittedW, fittedH)
                    } else {
                        Modifier.fillMaxSize()
                    }
                    ComposeSurface(
                        modifier = surfaceModifier,
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0xFF0A0E17),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            AndroidView(
                                factory = { viewCtx ->
                                    CameraPreviewView(
                                        context = viewCtx,
                                        onSurfaceAvailable = { st, surface ->
                                            activeSurfaceTexture = st
                                            activeSurface = surface
                                        },
                                        onSurfaceSizeChanged = { st ->
                                            st.setDefaultBufferSize(
                                                selectedResolution.width,
                                                selectedResolution.height,
                                            )
                                        },
                                        onFrameRendered = {},
                                        onSurfaceDestroyed = {
                                            activeSurface = null
                                            activeSurfaceTexture = null
                                            if (!CameraOverlayService.activeFlow.value) {
                                                scope.launch { engine.stopIfOwner(CameraOwnerMode.PANEL) }
                                            }
                                        },
                                        onHostDisplayChanged = { newDisplayId, newRotation ->
                                            if (hostDisplayId != newDisplayId) hostDisplayId = newDisplayId
                                            if (displayRotationDegrees != newRotation) {
                                                displayRotationDegrees = newRotation
                                            }
                                        },
                                    ).also {
                                        previewViewRef = it
                                        activePreviewView = it
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                                update = { view ->
                                    view.updateTransform(
                                        streamWidth = selectedResolution.width,
                                        streamHeight = selectedResolution.height,
                                        totalRotationDegrees = totalRotation,
                                        flipHorizontal = flipH,
                                        flipVertical = flipV,
                                        scaleMode = scaleMode,
                                    )
                                },
                                onReset = null,
                                onRelease = { view ->
                                    view.releaseResources()
                                    if (previewViewRef === view) previewViewRef = null
                                    if (activePreviewView === view) activePreviewView = null
                                },
                            )

                            when {
                                overlayActive -> {
                                    CameraBlockingNoticeOverlay(
                                        title = stringResource(R.string.cam_pip_running_title),
                                        body = stringResource(R.string.cam_pip_running_desc),
                                        buttonLabel = stringResource(R.string.cam_pip_active_button),
                                        onAction = { CameraOverlayService.stop(context) },
                                    )
                                }
                                sources.isEmpty() -> {
                                    CameraBlockingNoticeOverlay(
                                        title = stringResource(R.string.cam_err_no_camera),
                                        body = "",
                                    )
                                }
                                !hasCameraPermission -> {
                                    CameraBlockingNoticeOverlay(
                                        title = stringResource(R.string.cam_need_permission_title),
                                        body = stringResource(R.string.cam_need_permission_desc),
                                        buttonLabel = stringResource(R.string.cam_grant_permission),
                                        onAction = {
                                            pendingAction = PendingCameraAction.START_INLINE
                                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                        },
                                        secondaryLabel = if (permissionDeniedOnce) {
                                            stringResource(R.string.cam_open_settings)
                                        } else null,
                                        onSecondaryAction = if (permissionDeniedOnce) {
                                            {
                                                val intent = Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.fromParts("package", context.packageName, null),
                                                )
                                                runCatching { context.startActivity(intent) }
                                            }
                                        } else null,
                                    )
                                }
                                activeErrorText.isNotEmpty() && !isPanelStreaming && !isPanelStarting -> {
                                    CameraBlockingNoticeOverlay(
                                        title = activeErrorText,
                                        body = "",
                                        buttonLabel = stringResource(R.string.cam_retry),
                                        onAction = { requestStartInline() },
                                    )
                                }
                                userPaused && !isPanelStreaming && !isPanelStarting -> {
                                    CameraBlockingNoticeOverlay(
                                        title = stringResource(R.string.cam_idle_title),
                                        body = stringResource(R.string.cam_idle_desc),
                                        buttonLabel = stringResource(R.string.cam_start),
                                        onAction = { requestStartInline() },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun onHostConfigurationChanged() {
        activePreviewView?.applyTransformNow()
    }

    fun destroy() {
        if (!released) {
            released = true
            engine.releaseRef()
        }
    }

    companion object {
        const val OPEN_PAGE = "com.dexadvanced.camera.OPEN_PAGE"
    }
}

@Composable
private fun CameraBlockingNoticeOverlay(
    title: String,
    body: String,
    buttonLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xD90A0E17))
            .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 380.dp)
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                if (body.isNotEmpty()) {
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                if (buttonLabel != null && onAction != null) {
                    Button(onClick = onAction) {
                        Text(buttonLabel)
                    }
                }
                if (secondaryLabel != null && onSecondaryAction != null) {
                    TextButton(onClick = onSecondaryAction) {
                        Text(secondaryLabel)
                    }
                }
            }
        }
    }
}
