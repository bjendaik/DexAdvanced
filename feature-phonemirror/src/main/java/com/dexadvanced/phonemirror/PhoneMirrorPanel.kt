package com.dexadvanced.phonemirror

import android.content.Context
import com.dexadvanced.shizuku.BilingualMessages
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipDefaults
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.delay
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.dexadvanced.notifications.HoverTooltips
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PhoneMirrorPanel(private val host: ComponentActivity) {
    private val client = PhoneMirrorClient.shared(host).apply { acquire() }
    private val prefs = host.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var released = false

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun Content(
        shizuku: ShizukuStatus,
        onManageShizuku: () -> Unit,
        heading: @Composable () -> Unit,
        phonePanelPacingNotice: Boolean = false,
    ) {
        val context = LocalContext.current
        val hostView = LocalView.current
        val scope = rememberCoroutineScope()
        val displayManager = remember { context.getSystemService(DisplayManager::class.java) }

        var hostStarted by remember {
            mutableStateOf(host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        var hostDisplayId by remember {
            mutableIntStateOf(hostView.display?.displayId ?: Display.DEFAULT_DISPLAY)
        }
        var phoneWidth by remember { mutableIntStateOf(1080) }
        var phoneHeight by remember { mutableIntStateOf(2340) }
        var phoneDpi by remember { mutableIntStateOf(420) }
        var phoneState by remember { mutableIntStateOf(Display.STATE_ON) }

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

        fun refreshLocalDisplayMetrics() {
            hostView.display?.displayId?.let { hostDisplayId = it }
            canvasViewRef?.currentHostDisplayId()?.let { hostDisplayId = it }
            val phone = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            if (phone != null) {
                val mode = phone.mode
                val rot = phone.rotation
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
                    scope.launch { client.stopMirror() }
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

        val canControlMirror = mirrorRunning &&
            !userPaused &&
            !pipActive &&
            hostDisplayId != Display.DEFAULT_DISPLAY &&
            shizuku == ShizukuStatus.READY

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val horizontalPad = if (maxWidth >= 680.dp) 24.dp else 14.dp
            Column(
                modifier = Modifier
                    .widthIn(max = 1120.dp)
                    .fillMaxSize()
                    .padding(horizontal = horizontalPad, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header & Toolbar
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        heading()
                        val statusText = when {
                            shizuku != ShizukuStatus.READY -> shizuku.getLabel(context)
                            hostDisplayId == Display.DEFAULT_DISPLAY -> stringResource(R.string.pm_status_phone_display)
                            mirrorRunning -> {
                                val backendLabel = if (activeBackend == BACKEND_CAPTURE) {
                                    stringResource(R.string.pm_backend_capture)
                                } else {
                                    stringResource(R.string.pm_backend_virtual)
                                }
                                if (physicalScreenOffActive) {
                                    stringResource(R.string.pm_screen_off_active)
                                } else {
                                    stringResource(R.string.pm_status_mirroring, phoneWidth, phoneHeight, backendLabel)
                                }
                            }
                            userPaused -> stringResource(R.string.pm_status_paused)
                            else -> stringResource(R.string.pm_status_starting)
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MirrorTooltip(stringResource(R.string.tip_pm_screen_off)) {
                            FilterChip(
                                selected = keepPhoneScreenOff || dexAlwaysOff,
                                enabled = !dexAlwaysOff,
                                onClick = {
                                    val next = !keepPhoneScreenOff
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
                                },
                                label = { Text(stringResource(R.string.pm_screen_off_control)) },
                                modifier = Modifier.focusProperties { canFocus = false },
                            )
                        }
                        MirrorTooltip(stringResource(R.string.tip_pm_mode_fallback)) {
                            FilterChip(
                                selected = preferScreenshot,
                                onClick = {
                                    val next = !preferScreenshot
                                    preferScreenshot = next
                                    prefs.edit().putBoolean(KEY_PREFER_SCREENSHOT, next).apply()
                                },
                                label = { Text(stringResource(R.string.pm_mode_fallback)) },
                                modifier = Modifier.focusProperties { canFocus = false },
                            )
                        }
                        MirrorTooltip(stringResource(R.string.tip_pm_power)) {
                            OutlinedButton(
                                onClick = {
                                    val action = if (phoneState != Display.STATE_ON) {
                                        PhoneNavAction.WAKE
                                    } else {
                                        PhoneNavAction.POWER
                                    }
                                    client.sendNavAction(action)
                                },
                                enabled = shizuku == ShizukuStatus.READY &&
                                    ((mirrorRunning && !userPaused) || pipActive) &&
                                    !dexAlwaysOff,
                                modifier = Modifier.focusProperties { canFocus = false },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_pm_power),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (phoneState != Display.STATE_ON) {
                                        stringResource(R.string.pm_wake_screen)
                                    } else {
                                        stringResource(R.string.pm_power_toggle)
                                    },
                                )
                            }
                        }
                        MirrorTooltip(stringResource(R.string.tip_pm_pip)) {
                            FilledTonalButton(
                                onClick = {
                                    if (pipActive) {
                                        PhoneMirrorOverlayService.stop(context)
                                        return@FilledTonalButton
                                    }
                                    val targetDisplay = if (hostDisplayId != Display.DEFAULT_DISPLAY) {
                                        hostDisplayId
                                    } else {
                                        detectedDexId
                                    }
                                    if (targetDisplay <= Display.DEFAULT_DISPLAY) return@FilledTonalButton
                                    scope.launch {
                                        var canDraw = Settings.canDrawOverlays(context)
                                        if (!canDraw) {
                                            runCatching { client.allowOverlayPermission() }
                                            canDraw = Settings.canDrawOverlays(context)
                                        }
                                        if (!canDraw) {
                                            errorMessage = context.getString(R.string.pm_pip_need_permission)
                                            val permIntent = Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}"),
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            runCatching { context.startActivity(permIntent) }
                                            return@launch
                                        }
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
                                },
                                enabled = shizuku == ShizukuStatus.READY &&
                                    (pipActive || hostDisplayId != Display.DEFAULT_DISPLAY || detectedDexId > 0),
                                modifier = Modifier.focusProperties { canFocus = false },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_pm_pip),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (pipActive) stringResource(R.string.pm_pip_active_button)
                                    else stringResource(R.string.pm_pip_button),
                                )
                            }
                        }
                        MirrorTooltip(stringResource(R.string.tip_pm_start_stop)) {
                            FilledTonalButton(
                                onClick = {
                                    userPaused = !userPaused
                                    if (!userPaused) mirrorSessionNonce++
                                },
                                enabled = shizuku == ShizukuStatus.READY && hostDisplayId != Display.DEFAULT_DISPLAY && !pipActive,
                                modifier = Modifier.focusProperties { canFocus = false },
                            ) {
                                Text(
                                    if (userPaused) stringResource(R.string.pm_start)
                                    else stringResource(R.string.pm_stop),
                                )
                            }
                        }
                    }
                }

                // Live Mirror Viewport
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

                    val borderColor = if (hasKeyboardFocus) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }

                    ComposeSurface(
                        modifier = Modifier.size(fittedW, fittedH),
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0xFF0A0E17),
                        border = BorderStroke(if (hasKeyboardFocus && canControlMirror) 2.dp else 1.dp, borderColor),
                    ) {
                        Box(Modifier.fillMaxSize()) {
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
                                        it.inputEnabled = canControlMirror
                                        canvasViewRef = it
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                                update = { view ->
                                    view.inputEnabled = canControlMirror
                                },
                                onReset = null,
                                onRelease = { view ->
                                    view.inputEnabled = false
                                    if (canvasViewRef === view) canvasViewRef = null
                                },
                            )

                            when {
                                pipActive -> {
                                    BlockingNoticeOverlay(
                                        title = stringResource(R.string.pm_pip_running_title),
                                        body = stringResource(R.string.pm_pip_running_desc),
                                        buttonLabel = stringResource(R.string.pm_pip_active_button),
                                        onAction = { PhoneMirrorOverlayService.stop(context) },
                                    )
                                }
                                shizuku != ShizukuStatus.READY -> {
                                    BlockingNoticeOverlay(
                                        title = stringResource(R.string.pm_need_shizuku_title),
                                        body = stringResource(R.string.pm_need_shizuku_desc),
                                        buttonLabel = stringResource(R.string.pm_manage_shizuku),
                                        onAction = onManageShizuku,
                                    )
                                }
                                hostDisplayId == Display.DEFAULT_DISPLAY -> {
                                    val desc = if (detectedDexId > 0) {
                                        val detail = stringResource(R.string.pm_detected_dex, detectedDexId, detectedDexName)
                                        if (launchError.isNotEmpty()) "$detail\n$launchError" else detail
                                    } else {
                                        stringResource(R.string.pm_on_phone_desc)
                                    }
                                    BlockingNoticeOverlay(
                                        title = stringResource(R.string.pm_on_phone_title),
                                        body = desc,
                                        buttonLabel = if (detectedDexId > 0) stringResource(R.string.pm_open_on_dex) else null,
                                        onAction = if (detectedDexId > 0) {
                                            {
                                                scope.launch {
                                                    launchError = runCatching {
                                                        client.launchOnDisplay(detectedDexId)
                                                    }.getOrElse { it.localizedMessage.orEmpty() }
                                                }
                                            }
                                        } else null,
                                    )
                                }
                                errorMessage.isNotEmpty() && !mirrorRunning -> {
                                    BlockingNoticeOverlay(
                                        title = BilingualMessages.localize(context, R.raw.mirror_messages, errorMessage),
                                        body = "",
                                        buttonLabel = stringResource(R.string.pm_retry),
                                        onAction = {
                                            errorMessage = ""
                                            userPaused = false
                                            mirrorSessionNonce++
                                        },
                                    )
                                }
                                userPaused && !mirrorRunning -> {
                                    BlockingNoticeOverlay(
                                        title = stringResource(R.string.pm_idle_title),
                                        body = stringResource(R.string.pm_idle_desc),
                                        buttonLabel = stringResource(R.string.pm_start),
                                        onAction = {
                                            errorMessage = ""
                                            userPaused = false
                                            mirrorSessionNonce++
                                        },
                                    )
                                }
                                phoneState != Display.STATE_ON && mirrorRunning -> {
                                    // Non-blocking top banner: touch/mouse/keyboard/nav still pass straight through.
                                    ComposeSurface(
                                        modifier = Modifier
                                            .align(Alignment.TopCenter)
                                            .padding(12.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.pm_screen_off_banner),
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            TextButton(
                                                onClick = { client.sendNavAction(PhoneNavAction.WAKE) },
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

                // Navigation Buttons (Back, Home, Recents) + Keyboard/Mouse Hint
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ComposeSurface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            NavControlButton(
                                iconRes = R.drawable.ic_pm_back,
                                label = stringResource(R.string.pm_nav_back),
                                enabled = canControlMirror,
                                onClick = {
                                    client.sendNavAction(PhoneNavAction.BACK)
                                    canvasViewRef?.requestFocus()
                                },
                            )
                            NavControlButton(
                                iconRes = R.drawable.ic_pm_home,
                                label = stringResource(R.string.pm_nav_home),
                                enabled = canControlMirror,
                                onClick = {
                                    client.sendNavAction(PhoneNavAction.HOME)
                                    canvasViewRef?.requestFocus()
                                },
                            )
                            NavControlButton(
                                iconRes = R.drawable.ic_pm_recents,
                                label = stringResource(R.string.pm_nav_recents),
                                enabled = canControlMirror,
                                onClick = {
                                    client.sendNavAction(PhoneNavAction.RECENTS)
                                    canvasViewRef?.requestFocus()
                                },
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (hasKeyboardFocus) {
                                stringResource(R.string.pm_keyboard_ready)
                            } else {
                                stringResource(R.string.pm_keyboard_hint)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hasKeyboardFocus) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Text(
                            text = stringResource(R.string.pm_controls_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (phonePanelPacingNotice && (keepPhoneScreenOff || dexAlwaysOff || phoneState != Display.STATE_ON || physicalScreenOffActive)) {
                        Text(
                            text = stringResource(R.string.pm_phone_panel_pacing_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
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
        const val OPEN_PAGE = "com.dexadvanced.app.OPEN_PHONE_MIRROR"
        private const val PREFS_NAME = "phonemirror_prefs"
        private const val KEY_PREFER_SCREENSHOT = "prefer_screenshot"
        private const val KEY_KEEP_SCREEN_OFF = "keep_screen_off"
        private const val BACKEND_VIRTUAL = "virtual"
        private const val BACKEND_CAPTURE = "screencap"
    }
}

@Composable
private fun NavControlButton(
    iconRes: Int,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .height(40.dp)
            .focusProperties { canFocus = false },
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = label,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(label)
    }
}

@Composable
private fun BlockingNoticeOverlay(
    title: String,
    body: String,
    buttonLabel: String? = null,
    onAction: (() -> Unit)? = null,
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
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MirrorTooltip(tip: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(HoverTooltips.isEnabled(context)) }
    DisposableEffect(context) {
        val observer = HoverTooltips.observe(context) { enabled = it }
        enabled = HoverTooltips.isEnabled(context)
        onDispose { observer.close() }
    }
    var hovering by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, hovering, tip) {
        visible = false
        if (enabled && hovering && tip.isNotEmpty()) {
            delay(HoverTooltips.HOVER_DELAY_MS)
            visible = true
        }
    }
    val positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider()
    Box(
        modifier = modifier.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    when (event.type) {
                        PointerEventType.Enter -> hovering = true
                        PointerEventType.Exit, PointerEventType.Press -> {
                            hovering = false
                            visible = false
                        }
                    }
                }
            }
        },
        propagateMinConstraints = true,
    ) {
        content()
        if (visible && enabled) {
            Popup(
                popupPositionProvider = positionProvider,
                properties = PopupProperties(
                    focusable = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                ComposeSurface(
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
