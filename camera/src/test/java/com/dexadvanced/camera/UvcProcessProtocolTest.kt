package com.dexadvanced.camera

import android.os.Message
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UvcProcessProtocolTest {
    @Test fun callbacksPreserveGenerationAndControlMetadataAcrossParcel() {
        val size = CameraResolution(1920, 1080)
        val fps = listOf(CameraFpsRange(30, 60), CameraFpsRange(30, 30))
        val events = listOf(
            UvcProcessEvent.Capabilities(listOf(
                CameraStreamProfile(size, CameraStreamFormat.MJPEG, fps),
                CameraStreamProfile(CameraResolution(640, 480), CameraStreamFormat.YUYV),
            )),
            UvcProcessEvent.Opened(CameraStreamConfig(size, CameraStreamFormat.MJPEG, fps[0])),
            UvcProcessEvent.Signal(false),
            UvcProcessEvent.Error(CameraErrorCode.USB_PERMISSION_DENIED, "USB camera"),
            UvcProcessEvent.Closed,
        )
        for (event in events) {
            val parcel = Parcel.obtain()
            try {
                UvcProcessProtocol.event(42L, event).writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                val callback = Message.CREATOR.createFromParcel(parcel)
                assertEquals(42L, callback.data.getLong("generation"))
                assertEquals(event, UvcProcessProtocol.event(callback))
            } finally {
                parcel.recycle()
            }
        }
    }
}
