package com.dexadvanced.firewall

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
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
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Dedicated Shizuku ADB shell (UID 2000) UserService for Internet Firewall.
 *
 * Security & safety invariants:
 * - Verifies Process.myUid() == 2000 and caller UID matches owner app UID on every IPC.
 * - Uses only AOSP ConnectivityService chain3 shell commands (`cmd connectivity ...`) via explicit
 *   ProcessBuilder argv lists (never `sh -c`).
 * - Never uses VPN, VpnService, root, AccessibilityService, force-stop, or background data saver.
 * - Probes and returns before/after state snapshots from both `cmd connectivity` and
 *   `dumpsys connectivity trafficcontroller` so the caller verifies every mutation strictly.
 */
class FirewallUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : IFirewallService.Stub() {

    private val ownerUid: Int = context?.applicationInfo?.uid ?: -1

    private fun enforceCaller() {
        val myUid = Process.myUid()
        val callerUid = Binder.getCallingUid()
        if (myUid != 2000) {
            throw SecurityException("FirewallUserService requires Shizuku shell UID 2000 (actual=$myUid)")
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

    override fun probeFirewall(): String = withShellIdentity {
        val helpCmd = runShell(5, "/system/bin/cmd", "connectivity", "help")
        val help = FirewallCommandParser.parseHelpCapabilities(helpCmd.output)

        val chain3Cmd = if (help.hasGetChain3) {
            runShell(4, "/system/bin/cmd", "connectivity", "get-chain3-enabled")
        } else {
            ShellResult(-1, "")
        }
        val chain3Enabled = if (help.hasGetChain3 && chain3Cmd.exitCode == 0) {
            FirewallCommandParser.parseChain3Enabled(chain3Cmd.output)
        } else {
            null
        }

        val tcCmd = runShell(6, "/system/bin/dumpsys", "connectivity", "trafficcontroller")
        val tc = if (tcCmd.exitCode == 0) {
            FirewallCommandParser.parseTrafficController(tcCmd.output)
        } else {
            TrafficControllerSnapshot(
                readable = false,
                formatLabel = "exit_${tcCmd.exitCode}",
                summary = tcCmd.output.trim().take(240),
            )
        }

        val usersCmd = runShell(4, "/system/bin/cmd", "package", "list", "users")
        val users = if (usersCmd.exitCode == 0) {
            FirewallCommandParser.parseUsers(usersCmd.output)
        } else {
            emptyList()
        }

        val hasCmMethod = probeConnectivityManagerMethod()
        val bootId = readBootId()
        val oneUi = readSemPlatformInt()

        JSONObject().apply {
            put("ok", true)
            put("shellUid", Process.myUid())
            put("androidSdk", Build.VERSION.SDK_INT)
            put("oneUiPlatform", oneUi)
            put("bootId", bootId)
            put("hasConnectivityManagerSetUidFirewallRule", hasCmMethod)
            put("helpExitCode", helpCmd.exitCode)
            put("hasGetChain3", help.hasGetChain3)
            put("hasSetChain3", help.hasSetChain3)
            put("hasGetPackageNetworking", help.hasGetPackageNetworking)
            put("hasSetPackageNetworking", help.hasSetPackageNetworking)
            put("supportsUserFlag", help.supportsUserFlag)
            put("matchedCommands", JSONArray().apply { help.matchedCommands.forEach { put(it) } })
            put("helpExcerpt", help.excerpt)
            put("chain3ExitCode", chain3Cmd.exitCode)
            put("chain3Raw", chain3Cmd.output.trim().take(200))
            put("chain3Enabled", chain3Enabled ?: JSONObject.NULL)
            put("tcExitCode", tcCmd.exitCode)
            put("tcReadable", tc.readable)
            put("tcHasUidOwnerMap", tc.hasUidOwnerMap)
            put("tcChain3Flag", tc.chain3FlagEnabled ?: JSONObject.NULL)
            put("tcFormat", tc.formatLabel)
            put("tcTotalEntries", tc.totalOwnerEntries)
            put("tcSummary", tc.summary)
            put("tcBlockedUids", JSONArray().apply { tc.blockedUids.forEach { put(it) } })
            put("users", JSONArray().apply {
                users.forEach { u ->
                    put(
                        JSONObject()
                            .put("userId", u.userId)
                            .put("name", u.name)
                            .put("flagsHex", u.flagsHex)
                            .put("badge", u.badge.name),
                    )
                }
            })
        }.toString()
    }

    override fun listInstalledApps(): String = withShellIdentity {
        val pm = shellContext()?.packageManager
            ?: return@withShellIdentity JSONObject().put("ok", false).put("error", "pm_unavailable").toString()

        val usersCmd = runShell(4, "/system/bin/cmd", "package", "list", "users")
        val users = if (usersCmd.exitCode == 0) {
            FirewallCommandParser.parseUsers(usersCmd.output)
        } else {
            listOf(AndroidUserInfo(0, "Owner", "0", UserProfileBadge.PRIMARY))
        }
        val userIds = users.map { it.userId }.ifEmpty { listOf(0) }
        val userById = users.associateBy { it.userId }

        // Detect packages present across multiple users (Work Profile, Dual Messenger, Secure Folder).
        val packageUsersMap = HashMap<String, MutableSet<Int>>()
        val userPkgUidMaps = HashMap<Int, Map<String, Set<Int>>>()
        for (uid in userIds) {
            val res = runShell(5, "/system/bin/pm", "list", "packages", "-U", "--user", uid.toString())
            if (res.exitCode == 0) {
                val parsed = FirewallCommandParser.parsePackagesWithUids(res.output)
                userPkgUidMaps[uid] = parsed
                for (pkg in parsed.keys) {
                    packageUsersMap.getOrPut(pkg) { LinkedHashSet() }.add(uid)
                }
            }
        }

        // Gather installed packages for user 0 (with permissions to verify INTERNET).
        val pkgFlags = PackageManager.GET_PERMISSIONS.toLong()
        val packages = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(pkgFlags))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            }
        }.getOrDefault(emptyList())

        // Group user 0 packages by exact UID to detect sharedUserId collisions.
        val uidOwners = HashMap<Int, MutableList<String>>()
        for (pi in packages) {
            val ai = pi.applicationInfo ?: continue
            val pkg = pi.packageName ?: continue
            if (!FirewallCommandParser.isValidPackageName(pkg) && pkg != "android") continue
            uidOwners.getOrPut(ai.uid) { mutableListOf() }.add(pkg)
        }

        val array = JSONArray()
        for (pi in packages) {
            val ai = pi.applicationInfo ?: continue
            val pkg = pi.packageName ?: continue
            if (!FirewallCommandParser.isValidPackageName(pkg)) continue
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val isPersistent = (ai.flags and ApplicationInfo.FLAG_PERSISTENT) != 0
            val hasInternet = pi.requestedPermissions?.any { it == "android.permission.INTERNET" } == true
            val appId = FirewallSafetyPolicy.appIdOf(ai.uid)
            // Keep standard user apps (plus DexAdvanced/Shizuku for visible protection badge), skip low-level isolated.
            if (appId >= 90_000) continue
            if (!hasInternet && isSystem) continue
            val label = runCatching { pm.getApplicationLabel(ai)?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: pkg
            val shared = uidOwners[ai.uid]?.distinct()?.sorted().orEmpty()
            val installedUsers = packageUsersMap[pkg]?.sorted().orEmpty().ifEmpty { listOf(FirewallSafetyPolicy.userIdOf(ai.uid)) }
            val allUserUids = userPkgUidMaps.values.flatMap { it[pkg].orEmpty() }.plus(ai.uid).distinct().sorted()
            val userId = FirewallSafetyPolicy.userIdOf(ai.uid)
            val userInfo = userById[userId]

            array.put(
                JSONObject()
                    .put("packageName", pkg)
                    .put("label", label)
                    .put("uid", ai.uid)
                    .put("userId", userId)
                    .put("appId", appId)
                    .put("userBadge", (userInfo?.badge ?: UserProfileBadge.PRIMARY).name)
                    .put("userLabel", userInfo?.name ?: "User $userId")
                    .put("isSystemApp", isSystem)
                    .put("isPersistent", isPersistent)
                    .put("holdsInternetPermission", hasInternet)
                    .put("sharedUidPackages", JSONArray().apply { shared.forEach { put(it) } })
                    .put("installedUserIds", JSONArray().apply { installedUsers.forEach { put(it) } })
                    .put("allUserUids", JSONArray().apply { allUserUids.forEach { put(it) } }),
            )
        }

        JSONObject()
            .put("ok", true)
            .put("apps", array)
            .put("userCount", userIds.size)
            .toString()
    }

    override fun loadAppIconPng(packageName: String?, userId: Int, sizePx: Int): ByteArray? = withShellIdentity {
        if (packageName.isNullOrBlank() || !FirewallCommandParser.isValidPackageName(packageName)) {
            return@withShellIdentity null
        }
        val pm = shellContext()?.packageManager ?: return@withShellIdentity null
        val clamped = sizePx.coerceIn(32, 96)
        val drawable: Drawable = runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
            ?: return@withShellIdentity null
        val bitmap = drawableToBitmap(drawable, clamped)
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
        bitmap.recycle()
        if (ok) out.toByteArray() else null
    }

    override fun setChain3Enabled(enabled: Boolean): String = withShellIdentity {
        val before = readChain3State()
        val cmd = runShell(5, "/system/bin/cmd", "connectivity", "set-chain3-enabled", enabled.toString())
        val after = readChain3State()
        val tcAfter = readTrafficController()

        JSONObject().apply {
            put("ok", cmd.exitCode == 0 && after.parsed == enabled)
            put("exitCode", cmd.exitCode)
            put("output", cmd.output.trim().take(240))
            put("beforeEnabled", before.parsed ?: JSONObject.NULL)
            put("afterEnabled", after.parsed ?: JSONObject.NULL)
            put("afterRaw", after.raw.take(200))
            put("tcReadable", tcAfter.readable)
            put("tcBlockedUids", JSONArray().apply { tcAfter.blockedUids.forEach { put(it) } })
        }.toString()
    }

    override fun setPackageNetworkingEnabled(
        packageName: String?,
        userId: Int,
        expectedUid: Int,
        enabled: Boolean,
        useUserFlag: Boolean,
    ): String = withShellIdentity {
        val pkg = packageName?.trim().orEmpty()
        if (!FirewallCommandParser.isValidPackageName(pkg)) {
            return@withShellIdentity errorReply("invalid_package_name")
        }
        if (userId < 0 || expectedUid < 0) {
            return@withShellIdentity errorReply("invalid_uid")
        }

        val pm = shellContext()?.packageManager
        if (pm != null && userId == 0) {
            val liveUid = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).uid
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0).uid
                }
            }.getOrNull()
            if (liveUid != null && liveUid != expectedUid) {
                return@withShellIdentity errorReply("uid_changed:$expectedUid->$liveUid")
            }
        }

        val beforeChain3 = readChain3State()
        val beforePkg = readPkgNetworking(pkg, userId, useUserFlag)
        val beforeTc = readTrafficController()

        val args = buildList {
            add("/system/bin/cmd")
            add("connectivity")
            add("set-package-networking-enabled")
            if (useUserFlag) {
                add("--user")
                add(userId.toString())
            }
            add(enabled.toString())
            add(pkg)
        }
        val exec = runShell(6, *args.toTypedArray())

        val afterChain3 = readChain3State()
        val afterPkg = readPkgNetworking(pkg, userId, useUserFlag)
        val afterTc = readTrafficController()

        JSONObject().apply {
            put("ok", exec.exitCode == 0)
            put("exitCode", exec.exitCode)
            put("output", exec.output.trim().take(240))
            put("beforeChain3", beforeChain3.parsed ?: JSONObject.NULL)
            put("beforePkgEnabled", beforePkg.parsed ?: JSONObject.NULL)
            put("beforeTcReadable", beforeTc.readable)
            put("beforeTcFormat", beforeTc.formatLabel)
            put("beforeTcTotalEntries", beforeTc.totalOwnerEntries)
            put("beforeTcBlockedUids", JSONArray().apply { beforeTc.blockedUids.forEach { put(it) } })
            put("afterChain3", afterChain3.parsed ?: JSONObject.NULL)
            put("afterPkgEnabled", afterPkg.parsed ?: JSONObject.NULL)
            put("afterPkgRaw", afterPkg.raw.take(200))
            put("afterTcReadable", afterTc.readable)
            put("afterTcFormat", afterTc.formatLabel)
            put("afterTcTotalEntries", afterTc.totalOwnerEntries)
            put("afterTcBlockedUids", JSONArray().apply { afterTc.blockedUids.forEach { put(it) } })
            put("afterTcSummary", afterTc.summary)
            put("afterUidDeniedInBpf", expectedUid in afterTc.blockedUids)
        }.toString()
    }

    override fun readPackageFirewallState(
        packageName: String?,
        userId: Int,
        expectedUid: Int,
        useUserFlag: Boolean,
    ): String = withShellIdentity {
        val pkg = packageName?.trim().orEmpty()
        if (!FirewallCommandParser.isValidPackageName(pkg)) {
            return@withShellIdentity errorReply("invalid_package_name")
        }
        val chain3 = readChain3State()
        val pkgState = readPkgNetworking(pkg, userId, useUserFlag)
        val tc = readTrafficController()
        JSONObject().apply {
            put("ok", true)
            put("chain3Enabled", chain3.parsed ?: JSONObject.NULL)
            put("pkgEnabled", pkgState.parsed ?: JSONObject.NULL)
            put("pkgRaw", pkgState.raw.take(200))
            put("tcReadable", tc.readable)
            put("tcBlockedUids", JSONArray().apply { tc.blockedUids.forEach { put(it) } })
            put("uidDeniedInBpf", expectedUid in tc.blockedUids)
        }.toString()
    }

    override fun readPrivateDnsState(): String = withShellIdentity {
        buildPrivateDnsSnapshotJson(expectedMode = null, expectedSpecifier = null, writeOk = true, permissionDenied = false, probeNow = false)
            .toString()
    }

    override fun applyPrivateDns(mode: String?, specifier: String?): String = withShellIdentity {
        val cleanMode = mode?.trim()?.lowercase().orEmpty()
        if (!PrivateDnsPolicy.isValidMode(cleanMode)) {
            return@withShellIdentity errorReply("invalid_dns_mode")
        }
        val cleanSpec = if (cleanMode == PrivateDnsPolicy.MODE_HOSTNAME) {
            PrivateDnsPolicy.validateHostname(specifier, requireNextDnsSuffix = false)
                ?: return@withShellIdentity errorReply("invalid_dns_hostname")
        } else {
            null
        }

        // Write specifier BEFORE mode=hostname so ConnectivityService never observes a blank/stale host.
        if (cleanMode == PrivateDnsPolicy.MODE_HOSTNAME && cleanSpec != null) {
            val specRes = runShell(4, "/system/bin/settings", "put", "global", "private_dns_specifier", cleanSpec)
            if (specRes.exitCode != 0) {
                val denied = isPermissionDenied(specRes.output)
                return@withShellIdentity buildPrivateDnsSnapshotJson(
                    expectedMode = cleanMode,
                    expectedSpecifier = cleanSpec,
                    writeOk = false,
                    permissionDenied = denied,
                    probeNow = false,
                    writeExitCode = specRes.exitCode,
                    writeDetail = if (denied) "permission_denied" else "spec_write_failed",
                ).toString()
            }
        }

        val modeRes = runShell(4, "/system/bin/settings", "put", "global", "private_dns_mode", cleanMode)
        if (modeRes.exitCode != 0) {
            val denied = isPermissionDenied(modeRes.output)
            return@withShellIdentity buildPrivateDnsSnapshotJson(
                expectedMode = cleanMode,
                expectedSpecifier = cleanSpec,
                writeOk = false,
                permissionDenied = denied,
                probeNow = false,
                writeExitCode = modeRes.exitCode,
                writeDetail = if (denied) "permission_denied" else "mode_write_failed",
            ).toString()
        }

        // Brief settle window so ConnectivityService updates LinkProperties for the active network.
        runCatching { Thread.sleep(if (cleanMode == PrivateDnsPolicy.MODE_HOSTNAME) 450L else 200L) }
        buildPrivateDnsSnapshotJson(
            expectedMode = cleanMode,
            expectedSpecifier = cleanSpec,
            writeOk = true,
            permissionDenied = false,
            probeNow = true,
            writeExitCode = 0,
            writeDetail = "written",
        ).toString()
    }

    override fun probeDnsResolution(): String = withShellIdentity {
        val (ok, elapsedMs) = runDnsResolutionProbe()
        JSONObject()
            .put("ok", ok)
            .put("elapsedMs", elapsedMs)
            .toString()
    }

    private fun buildPrivateDnsSnapshotJson(
        expectedMode: String?,
        expectedSpecifier: String?,
        writeOk: Boolean,
        permissionDenied: Boolean,
        probeNow: Boolean,
        writeExitCode: Int = 0,
        writeDetail: String = "",
    ): JSONObject {
        val modeCmd = runShell(4, "/system/bin/settings", "get", "global", "private_dns_mode")
        val specCmd = runShell(4, "/system/bin/settings", "get", "global", "private_dns_specifier")
        val readPermDenied = permissionDenied ||
            (modeCmd.exitCode != 0 && isPermissionDenied(modeCmd.output)) ||
            (specCmd.exitCode != 0 && isPermissionDenied(specCmd.output))
        val readMode = if (modeCmd.exitCode == 0) PrivateDnsPolicy.parsePrivateDnsMode(modeCmd.output) else null
        val readSpec = if (specCmd.exitCode == 0) PrivateDnsPolicy.parsePrivateDnsSpecifier(specCmd.output) else null

        var activePrivateDns: Boolean? = null
        var activeServerName: String? = null
        runCatching {
            val cm = shellContext()?.getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val lp = if (active != null) cm.getLinkProperties(active) else null
            if (lp != null) {
                activePrivateDns = lp.isPrivateDnsActive
                activeServerName = lp.privateDnsServerName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            }
        }

        val dumpsysBroken = runCatching {
            val dump = runShell(4, "/system/bin/dumpsys", "connectivity")
            if (dump.exitCode == 0) PrivateDnsPolicy.parseDumpsysPrivateDnsBroken(dump.output) else null
        }.getOrNull()

        val probeOk: Boolean? = if (probeNow && writeOk && !readPermDenied) {
            runDnsResolutionProbe().first
        } else {
            null
        }

        val verification = PrivateDnsPolicy.classifyVerification(
            expectedMode = expectedMode,
            expectedSpecifier = expectedSpecifier,
            readMode = readMode,
            readSpecifier = readSpec,
            activeNetworkPrivateDns = activePrivateDns,
            dumpsysBroken = dumpsysBroken,
            probeOk = probeOk,
            writeOk = writeOk,
            permissionDenied = readPermDenied,
        )

        val safeDetail = buildString {
            if (writeDetail.isNotEmpty()) append(writeDetail) else append("read")
            append(",exit=").append(writeExitCode)
            append(",lp=").append(activePrivateDns?.toString() ?: "null")
            append(",broken=").append(dumpsysBroken?.toString() ?: "null")
            append(",probe=").append(probeOk?.toString() ?: "skip")
        }

        return JSONObject().apply {
            put("ok", writeOk && !readPermDenied)
            put("mode", readMode ?: JSONObject.NULL)
            put("specifier", readSpec ?: JSONObject.NULL)
            put("activePrivateDns", activePrivateDns ?: JSONObject.NULL)
            put("activeServerName", activeServerName ?: JSONObject.NULL)
            put("dumpsysBroken", dumpsysBroken ?: JSONObject.NULL)
            put("probeOk", probeOk ?: JSONObject.NULL)
            put("verificationState", verification.name)
            put("detail", safeDetail)
        }
    }

    /** Harmless resolution probe against a fixed neutral hostname; never logs queries or domains. */
    private fun runDnsResolutionProbe(): Pair<Boolean, Long> {
        val start = System.currentTimeMillis()
        val executor = Executors.newSingleThreadExecutor()
        return try {
            val future = executor.submit<Boolean> {
                runCatching {
                    InetAddress.getAllByName(PrivateDnsPolicy.PROBE_HOST).isNotEmpty()
                }.getOrDefault(false)
            }
            val ok = future.get(3_000L, TimeUnit.MILLISECONDS)
            ok to (System.currentTimeMillis() - start).coerceAtLeast(0L)
        } catch (_: Throwable) {
            false to (System.currentTimeMillis() - start).coerceAtLeast(0L)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun isPermissionDenied(output: String): Boolean {
        val lower = output.lowercase()
        return lower.contains("securityexception") ||
            lower.contains("permission denial") ||
            lower.contains("not allowed") ||
            lower.contains("write_secure_settings")
    }

    override fun destroy() {
        exitProcess(0)
    }

    private data class ParsedBoolState(val exitCode: Int, val raw: String, val parsed: Boolean?)

    private fun readChain3State(): ParsedBoolState {
        val res = runShell(4, "/system/bin/cmd", "connectivity", "get-chain3-enabled")
        val parsed = if (res.exitCode == 0) FirewallCommandParser.parseChain3Enabled(res.output) else null
        return ParsedBoolState(res.exitCode, res.output.trim(), parsed)
    }

    private fun readPkgNetworking(pkg: String, userId: Int, useUserFlag: Boolean): ParsedBoolState {
        val args = buildList {
            add("/system/bin/cmd")
            add("connectivity")
            add("get-package-networking-enabled")
            if (useUserFlag) {
                add("--user")
                add(userId.toString())
            }
            add(pkg)
        }
        val res = runShell(4, *args.toTypedArray())
        val parsed = if (res.exitCode == 0) {
            FirewallCommandParser.parsePackageNetworkingEnabled(res.output, pkg)
        } else null
        return ParsedBoolState(res.exitCode, res.output.trim(), parsed)
    }

    private fun readTrafficController(): TrafficControllerSnapshot {
        val res = runShell(6, "/system/bin/dumpsys", "connectivity", "trafficcontroller")
        return if (res.exitCode == 0) {
            FirewallCommandParser.parseTrafficController(res.output)
        } else {
            TrafficControllerSnapshot(readable = false, formatLabel = "exit_${res.exitCode}")
        }
    }

    /** Read-only reflective check of hidden `ConnectivityManager.setUidFirewallRule`. Never invokes it. */
    private fun probeConnectivityManagerMethod(): Boolean = runCatching {
        ConnectivityManager::class.java.getMethod(
            "setUidFirewallRule",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        true
    }.getOrDefault(false)

    private fun readBootId(): String {
        val fromProc = runCatching {
            File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (fromProc != null) return fromProc
        return runCatching {
            val cr = shellContext()?.contentResolver ?: return@runCatching ""
            "boot_count_${Settings.Global.getInt(cr, Settings.Global.BOOT_COUNT, -1)}"
        }.getOrDefault("")
    }

    private fun readSemPlatformInt(): Int = runCatching {
        Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
    }.getOrDefault(0)

    private fun errorReply(reason: String): String =
        JSONObject().put("ok", false).put("error", reason).toString()

    private data class ShellResult(val exitCode: Int, val output: String)

    private fun runShell(timeoutSeconds: Long, vararg command: String): ShellResult {
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder(*command)
                .redirectErrorStream(true)
                .start()
            val reader = BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8))
            val builder = StringBuilder()
            val buf = CharArray(2048)
            val maxChars = 256 * 1024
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
