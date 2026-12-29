package vn.spenairmouse.dex

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.view.Display
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit

internal object NativeMouse {
    external fun create(uhid: Boolean, name: String, port: String): Int
    external fun send(fd: Int, uhid: Boolean, x: Int, y: Int, wheel: Int, buttons: Int, previous: Int)
    external fun release(fd: Int, uhid: Boolean)
}

internal fun penHostLaunchCommand(packageName: String, token: String): List<String> {
    val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
    return listOf(
        "/system/bin/am", "start", "--user", "current", "--display", Display.DEFAULT_DISPLAY.toString(),
        "-f", flags.toString(), "-n", "$packageName/${PenConnectionActivity::class.java.name}",
        "--es", PenConnectionActivity.EXTRA_TOKEN, token
    )
}

/** Runs only as a Shizuku UserService for this application's mouse and S Pen connection. */
class ShellMouse(private val context: Context) : IShellMouse.Stub() {
    private val owner = context.applicationInfo.uid
    private var fd = -1
    private var uhid = true
    private var buttons = 0
    private var port = ""
    private var associatedDisplayId: Int? = null
    private var loaded = false
    private val displayManager by lazy {
        Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)!!
    }
    private val getDisplayInfo by lazy {
        displayManager.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
    }

    private fun verifyCaller() {
        check(Process.myUid() == SHELL_UID) { "Cần Shizuku chạy bằng ADB shell (UID 2000)." }
        if (Binder.getCallingUid() != owner) throw SecurityException("Ứng dụng gọi không hợp lệ.")
    }

    override fun uid(): Int {
        verifyCaller()
        return Process.myUid()
    }

    @Synchronized
    override fun openDevice(backend: String, name: String): String {
        verifyCaller()
        return operation {
            require(backend == "UHID" || backend == "uinput")
            require(Regex("S Pen Air Mouse [a-f0-9]{8}").matches(name))
            closeCurrent()
            if (!loaded) {
                System.loadLibrary("airmouse")
                loaded = true
            }
            uhid = backend == "UHID"
            port = "spen-airmouse/$owner/${if (uhid) "uhid" else "uinput"}"
            fd = NativeMouse.create(uhid, name, port)
            check(fd >= 0) { "Không nhận được bộ mô tả thiết bị." }
        }
    }

    @Synchronized
    override fun report(x: Int, y: Int, wheel: Int, buttons: Int): String {
        verifyCaller()
        return operation {
            check(fd >= 0) { "Chuột ảo đã đóng." }
            require(x in -MAX_POINTER_DELTA..MAX_POINTER_DELTA && y in -MAX_POINTER_DELTA..MAX_POINTER_DELTA &&
                wheel in -127..127 && buttons in 0..31)
            NativeMouse.send(fd, uhid, x, y, wheel, buttons, this.buttons)
            this.buttons = buttons
        }
    }

    @Synchronized
    override fun route(displayId: Int): String {
        verifyCaller()
        return operation {
            check(fd >= 0) { "Chuột ảo đã đóng." }
            if (displayId < 0) {
                clearRoute()
            } else {
                val info = displayInfo(displayId) ?: error("Màn hình #$displayId đã ngắt.")
                val uniqueId = info.javaClass.getField("uniqueId").get(info) as String
                check(uniqueId.isNotBlank()) { "Màn hình không có mã định tuyến." }
                clearRoute()
                val (input, api) = inputManager()
                api.getMethod("addUniqueIdAssociationByPort", String::class.java, String::class.java)
                    .invoke(input, port, uniqueId)
                associatedDisplayId = displayId
            }
        }
    }

    override fun launchPenHost(token: String): String {
        verifyCaller()
        return operation {
            require(Regex("[a-f0-9]{32}").matches(token))
            val process = ProcessBuilder(penHostLaunchCommand(context.packageName, token))
                .redirectErrorStream(true).start()
            try {
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Android không phản hồi khi mở kết nối S Pen." }
                val result = process.inputStream.bufferedReader().use { it.readText() }
                val error = result.lineSequence().map(String::trim).firstOrNull {
                    it.startsWith("Error", true) || it.startsWith("Warning: Activity not started", true) ||
                        it.contains("Exception") || it.contains("Unknown option", true) || it.contains("aborted", true)
                }
                check(process.exitValue() == 0 && error == null) { error ?: "Android từ chối mở kết nối S Pen." }
            } finally {
                process.destroy()
            }
        }
    }

    override fun readSpenBattery(): Int {
        verifyCaller()
        val airCommand = runReadOnlyDump("activity", "service", "com.samsung.android.service.aircommand")
        SpenBatteryParser.parseAirCommandDump(airCommand)?.let { return it }
        val spenGesture = runReadOnlyDump("spengestureservice")
        SpenBatteryParser.parseSpenGestureDump(spenGesture)?.let { return it }
        val companion = runReadOnlyDump("battery")
        SpenBatteryParser.parseCompanionBatteryDump(companion)?.let { return it }
        return -1
    }

    private fun runReadOnlyDump(vararg dumpArgs: String): String? {
        return runCatching {
            val process = ProcessBuilder(listOf("/system/bin/dumpsys") + dumpArgs)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { br ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val n = br.read(chunk)
                            if (n <= 0) break
                            if (out.length < 65536) {
                                val take = minOf(n, 65536 - out.length)
                                out.append(chunk, 0, take)
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            try {
                if (!process.waitFor(1500L, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    reader.join(200L)
                    return null
                }
                reader.join(300L)
                if (process.exitValue() != 0 || out.isEmpty()) return null
                out.toString()
            } finally {
                process.destroy()
            }
        }.getOrNull()
    }

    @Synchronized
    override fun closeDevice() {
        verifyCaller()
        closeCurrent()
    }

    @Synchronized
    override fun destroy() {
        val caller = Binder.getCallingUid()
        if (caller != SHELL_UID && caller != owner) {
            throw SecurityException()
        }
        try {
            closeCurrent()
        } finally {
            Process.killProcess(Process.myPid())
        }
    }

    private fun displayInfo(displayId: Int): Any? = getDisplayInfo.invoke(displayManager, displayId)

    private fun closeCurrent() {
        if (fd < 0) return
        try {
            clearRoute()
        } catch (failure: Exception) {
            android.util.Log.w("SpenAirMouse", "Không gỡ được liên kết màn hình của chuột ảo", failure)
        } finally {
            NativeMouse.release(fd, uhid)
            fd = -1
            buttons = 0
            associatedDisplayId = null
        }
    }

    private fun clearRoute() {
        if (associatedDisplayId == null) return
        val (input, api) = inputManager()
        api.getMethod("removeUniqueIdAssociationByPort", String::class.java).invoke(input, port)
        associatedDisplayId = null
    }

    private fun inputManager(): Pair<Any, Class<*>> {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "input") as? IBinder
            ?: error("Không có dịch vụ InputManager.")
        val api = Class.forName("android.hardware.input.IInputManager")
        val input = Class.forName("android.hardware.input.IInputManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("Không kết nối được InputManager.")
        return input to api
    }

    private inline fun operation(action: () -> Unit): String {
        return try {
            action()
            ""
        } catch (failure: Exception) {
            (failure as? InvocationTargetException)?.targetException?.message
                ?: failure.message ?: failure.javaClass.simpleName
        } catch (failure: LinkageError) {
            failure.message ?: failure.javaClass.simpleName
        }
    }

    companion object {
        const val SHELL_UID = 2000
    }
}
