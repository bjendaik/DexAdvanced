package com.dexadvanced.taskmanager

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Binder
import android.os.Build
import android.os.Process
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Dedicated Shizuku ADB shell (UID 2000) UserService for Task Manager.
 *
 * Security & safety invariants:
 * - Verifies Process.myUid() == 2000 and caller UID matches owner app UID on every IPC.
 * - Uses only fixed, explicit ProcessBuilder argv commands (never `sh -c`, never arbitrary commands).
 * - Never runs killall, pkill, kill <pid>, pm clear, pm disable, or pm uninstall.
 * - Enforces full critical-app, self, Shizuku, launcher, Samsung DeX, persistent, shared-UID,
 *   and multi-user verification checks INSIDE forceStopPackage before invoking `am force-stop --user`.
 */
class TaskManagerUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : ITaskManagerService.Stub() {

    private val ownerUid: Int = context?.applicationInfo?.uid ?: -1
    private val stateLock = Any()

    private var prevTotalStat: ProcStatTicks? = null
    private var prevTotalStatTimeMs: Long = 0L
    private var prevPidStats: Map<Int, ProcessStatSample> = emptyMap()
    private var cachedInstalledApps: List<InstalledAppDescriptor> = emptyList()
    private var cachedUsers: List<AndroidUserInfo> = emptyList()
    private var cachedLaunchers: Set<String> = emptySet()
    private var lastInventoryTimeMs: Long = 0L
    private var supportsUserFlagCache: Boolean? = null

    private fun enforceCaller() {
        val myUid = Process.myUid()
        val callerUid = Binder.getCallingUid()
        if (myUid != 2000) {
            throw SecurityException("TaskManagerUserService requires Shizuku shell UID 2000 (actual=$myUid)")
        }
        if (ownerUid > 0 && callerUid != ownerUid && callerUid != 2000) {
            throw SecurityException("Unauthorized caller UID $callerUid")
        }
    }

    private inline fun <T> withShellIdentity(block: () -> T): T {
        enforceCaller()
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun shellContext(): Context? {
        val base = context ?: return null
        return runCatching { base.createPackageContext("com.android.shell", 0) }.getOrDefault(base)
    }

    override fun probeCapabilities(): String = withShellIdentity {
        val procStatReadable = readProcFile("/proc/stat")?.let { TaskManagerParsers.parseProcStatTotal(it) != null } ?: false
        val procMeminfoReadable = readProcFile("/proc/meminfo")?.let { TaskManagerParsers.parseProcMeminfo(it) != null } ?: false
        val selfPidStatReadable = readProcFile("/proc/${Process.myPid()}/stat")
            ?.let { TaskManagerParsers.parseProcPidStat(Process.myPid(), it) != null } ?: false
        val cpuinfoRes = runShell(4, 256 * 1024, "/system/bin/dumpsys", "cpuinfo")
        val dumpsysCpuinfoReadable = cpuinfoRes.exitCode == 0 && cpuinfoRes.output.contains("TOTAL", ignoreCase = true)
        val psRes = runShell(4, 512 * 1024, "/system/bin/ps", "-A", "-o", "PID,PPID,UID,RSS,VSZ,S,ARGS")
        val psReadable = psRes.exitCode == 0 && TaskManagerParsers.parsePsOutput(psRes.output).isNotEmpty()
        val memRes = runShell(5, 512 * 1024, "/system/bin/dumpsys", "meminfo")
        val dumpsysMeminfoReadable = memRes.exitCode == 0 &&
            TaskManagerParsers.parseDumpsysMeminfoPss(memRes.output).let {
                it.pssBytesByPid.isNotEmpty() || it.pssBytesByProcessName.isNotEmpty()
            }
        val bsRes = runShell(6, 512 * 1024, "/system/bin/dumpsys", "batterystats", "--checkin")
        val dumpsysBatteryStatsReadable = bsRes.exitCode == 0 && bsRes.output.contains(",bt,")
        val users = readUsers()
        val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

        JSONObject().apply {
            put("ok", true)
            put("shellUid", Process.myUid())
            put("androidSdk", Build.VERSION.SDK_INT)
            put("oneUiPlatform", readSemPlatformInt())
            put("bootId", readBootId())
            put("coreCount", coreCount)
            put("procStatReadable", procStatReadable)
            put("procMeminfoReadable", procMeminfoReadable)
            put("procPidStatReadable", selfPidStatReadable)
            put("dumpsysCpuinfoReadable", dumpsysCpuinfoReadable)
            put("dumpsysMeminfoReadable", dumpsysMeminfoReadable)
            put("dumpsysBatteryStatsReadable", dumpsysBatteryStatsReadable)
            put("psReadable", psReadable)
            put("userCount", users.size.coerceAtLeast(1))
        }.toString()
    }

    override fun readTelemetry(includeMeminfoDump: Boolean, includeBatteryStats: Boolean): String = withShellIdentity {
        val nowMs = System.currentTimeMillis()
        val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val bootId = readBootId()

        // 1. Refresh installed apps/users/launchers periodically (every 30s or on first call).
        val (apps, users, launchers) = synchronized(stateLock) {
            if (cachedInstalledApps.isEmpty() || nowMs - lastInventoryTimeMs > 30_000L) {
                val freshUsers = readUsers()
                val freshLaunchers = queryDefaultLaunchers()
                val freshApps = readInstalledApps(freshUsers)
                cachedUsers = freshUsers
                cachedLaunchers = freshLaunchers
                cachedInstalledApps = freshApps
                lastInventoryTimeMs = nowMs
            }
            Triple(cachedInstalledApps, cachedUsers, cachedLaunchers)
        }

        // 2. Device CPU: primary /proc/stat delta, fallback dumpsys cpuinfo.
        val procStatRaw = readProcFile("/proc/stat")
        val currentTotalStat = procStatRaw?.let { TaskManagerParsers.parseProcStatTotal(it) }
        var cpuUsagePercent: Double? = null
        var cpuSource = CpuSource.NONE
        var cpuWindowMs: Long? = null
        var totalTickDelta = 0L

        if (currentTotalStat != null) {
            synchronized(stateLock) {
                val prev = prevTotalStat
                val prevTime = prevTotalStatTimeMs
                if (prev != null && prevTime > 0L) {
                    val delta = currentTotalStat.grandTotal - prev.grandTotal
                    val pct = TaskManagerParsers.computeCpuPercentDelta(prev, currentTotalStat)
                    if (pct != null && delta > 0L) {
                        cpuUsagePercent = pct
                        cpuSource = CpuSource.PROC_STAT_DELTA
                        cpuWindowMs = (nowMs - prevTime).coerceAtLeast(1L)
                        totalTickDelta = delta
                    }
                }
                prevTotalStat = currentTotalStat
                prevTotalStatTimeMs = nowMs
            }
        }

        // 3. Process inventory via toybox ps -A.
        val psRes = runShell(4, 512 * 1024, "/system/bin/ps", "-A", "-o", "PID,PPID,UID,RSS,VSZ,S,ARGS")
        val processes = if (psRes.exitCode == 0) TaskManagerParsers.parsePsOutput(psRes.output) else emptyList()

        // 4. Per-process CPU: primary /proc/<pid>/stat delta when /proc/stat worked; fallback dumpsys cpuinfo.
        val cpuByPid = HashMap<Int, Double>()
        var perAppCpuSource = CpuSource.NONE

        if (cpuSource == CpuSource.PROC_STAT_DELTA && totalTickDelta > 0L && processes.isNotEmpty()) {
            val currentPidMap = HashMap<Int, ProcessStatSample>(processes.size)
            val prevMap = synchronized(stateLock) { prevPidStats }
            for (proc in processes) {
                val line = readProcFile("/proc/${proc.pid}/stat") ?: continue
                val sample = TaskManagerParsers.parseProcPidStat(proc.pid, line) ?: continue
                currentPidMap[proc.pid] = sample
                val pct = TaskManagerParsers.computeProcessCpuPercent(prevMap[proc.pid], sample, totalTickDelta)
                if (pct != null) {
                    cpuByPid[proc.pid] = pct
                }
            }
            if (currentPidMap.isNotEmpty()) {
                synchronized(stateLock) { prevPidStats = currentPidMap }
                if (cpuByPid.isNotEmpty()) {
                    perAppCpuSource = CpuSource.PROC_STAT_DELTA
                }
            }
        }

        if (cpuUsagePercent == null || perAppCpuSource == CpuSource.NONE) {
            val cpuinfoRes = runShell(4, 256 * 1024, "/system/bin/dumpsys", "cpuinfo")
            if (cpuinfoRes.exitCode == 0) {
                val parsed = TaskManagerParsers.parseDumpsysCpuinfo(cpuinfoRes.output, coreCount)
                if (cpuUsagePercent == null && parsed.totalPercent != null) {
                    cpuUsagePercent = parsed.totalPercent
                    cpuSource = CpuSource.DUMPSYS_CPUINFO
                    cpuWindowMs = parsed.windowMs
                }
                if (perAppCpuSource == CpuSource.NONE && parsed.perPidPercent.isNotEmpty()) {
                    cpuByPid.putAll(parsed.perPidPercent)
                    perAppCpuSource = CpuSource.DUMPSYS_CPUINFO
                }
            }
        }

        // 5. Device RAM via /proc/meminfo.
        val ramSnapshot = readProcFile("/proc/meminfo")?.let { TaskManagerParsers.parseProcMeminfo(it, nowMs) }

        // 6. Optional throttled dumpsys meminfo (PSS).
        val pssJson = if (includeMeminfoDump) {
            val memRes = runShell(5, 768 * 1024, "/system/bin/dumpsys", "meminfo")
            if (memRes.exitCode == 0) {
                val parsed = TaskManagerParsers.parseDumpsysMeminfoPss(memRes.output)
                JSONObject().apply {
                    put("ok", parsed.pssBytesByPid.isNotEmpty() || parsed.pssBytesByProcessName.isNotEmpty())
                    put("byPid", JSONObject().apply {
                        parsed.pssBytesByPid.forEach { (pid, bytes) -> put(pid.toString(), bytes) }
                    })
                    put("byName", JSONObject().apply {
                        parsed.pssBytesByProcessName.forEach { (name, bytes) -> put(name, bytes) }
                    })
                }
            } else {
                JSONObject().put("ok", false).put("error", "exit_${memRes.exitCode}")
            }
        } else {
            null
        }

        // 7. Optional throttled dumpsys batterystats --checkin.
        val batteryStatsRaw = if (includeBatteryStats) {
            val bsRes = runShell(6, 1024 * 1024, "/system/bin/dumpsys", "batterystats", "--checkin")
            if (bsRes.exitCode == 0) bsRes.output else ""
        } else {
            null
        }

        val supportsUserFlag = detectUserFlagSupport()
        val verifiedUsers = users.map { it.userId }.toSet().ifEmpty { setOf(0) }

        JSONObject().apply {
            put("ok", true)
            put("timestampMs", nowMs)
            put("shellUid", Process.myUid())
            put("bootId", bootId)
            put("coreCount", coreCount)
            put("supportsUserFlag", supportsUserFlag)
            put("cpu", JSONObject().apply {
                put("usagePercent", cpuUsagePercent ?: JSONObject.NULL)
                put("source", cpuSource.name)
                put("windowMs", cpuWindowMs ?: JSONObject.NULL)
                put("perAppSource", perAppCpuSource.name)
            })
            put("ram", ramSnapshot?.let {
                JSONObject()
                    .put("totalBytes", it.totalBytes ?: JSONObject.NULL)
                    .put("usedBytes", it.usedBytes ?: JSONObject.NULL)
                    .put("availableBytes", it.availableBytes ?: JSONObject.NULL)
                    .put("usagePercent", it.usagePercent ?: JSONObject.NULL)
                    .put("source", it.source.name)
            } ?: JSONObject.NULL)
            put("runningProcessCount", if (psRes.exitCode == 0) processes.size else JSONObject.NULL)
            put("processes", JSONArray().apply {
                for (p in processes) {
                    put(
                        JSONObject()
                            .put("pid", p.pid)
                            .put("ppid", p.ppid)
                            .put("uid", p.uid)
                            .put("userId", p.userId)
                            .put("processName", p.processName)
                            .put("packageName", p.packageName)
                            .put("rssKb", p.rssKb ?: JSONObject.NULL)
                            .put("vszKb", p.vszKb ?: JSONObject.NULL)
                            .put("state", p.state)
                            .put("cpu", cpuByPid[p.pid] ?: JSONObject.NULL),
                    )
                }
            })
            put("apps", JSONArray().apply {
                for (a in apps) {
                    put(
                        JSONObject()
                            .put("packageName", a.packageName)
                            .put("label", a.label)
                            .put("uid", a.uid)
                            .put("userId", a.userId)
                            .put("userBadge", a.userBadge.name)
                            .put("userLabel", a.userLabel)
                            .put("isSystemApp", a.isSystemApp)
                            .put("isPersistent", a.isPersistent)
                            .put("sharedUidPackages", JSONArray().apply { a.sharedUidPackages.forEach { put(it) } }),
                    )
                }
            })
            put("verifiedUsers", JSONArray().apply { verifiedUsers.forEach { put(it) } })
            put("launchers", JSONArray().apply { launchers.forEach { put(it) } })
            if (pssJson != null) put("pss", pssJson)
            if (batteryStatsRaw != null) put("batteryStatsCheckin", batteryStatsRaw)
        }.toString()
    }

    override fun readAppSnapshot(packageName: String?, userId: Int): String = withShellIdentity {
        if (!TaskManagerSafetyPolicy.isValidPackageName(packageName) || userId < 0) {
            return@withShellIdentity JSONObject().put("ok", false).put("error", "invalid_args").toString()
        }
        val pkg = packageName!!.trim()
        val psRes = runShell(4, 512 * 1024, "/system/bin/ps", "-A", "-o", "PID,PPID,UID,RSS,VSZ,S,ARGS")
        val matching = if (psRes.exitCode == 0) {
            TaskManagerParsers.parsePsOutput(psRes.output).filter { it.packageName == pkg && it.userId == userId }
        } else {
            emptyList()
        }
        JSONObject()
            .put("ok", psRes.exitCode == 0)
            .put("processCount", matching.size)
            .put("processNames", JSONArray().apply { matching.map { it.processName }.distinct().forEach { put(it) } })
            .toString()
    }

    override fun loadAppIconPng(packageName: String?, userId: Int, sizePx: Int): ByteArray? = withShellIdentity {
        if (!TaskManagerSafetyPolicy.isValidPackageName(packageName)) return@withShellIdentity null
        val pm = shellContext()?.packageManager ?: return@withShellIdentity null
        val clamped = sizePx.coerceIn(32, 96)
        val drawable: Drawable = runCatching { pm.getApplicationIcon(packageName!!.trim()) }.getOrNull()
            ?: return@withShellIdentity null
        val bitmap = drawableToBitmap(drawable, clamped)
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
        if (ok) out.toByteArray() else null
    }

    /**
     * Re-validates package identity, UID, userId, launcher status, Samsung DeX protection,
     * persistent flags, and shared UID inside UID 2000 right before executing `am force-stop --user`.
     * Then verifies post-stop process state.
     */
    override fun forceStopPackage(packageName: String?, userId: Int, expectedUid: Int): String = withShellIdentity {
        val pkg = packageName?.trim().orEmpty()
        if (!TaskManagerSafetyPolicy.isValidPackageName(pkg)) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.FAILED, ProtectionReason.NONE, -1, 0, "invalid_package")
        }
        if (userId < 0) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.PROTECTED_SKIPPED, ProtectionReason.MULTI_USER_UNVERIFIED, -1, 0, "user_all_forbidden")
        }

        val users = readUsers()
        val userVerified = userId == 0 || users.any { it.userId == userId }
        val supportsUserFlag = detectUserFlagSupport()
        val launchers = queryDefaultLaunchers()

        val pm = shellContext()?.packageManager
        val userPkgUidsRes = runShell(4, 256 * 1024, "/system/bin/pm", "list", "packages", "-U", "--user", userId.toString())
        val userPkgUids = if (userPkgUidsRes.exitCode == 0) {
            TaskManagerParsers.parsePackagesWithUids(userPkgUidsRes.output)
        } else {
            emptyMap()
        }
        val uidsForPkg = userPkgUids[pkg].orEmpty()
        val actualUid = when {
            uidsForPkg.size == 1 -> uidsForPkg.first()
            userId == 0 && pm != null -> runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).uid
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0).uid
                }
            }.getOrNull() ?: -1
            else -> -1
        }
        if (actualUid < 0) {
            return@withShellIdentity stopReply(
                pkg,
                userId,
                ForceStopStatus.PROTECTED_SKIPPED,
                if (userId != 0 && !userVerified) ProtectionReason.MULTI_USER_UNVERIFIED else ProtectionReason.NOT_INSTALLED_FOR_USER,
                -1,
                0,
                "not_installed_for_user",
            )
        }
        if (expectedUid > 0 && actualUid != expectedUid) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.PROTECTED_SKIPPED, ProtectionReason.UID_MISMATCH, -1, 0, "uid_mismatch")
        }

        val sharedPackages = userPkgUids.entries
            .filter { actualUid in it.value }
            .map { it.key }
            .distinct()
            .sorted()

        val isPersistent = if (userId == 0 && pm != null) {
            runCatching {
                val ai = if (Build.VERSION.SDK_INT >= 33) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0)
                }
                (ai.flags and ApplicationInfo.FLAG_PERSISTENT) != 0
            }.getOrDefault(false)
        } else {
            false
        }

        val reason = TaskManagerSafetyPolicy.evaluateProtection(
            packageName = pkg,
            uid = actualUid,
            userId = userId,
            isPersistent = isPersistent,
            sharedUidPackages = sharedPackages,
            launcherPackages = launchers,
            userVerified = userVerified,
            supportsUserFlag = supportsUserFlag,
            selfPackage = context?.packageName ?: TaskManagerSafetyPolicy.SELF_PACKAGE,
        )
        if (reason != ProtectionReason.NONE) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.PROTECTED_SKIPPED, reason, -1, 0, "protected:${reason.name}")
        }

        val command = TaskManagerSafetyPolicy.buildForceStopCommand(pkg, userId)
            ?: return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.FAILED, ProtectionReason.NONE, -1, 0, "invalid_command")

        val res = runShell(5, 64 * 1024, *command.toTypedArray())
        if (res.exitCode != 0) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.FAILED, ProtectionReason.NONE, res.exitCode, -1, res.output.trim().take(160))
        }

        // Brief settle before re-reading active processes to verify the stop succeeded.
        runCatching { Thread.sleep(250L) }
        val verifyPs = runShell(4, 512 * 1024, "/system/bin/ps", "-A", "-o", "PID,PPID,UID,RSS,VSZ,S,ARGS")
        if (verifyPs.exitCode != 0) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.UNVERIFIED, ProtectionReason.NONE, 0, -1, "verify_ps_failed")
        }
        val remaining = TaskManagerParsers.parsePsOutput(verifyPs.output)
            .count { it.packageName == pkg && it.userId == userId }
        val status = if (remaining == 0) ForceStopStatus.SUCCESS_VERIFIED else ForceStopStatus.STILL_RUNNING
        stopReply(pkg, userId, status, ProtectionReason.NONE, 0, remaining, if (remaining == 0) "verified" else "remaining=$remaining")
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun stopReply(
        pkg: String,
        userId: Int,
        status: ForceStopStatus,
        reason: ProtectionReason,
        exitCode: Int,
        remaining: Int,
        detail: String,
    ): String = JSONObject()
        .put("packageName", pkg)
        .put("userId", userId)
        .put("status", status.name)
        .put("protectionReason", reason.name)
        .put("exitCode", exitCode)
        .put("remainingProcesses", remaining)
        .put("detail", detail)
        .toString()

    private fun readUsers(): List<AndroidUserInfo> {
        val res = runShell(4, 64 * 1024, "/system/bin/cmd", "package", "list", "users")
        return if (res.exitCode == 0) {
            TaskManagerParsers.parseUsers(res.output).ifEmpty {
                listOf(AndroidUserInfo(0, "Owner", "0", UserProfileBadge.PRIMARY))
            }
        } else {
            listOf(AndroidUserInfo(0, "Owner", "0", UserProfileBadge.PRIMARY))
        }
    }

    private fun detectUserFlagSupport(): Boolean {
        supportsUserFlagCache?.let { return it }
        val res = runShell(3, 32 * 1024, "/system/bin/cmd", "activity", "help")
        val supported = res.output.contains("force-stop", ignoreCase = true) &&
            res.output.contains("--user", ignoreCase = true)
        supportsUserFlagCache = supported
        return supported
    }

    private fun queryDefaultLaunchers(): Set<String> {
        val pm = shellContext()?.packageManager ?: return emptySet()
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            resolved.mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun readInstalledApps(users: List<AndroidUserInfo>): List<InstalledAppDescriptor> {
        val pm = shellContext()?.packageManager ?: return emptyList()
        val userById = users.associateBy { it.userId }
        val result = ArrayList<InstalledAppDescriptor>()

        // User 0 packages with accurate labels and flags.
        val pkgInfos = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrDefault(emptyList())

        val uidOwners0 = HashMap<Int, MutableList<String>>()
        for (pi in pkgInfos) {
            val ai = pi.applicationInfo ?: continue
            val pkg = pi.packageName ?: continue
            uidOwners0.getOrPut(ai.uid) { mutableListOf() }.add(pkg)
        }
        val labelByPkg = HashMap<String, String>(pkgInfos.size)
        val systemByPkg = HashMap<String, Boolean>(pkgInfos.size)
        val persistentByPkg = HashMap<String, Boolean>(pkgInfos.size)

        for (pi in pkgInfos) {
            val ai = pi.applicationInfo ?: continue
            val pkg = pi.packageName ?: continue
            if (!TaskManagerSafetyPolicy.isValidPackageName(pkg) && pkg != "android") continue
            val label = runCatching { pm.getApplicationLabel(ai)?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: pkg
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val isPersistent = (ai.flags and ApplicationInfo.FLAG_PERSISTENT) != 0
            labelByPkg[pkg] = label
            systemByPkg[pkg] = isSystem
            persistentByPkg[pkg] = isPersistent

            if (TaskManagerSafetyPolicy.userIdOf(ai.uid) == 0) {
                val u0 = userById[0]
                result.add(
                    InstalledAppDescriptor(
                        packageName = pkg,
                        label = label,
                        uid = ai.uid,
                        userId = 0,
                        userBadge = UserProfileBadge.PRIMARY,
                        userLabel = u0?.name ?: "Owner",
                        isSystemApp = isSystem,
                        isPersistent = isPersistent,
                        sharedUidPackages = uidOwners0[ai.uid]?.distinct()?.sorted().orEmpty(),
                    ),
                )
            }
        }

        // Secondary profiles (Work / Secure Folder / Dual Messenger) via pm list packages -U --user.
        for (user in users) {
            if (user.userId == 0) continue
            val res = runShell(4, 256 * 1024, "/system/bin/pm", "list", "packages", "-U", "--user", user.userId.toString())
            if (res.exitCode != 0) continue
            val pkgUids = TaskManagerParsers.parsePackagesWithUids(res.output)
            val uidOwners = HashMap<Int, MutableList<String>>()
            for ((pkg, uids) in pkgUids) {
                for (uid in uids) {
                    uidOwners.getOrPut(uid) { mutableListOf() }.add(pkg)
                }
            }
            for ((pkg, uids) in pkgUids) {
                if (!TaskManagerSafetyPolicy.isValidPackageName(pkg)) continue
                val uid = uids.firstOrNull { TaskManagerSafetyPolicy.userIdOf(it) == user.userId } ?: continue
                result.add(
                    InstalledAppDescriptor(
                        packageName = pkg,
                        label = labelByPkg[pkg] ?: pkg,
                        uid = uid,
                        userId = user.userId,
                        userBadge = user.badge,
                        userLabel = user.name,
                        isSystemApp = systemByPkg[pkg] ?: false,
                        isPersistent = persistentByPkg[pkg] ?: false,
                        sharedUidPackages = uidOwners[uid]?.distinct()?.sorted().orEmpty(),
                    ),
                )
            }
        }
        return result
    }

    private fun readProcFile(path: String): String? = runCatching {
        val f = File(path)
        if (!f.canRead()) return@runCatching null
        f.readText(Charsets.UTF_8)
    }.getOrNull()

    private fun readBootId(): String {
        val fromProc = readProcFile("/proc/sys/kernel/random/boot_id")?.trim()?.takeIf { it.isNotEmpty() }
        if (fromProc != null) return fromProc
        return runCatching {
            val cr = shellContext()?.contentResolver ?: return@runCatching ""
            "boot_count_${Settings.Global.getInt(cr, Settings.Global.BOOT_COUNT, -1)}"
        }.getOrDefault("")
    }

    private fun readSemPlatformInt(): Int = runCatching {
        Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
    }.getOrDefault(0)

    private data class ShellResult(val exitCode: Int, val output: String)

    private fun runShell(timeoutSeconds: Long, maxChars: Int, vararg command: String): ShellResult {
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder(*command)
                .redirectErrorStream(true)
                .start()
            val reader = BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8))
            val builder = StringBuilder()
            val buf = CharArray(2048)
            while (true) {
                val read = reader.read(buf)
                if (read <= 0) break
                if (builder.length < maxChars) {
                    builder.append(buf, 0, minOf(read, maxChars - builder.length))
                }
            }
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                ShellResult(-2, "timeout")
            } else {
                ShellResult(process.exitValue(), builder.toString())
            }
        } catch (t: Throwable) {
            ShellResult(-1, "${t.javaClass.simpleName}: ${t.message.orEmpty()}")
        } finally {
            runCatching { process?.inputStream?.close() }
            runCatching { process?.outputStream?.close() }
            runCatching { process?.errorStream?.close() }
        }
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
}
