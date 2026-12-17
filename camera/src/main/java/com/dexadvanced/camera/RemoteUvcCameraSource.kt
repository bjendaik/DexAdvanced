package com.dexadvanced.camera

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.atomic.AtomicLong

internal class RemoteUvcCameraSource(
    private val context: Context,
    override val descriptor: CameraSourceDescriptor,
    private val handler: Handler,
) : CameraSource {
    private var session: UvcProcessSession? = null // Client IPC handler only.
    private var lastFrameReport = -FRAME_REPORT_INTERVAL_MS // UI thread only.

    override fun open(surface: Surface, config: CameraStreamConfig, listener: CameraSource.Listener) {
        handler.post {
            val generation = generations.incrementAndGet()
            val transport = MessengerTransport(generation, surface, config)
            val created = UvcProcessSession(generation, transport,
                { task, delay -> handler.postDelayed(task, delay) },
                { task -> handler.removeCallbacks(task) }) { event ->
                when (event) {
                    is UvcProcessEvent.Opened -> listener.onOpened(event.config)
                    is UvcProcessEvent.Capabilities -> listener.onCapabilitiesUpdated(descriptor.withProfiles(event.profiles))
                    is UvcProcessEvent.Signal -> listener.onSignalStateChanged(event.present)
                    is UvcProcessEvent.Error -> listener.onError(event.code, event.detail)
                    UvcProcessEvent.Closed -> Unit
                }
            }
            session = created
            created.start()
        }
    }

    override fun notifyFrameRendered() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameReport < FRAME_REPORT_INTERVAL_MS) return
        lastFrameReport = now
        handler.post { session?.frameRendered() }
    }

    override fun close(onClosed: () -> Unit) {
        handler.post { session?.close(onClosed) ?: onClosed() }
    }

    private inner class MessengerTransport(
        private val generation: Long,
        private val surface: Surface,
        private val config: CameraStreamConfig,
    ) : UvcProcessSession.Transport, ServiceConnection {
        private var binder: IBinder? = null
        private var unbound = false
        private val death = IBinder.DeathRecipient { handler.post(::binderDied) }
        private val reply = Messenger(Handler(handler.looper) { message ->
            if (message.sendingUid == Process.myUid() && message.data.getLong("generation") == generation) {
                runCatching { UvcProcessProtocol.event(message) }.getOrNull()?.let { session?.event(generation, it) }
            }
            true
        })

        override fun bind(): Boolean {
            val bound = try {
                context.bindService(Intent(context, CameraUvcService::class.java), Context.BIND_AUTO_CREATE,
                    { handler.post(it) }, this)
            } catch (_: RuntimeException) {
                false
            }
            if (!bound) unbind()
            return bound
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (unbound || binder != null) return
            binder = service
            try {
                service.linkToDeath(death, 0)
            } catch (_: RemoteException) {
                binderDied()
                return
            }
            session?.connected()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            session?.disconnected()
        }

        override fun onBindingDied(name: ComponentName) {
            if (binder == null) session?.bindingEnded() else session?.disconnected()
        }

        override fun onNullBinding(name: ComponentName) {
            session?.bindingEnded()
        }

        override fun send(command: UvcCommand): Boolean {
            val remote = binder ?: return false
            return try {
                val message = Message.obtain(null, command.ordinal).apply {
                    replyTo = reply
                    if (command == UvcCommand.OPEN) data = UvcProcessProtocol.request(descriptor, surface, config)
                    data.putLong("generation", generation)
                }
                Messenger(remote).send(message)
                true
            } catch (_: RemoteException) {
                // A failed transaction is not proof of process death.
                false
            } catch (_: RuntimeException) {
                false
            }
        }

        override fun unbind() {
            if (unbound) return
            unbound = true
            runCatching { context.unbindService(this) }
        }

        private fun binderDied() {
            val old = binder ?: return
            binder = null
            runCatching { old.unlinkToDeath(death, 0) }
            session?.binderDied()
        }
    }

    companion object {
        private val generations = AtomicLong()
        private const val FRAME_REPORT_INTERVAL_MS = 350L
    }
}

internal fun CameraSourceDescriptor.withProfiles(profiles: List<CameraStreamProfile>) = copy(
    supportedResolutions = CameraGeometry.sortResolutionsDescending(profiles.map { it.resolution }),
    supportedFormats = profiles.map { it.format }.distinct(),
    supportedFps = profiles.flatMap { it.fpsOptions }.distinct().sortedByDescending { it.maxFps },
    streamProfiles = profiles,
    capabilitiesProbed = true,
)
