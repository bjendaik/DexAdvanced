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
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor

enum class CameraSourceKind {
    BUILT_IN_BACK,
    BUILT_IN_FRONT,
    USB_UVC,
    HDMI_CAPTURE,
}

enum class CameraErrorCode {
    PERMISSION_DENIED,
    CAMERA_IN_USE,
    MAX_CAMERAS_IN_USE,
    CAMERA_DISABLED,
    DISCONNECTED,
    NO_CAMERA,
    RESOURCE_CONFLICT,
    OPEN_FAILED,
}

data class CameraSourceDescriptor(
    val sourceId: String,
    val camera2Id: String?,
    val kind: CameraSourceKind,
    val indexWithinKind: Int,
    val sensorOrientation: Int,
    val isFrontFacing: Boolean,
    val supportedResolutions: List<CameraResolution>,
) {
    fun localizedTitle(context: Context): String {
        val base = when (kind) {
            CameraSourceKind.BUILT_IN_FRONT -> context.getString(R.string.cam_source_front)
            CameraSourceKind.BUILT_IN_BACK,
            CameraSourceKind.USB_UVC,
            CameraSourceKind.HDMI_CAPTURE -> context.getString(R.string.cam_source_back)
        }
        return if (indexWithinKind <= 1) base
        else context.getString(R.string.cam_source_numbered, base, indexWithinKind)
    }
}

/**
 * Abstraction for any live camera source (built-in Camera2 in DEV 1; future UVC/webcam/HDMI/multi-cam).
 */
interface CameraSource {
    val descriptor: CameraSourceDescriptor

    fun open(
        surface: Surface,
        resolution: CameraResolution,
        listener: Listener,
    )

    fun updateSurface(surface: Surface, resolution: CameraResolution)

    fun close(onClosed: () -> Unit)

    interface Listener {
        fun onOpened(actualResolution: CameraResolution)
        fun onDisconnected()
        fun onError(code: CameraErrorCode, detail: String?)
    }
}

interface CameraSourceProvider {
    fun discoverSources(context: Context): List<CameraSourceDescriptor>
    fun createSource(
        context: Context,
        descriptor: CameraSourceDescriptor,
        handler: Handler,
    ): CameraSource
}

/**
 * Built-in phone camera discovery and Camera2 streaming using TextureView/Surface directly.
 */
class BuiltInCamera2SourceProvider : CameraSourceProvider {
    override fun discoverSources(context: Context): List<CameraSourceDescriptor> {
        val manager = context.getSystemService(CameraManager::class.java) ?: return emptyList()
        val raw = runCatching { manager.cameraIdList }.getOrDefault(emptyArray())
        val back = mutableListOf<CameraSourceDescriptor>()
        val front = mutableListOf<CameraSourceDescriptor>()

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

            val sensorOrientation = CameraGeometry.normalizeRotation(
                chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
            )
            val list = if (kind == CameraSourceKind.BUILT_IN_BACK) back else front
            list.add(
                CameraSourceDescriptor(
                    sourceId = "camera2:$id",
                    camera2Id = id,
                    kind = kind,
                    indexWithinKind = list.size + 1,
                    sensorOrientation = sensorOrientation,
                    isFrontFacing = kind == CameraSourceKind.BUILT_IN_FRONT,
                    supportedResolutions = sortedSizes,
                ),
            )
        }

        // Present primary back and primary front cameras first, then any secondary built-in lenses.
        val ordered = mutableListOf<CameraSourceDescriptor>()
        back.firstOrNull()?.let { ordered.add(it) }
        front.firstOrNull()?.let { ordered.add(it) }
        if (back.size > 1) ordered.addAll(back.drop(1))
        if (front.size > 1) ordered.addAll(front.drop(1))
        return ordered
    }

    override fun createSource(
        context: Context,
        descriptor: CameraSourceDescriptor,
        handler: Handler,
    ): CameraSource = BuiltInCamera2Source(context.applicationContext, descriptor, handler)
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
    private var currentSurface: Surface? = null
    private var currentResolution: CameraResolution? = null
    private var listener: CameraSource.Listener? = null
    private var closeCallback: (() -> Unit)? = null

    @SuppressLint("MissingPermission")
    override fun open(
        surface: Surface,
        resolution: CameraResolution,
        listener: CameraSource.Listener,
    ) {
        this.listener = listener
        this.currentSurface = surface
        this.currentResolution = resolution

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
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (closed) {
                            runCatching { camera.close() }
                            notifyClosed()
                            return
                        }
                        cameraDevice = camera
                        createCaptureSession(camera, currentSurface, currentResolution ?: resolution)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        val wasClosed = closed
                        closed = true
                        runCatching { camera.close() }
                        cameraDevice = null
                        captureSession = null
                        if (!wasClosed) {
                            this@BuiltInCamera2Source.listener?.onDisconnected()
                        }
                        notifyClosed()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        val wasClosed = closed
                        closed = true
                        runCatching { camera.close() }
                        cameraDevice = null
                        captureSession = null
                        if (!wasClosed) {
                            this@BuiltInCamera2Source.listener?.onError(mapDeviceError(error), "Camera2 error $error")
                        }
                        notifyClosed()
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
            closed = true
            listener.onError(mapAccessException(error.reason), error.localizedMessage)
            notifyClosed()
        } catch (error: SecurityException) {
            closed = true
            listener.onError(CameraErrorCode.PERMISSION_DENIED, error.localizedMessage)
            notifyClosed()
        } catch (error: RuntimeException) {
            closed = true
            listener.onError(CameraErrorCode.OPEN_FAILED, error.localizedMessage)
            notifyClosed()
        }
    }

    override fun updateSurface(surface: Surface, resolution: CameraResolution) {
        handler.post {
            if (closed) return@post
            currentSurface = surface
            currentResolution = resolution
            val camera = cameraDevice ?: return@post
            if (!surface.isValid) return@post
            closeSessionOnly()
            createCaptureSession(camera, surface, resolution)
        }
    }

    override fun close(onClosed: () -> Unit) {
        handler.post {
            closeCallback = onClosed
            if (closed) {
                if (cameraDevice == null) {
                    notifyClosed()
                }
                return@post
            }
            closed = true
            listener = null
            closeSessionOnly()
            val camera = cameraDevice
            if (camera == null) {
                notifyClosed()
            } else {
                runCatching { camera.close() }.onFailure {
                    cameraDevice = null
                    notifyClosed()
                }
            }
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
        resolution: CameraResolution,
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
                                configurePreviewBuilder(camera.id, this)
                            }
                            session.setRepeatingRequest(builder.build(), null, handler)
                            listener?.onOpened(resolution)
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

    private fun configurePreviewBuilder(cameraId: String, builder: CaptureRequest.Builder) {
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
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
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
