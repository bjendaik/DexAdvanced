package com.dexadvanced.phonemirror

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ResultReceiver
import android.provider.Settings
import android.view.Display
import android.view.Surface
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Toggles portrait/landscape orientation on the phone display (Display 0) via existing Shizuku
 * WindowManager IPC without modifying Base/Core or touching the DeX display.
 * Preserves the user's original auto-rotate preference and restores it when mirroring ends.
 */
internal class PhoneRotationController(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Mutex()
    private var snapshotCaptured = false
    private var originallyAutoRotate = false
    private var modifiedInSession = false

    suspend fun togglePhoneOrientation(
        currentRotation: Int,
        phoneWidth: Int,
        phoneHeight: Int,
    ): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return@withContext false
            captureOriginalAutoRotateIfNeeded()
            val targetRotation = computeTargetRotation(currentRotation, phoneWidth, phoneHeight)
            val ok = applyLockedRotation(targetRotation)
            if (ok) {
                modifiedInSession = true
            }
            ok
        }
    }

    suspend fun restoreAutoRotateIfNeeded() = lock.withLock {
        withContext(Dispatchers.IO) {
            if (!modifiedInSession) return@withContext
            if (!originallyAutoRotate) {
                modifiedInSession = false
                snapshotCaptured = false
                return@withContext
            }
            if (ShizukuAccess.status() != ShizukuStatus.READY) return@withContext
            if (restoreFreeRotation()) {
                modifiedInSession = false
                snapshotCaptured = false
            }
        }
    }

    private fun captureOriginalAutoRotateIfNeeded() {
        if (snapshotCaptured) return
        snapshotCaptured = true
        val systemAuto = runCatching {
            Settings.System.getInt(appContext.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        }.getOrDefault(false)
        val wmAuto = runCatching {
            val res = runWindowShellCommand("user-rotation", "-d", Display.DEFAULT_DISPLAY.toString())
            res.success && res.output.contains("free", ignoreCase = true)
        }.getOrDefault(false)
        originallyAutoRotate = systemAuto || wmAuto
    }

    private fun applyLockedRotation(targetRotation: Int): Boolean {
        val shellRes = runWindowShellCommand(
            "user-rotation",
            "-d",
            Display.DEFAULT_DISPLAY.toString(),
            "lock",
            targetRotation.toString(),
        )
        if (shellRes.success) return true

        return runCatching {
            val wm = shizukuWindowManager() ?: return@runCatching false
            val cls = Class.forName(IWINDOW_MANAGER)
            val displayId = Display.DEFAULT_DISPLAY
            invokeIfPresent(cls, wm, "freezeDisplayRotation", arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, String::class.java), displayId, targetRotation, CALLER_TAG)
                || invokeIfPresent(cls, wm, "freezeDisplayRotation", arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!), displayId, targetRotation)
                || invokeIfPresent(cls, wm, "freezeRotation", arrayOf(Int::class.javaPrimitiveType!!, String::class.java), targetRotation, CALLER_TAG)
                || invokeIfPresent(cls, wm, "freezeRotation", arrayOf(Int::class.javaPrimitiveType!!), targetRotation)
        }.onFailure { error ->
            DiagnosticLog.report(appContext, "phonemirror", "rotation.lock", error)
        }.getOrDefault(false)
    }

    private fun restoreFreeRotation(): Boolean {
        val shellRes = runWindowShellCommand(
            "user-rotation",
            "-d",
            Display.DEFAULT_DISPLAY.toString(),
            "free",
        )
        if (shellRes.success) return true

        return runCatching {
            val wm = shizukuWindowManager() ?: return@runCatching false
            val cls = Class.forName(IWINDOW_MANAGER)
            val displayId = Display.DEFAULT_DISPLAY
            invokeIfPresent(cls, wm, "thawDisplayRotation", arrayOf(Int::class.javaPrimitiveType!!, String::class.java), displayId, CALLER_TAG)
                || invokeIfPresent(cls, wm, "thawDisplayRotation", arrayOf(Int::class.javaPrimitiveType!!), displayId)
                || invokeIfPresent(cls, wm, "thawRotation", arrayOf(String::class.java), CALLER_TAG)
                || invokeIfPresent(cls, wm, "thawRotation", emptyArray())
        }.onFailure { error ->
            DiagnosticLog.report(appContext, "phonemirror", "rotation.restore", error)
        }.getOrDefault(false)
    }

    private fun shizukuWindowManager(): Any? {
        val raw = SystemServiceHelper.getSystemService("window") ?: return null
        val wrapped = ShizukuBinderWrapper(raw)
        val stub = Class.forName("$IWINDOW_MANAGER\$Stub")
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
    }

    private fun invokeIfPresent(
        cls: Class<*>,
        target: Any,
        name: String,
        params: Array<Class<*>>,
        vararg args: Any,
    ): Boolean {
        val method = runCatching { cls.getMethod(name, *params) }.getOrNull() ?: return false
        method.invoke(target, *args)
        return true
    }

    private data class ShellCommandOutcome(val success: Boolean, val output: String)

    /**
     * Executes `cmd window <args>` directly via Android's standard Binder SHELL_COMMAND_TRANSACTION
     * wrapped in ShizukuBinderWrapper (UID 2000), requiring no hidden method signatures or Base changes.
     */
    private fun runWindowShellCommand(vararg args: String): ShellCommandOutcome {
        val raw = SystemServiceHelper.getSystemService("window") ?: return ShellCommandOutcome(false, "")
        val wrapped = ShizukuBinderWrapper(raw)
        var devNull: ParcelFileDescriptor? = null
        var outPipe: Array<ParcelFileDescriptor>? = null
        var errPipe: Array<ParcelFileDescriptor>? = null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            devNull = ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_ONLY)
            outPipe = ParcelFileDescriptor.createPipe()
            errPipe = ParcelFileDescriptor.createPipe()
            val outRead = outPipe[0]
            val errRead = errPipe[0]
            val outBuilder = StringBuilder()
            val errBuilder = StringBuilder()
            val outReader = thread(name = "pm-wm-out", isDaemon = true) {
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(outRead).bufferedReader().use {
                        outBuilder.append(it.readText())
                    }
                }
            }
            val errReader = thread(name = "pm-wm-err", isDaemon = true) {
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(errRead).bufferedReader().use {
                        errBuilder.append(it.readText())
                    }
                }
            }
            val resultLatch = CountDownLatch(1)
            val resultCode = AtomicInteger(-1)
            val receiver = object : ResultReceiver(null) {
                override fun onReceiveResult(code: Int, resultData: android.os.Bundle?) {
                    resultCode.set(code)
                    resultLatch.countDown()
                }
            }

            data.writeFileDescriptor(devNull.fileDescriptor)
            data.writeFileDescriptor(outPipe[1].fileDescriptor)
            data.writeFileDescriptor(errPipe[1].fileDescriptor)
            data.writeStringArray(args)
            data.writeStrongBinder(null) // ShellCallback
            receiver.writeToParcel(data, 0)

            val transacted = wrapped.transact(SHELL_COMMAND_TRANSACTION, data, reply, 0)
            // Close local write-ends so reader threads reach EOF once system_server finishes.
            runCatching { outPipe[1].close() }
            runCatching { errPipe[1].close() }
            if (transacted) {
                reply.readException()
                resultLatch.await(2_000L, TimeUnit.MILLISECONDS)
            }
            outReader.join(500L)
            errReader.join(500L)
            val combined = (outBuilder.toString() + "\n" + errBuilder.toString()).trim()
            val ok = transacted && resultCode.get() == 0 && !combined.contains("Error", ignoreCase = true)
            ShellCommandOutcome(ok, combined)
        } catch (error: Throwable) {
            DiagnosticLog.report(appContext, "phonemirror", "rotation.shell", error)
            ShellCommandOutcome(false, error.localizedMessage.orEmpty())
        } finally {
            data.recycle()
            reply.recycle()
            runCatching { devNull?.close() }
            runCatching { outPipe?.forEach { runCatching { it.close() } } }
            runCatching { errPipe?.forEach { runCatching { it.close() } } }
        }
    }

    companion object {
        private const val IWINDOW_MANAGER = "android.view.IWindowManager"
        private const val CALLER_TAG = "PhoneMirrorPip"
        // Standard android.os.IBinder.SHELL_COMMAND_TRANSACTION ('_'<<24 | 'C'<<16 | 'M'<<8 | 'D')
        private const val SHELL_COMMAND_TRANSACTION = 0x5F434D44

        @Volatile
        private var sharedInstance: PhoneRotationController? = null

        fun shared(context: Context): PhoneRotationController =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: PhoneRotationController(context.applicationContext).also {
                    sharedInstance = it
                }
            }

        fun computeTargetRotation(currentRotation: Int, phoneWidth: Int, phoneHeight: Int): Int {
            val isLandscape = currentRotation == Surface.ROTATION_90 ||
                currentRotation == Surface.ROTATION_270 ||
                phoneWidth > phoneHeight
            return if (isLandscape) Surface.ROTATION_0 else Surface.ROTATION_90
        }
    }
}
