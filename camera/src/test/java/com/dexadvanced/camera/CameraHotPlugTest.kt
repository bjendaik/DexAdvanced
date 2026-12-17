package com.dexadvanced.camera

import android.Manifest
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CameraHotPlugTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(UsbManager::class.java)
    private val main = shadowOf(Looper.getMainLooper())
    private val texture = SurfaceTexture(0)
    private val surface = Surface(texture)
    private val size = CameraResolution(640, 480)
    private val back = CameraSourceDescriptor("camera2:0", "0", CameraSourceKind.BUILT_IN_BACK,
        1, 90, false, listOf(size))
    private val provider = TestProvider()
    private val engine = CameraEngine(app, listOf(provider))

    init {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    }

    @After fun cleanUp() {
        runBlocking { engine.stopIfOwner(CameraOwnerMode.PANEL) }
        provider.sessions.forEach { it.finishClose() }
        main.idle()
        surface.release()
        texture.release()
    }

    @Test fun usbDetachFencesOldCallbacksAndRestartsWithNewAddressAfterActualClose() {
        val first = attach(1)
        open(first)
        val old = provider.sessions.single()
        // Detach during CONNECTING, before the native open callback arrives.
        detach(first)
        assertEquals(CameraStreamStatus.WAITING_FOR_USB, engine.state.value.status)
        assertNull(CoreServices.resources().ownerOf(ResourceCatalog.CAMERA_PREVIEW))
        assertEquals(listOf(back), engine.state.value.sources)
        main.idleFor(Duration.ofMillis(1_501))
        val replugged = attach(2)
        old.listener.onOpened(CameraStreamConfig(size))
        main.idle()
        assertEquals(1, provider.sessions.size)
        assertEquals(CameraStreamStatus.WAITING_FOR_USB, engine.state.value.status)

        old.finishClose()
        main.idle()
        val new = provider.sessions.last()
        assertNotSame(old.handler.looper, new.handler.looper)
        assertEquals(replugged.usbDeviceId, new.descriptor.usbDeviceId)
        assertEquals(CameraStreamStatus.RECONNECTING, engine.state.value.status)
        new.listener.onOpened(CameraStreamConfig(size))
        main.idle()
        assertEquals(CameraStreamStatus.STREAMING, engine.state.value.status)
        assertEquals(CameraEngine.MODULE_ID, CoreServices.resources().ownerOf(ResourceCatalog.CAMERA_PREVIEW))
    }

    @Test fun blockedUvcDoesNotDelayCamera2OrReleaseItsLeaseWhenUvcEventuallyReturns() {
        val first = attach(1)
        open(first)
        val old = provider.sessions.single()
        detach(first)
        open(back)
        val builtin = provider.sessions.last()
        builtin.listener.onOpened(CameraStreamConfig(size))
        attach(2)
        old.listener.onError(CameraErrorCode.OPEN_FAILED, "late")
        old.finishClose()
        main.idle()
        assertEquals(2, provider.sessions.size)
        assertEquals(back.sourceId, engine.state.value.activeSource?.sourceId)
        assertEquals(CameraStreamStatus.STREAMING, engine.state.value.status)
        assertEquals(CameraEngine.MODULE_ID, CoreServices.resources().ownerOf(ResourceCatalog.CAMERA_PREVIEW))
    }

    @Test fun pausingWhileWaitingPreventsAttachFromOpeningAnyCamera() {
        val first = attach(1)
        open(first)
        val old = provider.sessions.single()
        detach(first)
        runBlocking { engine.stopIfOwner(CameraOwnerMode.PANEL) }
        attach(2)
        old.finishClose()
        main.idle()
        assertEquals(listOf(old), provider.sessions)
        assertEquals(CameraStreamStatus.IDLE, engine.state.value.status)
    }

    @Test fun switchingSourceRetiresTheOldBufferQueueAndIgnoresLateTextureEvents() {
        val destroyed = mutableListOf<SurfaceTexture>()
        val frames = mutableListOf<SurfaceTexture>()
        val view = CameraPreviewView(app, { _, _ -> }, {}, frames::add, destroyed::add, { _, _ -> })
        val original = view.getChildAt(0) as TextureView
        view.onSurfaceTextureAvailable(texture, 640, 480)
        view.replacePreviewTarget()
        assertNotSame(original, view.getChildAt(0))
        assertNull(original.surfaceTextureListener)
        assertEquals(listOf(texture), destroyed)
        view.onSurfaceTextureUpdated(texture)
        view.onSurfaceTextureDestroyed(texture)
        assertTrue(frames.isEmpty())
        assertEquals(listOf(texture), destroyed)
        view.releaseResources()
    }

    private fun open(source: CameraSourceDescriptor) = runBlocking {
        engine.startPreview(CameraOwnerMode.PANEL, source, size, texture, surface)
    }

    private fun attach(port: Int): CameraSourceDescriptor {
        val device = ReflectionHelpers.newInstance(UsbDevice::class.java)
        val name = "/dev/bus/usb/001/${port.toString().padStart(3, '0')}"
        ReflectionHelpers.setField(device, "mName", name)
        shadowOf(manager).addOrUpdateUsbDevice(device, true)
        val source = CameraSourceDescriptor("uvc:1234:5678", null, CameraSourceKind.USB_UVC,
            1, 0, false, listOf(size), backend = CameraBackend.USB_UVC, usbDeviceId = device.deviceId,
            usbDeviceName = name, usbModelKey = "1234:5678")
        provider.sources = listOf(back, source)
        engine.onUsbAttached(device.deviceId, name)
        return source
    }

    private fun detach(source: CameraSourceDescriptor) {
        val device = manager.deviceList.getValue(source.usbDeviceName)
        shadowOf(manager).removeUsbDevice(device)
        provider.sources = listOf(back)
        engine.onUsbDetached(checkNotNull(source.usbDeviceId), checkNotNull(source.usbDeviceName))
    }

    private class TestProvider : CameraSourceProvider {
        var sources = emptyList<CameraSourceDescriptor>()
        val sessions = mutableListOf<TestSession>()
        override fun discoverSources(context: Context) = sources
        override fun supports(descriptor: CameraSourceDescriptor) = true
        override fun createSource(context: Context, descriptor: CameraSourceDescriptor, handler: Handler) =
            TestSession(descriptor, handler).also(sessions::add)
    }

    private class TestSession(override val descriptor: CameraSourceDescriptor, val handler: Handler) : CameraSource {
        lateinit var listener: CameraSource.Listener
        private var onClosed: (() -> Unit)? = null
        override fun open(surface: Surface, config: CameraStreamConfig, listener: CameraSource.Listener) {
            this.listener = listener
        }
        override fun close(onClosed: () -> Unit) {
            check(this.onClosed == null)
            this.onClosed = onClosed
        }
        fun finishClose() {
            val callback = onClosed
            onClosed = null
            callback?.invoke()
        }
    }
}
