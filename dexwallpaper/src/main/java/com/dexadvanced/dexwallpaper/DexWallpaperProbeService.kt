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
        sb.appendLine("=== Shizuku UID 2000 Probe (0.2.0-dev.3) ===")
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
        sb.appendLine("=== IWallpaperManager API Signatures & Layer Check (read-only) ===")
        sb.appendLine("dexDisplayId=$dexDisplayId")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()

        val filters = listOf("backup", "getWallpaper", "setWallpaper", "clearWallpaper", "setVideo", "semSetUri")
        sb.appendLine("\n[1] Matching IWallpaperManager methods:")
        runCatching {
            val iface = Class.forName("android.app.IWallpaperManager")
            iface.declaredMethods
                .filter { m -> filters.any { key -> m.name.contains(key, ignoreCase = true) } }
                .map { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}" }
                .sorted()
                .forEach { sb.appendLine(it) }
        }.onFailure {
            sb.appendLine("ERROR: ${it.javaClass.simpleName}: ${it.message}")
        }

        sb.appendLine("\n[2] Current phone (which=5) and DeX (which=9) state (unchanged):")
        appendWhich9AndPhoneCheck(sb, wm)
        appendWallpaperDiagnostics(sb, dexDisplayId, includeLogcat = true)
        return sb.toString()
    }

    override fun testLiveComponentOnDex(dexDisplayId: Int, componentFlat: String): String {
        val sb = StringBuilder()
        sb.appendLine("=== Live WallpaperService Test on DeX (which=9, displayId=$dexDisplayId) ===")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()
        val target = android.content.ComponentName.unflattenFromString(componentFlat)
            ?: return sb.appendLine("FAILED: invalid component '$componentFlat'").toString()

        val backupKey = backupDexWallpaper(sb, wm)
        val hasFileBackup = java.io.File(BACKUP_IMAGE_PATH).let { it.isFile && it.length() > 0L }
        sb.appendLine("backupKey=$backupKey hasFileBackup=$hasFileBackup")
        if (backupKey < 0 && !hasFileBackup) {
            sb.appendLine("backup=unavailable (restore will use clearWallpaper(which=9) or DeX Settings)")
        }

        runCatching {
            val desc = buildWallpaperDescription(target)
            val method = wm.javaClass.methods.firstOrNull {
                it.name == "setWallpaperComponentChecked" && it.parameterTypes.size == 5
            } ?: error("setWallpaperComponentChecked not found")
            method.invoke(wm, desc, "com.android.shell", 9, 0, null)
            sb.appendLine("CALL_OK: setWallpaperComponentChecked($componentFlat, which=9, userId=0)")
        }.onFailure { t ->
            val cause = t.cause ?: t
            sb.appendLine("CALL_ERROR: ${cause.javaClass.simpleName}: ${cause.message}")
        }

        Thread.sleep(1500)
        appendWhich9AndPhoneCheck(sb, wm)
        appendWallpaperDiagnostics(sb, dexDisplayId, includeLogcat = true)
        val wpDump = runShell(arrayOf("dumpsys", "wallpaper"), maxLines = 1200, maxChars = 80000)
        sb.appendLine("\n--- Post-test DEX WallpaperDataManager ---")
        sb.appendLine(extractDexWallpaperSection(wpDump))
        return sb.toString()
    }

    override fun testNativeVideoOnDex(dexDisplayId: Int, videoPath: String): String {
        val sb = StringBuilder()
        sb.appendLine("=== Samsung Native setVideoWallpaper Test on DeX (which=9, displayId=$dexDisplayId) ===")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()
        val src = java.io.File(videoPath)
        if (!src.isFile || src.length() <= 0L) {
            return sb.appendLine("FAILED: video file unreadable from UID 2000: $videoPath").toString()
        }

        val staged = java.io.File(STAGED_VIDEO_PATH)
        runCatching {
            src.copyTo(staged, overwrite = true)
            staged.setReadable(true, false)
            runShell(arrayOf("chmod", "644", staged.absolutePath), maxLines = 5, maxChars = 200)
        }.onFailure {
            return sb.appendLine("FAILED: stage copy error: ${it.javaClass.simpleName}: ${it.message}").toString()
        }

        val phoneBefore = readPhoneSummary(wm)
        sb.appendLine("phone.before=$phoneBefore")
        sb.appendLine("staged=${staged.absolutePath} (${staged.length()} bytes) orig=$videoPath")

        // Step 0: clear ONLY which=9 to static (type=0) so setVideoWallpaper is not blocked by an active live wallpaper.
        runCatching {
            val clear = wm.javaClass.methods.firstOrNull {
                it.name == "clearWallpaper" &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType
            } ?: error("clearWallpaper(String,int,int) not found")
            clear.invoke(wm, "com.android.shell", 9, 0)
            sb.appendLine("preClear(which=9,userId=0)=OK")
        }.onFailure { t ->
            val cause = t.cause ?: t
            sb.appendLine("preClear.err=${cause.javaClass.simpleName}: ${cause.message}")
        }
        Thread.sleep(600)
        appendWhich9AndPhoneCheck(sb, wm)
        if (readPhoneSummary(wm) != phoneBefore) {
            sb.appendLine("ABORTED: phone wallpaper changed after preClear(9)!")
            return sb.toString()
        }

        val method = wm.javaClass.methods.firstOrNull {
            it.name == "setVideoWallpaper" && it.parameterTypes.size == 8
        } ?: return sb.appendLine("FAILED: IWallpaperManager.setVideoWallpaper(8 args) not found").toString()

        data class VideoCall(
            val label: String,
            val path: String?,
            val pkg: String?,
            val fileName: String?,
            val callingPkg: String,
            val which: Int,
            val userId: Int,
            val flag: Boolean,
        )

        val attempts = listOf(
            VideoCall("A1(staged,shell,name,user=0,which=9,false)", staged.absolutePath, "com.android.shell", staged.name, "com.android.shell", 0, 9, false),
            VideoCall("A2(staged,null,null,user=0,which=9,false)", staged.absolutePath, null, null, "com.android.shell", 0, 9, false),
            VideoCall("A3(orig,null,null,user=0,which=9,false)", src.absolutePath, null, null, "com.android.shell", 0, 9, false),
            VideoCall("A4(staged,shell,name,user=0,which=9,true)", staged.absolutePath, "com.android.shell", staged.name, "com.android.shell", 0, 9, true),
        )

        var applied = false
        for (a in attempts) {
            val res = runCatching {
                method.invoke(wm, a.path, a.pkg, a.fileName, a.callingPkg, a.which, a.userId, a.flag, android.os.Bundle())
                "OK"
            }.getOrElse { t ->
                val cause = t.cause ?: t
                "ERR(${cause.javaClass.simpleName}: ${cause.message})"
            }
            Thread.sleep(900)
            val wpType = runCatching { wm.javaClass.getMethod("semGetWallpaperType", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, 9, 0) }.getOrNull()
            val vidPath = runCatching { wm.javaClass.getMethod("getVideoFilePath", Int::class.javaPrimitiveType).invoke(wm, 9) }.getOrNull()
            val isVid = runCatching { wm.javaClass.getMethod("isVideoWallpaper").invoke(wm) }.getOrNull()
            val hasVid = runCatching { wm.javaClass.getMethod("hasVideoWallpaper").invoke(wm) }.getOrNull()
            sb.appendLine("${a.label} -> $res | type(9)=$wpType videoPath(9)=$vidPath isVideo=$isVid hasVideo=$hasVid")

            if (readPhoneSummary(wm) != phoneBefore) {
                sb.appendLine("STOPPED: phone(which=5) changed unexpectedly!")
                break
            }
            if (wpType == 8 || !vidPath?.toString().isNullOrBlank() || isVid == true || hasVid == true) {
                applied = true
                sb.appendLine("DETECTED_VIDEO_STATE=true (stopping further attempts)")
                break
            }
        }

        // Also check wallpaper package/asset paths and SystemUI/Wallpaper logs to learn exact Samsung rejection reason.
        sb.appendLine("videoApplied=$applied")
        appendWhich9AndPhoneCheck(sb, wm)
        appendVideoStateCheck(sb, wm)
        appendWallpaperDiagnostics(sb, dexDisplayId, includeLogcat = true)
        val wpDump = runShell(arrayOf("dumpsys", "wallpaper"), maxLines = 1200, maxChars = 80000)
        sb.appendLine("\n--- Post-test DEX WallpaperDataManager ---")
        sb.appendLine(extractDexWallpaperSection(wpDump))
        return sb.toString()
    }

    override fun restoreDexWallpaper(backupKey: Int): String {
        val sb = StringBuilder()
        sb.appendLine("=== Restore DeX Wallpaper (which=9) ===")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()

        var restored = false
        var cleared = false
        val savedKey = if (backupKey > 0) backupKey else readSavedBackupKey()
        if (savedKey > 0) {
            runCatching {
                val m = wm.javaClass.methods.firstOrNull {
                    it.name.contains("RestoreBackup", ignoreCase = true) && it.parameterTypes.size == 2
                }
                if (m != null) {
                    val res = m.invoke(wm, savedKey, 0)
                    sb.appendLine("restoreBackup(key=$savedKey, user=0)=$res")
                    restored = (res as? Boolean) == true
                } else {
                    val m1 = wm.javaClass.methods.firstOrNull {
                        it.name.contains("RestoreBackup", ignoreCase = true) && it.parameterTypes.size == 1
                    }
                    if (m1 != null) {
                        val res = m1.invoke(wm, savedKey)
                        sb.appendLine("restoreBackup(key=$savedKey)=$res")
                        restored = (res as? Boolean) == true
                    } else {
                        sb.appendLine("restoreBackup method not found on IWallpaperManager")
                    }
                }
            }.onFailure {
                val c = it.cause ?: it
                sb.appendLine("restoreBackup.error=${c.javaClass.simpleName}: ${c.message}")
            }
        }

        if (!restored) {
            val file = java.io.File(BACKUP_IMAGE_PATH)
            if (file.isFile && file.length() > 0L) {
                runCatching {
                    val pfd = wm.javaClass.methods.firstOrNull {
                        it.name == "setWallpaper" &&
                            it.parameterTypes.size == 9 &&
                            it.parameterTypes[0] == String::class.java &&
                            it.parameterTypes[1] == String::class.java &&
                            it.parameterTypes[5] == Int::class.javaPrimitiveType &&
                            it.parameterTypes[7] == Int::class.javaPrimitiveType
                    }?.invoke(
                        wm, null, "com.android.shell", null, false, android.os.Bundle(),
                        9, null, 0, null,
                    ) as? android.os.ParcelFileDescriptor
                    if (pfd != null) {
                        android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
                            file.inputStream().use { input -> input.copyTo(out) }
                        }
                        restored = true
                        sb.appendLine("fallback.setWallpaper(which=9)=OK (${file.length()} bytes)")
                    } else {
                        sb.appendLine("fallback.setWallpaper(which=9)=null pfd (or signature mismatch)")
                    }
                }.onFailure {
                    val c = it.cause ?: it
                    sb.appendLine("fallback.error=${c.javaClass.simpleName}: ${c.message}")
                }
            } else {
                sb.appendLine("fallback.fileBackup=unavailable")
            }
        }

        if (!restored) {
            runCatching {
                val clear = wm.javaClass.methods.firstOrNull {
                    it.name == "clearWallpaper" &&
                        it.parameterTypes.size == 3 &&
                        it.parameterTypes[0] == String::class.java &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[2] == Int::class.javaPrimitiveType
                } ?: error("clearWallpaper(String,int,int) not found")
                clear.invoke(wm, "com.android.shell", 9, 0)
                cleared = true
                sb.appendLine("clearWallpaper(callingPkg=com.android.shell, which=9, userId=0)=OK")
            }.onFailure {
                val c = it.cause ?: it
                sb.appendLine("clearWallpaper.error=${c.javaClass.simpleName}: ${c.message}")
            }
        }

        runCatching { java.io.File(STAGED_VIDEO_PATH).delete() }
        Thread.sleep(600)
        appendWhich9AndPhoneCheck(sb, wm)
        sb.appendLine("restored=$restored cleared=$cleared")
        return sb.toString()
    }

    override fun applyActiveVideo(dexDisplayId: Int, stagingPath: String, forceReapply: Boolean): String {
        if (dexDisplayId <= 0) return "ERROR:NO_DEX_DISPLAY"
        val wm = resolveIWallpaperManager() ?: return "ERROR:NO_WALLPAPER_MANAGER"
        val phoneBefore = readPhoneSummary(wm)

        val activeFile = java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH)
        val tmpFile = java.io.File(WallpaperLogic.ACTIVE_VIDEO_TMP_PATH)
        val hasNewStaging = stagingPath.isNotBlank()

        if (hasNewStaging) {
            val src = java.io.File(stagingPath)
            if (!src.isFile || src.length() <= 0L) {
                return "ERROR:STAGING_UNREADABLE:$stagingPath"
            }
            val copyErr = runCatching {
                src.copyTo(tmpFile, overwrite = true)
                tmpFile.setReadable(true, false)
                runShell(arrayOf("chmod", "644", tmpFile.absolutePath), maxLines = 5, maxChars = 200)
                if (!tmpFile.renameTo(activeFile)) {
                    activeFile.delete()
                    check(tmpFile.renameTo(activeFile)) { "renameTo failed" }
                }
                activeFile.setReadable(true, false)
                runShell(arrayOf("chmod", "644", activeFile.absolutePath), maxLines = 5, maxChars = 200)
            }.exceptionOrNull()
            if (copyErr != null) {
                runCatching { tmpFile.delete() }
                return "ERROR:STAGE_COPY:${copyErr.javaClass.simpleName}:${copyErr.message}"
            }
        } else if (!activeFile.isFile || activeFile.length() <= 0L) {
            return "ERROR:ACTIVE_FILE_MISSING"
        }

        val currentType = runCatching {
            wm.javaClass.getMethod("semGetWallpaperType", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, 9, 0) as? Int
        }.getOrNull()
        val currentPath = runCatching {
            wm.javaClass.getMethod("getVideoFilePath", Int::class.javaPrimitiveType)
                .invoke(wm, 9) as? String
        }.getOrNull()
        if (!forceReapply && !hasNewStaging && currentType == 8 && currentPath == activeFile.absolutePath) {
            return "OK:ALREADY_ACTIVE|size=${activeFile.length()}|type=$currentType"
        }

        val clearMethod = wm.javaClass.methods.firstOrNull {
            it.name == "clearWallpaper" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                it.parameterTypes[2] == Int::class.javaPrimitiveType
        } ?: return "ERROR:NO_CLEAR_METHOD"

        val setVideoMethod = wm.javaClass.methods.firstOrNull {
            it.name == "setVideoWallpaper" && it.parameterTypes.size == 8
        } ?: return "ERROR:NO_SET_VIDEO_METHOD"

        runCatching { clearMethod.invoke(wm, "com.android.shell", 9, 0) }
            .onFailure {
                val c = it.cause ?: it
                return "ERROR:PRECLEAR:${c.javaClass.simpleName}:${c.message}"
            }
        Thread.sleep(450)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_PRECLEAR"
        }

        val setErr = runCatching {
            setVideoMethod.invoke(
                wm,
                activeFile.absolutePath,
                "com.android.shell",
                activeFile.name,
                "com.android.shell",
                0, // userId = 0
                9, // which = FLAG_SYSTEM (1) | SEM_FLAG_DEX (8)
                false, // isPreloaded
                android.os.Bundle(),
            )
        }.exceptionOrNull()
        if (setErr != null) {
            val c = setErr.cause ?: setErr
            return "ERROR:SET_VIDEO:${c.javaClass.simpleName}:${c.message}"
        }

        Thread.sleep(800)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_APPLY"
        }
        runCatching { java.io.File(WallpaperLogic.LEGACY_POC_VIDEO_PATH).delete() }

        val afterType = runCatching {
            wm.javaClass.getMethod("semGetWallpaperType", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, 9, 0) as? Int
        }.getOrNull() ?: -1
        val afterPath = runCatching {
            wm.javaClass.getMethod("getVideoFilePath", Int::class.javaPrimitiveType)
                .invoke(wm, 9) as? String
        }.getOrNull()
        val hasVideo = runCatching {
            wm.javaClass.getMethod("hasVideoWallpaper").invoke(wm) as? Boolean
        }.getOrNull() ?: false

        return if (afterType == 8 || !afterPath.isNullOrBlank() || hasVideo) {
            "OK:APPLIED|size=${activeFile.length()}|type=$afterType|path=$afterPath"
        } else {
            "ERROR:NOT_APPLIED|type=$afterType|path=$afterPath|hasVideo=$hasVideo"
        }
    }

    override fun clearActiveVideo(onlyIfOwned: Boolean): String {
        val wm = resolveIWallpaperManager() ?: return "ERROR:NO_WALLPAPER_MANAGER"
        val phoneBefore = readPhoneSummary(wm)

        val currentType = runCatching {
            wm.javaClass.getMethod("semGetWallpaperType", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, 9, 0) as? Int
        }.getOrNull() ?: -1
        val currentPath = runCatching {
            wm.javaClass.getMethod("getVideoFilePath", Int::class.javaPrimitiveType)
                .invoke(wm, 9) as? String
        }.getOrNull()

        if (onlyIfOwned) {
            if (!currentPath.isNullOrBlank() && !WallpaperLogic.isManagedVideoPath(currentPath)) {
                cleanupStagedFiles()
                return "OK:SKIPPED_NOT_OWNED|type=$currentType|path=$currentPath"
            }
            if (currentPath.isNullOrBlank() && currentType != 8) {
                cleanupStagedFiles()
                return "OK:SKIPPED_NOT_VIDEO|type=$currentType"
            }
        }

        val clearMethod = wm.javaClass.methods.firstOrNull {
            it.name == "clearWallpaper" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                it.parameterTypes[2] == Int::class.javaPrimitiveType
        } ?: return "ERROR:NO_CLEAR_METHOD"

        val clearErr = runCatching { clearMethod.invoke(wm, "com.android.shell", 9, 0) }.exceptionOrNull()
        cleanupStagedFiles()
        if (clearErr != null) {
            val c = clearErr.cause ?: clearErr
            return "ERROR:CLEAR:${c.javaClass.simpleName}:${c.message}"
        }
        Thread.sleep(500)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_CLEAR"
        }
        val afterType = runCatching {
            wm.javaClass.getMethod("semGetWallpaperType", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, 9, 0) as? Int
        }.getOrNull() ?: -1
        return "OK:CLEARED|type=$afterType"
    }

    override fun readActiveVideoState(): String {
        val wm = resolveIWallpaperManager() ?: return "ERROR:NO_WALLPAPER_MANAGER"
        val dexType = runCatching {
            wm.javaClass.getMethod("semGetWallpaperType", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, 9, 0) as? Int
        }.getOrNull() ?: -1
        val videoPath = runCatching {
            wm.javaClass.getMethod("getVideoFilePath", Int::class.javaPrimitiveType)
                .invoke(wm, 9) as? String
        }.getOrNull().orEmpty()
        val staged = java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH)
        val phone = readPhoneSummary(wm)
        return "dexType=$dexType|videoPath=$videoPath|stagedExists=${staged.isFile}|stagedSize=${if (staged.isFile) staged.length() else 0L}|phone=$phone"
    }

    private fun cleanupStagedFiles() {
        runCatching { java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH).delete() }
        runCatching { java.io.File(WallpaperLogic.ACTIVE_VIDEO_TMP_PATH).delete() }
        runCatching { java.io.File(WallpaperLogic.LEGACY_POC_VIDEO_PATH).delete() }
    }

    private fun buildWallpaperDescription(component: android.content.ComponentName): Any {
        val descBuilderCls = Class.forName("android.app.wallpaper.WallpaperDescription\$Builder")
        val builder = descBuilderCls.getDeclaredConstructor().newInstance()
        descBuilderCls.getMethod("setComponent", android.content.ComponentName::class.java).invoke(builder, component)
        return descBuilderCls.getMethod("build").invoke(builder)!!
    }

    private fun backupDexWallpaper(sb: StringBuilder, wm: Any): Int {
        var key = -1
        runCatching {
            val m = wm.javaClass.methods.firstOrNull {
                it.name.contains("MakeBackup", ignoreCase = true) && it.parameterTypes.size == 2
            }
            val m1 = wm.javaClass.methods.firstOrNull {
                it.name.contains("MakeBackup", ignoreCase = true) && it.parameterTypes.size == 1
            }
            val res = when {
                m != null -> m.invoke(wm, 9, 0)
                m1 != null -> m1.invoke(wm, 9)
                else -> null
            }
            if (res is Int && res > 0) {
                key = res
                runCatching { java.io.File(BACKUP_KEY_PATH).writeText(res.toString()) }
            }
            sb.appendLine("makeBackup(9)=$res")
        }.onFailure {
            val c = it.cause ?: it
            sb.appendLine("makeBackup.error=${c.javaClass.simpleName}: ${c.message}")
        }

        // Probe exact getWallpaper* signatures on IWallpaperManager and attempt raw backup only on known arg orders.
        runCatching {
            val iface = Class.forName("android.app.IWallpaperManager")
            val getters = iface.declaredMethods
                .filter { it.name.startsWith("getWallpaper", ignoreCase = false) && !it.name.contains("Info") && !it.name.contains("Id") && !it.name.contains("Colors") && !it.name.contains("Component") && !it.name.contains("File") && !it.name.contains("Height") && !it.name.contains("Width") && !it.name.contains("Min") && !it.name.contains("Dimensions") }
                .sortedBy { it.name }
            sb.appendLine("getWallpaper.sigs=${getters.joinToString("; ") { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})->${it.returnType.simpleName}" }}")

            val dest = java.io.File(BACKUP_IMAGE_PATH)
            var saved = false
            for (g in getters) {
                if (saved || g.returnType != android.os.ParcelFileDescriptor::class.java) continue
                val pts = g.parameterTypes
                val pfd = when {
                    g.name == "getWallpaperWithFeature" &&
                        pts.size == 6 &&
                        pts[0] == String::class.java &&
                        pts[1] == String::class.java &&
                        pts[3] == Int::class.javaPrimitiveType &&
                        pts[4] == android.os.Bundle::class.java &&
                        pts[5] == Int::class.javaPrimitiveType ->
                        runCatching { g.invoke(wm, "com.android.shell", null, null, 9, android.os.Bundle(), 0) as? android.os.ParcelFileDescriptor }
                            .onFailure { sb.appendLine("fileBackup(${g.name}/6).err=${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}") }
                            .getOrNull()
                    g.name == "getWallpaperWithFeature" &&
                        pts.size == 7 &&
                        pts[0] == String::class.java &&
                        pts[1] == String::class.java &&
                        pts[3] == Int::class.javaPrimitiveType &&
                        pts[4] == android.os.Bundle::class.java &&
                        pts[5] == Int::class.javaPrimitiveType &&
                        pts[6] == Boolean::class.javaPrimitiveType ->
                        runCatching { g.invoke(wm, "com.android.shell", null, null, 9, android.os.Bundle(), 0, true) as? android.os.ParcelFileDescriptor }
                            .onFailure { sb.appendLine("fileBackup(${g.name}/7).err=${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}") }
                            .getOrNull()
                    g.name == "getWallpaper" &&
                        pts.size == 5 &&
                        pts[0] == String::class.java &&
                        pts[2] == Int::class.javaPrimitiveType &&
                        pts[3] == android.os.Bundle::class.java &&
                        pts[4] == Int::class.javaPrimitiveType ->
                        runCatching { g.invoke(wm, "com.android.shell", null, 9, android.os.Bundle(), 0) as? android.os.ParcelFileDescriptor }
                            .onFailure { sb.appendLine("fileBackup(${g.name}/5).err=${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}") }
                            .getOrNull()
                    else -> null
                }
                if (pfd != null) {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        dest.outputStream().use { out -> input.copyTo(out) }
                    }
                    sb.appendLine("fileBackup(${g.name}/${pts.size})=${dest.length()} bytes")
                    saved = dest.length() > 0L
                }
            }
            if (!saved) {
                sb.appendLine("fileBackup=unavailable")
            }
        }.onFailure {
            val c = it.cause ?: it
            sb.appendLine("fileBackup.error=${c.javaClass.simpleName}: ${c.message}")
        }
        return key
    }

    private fun readSavedBackupKey(): Int = runCatching {
        java.io.File(BACKUP_KEY_PATH).takeIf { it.isFile }?.readText()?.trim()?.toInt() ?: -1
    }.getOrDefault(-1)

    private fun appendWhich9AndPhoneCheck(sb: StringBuilder, wm: Any) {
        val getType = wm.javaClass.methods.firstOrNull { it.name == "semGetWallpaperType" && it.parameterTypes.size == 2 }
        val getComp = wm.javaClass.methods.firstOrNull { it.name == "semGetWallpaperComponent" && it.parameterTypes.size == 2 }
        val getVid = wm.javaClass.methods.firstOrNull { it.name == "getVideoFilePath" && it.parameterTypes.size == 1 }
        val getInfo = wm.javaClass.methods.firstOrNull { it.name == "getWallpaperInfoWithFlags" && it.parameterTypes.size == 2 }
        runCatching { sb.appendLine("phone(which=5) type=${getType?.invoke(wm, 5, 0)} comp=${getComp?.invoke(wm, 5, 0)}") }
        runCatching { sb.appendLine("dex(which=9) type=${getType?.invoke(wm, 9, 0)} comp=${getComp?.invoke(wm, 9, 0)} info=${getInfo?.invoke(wm, 9, 0)} video=${getVid?.invoke(wm, 9)}") }
    }

    private fun appendVideoStateCheck(sb: StringBuilder, wm: Any) {
        runCatching { sb.appendLine("isVideoWallpaper()=${wm.javaClass.getMethod("isVideoWallpaper").invoke(wm)}") }
        runCatching { sb.appendLine("hasVideoWallpaper()=${wm.javaClass.getMethod("hasVideoWallpaper").invoke(wm)}") }
        runCatching { sb.appendLine("getVideoFilePath(9)=${wm.javaClass.getMethod("getVideoFilePath", Int::class.javaPrimitiveType).invoke(wm, 9)}") }
        runCatching { sb.appendLine("getVideoPackage(9)=${wm.javaClass.getMethod("getVideoPackage", Int::class.javaPrimitiveType).invoke(wm, 9)}") }
        runCatching { sb.appendLine("getVideoFileName(9)=${wm.javaClass.getMethod("getVideoFileName", Int::class.javaPrimitiveType).invoke(wm, 9)}") }
    }

    private fun readPhoneSummary(wm: Any): String {
        val getType = wm.javaClass.methods.firstOrNull { it.name == "semGetWallpaperType" && it.parameterTypes.size == 2 }
        val getComp = wm.javaClass.methods.firstOrNull { it.name == "semGetWallpaperComponent" && it.parameterTypes.size == 2 }
        return runCatching {
            "type=${getType?.invoke(wm, 5, 0)} comp=${getComp?.invoke(wm, 5, 0)}"
        }.getOrElse { "ERR(${it.javaClass.simpleName})" }
    }

    private fun appendWallpaperDiagnostics(sb: StringBuilder, dexDisplayId: Int, includeLogcat: Boolean) {
        sb.appendLine("\n--- WindowManager wallpaper layers (displayId=$dexDisplayId) ---")
        val winDump = runShell(arrayOf("dumpsys", "window", "windows"), maxLines = 4500, maxChars = 220000)
        val winHits = filterInterestingLines(
            winDump,
            listOf("wallpaper", "aiwallpaper", "infinitywallpaper", "mWallpaperToken", "displayId=$dexDisplayId", "mDisplayId=$dexDisplayId"),
            maxLines = 45,
        )
        sb.appendLine(winHits.ifBlank { "(no matching lines)" })

        sb.appendLine("\n--- SurfaceFlinger --list (wallpaper/video layers) ---")
        val sfDump = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000)
        val sfHits = filterInterestingLines(
            sfDump,
            listOf("wallpaper", "aiwallpaper", "infinity", "video"),
            maxLines = 35,
        )
        sb.appendLine(sfHits.ifBlank { "(no matching layers)" })

        if (includeLogcat) {
            sb.appendLine("\n--- logcat (main,system tail 400, wallpaper/video/avc) ---")
            val lc = runShell(arrayOf("logcat", "-d", "-b", "main,system", "-v", "time", "-t", "400"), maxLines = 450, maxChars = 90000)
            val lcHits = filterInterestingLines(
                lc,
                listOf("wallpaper", "semwallpaper", "setvideo", "imagewallpaper", "videowallpaper", "mediaplayer", "exoplayer", "dexwp", "avc:"),
                maxLines = 80,
            )
            sb.appendLine(lcHits.ifBlank { "(no matching logcat lines)" })
        }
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
        const val BACKUP_KEY_PATH = "/data/local/tmp/dexwp_backup_key"
        const val BACKUP_IMAGE_PATH = "/data/local/tmp/dexwp_orig_backup.bin"
        const val STAGED_VIDEO_PATH = "/data/local/tmp/dexwp_poc.mp4"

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
