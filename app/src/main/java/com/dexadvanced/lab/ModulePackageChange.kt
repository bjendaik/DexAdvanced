package com.dexadvanced.lab

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.PackageChange
import com.dexadvanced.shizuku.DexSessionInUseException
import com.dexadvanced.shizuku.DexSessionScale
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException

internal data class SessionSnapshot(
    val sessionId: Int,
    val appPackageName: String?,
    val isActive: Boolean,
    val isCommitted: Boolean,
)

internal data class PendingSession(
    val sessionId: Int,
    val operation: ModulePackageChange.Operation,
)

internal interface SessionHost {
    fun packageName(): String
    fun installedIds(): Set<String>
    fun readPending(): PendingSession?
    fun writePending(pending: PendingSession): Boolean
    fun clearPending(): Boolean
    fun getSessionInfo(sessionId: Int): SessionSnapshot?
    fun mySessions(): List<SessionSnapshot>
    fun abandonSession(sessionId: Int)
    fun recommitSession(
        sessionId: Int,
        action: ModulePackageChange.Action,
        moduleId: String?,
        title: String,
        token: String,
        installedIds: Set<String>,
    )
    fun hasLoggedToken(token: String): Boolean
    fun logFailure(request: ModulePackageChange.Operation, message: String, error: Throwable?)
    fun logCancelled(request: ModulePackageChange.Operation)
    fun recordEvent(module: String, event: String)
    fun rememberConfirmation(sessionId: Int, confirmation: Any)
    fun discardConfirmation(sessionId: Int)
    fun refreshUi()
    fun scheduleReconcile(delayMillis: Long)
    fun scheduleSplitVerification(sessionId: Int, request: ModulePackageChange.Operation)
    fun nowMillis(): Long
}

/**
 * Pure-logic coordinator for PackageInstaller session lifecycle, resume, recommit, cancellation,
 * and lost-callback reconciliation. Separated from Android static singletons for JVM unit testing.
 */
internal class PackageSessionCoordinator(
    private val change: PackageChange,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) {
    @Volatile var committedSession: Int = -1
        private set
    @Volatile var revision: Int = 0
        private set
    @Volatile var finishedRemovalId: String? = null
        private set
    @Volatile var finishedUpdateId: String? = null
        private set
    private var inactiveObservedAt: Long? = null
    private var verifyingSplit = false

    val currentOperation = MutableStateFlow<ModulePackageChange.Operation?>(null)

    @Synchronized fun begin(
        action: ModulePackageChange.Action,
        moduleId: String?,
        title: String,
        host: SessionHost?,
    ): Boolean {
        if (!change.begin()) return false
        inactiveObservedAt = null
        currentOperation.value = ModulePackageChange.Operation(action, moduleId, title)
        host?.refreshUi()
        return true
    }

    @Synchronized fun downloadProgress(percent: Int?) {
        val current = currentOperation.value ?: return
        ensureRunning()
        if (current.percent == percent) return
        currentOperation.value = current.copy(percent = percent)
    }

    @Synchronized fun ensureRunning() {
        if (currentOperation.value?.stage == ModulePackageChange.Stage.CANCELLING) {
            throw CancellationException()
        }
    }

    @Synchronized fun startCommit() {
        ensureRunning()
        currentOperation.value?.let {
            currentOperation.value = it.copy(stage = ModulePackageChange.Stage.COMMITTING, percent = null)
        }
    }

    @Synchronized fun expectSplit(version: String, hash: String) {
        val request = checkNotNull(currentOperation.value)
        check(request.action == ModulePackageChange.Action.SPLIT_UPDATE)
        currentOperation.value = request.copy(verification = ModulePackageChange.SplitVerification(version, hash))
    }

    @Synchronized fun submitting(host: SessionHost, sessionId: Int) {
        committedSession = sessionId
        inactiveObservedAt = null
        saveSession(host, sessionId, checkNotNull(currentOperation.value))
    }

    @Synchronized fun waiting(
        host: SessionHost,
        sessionId: Int,
        data: ModulePackageChange.Operation,
        confirmation: Any,
    ): ModulePackageChange.WaitingResult {
        if (currentOperation.value == null) resume(host)
        val ongoing = currentOperation.value
        if (ongoing != null && ongoing.token != data.token) return ModulePackageChange.WaitingResult.IGNORED
        if (ongoing != null && ongoing.stage == ModulePackageChange.Stage.CANCELLING) {
            return ModulePackageChange.WaitingResult.CANCELLED
        }
        if (host.hasLoggedToken(data.token)) return ModulePackageChange.WaitingResult.IGNORED
        committedSession = sessionId
        inactiveObservedAt = null
        val waiting = (ongoing ?: data).copy(stage = ModulePackageChange.Stage.WAITING)
        saveSession(host, sessionId, waiting)
        currentOperation.value = waiting
        host.rememberConfirmation(sessionId, confirmation)
        return ModulePackageChange.WaitingResult.ACCEPTED
    }

    @Synchronized fun cancel(host: SessionHost, token: String) {
        val request = currentOperation.value?.takeIf { it.token == token && it.canCancel } ?: return
        currentOperation.value = request.copy(stage = ModulePackageChange.Stage.CANCELLING, percent = null)
        if (request.stage != ModulePackageChange.Stage.WAITING) return
        val id = committedSession
        try {
            host.abandonSession(id)
            host.discardConfirmation(id)
            host.logCancelled(request)
            finished(host, id)
        } catch (error: RuntimeException) {
            val info = runCatching { host.getSessionInfo(id) }.getOrNull()
            if (info == null || !info.isActive) {
                host.discardConfirmation(id)
                if (!host.hasLoggedToken(request.token)) {
                    host.logCancelled(request)
                }
                finished(host, id)
                host.refreshUi()
            } else {
                currentOperation.value = request
                host.recordEvent(request.moduleId ?: "host", "package.cancel-rejected:${error.javaClass.simpleName}")
            }
        }
    }

    @Synchronized fun resume(host: SessionHost) {
        if (currentOperation.value != null) {
            reconcileActiveSession(host)
            return
        }
        val pending = host.readPending() ?: run {
            abandonOrphanUncommittedSessions(host)
            return
        }
        val session = pending.sessionId
        val request = pending.operation
        val info = runCatching { host.getSessionInfo(session) }.getOrNull()
        // A completed or abandoned session still has SessionInfo for a while. Resuming it
        // would keep every split busy after the package change already ended.
        val canResumeSplit = request.action == ModulePackageChange.Action.SPLIT_UPDATE &&
            request.stage == ModulePackageChange.Stage.COMMITTING && info != null && !info.isCommitted
        if (!canResumeSplit && (info == null || !info.isActive)) {
            if (request.action == ModulePackageChange.Action.SPLIT_UPDATE && !host.hasLoggedToken(request.token)) {
                if (!change.begin()) return
                change.resumePreparation(setOf(checkNotNull(request.moduleId)))
                currentOperation.value = request
                committedSession = session
                reconcileActiveSession(host)
                return
            }
            host.clearPending()
            host.discardConfirmation(session)
            committedSession = -1
            inactiveObservedAt = null
            host.recordEvent(request.moduleId ?: "host", "package.resume.cleared")
            abandonOrphanUncommittedSessions(host)
            return
        }
        if (host.hasLoggedToken(request.token)) {
            runCatching { host.abandonSession(session) }
            host.clearPending()
            host.discardConfirmation(session)
            committedSession = -1
            inactiveObservedAt = null
            abandonOrphanUncommittedSessions(host)
            return
        }
        if (!change.begin()) return
        val installed = host.installedIds()
        val owners = when (request.action) {
            ModulePackageChange.Action.REMOVE -> removalOwners(checkNotNull(request.moduleId), installed)
            ModulePackageChange.Action.SPLIT_UPDATE -> setOf(checkNotNull(request.moduleId))
            else -> emptySet()
        }
        if (request.action != ModulePackageChange.Action.INSTALL || sdkInt < 34) {
            change.resumePreparation(owners)
        }
        committedSession = session
        inactiveObservedAt = null
        currentOperation.value = request
        if (request.stage == ModulePackageChange.Stage.COMMITTING && info?.isCommitted == false) {
            recommit(host, session, request, installed)
        }
    }

    @Synchronized fun reconcileActiveSession(host: SessionHost) {
        val request = currentOperation.value ?: return
        val sessionId = committedSession
        if (sessionId == -1 || request.stage == ModulePackageChange.Stage.WORKING || verifyingSplit) return
        val info = runCatching { host.getSessionInfo(sessionId) }.getOrNull()
        if (info != null && info.isActive) {
            inactiveObservedAt = null
            return
        }
        val now = host.nowMillis()
        val firstObserved = inactiveObservedAt ?: now.also {
            inactiveObservedAt = it
            host.scheduleReconcile(CALLBACK_GRACE_MS)
            return
        }
        if (now - firstObserved < CALLBACK_GRACE_MS) {
            host.scheduleReconcile(CALLBACK_GRACE_MS - (now - firstObserved))
            return
        }
        if (!host.hasLoggedToken(request.token)) {
            if (request.action == ModulePackageChange.Action.SPLIT_UPDATE) {
                verifyingSplit = true
                host.scheduleSplitVerification(sessionId, request)
                return
            }
            host.logFailure(request, "PackageInstaller callback was not delivered for session $sessionId", null)
        }
        host.discardConfirmation(sessionId)
        finished(host, sessionId)
        host.refreshUi()
    }

    @Synchronized fun finished(host: SessionHost, sessionId: Int) {
        val saved = host.readPending()
        if (saved != null && saved.sessionId == sessionId) {
            host.clearPending()
        }
        if (committedSession == sessionId) end()
    }

    @Synchronized fun end() {
        committedSession = -1
        inactiveObservedAt = null
        verifyingSplit = false
        val hadPreparing = change.isPreparing
        val request = currentOperation.value
        currentOperation.value = null
        change.end()
        if (hadPreparing) {
            finishedRemovalId = request?.takeIf { it.action == ModulePackageChange.Action.REMOVE }?.moduleId
            finishedUpdateId = request?.takeIf { it.action == ModulePackageChange.Action.SPLIT_UPDATE }?.moduleId
            revision++
        }
    }

    fun hasActiveCommittedSession(host: SessionHost, finishedSessionId: Int): Boolean {
        val pkg = host.packageName()
        return runCatching {
            host.mySessions().any { session ->
                pkg == session.appPackageName &&
                    session.sessionId != finishedSessionId &&
                    session.isActive &&
                    session.isCommitted
            }
        }.getOrDefault(false)
    }

    // Only sessions that have not yet been committed to Android can safely be committed on resume.
    // Re-committing an already-committed session fails with INSTALL_FAILED_INTERNAL_ERROR: Session files in use.
    private fun recommit(
        host: SessionHost,
        session: Int,
        request: ModulePackageChange.Operation,
        installed: Set<String>,
    ) {
        try {
            host.recommitSession(session, request.action, request.moduleId, request.title, request.token, installed)
        } catch (error: Throwable) {
            if (error !is Exception && error !is LinkageError) throw error
            runCatching { host.abandonSession(session) }
            host.discardConfirmation(session)
            if (!host.hasLoggedToken(request.token)) {
                host.logFailure(request, "Failed to resume commit for session $session", error)
            }
            finished(host, session)
            host.refreshUi()
        }
    }

    private fun abandonOrphanUncommittedSessions(host: SessionHost) {
        val pkg = host.packageName()
        runCatching {
            host.mySessions().forEach { session ->
                if (pkg == session.appPackageName && session.isActive && !session.isCommitted) {
                    runCatching { host.abandonSession(session.sessionId) }
                }
            }
        }
    }

    private fun saveSession(host: SessionHost, session: Int, request: ModulePackageChange.Operation) {
        check(host.writePending(PendingSession(session, request)))
    }

    companion object {
        const val CALLBACK_GRACE_MS = 2_500L
        private val screenPowerModules = setOf("displaycontrol", "phonemirror")

        fun removalOwners(id: String, installed: Set<String>): Set<String> =
            if (id in screenPowerModules && screenPowerModules.none { it != id && it in installed }) {
                setOf(id, DexScreenOffService.RESOURCE_OWNER)
            } else {
                setOf(id)
            }
    }
}

/** The host selects affected splits; feature code owns all cleanup and restoration. */
internal object ModulePackageChange {
    enum class Action { INSTALL, REMOVE, UPDATE, SPLIT_UPDATE }
    enum class Stage { WORKING, COMMITTING, WAITING, CANCELLING }
    enum class WaitingResult { ACCEPTED, IGNORED, CANCELLED }
    class RemovalFailure(val reason: Int, diagnostic: String, cause: Throwable) : IllegalStateException(diagnostic, cause)
    class UpdateCleanupFailure(val moduleId: String, val reason: Int, diagnostic: String, cause: Throwable) : IllegalStateException(diagnostic, cause)

    private const val MAX_UPDATE_CLEANUP_ATTEMPTS = 3
    private const val UPDATE_CLEANUP_RETRY_DELAY_MS = 350L

    data class SplitVerification(val version: String, val hash: String)

    data class Operation @JvmOverloads constructor(
        val action: Action,
        val moduleId: String?,
        val title: String,
        val token: String = UUID.randomUUID().toString(),
        val percent: Int? = null,
        val stage: Stage = Stage.WORKING,
        val verification: SplitVerification? = null,
    ) {
        val canCancel get() = stage == Stage.WORKING || stage == Stage.WAITING
    }

    private val change = CoreServices.packageChange()
    private val coordinator = PackageSessionCoordinator(change)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    val revision: Int get() = coordinator.revision
    val finishedRemovalId: String? get() = coordinator.finishedRemovalId
    val finishedUpdateId: String? get() = coordinator.finishedUpdateId
    val operation = coordinator.currentOperation

    @JvmStatic fun begin(action: Action, moduleId: String?, title: String): Boolean =
        coordinator.begin(action, moduleId, title, null).also { started ->
            if (started) InstallStatusReceiver.refresh()
        }

    @JvmStatic fun downloadProgress(percent: Int?) = coordinator.downloadProgress(percent)

    @JvmStatic fun ensureRunning() = coordinator.ensureRunning()

    @JvmStatic fun startCommit() = coordinator.startCommit()

    @JvmStatic fun expectSplit(version: String, hash: String) = coordinator.expectSplit(version, hash)

    @JvmStatic fun pendingOperation(context: Context, sessionId: Int, token: String): Operation? =
        AndroidSessionHost(context).readPending()?.takeIf {
            it.sessionId == sessionId && it.operation.token == token
        }?.operation

    @JvmStatic
    fun waiting(context: Context, sessionId: Int, data: Operation, confirmation: Intent): WaitingResult =
        coordinator.waiting(AndroidSessionHost(context), sessionId, data, confirmation)

    @JvmStatic fun cancel(context: Context, token: String) =
        coordinator.cancel(AndroidSessionHost(context), token)

    @JvmStatic fun hasActiveCommittedSession(context: Context, finishedSessionId: Int): Boolean =
        coordinator.hasActiveCommittedSession(AndroidSessionHost(context), finishedSessionId)

    @JvmStatic @JvmOverloads
    fun callback(context: Context, action: String, installed: Set<String> = emptySet()): Intent {
        val request = checkNotNull(coordinator.currentOperation.value)
        return callbackFor(context, action, request.action, request.moduleId, request.title, request.token, installed)
    }

    internal fun callbackFor(
        context: Context,
        receiverAction: String,
        action: Action,
        moduleId: String?,
        title: String,
        token: String,
        installed: Set<String>,
    ): Intent = Intent(context, InstallStatusReceiver::class.java).setAction(receiverAction)
        .putExtra(
            InstallStatusReceiver.EXTRA_OPEN_MODULE,
            CatalogPolicy.newSplitToOpen(installed, moduleId.takeIf { action == Action.INSTALL || action == Action.UPDATE }),
        )
        .putExtra("operation_module", moduleId)
        .putExtra("operation_action", action.name)
        .putExtra("operation_title", title)
        .putExtra("operation_token", token)

    @JvmStatic fun fail(context: Context, error: Throwable) {
        val request = coordinator.currentOperation.value ?: return
        val outcome = when {
            error is CancellationException || request.stage == Stage.CANCELLING -> PackageActivityLog.Outcome.CANCELLED
            error is DexSessionInUseException -> PackageActivityLog.Outcome.DEX_ACTIVE
            else -> PackageActivityLog.Outcome.FAILED
        }
        if (outcome == PackageActivityLog.Outcome.FAILED) PackageActivityLog.fail(context, request, error)
        else PackageActivityLog.finish(context, request, outcome, "")
    }

    // A package-wide replacement can stop every split and its UserService.
    @JvmStatic fun prepare(context: Context) {
        val app = context.applicationContext
        val installed = ModuleRegistry.installedIds(app)
        val features = ModuleRegistry.specs(app)
            .filter { it.entryClass != null && it.id in installed }
            .map { spec ->
                checkNotNull(ModuleRegistry.loadFeature(app, spec, installed)) { "Entry point unavailable: ${spec.id}" }
            }
        change.prepare(listOf(PackageChange.Cleanup {
            restoreLegacyScaleIfPending(app)
            runBlocking {
                features.forEach { it.prepareForPackageChange(app) }
                DexScreenOffService.prepareForPackageChange(app)
            }
            CoreServices.recovery().prepareForPackageChange(app)
        }))
    }

    private fun restoreLegacyScaleIfPending(app: Context) {
        if (DexSessionScale.pending(app)) {
            check(DexSessionScale.restoreForRemoval(app)) {
                "Reconnect the original display to verify restoration of its size and density"
            }
        }
    }

    internal fun removalOwners(id: String, installed: Set<String>): Set<String> =
        PackageSessionCoordinator.removalOwners(id, installed)

    private fun isTransientUpdateCleanupFailure(app: Context, id: String, error: Throwable): Boolean {
        if (error is SecurityException || error is CancellationException || error is LinkageError || error is DexSessionInUseException) {
            return false
        }
        val manualRequired = CoreServices.recovery().inspectOwners(app, setOf(id))
            .any { it.pending && (!it.recoverableNow || it.corrupted) }
        if (manualRequired) return false
        val msg = error.message.orEmpty().lowercase()
        if ("shizuku" in msg || "reconnect" in msg || "entry point unavailable" in msg || "corrupt" in msg) {
            return false
        }
        return true
    }

    @JvmStatic fun prepareUpdate(context: Context, id: String) {
        val app = context.applicationContext
        val installed = ModuleRegistry.installedIds(app)
        check(id in installed) { "Module is not installed: $id" }
        val spec = checkNotNull(ModuleRegistry.find(app, id)) { "Unknown module: $id" }
        val owners = setOf(id)
        var phase = R.string.package_remove_services
        try {
            change.prepareForOwners(owners, listOf(PackageChange.Cleanup {
                runBoundedCleanup(app, id) { currentPhase ->
                    phase = R.string.package_remove_services
                    currentPhase(R.string.package_remove_services)
                    if (spec.entryClass != null) {
                        val feature = checkNotNull(ModuleRegistry.loadFeature(app, spec, installed)) {
                            "Entry point unavailable: $id"
                        }
                        runBlocking { feature.prepareForPackageChange(app) }
                    }
                    phase = R.string.package_remove_journal
                    currentPhase(R.string.package_remove_journal)
                    CoreServices.recovery().prepareForOwners(app, owners)
                    phase = R.string.package_remove_resources
                    currentPhase(R.string.package_remove_resources)
                    val remaining = CoreServices.resources().snapshot().filterValues { it in owners }
                    check(remaining.isEmpty()) { "Unreleased resources: ${remaining.keys.joinToString()}" }
                }
            }))
        } catch (error: Throwable) {
            if (error !is Exception && error !is LinkageError) throw error
            if (error is SecurityException || error is CancellationException || error is DexSessionInUseException) throw error
            val manualHints = CoreServices.recovery().inspectOwners(app, owners)
                .filter { it.pending && (!it.recoverableNow || it.corrupted) && it.manualHint.isNotBlank() }
                .joinToString("; ") { it.manualHint }
            val diagnostic = buildString {
                append("Update cleanup of ").append(id).append(": ").append(app.getString(phase))
                append("; Shizuku=").append(ShizukuAccess.status())
                if (manualHints.isNotEmpty()) append("; manual=").append(manualHints)
                error.message?.takeIf(String::isNotBlank)?.let { append("; detail=").append(it) }
            }
            throw UpdateCleanupFailure(id, phase, diagnostic, error)
        }
    }

    internal fun runBoundedCleanup(
        app: Context,
        id: String,
        retryDelayMs: Long = UPDATE_CLEANUP_RETRY_DELAY_MS,
        step: (onPhase: (Int) -> Unit) -> Unit,
    ) {
        var attempt = 0
        while (true) {
            attempt++
            try {
                step { }
                return
            } catch (error: Throwable) {
                if (error !is Exception && error !is LinkageError) throw error
                if (attempt >= MAX_UPDATE_CLEANUP_ATTEMPTS || !isTransientUpdateCleanupFailure(app, id, error)) {
                    throw error
                }
                DiagnosticLog.event(id, "package.update.cleanup-retry:$attempt:${error.javaClass.simpleName}")
                if (retryDelayMs > 0L) {
                    try {
                        Thread.sleep(retryDelayMs)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw interrupted
                    }
                }
            }
        }
    }

    private fun restoreOrDeferLegacyScaleIfPending(app: Context) {
        if (!DexSessionScale.pending(app)) return
        val restored = if (ShizukuAccess.status() == com.dexadvanced.shizuku.ShizukuStatus.READY) {
            runCatching { DexSessionScale.restoreForRemoval(app) }.getOrDefault(false)
        } else {
            false
        }
        if (restored) return
        check(DexSessionScale.canDeferForRemoval(app)) {
            "Reconnect the original display to verify restoration of its size and density"
        }
        DiagnosticLog.event(DexSessionScale.ORIGIN_MODULE, "package.remove.dex-scale-deferred")
    }

    @JvmStatic fun prepareRemoval(context: Context, id: String) {
        val app = context.applicationContext
        val installed = ModuleRegistry.installedIds(app)
        val spec = checkNotNull(ModuleRegistry.find(app, id))
        check(id in installed)
        val owners = removalOwners(id, installed)
        val lastScreenPowerUser = DexScreenOffService.RESOURCE_OWNER in owners
        var phase = R.string.package_remove_services
        try {
            change.prepareForOwners(owners, listOf(PackageChange.Cleanup {
                phase = R.string.package_remove_services
                runBlocking {
                    if (spec.entryClass != null) {
                        val feature = checkNotNull(ModuleRegistry.loadFeature(app, spec, installed)) {
                            "Entry point unavailable: $id"
                        }
                        feature.prepareForRemoval(app)
                    }
                    if (lastScreenPowerUser) {
                        phase = R.string.package_remove_screen_power
                        DexScreenOffService.prepareForRemoval(app)
                    }
                }
                if (id == DexSessionScale.ORIGIN_MODULE) {
                    phase = R.string.package_remove_display_scale
                    restoreOrDeferLegacyScaleIfPending(app)
                }
                phase = R.string.package_remove_journal
                CoreServices.recovery().prepareForRemovalOwners(app, owners)
                phase = R.string.package_remove_resources
                val remaining = CoreServices.resources().snapshot().filterValues { it in owners }
                check(remaining.isEmpty()) { "Unreleased resources: ${remaining.keys.joinToString()}" }
            }))
        } catch (error: Throwable) {
            if (error !is Exception && error !is LinkageError) throw error
            throw RemovalFailure(phase, "Removal of $id: ${app.getString(phase)}; Shizuku=${ShizukuAccess.status()}", error)
        }
    }

    @JvmStatic fun submitting(context: Context, sessionId: Int) =
        coordinator.submitting(AndroidSessionHost(context), sessionId)

    @JvmStatic fun resume(context: Context) =
        coordinator.resume(AndroidSessionHost(context))

    @JvmStatic fun finished(context: Context, sessionId: Int) =
        coordinator.finished(AndroidSessionHost(context), sessionId)

    @JvmStatic fun end() = coordinator.end()

    private class AndroidSessionHost(context: Context) : SessionHost {
        private val app = context.applicationContext
        private val prefs = app.getSharedPreferences("lab_package_session", Context.MODE_PRIVATE)
        private val installer get() = app.packageManager.packageInstaller

        override fun packageName(): String = app.packageName
        override fun installedIds(): Set<String> = ModuleRegistry.installedIds(app)
        override fun readPending(): PendingSession? {
            val raw = prefs.getString("pending", null) ?: return null
            return runCatching {
                val data = JSONObject(raw)
                val session = data.getInt("session")
                val request = Operation(
                    action = Action.valueOf(data.getString("action")),
                    moduleId = data.optString("module").takeIf(String::isNotBlank),
                    title = data.getString("title"),
                    token = data.getString("token"),
                    stage = Stage.valueOf(data.getString("stage")),
                    verification = data.optJSONObject("verification")?.let {
                        SplitVerification(it.getString("version"), it.getString("hash"))
                    },
                )
                PendingSession(session, request)
            }.getOrElse {
                clearPending()
                null
            }
        }

        override fun writePending(pending: PendingSession): Boolean {
            val request = pending.operation
            val data = JSONObject()
                .put("session", pending.sessionId)
                .put("module", request.moduleId)
                .put("action", request.action.name)
                .put("token", request.token)
                .put("title", request.title)
                .put("stage", request.stage.name)
                .put("verification", request.verification?.let {
                    JSONObject().put("version", it.version).put("hash", it.hash)
                })
            return prefs.edit().putString("pending", data.toString()).commit()
        }

        override fun clearPending(): Boolean = prefs.edit().remove("pending").commit()

        override fun getSessionInfo(sessionId: Int): SessionSnapshot? =
            installer.getSessionInfo(sessionId)?.let {
                SessionSnapshot(it.sessionId, it.appPackageName, it.isActive, it.isCommitted)
            }

        override fun mySessions(): List<SessionSnapshot> =
            installer.mySessions.map {
                SessionSnapshot(it.sessionId, it.appPackageName, it.isActive, it.isCommitted)
            }

        override fun abandonSession(sessionId: Int) = installer.abandonSession(sessionId)

        override fun recommitSession(
            sessionId: Int,
            action: Action,
            moduleId: String?,
            title: String,
            token: String,
            installedIds: Set<String>,
        ) {
            installer.openSession(sessionId).use { session ->
                val receiverAction = if (action == Action.UPDATE) {
                    InstallStatusReceiver.ACTION
                } else {
                    InstallStatusReceiver.MODULE_ACTION
                }
                val callback = callbackFor(app, receiverAction, action, moduleId, title, token, installedIds)
                val status = PendingIntent.getBroadcast(
                    app,
                    sessionId,
                    callback,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(status.intentSender)
            }
        }

        override fun hasLoggedToken(token: String): Boolean =
            PackageActivityLog.entries(app).any { it.id == token }

        override fun logFailure(request: Operation, message: String, error: Throwable?) {
            if (error != null) {
                PackageActivityLog.fail(app, request, error)
            } else {
                PackageActivityLog.finish(app, request, PackageActivityLog.Outcome.FAILED, message)
            }
        }

        override fun logCancelled(request: Operation) {
            PackageActivityLog.finish(app, request, PackageActivityLog.Outcome.CANCELLED, "")
        }

        override fun recordEvent(module: String, event: String) {
            DiagnosticLog.event(module, event)
        }

        override fun rememberConfirmation(sessionId: Int, confirmation: Any) =
            InstallStatusReceiver.rememberConfirmation(sessionId, confirmation as Intent)

        override fun discardConfirmation(sessionId: Int) =
            InstallStatusReceiver.discardConfirmation(sessionId)

        override fun refreshUi() = InstallStatusReceiver.refresh()

        override fun scheduleReconcile(delayMillis: Long) {
            mainHandler.postDelayed({ coordinator.reconcileActiveSession(AndroidSessionHost(app)) }, delayMillis)
        }

        override fun scheduleSplitVerification(sessionId: Int, request: Operation) =
            InstallStatusReceiver.recoverSplitResult(app, sessionId, request)

        override fun nowMillis(): Long = System.currentTimeMillis()
    }
}
