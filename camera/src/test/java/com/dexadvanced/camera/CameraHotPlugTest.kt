package com.dexadvanced.camera

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowUsbManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [CameraHotPlugTest.PermissionShadow::class])
class CameraHotPlugTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(UsbManager::class.java)
    private val usb = Shadow.extract<PermissionShadow>(manager)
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
        assertEquals(CameraStreamStatus.ERROR, engine.state.value.status)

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

    @Test fun replugRequestsPermissionWhileOldNativeSessionStillOwnsTheLane() {
        val first = attach(1)
        open(first)
        val old = provider.sessions.single()
        detach(first)
        main.idleFor(Duration.ofMillis(1_501))
        val replacement = attach(2, granted = false)
        main.idle()
        val (device, pending) = usb.requests.single()
        assertSame(manager.deviceList.getValue(replacement.usbDeviceName), device)
        assertEquals(listOf(old), provider.sessions)

        grant(device, pending)
        assertEquals(listOf(old), provider.sessions)
        assertEquals(CameraStreamStatus.ERROR, engine.state.value.status)
        assertEquals(CameraErrorCode.USB_TEARDOWN_BLOCKED, engine.state.value.error?.code)
        old.finishClose()
        main.idle()
        assertEquals(replacement.usbDeviceId, provider.sessions.last().descriptor.usbDeviceId)
        assertEquals(2, provider.sessions.size)
        assertEquals(1, usb.requests.size)
    }

    @Test fun detachCancelsTheOldPermissionTokenAndAllowsADistinctRequest() {
        val first = attach(1, granted = false)
        open(first)
        main.idle()
        val (_, oldToken) = usb.requests.single()
        detach(first)
        val second = attach(2, granted = false)
        main.idle()
        val (liveDevice, liveToken) = usb.requests.last()
        assertEquals(2, usb.requests.size)
        assertNotEquals(oldToken, liveToken)
        assertThrows(PendingIntent.CanceledException::class.java) { oldToken.send() }
        assertEquals(second.usbDeviceId, liveDevice.deviceId)
        grant(liveDevice, liveToken)
        assertEquals(second.usbDeviceId, provider.sessions.single().descriptor.usbDeviceId)
    }

    @Test fun permissionTimeoutAllowsRetryAndDoesNotOpenAUvcWorker() {
        val source = attach(1, granted = false)
        open(source)
        main.idleFor(Duration.ofSeconds(61))
        assertEquals(CameraErrorCode.USB_PERMISSION_TIMEOUT, engine.state.value.error?.code)
        assertTrue(provider.sessions.isEmpty())
        val (_, oldToken) = usb.requests.single()
        assertThrows(PendingIntent.CanceledException::class.java) { oldToken.send() }

        runBlocking { engine.retryUsbPermission(CameraOwnerMode.PANEL) }
        main.idle()
        assertEquals(2, usb.requests.size)
        val (device, pending) = usb.requests.last()
        grant(device, pending)
        assertEquals(source.usbDeviceId, provider.sessions.single().descriptor.usbDeviceId)
    }

    @Test fun staleDescriptorDoesNotRequestPermissionForADifferentModelAtTheSameAddress() {
        val first = attach(1, granted = false)
        val replacement = ReflectionHelpers.newInstance(UsbDevice::class.java)
        ReflectionHelpers.setField(replacement, "mName", first.usbDeviceName)
        ReflectionHelpers.setField(replacement, "mVendorId", 0x1111)
        ReflectionHelpers.setField(replacement, "mProductId", 0x2222)
        usb.addOrUpdateUsbDevice(replacement, false)

        open(first)
        main.idle()
        assertTrue(usb.requests.isEmpty())
        assertTrue(provider.sessions.isEmpty())
        assertEquals(CameraStreamStatus.WAITING_FOR_USB, engine.state.value.status)
    }

    @Test fun deniedPermissionStaysDeniedWhenTheOldNativeSessionFinishes() {
        val first = attach(1)
        open(first)
        val old = provider.sessions.single()
        detach(first)
        val second = attach(2, granted = false)
        main.idle()
        val (device, pending) = usb.requests.single()
        pending.send(app, 0, Intent().putExtra(UsbManager.EXTRA_DEVICE, device)
            .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
        main.idle()
        old.finishClose()
        main.idle()
        assertEquals(CameraErrorCode.USB_PERMISSION_DENIED, engine.state.value.error?.code)
        assertEquals(listOf(old), provider.sessions)
        assertEquals(1, usb.requests.size)

        runBlocking { engine.retryUsbPermission(CameraOwnerMode.PANEL) }
        main.idle()
        assertEquals(2, usb.requests.size)
        val (liveDevice, liveToken) = usb.requests.last()
        grant(liveDevice, liveToken)
        assertEquals(second.usbDeviceId, provider.sessions.last().descriptor.usbDeviceId)
    }

    private fun grant(device: UsbDevice, pending: PendingIntent) {
        usb.addOrUpdateUsbDevice(device, true)
        pending.send(app, 0, Intent().putExtra(UsbManager.EXTRA_DEVICE, device)
            .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true))
        main.idle()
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

    private fun attach(port: Int, granted: Boolean = true): CameraSourceDescriptor {
        val device = ReflectionHelpers.newInstance(UsbDevice::class.java)
        val name = "/dev/bus/usb/001/${port.toString().padStart(3, '0')}"
        ReflectionHelpers.setField(device, "mName", name)
        ReflectionHelpers.setField(device, "mVendorId", 0x1234)
        ReflectionHelpers.setField(device, "mProductId", 0x5678)
        usb.addOrUpdateUsbDevice(device, granted)
        val source = CameraSourceDescriptor("uvc:1234:5678", null, CameraSourceKind.USB_UVC,
            1, 0, false, listOf(size), backend = CameraBackend.USB_UVC, usbDeviceId = device.deviceId,
            usbDeviceName = name, usbModelKey = "1234:5678")
        provider.sources = listOf(back, source)
        engine.onUsbAttached(device.deviceId, name)
        return source
    }

    @Implements(UsbManager::class)
    class PermissionShadow : ShadowUsbManager() {
        val requests = mutableListOf<Pair<UsbDevice, PendingIntent>>()

        @Implementation
        fun requestPermission(device: UsbDevice, pending: PendingIntent) {
            requests.add(device to pending)
        }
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
