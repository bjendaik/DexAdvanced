package com.dexadvanced.camera

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.util.Log
import android.view.Surface

/** Its control handler never enters libuvc or waits for the native worker. */
class CameraUvcService : Service() {
    private val control = Handler(Looper.getMainLooper(), ::handleMessage)
    private val messenger = Messenger(control)
    private val clientDeath = IBinder.DeathRecipient { control.post { terminateSelf("client died") } }
    private val deadline = Runnable { terminateSelf("control deadline") }
    private var client: Messenger? = null
    private var generation = 0L
    private var worker: HandlerThread? = null
    private var backend: NativeUvcCameraSource? = null
    private var surface: Surface? = null
    private var closing = false

    override fun onCreate() {
        super.onCreate()
        // A service auto-recreated after an unexpected crash may never get a client.
        control.postDelayed(deadline, IDLE_TIMEOUT_MS)
    }

    override fun onBind(intent: Intent?): IBinder? =
        messenger.binder.takeIf { isUvcProcess() }

    override fun onUnbind(intent: Intent?): Boolean {
        terminateSelf("client unbound")
        return false
    }

    override fun onDestroy() {
        super.onDestroy()
        terminateSelf("service destroyed")
    }

    private fun handleMessage(message: Message): Boolean {
        // Messenger records the kernel-supplied Binder UID before dispatching to this handler.
        if (message.sendingUid != Process.myUid() || !isUvcProcess()) return true
        val command = UvcProcessProtocol.command(message) ?: return true
        val sender = message.replyTo ?: return true
        val token = message.data.getLong("generation")
        if (command == UvcCommand.HELLO) {
            if (client == null && token > 0) {
                try {
                    sender.binder.linkToDeath(clientDeath, 0)
                } catch (_: RemoteException) {
                    terminateSelf("client already died")
                    return true
                }
                client = sender
                generation = token
                control.removeCallbacks(deadline)
                control.postDelayed(deadline, IDLE_TIMEOUT_MS)
            }
            return true
        }
        if (client?.binder != sender.binder || generation != token) return true
        when (command) {
            UvcCommand.OPEN -> if (!closing && backend == null) open(message)
            UvcCommand.FRAME -> if (!closing) backend?.notifyFrameRendered()
            UvcCommand.CLOSE -> close()
            UvcCommand.EXIT -> terminateSelf("client requested exit")
            UvcCommand.HELLO -> Unit
        }
        return true
    }

    private fun open(message: Message) {
        val target: Surface
        val descriptor: CameraSourceDescriptor
        val config: CameraStreamConfig
        try {
            val data = message.data
            surface = UvcProcessProtocol.surface(data)
            target = checkNotNull(surface)
            descriptor = UvcProcessProtocol.source(data)
            config = UvcProcessProtocol.config(data)
        } catch (error: RuntimeException) {
            send(UvcProcessEvent.Error(CameraErrorCode.OPEN_FAILED, error.localizedMessage))
            close()
            return
        }
        control.removeCallbacks(deadline)
        control.postDelayed(deadline, NATIVE_OPEN_TIMEOUT_MS)
        val thread = HandlerThread("DexCameraUvcNative").apply { start() }
        worker = thread
        val native = NativeUvcCameraSource(applicationContext, descriptor, Handler(thread.looper))
        backend = native
        native.open(target, config, object : CameraSource.Listener {
            override fun onOpened(actualConfig: CameraStreamConfig) = publish(UvcProcessEvent.Opened(actualConfig))
            override fun onCapabilitiesUpdated(updatedDescriptor: CameraSourceDescriptor) =
                publish(UvcProcessEvent.Capabilities(updatedDescriptor.streamProfiles))
            override fun onSignalStateChanged(hasSignal: Boolean) = publish(UvcProcessEvent.Signal(hasSignal))
            override fun onDisconnected() = onError(CameraErrorCode.DISCONNECTED, null)
            override fun onError(code: CameraErrorCode, detail: String?) = publish(UvcProcessEvent.Error(code, detail))
        })
    }

    private fun publish(event: UvcProcessEvent) {
        control.post {
            if (closing) return@post
            if (event is UvcProcessEvent.Opened) control.removeCallbacks(deadline)
            send(event)
            if (event is UvcProcessEvent.Error) close()
        }
    }

    private fun close() {
        if (closing) return
        closing = true
        control.removeCallbacks(deadline)
        control.postDelayed(deadline, NATIVE_CLOSE_TIMEOUT_MS)
        val target = surface
        val thread = worker
        val native = backend
        val onReleased = {
            target?.release()
            thread?.quitSafely()
            control.post {
                surface = null
                backend = null
                worker = null
                send(UvcProcessEvent.Closed)
            }
            Unit
        }
        if (native == null) onReleased() else native.close(onReleased)
    }

    private fun send(event: UvcProcessEvent) {
        try {
            client?.send(UvcProcessProtocol.event(generation, event))
        } catch (error: RemoteException) {
            Log.w(TAG, "UVC callback failed", error)
            if (event !is UvcProcessEvent.Error && event != UvcProcessEvent.Closed) {
                close()
            }
        }
    }

    private fun isUvcProcess() = Application.getProcessName() == packageName + UvcProcessProtocol.PROCESS_SUFFIX

    private fun terminateSelf(reason: String) {
        if (!isUvcProcess()) return
        Log.i(TAG, "Exiting UVC process: $reason")
        Process.killProcess(Process.myPid())
    }

    companion object {
        private const val TAG = "DexCameraUsb"
        private const val IDLE_TIMEOUT_MS = 6_000L
        private const val NATIVE_OPEN_TIMEOUT_MS = 10_000L
        private const val NATIVE_CLOSE_TIMEOUT_MS = 3_000L
    }
}
