package com.chargingdisplay.test

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import com.chargingdisplay.data.DeviceChargingSource
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal class BatteryTelemetryReader(
    context: Context,
    private val deviceSource: DeviceChargingSource,
) {
    private val appContext = context.applicationContext
    private val batteryManager = appContext.getSystemService(BatteryManager::class.java)
    private val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    private val observedMicroamps = AtomicBoolean(false)
    private val dumpMutex = Mutex()

    @Volatile private var cachedDump: SamsungBatteryDump? = null
    @Volatile private var lastDumpAttemptMs: Long = 0L
    @Volatile private var lastDumpShizukuReady: Boolean = false

    suspend fun read(): BatteryTelemetrySnapshot = withContext(Dispatchers.IO) {
        val sample = deviceSource.read(assumeMilliamps = true)
        val batteryIntent = runCatching { appContext.registerReceiver(null, batteryFilter) }.getOrNull()
        val present = batteryIntent?.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) ?: true
        if (batteryIntent == null || !present) {
            return@withContext BatteryTelemetrySnapshot()
        }

        val electrical = sample.batteryElectrical
        val voltageMv = electrical?.voltageMv
            ?: batteryIntent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE).takeIf { it > 0 }
        val rawInstant = electrical?.instantUa ?: readLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val rawAverage = electrical?.averageUa ?: readLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)

        if (BatteryTelemetryParser.isMicroampMagnitude(rawInstant) ||
            BatteryTelemetryParser.isMicroampMagnitude(rawAverage)
        ) {
            observedMicroamps.set(true)
        }

        val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val allowPositiveMa = status != BatteryManager.BATTERY_STATUS_FULL &&
            status != BatteryManager.BATTERY_STATUS_NOT_CHARGING

        val power = BatteryTelemetryParser.resolvePower(
            voltageMv = voltageMv,
            rawInstant = rawInstant,
            rawAverage = rawAverage,
            sourceCurrentUa = electrical?.currentUa,
            sourceCurrentMethod = electrical?.currentMethod,
            observedMicroamps = observedMicroamps.get(),
            assumeMilliamps = true,
            allowPositiveMilliampAssumption = allowPositiveMa,
        )

        val percent = sample.batteryPercent ?: readBatteryPercent(batteryIntent)
        val tempC = sample.temperatureC ?: readTemperatureC(batteryIntent)
        val voltageVolts = BatteryTelemetryParser.parseVoltageVolts(voltageMv)

        val androidCycle = readAndroidCycleCount(batteryIntent)
        val androidSoh = readAndroidStateOfHealth()
        val needsDump = androidCycle == null || androidSoh == null
        val dump = if (needsDump) readSamsungDumpIfAvailable() else cachedDump

        val (cycleCount, cycleSource) = BatteryTelemetryParser.mergeCycleCount(androidCycle, dump)
        val (sohPercent, sohSource) = BatteryTelemetryParser.mergeSohPercent(androidSoh, dump)

        BatteryTelemetrySnapshot(
            power = power,
            batteryPercent = percent,
            temperatureC = tempC,
            voltageVolts = voltageVolts,
            cycleCount = cycleCount,
            cycleSource = cycleSource,
            sohPercent = sohPercent,
            sohSource = sohSource,
        )
    }

    private fun readLongProperty(property: Int): Long? = runCatching {
        batteryManager?.getLongProperty(property)
            ?.takeIf { it > Int.MIN_VALUE.toLong() && it <= Int.MAX_VALUE.toLong() }
    }.getOrNull()

    private fun readBatteryPercent(intent: Intent): Int? {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (scale > 0 && level in 0..scale) {
            return ((level.toLong() * 100L + scale / 2L) / scale.toLong()).toInt()
        }
        return runCatching {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        }.getOrNull()
    }

    private fun readTemperatureC(intent: Intent): Double? {
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (tenths == Int.MIN_VALUE) return null
        return tenths / 10.0
    }

    private fun readAndroidCycleCount(intent: Intent): Int? {
        if (Build.VERSION.SDK_INT < 34) return null
        if (!intent.hasExtra(BatteryManager.EXTRA_CYCLE_COUNT)) return null
        val count = intent.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)
        return count.takeIf { it in 1..BatteryTelemetrySnapshot.MAX_CYCLE_COUNT }
    }

    private fun readAndroidStateOfHealth(): Int? {
        if (Build.VERSION.SDK_INT < 34) return null
        return runCatching {
            batteryManager?.getIntProperty(BATTERY_PROPERTY_STATE_OF_HEALTH)?.takeIf { it in 1..100 }
        }.getOrNull()
    }

    private suspend fun readSamsungDumpIfAvailable(): SamsungBatteryDump? {
        val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
        if (!shizukuReady) {
            lastDumpShizukuReady = false
            return cachedDump
        }
        if (CoreServices.packageChange().isPreparingFor("bypass")) {
            return cachedDump
        }
        val now = SystemClock.elapsedRealtime()
        val shouldRefresh = !lastDumpShizukuReady ||
            lastDumpAttemptMs == 0L ||
            now - lastDumpAttemptMs >= DUMP_REFRESH_INTERVAL_MS
        if (!shouldRefresh) return cachedDump

        return dumpMutex.withLock {
            val lockedNow = SystemClock.elapsedRealtime()
            val lockedShouldRefresh = !lastDumpShizukuReady ||
                lastDumpAttemptMs == 0L ||
                lockedNow - lastDumpAttemptMs >= DUMP_REFRESH_INTERVAL_MS
            if (!lockedShouldRefresh) return@withLock cachedDump

            lastDumpAttemptMs = lockedNow
            lastDumpShizukuReady = true
            try {
                val output = useShizukuService(
                    context = appContext,
                    serviceClass = BatteryTelemetryShellService::class.java,
                    suffix = "bypass_telemetry",
                    version = 1,
                ) { binder ->
                    withContext(Dispatchers.IO) {
                        IBatteryTelemetryShell.Stub.asInterface(binder).dumpBattery()
                    }
                }
                BatteryTelemetryParser.parseSamsungBatteryDump(output).also { cachedDump = it }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                cachedDump
            }
        }
    }

    private companion object {
        // Android BatteryManager.BATTERY_PROPERTY_STATE_OF_HEALTH (@SystemApi since API 34).
        const val BATTERY_PROPERTY_STATE_OF_HEALTH = 10
        const val DUMP_REFRESH_INTERVAL_MS = 60_000L
    }
}
