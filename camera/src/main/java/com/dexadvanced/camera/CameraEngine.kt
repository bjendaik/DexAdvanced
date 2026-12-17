package com.dexadvanced.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.ContextCompat
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import com.dexadvanced.shizuku.DiagnosticLog
import java.lang.ref.WeakReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class CameraOwnerMode { NONE, PANEL, OVERLAY }

enum class CameraStreamStatus {
    IDLE, CONNECTING, STREAMING, STOPPING, WAITING_FOR_USB, REQUESTING_USB_PERMISSION, RECONNECTING, ERROR,
}

data class CameraErrorInfo(val code: CameraErrorCode, val detail: String? = null)

data class CameraEngineState(
    val owner: CameraOwnerMode = CameraOwnerMode.NONE,
    val status: CameraStreamStatus = CameraStreamStatus.IDLE,
    val sources: List<CameraSourceDescriptor> = emptyList(),
    val activeSource: CameraSourceDescriptor? = null,
    val activeResolution: CameraResolution? = null,
    val activeFormat: CameraStreamFormat? = null,
    val activeFps: CameraFpsRange? = null,
    val signalLost: Boolean = false,
    val error: CameraErrorInfo? = null,
)

/** Owns the logical preview, permission and lease for both Camera2 and the remote UVC producer. */
class CameraEngine internal constructor(
    private val appContext: Context,
    private val providers: List<CameraSourceProvider> = listOf(CompositeCameraSourceProvider()),
) {
    private data class Preview(
        val owner: CameraOwnerMode,
        val source: CameraSourceDescriptor,
        val config: CameraStreamConfig,
        val texture: SurfaceTexture,
        val surface: Surface,
        val preferenceKey: String = source.preferenceKey,
        val reconnect: UsbReconnectTarget? = null,
        val restartCount: Int = 0,
        val replaceTarget: ((SurfaceTexture, (SurfaceTexture, Surface) -> Unit) -> Boolean)? = null,
    )

    private class Session(val thread: HandlerThread, val backend: CameraSource, val lane: String) {
        val closed = CompletableDeferred<Unit>()
        var openWatchdog: Job? = null
        var signalWatchdog: Job? = null
        var lastFrame = 0L
        var closeTimedOut = false
    }

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs = CameraPreferences(appContext)
    private val cameraManager = appContext.getSystemService(CameraManager::class.java)
    private val sessions = CameraSessionLifecycle<Session>()
    private val resources = setOf(ResourceCatalog.CAMERA_PREVIEW)
    private val detached = mutableMapOf<Int, String>()
    private var wanted: Preview? = null
    private var permissionRequest: Job? = null
    private var recoveryDelay: Job? = null
    private var replacingTarget: Preview? = null
    private var lastUvcTarget: WeakReference<SurfaceTexture>? = null
    private var handover: Session? = null
    private var refCount = 0
    private var availabilityRegistered = false
    private val _state = MutableStateFlow(CameraEngineState())
    val state = _state.asStateFlow()

    private val usbMonitor = UsbDeviceMonitor(
        context = appContext,
        onDeviceAttached = { device ->
            engineScope.launch { onUsbAttached(device.deviceId, device.deviceName) }
        },
        onDeviceDetached = { device -> engineScope.launch { onUsbDetached(device.deviceId, device.deviceName) } },
    )

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            engineScope.launch { refreshAndReconnect() }
        }
    }

    @Synchronized
    fun acquire() {
        refCount++
        if (!availabilityRegistered) {
            runCatching {
                cameraManager?.registerAvailabilityCallback(availabilityCallback, Handler(Looper.getMainLooper()))
                availabilityRegistered = true
            }
        }
        usbMonitor.register()
    }

    @Synchronized
    fun releaseRef() {
        if (refCount > 0) refCount--
        unregisterIfUnused()
    }

    @Synchronized
    private fun unregisterIfUnused() {
        if (refCount != 0 || _state.value.owner != CameraOwnerMode.NONE) return
        if (availabilityRegistered) {
            availabilityRegistered = false
            cameraManager?.unregisterAvailabilityCallback(availabilityCallback)
        }
        usbMonitor.unregister()
    }

    fun refreshSources(): List<CameraSourceDescriptor> {
        val sources = providers.flatMap { it.discoverSources(appContext) }.map { source ->
            prefs.sourceSettingsKey(source.sourceId)?.let { source.copy(preferenceKeyOverride = it) } ?: source
        }
        val discovered = synchronized(detached) {
            detached.entries.removeAll { entry ->
                sources.none { it.usbDeviceId == entry.key && it.usbDeviceName == entry.value }
            }
            sources.filterNot { it.usbDeviceName != null && detached[it.usbDeviceId] == it.usbDeviceName }
        }
        _state.update { it.copy(sources = discovered) }
        return discovered
    }

    fun resolvePreferredSource(sources: List<CameraSourceDescriptor> = refreshSources()): CameraSourceDescriptor? {
        val savedId = prefs.selectedSourceId()
        return sources.firstOrNull { it.sourceId == savedId } ?: sources.firstOrNull()
    }

    fun resolvePreferredFormat(source: CameraSourceDescriptor): CameraStreamFormat =
        prefs.savedFormat(source.preferenceKey)?.takeIf { it in source.availableFormats() } ?: source.selectDefaultFormat()

    fun resolvePreferredResolution(
        source: CameraSourceDescriptor,
        format: CameraStreamFormat = resolvePreferredFormat(source),
    ): CameraResolution? {
        val saved = prefs.savedResolution(source.preferenceKey) ?: prefs.savedResolution(source.sourceId)
        return saved?.takeIf { it in source.resolutionsForFormat(format) } ?: source.selectDefaultResolution(format)
    }

    fun resolvePreferredFps(
        source: CameraSourceDescriptor,
        format: CameraStreamFormat,
        resolution: CameraResolution,
    ): CameraFpsRange? {
        val supported = source.fpsFor(format, resolution)
        val saved = prefs.savedFps(source.preferenceKey)
        return supported.firstOrNull { it == saved }
            ?: supported.firstOrNull { it.maxFps == saved?.maxFps }
            ?: source.selectDefaultFps(format, resolution)
    }

    fun nextSwitchableSource(currentId: String?, sources: List<CameraSourceDescriptor>): CameraSourceDescriptor? {
        if (sources.isEmpty()) return null
        return sources[(sources.indexOfFirst { it.sourceId == currentId } + 1) % sources.size]
    }

    fun hasUsbPermission(source: CameraSourceDescriptor): Boolean =
        source.backend != CameraBackend.USB_UVC || usbMonitor.findDevice(source)?.let(usbMonitor::hasPermission) == true

    fun notifyFrameRendered(owner: CameraOwnerMode, texture: SurfaceTexture) {
        val request = wanted ?: return
        if (request.owner == owner && request.texture === texture) {
            val session = sessions.current ?: return
            session.backend.notifyFrameRendered()
            if (session.signalWatchdog != null) {
                session.lastFrame = SystemClock.elapsedRealtime()
                if (_state.value.signalLost) _state.update { it.copy(signalLost = false) }
            }
        }
    }

    fun surfaceDestroyed(owner: CameraOwnerMode, texture: SurfaceTexture) {
        val request = wanted ?: return
        if (request.owner == owner && request.texture === texture) stopPreview()
    }

    suspend fun startPreview(
        owner: CameraOwnerMode,
        source: CameraSourceDescriptor,
        resolution: CameraResolution,
        surfaceTexture: SurfaceTexture,
        surface: Surface,
        format: CameraStreamFormat = resolvePreferredFormat(source),
        fpsRange: CameraFpsRange? = resolvePreferredFps(source, format, resolution),
        replaceTarget: ((SurfaceTexture, (SurfaceTexture, Surface) -> Unit) -> Boolean)? = null,
    ) = withContext(Dispatchers.Main.immediate) {
        require(owner != CameraOwnerMode.NONE)
        val config = CameraStreamConfig(resolution, format, fpsRange)
        val previous = wanted
        if (previous?.owner == owner && previous.surface === surface &&
            previous.source.sourceId == source.sourceId && previous.source.usbDeviceId == source.usbDeviceId &&
            (previous.config == config || (sessions.current != null &&
                config == CameraStreamConfig(_state.value.activeResolution ?: resolution,
                    _state.value.activeFormat ?: format, _state.value.activeFps))) &&
            _state.value.status != CameraStreamStatus.ERROR) return@withContext

        cancelUsbPermission()
        cancelRecovery()
        val retiring = retireSession()
        if (retiring != null) handover = retiring
        val next = Preview(owner, source, config, surfaceTexture, surface,
            preferenceKey = previous?.takeIf { it.source.sourceId == source.sourceId }?.preferenceKey ?: source.preferenceKey,
            replaceTarget = replaceTarget)
        wanted = next
        show(next, if (handover == null) CameraStreamStatus.CONNECTING else CameraStreamStatus.STOPPING)
        advance()
    }

    suspend fun stopIfOwner(owner: CameraOwnerMode) = withContext(Dispatchers.Main.immediate) {
        if (wanted?.owner == owner || (wanted == null && _state.value.owner == owner)) stopPreview()
    }

    internal suspend fun retryUsb(owner: CameraOwnerMode) = withContext(Dispatchers.Main.immediate) {
        val request = wanted ?: return@withContext
        if (request.owner != owner || _state.value.error?.code?.isUsbRetryable != true) return@withContext
        val retry = request.copy(restartCount = 0)
        wanted = retry
        refreshSources()
        show(retry, CameraStreamStatus.RECONNECTING)
        advance()
    }

    suspend fun prepareForPackageChange() {
        val closing = withContext(Dispatchers.Main.immediate) {
            stopPreview()
            providers.filterIsInstance<CompositeCameraSourceProvider>().forEach { it.invalidateUsbCache() }
            sessions.retiring()
        }
        // A bound UVC session confirms closure only on Binder death. An unbound attempt never
        // received a Surface or opened USB, so it cannot own resources even if its empty process
        // is still being launched or cleaned up by Android.
        check(withTimeoutOrNull(PACKAGE_CHANGE_TIMEOUT_MS) {
            closing.forEach { it.closed.await() }
            true
        } == true) {
            "Camera backend has not finished closing"
        }
        CoreServices.resources().releaseSpecific(MODULE_ID, resources)
    }

    private fun stopPreview() {
        wanted = null
        cancelUsbPermission()
        cancelRecovery()
        retireSession()?.let { handover = it }
        show(null, CameraStreamStatus.IDLE)
        unregisterIfUnused()
    }

    private fun refreshAndReconnect() {
        refreshSources()
        if (_state.value.status == CameraStreamStatus.WAITING_FOR_USB) advance()
    }

    internal fun onUsbAttached(deviceId: Int, deviceName: String) {
        logUsbCamera("attach", deviceId, deviceName)
        synchronized(detached) { detached.remove(deviceId, deviceName) }
        refreshAndReconnect()
    }

    internal fun onUsbDetached(deviceId: Int, deviceName: String) {
        logUsbCamera("detach", deviceId, deviceName)
        val requests = _state.value.sources
        synchronized(detached) { detached[deviceId] = deviceName }
        providers.filterIsInstance<CompositeCameraSourceProvider>().forEach { it.invalidateUsbCache(deviceName) }
        val request = wanted
        if (request?.source?.usbDeviceId == deviceId && request.source.usbDeviceName == deviceName) {
            waitForUsb(request, requests)
        }
        refreshAndReconnect()
    }

    private fun waitForUsb(request: Preview, previousSources: List<CameraSourceDescriptor>) {
        val source = request.source
        val model = source.usbModelKey
        if (model == null) {
            fail(request, CameraErrorCode.DISCONNECTED, source.displayName)
            return
        }
        cancelUsbPermission()
        cancelRecoveryDelay()
        if (source.usbDeviceId != null && source.usbDeviceName != null) {
            synchronized(detached) { detached[source.usbDeviceId] = source.usbDeviceName }
        }
        retireSession()
        // Nothing can still stream from the physically removed device. Its lane stays quarantined.
        handover = null
        val peers = previousSources.filter { it.usbModelKey == model && it.usbDeviceId != source.usbDeviceId }
            .mapNotNull { it.usbDeviceId }.toSet()
        val target = UsbReconnectTarget(model, source.usbSerial ?: request.reconnect?.serial, peers)
        wanted = request.copy(reconnect = target, restartCount = 0)
        show(wanted, CameraStreamStatus.WAITING_FOR_USB)
    }

    private fun advance() {
        val request = wanted ?: return
        if (sessions.current != null || permissionRequest != null || recoveryDelay != null ||
            replacingTarget?.texture === request.texture) return
        val error = _state.value.error?.code
        if (error != null && error != CameraErrorCode.USB_TEARDOWN_BLOCKED) return
        if (!request.surface.isValid) {
            stopPreview()
            return
        }
        val reconnect = request.reconnect
        val source = if (reconnect != null) {
            reconnect.candidate(_state.value.sources) ?: run {
                show(request, CameraStreamStatus.WAITING_FOR_USB)
                return
            }
        } else {
            request.source
        }
        val usesUsbHost = source.backend == CameraBackend.USB_UVC
        if (!usesUsbHost) {
            if (handover != null) return
            if (sessions.blocked(source.lane)) {
                if (reconnect == null) show(request, CameraStreamStatus.STOPPING)
                return
            }
        }
        if (CoreServices.packageChange().isPreparingFor(MODULE_ID)) {
            fail(request, CameraErrorCode.RESOURCE_CONFLICT)
            return
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail(request, CameraErrorCode.PERMISSION_DENIED)
            return
        }
        var ready = request.copy(source = source)
        wanted = ready
        if (usesUsbHost && !hasUsbPermission(source)) {
            requestUsbPermission(ready)
            return
        }
        if (reconnect?.serial != null && source.usbSerial != reconnect.serial) {
            show(ready, CameraStreamStatus.WAITING_FOR_USB)
            return
        }
        // Permission is independent of teardown. Only native open needs a free lane.
        val retiring = sessions.retiring(source.lane)
        if (retiring != null || handover != null) {
            if (usesUsbHost && retiring?.closeTimedOut == true) {
                show(ready, CameraStreamStatus.ERROR, CameraErrorInfo(CameraErrorCode.USB_TEARDOWN_BLOCKED))
            } else {
                show(ready, CameraStreamStatus.STOPPING)
            }
            return
        }
        // After permission the OS may reveal the serial; preserve the existing preferences key.
        ready = ready.copy(source = ready.source.copy(preferenceKeyOverride = ready.preferenceKey))
        wanted = ready
        val replace = ready.replaceTarget
        if (lastUvcTarget?.get() === ready.texture && replace != null) {
            replacePreviewTarget(ready, replace)
            return
        }
        openSession(ready)
    }

    private fun replacePreviewTarget(
        request: Preview,
        replace: (SurfaceTexture, (SurfaceTexture, Surface) -> Unit) -> Boolean,
    ) {
        replacingTarget = request
        show(request, CameraStreamStatus.RECONNECTING)
        val accepted = replace(request.texture) { texture, surface ->
            val current = wanted
            if (replacingTarget === request && current != null && current.texture === request.texture) {
                replacingTarget = null
                wanted = current.copy(texture = texture, surface = surface)
                advance()
            }
        }
        if (!accepted) {
            replacingTarget = null
            fail(request, CameraErrorCode.OPEN_FAILED)
        }
    }

    private fun requestUsbPermission(candidate: Preview) {
        val source = candidate.source
        show(candidate, CameraStreamStatus.REQUESTING_USB_PERMISSION)
        permissionRequest = engineScope.launch {
            val result = withTimeoutOrNull(USB_PERMISSION_TIMEOUT_MS) { usbMonitor.requestPermission(source) }
            if (wanted !== candidate) return@launch
            permissionRequest = null
            if (result == null) logUsbCamera("permission.timeout", source.usbDeviceId, source.usbDeviceName)
            val current = usbMonitor.findDevice(source)
            when {
                current == null || result == UsbPermissionResult.DISCONNECTED -> {
                    waitForUsb(candidate, _state.value.sources)
                    refreshAndReconnect()
                }
                usbMonitor.hasPermission(current) -> {
                    val updated = refreshSources().firstOrNull {
                        it.backend == CameraBackend.USB_UVC && it.usbDeviceId == current.deviceId &&
                            it.usbDeviceName == current.deviceName
                    }
                    if (updated == null) {
                        waitForUsb(candidate, _state.value.sources)
                    } else {
                        wanted = candidate.copy(source = updated)
                        advance()
                    }
                }
                else -> {
                    val code = when (result) {
                        null -> CameraErrorCode.USB_PERMISSION_TIMEOUT
                        UsbPermissionResult.DENIED -> CameraErrorCode.USB_PERMISSION_DENIED
                        else -> CameraErrorCode.USB_PERMISSION_REQUEST_FAILED
                    }
                    show(candidate, CameraStreamStatus.ERROR, CameraErrorInfo(code, source.displayName))
                }
            }
        }
    }

    private fun cancelUsbPermission() {
        permissionRequest?.cancel()
        permissionRequest = null
    }

    private fun cancelRecoveryDelay() {
        recoveryDelay?.cancel()
        recoveryDelay = null
    }

    private fun cancelRecovery() {
        cancelRecoveryDelay()
        replacingTarget = null
    }

    private fun openSession(request: Preview) {
        val source = request.source
        val config = request.config
        val conflict = CoreServices.resources().acquire(MODULE_ID, resources)
        if (conflict != null) {
            fail(request, CameraErrorCode.RESOURCE_CONFLICT, conflict)
            return
        }
        val thread = HandlerThread("DexCamera-${source.lane}").apply { start() }
        val handler = Handler(thread.looper)
        val provider = providers.first { it.supports(source) }
        val session = Session(thread, provider.createSource(appContext, source, handler), source.lane)
        if (session.backend is RemoteUvcCameraSource) {
            lastUvcTarget = WeakReference(request.texture)
        }
        sessions.open(session.lane, session)
        if (source.backend == CameraBackend.USB_UVC) logUsbCamera("session.open", source.usbDeviceId, source.usbDeviceName)
        prefs.setSelectedSourceId(source.sourceId)
        if ('#' !in source.sourceId && request.preferenceKey != source.usbDeviceKey?.let { "usb:$it" }) {
            if (source.isExternal) prefs.setSourceSettingsKey(source.sourceId, request.preferenceKey)
        }
        if (request.reconnect == null && request.restartCount == 0) {
            prefs.saveFormat(request.preferenceKey, config.format)
            prefs.saveResolution(request.preferenceKey, config.resolution)
            config.fpsRange?.let { prefs.saveFps(request.preferenceKey, it) }
        }
        show(request, if (request.reconnect == null && request.restartCount == 0) {
            CameraStreamStatus.CONNECTING
        } else CameraStreamStatus.RECONNECTING)
        try {
            request.texture.setDefaultBufferSize(config.resolution.width, config.resolution.height)
            session.backend.open(request.surface, config, listener(session, request))
            if (source.backend != CameraBackend.USB_UVC) {
                session.openWatchdog = engineScope.launch {
                    delay(OPEN_TIMEOUT_MS)
                    if (sessions.isCurrent(session)) fail(request, CameraErrorCode.OPEN_FAILED, "Camera open timed out")
                }
            }
        } catch (error: RuntimeException) {
            fail(request, CameraErrorCode.OPEN_FAILED, error.localizedMessage)
        }
    }

    private fun listener(session: Session, request: Preview) = object : CameraSource.Listener {
        override fun onOpened(actualConfig: CameraStreamConfig) {
            onSession(session) {
                if (!request.surface.isValid) {
                    stopPreview()
                    return@onSession
                }
                session.openWatchdog?.cancel()
                if (request.source.backend == CameraBackend.USB_UVC) {
                    logUsbCamera("session.opened", request.source.usbDeviceId, request.source.usbDeviceName)
                }
                request.texture.setDefaultBufferSize(actualConfig.resolution.width, actualConfig.resolution.height)
                _state.update { it.copy(status = CameraStreamStatus.STREAMING, activeResolution = actualConfig.resolution,
                    activeFormat = actualConfig.format, activeFps = actualConfig.fpsRange) }
                if (request.source.kind == CameraSourceKind.HDMI_CAPTURE &&
                    request.source.backend == CameraBackend.CAMERA2_EXTERNAL) {
                    session.lastFrame = SystemClock.elapsedRealtime()
                    session.signalWatchdog = engineScope.launch {
                        while (sessions.isCurrent(session)) {
                            delay(1_000)
                            val lost = SystemClock.elapsedRealtime() - session.lastFrame >= 3_500
                            _state.update { it.copy(signalLost = lost) }
                        }
                    }
                }
            }
        }

        override fun onCapabilitiesUpdated(updatedDescriptor: CameraSourceDescriptor) {
            onSession(session) {
                providers.filterIsInstance<CompositeCameraSourceProvider>()
                    .forEach { it.cacheUsbProfiles(updatedDescriptor) }
                _state.update { state ->
                    state.copy(activeSource = updatedDescriptor, sources = state.sources.map {
                        if (it.sourceId == updatedDescriptor.sourceId && it.usbDeviceId == updatedDescriptor.usbDeviceId) {
                            updatedDescriptor
                        } else it
                    })
                }
            }
        }

        override fun onSignalStateChanged(hasSignal: Boolean) {
            onSession(session) { _state.update { it.copy(signalLost = !hasSignal) } }
        }

        override fun onDisconnected() = onError(CameraErrorCode.DISCONNECTED, null)

        override fun onError(code: CameraErrorCode, detail: String?) {
            onSession(session) {
                if (code == CameraErrorCode.DISCONNECTED && request.source.usbModelKey != null) {
                    waitForUsb(request, _state.value.sources)
                    refreshAndReconnect()
                } else if (code == CameraErrorCode.USB_PERMISSION_DENIED && request.source.backend == CameraBackend.USB_UVC) {
                    retireSession()?.let { handover = it }
                    show(request, CameraStreamStatus.ERROR, CameraErrorInfo(code, detail))
                } else if (code == CameraErrorCode.USB_PROCESS_LOST && request.source.backend == CameraBackend.USB_UVC) {
                    recoverUvc(request, detail)
                } else {
                    fail(request, code, detail)
                }
            }
        }
    }

    private fun onSession(session: Session, action: () -> Unit) {
        engineScope.launch { if (sessions.isCurrent(session)) action() }
    }

    private fun recoverUvc(request: Preview, detail: String?) {
        val source = request.source
        logUsbCamera("process.lost", source.usbDeviceId, source.usbDeviceName)
        if (usbMonitor.findDevice(source) == null && source.usbModelKey != null) {
            waitForUsb(request, _state.value.sources)
            refreshAndReconnect()
            return
        }
        retireSession()?.let { handover = it }
        val backoff = UVC_RESTART_BACKOFF_MS.getOrNull(request.restartCount)
        if (backoff == null) {
            show(request, CameraStreamStatus.ERROR, CameraErrorInfo(CameraErrorCode.USB_PROCESS_LOST, detail))
            return
        }
        val retry = request.copy(restartCount = request.restartCount + 1)
        wanted = retry
        show(retry, CameraStreamStatus.RECONNECTING)
        recoveryDelay = engineScope.launch {
            delay(backoff)
            recoveryDelay = null
            if (wanted === retry) advance()
        }
    }

    private fun fail(request: Preview, code: CameraErrorCode, detail: String? = null) {
        DiagnosticLog.event(MODULE_ID, "camera.error:${code.name}:${detail.orEmpty()}")
        cancelRecovery()
        retireSession()?.let { handover = it }
        wanted = null
        show(null, CameraStreamStatus.ERROR, CameraErrorInfo(code, detail), request.owner)
        unregisterIfUnused()
    }

    private fun retireSession(): Session? {
        val session = sessions.retire() ?: return null
        val source = session.backend.descriptor
        session.openWatchdog?.cancel()
        session.signalWatchdog?.cancel()
        session.backend.close {
            session.thread.quitSafely()
            engineScope.launch {
                sessions.finish(session.lane, session)
                if (sessions.current == null && sessions.retiring().isEmpty()) {
                    CoreServices.resources().releaseSpecific(MODULE_ID, resources)
                }
                session.closed.complete(Unit)
                if (source.backend == CameraBackend.USB_UVC) {
                    logUsbCamera("session.closed", source.usbDeviceId, source.usbDeviceName)
                }
                if (handover === session) handover = null
                advance()
            }
        }
        engineScope.launch {
            if (withTimeoutOrNull(CLOSE_TIMEOUT_MS) { session.closed.await() } == null) {
                DiagnosticLog.event(MODULE_ID, "camera.close.timeout:${session.lane}")
                session.closeTimedOut = true
                val wasHandover = handover === session
                if (wasHandover) handover = null
                if (source.backend == CameraBackend.USB_UVC) {
                    logUsbCamera("teardown.timeout", source.usbDeviceId, source.usbDeviceName)
                }
                if (wasHandover || source.backend == CameraBackend.USB_UVC) advance()
            }
        }
        return session
    }

    private fun show(
        preview: Preview?,
        status: CameraStreamStatus,
        error: CameraErrorInfo? = null,
        errorOwner: CameraOwnerMode = CameraOwnerMode.NONE,
    ) {
        _state.update { it.copy(owner = preview?.owner ?: errorOwner, status = status,
            activeSource = preview?.source, activeResolution = preview?.config?.resolution,
            activeFormat = preview?.config?.format, activeFps = preview?.config?.fpsRange,
            error = error, signalLost = false) }
    }

    private val CameraSourceDescriptor.lane: String
        get() = when (backend) {
            CameraBackend.CAMERA2 -> "builtin"
            CameraBackend.CAMERA2_EXTERNAL -> "external"
            CameraBackend.USB_UVC -> "usb" // HDMI shares libuvc; only one worker may be stuck in it.
        }

    companion object {
        const val MODULE_ID = "camera"
        private const val OPEN_TIMEOUT_MS = 8_000L
        private const val CLOSE_TIMEOUT_MS = 1_500L
        private const val PACKAGE_CHANGE_TIMEOUT_MS = 6_000L
        private const val USB_PERMISSION_TIMEOUT_MS = 60_000L
        private val UVC_RESTART_BACKOFF_MS = listOf(350L, 1_100L)

        @Volatile private var instance: CameraEngine? = null

        fun shared(context: Context): CameraEngine = instance ?: synchronized(this) {
            instance ?: CameraEngine(context.applicationContext).also { instance = it }
        }
    }
}
