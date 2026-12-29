package com.dexadvanced.acceptancebridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.dexadvanced.sdk.CoreContract
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.DiagnosticLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class InstalledHostSnapshot(
    val versionName: String,
    val versionCode: Int,
    val signerSha256: String,
    val preservedSplits: List<String>,
    val splitVersions: Map<String, String>,
    val pendingRecoveries: List<String>,
)

internal sealed class BridgeInstallEvent {
    data class Progress(val percent: Int, val labelEn: String, val labelVi: String) : BridgeInstallEvent()
    data class ConfirmationRequired(val sessionId: Int, val intent: Intent) : BridgeInstallEvent()
    data object Succeeded : BridgeInstallEvent()
    data object Cancelled : BridgeInstallEvent()
    data class Failed(val messageEn: String, val messageVi: String) : BridgeInstallEvent()
}

internal object AcceptanceBridgeInstaller {
    const val ACTION_INSTALL_RESULT = "com.dexadvanced.app.ACCEPTANCE_BRIDGE_INSTALL_RESULT"

    fun inspectHost(context: Context): InstalledHostSnapshot {
        val pm = context.packageManager
        val pkgName = context.packageName
        val pkgInfo = pm.getPackageInfo(pkgName, PackageManager.GET_SIGNING_CERTIFICATES)
        val appInfo = pm.getApplicationInfo(pkgName, 0)
        val signer = singleSignerSha256(pkgInfo)
        val preserved = AcceptanceBridgeLogic.filterPreservedFeatureSplits(appInfo.splitNames)
        val splitVersions = LinkedHashMap<String, String>()
        val names = appInfo.splitNames.orEmpty()
        val dirs = appInfo.splitPublicSourceDirs.orEmpty()
        for (i in names.indices) {
            val id = names[i]
            if (id !in preserved) continue
            val path = dirs.getOrNull(i) ?: continue
            readSplitVersion(File(path), id)?.let { splitVersions[id] = it }
        }
        val pendingRecoveries = runCatching {
            CoreServices.recovery().inspectAll(context)
                .filter { it.pending() }
                .map { "${it.moduleId()}: ${it.title()}" }
        }.getOrDefault(emptyList())
        return InstalledHostSnapshot(
            versionName = pkgInfo.versionName ?: "unknown",
            versionCode = pkgInfo.longVersionCode.toInt(),
            signerSha256 = signer,
            preservedSplits = preserved,
            splitVersions = splitVersions,
            pendingRecoveries = pendingRecoveries,
        )
    }

    suspend fun fetchAndEvaluate(context: Context): Pair<InstalledHostSnapshot, AcceptanceEvaluation> =
        withContext(Dispatchers.IO) {
            val host = inspectHost(context)
            val pointerRaw = readHttpsUtf8(AcceptanceBridgeLogic.ACCEPTANCE_URL)
            val pointerJson = JSONObject(pointerRaw)
            val buildId = pointerJson.optString("buildId")
            val catalogJson = if (AcceptanceBridgeLogic.validBuildId(buildId)) {
                JSONObject(readHttpsUtf8(AcceptanceBridgeLogic.catalogUrl(buildId)))
            } else {
                JSONObject()
            }
            val evaluation = AcceptanceBridgeLogic.evaluateAcceptanceCandidate(
                pointerJson = pointerJson,
                catalogJson = catalogJson,
                currentVersionCode = host.versionCode,
                currentCoreApi = CoreContract.CURRENT.apiVersion(),
                installedSignerSha256 = host.signerSha256,
                deviceSdk = Build.VERSION.SDK_INT,
                installedFeatureSplits = host.preservedSplits,
                installedSplitVersions = host.splitVersions,
            )
            host to evaluation
        }

    fun registerResultReceiver(
        context: Context,
        expectedSessionId: () -> Int,
        onEvent: (BridgeInstallEvent) -> Unit,
    ): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != ACTION_INSTALL_RESULT) return
                val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                val activeId = expectedSessionId()
                if (activeId != -1 && sessionId != -1 && sessionId != activeId) return
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                val statusMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                when (status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirmIntent = if (Build.VERSION.SDK_INT >= 33) {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                        if (confirmIntent != null) {
                            onEvent(BridgeInstallEvent.ConfirmationRequired(sessionId, confirmIntent))
                        } else {
                            onEvent(
                                BridgeInstallEvent.Failed(
                                    "Android requested confirmation but did not provide a confirmation intent.",
                                    "Android yêu cầu xác nhận nhưng không cung cấp hộp thoại xác nhận.",
                                ),
                            )
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> onEvent(BridgeInstallEvent.Succeeded)
                    PackageInstaller.STATUS_FAILURE_ABORTED -> onEvent(BridgeInstallEvent.Cancelled)
                    else -> onEvent(
                        BridgeInstallEvent.Failed(
                            "Android installer returned status $status: ${statusMsg.ifBlank { "unknown error" }}",
                            "Trình cài đặt Android báo lỗi ($status): ${statusMsg.ifBlank { "không rõ nguyên nhân" }}",
                        ),
                    )
                }
            }
        }
        ContextCompat.registerReceiver(
            context.applicationContext,
            receiver,
            IntentFilter(ACTION_INSTALL_RESULT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return receiver
    }

    suspend fun downloadAndCommit(
        context: Context,
        expectedEvaluation: AcceptanceEvaluation,
        onSessionCreated: (Int) -> Unit,
        onEvent: (BridgeInstallEvent) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val stagedFiles = ArrayList<File>()
        val pi = app.packageManager.getPackageInstaller()
        var sessionId = -1
        var committed = false
        try {
            if (app.packageName != AcceptanceBridgeLogic.HOST_PACKAGE) {
                throw SecurityException("Unexpected host package: ${app.packageName}")
            }
            if (!app.packageManager.canRequestPackageInstalls()) {
                throw SecurityException("Install unknown apps permission is not granted")
            }
            if (CoreServices.packageChange().isActive()) {
                throw IllegalStateException("Another module or app package operation is already running")
            }

            onEvent(BridgeInstallEvent.Progress(0, "Verifying Acceptance catalog…", "Đang xác minh catalog Acceptance…"))
            val (host, fresh) = fetchAndEvaluate(app)
            if (host.pendingRecoveries.isNotEmpty()) {
                throw IllegalStateException("Pending system recovery must be restored first")
            }
            if (!fresh.available || fresh.buildId != expectedEvaluation.buildId ||
                fresh.targetVersionCode != expectedEvaluation.targetVersionCode ||
                fresh.baseSha256 != expectedEvaluation.baseSha256
            ) {
                throw IOException(fresh.blockReasonEn ?: "Acceptance catalog changed or became unavailable")
            }

            val totalBytes = maxOf(fresh.totalDownloadBytes, 1L)
            var completedBytes = 0L

            val baseFile = File.createTempFile("acc-base-", ".apk", app.cacheDir).also { stagedFiles.add(it) }
            downloadAndVerifyApk(
                url = AcceptanceBridgeLogic.apkUrl(fresh.buildId, fresh.baseFilename),
                expectedSize = fresh.baseSize,
                expectedSha256 = fresh.baseSha256,
                target = baseFile,
            ) { written ->
                val pct = (((completedBytes + written) * 100L) / totalBytes).toInt().coerceIn(0, 99)
                onEvent(BridgeInstallEvent.Progress(pct, "Downloading Base ${fresh.targetVersionName}…", "Đang tải Base ${fresh.targetVersionName}…"))
            }
            completedBytes += fresh.baseSize
            verifyDownloadedBaseApk(app, baseFile, fresh.targetVersionCode, host.signerSha256)

            val splitFiles = LinkedHashMap<String, File>()
            for (split in fresh.matchedSplits) {
                val splitFile = File.createTempFile("acc-${split.id}-", ".apk", app.cacheDir).also { stagedFiles.add(it) }
                downloadAndVerifyApk(
                    url = AcceptanceBridgeLogic.apkUrl(fresh.buildId, split.filename),
                    expectedSize = split.size,
                    expectedSha256 = split.sha256,
                    target = splitFile,
                ) { written ->
                    val pct = (((completedBytes + written) * 100L) / totalBytes).toInt().coerceIn(0, 99)
                    onEvent(BridgeInstallEvent.Progress(pct, "Downloading ${split.title}…", "Đang tải ${split.title}…"))
                }
                completedBytes += split.size
                verifyApkSignature(splitFile, host.signerSha256)
                verifyDownloadedSplitContract(splitFile, split.id, split.targetVersion)
                splitFiles[split.id] = splitFile
            }

            onEvent(BridgeInstallEvent.Progress(100, "Preparing atomic Android install session…", "Đang chuẩn bị phiên cài đặt đồng bộ của Android…"))
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(app.packageName)
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            sessionId = pi.createSession(params)
            onSessionCreated(sessionId)

            pi.openSession(sessionId).use { session ->
                writeApkToSession(session, "base.apk", baseFile)
                for ((splitId, file) in splitFiles) {
                    writeApkToSession(session, "$splitId.apk", file)
                }
                val callbackIntent = Intent(ACTION_INSTALL_RESULT).setPackage(app.packageName)
                val statusIntent = PendingIntent.getBroadcast(
                    app,
                    sessionId,
                    callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(statusIntent.intentSender)
                committed = true
            }
        } catch (error: Exception) {
            DiagnosticLog.record(app, AcceptanceBridgeLogic.MODULE_ID, "acceptance.upgrade", error)
            onEvent(
                BridgeInstallEvent.Failed(
                    error.message ?: error.javaClass.simpleName,
                    error.message ?: error.javaClass.simpleName,
                ),
            )
        } finally {
            if (sessionId != -1 && !committed) {
                runCatching { pi.abandonSession(sessionId) }
            }
            stagedFiles.forEach { runCatching { it.delete() } }
        }
    }

    private fun verifyDownloadedBaseApk(
        context: Context,
        baseFile: File,
        expectedVersionCode: Int,
        expectedSignerSha256: String,
    ) {
        verifyApkSignature(baseFile, expectedSignerSha256)
        val archive = context.packageManager.getPackageArchiveInfo(baseFile.absolutePath, 0)
            ?: throw IOException("Downloaded Base APK could not be parsed by Android")
        if (archive.packageName != AcceptanceBridgeLogic.HOST_PACKAGE) {
            throw IOException("Downloaded Base APK has unexpected package: ${archive.packageName}")
        }
        if (archive.longVersionCode.toInt() != expectedVersionCode) {
            throw IOException("Downloaded Base APK versionCode (${archive.longVersionCode}) does not match $expectedVersionCode")
        }
    }

    private fun verifyApkSignature(apkFile: File, expectedSignerSha256: String) {
        val result = com.android.apksig.ApkVerifier.Builder(apkFile)
            .setMinCheckedPlatformVersion(Build.VERSION.SDK_INT)
            .setMaxCheckedPlatformVersion(Build.VERSION.SDK_INT)
            .build()
            .verify()
        val certs = result.signerCertificates
        if (!result.isVerified || certs.size != 1) {
            throw IOException("Invalid APK signature on ${apkFile.name}")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(certs[0].encoded)
        val actual = digest.joinToString("") { "%02x".format(it) }
        if (actual != expectedSignerSha256) {
            throw IOException("APK signing certificate mismatch on ${apkFile.name}")
        }
    }

    private fun verifyDownloadedSplitContract(splitFile: File, splitId: String, expectedVersion: String) {
        val actualVersion = readSplitVersion(splitFile, splitId)
            ?: throw IOException("Downloaded split $splitId is missing embedded module contract")
        if (actualVersion != expectedVersion) {
            throw IOException("Downloaded split $splitId version ($actualVersion) differs from catalog ($expectedVersion)")
        }
    }

    private fun readSplitVersion(apkFile: File, splitId: String): String? = runCatching {
        ZipFile(apkFile).use { zip ->
            val entry = zip.getEntry("assets/dexadvanced/modules/$splitId.json") ?: return null
            val raw = zip.getInputStream(entry).readBytes().toString(StandardCharsets.UTF_8)
            JSONObject(raw).optString("version").ifBlank { null }
        }
    }.getOrNull()

    private fun singleSignerSha256(pkgInfo: android.content.pm.PackageInfo): String {
        val signers = pkgInfo.signingInfo?.apkContentsSigners
            ?: throw SecurityException("Installed package signing info is unavailable")
        if (signers.size != 1) {
            throw SecurityException("Expected exactly one signing certificate")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun readHttpsUtf8(rawUrl: String): String {
        val url = URL("$rawUrl?t=${System.currentTimeMillis()}")
        if (url.protocol != "https") throw IOException("Only HTTPS catalog URLs are allowed")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code while reading $rawUrl")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(16_384)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > AcceptanceBridgeLogic.MAX_METADATA_BYTES) {
                        throw IOException("Catalog metadata exceeds safety limit")
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toString(StandardCharsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadAndVerifyApk(
        url: String,
        expectedSize: Long,
        expectedSha256: String,
        target: File,
        onBytes: (Long) -> Unit,
    ) {
        val parsed = URL(url)
        if (parsed.protocol != "https") throw IOException("Only HTTPS APK URLs are allowed")
        val conn = (parsed.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            useCaches = false
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code while downloading $url")
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            conn.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buf = ByteArray(32_768)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        written += n
                        if (written > expectedSize || written > AcceptanceBridgeLogic.MAX_APK_BYTES) {
                            throw IOException("Downloaded APK exceeds expected size")
                        }
                        digest.update(buf, 0, n)
                        output.write(buf, 0, n)
                        onBytes(written)
                    }
                }
            }
            if (written != expectedSize) {
                throw IOException("Downloaded APK size ($written) does not match expected ($expectedSize)")
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualSha != expectedSha256) {
                throw IOException("Downloaded APK SHA-256 mismatch")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun writeApkToSession(session: PackageInstaller.Session, name: String, file: File) {
        FileInputStream(file).use { input ->
            session.openWrite(name, 0, file.length()).use { output ->
                val buf = ByteArray(32_768)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                }
                session.fsync(output)
            }
        }
    }
}
