package com.dexadvanced.camera

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.dexadvanced.shizuku.DiagnosticLog
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import java.util.concurrent.ConcurrentHashMap

/**
 * Monitors USB Host attach/detach events and handles Android 14+ compliant USB permission requests.
 */
internal class UsbDeviceMonitor(
    private val context: Context,
    private val onDevicesChanged: () -> Unit,
    private val onDeviceDetached: (UsbDevice) -> Unit,
    private val onPermissionResult: (UsbDevice, Boolean) -> Unit,
) {
    private val usbManager = context.getSystemService(UsbManager::class.java)
    private var registered = false

    private val systemUsbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> onDevicesChanged()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null) onDeviceDetached(device)
                    onDevicesChanged()
                }
            }
        }
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERMISSION) return
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (device != null) {
                onPermissionResult(device, granted && hasPermission(device))
            }
        }
    }

    @Synchronized
    fun register() {
        if (registered) return
        val systemFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            context,
            systemUsbReceiver,
            systemFilter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        ContextCompat.registerReceiver(
            context,
            permissionReceiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
    }

    @Synchronized
    fun unregister() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(systemUsbReceiver) }
        runCatching { context.unregisterReceiver(permissionReceiver) }
    }

    fun hasPermission(device: UsbDevice): Boolean =
        usbManager?.hasPermission(device) == true

    fun findDeviceById(deviceId: Int): UsbDevice? =
        usbManager?.deviceList?.values?.firstOrNull { it.deviceId == deviceId }

    fun requestPermission(device: UsbDevice) {
        val manager = usbManager ?: run {
            onPermissionResult(device, false)
            return
        }
        if (manager.hasPermission(device)) {
            onPermissionResult(device, true)
            return
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(
            context,
            device.deviceId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        runCatching {
            manager.requestPermission(device, pending)
        }.onFailure { error ->
            DiagnosticLog.report(context, CameraEngine.MODULE_ID, "usb.permission", error)
            onPermissionResult(device, false)
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.dexadvanced.camera.USB_PERMISSION"
    }
}

/**
 * Discovers USB UVC Webcams and HDMI Capture Cards over Android USB Host API.
 * Used as the active backend on Samsung devices that do not expose Camera2 External.
 */
class UsbUvcSourceProvider : CameraSourceProvider {
    private val profileCache = ConcurrentHashMap<Int, List<CameraStreamProfile>>()

    fun invalidateCache(deviceId: Int? = null) {
        if (deviceId == null) {
            profileCache.clear()
        } else {
            profileCache.remove(deviceId)
        }
    }

    internal fun cacheProfiles(deviceId: Int, profiles: List<CameraStreamProfile>) {
        if (profiles.isNotEmpty()) {
            profileCache[deviceId] = profiles
        }
    }

    override fun discoverSources(context: Context): List<CameraSourceDescriptor> {
        val usbManager = context.getSystemService(UsbManager::class.java) ?: return emptyList()
        val devices = runCatching { usbManager.deviceList.values.sortedBy { it.deviceId } }.getOrDefault(emptyList())
        if (devices.isEmpty()) return emptyList()

        val countsByKind = HashMap<CameraSourceKind, Int>()
        val countsByKey = HashMap<String, Int>()
        val result = mutableListOf<CameraSourceDescriptor>()

        for (device in devices) {
            val sig = UsbUvcClassifier.fromUsbDevice(device)
            if (!UsbUvcClassifier.isUvcVideoDevice(sig)) continue

            val kind = UsbUvcClassifier.classifyKind(sig)
            val kindIndex = (countsByKind[kind] ?: 0) + 1
            countsByKind[kind] = kindIndex

            val baseKey = UsbUvcClassifier.stableKey(sig)
            val keyCount = (countsByKey[baseKey] ?: 0) + 1
            countsByKey[baseKey] = keyCount
            val uniqueKey = if (keyCount == 1) baseKey else "$baseKey#${device.deviceId}"

            var cached = profileCache[device.deviceId]
            if (cached == null && runCatching { usbManager.hasPermission(device) }.getOrDefault(false)) {
                cached = probeRawDescriptors(usbManager, device)
                if (cached.isNotEmpty()) {
                    profileCache[device.deviceId] = cached
                }
            }

            val probed = !cached.isNullOrEmpty()
            val profiles = if (probed) cached!! else DEFAULT_FALLBACK_PROFILES
            val formats = profiles.map { it.format }.distinct()
            val resolutions = CameraGeometry.sortResolutionsDescending(profiles.map { it.resolution })
            val allFps = profiles.flatMap { it.fpsOptions }.distinct().sortedByDescending { it.maxFps }

            result.add(
                CameraSourceDescriptor(
                    sourceId = "uvc:$uniqueKey",
                    camera2Id = null,
                    kind = kind,
                    indexWithinKind = kindIndex,
                    sensorOrientation = 0,
                    isFrontFacing = false,
                    supportedResolutions = resolutions,
                    displayName = UsbUvcClassifier.resolveDisplayName(sig),
                    backend = CameraBackend.USB_UVC,
                    usbDeviceKey = uniqueKey,
                    usbDeviceId = device.deviceId,
                    supportedFormats = formats,
                    supportedFps = allFps,
                    streamProfiles = profiles,
                    capabilitiesProbed = probed,
                ),
            )
        }

        return result
    }

    override fun supports(descriptor: CameraSourceDescriptor): Boolean =
        descriptor.backend == CameraBackend.USB_UVC

    override fun createSource(
        context: Context,
        descriptor: CameraSourceDescriptor,
        handler: Handler,
    ): CameraSource = UvcCameraSource(
        context = context.applicationContext,
        descriptor = descriptor,
        handler = handler,
        provider = this,
    )

    private fun probeRawDescriptors(usbManager: UsbManager, device: UsbDevice): List<CameraStreamProfile> {
        val connection = runCatching { usbManager.openDevice(device) }.getOrNull() ?: return emptyList()
        return try {
            val raw = runCatching { connection.rawDescriptors }.getOrNull()
            UvcDescriptorParser.parseRawDescriptors(raw)
        } finally {
            runCatching { connection.close() }
        }
    }

    companion object {
        private val DEFAULT_FALLBACK_PROFILES = listOf(
            CameraStreamProfile(
                resolution = CameraResolution(1920, 1080),
                format = CameraStreamFormat.MJPEG,
                fpsOptions = listOf(CameraFpsRange(60, 60), CameraFpsRange(30, 30)),
            ),
            CameraStreamProfile(
                resolution = CameraResolution(1280, 720),
                format = CameraStreamFormat.MJPEG,
                fpsOptions = listOf(CameraFpsRange(60, 60), CameraFpsRange(30, 30)),
            ),
            CameraStreamProfile(
                resolution = CameraResolution(640, 480),
                format = CameraStreamFormat.YUYV,
                fpsOptions = listOf(CameraFpsRange(30, 30)),
            ),
        )
    }
}

/**
 * Combines Camera2 (Built-in + External when supported) with USB Host UVC,
 * prioritizing Camera2 External and preventing duplicate discovery or opening of the same physical device.
 */
class CompositeCameraSourceProvider(
    private val camera2Provider: BuiltInCamera2SourceProvider = BuiltInCamera2SourceProvider(),
    private val uvcProvider: UsbUvcSourceProvider = UsbUvcSourceProvider(),
) : CameraSourceProvider {

    override fun discoverSources(context: Context): List<CameraSourceDescriptor> {
        val cam2 = camera2Provider.discoverSources(context)
        val usb = uvcProvider.discoverSources(context)
        return mergeAndDeduplicate(cam2, usb)
    }

    override fun supports(descriptor: CameraSourceDescriptor): Boolean =
        camera2Provider.supports(descriptor) || uvcProvider.supports(descriptor)

    override fun createSource(
        context: Context,
        descriptor: CameraSourceDescriptor,
        handler: Handler,
    ): CameraSource = if (uvcProvider.supports(descriptor)) {
        uvcProvider.createSource(context, descriptor, handler)
    } else {
        camera2Provider.createSource(context, descriptor, handler)
    }

    fun invalidateUsbCache(deviceId: Int? = null) {
        uvcProvider.invalidateCache(deviceId)
    }

    companion object {
        /**
         * Prioritizes Camera2 External sources when the system exposes them and suppresses
         * duplicate USB Host entries corresponding to those external Camera2 devices.
         */
        internal fun mergeAndDeduplicate(
            camera2Sources: List<CameraSourceDescriptor>,
            usbSources: List<CameraSourceDescriptor>,
        ): List<CameraSourceDescriptor> {
            val builtIn = camera2Sources.filter { it.backend == CameraBackend.CAMERA2 }
            val externalCam2 = camera2Sources.filter { it.backend == CameraBackend.CAMERA2_EXTERNAL }
            if (externalCam2.isEmpty()) {
                return builtIn + usbSources
            }
            if (usbSources.isEmpty()) {
                return builtIn + externalCam2
            }

            val remainingUsb = usbSources.toMutableList()
            val enrichedExternal = externalCam2.mapIndexed { idx, cam2Ext ->
                val matched = if (externalCam2.size == 1 && remainingUsb.size == 1) {
                    remainingUsb.removeAt(0)
                } else if (remainingUsb.isNotEmpty()) {
                    remainingUsb.removeAt(0)
                } else {
                    null
                }
                if (matched != null) {
                    cam2Ext.copy(
                        kind = matched.kind,
                        displayName = matched.displayName,
                        usbDeviceKey = matched.usbDeviceKey,
                        usbDeviceId = matched.usbDeviceId,
                        indexWithinKind = idx + 1,
                    )
                } else {
                    cam2Ext
                }
            }

            return builtIn + enrichedExternal + remainingUsb
        }
    }
}

/**
 * Safely checks and loads native UVC shared libraries once without crashing
 * on unsupported ABIs (e.g., x86_64) or incompatible page-size environments.
 */
internal object UvcNativeBridge {
    const val FRAME_FORMAT_YUYV = 0
    const val FRAME_FORMAT_MJPEG = 1
    const val DEFAULT_BANDWIDTH = 1.0f

    @Volatile
    private var checked = false

    @Volatile
    private var available = false

    @Volatile
    var lastError: String? = null
        private set

    fun isAvailable(
        loader: (String) -> Unit = { lib -> System.loadLibrary(lib) },
    ): Boolean {
        if (checked) return available
        synchronized(this) {
            if (checked) return available
            val ok = try {
                loader("jpeg-turbo1500")
                loader("usb100")
                loader("uvc")
                loader("UVCCamera")
                lastError = null
                true
            } catch (error: Throwable) {
                lastError = error.message ?: error::class.java.simpleName
                false
            }
            available = ok
            checked = true
            return ok
        }
    }

    internal fun resetForTesting() {
        synchronized(this) {
            checked = false
            available = false
            lastError = null
        }
    }
}

private class UvcCameraSource(
    private val context: Context,
    override val descriptor: CameraSourceDescriptor,
    private val handler: Handler,
    private val provider: UsbUvcSourceProvider,
) : CameraSource {

    private val usbManager = context.getSystemService(UsbManager::class.java)

    @Volatile
    private var closed = false
    private var listener: CameraSource.Listener? = null
    private var activeSurface: Surface? = null
    private var usbMonitor: USBMonitor? = null
    private var ctrlBlock: USBMonitor.UsbControlBlock? = null
    private var uvcCamera: UVCCamera? = null
    private var openedAtMs = 0L

    @Volatile
    private var lastFrameAtMs = 0L

    @Volatile
    private var hasReceivedFrame = false

    @Volatile
    private var signalLostReported = false

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (closed || uvcCamera == null) return
            val now = SystemClock.elapsedRealtime()
            val reference = if (hasReceivedFrame) lastFrameAtMs else openedAtMs
            val elapsed = now - reference
            if (descriptor.kind == CameraSourceKind.HDMI_CAPTURE) {
                if (elapsed >= HDMI_NO_SIGNAL_TIMEOUT_MS && !signalLostReported) {
                    signalLostReported = true
                    listener?.onSignalStateChanged(false)
                }
            } else if (!hasReceivedFrame && elapsed >= USB_NO_FRAME_TIMEOUT_MS) {
                failAndClose(CameraErrorCode.NO_FRAMES, null)
                return
            }
            handler.postDelayed(this, WATCHDOG_POLL_MS)
        }
    }

    override fun open(
        surface: Surface,
        config: CameraStreamConfig,
        listener: CameraSource.Listener,
    ) {
        this.listener = listener
        this.activeSurface = surface

        handler.post {
            if (closed) return@post
            if (!surface.isValid) {
                failAndClose(CameraErrorCode.OPEN_FAILED, "Preview surface is invalid")
                return@post
            }
            val deviceId = descriptor.usbDeviceId
            val device = if (deviceId != null) {
                usbManager?.deviceList?.values?.firstOrNull { it.deviceId == deviceId }
            } else {
                null
            }
            if (device == null || usbManager == null) {
                failAndClose(CameraErrorCode.DISCONNECTED, null)
                return@post
            }
            if (!usbManager.hasPermission(device)) {
                failAndClose(CameraErrorCode.USB_PERMISSION_DENIED, descriptor.displayName)
                return@post
            }
            if (!UvcNativeBridge.isAvailable()) {
                failAndClose(
                    CameraErrorCode.INCOMPATIBLE_DEVICE,
                    UvcNativeBridge.lastError ?: "UVC native libraries are unsupported on this device",
                )
                return@post
            }

            try {
                val monitor = USBMonitor(
                    context,
                    object : USBMonitor.OnDeviceConnectListener {
                        override fun onAttach(dev: UsbDevice?) = Unit
                        override fun onDettach(dev: UsbDevice?) = Unit
                        override fun onConnect(dev: UsbDevice?, block: USBMonitor.UsbControlBlock?, createNew: Boolean) = Unit
                        override fun onDisconnect(dev: UsbDevice?, block: USBMonitor.UsbControlBlock?) = Unit
                        override fun onCancel(dev: UsbDevice?) = Unit
                    },
                )
                usbMonitor = monitor

                val block = try {
                    monitor.openDevice(device)
                } catch (sec: SecurityException) {
                    failAndClose(CameraErrorCode.USB_PERMISSION_DENIED, sec.localizedMessage)
                    return@post
                } catch (err: Throwable) {
                    failAndClose(CameraErrorCode.CAMERA_IN_USE, err.localizedMessage)
                    return@post
                }

                if (block == null) {
                    failAndClose(CameraErrorCode.CAMERA_IN_USE, "Failed to open USB device connection")
                    return@post
                }
                ctrlBlock = block

                val camera = UVCCamera()
                uvcCamera = camera
                camera.open(block)

                val rawProfiles = UvcDescriptorParser.parseRawDescriptors(
                    runCatching { block.rawDescriptors }.getOrNull(),
                )
                val jsonProfiles = UvcDescriptorParser.parseSupportedSizeJson(
                    runCatching { camera.supportedSize }.getOrNull(),
                )
                val mergedProfiles = UvcDescriptorParser.mergeProfiles(rawProfiles, jsonProfiles)
                if (mergedProfiles.isEmpty()) {
                    failAndClose(CameraErrorCode.INCOMPATIBLE_DEVICE, "No supported UVC formats or resolutions")
                    return@post
                }

                provider.cacheProfiles(device.deviceId, mergedProfiles)
                val updatedDescriptor = descriptor.copy(
                    supportedResolutions = CameraGeometry.sortResolutionsDescending(
                        mergedProfiles.map { it.resolution },
                    ),
                    supportedFormats = mergedProfiles.map { it.format }.distinct(),
                    supportedFps = mergedProfiles.flatMap { it.fpsOptions }.distinct().sortedByDescending { it.maxFps },
                    streamProfiles = mergedProfiles,
                    capabilitiesProbed = true,
                )
                listener.onCapabilitiesUpdated(updatedDescriptor)

                val negotiated = negotiatePreviewSize(camera, updatedDescriptor, config)
                if (negotiated == null) {
                    failAndClose(CameraErrorCode.INCOMPATIBLE_DEVICE, "Failed to negotiate UVC stream parameters")
                    return@post
                }

                if (closed || !surface.isValid) {
                    releaseNativeLocked()
                    return@post
                }

                camera.setPreviewDisplay(surface)
                camera.startPreview()

                openedAtMs = SystemClock.elapsedRealtime()
                lastFrameAtMs = openedAtMs
                hasReceivedFrame = false
                signalLostReported = false

                listener.onOpened(negotiated)
                handler.postDelayed(watchdogRunnable, WATCHDOG_POLL_MS)
            } catch (error: LinkageError) {
                DiagnosticLog.report(context, CameraEngine.MODULE_ID, "uvc.native", error)
                failAndClose(CameraErrorCode.INCOMPATIBLE_DEVICE, error.localizedMessage)
            } catch (error: Throwable) {
                DiagnosticLog.report(context, CameraEngine.MODULE_ID, "uvc.open", error)
                failAndClose(CameraErrorCode.OPEN_FAILED, error.localizedMessage)
            }
        }
    }

    override fun updateSurface(surface: Surface, config: CameraStreamConfig) {
        handler.post {
            if (closed) return@post
            activeSurface = surface
            val camera = uvcCamera ?: return@post
            if (!surface.isValid) return@post
            runCatching { camera.setPreviewDisplay(surface) }
        }
    }

    override fun notifyFrameRendered() {
        if (closed) return
        lastFrameAtMs = SystemClock.elapsedRealtime()
        hasReceivedFrame = true
        if (signalLostReported) {
            signalLostReported = false
            handler.post {
                if (!closed) {
                    listener?.onSignalStateChanged(true)
                }
            }
        }
    }

    override fun close(onClosed: () -> Unit) {
        handler.post {
            closed = true
            listener = null
            handler.removeCallbacks(watchdogRunnable)
            releaseNativeLocked()
            onClosed()
        }
    }

    private fun negotiatePreviewSize(
        camera: UVCCamera,
        updatedDescriptor: CameraSourceDescriptor,
        requested: CameraStreamConfig,
    ): CameraStreamConfig? {
        val candidates = buildNegotiationCandidates(updatedDescriptor, requested)
        for (candidate in candidates) {
            val uvcFormat = when (candidate.format) {
                CameraStreamFormat.MJPEG -> UvcNativeBridge.FRAME_FORMAT_MJPEG
                CameraStreamFormat.YUYV -> UvcNativeBridge.FRAME_FORMAT_YUYV
                CameraStreamFormat.AUTO -> if (CameraStreamFormat.MJPEG in updatedDescriptor.availableFormats()) {
                    UvcNativeBridge.FRAME_FORMAT_MJPEG
                } else {
                    UvcNativeBridge.FRAME_FORMAT_YUYV
                }
            }
            val effectiveFormat = if (uvcFormat == UvcNativeBridge.FRAME_FORMAT_MJPEG) {
                CameraStreamFormat.MJPEG
            } else {
                CameraStreamFormat.YUYV
            }
            val maxFps = (candidate.fpsRange?.maxFps ?: 30).coerceIn(1, 240)
            val minFps = (candidate.fpsRange?.minFps ?: 1).coerceIn(1, maxFps)

            val attempts = listOf(
                Triple(minFps, maxFps, UvcNativeBridge.DEFAULT_BANDWIDTH),
                Triple(1, maxFps, UvcNativeBridge.DEFAULT_BANDWIDTH),
                Triple(1, maxFps, 0.5f),
                Triple(1, maxFps, 0.0f),
            )
            for ((lo, hi, bw) in attempts) {
                val ok = runCatching {
                    camera.setPreviewSize(
                        candidate.resolution.width,
                        candidate.resolution.height,
                        lo,
                        hi,
                        uvcFormat,
                        bw,
                    )
                    true
                }.getOrDefault(false)
                if (ok) {
                    return CameraStreamConfig(
                        resolution = candidate.resolution,
                        format = effectiveFormat,
                        fpsRange = candidate.fpsRange ?: CameraFpsRange(lo, hi),
                    )
                }
            }
        }
        return null
    }

    private fun buildNegotiationCandidates(
        updatedDescriptor: CameraSourceDescriptor,
        requested: CameraStreamConfig,
    ): List<CameraStreamConfig> {
        val list = mutableListOf<CameraStreamConfig>()
        val formats = updatedDescriptor.availableFormats()
        val preferredFmt = if (requested.format in formats) {
            requested.format
        } else {
            updatedDescriptor.selectDefaultFormat()
        }

        val preferredResolutions = updatedDescriptor.resolutionsForFormat(preferredFmt)
        if (requested.resolution in preferredResolutions) {
            val fpsOptions = updatedDescriptor.fpsFor(preferredFmt, requested.resolution)
            val matchingFps = requested.fpsRange?.takeIf { it in fpsOptions }
                ?: fpsOptions.firstOrNull { it.maxFps == requested.fpsRange?.maxFps }
                ?: updatedDescriptor.selectDefaultFps(preferredFmt, requested.resolution)
            list.add(CameraStreamConfig(requested.resolution, preferredFmt, matchingFps))
        }

        // Fall back to best defaults on the preferred format, then any other supported profile.
        val defRes = updatedDescriptor.selectDefaultResolution(preferredFmt)
        if (defRes != null) {
            list.add(
                CameraStreamConfig(
                    resolution = defRes,
                    format = preferredFmt,
                    fpsRange = updatedDescriptor.selectDefaultFps(preferredFmt, defRes),
                ),
            )
        }
        for (profile in updatedDescriptor.streamProfiles) {
            val fps = updatedDescriptor.selectDefaultFps(profile.format, profile.resolution)
            list.add(CameraStreamConfig(profile.resolution, profile.format, fps))
        }
        return list.distinct()
    }

    private fun failAndClose(code: CameraErrorCode, detail: String?) {
        val wasClosed = closed
        closed = true
        val cb = listener
        listener = null
        handler.removeCallbacks(watchdogRunnable)
        releaseNativeLocked()
        if (!wasClosed) {
            cb?.onError(code, detail)
        }
    }

    private fun releaseNativeLocked() {
        val cam = uvcCamera
        uvcCamera = null
        if (cam != null) {
            runCatching { cam.stopPreview() }
            runCatching { cam.close() }
            runCatching { cam.destroy() }
        }
        val block = ctrlBlock
        ctrlBlock = null
        if (block != null) {
            runCatching { block.close() }
        }
        val monitor = usbMonitor
        usbMonitor = null
        if (monitor != null) {
            runCatching { monitor.destroy() }
        }
        activeSurface = null
    }

    companion object {
        private const val WATCHDOG_POLL_MS = 1_500L
        private const val HDMI_NO_SIGNAL_TIMEOUT_MS = 3_500L
        private const val USB_NO_FRAME_TIMEOUT_MS = 4_500L
    }
}
