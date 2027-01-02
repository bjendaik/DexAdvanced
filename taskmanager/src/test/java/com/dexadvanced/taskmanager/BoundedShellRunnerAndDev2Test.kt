package com.dexadvanced.taskmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedShellRunnerAndDev2Test {

    @Test
    fun shellRunnerTimesOutStalledCommandPromptly() {
        val res = BoundedShellRunner.run(timeoutMs = 300L, maxChars = 4096, "sleep", "5")
        assertTrue(res.timedOut)
        assertEquals(BoundedShellRunner.EXIT_TIMEOUT, res.exitCode)
        assertTrue("Expected timeout promptly, got ${res.elapsedMs}ms", res.elapsedMs < 2_500L)
    }

    @Test
    fun shellRunnerCapsOutputAndFlagsTruncation() {
        val res = BoundedShellRunner.run(
            timeoutMs = 2_000L,
            maxChars = 50,
            "sh", "-c", "printf '%0200d' 1",
        )
        assertEquals(0, res.exitCode)
        assertFalse(res.timedOut)
        assertTrue(res.truncated)
        assertEquals(50, res.output.length)
    }

    @Test
    fun psParserHandlesToyboxHeaderUsernameAndFallbackColumns() {
        val raw = """
            PID   PPID UID      RSS    VSZ S ARGS
            1200  500  u0_a200  150000 900000 S com.android.chrome
            1201  500  u150_a42 80000  700000 S com.example.work:bg
            1202  500  10300    50000  S com.example.compact
        """.trimIndent()
        val detailed = TaskManagerParsers.parsePsOutputDetailed(raw)
        assertEquals(3, detailed.parsedCount)
        assertEquals(10200, detailed.processes[0].uid)
        assertEquals(0, detailed.processes[0].userId)
        assertEquals(15010042, detailed.processes[1].uid)
        assertEquals(150, detailed.processes[1].userId)
        assertEquals(10300, detailed.processes[2].uid)
        assertEquals("com.example.compact", detailed.processes[2].packageName)
    }

    @Test
    fun aggregateAppsEnforcesStrictUidAlignment() {
        val apps = listOf(
            InstalledAppDescriptor("com.example.app", "App", 10200, 0),
        )
        val procs = listOf(
            RawProcessEntry(10, 1, 10200, 0, "com.example.app", "com.example.app", 100_000L, null, "S"),
            // Mismatched UID must NOT be attributed to app 10200!
            RawProcessEntry(11, 1, 10999, 0, "com.example.app", "com.example.app", 500_000L, null, "S"),
        )
        val out = TaskManagerParsers.aggregateApps(
            installedApps = apps,
            processes = procs,
            cpuByPid = mapOf(10 to 5.0, 11 to 40.0),
            cpuSource = CpuSource.PROC_STAT_DELTA,
            pssBytesByPid = emptyMap(),
            pssBytesByProcessName = emptyMap(),
            batteryStats = BatteryStatsSnapshot(),
            launcherPackages = emptySet(),
            verifiedUsers = setOf(0),
            supportsUserFlag = true,
        )
        assertEquals(1, out.size)
        assertEquals(1, out[0].processCount)
        assertEquals(5.0, out[0].cpuPercent!!, 0.01)
    }

    @Test
    fun batteryStatsTextFallbackAndDeltaIntervalPowerWork() {
        val text = """
            Time on battery: 1h 0m 0s 0ms
            Estimated power use (mAh):
              Uid u0a200: 100.0 ( cpu=50 screen=50 )
              Uid 10201: 20.5 ( cpu=20.5 )
        """.trimIndent()
        val snap1 = TaskManagerParsers.parseBatteryStatsTextFallback(text, bootId = "b1", nominalVoltageV = 3.85, timestampMs = 1_000L)
        assertTrue(snap1.available)
        assertEquals("text_estimated", snap1.formatLabel)
        assertEquals(PowerEstimateMode.CUMULATIVE_AVG, snap1.byUid[10200]!!.estimateMode)
        assertEquals(385.0, snap1.byUid[10200]!!.avgPowerMw!!, 0.1)

        // Advance window by 60 seconds and consume +1.0 mAh -> 1 * 3.85 * 3600000 / 60000 = 231 mW
        val text2 = """
            Time on battery: 1h 1m 0s 0ms
            Estimated power use (mAh):
              Uid u0a200: 101.0 ( cpu=51 screen=50 )
        """.trimIndent()
        val snap2 = TaskManagerParsers.parseBatteryStatsTextFallback(
            text2,
            bootId = "b1",
            nominalVoltageV = 3.85,
            previous = snap1,
            timestampMs = 61_000L,
        )
        assertEquals(PowerEstimateMode.DELTA_INTERVAL, snap2.byUid[10200]!!.estimateMode)
        assertEquals(60_000L, snap2.byUid[10200]!!.deltaWindowMs)
        assertEquals(231.0, snap2.byUid[10200]!!.avgPowerMw!!, 0.1)
    }

    @Test
    fun lowCurrentDoesNotMultiplyBy1000ByDefault() {
        val snap = TaskPowerTelemetry.computeBatterySnapshot(
            percent = 80,
            rawVoltage = 4_070,
            rawCurrent = -12_000L, // -12 mA in standard uA!
            temperatureTenthsC = 320,
            plugged = true,
            statusCharging = false,
            statusDischarging = true,
            statusFull = false,
            observedMicroamps = false,
            timestampMs = 100L,
            allowMilliampFallback = false,
        )
        assertFalse(snap.currentUnitAssumedMa)
        // Below Bypass's 0.05 W idle threshold (0.04884 W) reports neutral 0.0 W PLUGGED_IDLE without 1000x scaling.
        assertEquals(PowerFlowState.PLUGGED_IDLE, snap.flowState)
        assertEquals(0.0, snap.signedPowerWatts!!, 0.001)
    }

    @Test
    fun uiStateReturnsNullRunningAppCountBeforeValidSnapshot() {
        val initial = TaskManagerUiState()
        assertEquals(null, initial.runningAppCount)
        val ready = initial.copy(
            hasValidProcessSnapshot = true,
            apps = listOf(AppTaskEntry("com.a", "A", 10200, 0, processCount = 1)),
        )
        assertEquals(1, ready.runningAppCount)
    }
}
