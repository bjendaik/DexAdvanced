package com.dexadvanced.workspace

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Discovers installed launchable apps and caches real app icons cleanly.
 * Uses Shizuku UID 2000 when connected for full device visibility without altering Base permissions,
 * and falls back gracefully to app-local PackageManager when Shizuku is disconnected.
 */
object WorkspaceAppCatalog {
    private const val ICON_CACHE_DIR = "workspace_icons"
    private const val ICON_SIZE_PX = 72

    private val memoryIcons = object : LruCache<String, Bitmap>(96) {}

    data class CatalogResult(
        val apps: List<InstalledAppInfo>,
        val completeViaShizuku: Boolean,
    )

    suspend fun loadLaunchableApps(context: Context): CatalogResult = withContext(Dispatchers.IO) {
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            val viaShell = WorkspaceClient.listLaunchableApps(context)
            if (viaShell != null) {
                return@withContext CatalogResult(apps = viaShell, completeViaShizuku = true)
            }
        }
        val local = queryLocalLaunchableApps(context)
        CatalogResult(apps = local, completeViaShizuku = false)
    }

    fun checkInstallStatuses(
        apps: List<WorkspaceAppEntry>,
        installedCatalog: List<InstalledAppInfo>,
        catalogComplete: Boolean,
        context: Context,
    ): Map<String, AppInstallStatus> {
        if (apps.isEmpty()) return emptyMap()
        val installedByComponent = installedCatalog.mapTo(HashSet()) { it.componentKey }
        val installedByPkg = installedCatalog.mapTo(HashSet()) { it.packageName }
        val pm = context.packageManager

        return apps.associate { entry ->
            val status = when {
                entry.componentKey in installedByComponent || entry.packageName in installedByPkg ->
                    AppInstallStatus.INSTALLED
                isLocallyVisibleInstalled(pm, entry) ->
                    AppInstallStatus.INSTALLED
                catalogComplete ->
                    AppInstallStatus.UNINSTALLED
                else ->
                    AppInstallStatus.UNVERIFIED
            }
            entry.componentKey to status
        }
    }

    fun cachedIcon(componentKey: String): Bitmap? = memoryIcons.get(componentKey)

    suspend fun loadIcon(context: Context, packageName: String, className: String): Bitmap? {
        val key = "$packageName/$className"
        memoryIcons.get(key)?.let { return it }

        return withContext(Dispatchers.IO) {
            memoryIcons.get(key)?.let { return@withContext it }

            // 1. Try local PackageManager first (zero IPC if package is visible).
            val localBitmap = loadLocalIconBitmap(context.packageManager, packageName, className)
            if (localBitmap != null) {
                memoryIcons.put(key, localBitmap)
                return@withContext localBitmap
            }

            // 2. Check module disk cache.
            val cacheFile = iconDiskFile(context, key)
            if (cacheFile.isFile) {
                val decoded = runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
                if (decoded != null) {
                    memoryIcons.put(key, decoded)
                    return@withContext decoded
                }
            }

            // 3. Load via Shizuku UID 2000 when connected and persist to cache.
            if (ShizukuAccess.status() == ShizukuStatus.READY) {
                val bytes = WorkspaceClient.loadAppIconPng(context, packageName, className, ICON_SIZE_PX)
                if (bytes != null && bytes.isNotEmpty()) {
                    val decoded = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    if (decoded != null) {
                        memoryIcons.put(key, decoded)
                        runCatching {
                            cacheFile.parentFile?.mkdirs()
                            cacheFile.writeBytes(bytes)
                        }
                        return@withContext decoded
                    }
                }
            }
            null
        }
    }

    private fun queryLocalLaunchableApps(context: Context): List<InstalledAppInfo> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        }.getOrDefault(emptyList())

        val seen = HashSet<String>()
        return resolved.mapNotNull { ri ->
            val ai = ri.activityInfo ?: return@mapNotNull null
            if (!ai.enabled || !ai.exported) return@mapNotNull null
            val pkg = ai.packageName ?: return@mapNotNull null
            val cls = ai.name ?: return@mapNotNull null
            if (pkg == "com.dexadvanced.app") return@mapNotNull null
            if (!seen.add("$pkg/$cls")) return@mapNotNull null
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: pkg
            InstalledAppInfo(packageName = pkg, className = cls, label = label)
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    private fun isLocallyVisibleInstalled(pm: PackageManager, entry: WorkspaceAppEntry): Boolean {
        return runCatching {
            pm.getActivityInfo(ComponentName(entry.packageName, entry.className), 0)
            true
        }.getOrElse {
            runCatching {
                pm.getPackageInfo(entry.packageName, 0)
                true
            }.getOrDefault(false)
        }
    }

    private fun loadLocalIconBitmap(pm: PackageManager, packageName: String, className: String): Bitmap? {
        val drawable: Drawable = runCatching {
            pm.getActivityIcon(ComponentName(packageName, className))
        }.getOrElse {
            runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
        } ?: return null
        return drawableToBitmap(drawable, ICON_SIZE_PX)
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null &&
            drawable.bitmap.width == sizePx && drawable.bitmap.height == sizePx
        ) {
            return drawable.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }

    private fun iconDiskFile(context: Context, key: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            .take(24)
        return File(File(context.applicationContext.cacheDir, ICON_CACHE_DIR), "$hash.png")
    }
}
