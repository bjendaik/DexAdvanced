package com.dexadvanced.lab

import com.dexadvanced.sdk.PackageChange
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.sdk.ResourceCatalog
import com.dexadvanced.sdk.ResourceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class PackageSessionCoordinatorTest {
    private class FakeSessionHost(
        var installed: MutableSet<String> = mutableSetOf("spen", "displaycontrol", "phonemirror"),
    ) : SessionHost {
        var pkg = ModuleRegistry.HOST
        var pending: PendingSession? = null
        val sessions = linkedMapOf<Int, SessionSnapshot>()
        val abandoned = mutableListOf<Int>()
        val recommitted = mutableListOf<Triple<Int, ModulePackageChange.Action, String>>()
        var recommitError: Throwable? = null
        var abandonError: RuntimeException? = null
        val loggedTokens = mutableSetOf<String>()
        val failures = mutableListOf<Pair<String, String>>()
        val cancelled = mutableListOf<String>()
        val events = mutableListOf<String>()
        val confirmations = linkedMapOf<Int, Any>()
        var refreshCount = 0
        var scheduledDelay: Long? = null
        var splitVerification: PendingSession? = null
        var now = 1_000L

        override fun packageName(): String = pkg
        override fun installedIds(): Set<String> = installed.toSet()
        override fun readPending(): PendingSession? = pending
        override fun writePending(pending: PendingSession): Boolean {
            this.pending = pending
            return true
        }
        override fun clearPending(): Boolean {
            pending = null
            return true
        }
        override fun getSessionInfo(sessionId: Int): SessionSnapshot? = sessions[sessionId]
        override fun mySessions(): List<SessionSnapshot> = sessions.values.toList()
        override fun abandonSession(sessionId: Int) {
            abandonError?.let { throw it }
            abandoned += sessionId
            sessions.remove(sessionId)
        }
        override fun recommitSession(
            sessionId: Int,
            action: ModulePackageChange.Action,
            moduleId: String?,
            title: String,
            token: String,
            installedIds: Set<String>,
        ) {
            recommitError?.let { throw it }
            recommitted += Triple(sessionId, action, token)
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(isCommitted = true) }
        }
        override fun hasLoggedToken(token: String): Boolean = token in loggedTokens
        override fun logFailure(request: ModulePackageChange.Operation, message: String, error: Throwable?) {
            loggedTokens += request.token
            failures += request.token to message
        }
        override fun logCancelled(request: ModulePackageChange.Operation) {
            loggedTokens += request.token
            cancelled += request.token
        }
        override fun recordEvent(module: String, event: String) {
            events += "$module:$event"
        }
        override fun rememberConfirmation(sessionId: Int, confirmation: Any) {
            confirmations[sessionId] = confirmation
        }
        override fun discardConfirmation(sessionId: Int) {
            confirmations.remove(sessionId)
        }
        override fun refreshUi() {
            refreshCount++
        }
        override fun scheduleReconcile(delayMillis: Long) {
            scheduledDelay = delayMillis
        }
        override fun scheduleSplitVerification(sessionId: Int, request: ModulePackageChange.Operation) {
            splitVerification = PendingSession(sessionId, request)
        }
        override fun nowMillis(): Long = now
    }

    @Test fun displaySplitUpdateAfterRestartVerifiesOnlyTheUpdatedSplit() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change)
        val request = ModulePackageChange.Operation(
            ModulePackageChange.Action.SPLIT_UPDATE, "displaycontrol", "Display Control",
            stage = ModulePackageChange.Stage.COMMITTING,
            verification = ModulePackageChange.SplitVerification("1.0.1", "a".repeat(64)),
        )
        host.pending = PendingSession(17, request)
        coordinator.resume(host)
        assertTrue(change.isPreparingFor("displaycontrol"))
        assertFalse(change.isPreparingFor("phonemirror"))
        assertEquals(PackageSessionCoordinator.CALLBACK_GRACE_MS, host.scheduledDelay)
        host.now += PackageSessionCoordinator.CALLBACK_GRACE_MS
        coordinator.reconcileActiveSession(host)
        assertEquals(PendingSession(17, request), host.splitVerification)
        assertTrue(host.failures.isEmpty())
        coordinator.finished(host, 17)
        assertNull(host.pending)
        assertEquals("displaycontrol", coordinator.finishedUpdateId)
        assertFalse(change.isPreparing())
    }

    @Test fun nullOrInactiveSessionClearsPendingAndDoesNotStayBusy() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)
        val op = ModulePackageChange.Operation(ModulePackageChange.Action.REMOVE, "spen", "S Pen", "tok-1", stage = ModulePackageChange.Stage.COMMITTING)
        host.pending = PendingSession(101, op)
        host.sessions[101] = SessionSnapshot(101, host.pkg, isActive = false, isCommitted = true)
        host.confirmations[101] = "stale-confirm"

        coordinator.resume(host)

        assertNull(host.pending)
        assertNull(coordinator.currentOperation.value)
        assertFalse(change.isActive)
        assertFalse(host.confirmations.containsKey(101))
        assertFalse(coordinator.hasActiveCommittedSession(host, -1))

        // Also handles missing SessionInfo (null) cleanly
        host.sessions.clear()
        host.pending = PendingSession(102, op.copy(token = "tok-2"))
        coordinator.resume(host)
        assertNull(host.pending)
        assertNull(coordinator.currentOperation.value)
        assertFalse(change.isActive)
    }

    @Test fun uncommittedOrphanSessionIsAbandonedAndDoesNotBlockBusy() {
        val host = FakeSessionHost()
        val coordinator = PackageSessionCoordinator(PackageChange(), sdkInt = 36)
        host.sessions[201] = SessionSnapshot(201, host.pkg, isActive = true, isCommitted = false)
        host.sessions[202] = SessionSnapshot(202, "other.package", isActive = true, isCommitted = true)

        assertFalse(coordinator.hasActiveCommittedSession(host, -1))
        coordinator.resume(host)
        assertEquals(listOf(201), host.abandoned)
        assertTrue(host.sessions.containsKey(202))
    }

    @Test fun recommitIsSkippedWhenSessionIsAlreadyCommittedToPreventSessionFilesInUse() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)
        val op = ModulePackageChange.Operation(ModulePackageChange.Action.REMOVE, "spen", "S Pen", "tok-committed", stage = ModulePackageChange.Stage.COMMITTING)
        host.pending = PendingSession(301, op)
        host.sessions[301] = SessionSnapshot(301, host.pkg, isActive = true, isCommitted = true)

        coordinator.resume(host)

        assertTrue(host.recommitted.isEmpty())
        assertEquals(ModulePackageChange.Stage.COMMITTING, coordinator.currentOperation.value?.stage)
        assertTrue(change.isActive)
        assertTrue(change.isPreparingFor("spen"))
        assertFalse(change.isPreparingFor("displaycontrol"))
        assertTrue(coordinator.hasActiveCommittedSession(host, -1))
    }

    @Test fun recommitRunsOnlyWhenCommittingSessionWasNotYetCommitted() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)
        val op = ModulePackageChange.Operation(ModulePackageChange.Action.UPDATE, null, "Lab", "tok-uncommitted", stage = ModulePackageChange.Stage.COMMITTING)
        host.pending = PendingSession(302, op)
        host.sessions[302] = SessionSnapshot(302, host.pkg, isActive = true, isCommitted = false)

        coordinator.resume(host)

        assertEquals(listOf(Triple(302, ModulePackageChange.Action.UPDATE, "tok-uncommitted")), host.recommitted)
        assertTrue(host.sessions[302]?.isCommitted == true)
        assertTrue(change.isActive)
    }

    @Test fun recommitFailureAbandonsSessionLogsFailureAndUnlocksUi() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)
        val op = ModulePackageChange.Operation(ModulePackageChange.Action.REMOVE, "spen", "S Pen", "tok-recommit-fail", stage = ModulePackageChange.Stage.COMMITTING)
        host.pending = PendingSession(303, op)
        host.sessions[303] = SessionSnapshot(303, host.pkg, isActive = true, isCommitted = false)
        host.recommitError = SecurityException("Session cannot be committed")

        coordinator.resume(host)

        assertEquals(listOf(303), host.abandoned)
        assertNull(host.pending)
        assertNull(coordinator.currentOperation.value)
        assertFalse(change.isActive)
        assertEquals(1, host.failures.size)
        assertTrue(host.refreshCount > 0)
    }

    @Test fun lostCallbackInWarmProcessReconcilesAfterGracePeriodWithoutRacingInFlightResult() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)

        assertTrue(coordinator.begin(ModulePackageChange.Action.REMOVE, "spen", "S Pen", host))
        coordinator.startCommit()
        change.prepareForOwners(setOf("spen"), emptyList())
        coordinator.submitting(host, 401)
        val token = coordinator.currentOperation.value!!.token
        // Session finished/disappeared in Android, callback never delivered
        host.sessions.remove(401)

        // First observation starts grace period, does not fail yet
        coordinator.resume(host)
        assertEquals(PackageSessionCoordinator.CALLBACK_GRACE_MS, host.scheduledDelay)
        assertNotNull(coordinator.currentOperation.value)
        assertTrue(host.failures.isEmpty())

        // Still within grace period
        host.now += 1_000L
        coordinator.reconcileActiveSession(host)
        assertNotNull(coordinator.currentOperation.value)
        assertTrue(host.failures.isEmpty())

        // Past grace period: lost callback detected, cleaned up, failure recorded
        host.now += 2_000L
        coordinator.reconcileActiveSession(host)
        assertNull(coordinator.currentOperation.value)
        assertNull(host.pending)
        assertFalse(change.isActive)
        assertEquals(listOf(token), host.failures.map { it.first })

        // Verify an in-flight callback arriving within grace period cancels reconciliation cleanly
        assertTrue(coordinator.begin(ModulePackageChange.Action.REMOVE, "dexweb", "DeX Web", host))
        coordinator.startCommit()
        change.prepareForOwners(setOf("dexweb"), emptyList())
        coordinator.submitting(host, 402)
        host.sessions.remove(402)
        coordinator.reconcileActiveSession(host)
        coordinator.finished(host, 402)
        host.now += 5_000L
        coordinator.reconcileActiveSession(host)
        assertEquals(1, host.failures.size) // no second failure logged
    }

    @Test fun cancelBeforeAndAfterCleanupWorksCleanly() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)

        // 1. Cancel before cleanup (WORKING)
        assertTrue(coordinator.begin(ModulePackageChange.Action.INSTALL, "dexweb", "DeX Web", host))
        val workingToken = coordinator.currentOperation.value!!.token
        coordinator.cancel(host, workingToken)
        assertEquals(ModulePackageChange.Stage.CANCELLING, coordinator.currentOperation.value?.stage)
        var threw = false
        try {
            coordinator.startCommit()
        } catch (_: CancellationException) {
            threw = true
        }
        assertTrue(threw)
        coordinator.end()
        assertFalse(change.isActive)

        // 2. Cancel after cleanup while WAITING for confirmation
        assertTrue(coordinator.begin(ModulePackageChange.Action.UPDATE, null, "Lab", host))
        coordinator.startCommit()
        change.prepare(emptyList())
        coordinator.submitting(host, 501)
        host.sessions[501] = SessionSnapshot(501, host.pkg, isActive = true, isCommitted = true)
        val op = coordinator.currentOperation.value!!
        assertEquals(
            ModulePackageChange.WaitingResult.ACCEPTED,
            coordinator.waiting(host, 501, op, "confirm-intent"),
        )
        assertTrue(host.confirmations.containsKey(501))

        coordinator.cancel(host, op.token)
        assertEquals(listOf(501), host.abandoned)
        assertFalse(host.confirmations.containsKey(501))
        assertEquals(listOf(op.token), host.cancelled)
        assertNull(host.pending)
        assertNull(coordinator.currentOperation.value)
        assertFalse(change.isActive)
    }

    @Test fun pendingUserActionDuringCancellingSignalsCancelled() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)
        assertTrue(coordinator.begin(ModulePackageChange.Action.INSTALL, "spen", "S Pen", host))
        val op = coordinator.currentOperation.value!!
        coordinator.cancel(host, op.token)
        assertEquals(
            ModulePackageChange.WaitingResult.CANCELLED,
            coordinator.waiting(host, 601, op, "confirm"),
        )
    }

    @Test fun cancelWhenAbandonThrowsForAlreadyGoneSessionStillUnlocks() {
        val host = FakeSessionHost()
        val change = PackageChange()
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)
        assertTrue(coordinator.begin(ModulePackageChange.Action.REMOVE, "spen", "S Pen", host))
        coordinator.startCommit()
        change.prepareForOwners(setOf("spen"), emptyList())
        coordinator.submitting(host, 701)
        val op = coordinator.currentOperation.value!!
        host.sessions[701] = SessionSnapshot(701, host.pkg, isActive = true, isCommitted = true)
        coordinator.waiting(host, 701, op, "confirm")
        // Android already destroyed session 701 and abandon throws SecurityException
        host.sessions.remove(701)
        host.abandonError = SecurityException("Session 701 does not exist")

        coordinator.cancel(host, op.token)

        assertNull(coordinator.currentOperation.value)
        assertNull(host.pending)
        assertFalse(change.isActive)
    }

    @Test fun removalOwnersKeepSharedScreenPowerUntilLastUserIsRemoved() {
        assertEquals(
            setOf("displaycontrol"),
            PackageSessionCoordinator.removalOwners("displaycontrol", setOf("displaycontrol", "phonemirror")),
        )
        assertEquals(
            setOf("phonemirror"),
            PackageSessionCoordinator.removalOwners("phonemirror", setOf("displaycontrol", "phonemirror")),
        )
        assertEquals(
            setOf("phonemirror", "phone-screen"),
            PackageSessionCoordinator.removalOwners("phonemirror", setOf("phonemirror", "spen")),
        )
        assertEquals(
            setOf("displaycontrol", "phone-screen"),
            PackageSessionCoordinator.removalOwners("displaycontrol", setOf("displaycontrol")),
        )
    }

    @Test fun failedRemovalPreservesResourcesAndJournalsAndAllowsRetryWithZeroOrphans() {
        val change = PackageChange()
        val resources = ResourceManager()
        val registry = RecoveryRegistry()
        val host = FakeSessionHost(mutableSetOf("displaycontrol", "phonemirror", "spen"))
        val coordinator = PackageSessionCoordinator(change, sdkInt = 36)

        var shizukuReady = false
        var screenPowerPending = true
        var displayScalePending = true

        resources.acquire("phone-screen", setOf(ResourceCatalog.DISPLAY_PHONE_POWER))
        resources.acquire("spen", setOf(ResourceCatalog.INPUT_VIRTUAL_MOUSE))
        registry.register(object : RecoveryRegistry.Provider {
            override fun moduleId() = "phone-screen"
            override fun canRecoverOnPackageChange() = true
            override fun inspect(context: Any?): List<RecoveryRegistry.Item> =
                if (!screenPowerPending) emptyList()
                else listOf(RecoveryRegistry.Item("sp", "phone-screen", "Screen Power", "Pending", true, shizukuReady, false, ""))
            override fun recover(context: Any?): String {
                check(shizukuReady) { "Shizuku disconnected" }
                screenPowerPending = false
                resources.release("phone-screen")
                return "Restored"
            }
        })
        registry.register(object : RecoveryRegistry.Provider {
            override fun moduleId() = "displaycontrol"
            override fun canRecoverOnPackageChange() = true
            override fun inspect(context: Any?): List<RecoveryRegistry.Item> =
                if (!displayScalePending) emptyList()
                else listOf(RecoveryRegistry.Item("dc", "displaycontrol", "Display Scale", "Pending", true, shizukuReady, false, ""))
            override fun recover(context: Any?): String {
                check(shizukuReady) { "Shizuku disconnected" }
                displayScalePending = false
                return "Restored"
            }
        })

        // 1. Remove displaycontrol while Shizuku is lost -> blocked, preserves journal & shared phone-screen & spen
        assertTrue(coordinator.begin(ModulePackageChange.Action.REMOVE, "displaycontrol", "Display", host))
        coordinator.startCommit()
        val ownersFirst = PackageSessionCoordinator.removalOwners("displaycontrol", host.installed)
        var failed = false
        try {
            change.prepareForOwners(ownersFirst, listOf(PackageChange.Cleanup {
                registry.prepareForOwners(null, ownersFirst)
            }))
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        coordinator.end()
        assertTrue(displayScalePending)
        assertTrue(screenPowerPending)
        assertEquals("phone-screen", resources.ownerOf(ResourceCatalog.DISPLAY_PHONE_POWER))
        assertEquals("spen", resources.ownerOf(ResourceCatalog.INPUT_VIRTUAL_MOUSE))

        // 2. Shizuku reconnects -> retry displaycontrol removal -> succeeds, keeps shared phone-screen & spen
        shizukuReady = true
        assertTrue(coordinator.begin(ModulePackageChange.Action.REMOVE, "displaycontrol", "Display", host))
        coordinator.startCommit()
        change.prepareForOwners(ownersFirst, listOf(PackageChange.Cleanup {
            registry.prepareForOwners(null, ownersFirst)
        }))
        coordinator.submitting(host, 801)
        coordinator.finished(host, 801)
        host.installed.remove("displaycontrol")
        assertFalse(displayScalePending)
        assertTrue(screenPowerPending)
        assertEquals("phone-screen", resources.ownerOf(ResourceCatalog.DISPLAY_PHONE_POWER))
        assertEquals("spen", resources.ownerOf(ResourceCatalog.INPUT_VIRTUAL_MOUSE))

        // 3. Remove phonemirror (now last screen-power owner) -> cleans up shared phone-screen too
        assertTrue(coordinator.begin(ModulePackageChange.Action.REMOVE, "phonemirror", "PhoneMirror", host))
        coordinator.startCommit()
        val ownersLast = PackageSessionCoordinator.removalOwners("phonemirror", host.installed)
        change.prepareForOwners(ownersLast, listOf(PackageChange.Cleanup {
            registry.prepareForOwners(null, ownersLast)
        }))
        coordinator.submitting(host, 802)
        coordinator.finished(host, 802)
        host.installed.remove("phonemirror")
        assertFalse(screenPowerPending)
        assertNull(resources.ownerOf(ResourceCatalog.DISPLAY_PHONE_POWER))
        assertEquals("spen", resources.ownerOf(ResourceCatalog.INPUT_VIRTUAL_MOUSE))

        // 4. Remove spen -> zero orphaned resources, journals, or active PackageChange
        assertTrue(coordinator.begin(ModulePackageChange.Action.REMOVE, "spen", "S Pen", host))
        coordinator.startCommit()
        val ownersSpen = PackageSessionCoordinator.removalOwners("spen", host.installed)
        change.prepareForOwners(ownersSpen, listOf(PackageChange.Cleanup {
            resources.release("spen")
            registry.prepareForOwners(null, ownersSpen)
        }))
        coordinator.submitting(host, 803)
        coordinator.finished(host, 803)
        host.installed.remove("spen")

        assertTrue(resources.snapshot().isEmpty())
        assertTrue(registry.inspectAll(null).isEmpty())
        assertFalse(change.isActive)
        assertNull(coordinator.currentOperation.value)
        assertNull(host.pending)
    }

    @Test fun processKilledMidRemovalResumesCorrectlyThroughWaitingAndFinish() {
        val host = FakeSessionHost(mutableSetOf("spen", "bypass"))
        // Process 1 starts removal, cleans up, records COMMITTING, and commits session 901 before dying
        val change1 = PackageChange()
        val coord1 = PackageSessionCoordinator(change1, sdkInt = 36)
        assertTrue(coord1.begin(ModulePackageChange.Action.REMOVE, "spen", "S Pen", host))
        coord1.startCommit()
        change1.prepareForOwners(setOf("spen"), emptyList())
        coord1.submitting(host, 901)
        val token = coord1.currentOperation.value!!.token
        host.sessions[901] = SessionSnapshot(901, host.pkg, isActive = true, isCommitted = true)

        // Process 2 starts up fresh (new PackageChange & coordinator)
        val change2 = PackageChange()
        val coord2 = PackageSessionCoordinator(change2, sdkInt = 36)
        coord2.resume(host)
        // Must NOT recommit an already-committed session
        assertTrue(host.recommitted.isEmpty())
        assertTrue(change2.isActive)
        assertTrue(change2.isPreparingFor("spen"))
        assertFalse(change2.isPreparingFor("bypass"))

        // Android sends STATUS_PENDING_USER_ACTION -> WAITING
        val op2 = coord2.currentOperation.value!!
        assertEquals(ModulePackageChange.WaitingResult.ACCEPTED, coord2.waiting(host, 901, op2, "confirm"))
        assertEquals(ModulePackageChange.Stage.WAITING, host.pending?.operation?.stage)

        // Process 3 restarts while WAITING, then Android finishes session 901
        val change3 = PackageChange()
        val coord3 = PackageSessionCoordinator(change3, sdkInt = 36)
        coord3.resume(host)
        assertEquals(ModulePackageChange.Stage.WAITING, coord3.currentOperation.value?.stage)
        host.sessions.remove(901)
        coord3.finished(host, 901)
        assertFalse(change3.isActive)
        assertNull(coord3.currentOperation.value)
        assertNull(host.pending)
        assertEquals("spen", coord3.finishedRemovalId)
        assertEquals(1, coord3.revision)
        assertEquals(token, op2.token)
    }
}
