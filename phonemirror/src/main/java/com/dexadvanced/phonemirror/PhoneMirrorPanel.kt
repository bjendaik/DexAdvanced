package com.dexadvanced.phonemirror

import com.dexadvanced.bridge.tutorialAnchor

import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.delay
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
private val TWO_COLUMN_BREAKPOINT = 700.dp

class PhoneMirrorPanel(private val host: ComponentActivity) {
    private val client = PhoneMirrorClient.shared(host).apply { acquire() }
    private val prefs = host.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var released = false

    @Composable
    fun Content(
        shizuku: ShizukuStatus,
        dark: Boolean = isSystemInDarkTheme(),
        onManageShizuku: () -> Unit,
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
        heading: @Composable () -> Unit,
        phonePanelPacingNotice: Boolean = false,
    ) {
        val context = LocalContext.current
        val hostView = LocalView.current
        val scope = rememberCoroutineScope()
        val displayManager = remember { context.getSystemService(DisplayManager::class.java) }
        val rotationController = remember { PhoneRotationController.shared(context) }
        val cardBorder = if (dark) CARD_BORDER_DARK else CARD_BORDER_LIGHT

        var hostStarted by remember {
            mutableStateOf(host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        var hostDisplayId by remember {
            mutableIntStateOf(hostView.display?.displayId ?: Display.DEFAULT_DISPLAY)
        }
        var hasOverlayPermission by remember {
            mutableStateOf(Settings.canDrawOverlays(context))
        }
        var phoneWidth by remember { mutableIntStateOf(1080) }
        var phoneHeight by remember { mutableIntStateOf(2340) }
        var phoneDpi by remember { mutableIntStateOf(420) }
        var phoneRotation by remember { mutableIntStateOf(Surface.ROTATION_0) }
        var phoneState by remember { mutableIntStateOf(Display.STATE_ON) }
        var rotatingScreen by remember { mutableStateOf(false) }

        var preferScreenshot by remember {
            mutableStateOf(prefs.getBoolean(KEY_PREFER_SCREENSHOT, false))
        }
        var keepPhoneScreenOff by remember {
            mutableStateOf(prefs.getBoolean(KEY_KEEP_SCREEN_OFF, false))
        }
        var physicalScreenOffActive by remember { mutableStateOf(false) }

        var userPaused by remember { mutableStateOf(true) }
        val pipActive by PhoneMirrorOverlayService.activeFlow.collectAsState()
        val pipKeepScreenOff by PhoneMirrorOverlayService.keepScreenOffFlow.collectAsState()
        val pipCloseStopNonce by PhoneMirrorOverlayService.closeStopNonceFlow.collectAsState()
        val pipExpandResumeNonce by PhoneMirrorOverlayService.expandResumeNonceFlow.collectAsState()
        var lastHandledCloseStopNonce by remember { mutableLongStateOf(pipCloseStopNonce) }
        val dexScreenOffState by DexScreenOffService.statusFlow.collectAsState()
        val dexAlwaysOff = dexScreenOffState.enabled || DexScreenOffService.isEnabled(context)
        var mirrorRunning by remember { mutableStateOf(false) }
        var activeBackend by remember { mutableStateOf("") }
        var errorMessage by remember { mutableStateOf("") }
        var frameCount by remember { mutableLongStateOf(0L) }
        var hasKeyboardFocus by remember { mutableStateOf(false) }

        var activeSurfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
        var activeSurface by remember { mutableStateOf<Surface?>(null) }
        var canvasViewRef by remember { mutableStateOf<PhoneMirrorCanvasView?>(null) }
        var mirrorSessionNonce by remember { mutableIntStateOf(0) }
        var detectedDexId by remember { mutableIntStateOf(-1) }
        var detectedDexName by remember { mutableStateOf("") }
        var launchError by remember { mutableStateOf("") }

        LaunchedEffect(pipCloseStopNonce) {
            if (pipCloseStopNonce != lastHandledCloseStopNonce) {
                lastHandledCloseStopNonce = pipCloseStopNonce
                // Closing PiP with X stops the entire mirroring session; never auto-restart in main UI.
                userPaused = true
                errorMessage = ""
            }
        }

        LaunchedEffect(pipExpandResumeNonce) {
            if (PhoneMirrorOverlayService.consumePendingExpandResume()) {
                // Expanding PiP returns to the main UI and resumes mirroring once PiP detaches.
                userPaused = false
                errorMessage = ""
                mirrorSessionNonce++
            }
        }

        val currentViewDisplayId = hostView.display?.displayId ?: Display.DEFAULT_DISPLAY
        LaunchedEffect(currentViewDisplayId) {
            if (hostDisplayId != currentViewDisplayId) {
                hostDisplayId = currentViewDisplayId
            }
        }

        suspend fun startPip() {
            host.lifecycle.withResumed { Unit }
            hasOverlayPermission = Settings.canDrawOverlays(context)
            if (!hasOverlayPermission || ShizukuAccess.status() != ShizukuStatus.READY ||
                PhoneMirrorOverlayService.activeFlow.value
            ) return
            val targetDisplay = hostDisplayId.takeIf { it != Display.DEFAULT_DISPLAY } ?: detectedDexId
            if (targetDisplay <= Display.DEFAULT_DISPLAY || displayManager.getDisplay(targetDisplay) == null) return

            errorMessage = ""
            // Pause inline session while PiP owns mirroring so closing PiP with X leaves main UI stopped.
            userPaused = true
            if (mirrorRunning) {
                client.stopMirror()
                mirrorRunning = false
                physicalScreenOffActive = false
                activeBackend = ""
            }
            PhoneMirrorOverlayService.start(
                context = context,
                displayId = targetDisplay,
                preferScreenshot = preferScreenshot,
                keepScreenOff = keepPhoneScreenOff,
            )
        }

        val overlaySettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            hasOverlayPermission = Settings.canDrawOverlays(context)
            if (hasOverlayPermission) scope.launch { startPip() }
            else errorMessage = context.getString(R.string.pm_pip_need_permission)
        }

        fun refreshLocalDisplayMetrics() {
            hostView.display?.displayId?.let { hostDisplayId = it }
            canvasViewRef?.currentHostDisplayId()?.let { hostDisplayId = it }
            hasOverlayPermission = Settings.canDrawOverlays(context)
            val phone = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            if (phone != null) {
                val mode = phone.mode
                val rot = phone.rotation
                phoneRotation = rot
                val rotated = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
                val w = if (rotated) mode.physicalHeight else mode.physicalWidth
                val h = if (rotated) mode.physicalWidth else mode.physicalHeight
                if (w > 0 && h > 0) {
                    phoneWidth = w
                    phoneHeight = h
                }
                phoneState = phone.state
            }
        }

        DisposableEffect(host) {
            refreshLocalDisplayMetrics()
            val lifecycleObserver = LifecycleEventObserver { _, _ ->
                hostStarted = host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                if (hostStarted) {
                    refreshLocalDisplayMetrics()
                }
            }
            val displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = refreshLocalDisplayMetrics()
                override fun onDisplayRemoved(displayId: Int) = refreshLocalDisplayMetrics()
                override fun onDisplayChanged(displayId: Int) = refreshLocalDisplayMetrics()
            }
            host.lifecycle.addObserver(lifecycleObserver)
            displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            onDispose {
                host.lifecycle.removeObserver(lifecycleObserver)
                displayManager.unregisterDisplayListener(displayListener)
                if (!PhoneMirrorOverlayService.activeFlow.value) {
                    scope.launch {
                        runCatching { rotationController.restoreAutoRotateIfNeeded() }
                        client.stopMirror()
                    }
                }
                mirrorRunning = false
                physicalScreenOffActive = false
            }
        }

        LaunchedEffect(phoneWidth, phoneHeight) {
            canvasViewRef?.updatePhoneDimensions(phoneWidth, phoneHeight)
            val maxEdge = if (activeBackend == BACKEND_CAPTURE) {
                MirrorGeometry.CAPTURE_MAX_LONG_EDGE
            } else {
                MirrorGeometry.VIRTUAL_MAX_LONG_EDGE
            }
            val target = MirrorGeometry.computeMirrorSize(phoneWidth, phoneHeight, maxEdge)
            activeSurfaceTexture?.setDefaultBufferSize(target.width, target.height)
            if (mirrorRunning) {
                runCatching { client.resizeMirror(target.width, target.height, phoneDpi) }
            }
        }

        LaunchedEffect(
            hostStarted,
            shizuku,
            hostDisplayId,
            activeSurface,
            userPaused,
            pipActive,
            preferScreenshot,
            mirrorSessionNonce,
        ) {
            val surface = activeSurface
            if (!hostStarted || shizuku != ShizukuStatus.READY ||
                hostDisplayId == Display.DEFAULT_DISPLAY || surface == null || !surface.isValid || userPaused || pipActive
            ) {
                if (mirrorRunning) {
                    if (!pipActive && !PhoneMirrorOverlayService.activeFlow.value) {
                        runCatching { rotationController.restoreAutoRotateIfNeeded() }
                    }
                    client.stopMirror()
                    mirrorRunning = false
                    physicalScreenOffActive = false
                    activeBackend = ""
                    keepPhoneScreenOff = prefs.getBoolean(KEY_KEEP_SCREEN_OFF, false)
                }
                return@LaunchedEffect
            }

            errorMessage = ""
            frameCount = 0L
            try {
                val info = client.getPhoneDisplayInfo()
                phoneWidth = info.width
                phoneHeight = info.height
                phoneDpi = info.dpi
                phoneRotation = info.rotation
                phoneState = info.state
                canvasViewRef?.updatePhoneDimensions(info.width, info.height)

                val shouldKeepScreenOff = keepPhoneScreenOff ||
                    info.state != Display.STATE_ON ||
                    info.physicalScreenOff
                if (shouldKeepScreenOff != keepPhoneScreenOff) {
                    keepPhoneScreenOff = shouldKeepScreenOff
                }
                if (shouldKeepScreenOff) {
                    val res = client.setPhysicalScreenOff(true)
                    physicalScreenOffActive = res.getBoolean("active", false)
                    val screenOffErr = res.getString("error", "")
                    if (!physicalScreenOffActive && screenOffErr.isNotEmpty()) {
                        errorMessage = screenOffErr
                    }
                    if (physicalScreenOffActive) {
                        phoneState = Display.STATE_ON
                    }
                }

                val maxEdge = if (preferScreenshot) {
                    MirrorGeometry.CAPTURE_MAX_LONG_EDGE
                } else {
                    MirrorGeometry.VIRTUAL_MAX_LONG_EDGE
                }
                val size = MirrorGeometry.computeMirrorSize(info.width, info.height, maxEdge)
                activeSurfaceTexture?.setDefaultBufferSize(size.width, size.height)

                val started = client.startMirror(surface, size.width, size.height, info.dpi, preferScreenshot)
                activeBackend = started.getString("backend", "")
                mirrorRunning = true
            } catch (error: Throwable) {
                mirrorRunning = false
                physicalScreenOffActive = false
                activeBackend = ""
                errorMessage = error.localizedMessage ?: error.javaClass.simpleName
            }
        }

        // Watchdog: if VirtualDisplay delivers 0 frames while Display 0 is ON, fall back to FrameCapture.
        LaunchedEffect(mirrorRunning, activeBackend, phoneState, preferScreenshot) {
            if (mirrorRunning && activeBackend == BACKEND_VIRTUAL && !preferScreenshot && phoneState == Display.STATE_ON) {
                delay(1_800L)
                if (mirrorRunning && activeBackend == BACKEND_VIRTUAL && phoneState == Display.STATE_ON && frameCount == 0L) {
                    preferScreenshot = true
                    prefs.edit().putBoolean(KEY_PREFER_SCREENSHOT, true).apply()
                    mirrorSessionNonce++
                }
            }
        }

        // Poll display state lightly while on phone or mirroring so DeX detection, rotation & screen-off update promptly.
        LaunchedEffect(hostStarted, mirrorRunning, shizuku, hostDisplayId) {
            while (hostStarted && shizuku == ShizukuStatus.READY) {
                runCatching {
                    val info = client.getPhoneDisplayInfo()
                    if (info.width > 0 && info.height > 0) {
                        phoneWidth = info.width
                        phoneHeight = info.height
                        phoneDpi = info.dpi
                    }
                    phoneRotation = info.rotation
                    phoneState = info.state
                    physicalScreenOffActive = info.physicalScreenOff
                    detectedDexId = info.dexDisplayId
                    detectedDexName = info.dexDisplayName
                }
                delay(1_200L)
            }
        }

        // Keep inline toggle synced with PiP when PiP changes or auto-preserves screen-off.
        LaunchedEffect(pipActive, pipKeepScreenOff) {
            if (pipActive) {
                keepPhoneScreenOff = pipKeepScreenOff
            } else if (!mirrorRunning) {
                keepPhoneScreenOff = prefs.getBoolean(KEY_KEEP_SCREEN_OFF, false)
            }
        }

        // Apply physical screen-off toggle dynamically while inline mirroring is running.
        LaunchedEffect(keepPhoneScreenOff, mirrorRunning, pipActive) {
            if (!mirrorRunning || pipActive) return@LaunchedEffect
            runCatching {
                val res = client.setPhysicalScreenOff(keepPhoneScreenOff)
                physicalScreenOffActive = res.getBoolean("active", false)
                val err = res.getString("error", "")
                if (!physicalScreenOffActive && keepPhoneScreenOff && err.isNotEmpty()) {
                    errorMessage = err
                }
            }
        }

        val onPhoneDisplay = hostDisplayId == Display.DEFAULT_DISPLAY
        val canControlMirror = mirrorRunning &&
            !userPaused &&
            !pipActive &&
            !onPhoneDisplay &&
            shizuku == ShizukuStatus.READY

        val onToggleKeepScreenOff: (Boolean) -> Unit = { next ->
            keepPhoneScreenOff = next
            prefs.edit().putBoolean(KEY_KEEP_SCREEN_OFF, next).apply()
            if (pipActive) {
                PhoneMirrorOverlayService.updateKeepScreenOff(next)
                scope.launch {
                    runCatching {
                        val res = client.setPhysicalScreenOff(next)
                        physicalScreenOffActive = res.getBoolean("active", false)
                    }
                }
            }
        }

        val onTogglePip: () -> Unit = {
            if (pipActive) {
                PhoneMirrorOverlayService.stop(context)
            } else if (Settings.canDrawOverlays(context)) {
                hasOverlayPermission = true
                scope.launch { startPip() }
            } else {
                hasOverlayPermission = false
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.fromParts("package", context.packageName, null),
                )
                runCatching { overlaySettings.launch(intent) }.onFailure {
                    errorMessage = context.getString(R.string.pm_pip_need_permission)
                }
            }
        }

        val onToggleMirroring: () -> Unit = {
            userPaused = !userPaused
            if (!userPaused) {
                errorMessage = ""
                mirrorSessionNonce++
            }
        }

        val onPowerAction: () -> Unit = {
            val action = if (phoneState != Display.STATE_ON) {
                PhoneNavAction.WAKE
            } else {
                PhoneNavAction.POWER
            }
            client.sendNavAction(action)
        }

        val onRotateScreen: () -> Unit = {
            if (!rotatingScreen && shizuku == ShizukuStatus.READY && ((mirrorRunning && !userPaused) || pipActive)) {
                rotatingScreen = true
                scope.launch {
                    try {
                        val ok = rotationController.togglePhoneOrientation(
                            currentRotation = phoneRotation,
                            phoneWidth = phoneWidth,
                            phoneHeight = phoneHeight,
                        )
                        if (!ok) {
                            errorMessage = context.getString(R.string.z_pm_pip_rotate_failed)
                        } else {
                            errorMessage = ""
                            for (waitMs in longArrayOf(150L, 250L, 400L)) {
                                delay(waitMs)
                                runCatching {
                                    val info = client.getPhoneDisplayInfo()
                                    if (info.width > 0 && info.height > 0) {
                                        phoneWidth = info.width
                                        phoneHeight = info.height
                                        phoneDpi = info.dpi
                                    }
                                    phoneRotation = info.rotation
                                    phoneState = info.state
                                    physicalScreenOffActive = info.physicalScreenOff
                                }
                            }
                        }
                    } finally {
                        rotatingScreen = false
                        if (canControlMirror) {
                            canvasViewRef?.requestFocus()
                        }
                    }
                }
            }
        }

        val pacingWarningVisible = phonePanelPacingNotice &&
            (keepPhoneScreenOff || dexAlwaysOff || phoneState != Display.STATE_ON || physicalScreenOffActive)

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val horizontalPad = if (maxWidth >= 680.dp) 24.dp else 14.dp
            val isTwoColumn = !onPhoneDisplay && maxWidth >= TWO_COLUMN_BREAKPOINT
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

                if (onPhoneDisplay) {
                    PhoneDisplayStatusCard(
                        shizuku = shizuku,
                        pipActive = pipActive,
                        detectedDexId = detectedDexId,
                        detectedDexName = detectedDexName,
                        launchError = launchError,
                        cardBorder = cardBorder,
                        onManageShizuku = onManageShizuku,
                        onOpenOnDex = {
                            scope.launch {
                                launchError = runCatching {
                                    client.launchOnDisplay(detectedDexId)
                                }.getOrElse { it.localizedMessage.orEmpty() }
                            }
                        },
                        onStopPip = { PhoneMirrorOverlayService.stop(context) },
                    )
                    PhoneMirrorControlsCard(
                        cardBorder = cardBorder,
                        tooltip = tooltip,
                        keepPhoneScreenOff = keepPhoneScreenOff,
                        dexAlwaysOff = dexAlwaysOff,
                        onToggleKeepScreenOff = onToggleKeepScreenOff,
                        showStartStop = false,
                        userPaused = userPaused,
                        startStopEnabled = false,
                        onToggleMirroring = onToggleMirroring,
                        pipActive = pipActive,
                        pipEnabled = shizuku == ShizukuStatus.READY && (pipActive || detectedDexId > 0),
                        onTogglePip = onTogglePip,
                        showRotate = pipActive,
                        rotateEnabled = shizuku == ShizukuStatus.READY && pipActive && !rotatingScreen,
                        onRotateScreen = onRotateScreen,
                        showPower = pipActive,
                        phoneState = phoneState,
                        powerEnabled = shizuku == ShizukuStatus.READY && pipActive && !dexAlwaysOff,
                        onPowerAction = onPowerAction,
                        hasOverlayPermission = hasOverlayPermission,
                        pacingWarningVisible = pacingWarningVisible,
                        errorMessage = errorMessage,
                    )
                } else {
                    val backendLabel = if (activeBackend == BACKEND_CAPTURE) {
                        stringResource(R.string.pm_backend_capture)
                    } else {
                        stringResource(R.string.pm_backend_virtual)
                    }
                    val mirrorTitle = when {
                        shizuku != ShizukuStatus.READY -> stringResource(R.string.pm_need_shizuku_title)
                        pipActive -> stringResource(R.string.pm_pip_button)
                        mirrorRunning -> stringResource(R.string.z_pm_status_mirroring_title)
                        userPaused -> stringResource(R.string.pm_status_paused)
                        else -> stringResource(R.string.pm_status_starting)
                    }
                    val mirrorSubtitle = when {
                        shizuku != ShizukuStatus.READY -> shizuku.getLabel(context)
                        pipActive -> stringResource(R.string.pm_pip_running_title)
                        mirrorRunning -> {
                            val base = "$phoneWidth × $phoneHeight · $backendLabel"
                            if (physicalScreenOffActive) {
                                "$base · ${stringResource(R.string.pm_screen_off_active)}"
                            } else {
                                base
                            }
                        }
                        else -> "$phoneWidth × $phoneHeight"
                    }

                    ResponsiveMirrorLayout(
                        isTwoColumn = isTwoColumn,
                        targetTwoColumnHeight = availableBodyHeight,
                        horizontalSpacing = COLUMN_HORIZONTAL_SPACING,
                        verticalSpacing = CARD_VERTICAL_SPACING,
                        mirrorPane = {
                            MirrorStageCard(
                                title = mirrorTitle,
                                subtitle = mirrorSubtitle,
                                cardBorder = cardBorder,
                                phoneWidth = phoneWidth,
                                phoneHeight = phoneHeight,
                                phoneState = phoneState,
                                canControlMirror = canControlMirror,
                                hasKeyboardFocus = hasKeyboardFocus,
                                pipActive = pipActive,
                                shizuku = shizuku,
                                mirrorRunning = mirrorRunning,
                                userPaused = userPaused,
                                errorMessage = errorMessage,
                                onManageShizuku = onManageShizuku,
                                onStopPip = { PhoneMirrorOverlayService.stop(context) },
                                onStartOrRetry = {
                                    errorMessage = ""
                                    userPaused = false
                                    mirrorSessionNonce++
                                },
                                onWakePhone = { client.sendNavAction(PhoneNavAction.WAKE) },
                                onNavAction = { action ->
                                    client.sendNavAction(action)
                                    canvasViewRef?.requestFocus()
                                },
                                canvasContent = {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .pointerInput(canControlMirror, phoneWidth, phoneHeight) {
                                                if (!canControlMirror) return@pointerInput
                                                awaitPointerEventScope {
                                                    while (true) {
                                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                                        if (event.type == PointerEventType.Scroll) {
                                                            val change = event.changes.firstOrNull() ?: continue
                                                            val pos = change.position
                                                            val delta = change.scrollDelta
                                                            if (delta.x != 0f || delta.y != 0f) {
                                                                val mapped = MirrorGeometry.mapPointer(
                                                                    viewX = pos.x,
                                                                    viewY = pos.y,
                                                                    viewWidth = size.width,
                                                                    viewHeight = size.height,
                                                                    phoneWidth = phoneWidth,
                                                                    phoneHeight = phoneHeight,
                                                                )
                                                                if (mapped != null) {
                                                                    val scroll = MirrorGeometry.mapComposeScrollDelta(delta.x, delta.y)
                                                                    client.sendScroll(mapped.x, mapped.y, scroll.x, scroll.y)
                                                                }
                                                            }
                                                            // Consume scroll inside the mirror frame so outer verticalScroll does not also scroll.
                                                            event.changes.forEach { it.consume() }
                                                        }
                                                    }
                                                }
                                            },
                                    ) {
                                        AndroidView(
                                            factory = { viewCtx ->
                                                PhoneMirrorCanvasView(
                                                    context = viewCtx,
                                                    onSurfaceAvailable = { st, surface ->
                                                        activeSurfaceTexture = st
                                                        activeSurface = surface
                                                    },
                                                    onSurfaceSizeChanged = { st ->
                                                        val maxEdge = if (activeBackend == BACKEND_CAPTURE) {
                                                            MirrorGeometry.CAPTURE_MAX_LONG_EDGE
                                                        } else {
                                                            MirrorGeometry.VIRTUAL_MAX_LONG_EDGE
                                                        }
                                                        val size = MirrorGeometry.computeMirrorSize(phoneWidth, phoneHeight, maxEdge)
                                                        st.setDefaultBufferSize(size.width, size.height)
                                                    },
                                                    onFrameRendered = {
                                                        frameCount++
                                                    },
                                                    onSurfaceDestroyed = {
                                                        activeSurface = null
                                                        activeSurfaceTexture = null
                                                        scope.launch { client.stopMirror() }
                                                        mirrorRunning = false
                                                        physicalScreenOffActive = false
                                                    },
                                                    onHostDisplayChanged = { newDisplayId ->
                                                        if (hostDisplayId != newDisplayId) {
                                                            hostDisplayId = newDisplayId
                                                        }
                                                    },
                                                    onTouchMapped = { action, x, y ->
                                                        client.sendTouch(action, x, y)
                                                    },
                                                    onScrollMapped = { x, y, h, v ->
                                                        client.sendScroll(x, y, h, v)
                                                    },
                                                    onKeyForward = { keyEvent ->
                                                        client.sendKeyEvent(keyEvent)
                                                    },
                                                    onNavAction = { action ->
                                                        client.sendNavAction(action)
                                                    },
                                                    onFocusStateChanged = { focused ->
                                                        hasKeyboardFocus = focused
                                                    },
                                                ).also {
                                                    // Compose pointerInput above owns ACTION_SCROLL inside the inline viewport.
                                                    it.handleGenericScroll = false
                                                    it.inputEnabled = canControlMirror
                                                    canvasViewRef = it
                                                }
                                            },
                                            modifier = Modifier.fillMaxSize(),
                                            update = { view ->
                                                view.handleGenericScroll = false
                                                view.inputEnabled = canControlMirror
                                            },
                                            onReset = null,
                                            onRelease = { view ->
                                                view.inputEnabled = false
                                                if (canvasViewRef === view) canvasViewRef = null
                                            },
                                        )
                                    }
                                },
                            )
                        },
                        controlsPane = {
                            PhoneMirrorControlsCard(
                                cardBorder = cardBorder,
                                tooltip = tooltip,
                                keepPhoneScreenOff = keepPhoneScreenOff,
                                dexAlwaysOff = dexAlwaysOff,
                                onToggleKeepScreenOff = onToggleKeepScreenOff,
                                showStartStop = true,
                                userPaused = userPaused,
                                startStopEnabled = shizuku == ShizukuStatus.READY && !pipActive,
                                onToggleMirroring = onToggleMirroring,
                                pipActive = pipActive,
                                pipEnabled = shizuku == ShizukuStatus.READY,
                                onTogglePip = onTogglePip,
                                showRotate = true,
                                rotateEnabled = shizuku == ShizukuStatus.READY &&
                                    ((mirrorRunning && !userPaused) || pipActive) &&
                                    !rotatingScreen,
                                onRotateScreen = onRotateScreen,
                                showPower = true,
                                phoneState = phoneState,
                                powerEnabled = shizuku == ShizukuStatus.READY &&
                                    ((mirrorRunning && !userPaused) || pipActive) &&
                                    !dexAlwaysOff,
                                onPowerAction = onPowerAction,
                                hasOverlayPermission = hasOverlayPermission,
                                pacingWarningVisible = pacingWarningVisible,
                                errorMessage = if (mirrorRunning) errorMessage else "",
                            )
                        },
                    )
                }
            }
        }
    }

    fun destroy() {
        if (!released) {
            released = true
            client.releaseRef()
        }
    }

    companion object {
        const val OPEN_PAGE = PhoneMirrorClient.OPEN_PAGE
        private const val PREFS_NAME = "phonemirror_prefs"
        private const val KEY_PREFER_SCREENSHOT = "prefer_screenshot"
        private const val KEY_KEEP_SCREEN_OFF = "keep_screen_off"
        private const val BACKEND_VIRTUAL = "virtual"
        private const val BACKEND_CAPTURE = "screencap"
    }
}

/**
 * Keeps [mirrorPane] and [controlsPane] at fixed child indices across wide two-column and
 * narrow single-column layouts so resizing the window never detaches the mirror Surface.
 */
@Composable
private fun ResponsiveMirrorLayout(
    isTwoColumn: Boolean,
    targetTwoColumnHeight: Dp,
    horizontalSpacing: Dp,
    verticalSpacing: Dp,
    mirrorPane: @Composable () -> Unit,
    controlsPane: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { mirrorPane() }
            Box { controlsPane() }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val totalW = constraints.maxWidth.coerceAtLeast(0)
        val hGap = horizontalSpacing.roundToPx()
        val vGap = verticalSpacing.roundToPx()
        val targetH = targetTwoColumnHeight.roundToPx()
        val mirrorMeasurable = measurables[0]
        val controlsMeasurable = measurables[1]

        if (isTwoColumn && totalW > hGap) {
            val minControls = 248.dp.roundToPx()
            val maxControls = 300.dp.roundToPx()
            val maxControlsShare = ((totalW - hGap) * 0.42f).roundToInt().coerceAtLeast(180.dp.roundToPx())
            val controlsW = (totalW * 0.30f).roundToInt()
                .coerceIn(minControls.coerceAtMost(maxControlsShare), maxControls.coerceAtMost(maxControlsShare))
            val mirrorW = (totalW - controlsW - hGap).coerceAtLeast(0)

            val controlsPlaceable = controlsMeasurable.measure(
                Constraints(
                    minWidth = controlsW,
                    maxWidth = controlsW,
                    minHeight = 0,
                    maxHeight = Constraints.Infinity,
                ),
            )
            val rowH = max(targetH, controlsPlaceable.height)
            val mirrorPlaceable = mirrorMeasurable.measure(
                Constraints(
                    minWidth = mirrorW,
                    maxWidth = mirrorW,
                    minHeight = rowH,
                    maxHeight = rowH,
                ),
            )
            layout(totalW, rowH) {
                mirrorPlaceable.placeRelative(0, 0)
                controlsPlaceable.placeRelative(mirrorW + hGap, 0)
            }
        } else {
            val minMirrorH = 340.dp.roundToPx()
            val maxMirrorH = 560.dp.roundToPx()
            val mirrorH = (targetH * 0.72f).roundToInt().coerceIn(minMirrorH, maxMirrorH)
            val mirrorPlaceable = mirrorMeasurable.measure(
                Constraints(
                    minWidth = totalW,
                    maxWidth = totalW,
                    minHeight = mirrorH,
                    maxHeight = mirrorH,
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
            val totalH = mirrorPlaceable.height + vGap + controlsPlaceable.height
            layout(totalW, totalH) {
                mirrorPlaceable.placeRelative(0, 0)
                controlsPlaceable.placeRelative(0, mirrorPlaceable.height + vGap)
            }
        }
    }
}

@Composable
private fun PhoneDisplayStatusCard(
    shizuku: ShizukuStatus,
    pipActive: Boolean,
    detectedDexId: Int,
    detectedDexName: String,
    launchError: String,
    cardBorder: Color,
    onManageShizuku: () -> Unit,
    onOpenOnDex: () -> Unit,
    onStopPip: () -> Unit,
) {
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
            when {
                shizuku != ShizukuStatus.READY -> {
                    Text(
                        text = stringResource(R.string.pm_need_shizuku_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.pm_need_shizuku_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onManageShizuku,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.pm_manage_shizuku))
                    }
                }
                pipActive -> {
                    Text(
                        text = stringResource(R.string.pm_pip_running_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.pm_pip_running_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(
                        onClick = onStopPip,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.pm_pip_active_button))
                    }
                }
                else -> {
                    Text(
                        text = stringResource(R.string.pm_on_phone_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    val desc = if (detectedDexId > 0) {
                        val detail = stringResource(R.string.pm_detected_dex, detectedDexId, detectedDexName)
                        if (launchError.isNotEmpty()) "$detail\n$launchError" else detail
                    } else {
                        stringResource(R.string.pm_on_phone_desc)
                    }
                    Text(
                        text = desc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (detectedDexId > 0) {
                        Button(
                            onClick = onOpenOnDex,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.pm_open_on_dex))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhoneMirrorControlsCard(
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    keepPhoneScreenOff: Boolean,
    dexAlwaysOff: Boolean,
    onToggleKeepScreenOff: (Boolean) -> Unit,
    showStartStop: Boolean,
    userPaused: Boolean,
    startStopEnabled: Boolean,
    onToggleMirroring: () -> Unit,
    pipActive: Boolean,
    pipEnabled: Boolean,
    onTogglePip: () -> Unit,
    showRotate: Boolean,
    rotateEnabled: Boolean,
    onRotateScreen: () -> Unit,
    showPower: Boolean,
    phoneState: Int,
    powerEnabled: Boolean,
    onPowerAction: () -> Unit,
    hasOverlayPermission: Boolean,
    pacingWarningVisible: Boolean,
    errorMessage: String,
) {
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
                text = stringResource(R.string.z_pm_controls_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            tooltip(stringResource(R.string.tip_pm_screen_off)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .toggleable(
                            value = keepPhoneScreenOff || dexAlwaysOff,
                            enabled = !dexAlwaysOff,
                            role = Role.Switch,
                            onValueChange = onToggleKeepScreenOff,
                        )
                        .focusProperties { canFocus = false }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.pm_screen_off_control),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (dexAlwaysOff) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = keepPhoneScreenOff || dexAlwaysOff,
                        onCheckedChange = null,
                        enabled = !dexAlwaysOff,
                    )
                }
            }

            if (dexAlwaysOff) {
                Text(
                    text = stringResource(R.string.pm_dex_screen_off_locked_toast),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (pacingWarningVisible) {
                Text(
                    text = stringResource(R.string.pm_phone_panel_pacing_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (showStartStop) {
                tooltip(stringResource(R.string.tip_pm_start_stop)) {
                    if (userPaused) {
                        Button(
                            onClick = onToggleMirroring,
                            enabled = startStopEnabled,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .focusProperties { canFocus = false },
                        ) {
                            Text(
                                text = stringResource(R.string.z_pm_start_mirroring),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onToggleMirroring,
                            enabled = startStopEnabled,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .focusProperties { canFocus = false },
                        ) {
                            Text(
                                text = stringResource(R.string.z_pm_stop_mirroring),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            tooltip(stringResource(R.string.tip_pm_pip)) {
                FilledTonalButton(
                    onClick = onTogglePip,
                    enabled = pipEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .tutorialAnchor("mirror:pip")
                        .focusProperties { canFocus = false },
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_pm_pip),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (pipActive) {
                            stringResource(R.string.pm_pip_active_button)
                        } else {
                            stringResource(R.string.pm_pip_button)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (showRotate || showPower) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (showRotate) {
                        val rotateLabel = stringResource(R.string.z_pm_pip_rotate)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            tooltip(rotateLabel) {
                                CompactActionTileButton(
                                    iconRes = R.drawable.z_ic_pm_rotate,
                                    label = rotateLabel,
                                    enabled = rotateEnabled,
                                    primaryContainerStyle = true,
                                    cardBorder = cardBorder,
                                    onClick = onRotateScreen,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                    if (showPower) {
                        val powerLabel = if (phoneState != Display.STATE_ON) {
                            stringResource(R.string.pm_wake_screen)
                        } else {
                            stringResource(R.string.pm_power_toggle)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            tooltip(stringResource(R.string.tip_pm_power)) {
                                CompactActionTileButton(
                                    iconRes = R.drawable.ic_pm_power,
                                    label = powerLabel,
                                    enabled = powerEnabled,
                                    primaryContainerStyle = false,
                                    cardBorder = cardBorder,
                                    onClick = onPowerAction,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }

            if (!hasOverlayPermission) {
                Text(
                    text = stringResource(R.string.pm_pip_need_permission),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (errorMessage.isNotEmpty()) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun CompactActionTileButton(
    iconRes: Int,
    label: String,
    enabled: Boolean,
    primaryContainerStyle: Boolean,
    cardBorder: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = when {
        primaryContainerStyle && enabled -> MaterialTheme.colorScheme.primaryContainer
        primaryContainerStyle -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        else -> Color.Transparent
    }
    val borderColor = when {
        primaryContainerStyle && enabled -> MaterialTheme.colorScheme.primary
        enabled -> cardBorder
        else -> cardBorder.copy(alpha = 0.5f)
    }
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        primaryContainerStyle -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    ComposeSurface(
        modifier = modifier
            .heightIn(min = 68.dp)
            .clip(RoundedCornerShape(CARD_CORNER))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .focusProperties { canFocus = false },
        shape = RoundedCornerShape(CARD_CORNER),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(CARD_BORDER_WIDTH, borderColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                ),
                color = contentColor,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MirrorStageCard(
    title: String,
    subtitle: String,
    cardBorder: Color,
    phoneWidth: Int,
    phoneHeight: Int,
    phoneState: Int,
    canControlMirror: Boolean,
    hasKeyboardFocus: Boolean,
    pipActive: Boolean,
    shizuku: ShizukuStatus,
    mirrorRunning: Boolean,
    userPaused: Boolean,
    errorMessage: String,
    onManageShizuku: () -> Unit,
    onStopPip: () -> Unit,
    onStartOrRetry: () -> Unit,
    onWakePhone: () -> Unit,
    onNavAction: (Int) -> Unit,
    canvasContent: @Composable () -> Unit,
) {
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
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                if (maxWidth <= 0.dp || maxHeight <= 0.dp) return@BoxWithConstraints
                val safeRatio = (phoneWidth.toFloat() / phoneHeight.coerceAtLeast(1).toFloat())
                    .coerceIn(0.25f, 4f)
                val availW = maxWidth
                val availH = maxHeight
                val fittedW = if (availW / availH > safeRatio) availH * safeRatio else availW
                val fittedH = fittedW / safeRatio

                val frameBorderColor = if (hasKeyboardFocus && canControlMirror) {
                    MaterialTheme.colorScheme.primary
                } else {
                    cardBorder
                }
                val frameBorderWidth = if (hasKeyboardFocus && canControlMirror) 2.dp else 1.dp

                ComposeSurface(
                    modifier = Modifier.size(fittedW, fittedH),
                    shape = RoundedCornerShape(CARD_CORNER),
                    color = Color(0xFF0A0E17),
                    border = BorderStroke(frameBorderWidth, frameBorderColor),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        canvasContent()

                        when {
                            pipActive -> {
                                BlockingNoticeOverlay(
                                    title = stringResource(R.string.pm_pip_running_title),
                                    body = stringResource(R.string.pm_pip_running_desc),
                                    buttonLabel = stringResource(R.string.pm_pip_active_button),
                                    cardBorder = cardBorder,
                                    onAction = onStopPip,
                                )
                            }
                            shizuku != ShizukuStatus.READY -> {
                                BlockingNoticeOverlay(
                                    title = stringResource(R.string.pm_need_shizuku_title),
                                    body = stringResource(R.string.pm_need_shizuku_desc),
                                    buttonLabel = stringResource(R.string.pm_manage_shizuku),
                                    cardBorder = cardBorder,
                                    onAction = onManageShizuku,
                                )
                            }
                            errorMessage.isNotEmpty() && !mirrorRunning -> {
                                BlockingNoticeOverlay(
                                    title = errorMessage,
                                    body = "",
                                    buttonLabel = stringResource(R.string.pm_retry),
                                    cardBorder = cardBorder,
                                    onAction = onStartOrRetry,
                                )
                            }
                            userPaused && !mirrorRunning -> {
                                BlockingNoticeOverlay(
                                    title = stringResource(R.string.pm_idle_title),
                                    body = stringResource(R.string.pm_idle_desc),
                                    buttonLabel = stringResource(R.string.z_pm_start_mirroring),
                                    cardBorder = cardBorder,
                                    onAction = onStartOrRetry,
                                )
                            }
                            phoneState != Display.STATE_ON && mirrorRunning -> {
                                // Non-blocking top banner: touch/mouse/keyboard/nav still pass straight through.
                                ComposeSurface(
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(12.dp),
                                    shape = RoundedCornerShape(CARD_CORNER),
                                    color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
                                    border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.pm_screen_off_banner),
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        TextButton(
                                            onClick = onWakePhone,
                                            modifier = Modifier.focusProperties { canFocus = false },
                                        ) {
                                            Text(stringResource(R.string.pm_wake_screen))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CompactNavigationBar(
                    enabled = canControlMirror,
                    cardBorder = cardBorder,
                    onBack = { onNavAction(PhoneNavAction.BACK) },
                    onHome = { onNavAction(PhoneNavAction.HOME) },
                    onRecents = { onNavAction(PhoneNavAction.RECENTS) },
                )

                Text(
                    text = if (hasKeyboardFocus && canControlMirror) {
                        stringResource(R.string.pm_keyboard_ready)
                    } else {
                        stringResource(R.string.pm_keyboard_hint)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (hasKeyboardFocus && canControlMirror) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactNavigationBar(
    enabled: Boolean,
    cardBorder: Color,
    onBack: () -> Unit,
    onHome: () -> Unit,
    onRecents: () -> Unit,
) {
    ComposeSurface(
        shape = RoundedCornerShape(CARD_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
    ) {
        FlowRow(
            modifier = Modifier.padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.Center,
        ) {
            CompactNavItem(
                iconRes = R.drawable.ic_pm_back,
                label = stringResource(R.string.pm_nav_back),
                enabled = enabled,
                onClick = onBack,
            )
            CompactNavItem(
                iconRes = R.drawable.ic_pm_home,
                label = stringResource(R.string.pm_nav_home),
                enabled = enabled,
                onClick = onHome,
            )
            CompactNavItem(
                iconRes = R.drawable.ic_pm_recents,
                label = stringResource(R.string.pm_nav_recents),
                enabled = enabled,
                onClick = onRecents,
            )
        }
    }
}

@Composable
private fun CompactNavItem(
    iconRes: Int,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }
    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .focusProperties { canFocus = false }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun BlockingNoticeOverlay(
    title: String,
    body: String,
    cardBorder: Color,
    buttonLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xD90A0E17))
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Card(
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
                    .widthIn(max = 360.dp)
                    .padding(CARD_PADDING),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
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
                    Button(
                        onClick = onAction,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(buttonLabel)
                    }
                }
            }
        }
    }
}
