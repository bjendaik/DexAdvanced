package com.dexadvanced.workspace

import com.dexadvanced.shizuku.ShizukuStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceAutoLaunchTest {

    @Test
    fun newDexSessionAutoLaunchesExactlyOnceAndIgnoresDisplayChangesAndSleepWake() {
        val tracker = WorkspaceDexSessionTracker()
        tracker.seedInitialState(dexCurrentlyConnected = false)

        // Enter DeX -> launches once
        val entered = tracker.onDisplayTopologyChanged(
            dexDisplayPresent = true,
            dexDisplayAwake = true,
            hasAutoLaunchProfile = true,
            shizukuStatus = ShizukuStatus.READY,
        )
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, entered.action)
        assertEquals(1L, entered.sessionId)
        tracker.markSessionCompleted(entered.sessionId)

        // Resolution / refresh rate / window resize change -> MUST NOT re-launch
        val resized = tracker.onDisplayTopologyChanged(
            dexDisplayPresent = true,
            dexDisplayAwake = true,
            hasAutoLaunchProfile = true,
            shizukuStatus = ShizukuStatus.READY,
        )
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, resized.action)

        // Screen sleeps (display remains present, awake=false) -> NOT a DeX exit
        val slept = tracker.onDisplayTopologyChanged(
            dexDisplayPresent = true,
            dexDisplayAwake = false,
            hasAutoLaunchProfile = true,
            shizukuStatus = ShizukuStatus.READY,
        )
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, slept.action)
        assertTrue(tracker.isDexConnected())

        // Screen wakes up (awake=true) -> STILL same DeX session, MUST NOT re-launch
        val woke = tracker.onDisplayTopologyChanged(
            dexDisplayPresent = true,
            dexDisplayAwake = true,
            hasAutoLaunchProfile = true,
            shizukuStatus = ShizukuStatus.READY,
        )
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, woke.action)
    }

    @Test
    fun exitingDexAndEnteringNewSessionAllowsAutoLaunchAgain() {
        val tracker = WorkspaceDexSessionTracker()
        tracker.seedInitialState(dexCurrentlyConnected = false)

        val first = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, first.action)
        tracker.markSessionCompleted(first.sessionId)

        // Exit DeX
        val exited = tracker.onDisplayTopologyChanged(false, false, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.CANCEL_PENDING, exited.action)
        assertFalse(tracker.isDexConnected())

        // Enter second DeX session
        val second = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, second.action)
        assertEquals(2L, second.sessionId)
    }

    @Test
    fun enablingToggleWhileDexIsAlreadyActiveDoesNotLaunchImmediately() {
        val tracker = WorkspaceDexSessionTracker()
        tracker.seedInitialState(dexCurrentlyConnected = true)

        val toggleOn = tracker.onAutoLaunchSettingChanged(enabled = true)
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, toggleOn.action)

        // Subsequent display event in the same session still does NOT launch
        val sameSession = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, sameSession.action)

        // Exiting and re-entering triggers on the NEXT DeX session
        tracker.onDisplayTopologyChanged(false, false, true, ShizukuStatus.READY)
        val nextSession = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, nextSession.action)
    }

    @Test
    fun waitsForShizukuPassivelyAndLaunchesOnceWhenReady() {
        val tracker = WorkspaceDexSessionTracker()
        tracker.seedInitialState(dexCurrentlyConnected = false)

        val entered = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.DISCONNECTED)
        assertEquals(WorkspaceDexSessionTracker.Action.WAIT_FOR_SHIZUKU, entered.action)
        assertTrue(tracker.isWaitingForShizuku())

        // Shizuku connects later while still in the same DeX session
        val resumed = tracker.onShizukuStatusChanged(
            shizukuStatus = ShizukuStatus.READY,
            dexDisplayPresent = true,
            dexDisplayAwake = true,
            hasAutoLaunchProfile = true,
        )
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, resumed.action)
        assertEquals(entered.sessionId, resumed.sessionId)
        assertFalse(tracker.isWaitingForShizuku())
        tracker.markSessionCompleted(resumed.sessionId)

        // Another Shizuku callback must NOT re-trigger
        val repeat = tracker.onShizukuStatusChanged(ShizukuStatus.READY, true, true, true)
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, repeat.action)
    }

    @Test
    fun cancelsPendingShizukuWaitWhenDexExitsOrToggleDisabledOrPermissionDenied() {
        // 1. Cancelled when toggle turned OFF
        val t1 = WorkspaceDexSessionTracker()
        t1.seedInitialState(false)
        t1.onDisplayTopologyChanged(true, true, true, ShizukuStatus.DISCONNECTED)
        assertTrue(t1.isWaitingForShizuku())
        val disabled = t1.onAutoLaunchSettingChanged(enabled = false)
        assertEquals(WorkspaceDexSessionTracker.Action.CANCEL_PENDING, disabled.action)
        assertFalse(t1.isWaitingForShizuku())

        // 2. Cancelled when DeX exits
        val t2 = WorkspaceDexSessionTracker()
        t2.seedInitialState(false)
        t2.onDisplayTopologyChanged(true, true, true, ShizukuStatus.DISCONNECTED)
        val exited = t2.onDisplayTopologyChanged(false, false, true, ShizukuStatus.DISCONNECTED)
        assertEquals(WorkspaceDexSessionTracker.Action.CANCEL_PENDING, exited.action)
        assertFalse(t2.isWaitingForShizuku())

        // 3. Permission denied suppresses auto-launch without waiting
        val t3 = WorkspaceDexSessionTracker()
        t3.seedInitialState(false)
        val denied = t3.onDisplayTopologyChanged(true, true, true, ShizukuStatus.PERMISSION_NEEDED)
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, denied.action)
        assertFalse(t3.isWaitingForShizuku())
    }

    @Test
    fun allSwitchesOffNeverAutoLaunches() {
        val tracker = WorkspaceDexSessionTracker()
        tracker.seedInitialState(false)
        val decision = tracker.onDisplayTopologyChanged(true, true, hasAutoLaunchProfile = false, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, decision.action)
    }

    @Test
    fun autoLaunchReadyDelayIs3000MsAndValidatesTargetDisplaySize() {
        assertEquals(3_000L, WorkspaceAutoLaunchManager.AUTO_LAUNCH_READY_DELAY_MS)

        val valid = LiveDisplayInfo(
            displayId = 4,
            uniqueId = "dex:4",
            name = "External Display",
            kind = DisplayKind.WIRED_DEX,
            widthPx = 1920,
            heightPx = 1080,
            dpi = 160,
            rotation = 0,
            workArea = PixelRect(0, 0, 1920, 1024),
            workAreaSource = "insets_source",
            stateOn = true,
        )
        assertTrue(WorkspaceAutoLaunchManager.hasValidDisplaySize(valid))
        assertFalse(WorkspaceAutoLaunchManager.hasValidDisplaySize(valid.copy(stateOn = false)))
        assertFalse(WorkspaceAutoLaunchManager.hasValidDisplaySize(valid.copy(widthPx = 0)))
        assertFalse(WorkspaceAutoLaunchManager.hasValidDisplaySize(valid.copy(workArea = PixelRect(0, 0, 0, 0))))
    }

    @Test
    fun manualLaunchDuringAutoLaunchWaitCancelsPendingAutoLaunchAndAllowsNextDexSession() {
        val tracker = WorkspaceDexSessionTracker()
        tracker.seedInitialState(dexCurrentlyConnected = false)

        val entered = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, entered.action)
        assertFalse(tracker.isSessionSuppressed(entered.sessionId))

        // Duplicate DeX connected event while delay is pending -> ignored!
        val dup = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, dup.action)

        // User manually launches workspace during the 3000ms wait -> cancels & suppresses this session!
        val override = tracker.onManualLaunchStarted()
        assertEquals(WorkspaceDexSessionTracker.Action.CANCEL_PENDING, override.action)
        assertEquals("manual_launch_override", override.reason)
        assertTrue(tracker.isSessionSuppressed(entered.sessionId))

        // Further display events in the same session still stay suppressed
        val stillSame = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.NONE, stillSame.action)

        // Disconnecting and reconnecting DeX creates a brand new session that auto-launches normally
        val exited = tracker.onDisplayTopologyChanged(false, false, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.CANCEL_PENDING, exited.action)
        val reEntered = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, reEntered.action)
        assertEquals(2L, reEntered.sessionId)
        assertFalse(tracker.isSessionSuppressed(reEntered.sessionId))
    }

    @Test
    fun disconnectDuringAutoLaunchWaitSuppressesPendingSessionAndAllowsReconnect() {
        val tracker = WorkspaceDexSessionTracker()
        tracker.seedInitialState(dexCurrentlyConnected = false)

        val entered = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, entered.action)

        // Disconnect DeX during the 3000ms wait -> cancelled & suppressed!
        val exited = tracker.onDisplayTopologyChanged(false, false, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.CANCEL_PENDING, exited.action)
        assertTrue(tracker.isSessionSuppressed(entered.sessionId))

        // Reconnect in new DeX session -> allowed again
        val reEntered = tracker.onDisplayTopologyChanged(true, true, true, ShizukuStatus.READY)
        assertEquals(WorkspaceDexSessionTracker.Action.START_AUTO_LAUNCH, reEntered.action)
        assertEquals(2L, reEntered.sessionId)
    }
}
