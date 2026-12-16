package com.dexadvanced.camera

import android.content.Context
import android.content.Intent
import com.dexadvanced.lab.camera.CameraFeatureEntry
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CameraEngineIntegrationTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        CoreServices.resources().release("camera")
        CoreServices.resources().release("phonemirror")
        context.getSharedPreferences(CameraPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun preferencesPersistIndependentOverlayBoundsScaleModeAndPreserveLegacyFields() {
        val rawPrefs = context.getSharedPreferences(CameraPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        rawPrefs.edit()
            .putInt("overlay_long_edge_dp", 460)
            .putInt("overlay_x_px", 40)
            .putInt("overlay_y_px", 60)
            .commit()

        val prefs = CameraPreferences(context)
        val res = CameraResolution(1280, 720)
        prefs.setSelectedSourceId("camera2:1")
        prefs.saveResolution("camera2:1", res)
        prefs.saveRotationDegrees("camera2:1", 270)
        prefs.saveFlipHorizontal("camera2:1", false)
        prefs.saveFlipVertical("camera2:1", true)
        prefs.saveScaleMode(CameraScaleMode.FILL)
        prefs.saveOverlayBoundsDp(xDp = 120, yDp = 84, widthDp = 520, heightDp = 310)

        val reloaded = CameraPreferences(context)
        assertEquals("camera2:1", reloaded.selectedSourceId())
        assertEquals(res, reloaded.savedResolution("camera2:1"))
        assertEquals(270, reloaded.rotationDegrees("camera2:1"))
        assertFalse(reloaded.flipHorizontal("camera2:1", defaultFlip = true))
        assertTrue(reloaded.flipVertical("camera2:1"))
        assertEquals(CameraScaleMode.FILL, reloaded.scaleMode())
        assertTrue(reloaded.hasFreeOverlaySize())
        assertTrue(reloaded.hasTopLeftOverlayPosition())
        assertEquals(120, reloaded.overlayWinXDp())
        assertEquals(84, reloaded.overlayWinYDp())
        assertEquals(520, reloaded.overlayWidthDp())
        assertEquals(310, reloaded.overlayHeightDp())
        // Legacy keys remain readable during upgrade.
        assertEquals(460, reloaded.legacyOverlayLongEdgeDp())
        assertTrue(reloaded.hasLegacyOverlayPosition())
    }

    @Test
    fun scaleModeCyclesCleanlyThroughFitFillAndStretch() {
        assertEquals(CameraScaleMode.FILL, CameraScaleMode.FIT.next())
        assertEquals(CameraScaleMode.STRETCH, CameraScaleMode.FILL.next())
        assertEquals(CameraScaleMode.FIT, CameraScaleMode.STRETCH.next())
        assertEquals(CameraScaleMode.FIT, CameraScaleMode.parse("unknown"))
        assertEquals(CameraScaleMode.STRETCH, CameraScaleMode.parse("stretch"))
    }

    @Test
    fun cameraPreviewAndPhoneMirrorOverlayResourcesCoexistWhileProtectingExclusivity() {
        val resources = CoreServices.resources()
        assertNull(resources.acquire("phonemirror", setOf(ResourceCatalog.OVERLAY_WINDOW)))
        assertNull(resources.acquire("camera", setOf(ResourceCatalog.CAMERA_PREVIEW)))
        assertNotNull(resources.acquire("other", setOf(ResourceCatalog.CAMERA_PREVIEW)))
        assertEquals("phonemirror", resources.ownerOf(ResourceCatalog.OVERLAY_WINDOW))
        assertEquals("camera", resources.ownerOf(ResourceCatalog.CAMERA_PREVIEW))
    }

    @Test
    fun featureEntryHandlesIntentAndPackageChangeReleasesAllResources() = runBlocking {
        val entry = CameraFeatureEntry()
        assertEquals("camera", entry.id)
        assertFalse(entry.handlesIntent(Intent()))
        assertTrue(entry.handlesIntent(Intent().putExtra(CameraPanel.OPEN_PAGE, true)))

        assertNull(CoreServices.resources().acquire("camera", setOf(ResourceCatalog.CAMERA_PREVIEW)))
        entry.prepareForPackageChange(context)
        assertNull(CoreServices.resources().ownerOf(ResourceCatalog.CAMERA_PREVIEW))
        assertFalse(CameraOverlayService.activeFlow.value)
        assertEquals(CameraOwnerMode.NONE, CameraEngine.shared(context).state.value.owner)
    }

    @Test
    fun nextSwitchableSourceCyclesBetweenFrontAndBack() {
        val back = CameraSourceDescriptor(
            sourceId = "camera2:0",
            camera2Id = "0",
            kind = CameraSourceKind.BUILT_IN_BACK,
            indexWithinKind = 1,
            sensorOrientation = 90,
            isFrontFacing = false,
            supportedResolutions = listOf(CameraResolution(1920, 1080)),
        )
        val front = CameraSourceDescriptor(
            sourceId = "camera2:1",
            camera2Id = "1",
            kind = CameraSourceKind.BUILT_IN_FRONT,
            indexWithinKind = 1,
            sensorOrientation = 270,
            isFrontFacing = true,
            supportedResolutions = listOf(CameraResolution(1280, 720)),
        )
        val engine = CameraEngine.shared(context)
        val list = listOf(back, front)
        assertEquals(front, engine.nextSwitchableSource("camera2:0", list))
        assertEquals(back, engine.nextSwitchableSource("camera2:1", list))
        assertEquals(back, engine.nextSwitchableSource(null, list))
    }

    @Test
    fun preferencesPersistPerSourceFormatAndFps() {
        val prefs = CameraPreferences(context)
        val key = "usb:345f:2130"
        prefs.saveFormat(key, CameraStreamFormat.MJPEG)
        prefs.saveResolution(key, CameraResolution(1920, 1080))
        prefs.saveFps(key, CameraFpsRange(60, 60))

        val reloaded = CameraPreferences(context)
        assertEquals(CameraStreamFormat.MJPEG, reloaded.savedFormat(key))
        assertEquals(CameraResolution(1920, 1080), reloaded.savedResolution(key))
        assertEquals(CameraFpsRange(60, 60), reloaded.savedFps(key))
    }

    @Test
    fun compositeProviderPrioritizesCamera2ExternalAndDeduplicatesUsbHost() {
        val back = CameraSourceDescriptor(
            sourceId = "camera2:0",
            camera2Id = "0",
            kind = CameraSourceKind.BUILT_IN_BACK,
            indexWithinKind = 1,
            sensorOrientation = 90,
            isFrontFacing = false,
            supportedResolutions = listOf(CameraResolution(1920, 1080)),
            backend = CameraBackend.CAMERA2,
        )
        val cam2External = CameraSourceDescriptor(
            sourceId = "camera2:100",
            camera2Id = "100",
            kind = CameraSourceKind.USB_UVC,
            indexWithinKind = 1,
            sensorOrientation = 0,
            isFrontFacing = false,
            supportedResolutions = listOf(CameraResolution(1920, 1080)),
            backend = CameraBackend.CAMERA2_EXTERNAL,
        )
        val usbHdmi = CameraSourceDescriptor(
            sourceId = "uvc:345f:2130",
            camera2Id = null,
            kind = CameraSourceKind.HDMI_CAPTURE,
            indexWithinKind = 1,
            sensorOrientation = 0,
            isFrontFacing = false,
            supportedResolutions = listOf(CameraResolution(1920, 1080)),
            displayName = "USB3.0 Capture",
            backend = CameraBackend.USB_UVC,
            usbDeviceKey = "345f:2130",
            usbDeviceId = 42,
        )

        val samsungNoCam2Ext = CompositeCameraSourceProvider.mergeAndDeduplicate(
            camera2Sources = listOf(back),
            usbSources = listOf(usbHdmi),
        )
        assertEquals(2, samsungNoCam2Ext.size)
        assertEquals(CameraBackend.USB_UVC, samsungNoCam2Ext[1].backend)

        val withCam2Ext = CompositeCameraSourceProvider.mergeAndDeduplicate(
            camera2Sources = listOf(back, cam2External),
            usbSources = listOf(usbHdmi),
        )
        assertEquals(2, withCam2Ext.size)
        assertEquals(CameraBackend.CAMERA2_EXTERNAL, withCam2Ext[1].backend)
        assertEquals(CameraSourceKind.HDMI_CAPTURE, withCam2Ext[1].kind)
        assertEquals("USB3.0 Capture", withCam2Ext[1].displayName)
    }

    @Test
    fun uvcDescriptorDefaultsPreferMjpegAndSmoothFrameRate() {
        val descriptor = CameraSourceDescriptor(
            sourceId = "uvc:345f:2130",
            camera2Id = null,
            kind = CameraSourceKind.HDMI_CAPTURE,
            indexWithinKind = 1,
            sensorOrientation = 0,
            isFrontFacing = false,
            supportedResolutions = listOf(CameraResolution(1920, 1080), CameraResolution(1280, 720)),
            displayName = "HDMI Capture",
            backend = CameraBackend.USB_UVC,
            streamProfiles = listOf(
                CameraStreamProfile(
                    resolution = CameraResolution(1920, 1080),
                    format = CameraStreamFormat.MJPEG,
                    fpsOptions = listOf(CameraFpsRange(60, 60), CameraFpsRange(30, 30)),
                ),
                CameraStreamProfile(
                    resolution = CameraResolution(1920, 1080),
                    format = CameraStreamFormat.YUYV,
                    fpsOptions = listOf(CameraFpsRange(5, 5)),
                ),
            ),
        )
        assertEquals(CameraStreamFormat.MJPEG, descriptor.selectDefaultFormat())
        assertEquals(CameraResolution(1920, 1080), descriptor.selectDefaultResolution(CameraStreamFormat.MJPEG))
        assertEquals(CameraFpsRange(60, 60), descriptor.selectDefaultFps(CameraStreamFormat.MJPEG, CameraResolution(1920, 1080)))
        assertEquals(CameraFpsRange(5, 5), descriptor.selectDefaultFps(CameraStreamFormat.YUYV, CameraResolution(1920, 1080)))
    }

    @Test
    fun uvcNativeBridgeFailsGracefullyWithoutCrashingOnUnsupportedAbi() {
        UvcNativeBridge.resetForTesting()
        try {
            val loaded = UvcNativeBridge.isAvailable { lib ->
                throw UnsatisfiedLinkError("dlopen failed for $lib")
            }
            assertFalse(loaded)
            assertTrue(UvcNativeBridge.lastError?.contains("dlopen failed") == true)
            // Repeated checks return cached result cleanly without throwing NoClassDefFoundError.
            assertFalse(UvcNativeBridge.isAvailable())
        } finally {
            UvcNativeBridge.resetForTesting()
        }
    }
}
