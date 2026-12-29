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
        return SpenBatteryProbeReport.deserialize(probeSpenBattery())?.percent ?: -1
    }

    override fun probeSpenBattery(): String {
        verifyCaller()
        val supported = mutableListOf<String>()
        val details = mutableListOf<String>()
        var spenFound = false
        var percent: Int? = null
        var source: String? = null
        var reason = "spen_not_found"

        fun recordDumpProbe(
            tag: String,
            sourceName: String,
            dump: String?,
            inspector: (String?) -> SpenDumpParseResult,
        ): Boolean {
            if (dump == null) {
                details.add("$tag=unavailable")
                return false
            }
            supported.add(sourceName)
            val parsed = inspector(dump)
            if (parsed.spenFound) spenFound = true
            if (parsed.percent != null) {
                percent = parsed.percent
                source = sourceName
                reason = "ok"
                details.add("$tag=ok(${parsed.percent}%)")
                return true
            }
            val status = when {
                parsed.disconnectedFound -> {
                    if (reason == "spen_not_found") reason = "${tag}_spen_disconnected"
                    "spen_disconnected"
                }
                parsed.spenFound -> {
                    if (reason == "spen_not_found") reason = "${tag}_spen_no_battery_field"
                    "spen_no_battery_field"
                }
                else -> "no_spen_match"
            }
            details.add("$tag=$status")
            return false
        }

        // 1. Discover Samsung battery / S Pen services without guessing a single firmware name
        val serviceList = runReadOnlyDump("-l")
        val discovered = SpenBatteryParser.filterCandidateSystemServices(serviceList)
        val companionServices = discovered.filter { name ->
            !name.equals("battery", ignoreCase = true) &&
                !name.equals("spengestureservice", ignoreCase = true) &&
                name.contains("battery", ignoreCase = true)
        }

        // 2. Try dedicated Samsung companion battery services (read-only reflection + dumpsys)
        var resolved = false
        for (svc in companionServices.take(4)) {
            if (resolved) break
            val reflected = tryReadCompanionServiceBinder(svc)
            if (reflected != null) {
                supported.add("companion_binder:$svc")
                if (reflected.spenFound) spenFound = true
                if (reflected.percent != null) {
                    percent = reflected.percent
                    source = "companion_binder:$svc"
                    reason = "ok"
                    details.add("binder:$svc=ok(${reflected.percent}%)")
                    resolved = true
                    break
                } else {
                    details.add("binder:$svc=${if (reflected.spenFound) "spen_no_level" else "no_spen"}")
                }
            }
            val dump = runReadOnlyDump(svc)
            if (recordDumpProbe("svc:$svc", "companion_dump:$svc", dump, SpenBatteryParser::inspectDedicatedCompanionServiceDump)) {
                resolved = true
                break
            }
        }

        // 3. Samsung AirCommand services (service & app packages)
        if (!resolved) {
            val airService = runReadOnlyDump("activity", "service", "com.samsung.android.service.aircommand")
            resolved = recordDumpProbe("aircommand_svc", "aircommand", airService, SpenBatteryParser::inspectAirCommandDump)
        }
        if (!resolved) {
            val airApp = runReadOnlyDump("activity", "service", "com.samsung.android.app.aircommand")
            resolved = recordDumpProbe("aircommand_app", "aircommand_app", airApp, SpenBatteryParser::inspectAirCommandDump)
        }

        // 4. Samsung spengestureservice
        if (!resolved) {
            val spenGesture = runReadOnlyDump("spengestureservice")
            resolved = recordDumpProbe("spengesture", "spengestureservice", spenGesture, SpenBatteryParser::inspectSpenGestureDump)
        }

        // 5. Android bluetooth_manager (read-only dump, strictly S Pen–tagged entries)
        if (!resolved) {
            val btDump = runReadOnlyDump("bluetooth_manager")
            resolved = recordDumpProbe("bt_mgr", "bluetooth_manager", btDump, SpenBatteryParser::inspectBluetoothManagerDump)
        }

        // 6. dumpsys battery companion section ONLY (strictly ignores phone battery level)
        if (!resolved) {
            val batteryDump = runReadOnlyDump("battery")
            resolved = recordDumpProbe("battery_companion", "battery_companion", batteryDump, SpenBatteryParser::inspectCompanionBatteryDump)
        }

        return SpenBatteryProbeReport(
            percent = percent,
            source = source,
            spenFound = spenFound,
            supportedSources = supported.distinct(),
            reason = reason,
            discoveredServices = discovered,
            probeDetails = details,
        ).serialize()
    }

    private fun tryReadCompanionServiceBinder(serviceName: String): SpenDumpParseResult? {
        return runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, serviceName) as? IBinder ?: return null
            val descriptor = binder.interfaceDescriptor ?: return null
            val stubClass = Class.forName("$descriptor\$Stub")
            val service = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
            val getter = service.javaClass.methods.firstOrNull { method ->
                method.parameterCount == 0 &&
                    (method.name.equals("getDeviceBatteryInfos", ignoreCase = true) ||
                        method.name.equals("getAllDeviceBatteryInfos", ignoreCase = true) ||
                        method.name.equals("getCompanionDeviceBatteryInfos", ignoreCase = true))
            } ?: return null
            val result = getter.invoke(service) ?: return SpenDumpParseResult(null, spenFound = false, disconnectedFound = false)
            val items: List<Any?> = when (result) {
                is Iterable<*> -> result.toList()
                is Array<*> -> result.toList()
                else -> listOf(result)
            }
            var found = false
            var disconnected = false
            for (item in items) {
                if (item == null) continue
                val text = runCatching { item.toString() }.getOrDefault("")
                val name = runCatching {
                    item.javaClass.methods.firstOrNull {
                        it.parameterCount == 0 && (it.name == "getDeviceName" || it.name == "getName")
                    }?.invoke(item) as? String
                }.getOrNull()
                val isSpen = SpenBatteryParser.isSpenDeviceName(name) || SpenBatteryParser.isSpenDeviceName(text)
                if (!isSpen) continue
                found = true
                val level = runCatching {
                    item.javaClass.methods.firstOrNull {
                        it.parameterCount == 0 && (it.name == "getBatteryLevel" || it.name == "getLevel")
                    }?.invoke(item) as? Int
                }.getOrNull()
                val connected = runCatching {
                    item.javaClass.methods.firstOrNull {
                        it.parameterCount == 0 && it.name == "isConnected"
                    }?.invoke(item) as? Boolean
                }.getOrNull()
                if (connected == false) {
                    disconnected = true
                    continue
                }
                if (level != null && level in 0..100) {
                    return SpenDumpParseResult(level, spenFound = true, disconnectedFound = false)
                }
            }
            SpenDumpParseResult(null, spenFound = found, disconnectedFound = disconnected)
        }.getOrNull()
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
                            if (out.length < 131072) {
                                val take = minOf(n, 131072 - out.length)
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
