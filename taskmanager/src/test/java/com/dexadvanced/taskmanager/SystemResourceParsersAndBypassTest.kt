package com.dexadvanced.taskmanager

import com.chargingdisplay.data.BatteryCurrentMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemResourceParsersAndBypassTest {

    @Test
    fun bypassAlignedPowerMatchesMicroampsMilliampsIdleAndChargeCounter() {
        val microCharging = TaskPowerTelemetry.resolvePowerReading(
            percent = 50,
            voltageMv = 4200,
            rawInstant = 4_428_571L,
            rawAverage = 4_400_000L,
            observedMicroamps = false,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.CHARGING, microCharging.flowState)
        assertEquals(18.6, microCharging.signedPowerWatts!!, 0.1)
        assertFalse(microCharging.currentUnitAssumedMa)

        val samsungMaDischarging = TaskPowerTelemetry.resolvePowerReading(
            percent = 70,
            voltageMv = 4070,
            rawInstant = -476L,
            rawAverage = -470L,
            observedMicroamps = false,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.DISCHARGING, samsungMaDischarging.flowState)
        assertEquals(-1.94, samsungMaDischarging.signedPowerWatts!!, 0.02)
        assertTrue(samsungMaDischarging.currentUnitAssumedMa)

        // FULL / NOT_CHARGING prevents positive trickle from being scaled by 1000x.
        val fullTrickle = TaskPowerTelemetry.resolvePowerReading(
            percent = 100,
            voltageMv = 4200,
            rawInstant = 4_000L,
            rawAverage = null,
            plugged = true,
            statusFull = true,
            observedMicroamps = false,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.PLUGGED_IDLE, fullTrickle.flowState)
        assertEquals(0.0, fullTrickle.signedPowerWatts!!, 0.001)
        assertFalse(fullTrickle.currentUnitAssumedMa)

        // Charge Counter fallback when charging and instant current is zero.
        val cc = TaskPowerTelemetry.resolvePowerReading(
            percent = 40,
            voltageMv = 4100,
            rawInstant = 0L,
            rawAverage = null,
            sourceCurrentUa = 3_000_000L,
            sourceCurrentMethod = BatteryCurrentMethod.CHARGE_COUNTER,
            plugged = true,
            statusCharging = true,
        )
        assertEquals(PowerFlowState.CHARGING, cc.flowState)
        assertEquals(BatteryPowerMethod.CHARGE_COUNTER, cc.currentMethod)
        assertEquals(12.3, cc.signedPowerWatts!!, 0.05)

        // Missing voltage/current reports UNKNOWN / null (never 0 W).
        val missing = TaskPowerTelemetry.resolvePowerReading(percent = 50, voltageMv = null, rawInstant = 1_000_000L, rawAverage = null)
        assertEquals(PowerFlowState.UNKNOWN, missing.flowState)
        assertNull(missing.signedPowerWatts)
    }

    @Test
    fun cpuPerCoreAndFrequencyParsersWork() {
        val prev = SystemResourceParsers.parseProcStatCores(
            "cpu  1000 0 500 2000 0 0 0 0\ncpu0 500 0 250 1000 0 0 0 0\ncpu1 500 0 250 1000 0 0 0 0",
        )
        val curr = SystemResourceParsers.parseProcStatCores(
            "cpu  1400 0 600 2500 0 0 0 0\ncpu0 800 0 300 1150 0 0 0 0\ncpu1 600 0 300 1350 0 0 0 0",
        )
        val cores = SystemResourceParsers.computePerCoreUsage(prev, curr)
        assertEquals(2, cores.size)
        // cpu0 busy=350, idle=150 -> 70%
        assertEquals(70.0, cores[0].usagePercent, 0.1)
        // cpu1 busy=150, idle=350 -> 30%
        assertEquals(30.0, cores[1].usagePercent, 0.1)
        assertEquals(2800.0, SystemResourceParsers.parseCpuFreqKhzToMhz("2800000\n")!!, 0.01)
        assertNull(SystemResourceParsers.parseCpuFreqKhzToMhz("0"))
    }

    @Test
    fun zramMultiDeviceAndCompressionRatioAvoidDoubleCounting() {
        val memExt = SystemResourceParsers.parseMemInfoExtended(
            """
            MemTotal:       12000000 kB
            MemAvailable:    6000000 kB
            Buffers:          100000 kB
            Cached:          2000000 kB
            SwapTotal:       8388608 kB
            SwapFree:        4194304 kB
            """.trimIndent(),
        )
        val mm0 = SystemResourceParsers.parseZramMmStat("2000000000 500000000 550000000 0 0 0 0")
        val mm1 = SystemResourceParsers.parseZramMmStat("1000000000 500000000 550000000 0 0 0 0")
        val zram = SystemResourceParsers.buildZramSnapshot(
            memInfo = memExt,
            zramDevices = listOf(4_294_967_296L to mm0, 4_294_967_296L to mm1),
            swapZramDeviceCount = 2,
        )
        assertTrue(zram.available)
        assertEquals(3_000_000_000L, zram.origDataBytes)
        assertEquals(1_000_000_000L, zram.comprDataBytes)
        assertEquals(1_100_000_000L, zram.memUsedTotalBytes)
        assertEquals(3.0, zram.compressionRatio!!, 0.01)
        assertEquals(2, zram.deviceCount)

        // Zero compressed size must not divide by zero.
        val zeroCompr = SystemResourceParsers.parseZramMmStat("0 0 0")
        val zEmpty = SystemResourceParsers.buildZramSnapshot(memExt, listOf(1024L to zeroCompr), 1)
        assertNull(zEmpty.compressionRatio)
    }

    @Test
    fun gpuParsersHandleKgslPercentBusyPairFreqAndThermal() {
        assertEquals(42.5, SystemResourceParsers.parseKgslBusyPair("42500 100000")!!, 0.01)
        assertNull(SystemResourceParsers.parseKgslBusyPair("100 0"))
        assertEquals(65.0, SystemResourceParsers.parsePercentNumber("65 %")!!, 0.01)
        assertEquals(900.0, SystemResourceParsers.parseFrequencyToMhz("900")!!, 0.01)
        assertEquals(900.0, SystemResourceParsers.parseFrequencyToMhz("900000000")!!, 0.01)
        assertEquals(48.5, SystemResourceParsers.parseThermalTempC("48500")!!, 0.01)
    }

    @Test
    fun diskStatsFiltersOutPartitionsDmLoopAndHandlesReset() {
        val prevRaw = """
            8 0 sda 100 0 1000 50 50 0 500 50 0 100 100
            8 1 sda1 100 0 1000 50 50 0 500 50 0 100 100
            253 0 dm-0 100 0 1000 50 50 0 500 50 0 100 100
            254 0 zram0 100 0 1000 50 50 0 500 50 0 100 100
        """.trimIndent()
        val currRaw = """
            8 0 sda 120 0 3048 80 60 0 1524 70 0 600 150
            8 1 sda1 120 0 3048 80 60 0 1524 70 0 600 150
        """.trimIndent()
        val prev = SystemResourceParsers.parseDiskStats(prevRaw)
        val curr = SystemResourceParsers.parseDiskStats(currRaw)
        assertEquals(1, prev.size)
        assertEquals("sda", prev[0].deviceName)
        // delta read = 2048 sectors * 512 = 1 MiB / 1s = 1,048,576 B/s
        val rate = SystemResourceParsers.computeDiskRate(prev, curr, 1_000L)
        assertEquals(1_048_576.0, rate.readBytesPerSec!!, 1.0)
        assertEquals(524_288.0, rate.writeBytesPerSec!!, 1.0)
        assertEquals(50.0, rate.activePercent!!, 0.1)
        // Counter reset (curr < prev) returns nulls safely.
        val resetRate = SystemResourceParsers.computeDiskRate(curr, prev, 1_000L)
        assertNull(resetRate.readBytesPerSec)
    }

    @Test
    fun networkParserExcludesLoopbackVirtualAndHandlesReset() {
        val raw1 = """
            Inter-| Receive | Transmit
              lo: 999999 0 0 0 0 0 0 0 999999 0 0 0 0 0 0 0
            tun0: 500000 0 0 0 0 0 0 0 500000 0 0 0 0 0 0 0
            wlan0: 10000 0 0 0 0 0 0 0 2000 0 0 0 0 0 0 0
        """.trimIndent()
        val raw2 = """
            wlan0: 110000 0 0 0 0 0 0 0 22000 0 0 0 0 0 0 0
        """.trimIndent()
        val p1 = SystemResourceParsers.parseProcNetDev(raw1)
        val p2 = SystemResourceParsers.parseProcNetDev(raw2)
        assertEquals(1, p1.size)
        assertEquals("wlan0", p1[0].iface)
        val rate = SystemResourceParsers.computeNetRateFromCounters(p1, p2, 1_000L)
        assertEquals(100_000.0, rate.rxBytesPerSec!!, 0.1)
        assertEquals(20_000.0, rate.txBytesPerSec!!, 0.1)
        val reset = SystemResourceParsers.computeNetRateFromCounters(p2, p1, 1_000L)
        assertNull(reset.rxBytesPerSec)
    }

    @Test
    fun tutorialDev3PreservesAllDev1IdsAndHasVersion2() {
        assertEquals(2, TaskManagerTutorial.GUIDE_VERSION)
        val preserved = setOf(
            TaskManagerTutorial.STEP_INTRO,
            TaskManagerTutorial.STEP_SHIZUKU,
            TaskManagerTutorial.STEP_METRICS,
            TaskManagerTutorial.STEP_SEARCH_SORT,
            TaskManagerTutorial.STEP_APP_DETAIL,
            TaskManagerTutorial.STEP_FORCE_STOP,
            TaskManagerTutorial.STEP_BATCH_STOP,
            TaskManagerTutorial.STEP_PERFORMANCE,
            TaskManagerTutorial.STEP_POWER,
        )
        assertEquals(9, preserved.size)
        val newSteps = setOf(
            TaskManagerTutorial.STEP_PERF_ZRAM,
            TaskManagerTutorial.STEP_PERF_GPU,
            TaskManagerTutorial.STEP_PERF_STORAGE,
            TaskManagerTutorial.STEP_PERF_NETWORK,
            TaskManagerTutorial.STEP_POWER_APPS,
        )
        assertTrue(preserved.intersect(newSteps).isEmpty())
    }
}
