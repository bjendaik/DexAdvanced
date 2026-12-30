package com.dexadvanced.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import com.dexadvanced.bridge.tutorialAnchor
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

private val CARD_BORDER_LIGHT = Color(0xFFCBD5E1)
private val CARD_BORDER_DARK = Color(0xFF3B4454)
private val CARD_CORNER = 12.dp
private val CARD_BORDER_WIDTH = 1.dp
private val CARD_PADDING = 18.dp
private val CARD_VERTICAL_SPACING = 14.dp
private val COLUMN_HORIZONTAL_SPACING = 24.dp
private val DROPDOWN_CORNER = 10.dp
private val TWO_COLUMN_BREAKPOINT = 700.dp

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
        dark: Boolean = isSystemInDarkTheme(),
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
        heading: @Composable () -> Unit,
    ) {
        val context = LocalContext.current
        val hostView = LocalView.current
        val scope = rememberCoroutineScope()
        val displayManager = remember { context.getSystemService(DisplayManager::class.java) }
        val cardBorder = if (dark) CARD_BORDER_DARK else CARD_BORDER_LIGHT

        val engineState by engine.state.collectAsState()
        val overlayActive by CameraOverlayService.activeFlow.collectAsState()
        val overlayCloseStopNonce by CameraOverlayService.closeStopNonceFlow.collectAsState()
        val overlayExpandResumeNonce by CameraOverlayService.expandResumeNonceFlow.collectAsState()
        val pendingExpandHandoff by CameraOverlayService.pendingExpandHandoffFlow.collectAsState()
        var lastHandledCloseStopNonce by remember { mutableLongStateOf(overlayCloseStopNonce) }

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
        var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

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
            mutableStateOf(
                CameraOverlayService.pendingExpandHandoffFlow.value?.sourceId
                    ?: engine.resolvePreferredSource(sources)?.sourceId,
            )
        }
        val selectedSource = if (selectedSourceId == null) engine.resolvePreferredSource(sources) else {
            sources.firstOrNull { it.sourceId == selectedSourceId } ?: engineState.activeSource?.takeIf {
                (engineState.owner == CameraOwnerMode.PANEL || pendingExpandHandoff != null) &&
                    it.sourceId == selectedSourceId
            }
        }

        val availableFormats = remember(selectedSource) {
            selectedSource?.availableFormats() ?: listOf(CameraStreamFormat.AUTO)
        }
        var selectedFormat by remember(selectedSource?.sourceId) {
            mutableStateOf(selectedSource?.let { engine.resolvePreferredFormat(it) } ?: CameraStreamFormat.AUTO)
        }
        val availableResolutions = remember(selectedSource, selectedFormat) {
            selectedSource?.resolutionsForFormat(selectedFormat).orEmpty()
        }
        var selectedResolution by remember(selectedSource?.sourceId) {
            mutableStateOf(
                selectedSource?.let { engine.resolvePreferredResolution(it, selectedFormat) }
                    ?: CameraResolution(1280, 720),
            )
        }
        val availableFps = remember(selectedSource, selectedFormat, selectedResolution) {
            selectedSource?.fpsFor(selectedFormat, selectedResolution).orEmpty()
        }
        var selectedFps by remember(selectedSource?.sourceId) {
            mutableStateOf(selectedSource?.let { engine.resolvePreferredFps(it, selectedFormat, selectedResolution) })
        }
        var userRotation by remember(selectedSource?.sourceId) {
            mutableIntStateOf(
                selectedSource?.let {
                    prefs.rotationDegrees(it.preferenceKey).takeIf { deg -> deg != 0 }
                        ?: prefs.rotationDegrees(it.sourceId)
                } ?: 0,
            )
        }
        var flipH by remember(selectedSource?.sourceId) {
            mutableStateOf(selectedSource?.let { prefs.flipHorizontal(it.preferenceKey, it.isFrontFacing) } ?: false)
        }
        var flipV by remember(selectedSource?.sourceId) {
            mutableStateOf(selectedSource?.let { prefs.flipVertical(it.preferenceKey) } ?: false)
        }
        var scaleMode by remember { mutableStateOf(prefs.scaleMode()) }

        // Never auto-start camera until user explicitly requests it, unless an active expand handoff
        // or an already-running PANEL session is being restored across recomposition.
        var userPaused by remember {
            mutableStateOf(
                CameraOverlayService.pendingExpandHandoffFlow.value == null &&
                    engine.state.value.owner != CameraOwnerMode.PANEL,
            )
        }
        var sessionNonce by remember { mutableIntStateOf(0) }

        LaunchedEffect(overlayCloseStopNonce) {
            if (overlayCloseStopNonce != lastHandledCloseStopNonce) {
                lastHandledCloseStopNonce = overlayCloseStopNonce
                // Closing floating window with X stops camera cleanly; never auto-restart in main UI.
                userPaused = true
                localError = ""
            }
        }

        // Legacy fallback when expand occurred without an active source snapshot.
        LaunchedEffect(overlayExpandResumeNonce, hostStarted, overlayActive, pendingExpandHandoff) {
            if (pendingExpandHandoff == null && hostStarted && !overlayActive &&
                CameraOverlayService.consumePendingExpandResume()
            ) {
                userPaused = false
                localError = ""
                sessionNonce++
            }
        }

        LaunchedEffect(selectedSource) {
            val src = selectedSource?.takeIf { it.capabilitiesProbed } ?: return@LaunchedEffect
            val formats = src.availableFormats()
            val fmt = if (selectedFormat in formats) selectedFormat else engine.resolvePreferredFormat(src)
            if (fmt != selectedFormat) selectedFormat = fmt
            val resolutions = src.resolutionsForFormat(fmt)
            val res = if (selectedResolution in resolutions) {
                selectedResolution
            } else {
                engine.resolvePreferredResolution(src, fmt) ?: selectedResolution
            }
            if (res != selectedResolution) selectedResolution = res
            val fpsOptions = src.fpsFor(fmt, res)
            val fps = if (selectedFps != null && selectedFps in fpsOptions) {
                selectedFps
            } else {
                engine.resolvePreferredFps(src, fmt, res)
            }
            if (fps != selectedFps) selectedFps = fps
        }

        val hasUsbPermission = selectedSource?.let(engine::hasUsbPermission) != false

        var activeSurface by remember { mutableStateOf<Surface?>(null) }
        var previewViewRef by remember { mutableStateOf<CameraPreviewView?>(null) }

        fun refreshDisplayInfo() {
            hasOverlayPermission = Settings.canDrawOverlays(context)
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
            val source = selectedSource ?: return
            hasOverlayPermission = Settings.canDrawOverlays(context)
            if (!hasOverlayPermission) {
                localError = context.getString(R.string.cam_pip_need_permission)
                return
            }
            val targetDisplay = hostDisplayId.takeIf { it != Display.DEFAULT_DISPLAY } ?: detectedDexId
            if (targetDisplay <= Display.DEFAULT_DISPLAY || displayManager.getDisplay(targetDisplay) == null) {
                localError = context.getString(R.string.cam_pip_dex_required)
                return
            }
            localError = ""
            CameraOverlayService.cancelExpandHandoff()
            userPaused = true
            engine.stopIfOwner(CameraOwnerMode.PANEL)
            CameraOverlayService.start(
                context = context,
                displayId = targetDisplay,
                sourceId = source.sourceId,
            )
        }

        val overlayPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) {
            hasOverlayPermission = Settings.canDrawOverlays(context)
            if (hasOverlayPermission) {
                scope.launch { startFloatingOverlay() }
            } else {
                localError = context.getString(R.string.cam_pip_need_permission)
            }
        }

        fun proceedAfterPermissionsGranted(action: PendingCameraAction) {
            localError = ""
            when (action) {
                PendingCameraAction.START_INLINE -> {
                    userPaused = false
                    sessionNonce++
                }
                PendingCameraAction.START_OVERLAY -> {
                    hasOverlayPermission = Settings.canDrawOverlays(context)
                    if (hasOverlayPermission) {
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

        fun proceedAfterCameraPermissionGranted() {
            val action = pendingAction
            pendingAction = PendingCameraAction.NONE
            proceedAfterPermissionsGranted(action)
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
            if (!hasCameraPermission) {
                pendingAction = PendingCameraAction.START_INLINE
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                return
            }
            proceedAfterPermissionsGranted(PendingCameraAction.START_INLINE)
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
            proceedAfterPermissionsGranted(PendingCameraAction.START_OVERLAY)
        }

        fun syncFromPreferences(source: CameraSourceDescriptor?) {
            scaleMode = prefs.scaleMode()
            if (source == null) return
            selectedSourceId = source.sourceId
            val fmt = engine.resolvePreferredFormat(source)
            selectedFormat = fmt
            val res = engine.resolvePreferredResolution(source, fmt) ?: selectedResolution
            selectedResolution = res
            selectedFps = engine.resolvePreferredFps(source, fmt, res)
            val key = source.preferenceKey
            userRotation = prefs.rotationDegrees(key).takeIf { it != 0 } ?: prefs.rotationDegrees(source.sourceId)
            flipH = prefs.flipHorizontal(key, source.isFrontFacing)
            flipV = prefs.flipVertical(key)
        }

        fun selectSource(source: CameraSourceDescriptor) {
            if (source.sourceId == selectedSource?.sourceId) return
            prefs.setSelectedSourceId(source.sourceId)
            syncFromPreferences(source)
            if (!userPaused && !overlayActive) {
                previewViewRef?.replacePreviewTarget()
                sessionNonce++
            }
        }

        // Sync preferences back if user switched camera, rotated, or flipped inside the floating window.
        LaunchedEffect(overlayActive) {
            if (!overlayActive && CameraOverlayService.pendingExpandHandoffFlow.value == null) {
                val updatedSources = engine.refreshSources()
                val preferred = engine.resolvePreferredSource(updatedSources)
                syncFromPreferences(preferred)
            }
        }

        // Atomic OVERLAY -> PANEL expand handoff: wait until MainActivity is STARTED and the inline
        // TextureView Surface is valid before transferring ownership and closing the floating window.
        LaunchedEffect(
            pendingExpandHandoff,
            hostStarted,
            hasCameraPermission,
            previewViewRef,
            activeSurface,
        ) {
            val handoff = pendingExpandHandoff ?: return@LaunchedEffect
            if (!hostStarted) return@LaunchedEffect

            if (!hasCameraPermission) {
                CameraOverlayService.cancelExpandHandoff(handoff.id)
                CameraOverlayService.stop(context)
                userPaused = true
                localError = context.getString(R.string.cam_err_permission)
                return@LaunchedEffect
            }

            val view = previewViewRef ?: return@LaunchedEffect
            val (st, surface) = view.currentPreviewTarget() ?: return@LaunchedEffect
            if (!surface.isValid) return@LaunchedEffect

            val refreshedSources = engine.refreshSources()
            val targetSource = refreshedSources.firstOrNull { it.sourceId == handoff.sourceId }
                ?: engine.state.value.activeSource?.takeIf { it.sourceId == handoff.sourceId }
                ?: refreshedSources.firstOrNull { it.preferenceKey == handoff.preferenceKey }

            if (targetSource == null) {
                CameraOverlayService.cancelExpandHandoff(handoff.id)
                CameraOverlayService.stop(context)
                userPaused = true
                localError = context.getString(R.string.cam_err_disconnected)
                return@LaunchedEffect
            }

            val formats = targetSource.availableFormats()
            val targetFormat = if (handoff.format in formats) {
                handoff.format
            } else {
                engine.resolvePreferredFormat(targetSource)
            }
            val resolutions = targetSource.resolutionsForFormat(targetFormat)
            val targetResolution = if (handoff.resolution in resolutions) {
                handoff.resolution
            } else {
                engine.resolvePreferredResolution(targetSource, targetFormat) ?: handoff.resolution
            }
            val fpsOptions = targetSource.fpsFor(targetFormat, targetResolution)
            val targetFps = handoff.fpsRange?.takeIf { it in fpsOptions }
                ?: engine.resolvePreferredFps(targetSource, targetFormat, targetResolution)

            val prefKey = targetSource.preferenceKey
            prefs.setSelectedSourceId(targetSource.sourceId)
            prefs.saveFormat(prefKey, targetFormat)
            prefs.saveResolution(prefKey, targetResolution)
            targetFps?.let { prefs.saveFps(prefKey, it) }
            prefs.saveRotationDegrees(prefKey, handoff.userRotation)
            prefs.saveFlipHorizontal(prefKey, handoff.flipH)
            prefs.saveFlipVertical(prefKey, handoff.flipV)
            prefs.saveScaleMode(handoff.scaleMode)

            selectedSourceId = targetSource.sourceId
            selectedFormat = targetFormat
            selectedResolution = targetResolution
            selectedFps = targetFps
            userRotation = handoff.userRotation
            flipH = handoff.flipH
            flipV = handoff.flipV
            scaleMode = handoff.scaleMode
            userPaused = false
            localError = ""

            val handoffRotation = CameraGeometry.totalRotation(
                sensorOrientation = targetSource.sensorOrientation,
                displayRotationDegrees = displayRotationDegrees,
                onPhoneDisplay = hostDisplayId == Display.DEFAULT_DISPLAY && !targetSource.isExternal,
                userRotationDegrees = handoff.userRotation,
            )
            view.updateTransform(
                streamWidth = targetResolution.width,
                streamHeight = targetResolution.height,
                totalRotationDegrees = handoffRotation,
                flipHorizontal = handoff.flipH,
                flipVertical = handoff.flipV,
                scaleMode = handoff.scaleMode,
            )

            // Transfer ownership to PANEL first so CameraEngine retires OVERLAY atomically without
            // duplicate sessions/workers and overlay teardown becomes a safe no-op for PANEL.
            engine.startPreview(
                owner = CameraOwnerMode.PANEL,
                source = targetSource,
                resolution = targetResolution,
                surfaceTexture = st,
                surface = surface,
                format = targetFormat,
                fpsRange = targetFps,
                replaceTarget = view::replacePreviewTargetForRecovery,
            )
            CameraOverlayService.completeExpandHandoff(handoff.id)
        }

        LaunchedEffect(engineState.owner, engineState.status, engineState.activeSource?.sourceId) {
            val source = engineState.activeSource
            if (!userPaused && engineState.owner == CameraOwnerMode.PANEL &&
                engineState.status == CameraStreamStatus.STREAMING && source != null && selectedSourceId != source.sourceId
            ) {
                syncFromPreferences(source)
            }
        }

        DisposableEffect(host) {
            refreshDisplayInfo()
            engine.refreshSources()
            val lifecycleObserver = LifecycleEventObserver { _, _ ->
                hostStarted = host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                hasOverlayPermission = Settings.canDrawOverlays(context)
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
                if (!CameraOverlayService.activeFlow.value &&
                    CameraOverlayService.pendingExpandHandoffFlow.value == null
                ) {
                    scope.launch { engine.stopIfOwner(CameraOwnerMode.PANEL) }
                }
            }
        }

        val totalRotation = CameraGeometry.totalRotation(
            sensorOrientation = selectedSource?.sensorOrientation ?: 90,
            displayRotationDegrees = displayRotationDegrees,
            onPhoneDisplay = hostDisplayId == Display.DEFAULT_DISPLAY && !(selectedSource?.isExternal ?: false),
            userRotationDegrees = userRotation,
        )

        val previewResolution = engineState.activeResolution?.takeIf {
            engineState.owner == CameraOwnerMode.PANEL && engineState.status == CameraStreamStatus.STREAMING
        } ?: selectedResolution
        LaunchedEffect(previewResolution, totalRotation, flipH, flipV, scaleMode) {
            previewViewRef?.updateTransform(
                streamWidth = previewResolution.width,
                streamHeight = previewResolution.height,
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
            pendingExpandHandoff,
            previewViewRef,
            activeSurface,
            selectedSourceId,
            sessionNonce,
        ) {
            if (pendingExpandHandoff != null) return@LaunchedEffect
            val source = selectedSource
            if (!hostStarted || !hasCameraPermission || userPaused || overlayActive) {
                if (!overlayActive) {
                    engine.stopIfOwner(CameraOwnerMode.PANEL)
                }
                return@LaunchedEffect
            }
            if (source == null) return@LaunchedEffect
            val view = previewViewRef ?: return@LaunchedEffect
            val (st, surface) = view.awaitPreviewTarget()
            if (!surface.isValid) return@LaunchedEffect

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
                format = selectedFormat,
                fpsRange = selectedFps,
                replaceTarget = view::replacePreviewTargetForRecovery,
            )
        }

        val isPanelStreaming = !overlayActive &&
            engineState.owner == CameraOwnerMode.PANEL &&
            engineState.status == CameraStreamStatus.STREAMING
        val isPanelStarting = !overlayActive &&
            engineState.owner == CameraOwnerMode.PANEL &&
            engineState.status in setOf(
                CameraStreamStatus.CONNECTING,
                CameraStreamStatus.RECONNECTING,
                CameraStreamStatus.STOPPING,
                CameraStreamStatus.REQUESTING_USB_PERMISSION,
            )
        val engineErrorText = engineState.error
            ?.takeIf { engineState.status == CameraStreamStatus.ERROR && engineState.owner == CameraOwnerMode.PANEL && !overlayActive }
            ?.let { formatCameraError(context, it) }
        val usbError = engineState.error?.code?.takeIf { engineErrorText != null }
        val usbProgress = if (!overlayActive && engineState.owner == CameraOwnerMode.PANEL) usbProgressMessage(engineState) else null
        val activeErrorText = localError.ifEmpty { engineErrorText.orEmpty() }

        val orientedSize = CameraGeometry.orientedSize(
            previewResolution.width,
            previewResolution.height,
            totalRotation,
        )

        val streamingErrorNotice = localError.takeIf { it.isNotEmpty() && isPanelStreaming }.orEmpty()

        val showFormatSelector = availableFormats.size > 1
        val showFpsSelector = availableFps.size > 1
        val canOpenFloating = overlayActive ||
            (sources.isNotEmpty() && (hostDisplayId != Display.DEFAULT_DISPLAY || detectedDexId > 0))

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val horizontalPad = if (maxWidth >= 680.dp) 24.dp else 14.dp
            val isWideWindow = maxWidth >= TWO_COLUMN_BREAKPOINT
            val availableBodyHeight = (maxHeight - 106.dp).coerceAtLeast(320.dp)

            Column(
                modifier = Modifier
                    .widthIn(max = 1120.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPad, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
            ) {
                heading()

                ResponsiveCameraLayout(
                    isTwoColumn = isWideWindow,
                    targetTwoColumnHeight = availableBodyHeight,
                    horizontalSpacing = COLUMN_HORIZONTAL_SPACING,
                    verticalSpacing = CARD_VERTICAL_SPACING,
                    stagePane = {
                        CameraStageCard(
                            errorNotice = streamingErrorNotice,
                            isWideToolbar = isWideWindow,
                            controlsEnabled = !overlayActive,
                            userRotation = userRotation,
                            flipH = flipH,
                            flipV = flipV,
                            scaleMode = scaleMode,
                            cardBorder = cardBorder,
                            tooltip = tooltip,
                            onRotate = {
                                val nextRot = CameraGeometry.nextRotation(userRotation)
                                userRotation = nextRot
                                selectedSource?.let { prefs.saveRotationDegrees(it.preferenceKey, nextRot) }
                            },
                            onToggleFlipH = {
                                val next = !flipH
                                flipH = next
                                selectedSource?.let { prefs.saveFlipHorizontal(it.preferenceKey, next) }
                            },
                            onToggleFlipV = {
                                val next = !flipV
                                flipV = next
                                selectedSource?.let { prefs.saveFlipVertical(it.preferenceKey, next) }
                            },
                            onCycleScaleMode = {
                                val next = scaleMode.next()
                                scaleMode = next
                                prefs.saveScaleMode(next)
                            },
                            viewportContent = {
                                BoxWithConstraints(
                                    modifier = Modifier.fillMaxSize(),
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
                                        shape = RoundedCornerShape(10.dp),
                                        color = Color(0xFF0A0E17),
                                        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
                                    ) {
                                        Box(Modifier.fillMaxSize()) {
                                            AndroidView(
                                                factory = { viewCtx ->
                                                    CameraPreviewView(
                                                        context = viewCtx,
                                                        onSurfaceAvailable = { _, surface ->
                                                            activeSurface = surface
                                                        },
                                                        onSurfaceSizeChanged = {},
                                                        onFrameRendered = { texture ->
                                                            engine.notifyFrameRendered(CameraOwnerMode.PANEL, texture)
                                                        },
                                                        onSurfaceDestroyed = { texture ->
                                                            engine.surfaceDestroyed(CameraOwnerMode.PANEL, texture)
                                                            if (previewViewRef?.currentPreviewTarget()?.first === texture) {
                                                                activeSurface = null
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
                                                        streamWidth = previewResolution.width,
                                                        streamHeight = previewResolution.height,
                                                        totalRotationDegrees = totalRotation,
                                                        flipHorizontal = flipH,
                                                        flipVertical = flipV,
                                                        scaleMode = scaleMode,
                                                    )
                                                },
                                                onReset = null,
                                                onRelease = { view ->
                                                    view.releaseResources()
                                                    if (previewViewRef === view) {
                                                        previewViewRef = null
                                                        activeSurface = null
                                                    }
                                                    if (activePreviewView === view) activePreviewView = null
                                                },
                                            )

                                            when {
                                                overlayActive && pendingExpandHandoff == null -> {
                                                    CameraBlockingNoticeOverlay(
                                                        title = stringResource(R.string.cam_pip_running_title),
                                                        body = stringResource(R.string.cam_pip_running_desc),
                                                        cardBorder = cardBorder,
                                                        buttonLabel = stringResource(R.string.cam_pip_active_button),
                                                        onAction = { CameraOverlayService.stop(context) },
                                                    )
                                                }
                                                usbProgress != null -> {
                                                    CameraBlockingNoticeOverlay(
                                                        title = stringResource(usbProgress),
                                                        body = "",
                                                        cardBorder = cardBorder,
                                                    )
                                                }
                                                sources.isEmpty() -> {
                                                    CameraBlockingNoticeOverlay(
                                                        title = stringResource(R.string.cam_err_no_camera),
                                                        body = "",
                                                        cardBorder = cardBorder,
                                                    )
                                                }
                                                !hasCameraPermission -> {
                                                    CameraBlockingNoticeOverlay(
                                                        title = stringResource(R.string.cam_need_permission_title),
                                                        body = stringResource(R.string.cam_need_permission_desc),
                                                        cardBorder = cardBorder,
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
                                                        cardBorder = cardBorder,
                                                        buttonLabel = when {
                                                            engineState.error?.code == CameraErrorCode.USB_TEARDOWN_BLOCKED -> null
                                                            usbError?.isUsbPermissionError == true -> stringResource(R.string.uvc_grant_usb_permission)
                                                            else -> stringResource(R.string.cam_retry)
                                                        },
                                                        onAction = {
                                                            if (usbError?.isUsbRetryable == true) {
                                                                scope.launch { engine.retryUsb(CameraOwnerMode.PANEL) }
                                                            } else {
                                                                requestStartInline()
                                                            }
                                                        },
                                                    )
                                                }
                                                isPanelStreaming && engineState.signalLost && selectedSource?.kind == CameraSourceKind.HDMI_CAPTURE -> {
                                                    CameraBlockingNoticeOverlay(
                                                        title = stringResource(R.string.uvc_hdmi_signal_lost_hint),
                                                        body = "",
                                                        cardBorder = cardBorder,
                                                    )
                                                }
                                                userPaused && pendingExpandHandoff == null && !isPanelStreaming && !isPanelStarting -> {
                                                    val idleBody = if (selectedSource != null && !selectedSource.capabilitiesProbed) {
                                                        stringResource(R.string.uvc_usb_unprobed_hint)
                                                    } else {
                                                        stringResource(R.string.cam_idle_desc)
                                                    }
                                                    val startLabel = if (selectedSource?.backend == CameraBackend.USB_UVC && !hasUsbPermission) {
                                                        stringResource(R.string.uvc_grant_usb_permission)
                                                    } else {
                                                        stringResource(R.string.z_cam_start_camera)
                                                    }
                                                    CameraBlockingNoticeOverlay(
                                                        title = stringResource(R.string.cam_idle_title),
                                                        body = idleBody,
                                                        cardBorder = cardBorder,
                                                        buttonLabel = startLabel,
                                                        onAction = { requestStartInline() },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    },
                    controlsPane = {
                        CameraControlsCard(
                            cardBorder = cardBorder,
                            tooltip = tooltip,
                            sources = sources,
                            selectedSource = selectedSource,
                            availableResolutions = availableResolutions,
                            selectedResolution = selectedResolution,
                            showFormatSelector = showFormatSelector,
                            availableFormats = availableFormats,
                            selectedFormat = selectedFormat,
                            showFpsSelector = showFpsSelector,
                            availableFps = availableFps,
                            selectedFps = selectedFps,
                            userPaused = userPaused,
                            overlayActive = overlayActive,
                            hasUsbPermission = hasUsbPermission,
                            hasOverlayPermission = hasOverlayPermission,
                            canOpenFloating = canOpenFloating,
                            onSelectSource = { selectSource(it) },
                            onQuickSwitchSource = {
                                val next = engine.nextSwitchableSource(selectedSource?.sourceId, sources)
                                if (next != null) selectSource(next)
                            },
                            onSelectResolution = { res ->
                                selectedResolution = res
                                selectedSource?.let { src ->
                                    prefs.saveResolution(src.preferenceKey, res)
                                    val newFps = engine.resolvePreferredFps(src, selectedFormat, res)
                                    selectedFps = newFps
                                    newFps?.let { prefs.saveFps(src.preferenceKey, it) }
                                }
                                if (!userPaused) sessionNonce++
                            },
                            onSelectFormat = { fmt ->
                                selectedFormat = fmt
                                selectedSource?.let { src ->
                                    prefs.saveFormat(src.preferenceKey, fmt)
                                    val newRes = engine.resolvePreferredResolution(src, fmt)
                                    if (newRes != null) {
                                        selectedResolution = newRes
                                        prefs.saveResolution(src.preferenceKey, newRes)
                                        selectedFps = engine.resolvePreferredFps(src, fmt, newRes)
                                        selectedFps?.let { prefs.saveFps(src.preferenceKey, it) }
                                    }
                                }
                                if (!userPaused) sessionNonce++
                            },
                            onSelectFps = { fps ->
                                selectedFps = fps
                                selectedSource?.let { prefs.saveFps(it.preferenceKey, fps) }
                                if (!userPaused) sessionNonce++
                            },
                            onStartStop = {
                                if (userPaused) {
                                    requestStartInline()
                                } else {
                                    userPaused = true
                                }
                            },
                            onFloatingWindow = { requestStartOverlay() },
                        )
                    },
                )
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

/**
 * Keeps [stagePane] and [controlsPane] at fixed child indices across wide two-column and narrow
 * single-column layouts so window resizing never detaches the camera Surface.
 */
@Composable
private fun ResponsiveCameraLayout(
    isTwoColumn: Boolean,
    targetTwoColumnHeight: Dp,
    horizontalSpacing: Dp,
    verticalSpacing: Dp,
    stagePane: @Composable () -> Unit,
    controlsPane: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { stagePane() }
            Box { controlsPane() }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val totalW = constraints.maxWidth.coerceAtLeast(0)
        val hGap = horizontalSpacing.roundToPx()
        val vGap = verticalSpacing.roundToPx()
        val targetH = targetTwoColumnHeight.roundToPx()
        val stageMeasurable = measurables[0]
        val controlsMeasurable = measurables[1]

        if (isTwoColumn && totalW > hGap) {
            val minControls = 256.dp.roundToPx()
            val maxControls = 316.dp.roundToPx()
            val maxControlsShare = ((totalW - hGap) * 0.40f).roundToInt().coerceAtLeast(180.dp.roundToPx())
            val controlsW = (totalW * 0.31f).roundToInt()
                .coerceIn(minControls.coerceAtMost(maxControlsShare), maxControls.coerceAtMost(maxControlsShare))
            val stageW = (totalW - controlsW - hGap).coerceAtLeast(0)

            val controlsPlaceable = controlsMeasurable.measure(
                Constraints(
                    minWidth = controlsW,
                    maxWidth = controlsW,
                    minHeight = 0,
                    maxHeight = Constraints.Infinity,
                ),
            )
            val rowH = max(targetH, controlsPlaceable.height)
            val stagePlaceable = stageMeasurable.measure(
                Constraints(
                    minWidth = stageW,
                    maxWidth = stageW,
                    minHeight = rowH,
                    maxHeight = rowH,
                ),
            )
            layout(totalW, rowH) {
                stagePlaceable.placeRelative(0, 0)
                controlsPlaceable.placeRelative(stageW + hGap, 0)
            }
        } else {
            val minStageH = 300.dp.roundToPx()
            val maxStageH = 520.dp.roundToPx()
            val stageH = (targetH * 0.68f).roundToInt().coerceIn(minStageH, maxStageH)
            val stagePlaceable = stageMeasurable.measure(
                Constraints(
                    minWidth = totalW,
                    maxWidth = totalW,
                    minHeight = stageH,
                    maxHeight = stageH,
                ),
            )
            val controlsPlaceable = controlsMeasurable.measure(
                Constraints(
                    minWidth = totalW,
                    maxWidth = totalW,
                    minHeight = 0,
                    maxHeight = Constraints.Infinity,
                ),
            )
            val totalH = stagePlaceable.height + vGap + controlsPlaceable.height
            layout(totalW, totalH) {
                stagePlaceable.placeRelative(0, 0)
                controlsPlaceable.placeRelative(0, stagePlaceable.height + vGap)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CameraStageCard(
    errorNotice: String,
    isWideToolbar: Boolean,
    controlsEnabled: Boolean,
    userRotation: Int,
    flipH: Boolean,
    flipV: Boolean,
    scaleMode: CameraScaleMode,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onRotate: () -> Unit,
    onToggleFlipH: () -> Unit,
    onToggleFlipV: () -> Unit,
    onCycleScaleMode: () -> Unit,
    viewportContent: @Composable () -> Unit,
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxSize(),
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Only surface genuine actionable error messages while streaming; normal status text is omitted.
            if (errorNotice.isNotEmpty()) {
                Text(
                    text = errorNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Live Camera Viewport (uses full remaining card area)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                viewportContent()
            }

            // Compact Bottom Toolbar: Rotate, Flip H, Flip V, Fit/Fill/Stretch
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                tooltip(stringResource(R.string.tip_cam_rotate)) {
                    CompactToolButton(
                        iconRes = R.drawable.ic_cam_rotate,
                        label = if (userRotation != 0) "${userRotation}°" else null,
                        contentDescription = stringResource(R.string.cam_rotate_label, userRotation),
                        selected = userRotation != 0,
                        enabled = controlsEnabled,
                        cardBorder = cardBorder,
                        onClick = onRotate,
                    )
                }
                tooltip(stringResource(R.string.tip_cam_flip_h)) {
                    CompactToolButton(
                        iconRes = R.drawable.ic_cam_flip_h,
                        label = if (isWideToolbar) stringResource(R.string.cam_flip_h) else null,
                        contentDescription = stringResource(R.string.cam_flip_h),
                        selected = flipH,
                        enabled = controlsEnabled,
                        cardBorder = cardBorder,
                        onClick = onToggleFlipH,
                    )
                }
                tooltip(stringResource(R.string.tip_cam_flip_v)) {
                    CompactToolButton(
                        iconRes = R.drawable.ic_cam_flip_v,
                        label = if (isWideToolbar) stringResource(R.string.cam_flip_v) else null,
                        contentDescription = stringResource(R.string.cam_flip_v),
                        selected = flipV,
                        enabled = controlsEnabled,
                        cardBorder = cardBorder,
                        onClick = onToggleFlipV,
                    )
                }
                tooltip(stringResource(R.string.tip_cam_scale_mode)) {
                    CompactToolButton(
                        iconRes = R.drawable.ic_cam_resize,
                        label = if (isWideToolbar) scaleModeLabel(context, scaleMode) else null,
                        contentDescription = "${stringResource(R.string.tip_cam_scale_mode)}: ${scaleModeLabel(context, scaleMode)}",
                        selected = scaleMode != CameraScaleMode.FIT,
                        enabled = controlsEnabled,
                        cardBorder = cardBorder,
                        onClick = onCycleScaleMode,
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraControlsCard(
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    sources: List<CameraSourceDescriptor>,
    selectedSource: CameraSourceDescriptor?,
    availableResolutions: List<CameraResolution>,
    selectedResolution: CameraResolution,
    showFormatSelector: Boolean,
    availableFormats: List<CameraStreamFormat>,
    selectedFormat: CameraStreamFormat,
    showFpsSelector: Boolean,
    availableFps: List<CameraFpsRange>,
    selectedFps: CameraFpsRange?,
    userPaused: Boolean,
    overlayActive: Boolean,
    hasUsbPermission: Boolean,
    hasOverlayPermission: Boolean,
    canOpenFloating: Boolean,
    onSelectSource: (CameraSourceDescriptor) -> Unit,
    onQuickSwitchSource: () -> Unit,
    onSelectResolution: (CameraResolution) -> Unit,
    onSelectFormat: (CameraStreamFormat) -> Unit,
    onSelectFps: (CameraFpsRange) -> Unit,
    onStartStop: () -> Unit,
    onFloatingWindow: () -> Unit,
) {
    val context = LocalContext.current
    val actionButtonShape = ButtonDefaults.shape
    val actionButtonPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
    var sourceMenuOpen by remember { mutableStateOf(false) }
    var resolutionMenuOpen by remember { mutableStateOf(false) }
    var formatMenuOpen by remember { mutableStateOf(false) }
    var fpsMenuOpen by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.z_cam_card_controls_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            // Camera source selector dropdown + compact quick-switch button
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.cam_source_selector),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        BorderedDropdownField(
                            text = selectedSource?.localizedTitle(context)
                                ?: stringResource(R.string.cam_err_no_camera),
                            enabled = !overlayActive && sources.isNotEmpty(),
                            cardBorder = cardBorder,
                            onClick = { sourceMenuOpen = true },
                        )
                        DropdownMenu(
                            expanded = sourceMenuOpen,
                            onDismissRequest = { sourceMenuOpen = false },
                        ) {
                            sources.forEach { source ->
                                val label = source.localizedTitle(context)
                                val selected = source.sourceId == selectedSource?.sourceId
                                DropdownMenuItem(
                                    text = { Text(if (selected) "$label ✓" else label) },
                                    onClick = {
                                        sourceMenuOpen = false
                                        onSelectSource(source)
                                    },
                                )
                            }
                        }
                    }
                    if (sources.size > 1) {
                        tooltip(stringResource(R.string.tip_cam_switch)) {
                            CompactToolButton(
                                iconRes = R.drawable.ic_cam_switch,
                                label = null,
                                contentDescription = stringResource(R.string.cam_switch),
                                selected = false,
                                enabled = !overlayActive,
                                cardBorder = cardBorder,
                                minSize = 40.dp,
                                onClick = onQuickSwitchSource,
                            )
                        }
                    }
                }
            }

            // Resolution dropdown
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.z_cam_resolution_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box(modifier = Modifier.fillMaxWidth()) {
                    tooltip(stringResource(R.string.tip_cam_resolution)) {
                        BorderedDropdownField(
                            text = if (availableResolutions.isEmpty()) {
                                stringResource(R.string.cam_resolution_none)
                            } else {
                                selectedResolution.label()
                            },
                            enabled = !overlayActive && availableResolutions.isNotEmpty(),
                            cardBorder = cardBorder,
                            onClick = { resolutionMenuOpen = true },
                        )
                    }
                    DropdownMenu(
                        expanded = resolutionMenuOpen,
                        onDismissRequest = { resolutionMenuOpen = false },
                    ) {
                        availableResolutions.forEach { res ->
                            DropdownMenuItem(
                                text = {
                                    Text(if (res == selectedResolution) "${res.label()} ✓" else res.label())
                                },
                                onClick = {
                                    resolutionMenuOpen = false
                                    onSelectResolution(res)
                                },
                            )
                        }
                    }
                }
            }

            // Format dropdown (shown ONLY when active source supports choosing between formats)
            if (showFormatSelector) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.z_cam_format_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box(modifier = Modifier.fillMaxWidth()) {
                        tooltip(stringResource(R.string.uvc_tip_format)) {
                            BorderedDropdownField(
                                text = selectedFormat.localizedLabel(context),
                                enabled = !overlayActive,
                                cardBorder = cardBorder,
                                onClick = { formatMenuOpen = true },
                            )
                        }
                        DropdownMenu(
                            expanded = formatMenuOpen,
                            onDismissRequest = { formatMenuOpen = false },
                        ) {
                            availableFormats.forEach { fmt ->
                                val label = fmt.localizedLabel(context)
                                DropdownMenuItem(
                                    text = { Text(if (fmt == selectedFormat) "$label ✓" else label) },
                                    onClick = {
                                        formatMenuOpen = false
                                        onSelectFormat(fmt)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // FPS dropdown (shown ONLY when active source supports choosing between FPS options)
            if (showFpsSelector) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.z_cam_fps_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box(modifier = Modifier.fillMaxWidth()) {
                        val activeFpsLabel = (selectedFps ?: availableFps.first()).label(context)
                        tooltip(stringResource(R.string.uvc_tip_fps)) {
                            BorderedDropdownField(
                                text = activeFpsLabel,
                                enabled = !overlayActive,
                                cardBorder = cardBorder,
                                onClick = { fpsMenuOpen = true },
                            )
                        }
                        DropdownMenu(
                            expanded = fpsMenuOpen,
                            onDismissRequest = { fpsMenuOpen = false },
                        ) {
                            availableFps.forEach { fps ->
                                val label = fps.label(context)
                                DropdownMenuItem(
                                    text = { Text(if (fps == selectedFps) "$label ✓" else label) },
                                    onClick = {
                                        fpsMenuOpen = false
                                        onSelectFps(fps)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(2.dp))

            // Equal-width 50:50 action row at the bottom of the Camera settings card
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    propagateMinConstraints = true,
                ) {
                    tooltip(stringResource(R.string.tip_cam_start_stop)) {
                        val primaryLabel = when {
                            !userPaused -> stringResource(R.string.z_cam_stop_camera)
                            selectedSource?.backend == CameraBackend.USB_UVC && !hasUsbPermission ->
                                stringResource(R.string.uvc_grant_usb_permission)
                            else -> stringResource(R.string.z_cam_start_camera)
                        }
                        Button(
                            onClick = onStartStop,
                            enabled = !overlayActive && sources.isNotEmpty(),
                            shape = actionButtonShape,
                            contentPadding = actionButtonPadding,
                            modifier = Modifier
                                .fillMaxWidth()
                                .fillMaxHeight()
                                .heightIn(min = 48.dp)
                                .focusProperties { canFocus = false },
                        ) {
                            Text(
                                text = primaryLabel,
                                maxLines = 2,
                                textAlign = TextAlign.Center,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    propagateMinConstraints = true,
                ) {
                    tooltip(stringResource(R.string.tip_cam_pip)) {
                        val floatingLabel = stringResource(
                            if (overlayActive) R.string.cam_pip_active_button else R.string.cam_pip_button,
                        )
                        val buttonModifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .heightIn(min = 48.dp)
                            .tutorialAnchor("camera:pip")
                            .focusProperties { canFocus = false }
                        if (overlayActive) {
                            FilledTonalButton(
                                onClick = onFloatingWindow,
                                enabled = canOpenFloating,
                                shape = actionButtonShape,
                                contentPadding = actionButtonPadding,
                                modifier = buttonModifier,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_cam_pip),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = floatingLabel,
                                    maxLines = 2,
                                    textAlign = TextAlign.Center,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = onFloatingWindow,
                                enabled = canOpenFloating,
                                shape = actionButtonShape,
                                contentPadding = actionButtonPadding,
                                border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
                                modifier = buttonModifier,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_cam_pip),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = floatingLabel,
                                    maxLines = 2,
                                    textAlign = TextAlign.Center,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            if (!hasOverlayPermission && canOpenFloating && !overlayActive) {
                Text(
                    text = stringResource(R.string.cam_pip_need_permission),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun BorderedDropdownField(
    text: String,
    enabled: Boolean,
    cardBorder: Color,
    onClick: () -> Unit,
) {
    val contentAlpha = if (enabled) 1f else 0.45f
    ComposeSurface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(DROPDOWN_CORNER))
            .clickable(enabled = enabled, role = Role.DropdownList, onClick = onClick)
            .focusProperties { canFocus = false },
        shape = RoundedCornerShape(DROPDOWN_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "▾",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
            )
        }
    }
}

@Composable
private fun CompactToolButton(
    iconRes: Int,
    label: String?,
    contentDescription: String,
    selected: Boolean,
    enabled: Boolean,
    cardBorder: Color,
    minSize: Dp = 36.dp,
    onClick: () -> Unit,
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val alpha = if (enabled) 1f else 0.4f
    val borderColor = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else cardBorder

    ComposeSurface(
        modifier = Modifier
            .heightIn(min = minSize)
            .widthIn(min = minSize)
            .clip(RoundedCornerShape(DROPDOWN_CORNER))
            .semantics { this.contentDescription = contentDescription }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .focusProperties { canFocus = false },
        shape = RoundedCornerShape(DROPDOWN_CORNER),
        color = containerColor,
        border = BorderStroke(CARD_BORDER_WIDTH, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (label != null) 10.dp else 8.dp,
                vertical = 7.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = contentColor.copy(alpha = alpha),
                modifier = Modifier.size(18.dp),
            )
            if (label != null) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = contentColor.copy(alpha = alpha),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun CameraBlockingNoticeOverlay(
    title: String,
    body: String,
    cardBorder: Color,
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
            shape = RoundedCornerShape(CARD_CORNER),
            border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 380.dp)
                    .padding(CARD_PADDING),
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
