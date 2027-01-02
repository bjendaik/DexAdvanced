package com.dexadvanced.taskmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit & regression tests for Task Manager DEV4:
 * - Per-UID network parsers (dumpsys netstats, xt_qtaguid, tag=0x0 filtering, delta & reset)
 * - Strict thermal zone classification (never classifies battery/skin as CPU/GPU/Storage)
 * - Verified process state parsing (`curProcState`)
 * - ResourceAlertEngine (sustained duration, hysteresis, cooldown, paused/stale suppression)
 * - Pre-aggregated process groups (> 550 processes preserved without truncation)
 * - App filters (strict verified BACKGROUND) & Network sorting
 * - 1m / 5m / 15m ring buffer & decimation preserving null gaps
 */
class TaskManagerDev4Test {

    @Test
    fun parseDumpsysNetstatsCountsOnlyAggregateTag0x0() {
        val sample = """
            XT stats:
            ident=[{type=WIFI, ratType=COMBINED, wifiNetworkKey="HIDDEN"}] uid=10200 set=FOREGROUND tag=0x0
              NetworkStatsHistory: bucketDuration=7200
                st=1700000000 rb=1000 rp=2 tb=400 tp=1 op=0
                st=1700007200 rb=500 rp=1 tb=100 tp=1 op=0
            ident=[{type=WIFI, ratType=COMBINED, wifiNetworkKey="HIDDEN"}] uid=10200 set=FOREGROUND tag=0x1a2b
              NetworkStatsHistory: bucketDuration=7200
                st=1700000000 rb=9999 rp=9 tb=9999 tp=9 op=0
            ident=[{type=MOBILE, ratType=5G}] uid=10200 set=DEFAULT tag=0x0
              NetworkStatsHistory: bucketDuration=7200
                st=1700000000 rb=2000 rp=4 tb=300 tp=2 op=0
        """.trimIndent()

        val res = AppNetworkParsers.parseDumpsysNetstats(sample)
        assertTrue(res.available)
        assertEquals("dumpsys_netstats", res.formatLabel)
        val u = res.byUid[10200]
        assertNotNull(u)
        assertEquals(1500L, u!!.wifiRx)
        assertEquals(500L, u.wifiTx)
        assertEquals(2000L, u.mobileRx)
        assertEquals(300L, u.mobileTx)
        assertEquals(3500L, u.totalRx)
        assertEquals(800L, u.totalTx)
    }

    @Test
    fun parseXtQtaguidIgnoresLoopbackTunAndTaggedRows() {
        val raw = """
            idx iface acct_tag_hex uid_tag_int cnt_set rx_bytes rx_packets tx_bytes tx_packets
            1 lo 0x0 10100 0 9000 10 9000 10
            2 tun0 0x0 10100 0 5000 5 5000 5
            3 wlan0 0xabc 10100 1 8888 8 8888 8
            4 wlan0 0x0 10100 1 1200 2 600 1
            5 rmnet_data0 0x0 10100 0 300 1 100 1
        """.trimIndent()

        val res = AppNetworkParsers.parseXtQtaguid(raw)
        assertTrue(res.available)
        val u = res.byUid[10100]!!
        assertEquals(1200L, u.wifiRx)
        assertEquals(600L, u.wifiTx)
        assertEquals(300L, u.mobileRx)
        assertEquals(100L, u.mobileTx)
    }

    @Test
    fun computePerUidDeltaHandlesResetAndComputesAverageRate() {
        val prev = mapOf(10200 to AppNetworkParsers.UidNetworkBytes(10200, wifiRx = 1000, wifiTx = 500))
        val curr = mapOf(10200 to AppNetworkParsers.UidNetworkBytes(10200, wifiRx = 3000, wifiTx = 1500))
        val (stats, sess) = AppNetworkParsers.computePerUidDelta(prev, curr, emptyMap(), 2_000L, "dumpsys_netstats")
        assertEquals(1000.0, stats[10200]!!.rxBytesPerSec!!, 0.01)
        assertEquals(500.0, stats[10200]!!.txBytesPerSec!!, 0.01)
        assertEquals(2000L, sess[10200]!!.first)
        assertEquals(1000L, sess[10200]!!.second)

        // Counter reset (smaller than previous) -> drops negative delta cleanly without negative rate or NaN.
        val resetCurr = mapOf(10200 to AppNetworkParsers.UidNetworkBytes(10200, wifiRx = 100, wifiTx = 50))
        val (afterReset, sessAfter) = AppNetworkParsers.computePerUidDelta(curr, resetCurr, sess, 2_000L, "dumpsys_netstats")
        assertNull(afterReset[10200]!!.rxBytesPerSec)
        assertNull(afterReset[10200]!!.txBytesPerSec)
        assertEquals(2000L, sessAfter[10200]!!.first)
        assertEquals(1000L, sessAfter[10200]!!.second)
    }

    @Test
    fun thermalZoneClassifierStrictlySeparatesSensorsAndRejectsBattery() {
        assertEquals(AppNetworkParsers.ThermalSensorKind.CPU, AppNetworkParsers.classifyThermalZoneType("cpuss-0"))
        assertEquals(AppNetworkParsers.ThermalSensorKind.CPU, AppNetworkParsers.classifyThermalZoneType("cpu-1-0-usr"))
        assertEquals(AppNetworkParsers.ThermalSensorKind.GPU, AppNetworkParsers.classifyThermalZoneType("gpuss-0-usr"))
        assertEquals(AppNetworkParsers.ThermalSensorKind.STORAGE, AppNetworkParsers.classifyThermalZoneType("ufs-therm"))
        assertEquals(AppNetworkParsers.ThermalSensorKind.OTHER, AppNetworkParsers.classifyThermalZoneType("battery"))
        assertEquals(AppNetworkParsers.ThermalSensorKind.OTHER, AppNetworkParsers.classifyThermalZoneType("battery-thermal"))
        assertEquals(AppNetworkParsers.ThermalSensorKind.OTHER, AppNetworkParsers.classifyThermalZoneType("skin-therm"))
        assertEquals(AppNetworkParsers.ThermalSensorKind.OTHER, AppNetworkParsers.classifyThermalZoneType("chg-therm"))
    }

    @Test
    fun parseVerifiedProcessStatesSeparatesForegroundBackgroundAndUnknown() {
        val raw = """
            *APP* UID 10200 ProcessRecord{abc123 1234:com.example.fg/u0a200}
              curProcState=2
            *APP* UID 10201 ProcessRecord{def456 2345:com.example.bg/u0a201}
              curProcState=10
            *APP* UID 10202 ProcessRecord{ghi789 3456:com.example.svc/u0a202}
              curProcState=3
        """.trimIndent()

        val states = AppNetworkParsers.parseVerifiedProcessStates(raw)
        assertEquals(AppRunState.FOREGROUND, states[10200 to "com.example.fg"])
        assertEquals(AppRunState.BACKGROUND, states[10201 to "com.example.bg"])
        assertEquals(AppRunState.UNKNOWN, states[10202 to "com.example.svc"])
    }

    @Test
    fun resourceAlertEngineRespectsDefaultOffSustainHysteresisCooldownAndPause() {
        val engine = ResourceAlertEngine(sustainMs = 10_000L, cooldownMs = 60_000L)
        val highCpuState = TaskManagerUiState(cpu = DeviceCpuSnapshot(usagePercent = 92.0))

        // Default off -> never fires.
        val off = engine.evaluate(AlertThresholdConfig(), highCpuState, 1_000L)
        assertTrue(off.activeAlerts.isEmpty())
        assertTrue(off.newlyTriggered.isEmpty())

        val cfg = AlertThresholdConfig(enabled = true, cpuEnabled = true, cpuPercent = 85.0)
        // Before sustain duration -> no alert.
        assertTrue(engine.evaluate(cfg, highCpuState, 1_000L).newlyTriggered.isEmpty())
        assertTrue(engine.evaluate(cfg, highCpuState, 9_000L).newlyTriggered.isEmpty())
        // Reaches sustain duration -> fires once.
        val fired = engine.evaluate(cfg, highCpuState, 11_500L)
        assertEquals(1, fired.activeAlerts.size)
        assertEquals(1, fired.newlyTriggered.size)

        // Remains within hysteresis band (82% > 85-5=80%) -> stays active without re-notifying.
        val band = engine.evaluate(cfg, TaskManagerUiState(cpu = DeviceCpuSnapshot(usagePercent = 82.0)), 15_000L)
        assertEquals(1, band.activeAlerts.size)
        assertTrue(band.newlyTriggered.isEmpty())

        // Drops below hysteresis (79% <= 80%) -> clears.
        val cleared = engine.evaluate(cfg, TaskManagerUiState(cpu = DeviceCpuSnapshot(usagePercent = 79.0)), 16_000L)
        assertTrue(cleared.activeAlerts.isEmpty())

        // Paused or stale -> suppressed immediately.
        val paused = engine.evaluate(cfg, highCpuState.copy(isPaused = true), 100_000L)
        assertTrue(paused.activeAlerts.isEmpty())
        val stale = engine.evaluate(cfg, highCpuState.copy(isDataStale = true), 100_000L)
        assertTrue(stale.activeAlerts.isEmpty())
    }

    @Test
    fun aggregateFromGroupsPreservesAllOver550AppsWithoutTruncation() {
        val count = 650
        val installed = (0 until count).map { i ->
            InstalledAppDescriptor("com.example.app$i", "App $i", 10_000 + i, 0, isSystemApp = i % 10 == 0)
        }
        val groups = (0 until count).map { i ->
            AggregatedProcessGroup(
                packageName = "com.example.app$i",
                uid = 10_000 + i,
                userId = 0,
                processCount = 1,
                processNames = listOf("com.example.app$i"),
                cpuPercent = if (i == 649) 12.5 else 0.1,
                rssBytes = 20_000_000L,
                runState = if (i % 2 == 0) AppRunState.BACKGROUND else AppRunState.FOREGROUND,
                pids = listOf(1000 + i),
            )
        }
        val apps = TaskManagerParsers.aggregateFromGroups(
            installedApps = installed,
            groups = groups,
            cpuSource = CpuSource.PROC_STAT_DELTA,
            pssBytesByPid = emptyMap(),
            pssBytesByProcessName = emptyMap(),
            batteryStats = BatteryStatsSnapshot(),
            appNetworkStats = mapOf(10_649 to AppNetworkStats(10_649, rxBytesPerSec = 5000.0, txBytesPerSec = 1000.0)),
            launcherPackages = emptySet(),
            verifiedUsers = setOf(0),
            supportsUserFlag = true,
        )
        assertEquals(count, apps.size)
        val sortedByNet = TaskManagerParsers.filterAndSortApps(apps, "", TaskSortField.NETWORK, TaskAppFilter.RUNNING)
        assertEquals("com.example.app649", sortedByNet.first().packageName)
        val bgOnly = TaskManagerParsers.filterAndSortApps(apps, "", TaskSortField.NAME, TaskAppFilter.BACKGROUND)
        assertEquals(count / 2, bgOnly.size)
        assertTrue(bgOnly.all { it.runState == AppRunState.BACKGROUND })
    }

    @Test
    fun sliceAndDecimateHandles15MinWindowAndPreservesNullGaps() {
        val base = 1_000_000L
        val raw = (0 until 400).map { i ->
            TimeSeriesPoint(base + i * 2_000L, if (i == 200) null else (i % 100).toDouble())
        }
        val min1 = TaskPowerTelemetry.sliceAndDecimate(raw, ChartHistoryWindow.MIN_1.durationMs, maxPoints = 60)
        assertTrue(min1.isNotEmpty())
        assertTrue(min1.last().timestampMs - min1.first().timestampMs <= ChartHistoryWindow.MIN_1.durationMs)

        val min15 = TaskPowerTelemetry.sliceAndDecimate(raw, ChartHistoryWindow.MIN_15.durationMs, maxPoints = 60)
        assertTrue(min15.size <= 61)
        assertTrue(min15.any { it.value == null })
    }
}
