package com.dexadvanced.lab

import android.annotation.SuppressLint
import android.app.Notification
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
import android.os.SystemClock
import com.dexadvanced.notifications.ActivityNotifications
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.shizuku.DiagnosticLog
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ModuleOfferState(
    val installed: Map<String, CatalogPolicy.ModuleRevision> = emptyMap(),
    val updates: Map<String, String> = emptyMap(),
    val installs: Map<String, ModuleCatalog.Entry> = emptyMap(),
    val updateNotes: Map<String, ReleaseNotes> = emptyMap(),
)

internal object ModuleUpdates {
    const val OPEN_MODULES = "com.dexadvanced.app.OPEN_UPDATES"
    private const val JOB_ID = 4171
    private const val NOTIFICATION_ID = 4172
    private const val CHANNEL = "lab_module_updates"

    /** Coalesce app resumes and page entries into one fresh catalog read. */
    private const val CHECK_WINDOW_MS = 60_000L

    /** Foreground cadence; duplicate resume or page-entry checks stay inside the window. */
    const val FOREGROUND_INTERVAL_MS = 5 * 60_000L

    private val lock = Mutex()
    private var lastCheck = -1L
    private val status = MutableStateFlow<LabUpdateInfo?>(null)
    val latest = status.asStateFlow()
    private val offerState = MutableStateFlow(ModuleOfferState())
    val offers = offerState.asStateFlow()

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val spec = JobInfo.Builder(JOB_ID, ComponentName(context, ModuleUpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.HOURS.toMillis(12))
            .build()
        scheduler.schedule(spec)
    }

    /** Catalog checks never stage APKs. On transport failure keep the last verified offer. */
    suspend fun check(context: Context, force: Boolean = false): Result<LabUpdateInfo?> {
        val requestedAt = SystemClock.elapsedRealtime()
        return lock.withLock {
            checkLocked(context, force, requestedAt)
        }
    }

    private suspend fun checkLocked(context: Context, force: Boolean, requestedAt: Long): Result<LabUpdateInfo?> {
        if (lastCheck < 0) evaluateModules(context, ModuleCatalog.cachedModuleIndex(context))
        if (status.value == null) {
            status.value = runCatching { LabUpdateManager.cachedLatest(context) }.getOrNull()
        }
        val completedAt = lastCheck
        if (!force && completedAt >= 0 && requestedAt - completedAt < CHECK_WINDOW_MS) {
            return Result.success(status.value)
        }
        return try {
            val index = runCatching { ModuleCatalog.fetchModuleIndex(context) }.getOrElse { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                DiagnosticLog.record(context, "host", "catalog.module-update-check", error)
                ModuleCatalog.cachedModuleIndex(context)
            }
            currentCoroutineContext().ensureActive()
            evaluateModules(context, index)
            // Automatic and user checks both read the live pointer; the trailing query keeps
            // the GitHub CDN from serving a previous build after a publication.
            val result = LabUpdateManager.fetchLatest(context, refresh = true)
            currentCoroutineContext().ensureActive()
            status.value = result
            Result.success(result)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is kotlinx.coroutines.CancellationException) throw error
            DiagnosticLog.record(context, "host", "catalog.update-check", error)
            Result.failure(error)
        } finally {
            lastCheck = SystemClock.elapsedRealtime()
        }
    }

    /** Policy changed locally; re-evaluate authenticated metadata even while offline. */
    suspend fun policyChanged(context: Context) = lock.withLock {
        val cached = runCatching { LabUpdateManager.cachedLatest(context) }.getOrNull()
        if (cached != null) status.value = cached
        evaluateModules(context, ModuleCatalog.cachedModuleIndex(context))
    }

    @JvmStatic
    fun refreshOffersSync(context: Context) {
        kotlinx.coroutines.runBlocking { runCatching { policyChanged(context) } }
    }

    private fun evaluateModules(context: Context, index: ModuleCatalog.UpdateIndex?) {
        val ids = ModuleRegistry.installedIds(context)
        val installed = ids.mapNotNull { id -> ModuleRegistry.installedRevision(context, id)?.let { id to it } }.toMap()
        val updates = LabUpdateManager.moduleUpdates(context, index, installed)
        val installs = if (index == null) emptyMap() else index.catalog().modules.keys.mapNotNull { id ->
            if (id in ids) return@mapNotNull null
            val spec = ModuleRegistry.find(context, id) ?: return@mapNotNull null
            ModuleCatalog.independentEntry(context, index, spec, null)?.let { id to it }
        }.toMap()
        val updateNotes = updates.keys.mapNotNull { id ->
            index?.catalog()?.modules?.get(id)?.releaseNotes?.let { id to it }
        }.toMap()
        offerState.value = ModuleOfferState(installed, updates, installs, updateNotes)
        // Capture notes from the installed APK even when the update index has since changed.
        val history = ReleaseNotesStore(context)
        history.installedBase()
        for (id in installed.keys) history.installedModule(id)
        runCatching { notify(context, updates) }.onFailure {
            DiagnosticLog.record(context, "host", "catalog.module-update-notice", it)
        }
    }

    @SuppressLint("MissingPermission")
    private fun notify(source: Context, updates: Map<String, String>) {
        val context = AppLocales.localizedContext(source)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (updates.isEmpty()) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        if (!ActivityNotifications.enabled(context, CHANNEL)) return
        val title = context.getString(R.string.module_updates_title)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_DEFAULT))
        val prefs = context.getSharedPreferences("module_update_notices", Context.MODE_PRIVATE)
        val unseen = updates.filter { (id, version) -> version !in prefs.getStringSet(id, emptySet()).orEmpty() }
        val names = updates.keys.mapNotNull { ModuleRegistry.find(context, it)?.title(context) }
            .sorted()
            .joinToString(context.getString(R.string.module_updates_separator))
        if (unseen.isEmpty()) {
            val current = manager.activeNotifications.firstOrNull { it.id == NOTIFICATION_ID }?.notification
            if (current == null || (current.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == names &&
                    current.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title)) return
        }
        val launch = Intent(context, MainActivity::class.java).setAction(OPEN_MODULES)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, NOTIFICATION_ID, launch, PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_lab)
            .setContentTitle(title)
            .setContentText(names)
            .setStyle(Notification.BigTextStyle().bigText(names))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(unseen.isEmpty())
            .build()
        val previous = unseen.mapValues { (id, _) -> prefs.getStringSet(id, emptySet()).orEmpty() }
        if (unseen.isNotEmpty()) {
            val edit = prefs.edit()
            unseen.forEach { (id, version) -> edit.putStringSet(id, previous.getValue(id) + version) }
            // Commit on the worker before Android can show the notice and the user can stop Lab.
            check(edit.commit()) { "Could not save module notification state" }
        }
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (error: RuntimeException) {
            if (previous.isNotEmpty()) {
                val rollback = prefs.edit()
                previous.forEach { (id, versions) -> rollback.putStringSet(id, versions) }
                rollback.commit()
            }
            throw error
        }
    }
}

class ModuleUpdateJob : JobService() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = scope.launch {
            kotlinx.coroutines.withContext(Dispatchers.IO) { ModuleUpdates.check(applicationContext, force = true) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        work = null
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
