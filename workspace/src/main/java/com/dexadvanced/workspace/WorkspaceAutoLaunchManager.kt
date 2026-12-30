package com.dexadvanced.workspace

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure, deterministic state machine for Samsung DeX session detection and single-shot auto-launch.
 *
 * Key invariants:
 * - A DeX session begins ONLY when DeX display presence transitions from disconnected -> connected
 *   (not on resolution/refresh-rate changes, screen sleep/wake while connected, Activity recreation,
 *   or Compose recomposition).
 * - Launches at most ONCE per DeX session.
 * - Enabling auto-launch while DeX is already active arms ONLY the next DeX session (never interrupts
 *   an active DeX session).
 * - If Shizuku is disconnected when a new DeX session starts, waits passively for Shizuku READY
 *   without polling, and cancels immediately if DeX exits or the user turns auto-launch off.
 * - Never auto-launches when Shizuku permission is explicitly denied or UID/version is unsupported.
 */
class WorkspaceDexSessionTracker {
    enum class Action {
        NONE,
        START_AUTO_LAUNCH,
        WAIT_FOR_SHIZUKU,
        CANCEL_PENDING,
    }

    data class Decision(
        val action: Action,
        val sessionId: Long,
        val reason: String,
    )

    private var initialized: Boolean = false
    private var dexConnected: Boolean = false
    private var currentSessionId: Long = 0L
    private var handledSessionId: Long = -1L
    private var waitingForShizukuSessionId: Long = -1L
    private var launchInFlightSessionId: Long = -1L

    fun currentSessionId(): Long = currentSessionId
    fun isDexConnected(): Boolean = dexConnected
    fun isWaitingForShizuku(): Boolean = waitingForShizukuSessionId == currentSessionId && dexConnected

    /**
     * Seeds initial presence when process starts.
     * If DeX is already connected at attach time, records the active session as already handled
     * so opening/recreating DexAdvanced inside an ongoing DeX session never unexpectedly relaunches.
     */
    fun seedInitialState(dexCurrentlyConnected: Boolean) {
        if (initialized) return
        initialized = true
        dexConnected = dexCurrentlyConnected
        if (dexCurrentlyConnected) {
            currentSessionId = 1L
            handledSessionId = currentSessionId
        }
    }

    /**
     * Called when the user toggles auto-launch ON/OFF.
     * Turning ON while DeX is already connected marks the current session as handled so it only fires
     * on the NEXT DeX session. Turning OFF cancels any pending wait.
     */
    fun onAutoLaunchSettingChanged(enabled: Boolean): Decision {
        if (!enabled) {
            val hadPending = waitingForShizukuSessionId != -1L || launchInFlightSessionId != -1L
            waitingForShizukuSessionId = -1L
            return Decision(
                action = if (hadPending) Action.CANCEL_PENDING else Action.NONE,
                sessionId = currentSessionId,
                reason = "auto_launch_disabled",
            )
        }
        if (dexConnected && handledSessionId != currentSessionId) {
            // Armed for next DeX entry; never abruptly launch into an already active DeX session.
            handledSessionId = currentSessionId
            waitingForShizukuSessionId = -1L
        }
        return Decision(Action.NONE, currentSessionId, "armed_for_next_session")
    }

    /**
     * Evaluates a display topology update.
     * [dexDisplayPresent] must reflect physical/logical presence of a DeX-capable display
     * (true even during screen sleep/wake while the DeX display stays attached; false only when DeX exits).
     * [dexDisplayAwake] indicates at least one DeX-capable display is currently STATE_ON.
     */
    fun onDisplayTopologyChanged(
        dexDisplayPresent: Boolean,
        dexDisplayAwake: Boolean,
        hasAutoLaunchProfile: Boolean,
        shizukuStatus: ShizukuStatus,
    ): Decision {
        if (!initialized) {
            seedInitialState(dexDisplayPresent)
            return Decision(Action.NONE, currentSessionId, "seeded_initial")
        }

        // Case 1: DeX exited (display removed).
        if (!dexDisplayPresent) {
            val wasConnected = dexConnected
            dexConnected = false
            waitingForShizukuSessionId = -1L
            launchInFlightSessionId = -1L
            return if (wasConnected) {
                Decision(Action.CANCEL_PENDING, currentSessionId, "dex_exited")
            } else {
                Decision(Action.NONE, currentSessionId, "dex_still_disconnected")
            }
        }

        // Case 2: New DeX session started (disconnected -> connected).
        if (!dexConnected) {
            dexConnected = true
            currentSessionId += 1L
            waitingForShizukuSessionId = -1L
            launchInFlightSessionId = -1L
            return evaluateSessionLaunch(
                dexDisplayAwake = dexDisplayAwake,
                hasAutoLaunchProfile = hasAutoLaunchProfile,
                shizukuStatus = shizukuStatus,
                trigger = "dex_entered",
            )
        }

        // Case 3: Already in the same DeX session (resolution/refresh/window resize/sleep-wake).
        // Only proceed if this session hasn't been handled yet and was waiting for display wake.
        if (handledSessionId == currentSessionId || launchInFlightSessionId == currentSessionId) {
            return Decision(Action.NONE, currentSessionId, "session_already_handled")
        }
        if (waitingForShizukuSessionId == currentSessionId) {
            return Decision(Action.NONE, currentSessionId, "waiting_for_shizuku")
        }
        if (dexDisplayAwake) {
            return evaluateSessionLaunch(
                dexDisplayAwake = true,
                hasAutoLaunchProfile = hasAutoLaunchProfile,
                shizukuStatus = shizukuStatus,
                trigger = "dex_became_awake",
            )
        }
        return Decision(Action.NONE, currentSessionId, "dex_still_waking")
    }

    /** Called passively when Shizuku binder/permission status changes. */
    fun onShizukuStatusChanged(
        shizukuStatus: ShizukuStatus,
        dexDisplayPresent: Boolean,
        dexDisplayAwake: Boolean,
        hasAutoLaunchProfile: Boolean,
    ): Decision {
        if (!dexConnected || !dexDisplayPresent) {
            waitingForShizukuSessionId = -1L
            return Decision(Action.CANCEL_PENDING, currentSessionId, "shizuku_changed_without_dex")
        }
        if (waitingForShizukuSessionId != currentSessionId) {
            return Decision(Action.NONE, currentSessionId, "no_pending_shizuku_wait")
        }
        if (!hasAutoLaunchProfile) {
            waitingForShizukuSessionId = -1L
            return Decision(Action.CANCEL_PENDING, currentSessionId, "auto_launch_cleared")
        }
        return when (shizukuStatus) {
            ShizukuStatus.READY -> {
                waitingForShizukuSessionId = -1L
                if (!dexDisplayAwake) {
                    // Display still waking; let the upcoming display-on event trigger launch once.
                    Decision(Action.NONE, currentSessionId, "shizuku_ready_waiting_display")
                } else {
                    launchInFlightSessionId = currentSessionId
                    Decision(Action.START_AUTO_LAUNCH, currentSessionId, "shizuku_ready_resumed")
                }
            }
            ShizukuStatus.PERMISSION_NEEDED,
            ShizukuStatus.UNSUPPORTED_UID,
            ShizukuStatus.UNSUPPORTED_VERSION -> {
                // Permission denied or unsupported environment: stop waiting, never retry automatically.
                waitingForShizukuSessionId = -1L
                handledSessionId = currentSessionId
                Decision(Action.CANCEL_PENDING, currentSessionId, "shizuku_denied_or_unsupported")
            }
            ShizukuStatus.DISCONNECTED,
            ShizukuStatus.UNAVAILABLE -> Decision(Action.NONE, currentSessionId, "shizuku_still_disconnected")
        }
    }

    /** Records completion of an auto-launch attempt for [sessionId] so it will never repeat in this session. */
    fun markSessionCompleted(sessionId: Long) {
        if (launchInFlightSessionId == sessionId) {
            launchInFlightSessionId = -1L
        }
        if (sessionId == currentSessionId) {
            handledSessionId = sessionId
            waitingForShizukuSessionId = -1L
        }
    }

    /** Clears in-flight flag if cancelled before launch ran (e.g., DeX disconnected mid-wait). */
    fun markSessionCancelled(sessionId: Long) {
        if (launchInFlightSessionId == sessionId) {
            launchInFlightSessionId = -1L
        }
        if (waitingForShizukuSessionId == sessionId) {
            waitingForShizukuSessionId = -1L
        }
    }

    private fun evaluateSessionLaunch(
        dexDisplayAwake: Boolean,
        hasAutoLaunchProfile: Boolean,
        shizukuStatus: ShizukuStatus,
        trigger: String,
    ): Decision {
        if (!hasAutoLaunchProfile) {
            handledSessionId = currentSessionId
            return Decision(Action.NONE, currentSessionId, "no_auto_launch_profile")
        }
        if (!dexDisplayAwake) {
            return Decision(Action.NONE, currentSessionId, "waiting_display_awake")
        }
        return when (shizukuStatus) {
            ShizukuStatus.READY -> {
                launchInFlightSessionId = currentSessionId
                Decision(Action.START_AUTO_LAUNCH, currentSessionId, trigger)
            }
            ShizukuStatus.DISCONNECTED,
            ShizukuStatus.UNAVAILABLE -> {
                waitingForShizukuSessionId = currentSessionId
                Decision(Action.WAIT_FOR_SHIZUKU, currentSessionId, "waiting_for_shizuku")
            }
            ShizukuStatus.PERMISSION_NEEDED,
            ShizukuStatus.UNSUPPORTED_UID,
            ShizukuStatus.UNSUPPORTED_VERSION -> {
                handledSessionId = currentSessionId
                Decision(Action.NONE, currentSessionId, "shizuku_denied_or_unsupported")
            }
        }
    }
}

/**
 * Event-driven DeX auto-launch coordinator decoupled from Compose UI.
 *
 * Uses Android's passive `DisplayManager.DisplayListener` on `applicationContext` and
 * `ShizukuAccess.observe(...)` (zero polling services, zero foreground services).
 * Works while the DexAdvanced process is alive in foreground or background on any page.
 */
object WorkspaceAutoLaunchManager {
    private const val READINESS_MAX_ATTEMPTS = 6
    private const val READINESS_STEP_MS = 500L

    private val lock = Any()
    private val tracker = WorkspaceDexSessionTracker()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var attachedApp: Context? = null
    @Volatile private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile private var shizukuSub: AutoCloseable? = null
    @Volatile private var pendingLaunchJob: Job? = null
    @Volatile private var lastAutoLaunchEvent: String = "idle"

    fun lastDiagnostic(): String = synchronized(lock) {
        "session=${tracker.currentSessionId()},dex=${tracker.isDexConnected()}," +
            "waitingShizuku=${tracker.isWaitingForShizuku()},last=$lastAutoLaunchEvent"
    }

    fun attach(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            if (attachedApp != null) return
            attachedApp = app

            val (present, _) = probeDexDisplayPresence(app)
            tracker.seedInitialState(present)

            val dm = app.getSystemService(DisplayManager::class.java)
            if (dm != null) {
                val listener = object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) = onDisplaysUpdated(app)
                    override fun onDisplayRemoved(displayId: Int) = onDisplaysUpdated(app)
                    override fun onDisplayChanged(displayId: Int) = onDisplaysUpdated(app)
                }
                runCatching {
                    dm.registerDisplayListener(listener, mainHandler)
                    displayListener = listener
                }
            }
            shizukuSub = ShizukuAccess.observe { status ->
                onShizukuUpdated(app, status)
            }
            lastAutoLaunchEvent = "attached(dex=$present)"
        }
    }

    fun detach() {
        synchronized(lock) {
            pendingLaunchJob?.cancel()
            pendingLaunchJob = null
            val app = attachedApp
            val listener = displayListener
            if (app != null && listener != null) {
                runCatching {
                    app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener)
                }
            }
            displayListener = null
            runCatching { shizukuSub?.close() }
            shizukuSub = null
            attachedApp = null
            lastAutoLaunchEvent = "detached"
        }
    }

    fun onAutoLaunchSettingChanged(context: Context, enabled: Boolean) {
        val app = context.applicationContext ?: context
        attach(app)
        val decision = synchronized(lock) {
            val (present, _) = probeDexDisplayPresence(app)
            // Keep tracker presence fresh in case setting changed right after attach.
            tracker.seedInitialState(present)
            tracker.onAutoLaunchSettingChanged(enabled)
        }
        if (decision.action == WorkspaceDexSessionTracker.Action.CANCEL_PENDING) {
            cancelPendingLaunch(decision.sessionId, decision.reason)
        }
        lastAutoLaunchEvent = decision.reason
    }

    fun onDisplaysUpdated(context: Context) {
        val app = context.applicationContext ?: context
        val (present, awake) = probeDexDisplayPresence(app)
        val hasProfile = loadSavedAutoLaunchProfile(app) != null
        val shizukuStatus = ShizukuAccess.status()

        val decision = synchronized(lock) {
            tracker.onDisplayTopologyChanged(
                dexDisplayPresent = present,
                dexDisplayAwake = awake,
                hasAutoLaunchProfile = hasProfile,
                shizukuStatus = shizukuStatus,
            )
        }
        handleDecision(app, decision)
    }

    fun onShizukuUpdated(context: Context, status: ShizukuStatus) {
        val app = context.applicationContext ?: context
        val (present, awake) = probeDexDisplayPresence(app)
        val hasProfile = loadSavedAutoLaunchProfile(app) != null

        val decision = synchronized(lock) {
            tracker.onShizukuStatusChanged(
                shizukuStatus = status,
                dexDisplayPresent = present,
                dexDisplayAwake = awake,
                hasAutoLaunchProfile = hasProfile,
            )
        }
        handleDecision(app, decision)
    }

    private fun handleDecision(app: Context, decision: WorkspaceDexSessionTracker.Decision) {
        when (decision.action) {
            WorkspaceDexSessionTracker.Action.NONE -> Unit
            WorkspaceDexSessionTracker.Action.WAIT_FOR_SHIZUKU -> {
                lastAutoLaunchEvent = "waiting_shizuku(s=${decision.sessionId})"
                DiagnosticLog.event(WorkspaceClient.MODULE_ID, "autolaunch.wait_shizuku")
            }
            WorkspaceDexSessionTracker.Action.CANCEL_PENDING -> {
                cancelPendingLaunch(decision.sessionId, decision.reason)
            }
            WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH -> {
                startAutoLaunchJob(app, decision.sessionId, decision.reason)
            }
        }
    }

    private fun cancelPendingLaunch(sessionId: Long, reason: String) {
        synchronized(lock) {
            pendingLaunchJob?.cancel()
            pendingLaunchJob = null
            tracker.markSessionCancelled(sessionId)
            lastAutoLaunchEvent = "cancelled:$reason"
        }
    }

    private fun startAutoLaunchJob(app: Context, sessionId: Long, reason: String) {
        synchronized(lock) {
            if (pendingLaunchJob?.isActive == true) return
            lastAutoLaunchEvent = "scheduled:$reason(s=$sessionId)"
            pendingLaunchJob = scope.launch {
                try {
                    runBoundedAutoLaunch(app, sessionId)
                } catch (_: CancellationException) {
                    synchronized(lock) { tracker.markSessionCancelled(sessionId) }
                } catch (t: Throwable) {
                    DiagnosticLog.report(app, WorkspaceClient.MODULE_ID, "autolaunch.error", t)
                    synchronized(lock) {
                        tracker.markSessionCompleted(sessionId)
                        lastAutoLaunchEvent = "error:${t.javaClass.simpleName}"
                    }
                }
            }
        }
    }

    private suspend fun runBoundedAutoLaunch(app: Context, sessionId: Long) {
        // Always read the persisted saved profile (never UI selection or unsaved draft).
        val savedProfile = loadSavedAutoLaunchProfile(app)
        if (savedProfile == null) {
            synchronized(lock) {
                tracker.markSessionCompleted(sessionId)
                lastAutoLaunchEvent = "skipped:no_saved_profile"
            }
            return
        }

        // Bounded readiness check: wait for DeX display and shell workspace to stabilize.
        var ready = false
        for (attempt in 1..READINESS_MAX_ATTEMPTS) {
            val (present, awake) = probeDexDisplayPresence(app)
            if (!present || loadSavedAutoLaunchProfile(app)?.id != savedProfile.id) {
                synchronized(lock) {
                    tracker.markSessionCancelled(sessionId)
                    lastAutoLaunchEvent = "aborted_during_settle"
                }
                return
            }
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                synchronized(lock) {
                    tracker.markSessionCancelled(sessionId)
                    lastAutoLaunchEvent = "aborted_shizuku_lost"
                }
                return
            }
            if (awake) {
                val liveDisplays = WorkspaceLauncher.readLiveDisplays(app)
                val resolved = WorkspaceDisplayResolver.resolveTargetDisplay(savedProfile.targetDisplay, liveDisplays)
                if (resolved.status == WorkspaceDisplayResolver.ResolveStatus.RESOLVED && resolved.display != null) {
                    val caps = WorkspaceClient.probeCapabilities(app, resolved.display.displayId)
                    if (caps.shizukuConnected && caps.dumpsysActivitiesReadable) {
                        // Brief settle after display + dumpsys confirm readiness on a fresh DeX entry.
                        if (attempt == 1) delay(600L)
                        ready = true
                        break
                    }
                }
            }
            delay(READINESS_STEP_MS)
        }

        // Re-verify DeX presence and saved toggle right before launching.
        val finalProfile = loadSavedAutoLaunchProfile(app)
        val (stillPresent, stillAwake) = probeDexDisplayPresence(app)
        if (!ready || !stillPresent || !stillAwake || finalProfile == null || finalProfile.id != savedProfile.id) {
            synchronized(lock) {
                tracker.markSessionCompleted(sessionId)
                lastAutoLaunchEvent = if (!ready) "skipped:dex_not_ready" else "skipped:state_changed"
            }
            return
        }

        DiagnosticLog.event(WorkspaceClient.MODULE_ID, "autolaunch.start:s$sessionId")
        val exec = WorkspaceLauncher.launchProfile(app, finalProfile)
        synchronized(lock) {
            tracker.markSessionCompleted(sessionId)
            lastAutoLaunchEvent = when (exec) {
                is WorkspaceLauncher.LaunchExecutionResult.Completed -> {
                    WorkspaceController.recordLaunchReport(exec.report)
                    "launched:${exec.report.results.size}@d${exec.report.targetDisplayId}"
                }
                is WorkspaceLauncher.LaunchExecutionResult.Blocked ->
                    "blocked:${exec.reason.javaClass.simpleName}"
            }
        }
    }

    private fun loadSavedAutoLaunchProfile(app: Context): WorkspaceProfile? {
        val state = WorkspaceStore.load(app)
        val id = state.autoLaunchProfileId ?: return null
        return state.profiles.firstOrNull {
            it.id == id && it.apps.isNotEmpty() && it.apps.size <= MAX_APPS_PER_PROFILE
        }
    }

    /**
     * Checks whether any DeX-capable secondary display is present (even if temporarily asleep)
     * and whether at least one is awake (`STATE_ON`).
     * Uses Android's `DisplayManager` directly so detection works even before Shizuku binds.
     */
    internal fun probeDexDisplayPresence(context: Context): Pair<Boolean, Boolean> {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return false to false
        val displays = dm.displays ?: return false to false
        var anyPresent = false
        var anyAwake = false
        for (display in displays) {
            val id = display.displayId
            if (id <= Display.DEFAULT_DISPLAY) continue
            val name = display.name.orEmpty()
            if (name.contains("phonemirror", ignoreCase = true) || name.contains("scrcpy", ignoreCase = true)) {
                continue
            }
            anyPresent = true
            if (display.state == Display.STATE_ON) {
                anyAwake = true
            }
        }
        return anyPresent to anyAwake
    }
}
