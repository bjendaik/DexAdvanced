package com.dexadvanced.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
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
    val error: CameraErrorInfo? = null,
)

/**
 * Shared single-session Camera2 coordinator.
 * Serializes open/close/switch operations so Panel and Floating Overlay never contend for the same camera
 * and Core's `camera.preview` resource lease is always honored.
 */
class CameraEngine private constructor(
    private val appContext: Context,
    private val providers: List<CameraSourceProvider> = listOf(BuiltInCamera2SourceProvider()),
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessionMutex = Mutex()
    private val prefs = CameraPreferences(appContext)
    private val cameraManager = appContext.getSystemService(CameraManager::class.java)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var activeCameraSource: CameraSource? = null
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
        refreshSources()
    }

    @Synchronized
    fun releaseRef() {
        if (refCount > 0) refCount--
        if (refCount == 0 && _state.value.owner == CameraOwnerMode.NONE) {
            unregisterAvailability()
            quitThreadLocked()
        }
    }

    fun refreshSources(): List<CameraSourceDescriptor> {
        val discovered = providers.flatMap { it.discoverSources(appContext) }
        val current = _state.value
        val activeUpdated = current.activeSource?.let { cur ->
            discovered.firstOrNull { it.sourceId == cur.sourceId }
        }
        _state.value = current.copy(
            sources = discovered,
            activeSource = activeUpdated ?: current.activeSource,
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

    fun resolvePreferredResolution(source: CameraSourceDescriptor): CameraResolution? {
        val saved = prefs.savedResolution(source.sourceId)
        if (saved != null && saved in source.supportedResolutions) return saved
        return CameraGeometry.selectDefaultResolution(source.supportedResolutions)
    }

    fun nextSwitchableSource(currentId: String?, sources: List<CameraSourceDescriptor>): CameraSourceDescriptor? {
        if (sources.isEmpty()) return null
        if (sources.size == 1) return sources.first()
        val idx = sources.indexOfFirst { it.sourceId == currentId }
        return if (idx < 0) sources.first() else sources[(idx + 1) % sources.size]
    }

    suspend fun startPreview(
        owner: CameraOwnerMode,
        source: CameraSourceDescriptor,
        resolution: CameraResolution,
        surfaceTexture: SurfaceTexture,
        surface: Surface,
    ) {
        require(owner != CameraOwnerMode.NONE)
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
                    error = CameraErrorInfo(CameraErrorCode.PERMISSION_DENIED),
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
                    error = CameraErrorInfo(CameraErrorCode.OPEN_FAILED, "Surface is invalid"),
                )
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
                    error = CameraErrorInfo(CameraErrorCode.RESOURCE_CONFLICT, leaseConflict),
                )
                return
            }

            prefs.setSelectedSourceId(source.sourceId)
            prefs.saveResolution(source.sourceId, resolution)
            surfaceTexture.setDefaultBufferSize(resolution.width, resolution.height)

            _state.value = _state.value.copy(
                owner = owner,
                status = CameraStreamStatus.STARTING,
                activeSource = source,
                activeResolution = resolution,
                error = null,
            )

            val handler = ensureHandler()
            val provider = providers.first()
            val camSource = provider.createSource(appContext, source, handler)
            activeCameraSource = camSource

            camSource.open(
                surface = surface,
                resolution = resolution,
                listener = object : CameraSource.Listener {
                    override fun onOpened(actualResolution: CameraResolution) {
                        engineScope.launch {
                            if (requestedToken != synchronized(this@CameraEngine) { sessionToken }) return@launch
                            _state.value = _state.value.copy(
                                owner = owner,
                                status = CameraStreamStatus.STREAMING,
                                activeSource = source,
                                activeResolution = actualResolution,
                                error = null,
                            )
                        }
                    }

                    override fun onDisconnected() {
                        handleTerminalSourceEvent(
                            token = requestedToken,
                            source = source,
                            resolution = resolution,
                            code = CameraErrorCode.DISCONNECTED,
                            detail = null,
                        )
                    }

                    override fun onError(code: CameraErrorCode, detail: String?) {
                        if (code != CameraErrorCode.PERMISSION_DENIED) {
                            DiagnosticLog.event(MODULE_ID, "camera.error:${code.name}:${detail.orEmpty()}")
                        }
                        handleTerminalSourceEvent(
                            token = requestedToken,
                            source = source,
                            resolution = resolution,
                            code = code,
                            detail = detail,
                        )
                    }
                },
            )
        }
    }

    fun updateSurface(surface: Surface, resolution: CameraResolution) {
        val cam = activeCameraSource ?: return
        if (!surface.isValid) return
        cam.updateSurface(surface, resolution)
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
                error = null,
            )
        }
    }

    suspend fun prepareForPackageChange() {
        synchronized(this) { sessionToken++ }
        sessionMutex.withLock {
            closeLocked()
            unregisterAvailability()
            quitThreadLocked()
            _state.value = _state.value.copy(
                owner = CameraOwnerMode.NONE,
                status = CameraStreamStatus.IDLE,
                error = null,
            )
        }
    }

    private fun handleTerminalSourceEvent(
        token: Long,
        source: CameraSourceDescriptor,
        resolution: CameraResolution,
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
                    activeResolution = resolution,
                    error = CameraErrorInfo(code, detail),
                )
            }
        }
    }

    private suspend fun closeLocked() {
        val source = activeCameraSource
        activeCameraSource = null
        if (source != null) {
            val closed = CompletableDeferred<Unit>()
            source.close { closed.complete(Unit) }
            withTimeoutOrNull(1_500L) { closed.await() }
        }
        CoreServices.resources().releaseSpecific(MODULE_ID, setOf(ResourceCatalog.CAMERA_PREVIEW))
        if (refCount == 0) {
            unregisterAvailability()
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
    private fun unregisterAvailability() {
        if (!availabilityRegistered) return
        availabilityRegistered = false
        runCatching { cameraManager?.unregisterAvailabilityCallback(availabilityCallback) }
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
