package com.dexadvanced.dexwallpaper

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.view.WindowManager
import com.dexadvanced.shizuku.SamsungDexSession
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Modifier
import kotlin.system.exitProcess

/**
 * Shizuku UserService (UID 2000) used strictly for POC capability inspection on real firmware.
 * Performs no persistent system modifications and never alters the user's wallpaper.
 */
class DexWallpaperProbeService @JvmOverloads constructor(
    private val context: Context? = null,
) : IDexWallpaperProbe.Stub() {

    override fun runReadOnlyProbe(dexDisplayId: Int): String {
        val sb = StringBuilder()
        sb.appendLine("=== Shizuku UID 2000 Probe (dev.2) ===")
        sb.appendLine("uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT}")
        sb.appendLine("desktopmode=${SamsungDexSession.state()}")
        sb.appendLine("oneui=${readProp("ro.build.version.oneui")}")
        sb.appendLine("displayId.requested=$dexDisplayId")

        sb.appendLine("\n--- Shell permissions (IPackageManager.checkUidPermission uid=2000) ---")
        val permsToCheck = listOf(
            "android.permission.SET_WALLPAPER",
            "android.permission.SET_WALLPAPER_HINTS",
            "android.permission.SET_WALLPAPER_COMPONENT",
            "android.permission.READ_WALLPAPER_INTERNAL",
            "android.permission.INTERNAL_SYSTEM_WINDOW",
            "android.permission.MANAGE_APP_TOKENS",
            "android.permission.ADD_TRUSTED_DISPLAY",
            "android.permission.ACCESS_SURFACE_FLINGER",
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.WRITE_SETTINGS",
            "android.permission.INTERACT_ACROSS_USERS_FULL",
            "android.permission.STATUS_BAR_SERVICE",
            "com.samsung.android.permission.SET_WALLPAPER_COMPONENT",
            "com.samsung.android.permission.ACCESS_WALLPAPER_DATA",
        )
        for (perm in permsToCheck) {
            sb.appendLine("$perm=${checkUidPermission(perm, 2000)}")
        }

        sb.appendLine("\n--- dumpsys package com.android.shell (raw permission hits) ---")
        val shellPkgDump = runShell(arrayOf("dumpsys", "package", "com.android.shell"), maxLines = 2500, maxChars = 120000)
        sb.appendLine(
            filterInterestingLines(
                shellPkgDump,
                listOf("WALLPAPER", "MANAGE_APP_TOKENS", "INTERNAL_SYSTEM_WINDOW", "WRITE_SECURE_SETTINGS", "INTERACT_ACROSS_USERS"),
                maxLines = 40,
            ),
        )

        sb.appendLine("\n--- IWallpaperManager read-only state for which=9 (SYSTEM|DEX) ---")
        sb.appendLine(readDexWallpaperViaBinder())

        sb.appendLine("\n--- dumpsys wallpaper (DEX WallpaperDataManager block) ---")
        val wpDump = runShell(arrayOf("dumpsys", "wallpaper"), maxLines = 1200, maxChars = 80000)
        sb.appendLine(extractDexWallpaperSection(wpDump))

        sb.appendLine("\n--- dumpsys package (live wallpaper/video wallpaper providers) ---")
        sb.appendLine(runShell(arrayOf("cmd", "package", "query-services", "--brief", "-a", "android.service.wallpaper.WallpaperService"), maxLines = 50, maxChars = 4000))

        return sb.toString()
    }

    override fun testDexWallpaperPermissionGate(dexDisplayId: Int): String {
        val sb = StringBuilder()
        sb.appendLine("=== Permission Gate Test (which=9, nonexistent component) ===")
        sb.appendLine("dexDisplayId=$dexDisplayId")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()

        val fakeComponent = android.content.ComponentName("com.dexadvanced.nonexistent", ".NoSuchWallpaper")
        // Test 1: setWallpaperComponentChecked(WallpaperDescription, callingPackage, userId, which=9, extras)
        sb.appendLine("\n[1] IWallpaperManager.setWallpaperComponentChecked(nonexistent, which=9)")
        runCatching {
            val descBuilderCls = Class.forName("android.app.wallpaper.WallpaperDescription\$Builder")
            val builder = descBuilderCls.getDeclaredConstructor().newInstance()
            descBuilderCls.getMethod("setComponent", android.content.ComponentName::class.java).invoke(builder, fakeComponent)
            val desc = descBuilderCls.getMethod("build").invoke(builder)
            val method = wm.javaClass.methods.firstOrNull {
                it.name == "setWallpaperComponentChecked" && it.parameterTypes.size == 5
            } ?: error("method not found")
            method.invoke(wm, desc, "com.android.shell", 0, 9, null)
            sb.appendLine("RESULT: UNEXPECTED_SUCCESS (check DeX wallpaper!)")
        }.onFailure { t ->
            val cause = t.cause ?: t
            sb.appendLine("RESULT: ${cause.javaClass.simpleName}: ${cause.message}")
        }

        // Test 2: Inspect WallpaperManager setVideo* / sem* / dex* signatures
        sb.appendLine("\n[2] WallpaperManager setVideo*/setWallpaperComponent* signatures")
        runCatching {
            val cls = android.app.WallpaperManager::class.java
            val sigs = cls.declaredMethods
                .filter { m ->
                    val low = m.name.lowercase()
                    low.contains("video") || low.contains("wallpapercomponent") || low.contains("semset")
                }
                .map { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}" }
                .sorted()
            if (sigs.isEmpty()) sb.appendLine("(none)") else sigs.forEach { sb.appendLine(it) }
        }.onFailure {
            sb.appendLine("ERROR: ${it.javaClass.simpleName}: ${it.message}")
        }

        // Test 3: Also report current which=9 wallpaper ID before/after confirming no mutation
        runCatching {
            val getType = wm.javaClass.methods.firstOrNull { it.name == "semGetWallpaperType" && it.parameterTypes.size == 2 }
            val getComp = wm.javaClass.methods.firstOrNull { it.name == "semGetWallpaperComponent" && it.parameterTypes.size == 2 }
            sb.appendLine("\n[3] Post-test which=9 check:")
            sb.appendLine("semGetWallpaperType(9,0)=${getType?.invoke(wm, 9, 0)}")
            sb.appendLine("semGetWallpaperComponent(9,0)=${getComp?.invoke(wm, 9, 0)}")
        }
        return sb.toString()
    }

    override fun testWallpaperToken(dexDisplayId: Int): String {
        if (dexDisplayId <= 0) {
            return "SKIPPED: no active secondary DeX display (displayId=$dexDisplayId)"
        }
        val token = Binder()
        var added = false
        val wm = try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "window") as? IBinder
                ?: return "FAILED: window service binder is null"
            Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
                ?: return "FAILED: IWindowManager is null"
        } catch (t: Throwable) {
            return "FAILED: resolve IWindowManager: ${t.javaClass.simpleName}: ${t.message}"
        }

        val bundleClass = android.os.Bundle::class.java
        return try {
            val method = wm.javaClass.methods.firstOrNull {
                it.name == "addWindowToken" &&
                    it.parameterTypes.size == 4 &&
                    it.parameterTypes[0] == IBinder::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[3] == bundleClass
            } ?: wm.javaClass.methods.firstOrNull {
                it.name == "addWindowToken" && it.parameterTypes.size == 3
            } ?: return "FAILED: addWindowToken signature not found"

            if (method.parameterTypes.size == 4) {
                method.invoke(wm, token, WindowManager.LayoutParams.TYPE_WALLPAPER, dexDisplayId, null)
            } else {
                method.invoke(wm, token, WindowManager.LayoutParams.TYPE_WALLPAPER, dexDisplayId)
            }
            added = true
            "ALLOWED: addWindowToken(TYPE_WALLPAPER, displayId=$dexDisplayId) succeeded (immediately removed)."
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            "DENIED: ${cause.javaClass.simpleName}: ${cause.message}"
        } finally {
            if (added) {
                runCatching {
                    val remove4 = wm.javaClass.methods.firstOrNull {
                        it.name == "removeWindowToken" && it.parameterTypes.size == 3
                    }
                    val remove2 = wm.javaClass.methods.firstOrNull {
                        it.name == "removeWindowToken" && it.parameterTypes.size == 2
                    }
                    when {
                        remove4 != null -> remove4.invoke(wm, token, false, dexDisplayId)
                        remove2 != null -> remove2.invoke(wm, token, dexDisplayId)
                    }
                }
            }
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun checkUidPermission(permission: String, uid: Int): String = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "package") as? IBinder ?: return "ERR_NO_PM"
        val ipm = Class.forName("android.content.pm.IPackageManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder) ?: return "ERR_NO_IPM"
        val res = ipm.javaClass.getMethod("checkUidPermission", String::class.java, Int::class.javaPrimitiveType)
            .invoke(ipm, permission, uid) as Int
        if (res == 0) "GRANTED" else "DENIED($res)"
    }.getOrElse { "ERR(${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message})" }

    private fun resolveIWallpaperManager(): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "wallpaper") as? IBinder ?: return null
        Class.forName("android.app.IWallpaperManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
    }.getOrNull()

    private fun readDexWallpaperViaBinder(): String {
        val wm = resolveIWallpaperManager() ?: return "IWallpaperManager=null"
        val sb = StringBuilder()
        fun call(label: String, block: () -> Any?) {
            val value = runCatching { block() }.getOrElse { t ->
                val c = t.cause ?: t
                "ERR(${c.javaClass.simpleName}: ${c.message})"
            }
            sb.appendLine("$label=$value")
        }
        val whichDex = 9 // FLAG_SYSTEM (1) | SEM_FLAG_DEX (8)
        call("isDesktopMode()") { wm.javaClass.getMethod("isDesktopMode").invoke(wm) }
        call("isDesktopModeEnabled(9)") { wm.javaClass.getMethod("isDesktopModeEnabled", Int::class.javaPrimitiveType).invoke(wm, whichDex) }
        call("getDisplayId(9)") { wm.javaClass.getMethod("getDisplayId", Int::class.javaPrimitiveType).invoke(wm, whichDex) }
        call("isVideoWallpaper()") { wm.javaClass.getMethod("isVideoWallpaper").invoke(wm) }
        call("hasVideoWallpaper()") { wm.javaClass.getMethod("hasVideoWallpaper").invoke(wm) }
        call("semGetWallpaperType(9,0)") { wm.javaClass.getMethod("semGetWallpaperType", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, whichDex, 0) }
        call("semGetWallpaperComponent(9,0)") { wm.javaClass.getMethod("semGetWallpaperComponent", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, whichDex, 0) }
        call("getWallpaperInfoWithFlags(9,0)") { wm.javaClass.getMethod("getWallpaperInfoWithFlags", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, whichDex, 0) }
        call("getVideoFilePath(9)") { wm.javaClass.getMethod("getVideoFilePath", Int::class.javaPrimitiveType).invoke(wm, whichDex) }
        call("getVideoPackage(9)") { wm.javaClass.getMethod("getVideoPackage", Int::class.javaPrimitiveType).invoke(wm, whichDex) }
        call("getVideoFileName(9)") { wm.javaClass.getMethod("getVideoFileName", Int::class.javaPrimitiveType).invoke(wm, whichDex) }
        call("semGetUri(9)") { wm.javaClass.getMethod("semGetUri", Int::class.javaPrimitiveType, String::class.java).invoke(wm, whichDex, "com.android.shell") }
        return sb.toString().trimEnd()
    }

    private fun readProp(key: String): String = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")

    private fun runShell(cmd: Array<String>, maxLines: Int = 200, maxChars: Int = 16000): String = runCatching {
        val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        var lines = 0
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            while (lines < maxLines && out.length < maxChars) {
                val line = reader.readLine() ?: break
                out.appendLine(line)
                lines++
            }
        }
        proc.destroy()
        out.toString().trimEnd()
    }.getOrElse { "EXEC_ERROR: ${it.javaClass.simpleName}: ${it.message}" }

    companion object {
        internal fun extractGrantedPermissions(dumpsysPackage: String): Set<String> {
            val result = mutableSetOf<String>()
            var inSection = false
            var inOtherUser = false
            for (raw in dumpsysPackage.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("User ")) {
                    inOtherUser = !line.startsWith("User 0:")
                    inSection = false
                    continue
                }
                if (line.startsWith("Shared users:") || line.startsWith("Queries:")) {
                    inSection = false
                    inOtherUser = false
                    continue
                }
                if (line.startsWith("install permissions:") || line.startsWith("runtime permissions:")) {
                    inSection = !inOtherUser
                    continue
                }
                if (inSection && line.contains(": granted=true")) {
                    result.add(line.substringBefore(":").trim())
                }
            }
            return result
        }

        internal fun extractDexWallpaperSection(dumpsysWallpaper: String): String {
            val out = mutableListOf<String>()
            var capturing = false
            for (raw in dumpsysWallpaper.lineSequence()) {
                val trimmed = raw.trim()
                if (trimmed.startsWith("WallpaperDataManager (") || trimmed.startsWith("mLastDexWallpaper")) {
                    capturing = trimmed.contains("DEX", ignoreCase = true) || trimmed.contains("DESKTOP", ignoreCase = true)
                } else if (trimmed.startsWith("SemWallpaperManagerService end")) {
                    capturing = false
                }
                if (capturing) {
                    out.add(raw)
                    if (out.size >= 140) break
                }
            }
            return if (out.isEmpty()) "(no DEX WallpaperDataManager block matched)" else out.joinToString("\n")
        }

        internal fun filterInterestingLines(text: String, keywords: List<String>, maxLines: Int): String {
            val lowerKeys = keywords.map { it.lowercase() }
            return text.lineSequence()
                .map { it.trim() }
                .filter { line ->
                    val low = line.lowercase()
                    lowerKeys.any { low.contains(it) }
                }
                .take(maxLines)
                .joinToString("\n")
        }
    }
}
