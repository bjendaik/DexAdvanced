package com.dexadvanced.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class UpdateState(
    val message: String = "",
    val busy: Boolean = false,
    val readyToInstall: Boolean = false,
    val notes: String = "",
    val availableVersion: String? = null,
)

internal class AppUpdates(private val host: ComponentActivity, private val requestInstallSource: (Intent) -> Unit) {
    var state by mutableStateOf(UpdateState())
        private set
    private var task: Job? = null
    private var pendingApk: File? = null
    val savedApkName: String? get() = pendingApk?.name

    fun restore(apkName: String?) {
        if (apkName == null || !apkName.matches(Regex("release-[A-Za-z0-9_-]+\\.apk"))) return
        pendingApk = File(ReleaseUpdates.directory(host), apkName).takeIf { it.isFile }
        if (pendingApk != null) {
            val version = ReleaseUpdates.cachedVersion(host)
            state = UpdateState("APK đã tải. Bạn có thể tiếp tục cài đặt.", readyToInstall = true,
                notes = if (version == null) "" else ReleaseUpdates.cachedNotes(host), availableVersion = version)
        }
    }

    fun checkOnResume() {
        if (pendingApk != null || task?.isActive == true) return
        ReleaseUpdates.cachedVersion(host)?.let {
            state = UpdateState("Có phiên bản $it.", notes = ReleaseUpdates.cachedNotes(host), availableVersion = it)
            ReleaseUpdates.notify(host, it)
        }
        if (!ReleaseUpdates.shouldCheck(host)) return
        task = host.lifecycleScope.launch {
            try {
                val release = ReleaseUpdates.check(host)
                if (release != null) {
                    state = UpdateState("Có phiên bản ${release.version}.", notes = release.notes, availableVersion = release.version)
                    ReleaseUpdates.notify(host, release.version)
                } else if (state.message.startsWith("Có phiên bản ")) {
                    state = UpdateState()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // A background network error stays silent until the user asks to check.
            }
        }
    }

    fun update() {
        if (state.busy) return
        task?.cancel()
        state = state.copy(message = "Đang kiểm tra cập nhật…", busy = true, readyToInstall = false)
        task = host.lifecycleScope.launch {
            try {
                val existing = pendingApk?.takeIf { it.isFile }
                val apk = existing ?: download()
                if (apk != null) install(apk)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportFailure(error)
            }
        }
    }

    fun resumeInstall() {
        val apk = pendingApk ?: return
        if (!host.packageManager.canRequestPackageInstalls()) {
            state = state.copy(message = "Cho phép nguồn cài đặt trong Android để tiếp tục.", busy = false, readyToInstall = true)
            return
        }
        if (state.busy) return
        state = state.copy(message = "Đang xác minh APK…", busy = true)
        task = host.lifecycleScope.launch {
            try {
                install(apk)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportFailure(error)
            }
        }
    }

    private suspend fun download(): File? {
        val shownVersion = state.availableVersion
        val shownNotes = state.notes
        val release = ReleaseUpdates.check(host)
        if (release == null) {
            state = UpdateState("Bạn đang dùng phiên bản mới nhất.")
            return null
        }
        if (release.notes.isNotBlank() && (release.version != shownVersion || release.notes != shownNotes)) {
            state = UpdateState("Có phiên bản ${release.version}.", notes = release.notes, availableVersion = release.version)
            return null
        }
        val apk = ReleaseUpdates.download(host, release) { percent ->
            state = UpdateState("Đang tải phiên bản ${release.version} · $percent%", busy = true,
                notes = release.notes, availableVersion = release.version)
        }
        pendingApk = apk
        return apk
    }

    private suspend fun install(apk: File) {
        val version = withContext(Dispatchers.IO) { ReleaseUpdates.verifyApk(host, apk) }
        state = state.copy(message = "Đã tải phiên bản $version. Xác nhận cài đặt trong Android.",
            busy = false, readyToInstall = true)
        if (!host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (!host.packageManager.canRequestPackageInstalls()) {
            requestInstallSource(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${host.packageName}")))
            return
        }
        val uri = FileProvider.getUriForFile(host, "${host.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        host.startActivity(intent)
    }

    private fun reportFailure(error: Exception) {
        if (error is InvalidUpdate) {
            pendingApk?.delete()
            pendingApk = null
        }
        val message = when (error) {
            is InvalidUpdate -> error.message.orEmpty()
            is IOException -> "Không tải được bản cập nhật. Hãy kiểm tra kết nối mạng rồi thử lại."
            else -> "Android chưa mở được trình cài đặt. Hãy thử lại."
        }
        state = state.copy(message = message, busy = false, readyToInstall = pendingApk != null)
    }
}

private class InvalidUpdate(message: String) : IOException(message)

internal object ReleaseUpdates {
    const val OPEN_SETTINGS = "com.dexadvanced.app.OPEN_UPDATES"
    private const val REPOSITORY = "bjendaik/DexAdvanced"
    private const val CHANNEL_ID = "software_updates"
    private const val NOTIFICATION_ID = 0x445855
    private const val CHECK_JOB_ID = 0x44554A
    private const val MAX_APK_BYTES = 128L * 1024L * 1024L
    private val versionPattern = Regex("""(\d+)\.(\d+)\.(\d+)""")
    private val digestPattern = Regex("[0-9a-f]{64}")
    private val checkInterval = TimeUnit.HOURS.toMillis(6)

    data class Release(val version: String, val size: Long, val digest: String, val notes: String)

    private data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version): Int =
            compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
    }

    private fun version(text: String): Version? {
        val parts = versionPattern.matchEntire(text)?.groupValues ?: return null
        return Version(
            parts[1].toIntOrNull() ?: return null,
            parts[2].toIntOrNull() ?: return null,
            parts[3].toIntOrNull() ?: return null,
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    fun directory(context: Context) = File(context.cacheDir, "updates")

    fun shouldCheck(context: Context): Boolean {
        val since = System.currentTimeMillis() - prefs(context).getLong("checked", 0)
        return since !in 0 until checkInterval
    }

    fun cachedVersion(context: Context): String? {
        val current = version(BuildConfig.VERSION_NAME) ?: return null
        return prefs(context).getString("available", null)?.takeIf { name -> version(name)?.let { it > current } == true }
    }

    fun cachedNotes(context: Context): String = prefs(context).getString("available_notes", "").orEmpty()

    fun installedNotes(context: Context): String =
        context.resources.openRawResource(R.raw.release_notes).bufferedReader().use { reader ->
            if (reader.readLine() == BuildConfig.VERSION_NAME) reader.readText().trim() else ""
        }

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(CHECK_JOB_ID) != null) return
        val job = JobInfo.Builder(CHECK_JOB_ID, ComponentName(context, UpdateCheckJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.HOURS.toMillis(12))
            .setPersisted(true)
            .build()
        scheduler.schedule(job)
    }

    suspend fun check(context: Context): Release? = withContext(Dispatchers.IO) {
        val current = version(BuildConfig.VERSION_NAME) ?: throw InvalidUpdate("Phiên bản hiện tại không hợp lệ.")
        val json = get("https://api.github.com/repos/$REPOSITORY/releases/latest", "application/vnd.github+json") { connection ->
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        }
        val name = json.optString("tag_name")
        val latest = version(name) ?: throw InvalidUpdate("GitHub trả về số phiên bản không hợp lệ.")
        val release = if (latest > current) readAsset(json, name) else null
        currentCoroutineContext().ensureActive()
        prefs(context).edit().putLong("checked", System.currentTimeMillis())
            .putString("available", release?.version).putString("available_notes", release?.notes).apply()
        release
    }

    private fun readAsset(json: JSONObject, version: String): Release {
        val assets = json.getJSONArray("assets")
        val expected = "DeX-Advanced-$version.apk"
        for (index in 0 until assets.length()) {
            val asset = assets.getJSONObject(index)
            if (asset.optString("name") != expected || asset.optString("state") != "uploaded") continue
            val size = asset.optLong("size")
            val digest = asset.optString("digest").removePrefix("sha256:")
            if (size in 1..MAX_APK_BYTES && digest.matches(digestPattern)) {
                val notes = json.optString("body").lineSequence()
                    .takeWhile { !it.contains("Full Changelog") }
                    .map { it.trim().trimStart('#').trim() }
                    .joinToString("\n").trim().take(3000)
                return Release(version, size, digest, notes)
            }
        }
        throw InvalidUpdate("Bản $version chưa có APK hợp lệ trên GitHub Releases.")
    }

    suspend fun download(context: Context, release: Release, progress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val directory = directory(context)
        directory.mkdirs()
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)
        directory.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        val apk = File.createTempFile("release-", ".apk", directory)
        var complete = false
        try {
            val url = "https://github.com/$REPOSITORY/releases/download/${release.version}/DeX-Advanced-${release.version}.apk"
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var reported = -5
            withContext(Dispatchers.Main) { progress(0) }
            get(url, "application/octet-stream") { connection ->
                connection.inputStream.use { input ->
                    apk.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > release.size) throw InvalidUpdate("Kích thước APK tải xuống không hợp lệ.")
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            val percent = (100 * total / release.size).toInt()
                            if (percent >= reported + 5) {
                                reported = percent
                                withContext(Dispatchers.Main) { progress(percent) }
                            }
                        }
                    }
                }
            }
            val checksum = digest.digest().joinToString("") { "%02x".format(it) }
            if (total != release.size || checksum != release.digest) throw InvalidUpdate("Mã kiểm tra APK không khớp.")
            if (verifyApk(context, apk) != release.version) throw InvalidUpdate("Số phiên bản APK không khớp.")
            currentCoroutineContext().ensureActive()
            complete = true
            apk
        } finally {
            if (!complete) apk.delete()
        }
    }

    private suspend fun <T> get(url: String, accept: String, read: suspend (HttpsURLConnection) -> T): T {
        val connection = URL(url).openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 12_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("User-Agent", "DeXAdvanced/${BuildConfig.VERSION_NAME}")
            if (connection.responseCode != HttpsURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }

    fun verifyApk(context: Context, apk: File): String {
        val packages = context.packageManager
        val candidate = packages.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw InvalidUpdate("Android không đọc được APK tải xuống.")
        val current = packages.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val currentKeys = current.signingInfo?.apkContentsSigners.orEmpty().toSet()
        val candidateKeys = candidate.signingInfo?.apkContentsSigners.orEmpty().toSet()
        if (candidate.packageName != context.packageName || currentKeys.isEmpty() || currentKeys != candidateKeys) {
            throw InvalidUpdate("APK tải xuống có sai tên gói hoặc chữ ký.")
        }
        if (candidate.longVersionCode <= current.longVersionCode) throw InvalidUpdate("APK tải xuống không phải phiên bản mới hơn.")
        return candidate.versionName ?: throw InvalidUpdate("APK thiếu số phiên bản.")
    }

    fun notify(context: Context, version: String) {
        val preferences = prefs(context)
        if (preferences.getString("notified", null) == version) return
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Cập nhật phần mềm", NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val open = Intent(context, MainActivity::class.java).putExtra(OPEN_SETTINGS, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val action = PendingIntent.getActivity(context, NOTIFICATION_ID, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(NOTIFICATION_ID, NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_dex_advanced)
            .setContentTitle("Có bản DeX Advanced $version")
            .setContentText("Mở Cài đặt để cập nhật.")
            .setContentIntent(action)
            .setAutoCancel(true)
            .build())
        preferences.edit().putString("notified", version).apply()
    }
}

class UpdateCheckJob : JobService() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var task: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        task = scope.launch {
            val retry = try {
                ReleaseUpdates.check(applicationContext)?.let { ReleaseUpdates.notify(applicationContext, it.version) }
                false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                true
            }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        return true
    }

    override fun onDestroy() {
        task?.cancel()
        super.onDestroy()
    }
}

class UpdateFileProvider : FileProvider()
