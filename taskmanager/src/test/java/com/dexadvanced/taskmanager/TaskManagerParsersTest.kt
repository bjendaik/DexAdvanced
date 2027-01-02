package com.dexadvanced.taskmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskManagerParsersTest {

    @Test
    fun procStatDeltaComputesAccurateCpuPercent() {
        val prev = TaskManagerParsers.parseProcStatTotal("cpu  1000 100 500 8000 200 50 50 0 0 0\n")
        val curr = TaskManagerParsers.parseProcStatTotal("cpu  1200 100 600 8600 200 50 50 0 0 0\n")
        assertNotNull(prev)
        assertNotNull(curr)
        // delta busy = 200 + 100 = 300; delta idle = 600; total = 900 -> 33.33%
        val pct = TaskManagerParsers.computeCpuPercentDelta(prev, curr)
        assertNotNull(pct)
        assertEquals(33.33, pct!!, 0.1)
    }

    @Test
    fun procStatReturnsNullOnZeroOrNegativeDelta() {
        val a = TaskManagerParsers.parseProcStatTotal("cpu  100 0 50 500 0 0 0 0")
        val b = TaskManagerParsers.parseProcStatTotal("cpu  90 0 50 500 0 0 0 0")
        assertNull(TaskManagerParsers.computeCpuPercentDelta(a, a))
        assertNull(TaskManagerParsers.computeCpuPercentDelta(a, b))
        assertNull(TaskManagerParsers.parseProcStatTotal("invalid"))
    }

    @Test
    fun procPidStatHandlesParensAndDetectsPidReuse() {
        // comm contains space and parens; fields after `) `: state(0)..utime(11)=200 stime(12)=50 .. starttime(19)=9999
        val line1 = "1234 (my (app)) S 1 1 0 0 -1 4194304 100 0 0 0 200 50 0 0 20 0 10 0 9999 10000 500"
        val line2 = "1234 (my (app)) S 1 1 0 0 -1 4194304 100 0 0 0 260 90 0 0 20 0 10 0 9999 10000 500"
        val reused = "1234 (other) S 1 1 0 0 -1 4194304 100 0 0 0 300 100 0 0 20 0 10 0 12000 10000 500"

        val s1 = TaskManagerParsers.parseProcPidStat(1234, line1)!!
        val s2 = TaskManagerParsers.parseProcPidStat(1234, line2)!!
        val sReused = TaskManagerParsers.parseProcPidStat(1234, reused)!!

        assertEquals(250L, s1.cpuTicks)
        assertEquals(9999L, s1.startTimeTicks)
        assertEquals(25.0, TaskManagerParsers.computeProcessCpuPercent(s1, s2, 400L)!!, 0.01)
        // PID reused (different starttime) must return null instead of bogus CPU delta.
        assertNull(TaskManagerParsers.computeProcessCpuPercent(s1, sReused, 400L))
    }

    @Test
    fun procMeminfoUsesMemAvailableAndFallback() {
        val raw = """
            MemTotal:       12000000 kB
            MemFree:         1000000 kB
            MemAvailable:    4800000 kB
            Buffers:          200000 kB
            Cached:          3000000 kB
        """.trimIndent()
        val snap = TaskManagerParsers.parseProcMeminfo(raw, 1000L)!!
        assertEquals(12000000L * 1024L, snap.totalBytes)
        assertEquals(4800000L * 1024L, snap.availableBytes)
        assertEquals(7200000L * 1024L, snap.usedBytes)
        assertEquals(60.0, snap.usagePercent!!, 0.01)
        assertEquals(RamSource.PROC_MEMINFO, snap.source)

        val fallbackRaw = """
            MemTotal:       10000000 kB
            MemFree:         2000000 kB
            Buffers:          500000 kB
            Cached:          2500000 kB
        """.trimIndent()
        val fb = TaskManagerParsers.parseProcMeminfo(fallbackRaw)!!
        assertEquals(50.0, fb.usagePercent!!, 0.01)
        assertNull(TaskManagerParsers.parseProcMeminfo(""))
    }

    @Test
    fun dumpsysCpuinfoNormalizesMultiCoreScale() {
        val raw = """
            CPU usage from 12000ms to 2000ms ago (2027-01-02 10:00:00.000 to 2027-01-02 10:00:10.000):
              120% 500/com.android.chrome: 80% user + 40% kernel
              40% 600/com.example.music: 30% user + 10% kernel
            160% TOTAL: 110% user + 50% kernel
        """.trimIndent()
        val res = TaskManagerParsers.parseDumpsysCpuinfo(raw, coreCount = 8)
        assertEquals(10_000L, res.windowMs)
        assertEquals(20.0, res.totalPercent!!, 0.01)
        assertEquals(15.0, res.perPidPercent[500]!!, 0.01)
        assertEquals(5.0, res.perPidPercent[600]!!, 0.01)
    }

    @Test
    fun dumpsysMeminfoParsesPssWithoutDoubleCounting() {
        val raw = """
            Total PSS by process:
                512,000K: com.android.chrome (pid 500 / activities)
                128,000K: com.android.chrome:sandboxed_process0 (pid 501)
                 64,000K: com.example.app (pid 600)
            Total PSS by OOM adjustment:
                704,000K: Native
        """.trimIndent()
        val res = TaskManagerParsers.parseDumpsysMeminfoPss(raw)
        assertEquals(512_000L * 1024L, res.pssBytesByPid[500])
        assertEquals(128_000L * 1024L, res.pssBytesByPid[501])
        assertEquals(64_000L * 1024L, res.pssBytesByPid[600])
    }

    @Test
    fun psParserExtractsAppsAndSkipsKernelThreads() {
        val raw = """
            PID  PPID   UID   RSS    VSZ S ARGS
            2    0      0     0      0   S [kthreadd]
            500  100    10200 204800 900000 S com.android.chrome
            501  500    10200 102400 800000 S com.android.chrome:privileged_process0
            600  100    10250 51200  400000 S com.example.app
        """.trimIndent()
        val list = TaskManagerParsers.parsePsOutput(raw)
        assertEquals(3, list.size)
        assertEquals("com.android.chrome", list[0].packageName)
        assertEquals("com.android.chrome", list[1].packageName)
        assertEquals("com.android.chrome:privileged_process0", list[1].processName)
        assertEquals(0, list[0].userId)
    }

    @Test
    fun batteryStatsCheckinComputesEstimatedMwAndDetectsReset() {
        // Window = 3,600,000 ms (1 hour), UID 10200 used 100 mAh at 3.85 V -> 385 mW avg.
        val raw = """
            9,0,i,bt,1,3600000,1800000,3600000,1800000,1700000000000
            9,10200,l,pwi,uid,100.0
            9,10200,l,fg,120000,3
            9,10200,l,st,100000,20000,30000,600000,90000
            9,10200,l,wl,*alarm*,500,0,2,0,0,1500,0,5
            9,10200,l,nt,1000,2000,3000,4000
        """.trimIndent()
        val snap = TaskManagerParsers.parseBatteryStatsCheckin(raw, bootId = "boot-1", nominalVoltageV = 3.85, timestampMs = 10L)
        assertTrue(snap.available)
        assertFalse(snap.resetDetected)
        val p = snap.byUid[10200]!!
        assertEquals(100.0, p.consumedMah!!, 0.01)
        assertEquals(385.0, p.avgPowerMw!!, 0.1)
        assertEquals(120_000L, p.foregroundMs)
        assertEquals(600_000L, p.backgroundMs)
        assertEquals(2_000L, p.wakeLockMs)
        assertEquals(7, p.wakeLockCount)
        assertEquals(10_000L, p.totalNetworkBytes)

        // Reboot or startClockTime change triggers resetDetected.
        val afterReset = TaskManagerParsers.parseBatteryStatsCheckin(
            raw.replace("1700000000000", "1700005000000"),
            bootId = "boot-2",
            nominalVoltageV = 3.85,
            previous = snap,
        )
        assertTrue(afterReset.resetDetected)

        // Unavailable / empty output is reported unavailable, never zeros.
        val empty = TaskManagerParsers.parseBatteryStatsCheckin("", bootId = "boot-1")
        assertFalse(empty.available)
        assertTrue(empty.byUid.isEmpty())
    }

    @Test
    fun aggregateAppsCombinesMultiProcessAndPrefersPssOverRss() {
        val apps = listOf(
            InstalledAppDescriptor("com.android.chrome", "Chrome", 10200, 0),
            InstalledAppDescriptor("com.example.rss", "RSS Only", 10201, 0),
        )
        val procs = listOf(
            RawProcessEntry(10, 1, 10200, 0, "com.android.chrome", "com.android.chrome", 200_000L, 1L, "S"),
            RawProcessEntry(11, 10, 10200, 0, "com.android.chrome:tab", "com.android.chrome", 150_000L, 1L, "S"),
            RawProcessEntry(20, 1, 10201, 0, "com.example.rss", "com.example.rss", 100_000L, 1L, "S"),
        )
        val aggregated = TaskManagerParsers.aggregateApps(
            installedApps = apps,
            processes = procs,
            cpuByPid = mapOf(10 to 8.5, 11 to 3.5),
            cpuSource = CpuSource.PROC_STAT_DELTA,
            pssBytesByPid = mapOf(10 to 120L * 1024 * 1024, 11 to 80L * 1024 * 1024),
            pssBytesByProcessName = emptyMap(),
            batteryStats = BatteryStatsSnapshot(),
            launcherPackages = emptySet(),
            verifiedUsers = setOf(0),
            supportsUserFlag = true,
        )
        val chrome = aggregated.first { it.packageName == "com.android.chrome" }
        assertEquals(2, chrome.processCount)
        assertEquals(12.0, chrome.cpuPercent!!, 0.01)
        assertEquals(200L * 1024 * 1024, chrome.ramBytes)
        assertEquals(MemoryMetricType.PSS, chrome.ramMetricType)

        val rssOnly = aggregated.first { it.packageName == "com.example.rss" }
        assertNull(rssOnly.cpuPercent)
        assertEquals(100_000L * 1024L, rssOnly.ramBytes)
        assertEquals(MemoryMetricType.RSS, rssOnly.ramMetricType)
    }

    @Test
    fun filterAndSortPutsUnavailableLast() {
        val list = listOf(
            AppTaskEntry("com.b", "Bravo", 10201, 0, cpuPercent = null, ramBytes = 500L),
            AppTaskEntry("com.a", "Alpha", 10200, 0, cpuPercent = 5.0, ramBytes = 200L),
            AppTaskEntry("com.c", "Charlie", 10202, 0, cpuPercent = 12.0, ramBytes = null),
        )
        assertEquals(listOf("com.c", "com.a", "com.b"), TaskManagerParsers.filterAndSortApps(list, "", TaskSortField.CPU).map { it.packageName })
        assertEquals(listOf("com.b", "com.a", "com.c"), TaskManagerParsers.filterAndSortApps(list, "", TaskSortField.RAM).map { it.packageName })
        assertEquals(listOf("com.a", "com.b", "com.c"), TaskManagerParsers.filterAndSortApps(list, "", TaskSortField.NAME).map { it.packageName })
        assertEquals(listOf("com.a"), TaskManagerParsers.filterAndSortApps(list, "alpha", TaskSortField.NAME).map { it.packageName })
    }
}
