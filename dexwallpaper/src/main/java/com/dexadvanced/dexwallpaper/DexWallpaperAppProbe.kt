package com.dexadvanced.dexwallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.service.wallpaper.WallpaperService
import android.view.Display
import com.dexadvanced.phonemirror.DexDisplayClassifier
import com.dexadvanced.shizuku.SamsungDexSession
import com.dexadvanced.shizuku.ShizukuAccess
import java.lang.reflect.Modifier

/** Read-only app-context probe for Samsung DeX live wallpaper capabilities. */
object DexWallpaperAppProbe {
    data class DisplaySnapshot(
        val displayId: Int,
        val name: String,
        val type: Int,
        val state: Int,
        val width: Int,
        val height: Int,
        val refreshRate: Float,
        val flags: Int,
        val priority: Int,
    )

    fun listDisplays(context: Context): List<DisplaySnapshot> {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return emptyList()
        val defaultLayer = readLayerStack(dm.getDisplay(Display.DEFAULT_DISPLAY))
        return dm.displays.map { d ->
            val mode = d.mode
            val type = readDisplayInt(d, "getType", -1)
            val owner = readDisplayString(d, "getOwnerPackageName")
            val layer = readLayerStack(d)
            DisplaySnapshot(
                displayId = d.displayId,
                name = d.name ?: "",
                type = type,
                state = d.state,
                width = mode?.physicalWidth ?: 0,
                height = mode?.physicalHeight ?: 0,
                refreshRate = mode?.refreshRate ?: d.refreshRate,
                flags = d.flags,
                priority = DexDisplayClassifier.priorityFor(
                    displayId = d.displayId,
                    ownMirrorDisplayId = -1,
                    type = type,
                    state = d.state,
                    name = d.name ?: "",
                    ownerPackageName = owner,
                    layerStack = layer,
                    defaultLayerStack = defaultLayer,
                ),
            )
        }
    }

    fun activeDexDisplay(context: Context): DisplaySnapshot? =
        listDisplays(context)
            .filter { it.priority > 0 }
            .maxByOrNull { it.priority }

    fun buildAppReport(context: Context, dexDisplayId: Int): String {
        val sb = StringBuilder()
        sb.appendLine("=== DeX Live Wallpaper POC Report ===")
        sb.appendLine("module=dexwallpaper version=0.2.0-dev.11")
        sb.appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} display=${Build.DISPLAY}")
        sb.appendLine("oneui=${readProp("ro.build.version.oneui")}")
        sb.appendLine("shizuku=${ShizukuAccess.status()}")
        sb.appendLine("desktopmode.app=${SamsungDexSession.state()}")
        sb.appendLine("config_isLiveWallpaperSupportedInDesktopExperience=${readSystemBool("config_isLiveWallpaperSupportedInDesktopExperience")}")

        sb.appendLine("\n--- Displays ---")
        val displays = listDisplays(context)
        for (d in displays) {
            sb.appendLine(
                "id=${d.displayId} name='${d.name}' type=${d.type} state=${d.state} " +
                    "${d.width}x${d.height}@${"%.1f".format(d.refreshRate)} flags=0x${d.flags.toString(16)} dexPriority=${d.priority}"
            )
        }

        sb.appendLine("\n--- Split WallpaperService registration ---")
        val expected = ComponentName(context.packageName, DexLiveWallpaperService::class.java.name)
        val matches = context.packageManager.queryIntentServices(
            Intent(WallpaperService.SERVICE_INTERFACE),
            PackageManager.GET_META_DATA,
        )
        val found = matches.firstOrNull {
            it.serviceInfo.packageName == expected.packageName && it.serviceInfo.name == expected.className
        }
        sb.appendLine("registered=${found != null} permission=${found?.serviceInfo?.permission} exported=${found?.serviceInfo?.exported}")
        if (found == null) {
            sb.appendLine("note=WallpaperService omitted from split manifest in add-module POC because android:resource=@xml/... must live in Base APK (Base 0.4.35 kept immutable).")
        } else {
            runCatching {
                val info = android.app.WallpaperInfo(context, found)
                sb.appendLine("supportsMultipleDisplays=${readWallpaperSupportsMulti(info)}")
            }.onFailure {
                sb.appendLine("wallpaperInfo.error=${it.javaClass.simpleName}: ${it.message}")
            }
        }

        sb.appendLine("\n--- WallpaperManager (default vs DisplayContext) ---")
        appendWallpaperState(sb, "default", WallpaperManager.getInstance(context))
        if (dexDisplayId > 0) {
            val dm = context.getSystemService(DisplayManager::class.java)
            val dexDisplay = dm?.getDisplay(dexDisplayId)
            if (dexDisplay != null) {
                runCatching {
                    val dCtx = context.createDisplayContext(dexDisplay)
                    val dwm = WallpaperManager.getInstance(dCtx)
                    appendWallpaperState(sb, "display#$dexDisplayId", dwm)
                }.onFailure {
                    sb.appendLine("display#$dexDisplayId.error=${it.javaClass.simpleName}: ${it.message}")
                }
            }
        }

        sb.appendLine("\n--- WallpaperManager flags/methods (dex/desktop/component/sem/multi) ---")
        sb.appendLine(inspectWallpaperManagerApi())
        return sb.toString()
    }

    private fun appendWallpaperState(sb: StringBuilder, label: String, wm: WallpaperManager) {
        sb.appendLine("[$label] supported=${wm.isWallpaperSupported} setAllowed=${wm.isSetWallpaperAllowed}")
        runCatching {
            val info = wm.wallpaperInfo
            sb.appendLine("[$label] currentLive=${info?.component}")
        }.onFailure {
            sb.appendLine("[$label] currentLive.error=${it.javaClass.simpleName}")
        }
        for (which in listOf(
            WallpaperManager.FLAG_SYSTEM,
            WallpaperManager.FLAG_LOCK,
            4,
            8,
            16,
            32,
            WallpaperManager.FLAG_SYSTEM or 8,
        )) {
            val id = runCatching { wm.getWallpaperId(which) }.getOrElse { -999 }
            sb.appendLine("[$label] wallpaperId(which=$which)=$id")
        }
    }

    private fun inspectWallpaperManagerApi(): String = runCatching {
        val cls = WallpaperManager::class.java
        val fields = cls.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers) }
            .filter { f ->
                val low = f.name.lowercase()
                low.contains("flag") || low.contains("mode") || low.contains("dex") ||
                    low.contains("desktop") || low.contains("sub") || low.contains("display")
            }
            .sortedBy { it.name }
            .map { f ->
                val value = runCatching { f.get(null) }.getOrDefault("?")
                "FIELD ${f.name}=$value"
            }
        val methods = cls.declaredMethods
            .filter { m ->
                val low = m.name.lowercase()
                low.contains("dex") || low.contains("desktop") || low.contains("component") ||
                    low.contains("sem") || low.contains("multi") || low.contains("display") ||
                    low.contains("video") || low.contains("live")
            }
            .sortedBy { it.name }
            .map { m ->
                val params = m.parameterTypes.joinToString(",") { it.simpleName }
                "METHOD ${m.name}($params)->${m.returnType.simpleName}"
            }
        (fields + methods).take(80).joinToString("\n").ifBlank { "(none matched)" }
    }.getOrElse { "ERROR: ${it.javaClass.simpleName}: ${it.message}" }

    private fun readWallpaperSupportsMulti(info: android.app.WallpaperInfo): String = runCatching {
        info.javaClass.getMethod("supportsMultipleDisplays").invoke(info).toString()
    }.getOrElse { "UNKNOWN(${it.javaClass.simpleName})" }

    private fun readProp(key: String): String = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")

    private fun readSystemBool(name: String): String = runCatching {
        val res = android.content.res.Resources.getSystem()
        val id = res.getIdentifier(name, "bool", "android")
        if (id == 0) "MISSING" else res.getBoolean(id).toString()
    }.getOrElse { "ERROR(${it.javaClass.simpleName})" }

    private fun readLayerStack(display: Display?): Int = runCatching {
        if (display == null) -1 else display.javaClass.getMethod("getLayerStack").invoke(display) as Int
    }.getOrDefault(-1)

    private fun readDisplayInt(display: Display, method: String, fallback: Int): Int = runCatching {
        display.javaClass.getMethod(method).invoke(display) as Int
    }.getOrDefault(fallback)

    private fun readDisplayString(display: Display, method: String): String = runCatching {
        display.javaClass.getMethod(method).invoke(display) as? String ?: ""
    }.getOrDefault("")
}
