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
        sb.appendLine("=== Shizuku UID 2000 Probe ===")
        sb.appendLine("uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT}")
        sb.appendLine("desktopmode=${SamsungDexSession.state()}")
        sb.appendLine("oneui=${readProp("ro.build.version.oneui")}")
        sb.appendLine("displayId.requested=$dexDisplayId")

        sb.appendLine("\n--- Shell permissions (wallpaper/window/surface) ---")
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
            "com.samsung.android.permission.SEM_WRITE_CAPTURED_URL",
        )
        val shellPkgDump = runShell(arrayOf("dumpsys", "package", "com.android.shell"), maxLines = 1500)
        val grantedSection = extractGrantedPermissions(shellPkgDump)
        for (perm in permsToCheck) {
            val granted = grantedSection.contains(perm)
            sb.appendLine("$perm=$granted")
        }

        sb.appendLine("\n--- System config bools ---")
        sb.appendLine("config_isLiveWallpaperSupportedInDesktopExperience=${readSystemBool("config_isLiveWallpaperSupportedInDesktopExperience")}")
        sb.appendLine("config_enableMultiDisplayWallpaper=${readSystemBool("config_enableMultiDisplayWallpaper")}")
        sb.appendLine("config_isDesktopExperienceSupported=${readSystemBool("config_isDesktopExperienceSupported")}")

        sb.appendLine("\n--- IWallpaperManager binder methods ---")
        sb.appendLine(inspectIWallpaperManager())

        sb.appendLine("\n--- cmd wallpaper help ---")
        sb.appendLine(runShell(arrayOf("cmd", "wallpaper", "help"), maxLines = 60, maxChars = 3000))

        sb.appendLine("\n--- dumpsys wallpaper (summary) ---")
        sb.appendLine(runShell(arrayOf("dumpsys", "wallpaper"), maxLines = 160, maxChars = 8000))

        sb.appendLine("\n--- dumpsys display (mDisplayId / desktop / layerStack) ---")
        val displayDump = runShell(arrayOf("dumpsys", "display"), maxLines = 1200, maxChars = 60000)
        sb.appendLine(filterInterestingLines(displayDump, listOf("mDisplayId=", "mLayerStack=", "mType=", "DisplayInfo{", "mOwnerPackageName=", "DESKTOP"), maxLines = 60))

        sb.appendLine("\n--- settings dex/wallpaper keys ---")
        for (ns in listOf("system", "secure", "global")) {
            val out = runShell(arrayOf("settings", "list", ns), maxLines = 1000, maxChars = 40000)
            val hits = filterInterestingLines(out, listOf("wallpaper", "dex", "desktop_mode", "multi_display"), maxLines = 30)
            if (hits.isNotBlank()) {
                sb.appendLine("[$ns]")
                sb.appendLine(hits)
            }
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

    private fun readProp(key: String): String = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")

    private fun readSystemBool(name: String): String = runCatching {
        val res = android.content.res.Resources.getSystem()
        val id = res.getIdentifier(name, "bool", "android")
        if (id == 0) "MISSING" else res.getBoolean(id).toString()
    }.getOrElse { "ERROR(${it.javaClass.simpleName})" }

    private fun inspectIWallpaperManager(): String = runCatching {
        val iface = Class.forName("android.app.IWallpaperManager")
        val methods = iface.declaredMethods
            .filter { !Modifier.isStatic(it.modifiers) }
            .map { m ->
                val params = m.parameterTypes.joinToString(",") { it.simpleName }
                "${m.name}($params)->${m.returnType.simpleName}"
            }
            .filter { sig ->
                val low = sig.lowercase()
                low.contains("component") || low.contains("dex") || low.contains("desktop") ||
                    low.contains("display") || low.contains("video") || low.contains("live") ||
                    low.contains("which") || low.contains("flag") || low.contains("mode") ||
                    low.contains("wallpaperinfo") || low.contains("sem") || low.contains("clear")
            }
            .sorted()
        if (methods.isEmpty()) "(none matched)" else methods.take(80).joinToString("\n")
    }.getOrElse { "ERROR: ${it.javaClass.simpleName}: ${it.message}" }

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
