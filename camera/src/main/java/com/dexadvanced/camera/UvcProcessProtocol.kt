package com.dexadvanced.camera

import android.os.Bundle
import android.os.Message
import android.view.Surface
import androidx.core.os.BundleCompat

/** Ephemeral, same-UID protocol; only the preview Surface crosses the process boundary. */
internal object UvcProcessProtocol {
    const val PROCESS_SUFFIX = ":camera_uvc"
    private const val OPENED = 101
    private const val CAPABILITIES = 102
    private const val SIGNAL = 103
    private const val ERROR = 104
    private const val CLOSED = 105

    fun command(message: Message): UvcCommand? = UvcCommand.entries.getOrNull(message.what)

    fun request(source: CameraSourceDescriptor, surface: Surface, config: CameraStreamConfig) =
        Bundle().apply {
            putInt("deviceId", checkNotNull(source.usbDeviceId))
            putString("deviceName", checkNotNull(source.usbDeviceName))
            putString("model", source.usbModelKey)
            putString("name", source.displayName)
            putString("kind", source.kind.name)
            putParcelable("surface", surface)
            putConfig(config)
        }

    fun surface(bundle: Bundle): Surface? = BundleCompat.getParcelable(bundle, "surface", Surface::class.java)

    fun source(bundle: Bundle) = CameraSourceDescriptor(
        sourceId = "uvc:remote",
        camera2Id = null,
        kind = CameraSourceKind.valueOf(checkNotNull(bundle.getString("kind"))),
        indexWithinKind = 1,
        sensorOrientation = 0,
        isFrontFacing = false,
        supportedResolutions = emptyList(),
        displayName = bundle.getString("name"),
        backend = CameraBackend.USB_UVC,
        usbDeviceId = bundle.getInt("deviceId"),
        usbDeviceName = checkNotNull(bundle.getString("deviceName")),
        usbModelKey = bundle.getString("model"),
    )

    fun config(bundle: Bundle) = CameraStreamConfig(
        CameraResolution(bundle.getInt("width"), bundle.getInt("height")),
        CameraStreamFormat.valueOf(checkNotNull(bundle.getString("format"))),
        CameraFpsRange.parse(bundle.getString("fps")),
    )

    fun event(generation: Long, event: UvcProcessEvent): Message {
        val bundle = Bundle().apply { putLong("generation", generation) }
        val what = when (event) {
            is UvcProcessEvent.Opened -> {
                bundle.putConfig(event.config)
                OPENED
            }
            is UvcProcessEvent.Capabilities -> {
                bundle.putStringArrayList("profiles", ArrayList(event.profiles.map { profile ->
                    val size = profile.resolution
                    "${size.width},${size.height},${profile.format.name}," +
                        profile.fpsOptions.joinToString(",") { it.serialize() }
                }))
                CAPABILITIES
            }
            is UvcProcessEvent.Signal -> {
                bundle.putBoolean("present", event.present)
                SIGNAL
            }
            is UvcProcessEvent.Error -> {
                bundle.putString("code", event.code.name)
                bundle.putString("detail", event.detail?.take(1024))
                ERROR
            }
            UvcProcessEvent.Closed -> CLOSED
        }
        return Message.obtain(null, what).apply { data = bundle }
    }

    fun event(message: Message): UvcProcessEvent? = with(message.data) {
        when (message.what) {
            OPENED -> UvcProcessEvent.Opened(config(this))
            CAPABILITIES -> UvcProcessEvent.Capabilities(
                checkNotNull(getStringArrayList("profiles")).map { encoded ->
                    val fields = encoded.split(',')
                    CameraStreamProfile(CameraResolution(fields[0].toInt(), fields[1].toInt()),
                        CameraStreamFormat.valueOf(fields[2]), fields.drop(3).mapNotNull(CameraFpsRange::parse))
                },
            )
            SIGNAL -> UvcProcessEvent.Signal(getBoolean("present"))
            ERROR -> UvcProcessEvent.Error(CameraErrorCode.valueOf(checkNotNull(getString("code"))), getString("detail"))
            CLOSED -> UvcProcessEvent.Closed
            else -> null
        }
    }

    private fun Bundle.putConfig(config: CameraStreamConfig) {
        putInt("width", config.resolution.width)
        putInt("height", config.resolution.height)
        putString("format", config.format.name)
        putString("fps", config.fpsRange?.serialize())
    }
}
