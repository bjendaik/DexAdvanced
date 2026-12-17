package com.dexadvanced.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import com.dexadvanced.shizuku.DiagnosticLog
import java.util.concurrent.Executor

enum class CameraSourceKind {
    BUILT_IN_BACK,
    BUILT_IN_FRONT,
    USB_UVC,
    HDMI_CAPTURE,
}

enum class CameraBackend {
    CAMERA2,
    CAMERA2_EXTERNAL,
    USB_UVC,
}

enum class CameraStreamFormat {
    AUTO,
    MJPEG,
    YUYV;

    fun localizedLabel(context: Context): String = when (this) {
        AUTO -> context.getString(R.string.uvc_format_auto)
        MJPEG -> context.getString(R.string.uvc_format_mjpeg)
        YUYV -> context.getString(R.string.uvc_format_yuyv)
    }

    companion object {
        fun parse(raw: String?): CameraStreamFormat? = when (raw?.uppercase()) {
            "AUTO" -> AUTO
            "MJPEG" -> MJPEG
            "YUYV" -> YUYV
            else -> null
        }
    }
}

data class CameraFpsRange(
    val minFps: Int,
    val maxFps: Int,
) {
    val displayFps: Int get() = maxFps

    fun label(context: Context? = null): String {
        val text = if (minFps == maxFps || minFps <= 1) {
            context?.getString(R.string.uvc_fps_label, maxFps) ?: "$maxFps fps"
        } else {
            "$minFps–$maxFps fps"
        }
        return text
    }

    fun serialize(): String = "$minFps-$maxFps"

    companion object {
        fun parse(raw: String?): CameraFpsRange? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('-')
            if (parts.size != 2) return null
            val min = parts[0].toIntOrNull() ?: return null
            val max = parts[1].toIntOrNull() ?: return null
            return if (min > 0 && max >= min) CameraFpsRange(min, max) else null
        }
    }
}

data class CameraStreamProfile(
    val resolution: CameraResolution,
    val format: CameraStreamFormat,
    val fpsOptions: List<CameraFpsRange> = emptyList(),
)

data class CameraStreamConfig(
    val resolution: CameraResolution,
    val format: CameraStreamFormat = CameraStreamFormat.AUTO,
    val fpsRange: CameraFpsRange? = null,
)

enum class CameraErrorCode {
    PERMISSION_DENIED,
    USB_PERMISSION_DENIED,
    USB_PERMISSION_REQUEST_FAILED,
    USB_PERMISSION_TIMEOUT,
    USB_TEARDOWN_BLOCKED,
    CAMERA_IN_USE,
    MAX_CAMERAS_IN_USE,
    CAMERA_DISABLED,
    DISCONNECTED,
    NO_CAMERA,
    RESOURCE_CONFLICT,
    INCOMPATIBLE_DEVICE,
    HDMI_NO_SIGNAL,
    NO_FRAMES,
    OPEN_FAILED,
    USB_PROCESS_LOST;

    val isUsbPermissionError: Boolean
        get() = this == USB_PERMISSION_DENIED || this == USB_PERMISSION_REQUEST_FAILED || this == USB_PERMISSION_TIMEOUT

    internal val isUsbRetryable: Boolean
        get() = isUsbPermissionError || this == USB_PROCESS_LOST
}

data class CameraSourceDescriptor(
    val sourceId: String,
    val camera2Id: String?,
    val kind: CameraSourceKind,
    val indexWithinKind: Int,
    val sensorOrientation: Int,
    val isFrontFacing: Boolean,
    val supportedResolutions: List<CameraResolution>,
    val displayName: String? = null,
    val backend: CameraBackend = CameraBackend.CAMERA2,
    val usbDeviceKey: String? = null,
    val usbDeviceId: Int? = null,
    val supportedFormats: List<CameraStreamFormat> = listOf(CameraStreamFormat.AUTO),
    val supportedFps: List<CameraFpsRange> = emptyList(),
    val streamProfiles: List<CameraStreamProfile> = emptyList(),
    val capabilitiesProbed: Boolean = true,
    val usbModelKey: String? = null,
    val usbSerial: String? = null,
    val usbDeviceName: String? = null,
    val preferenceKeyOverride: String? = null,
) {
    val isExternal: Boolean
        get() = kind == CameraSourceKind.USB_UVC || kind == CameraSourceKind.HDMI_CAPTURE

    val preferenceKey: String
        get() = preferenceKeyOverride ?: usbDeviceKey?.let { "usb:$it" } ?: sourceId

    fun localizedTitle(context: Context): String {
        val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() }
        val base = when (kind) {
            CameraSourceKind.BUILT_IN_FRONT -> context.getString(R.string.cam_source_front)
            CameraSourceKind.BUILT_IN_BACK -> context.getString(R.string.cam_source_back)
            CameraSourceKind.USB_UVC -> when {
                cleanName != null -> context.getString(R.string.uvc_source_usb_named, cleanName)
                backend == CameraBackend.CAMERA2_EXTERNAL -> context.getString(R.string.uvc_source_external_generic)
                else -> context.getString(R.string.uvc_source_usb_generic)
            }
            CameraSourceKind.HDMI_CAPTURE -> if (cleanName != null) {
                context.getString(R.string.uvc_source_hdmi_named, cleanName)
            } else {
                context.getString(R.string.uvc_source_hdmi_generic)
            }
        }
        return if (indexWithinKind <= 1) base
        else context.getString(R.string.cam_source_numbered, base, indexWithinKind)
    }

    fun availableFormats(): List<CameraStreamFormat> {
        val fromProfiles = streamProfiles.map { it.format }.distinct()
        return fromProfiles.ifEmpty { supportedFormats.ifEmpty { listOf(CameraStreamFormat.AUTO) } }
    }

    fun resolutionsForFormat(format: CameraStreamFormat): List<CameraResolution> {
        if (streamProfiles.isEmpty()) return supportedResolutions
        val forFormat = streamProfiles
            .filter { it.format == format }
            .map { it.resolution }
            .distinct()
        return if (forFormat.isNotEmpty()) {
            CameraGeometry.sortResolutionsDescending(forFormat)
        } else {
            supportedResolutions
        }
    }

    fun fpsFor(format: CameraStreamFormat, resolution: CameraResolution): List<CameraFpsRange> {
        if (streamProfiles.isNotEmpty()) {
            val exact = streamProfiles
                .firstOrNull { it.format == format && it.resolution == resolution }
                ?.fpsOptions
                .orEmpty()
            if (exact.isNotEmpty()) return exact
            val byRes = streamProfiles
                .firstOrNull { it.resolution == resolution && it.fpsOptions.isNotEmpty() }
                ?.fpsOptions
                .orEmpty()
            if (byRes.isNotEmpty()) return byRes
        }
        return supportedFps
    }

    fun selectDefaultFormat(): CameraStreamFormat {
        val formats = availableFormats()
        if (isExternal && CameraStreamFormat.MJPEG in formats) return CameraStreamFormat.MJPEG
        return formats.firstOrNull() ?: CameraStreamFormat.AUTO
    }

    fun selectDefaultResolution(format: CameraStreamFormat): CameraResolution? =
        CameraGeometry.selectDefaultResolution(resolutionsForFormat(format))

    fun selectDefaultFps(format: CameraStreamFormat, resolution: CameraResolution): CameraFpsRange? {
        val options = fpsFor(format, resolution)
        if (options.isEmpty()) return null
        return if (isExternal) {
            options.firstOrNull { it.maxFps == 60 }
                ?: options.firstOrNull { it.maxFps == 30 }
                ?: options.firstOrNull { it.maxFps <= 60 }
                ?: options.first()
        } else {
            options.firstOrNull { it.minFps == 30 && it.maxFps == 30 }
                ?: options.firstOrNull { it.maxFps == 30 }
                ?: options.firstOrNull { it.maxFps <= 30 }
                ?: options.first()
        }
    }
}

/**
 * Abstraction for any live camera source (built-in Camera2, Camera2 External, and USB Host UVC).
 */
interface CameraSource {
    val descriptor: CameraSourceDescriptor

    fun open(
        surface: Surface,
        config: CameraStreamConfig,
        listener: Listener,
    )

    fun notifyFrameRendered() {}

    fun close(onClosed: () -> Unit)

    interface Listener {
        fun onOpened(actualConfig: CameraStreamConfig)
        fun onCapabilitiesUpdated(updatedDescriptor: CameraSourceDescriptor) {}
        fun onSignalStateChanged(hasSignal: Boolean) {}
        fun onDisconnected()
        fun onError(code: CameraErrorCode, detail: String?)
    }
}

interface CameraSourceProvider {
    fun discoverSources(context: Context): List<CameraSourceDescriptor>
    fun supports(descriptor: CameraSourceDescriptor): Boolean
    fun createSource(
        context: Context,
        descriptor: CameraSourceDescriptor,
        handler: Handler,
    ): CameraSource
}

/**
 * Built-in and Camera2 External camera discovery and Camera2 streaming using TextureView/Surface directly.
 */
class BuiltInCamera2SourceProvider : CameraSourceProvider {
    override fun discoverSources(context: Context): List<CameraSourceDescriptor> {
        val manager = context.getSystemService(CameraManager::class.java) ?: return emptyList()
        val raw = runCatching { manager.cameraIdList }.getOrDefault(emptyArray())
        val back = mutableListOf<CameraSourceDescriptor>()
        val front = mutableListOf<CameraSourceDescriptor>()
        val external = mutableListOf<CameraSourceDescriptor>()

        for (id in raw) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            if (capabilities != null &&
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in capabilities
            ) {
                continue
            }
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            val kind = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> CameraSourceKind.BUILT_IN_BACK
                CameraCharacteristics.LENS_FACING_FRONT -> CameraSourceKind.BUILT_IN_FRONT
                CameraCharacteristics.LENS_FACING_EXTERNAL -> CameraSourceKind.USB_UVC
                else -> continue
            }
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val rawSizes = map.getOutputSizes(SurfaceTexture::class.java)?.map {
                CameraResolution(it.width, it.height)
            }.orEmpty()
            val sortedSizes = CameraGeometry.sortResolutionsDescending(rawSizes)
                .filter { it.shortEdge >= 240 }
                .ifEmpty { CameraGeometry.sortResolutionsDescending(rawSizes) }
            if (sortedSizes.isEmpty()) continue

            val fpsOptions = extractSupportedFps(chars)
            val profiles = sortedSizes.map { size ->
                CameraStreamProfile(
                    resolution = size,
                    format = CameraStreamFormat.AUTO,
                    fpsOptions = fpsOptions,
                )
            }
            val isExternal = facing == CameraCharacteristics.LENS_FACING_EXTERNAL
            val sensorOrientation = if (isExternal) {
                0
            } else {
                CameraGeometry.normalizeRotation(chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
            }
            val list = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> back
                CameraCharacteristics.LENS_FACING_FRONT -> front
                else -> external
            }
            list.add(
                CameraSourceDescriptor(
                    sourceId = "camera2:$id",
                    camera2Id = id,
                    kind = kind,
                    indexWithinKind = list.size + 1,
                    sensorOrientation = sensorOrientation,
                    isFrontFacing = kind == CameraSourceKind.BUILT_IN_FRONT,
                    supportedResolutions = sortedSizes,
                    displayName = null,
                    backend = if (isExternal) CameraBackend.CAMERA2_EXTERNAL else CameraBackend.CAMERA2,
                    supportedFormats = listOf(CameraStreamFormat.AUTO),
                    supportedFps = fpsOptions,
                    streamProfiles = profiles,
                    capabilitiesProbed = true,
                ),
            )
        }

        // Present primary back and primary front cameras first, then secondary built-in lenses, then external.
        val ordered = mutableListOf<CameraSourceDescriptor>()
        back.firstOrNull()?.let { ordered.add(it) }
        front.firstOrNull()?.let { ordered.add(it) }
        if (back.size > 1) ordered.addAll(back.drop(1))
        if (front.size > 1) ordered.addAll(front.drop(1))
        ordered.addAll(external)
        return ordered
    }

    override fun supports(descriptor: CameraSourceDescriptor): Boolean =
        descriptor.backend == CameraBackend.CAMERA2 || descriptor.backend == CameraBackend.CAMERA2_EXTERNAL

    override fun createSource(
        context: Context,
        descriptor: CameraSourceDescriptor,
        handler: Handler,
    ): CameraSource = BuiltInCamera2Source(context.applicationContext, descriptor, handler)

    private fun extractSupportedFps(chars: CameraCharacteristics): List<CameraFpsRange> {
        val rawRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return emptyList()
        return rawRanges
            .asSequence()
            .filter { it.lower > 0 && it.upper >= it.lower }
            .map { CameraFpsRange(it.lower, it.upper) }
            .distinct()
            .sortedWith(
                compareByDescending<CameraFpsRange> { it.maxFps }
                    .thenByDescending { it.minFps },
            )
            .toList()
    }
}

private class BuiltInCamera2Source(
    private val context: Context,
    override val descriptor: CameraSourceDescriptor,
    private val handler: Handler,
) : CameraSource {

    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val handlerExecutor = Executor { runnable -> handler.post(runnable) }

    @Volatile
    private var closed = false
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var opening = false
    private var currentSurface: Surface? = null
    private var currentConfig: CameraStreamConfig? = null
    private var listener: CameraSource.Listener? = null
    private var closeCallback: (() -> Unit)? = null

    override fun open(
        surface: Surface,
        config: CameraStreamConfig,
        listener: CameraSource.Listener,
    ) {
        handler.post { openOnWorker(surface, config, listener) }
    }

    @SuppressLint("MissingPermission")
    private fun openOnWorker(surface: Surface, config: CameraStreamConfig, listener: CameraSource.Listener) {
        this.listener = listener
        this.currentSurface = surface
        this.currentConfig = config

        if (closed) {
            notifyClosed()
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            listener.onError(CameraErrorCode.PERMISSION_DENIED, null)
            return
        }
        val cameraId = descriptor.camera2Id
        val manager = cameraManager
        if (cameraId == null || manager == null) {
            listener.onError(CameraErrorCode.NO_CAMERA, null)
            return
        }
        if (!surface.isValid) {
            listener.onError(CameraErrorCode.OPEN_FAILED, "Preview surface is invalid")
            return
        }

        try {
            opening = true
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        opening = false
                        cameraDevice = camera
                        if (closed) {
                            closeDevice(camera)
                            return
                        }
                        createCaptureSession(camera, currentSurface, currentConfig ?: config)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        val wasClosed = closed
                        closed = true
                        opening = false
                        cameraDevice = camera
                        closeDevice(camera)
                        if (!wasClosed) {
                            this@BuiltInCamera2Source.listener?.onDisconnected()
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        val wasClosed = closed
                        closed = true
                        opening = false
                        cameraDevice = camera
                        closeDevice(camera)
                        if (!wasClosed) {
                            this@BuiltInCamera2Source.listener?.onError(mapDeviceError(error), "Camera2 error $error")
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        cameraDevice = null
                        captureSession = null
                        notifyClosed()
                    }
                },
                handler,
            )
        } catch (error: CameraAccessException) {
            opening = false
            closed = true
            listener.onError(mapAccessException(error.reason), error.localizedMessage)
            notifyClosed()
        } catch (error: SecurityException) {
            opening = false
            closed = true
            listener.onError(CameraErrorCode.PERMISSION_DENIED, error.localizedMessage)
            notifyClosed()
        } catch (error: RuntimeException) {
            opening = false
            closed = true
            listener.onError(CameraErrorCode.OPEN_FAILED, error.localizedMessage)
            notifyClosed()
        }
    }

    override fun close(onClosed: () -> Unit) {
        handler.post {
            if (closeCallback != null) return@post
            closeCallback = onClosed
            listener = null
            currentSurface = null
            currentConfig = null
            if (closed) {
                if (cameraDevice == null && !opening) {
                    notifyClosed()
                }
                return@post
            }
            closed = true
            closeSessionOnly()
            val camera = cameraDevice
            if (camera == null) {
                if (!opening) notifyClosed()
            } else {
                closeDevice(camera)
            }
        }
    }

    private fun closeDevice(camera: CameraDevice) {
        runCatching { camera.close() }.onFailure {
            DiagnosticLog.report(context, CameraEngine.MODULE_ID, "camera2.close", it)
        }
    }

    private fun closeSessionOnly() {
        val session = captureSession ?: return
        captureSession = null
        runCatching { session.stopRepeating() }
        runCatching { session.abortCaptures() }
        runCatching { session.close() }
    }

    private fun createCaptureSession(
        camera: CameraDevice,
        surface: Surface?,
        config: CameraStreamConfig,
    ) {
        if (closed || surface == null || !surface.isValid) return
        try {
            val outputConfig = OutputConfiguration(surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                handlerExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (closed || cameraDevice !== camera || !surface.isValid) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                configurePreviewBuilder(camera.id, this, config)
                            }
                            session.setRepeatingRequest(builder.build(), null, handler)
                            listener?.onOpened(config)
                        } catch (error: CameraAccessException) {
                            listener?.onError(mapAccessException(error.reason), error.localizedMessage)
                        } catch (error: IllegalStateException) {
                            listener?.onError(CameraErrorCode.OPEN_FAILED, error.localizedMessage)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                        if (!closed) {
                            listener?.onError(CameraErrorCode.OPEN_FAILED, "Camera session configuration failed")
                        }
                    }
                },
            )
            camera.createCaptureSession(sessionConfig)
        } catch (error: CameraAccessException) {
            listener?.onError(mapAccessException(error.reason), error.localizedMessage)
        } catch (error: IllegalStateException) {
            listener?.onError(CameraErrorCode.OPEN_FAILED, error.localizedMessage)
        } catch (error: IllegalArgumentException) {
            listener?.onError(CameraErrorCode.OPEN_FAILED, error.localizedMessage)
        }
    }

    private fun configurePreviewBuilder(
        cameraId: String,
        builder: CaptureRequest.Builder,
        config: CameraStreamConfig,
    ) {
        val chars = runCatching { cameraManager?.getCameraCharacteristics(cameraId) }.getOrNull()
        val afModes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (afModes != null) {
            when {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes ->
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes ->
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                CaptureRequest.CONTROL_AF_MODE_AUTO in afModes ->
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            }
        }
        val aeModes = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
        if (aeModes == null || CaptureRequest.CONTROL_AE_MODE_ON in aeModes) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }
        val awbModes = chars?.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        if (awbModes == null || CaptureRequest.CONTROL_AWB_MODE_AUTO in awbModes) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }
        val targetFps = config.fpsRange
        val availableFps = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        if (targetFps != null && availableFps != null) {
            val matchingRange = availableFps.firstOrNull {
                it.lower == targetFps.minFps && it.upper == targetFps.maxFps
            }
            if (matchingRange != null) {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(matchingRange.lower, matchingRange.upper))
            }
        }
    }

    private fun notifyClosed() {
        val cb = closeCallback
        closeCallback = null
        cb?.invoke()
    }

    private fun mapDeviceError(error: Int): CameraErrorCode = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> CameraErrorCode.CAMERA_IN_USE
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> CameraErrorCode.MAX_CAMERAS_IN_USE
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> CameraErrorCode.CAMERA_DISABLED
        else -> CameraErrorCode.OPEN_FAILED
    }

    private fun mapAccessException(reason: Int): CameraErrorCode = when (reason) {
        CameraAccessException.CAMERA_IN_USE -> CameraErrorCode.CAMERA_IN_USE
        CameraAccessException.MAX_CAMERAS_IN_USE -> CameraErrorCode.MAX_CAMERAS_IN_USE
        CameraAccessException.CAMERA_DISABLED -> CameraErrorCode.CAMERA_DISABLED
        CameraAccessException.CAMERA_DISCONNECTED -> CameraErrorCode.DISCONNECTED
        else -> CameraErrorCode.OPEN_FAILED
    }
}
