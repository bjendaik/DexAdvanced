package com.dexadvanced.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.core.content.ContextCompat
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import com.dexadvanced.shizuku.DiagnosticLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

enum class CameraOwnerMode {
    NONE,
    PANEL,
    OVERLAY,
}

enum class CameraStreamStatus {
    IDLE,
    STARTING,
    STREAMING,
    ERROR,
}

data class CameraErrorInfo(
    val code: CameraErrorCode,
    val detail: String? = null,
)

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

/**
 * Shared single-session camera coordinator across built-in Camera2, Camera2 External, and USB Host UVC.
 * Serializes open/close/switch operations so Panel and Floating Overlay never contend for the same device
 * and Core's `camera.preview` resource lease is always honored.
 */
class CameraEngine private constructor(
    private val appContext: Context,
    private val providers: List<CameraSourceProvider> = listOf(CompositeCameraSourceProvider()),
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessionMutex = Mutex()
    private val prefs = CameraPreferences(appContext)
    private val cameraManager = appContext.getSystemService(CameraManager::class.java)
    private val pendingUsbPermissionCallbacks = ConcurrentHashMap<Int, MutableList<(Boolean) -> Unit>>()

    private val usbMonitor = UsbDeviceMonitor(
        context = appContext,
        onDevicesChanged = { refreshSourcesAsync() },
        onDeviceDetached = { device -> handleUsbDetached(device) },
        onPermissionResult = { device, granted -> handleUsbPermissionResult(device, granted) },
    )

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var activeCameraSource: CameraSource? = null
    private var activeSurfaceRef: Surface? = null
    private var refCount = 0
    private var sessionToken = 0L
    private var availabilityRegistered = false

    private val _state = MutableStateFlow(CameraEngineState())
    val state: StateFlow<CameraEngineState> = _state.asStateFlow()

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            refreshSourcesAsync()
        }

        override fun onCameraUnavailable(cameraId: String) {
            // Do not force-close here because our own open triggers onCameraUnavailable;
            // CameraDevice.StateCallback handles real disconnects/preemptions cleanly.
        }
    }

    @Synchronized
    fun acquire() {
        refCount++
        if (!availabilityRegistered) {
            runCatching {
                cameraManager?.registerAvailabilityCallback(availabilityCallback, ensureHandler())
                availabilityRegistered = true
            }
        }
        runCatching { usbMonitor.register() }
        refreshSources()
    }

    @Synchronized
    fun releaseRef() {
        if (refCount > 0) refCount--
        if (refCount == 0 && _state.value.owner == CameraOwnerMode.NONE) {
            unregisterMonitors()
            quitThreadLocked()
        }
    }

    fun refreshSources(): List<CameraSourceDescriptor> {
        val discovered = providers.flatMap { it.discoverSources(appContext) }
        val current = _state.value
        val activeUpdated = current.activeSource?.let { cur ->
            discovered.firstOrNull { it.sourceId == cur.sourceId }
        }
        val clearDisconnectedError = current.status == CameraStreamStatus.ERROR &&
            current.error?.code == CameraErrorCode.DISCONNECTED &&
            current.activeSource != null &&
            activeUpdated != null
        _state.value = current.copy(
            sources = discovered,
            activeSource = activeUpdated ?: current.activeSource,
            status = if (clearDisconnectedError) CameraStreamStatus.IDLE else current.status,
            error = if (clearDisconnectedError) null else current.error,
        )
        return discovered
    }

    private fun refreshSourcesAsync() {
        engineScope.launch { refreshSources() }
    }

    fun resolvePreferredSource(sources: List<CameraSourceDescriptor> = refreshSources()): CameraSourceDescriptor? {
        if (sources.isEmpty()) return null
        val savedId = prefs.selectedSourceId()
        return sources.firstOrNull { it.sourceId == savedId } ?: sources.first()
    }

    fun resolvePreferredFormat(source: CameraSourceDescriptor): CameraStreamFormat {
        val available = source.availableFormats()
        val saved = prefs.savedFormat(source.preferenceKey)
        if (saved != null && saved in available) return saved
        return source.selectDefaultFormat()
    }

    fun resolvePreferredResolution(
        source: CameraSourceDescriptor,
        format: CameraStreamFormat = resolvePreferredFormat(source),
    ): CameraResolution? {
        val supported = source.resolutionsForFormat(format)
        val saved = prefs.savedResolution(source.preferenceKey) ?: prefs.savedResolution(source.sourceId)
        if (saved != null && saved in supported) return saved
        return source.selectDefaultResolution(format)
    }

    fun resolvePreferredFps(
        source: CameraSourceDescriptor,
        format: CameraStreamFormat,
        resolution: CameraResolution,
    ): CameraFpsRange? {
        val supported = source.fpsFor(format, resolution)
        if (supported.isEmpty()) return null
        val saved = prefs.savedFps(source.preferenceKey)
        if (saved != null) {
            supported.firstOrNull { it == saved }?.let { return it }
            supported.firstOrNull { it.maxFps == saved.maxFps }?.let { return it }
        }
        return source.selectDefaultFps(format, resolution)
    }

    fun nextSwitchableSource(currentId: String?, sources: List<CameraSourceDescriptor>): CameraSourceDescriptor? {
        if (sources.isEmpty()) return null
        if (sources.size == 1) return sources.first()
        val idx = sources.indexOfFirst { it.sourceId == currentId }
        return if (idx < 0) sources.first() else sources[(idx + 1) % sources.size]
    }

    fun hasUsbPermission(source: CameraSourceDescriptor): Boolean {
        if (source.backend != CameraBackend.USB_UVC) return true
        val deviceId = source.usbDeviceId ?: return false
        val device = usbMonitor.findDeviceById(deviceId) ?: return false
        return usbMonitor.hasPermission(device)
    }

    fun requestUsbPermission(source: CameraSourceDescriptor, onResult: (Boolean) -> Unit) {
        if (source.backend != CameraBackend.USB_UVC) {
            onResult(true)
            return
        }
        val deviceId = source.usbDeviceId
        val device = if (deviceId != null) usbMonitor.findDeviceById(deviceId) else null
        if (device == null) {
            onResult(false)
            return
        }
        if (usbMonitor.hasPermission(device)) {
            refreshSources()
            onResult(true)
            return
        }
        usbMonitor.register()
        pendingUsbPermissionCallbacks.getOrPut(device.deviceId) { mutableListOf() }.add(onResult)
        usbMonitor.requestPermission(device)
    }

    fun notifyFrameRendered() {
        activeCameraSource?.notifyFrameRendered()
    }

    suspend fun startPreview(
        owner: CameraOwnerMode,
        source: CameraSourceDescriptor,
        resolution: CameraResolution,
        surfaceTexture: SurfaceTexture,
        surface: Surface,
        format: CameraStreamFormat = resolvePreferredFormat(source),
        fpsRange: CameraFpsRange? = resolvePreferredFps(source, format, resolution),
    ) {
        require(owner != CameraOwnerMode.NONE)
        val config = CameraStreamConfig(resolution = resolution, format = format, fpsRange = fpsRange)
        val requestedToken = synchronized(this) { ++sessionToken }
        sessionMutex.withLock {
            if (requestedToken != synchronized(this) { sessionToken }) return

            if (CoreServices.packageChange().isPreparingFor(MODULE_ID)) {
                closeLocked()
                _state.value = _state.value.copy(
                    owner = CameraOwnerMode.NONE,
                    status = CameraStreamStatus.ERROR,
                    activeSource = source,
                    activeResolution = resolution,
                    activeFormat = format,
                    activeFps = fpsRange,
                    signalLost = false,
                    error = CameraErrorInfo(CameraErrorCode.RESOURCE_CONFLICT),
                )
                return
            }

            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                closeLocked()
                _state.value = _state.value.copy(
                    owner = CameraOwnerMode.NONE,
                    status = CameraStreamStatus.ERROR,
                    activeSource = source,
                    activeResolution = resolution,
                    activeFormat = format,
                    activeFps = fpsRange,
                    signalLost = false,
                    error = CameraErrorInfo(CameraErrorCode.PERMISSION_DENIED),
                )
                return
            }

            if (source.backend == CameraBackend.USB_UVC && !hasUsbPermission(source)) {
                closeLocked()
                _state.value = _state.value.copy(
                    owner = CameraOwnerMode.NONE,
                    status = CameraStreamStatus.ERROR,
                    activeSource = source,
                    activeResolution = resolution,
                    activeFormat = format,
                    activeFps = fpsRange,
                    signalLost = false,
                    error = CameraErrorInfo(CameraErrorCode.USB_PERMISSION_DENIED, source.displayName),
                )
                return
            }

            if (!surface.isValid) {
                closeLocked()
                _state.value = _state.value.copy(
                    owner = CameraOwnerMode.NONE,
                    status = CameraStreamStatus.ERROR,
                    activeSource = source,
                    activeResolution = resolution,
                    activeFormat = format,
                    activeFps = fpsRange,
                    signalLost = false,
                    error = CameraErrorInfo(CameraErrorCode.OPEN_FAILED, "Surface is invalid"),
                )
                return
            }

            // Skip redundant reopen if the exact same session configuration is already starting or streaming on this surface.
            val cur = _state.value
            if (activeCameraSource != null &&
                activeSurfaceRef === surface &&
                cur.owner == owner &&
                (cur.status == CameraStreamStatus.STREAMING || cur.status == CameraStreamStatus.STARTING) &&
                cur.activeSource?.sourceId == source.sourceId &&
                cur.activeResolution == resolution &&
                cur.activeFormat == format &&
                cur.activeFps == fpsRange
            ) {
                return
            }

            // Close any previous camera session (including PANEL -> OVERLAY handover) before opening the next.
            closeLocked()
            if (requestedToken != synchronized(this) { sessionToken }) return

            val leaseConflict = CoreServices.resources().acquire(
                MODULE_ID,
                setOf(ResourceCatalog.CAMERA_PREVIEW),
            )
            if (leaseConflict != null) {
                _state.value = _state.value.copy(
                    owner = CameraOwnerMode.NONE,
                    status = CameraStreamStatus.ERROR,
                    activeSource = source,
                    activeResolution = resolution,
                    activeFormat = format,
                    activeFps = fpsRange,
                    signalLost = false,
                    error = CameraErrorInfo(CameraErrorCode.RESOURCE_CONFLICT, leaseConflict),
                )
                return
            }

            prefs.setSelectedSourceId(source.sourceId)
            prefs.saveFormat(source.preferenceKey, format)
            prefs.saveResolution(source.preferenceKey, resolution)
            if (fpsRange != null) {
                prefs.saveFps(source.preferenceKey, fpsRange)
            }
            surfaceTexture.setDefaultBufferSize(resolution.width, resolution.height)

            _state.value = _state.value.copy(
                owner = owner,
                status = CameraStreamStatus.STARTING,
                activeSource = source,
                activeResolution = resolution,
                activeFormat = format,
                activeFps = fpsRange,
                signalLost = false,
                error = null,
            )

            val handler = ensureHandler()
            val provider = providers.firstOrNull { it.supports(source) } ?: providers.first()
            val camSource = provider.createSource(appContext, source, handler)
            activeCameraSource = camSource
            activeSurfaceRef = surface

            camSource.open(
                surface = surface,
                config = config,
                listener = object : CameraSource.Listener {
                    override fun onOpened(actualConfig: CameraStreamConfig) {
                        engineScope.launch {
                            if (requestedToken != synchronized(this@CameraEngine) { sessionToken }) return@launch
                            surfaceTexture.setDefaultBufferSize(
                                actualConfig.resolution.width,
                                actualConfig.resolution.height,
                            )
                            _state.value = _state.value.copy(
                                owner = owner,
                                status = CameraStreamStatus.STREAMING,
                                activeResolution = actualConfig.resolution,
                                activeFormat = actualConfig.format,
                                activeFps = actualConfig.fpsRange,
                                signalLost = false,
                                error = null,
                            )
                        }
                    }

                    override fun onCapabilitiesUpdated(updatedDescriptor: CameraSourceDescriptor) {
                        engineScope.launch {
                            if (requestedToken != synchronized(this@CameraEngine) { sessionToken }) return@launch
                            val cur = _state.value
                            val updatedSources = cur.sources.map {
                                if (it.sourceId == updatedDescriptor.sourceId) updatedDescriptor else it
                            }
                            _state.value = cur.copy(
                                sources = updatedSources,
                                activeSource = updatedDescriptor,
                            )
                        }
                    }

                    override fun onSignalStateChanged(hasSignal: Boolean) {
                        engineScope.launch {
                            if (requestedToken != synchronized(this@CameraEngine) { sessionToken }) return@launch
                            _state.value = _state.value.copy(signalLost = !hasSignal)
                        }
                    }

                    override fun onDisconnected() {
                        handleTerminalSourceEvent(
                            token = requestedToken,
                            source = source,
                            config = config,
                            code = CameraErrorCode.DISCONNECTED,
                            detail = null,
                        )
                    }

                    override fun onError(code: CameraErrorCode, detail: String?) {
                        if (code != CameraErrorCode.PERMISSION_DENIED &&
                            code != CameraErrorCode.USB_PERMISSION_DENIED
                        ) {
                            DiagnosticLog.event(MODULE_ID, "camera.error:${code.name}:${detail.orEmpty()}")
                        }
                        handleTerminalSourceEvent(
                            token = requestedToken,
                            source = source,
                            config = config,
                            code = code,
                            detail = detail,
                        )
                    }
                },
            )
        }
    }

    fun updateSurface(surface: Surface, config: CameraStreamConfig) {
        val cam = activeCameraSource ?: return
        if (!surface.isValid) return
        cam.updateSurface(surface, config)
    }

    suspend fun stopIfOwner(owner: CameraOwnerMode) {
        val matches = _state.value.owner == owner || _state.value.status == CameraStreamStatus.STARTING
        if (!matches && activeCameraSource == null) return
        if (_state.value.owner != owner && _state.value.owner != CameraOwnerMode.NONE) return
        stop()
    }

    suspend fun stop() {
        synchronized(this) { sessionToken++ }
        sessionMutex.withLock {
            closeLocked()
            _state.value = _state.value.copy(
                owner = CameraOwnerMode.NONE,
                status = CameraStreamStatus.IDLE,
                signalLost = false,
                error = null,
            )
        }
    }

    suspend fun prepareForPackageChange() {
        synchronized(this) { sessionToken++ }
        pendingUsbPermissionCallbacks.clear()
        providers.filterIsInstance<CompositeCameraSourceProvider>().forEach { it.invalidateUsbCache() }
        sessionMutex.withLock {
            closeLocked()
            unregisterMonitors()
            quitThreadLocked()
            _state.value = _state.value.copy(
                owner = CameraOwnerMode.NONE,
                status = CameraStreamStatus.IDLE,
                signalLost = false,
                error = null,
            )
        }
    }

    private fun handleUsbDetached(device: UsbDevice) {
        providers.filterIsInstance<CompositeCameraSourceProvider>().forEach {
            it.invalidateUsbCache(device.deviceId)
        }
        pendingUsbPermissionCallbacks.remove(device.deviceId)?.forEach { cb ->
            engineScope.launch { cb(false) }
        }
        val active = activeCameraSource?.descriptor ?: _state.value.activeSource
        if (active?.usbDeviceId == device.deviceId && _state.value.owner != CameraOwnerMode.NONE) {
            val token = synchronized(this) { sessionToken }
            val cfg = CameraStreamConfig(
                resolution = _state.value.activeResolution ?: CameraResolution(1280, 720),
                format = _state.value.activeFormat ?: active.selectDefaultFormat(),
                fpsRange = _state.value.activeFps,
            )
            handleTerminalSourceEvent(
                token = token,
                source = active,
                config = cfg,
                code = CameraErrorCode.DISCONNECTED,
                detail = active.displayName,
            )
        }
    }

    private fun handleUsbPermissionResult(device: UsbDevice, granted: Boolean) {
        val callbacks = pendingUsbPermissionCallbacks.remove(device.deviceId).orEmpty()
        engineScope.launch {
            if (granted) {
                refreshSources()
            }
            callbacks.forEach { it(granted) }
        }
    }

    private fun handleTerminalSourceEvent(
        token: Long,
        source: CameraSourceDescriptor,
        config: CameraStreamConfig,
        code: CameraErrorCode,
        detail: String?,
    ) {
        engineScope.launch {
            sessionMutex.withLock {
                if (token != synchronized(this@CameraEngine) { sessionToken }) return@withLock
                closeLocked()
                _state.value = _state.value.copy(
                    owner = CameraOwnerMode.NONE,
                    status = CameraStreamStatus.ERROR,
                    activeSource = source,
                    activeResolution = config.resolution,
                    activeFormat = config.format,
                    activeFps = config.fpsRange,
                    signalLost = false,
                    error = CameraErrorInfo(code, detail),
                )
            }
        }
    }

    private suspend fun closeLocked() {
        val source = activeCameraSource
        activeCameraSource = null
        activeSurfaceRef = null
        if (source != null) {
            val closed = CompletableDeferred<Unit>()
            source.close { closed.complete(Unit) }
            withTimeoutOrNull(1_500L) { closed.await() }
        }
        CoreServices.resources().releaseSpecific(MODULE_ID, setOf(ResourceCatalog.CAMERA_PREVIEW))
        if (refCount == 0) {
            unregisterMonitors()
            quitThreadLocked()
        }
    }

    @Synchronized
    private fun ensureHandler(): Handler {
        val existing = cameraHandler
        val thread = cameraThread
        if (existing != null && thread != null && thread.isAlive) {
            return existing
        }
        val newThread = HandlerThread("DexCamera2").apply { start() }
        val newHandler = Handler(newThread.looper)
        cameraThread = newThread
        cameraHandler = newHandler
        return newHandler
    }

    @Synchronized
    private fun unregisterMonitors() {
        if (availabilityRegistered) {
            availabilityRegistered = false
            runCatching { cameraManager?.unregisterAvailabilityCallback(availabilityCallback) }
        }
        usbMonitor.unregister()
    }

    @Synchronized
    private fun quitThreadLocked() {
        val thread = cameraThread
        cameraThread = null
        cameraHandler = null
        thread?.quitSafely()
    }

    companion object {
        const val MODULE_ID = "camera"

        @Volatile
        private var instance: CameraEngine? = null

        fun shared(context: Context): CameraEngine =
            instance ?: synchronized(this) {
                instance ?: CameraEngine(context.applicationContext).also { instance = it }
            }
    }
}
