package com.dexadvanced.taskmanager

import java.util.Locale

enum class TaskTab {
    TASKS,
    PERFORMANCE,
    POWER,
}

enum class PerformanceResource {
    CPU,
    MEMORY,
    GPU,
    STORAGE,
    NETWORK,
}

enum class TaskSortField {
    NAME,
    CPU,
    RAM,
    BATTERY,
}

enum class PowerSortField {
    AVG_POWER_MW,
    ENERGY_MAH,
}

enum class TaskLoadStage {
    IDLE,
    CONNECTING,
    LOADING,
    READY,
    STALE,
    ERROR,
    UNSUPPORTED,
}

enum class CpuSource {
    NONE,
    PROC_STAT_DELTA,
    DUMPSYS_CPUINFO,
}

enum class RamSource {
    NONE,
    PROC_MEMINFO,
    ACTIVITY_MANAGER,
}

enum class MemoryMetricType {
    NONE,
    PSS,
    RSS,
}

enum class PowerFlowState {
    CHARGING,
    DISCHARGING,
    PLUGGED_IDLE,
    IDLE,
    UNKNOWN,
}

enum class BatteryPowerMethod {
    NONE,
    INSTANT,
    INSTANT_ASSUMED_MA,
    AVERAGE,
    CHARGE_COUNTER,
}

enum class PowerEstimateMode {
    NONE,
    CUMULATIVE_AVG,
    DELTA_INTERVAL,
}

enum class NetworkTransportType {
    NONE,
    WIFI,
    CELLULAR,
    ETHERNET,
    OTHER,
}

enum class UserProfileBadge {
    PRIMARY,
    SECURE_FOLDER,
    WORK_PROFILE,
    CLONE_OR_SECONDARY,
}

enum class ProtectionReason {
    NONE,
    SELF,
    SHIZUKU,
    SYSTEM_UID,
    CRITICAL_PACKAGE,
    LAUNCHER,
    SAMSUNG_DEX,
    PERSISTENT_APP,
    SHARED_UID,
    MULTI_USER_UNVERIFIED,
    NOT_INSTALLED_FOR_USER,
    UID_MISMATCH,
    METADATA_UNVERIFIED,
}

enum class ForceStopStatus {
    SUCCESS_VERIFIED,
    STILL_RUNNING,
    UNVERIFIED,
    FAILED,
    PROTECTED_SKIPPED,
    SHIZUKU_DISCONNECTED,
}

data class ForceStopResult(
    val packageName: String,
    val userId: Int,
    val status: ForceStopStatus,
    val protectionReason: ProtectionReason = ProtectionReason.NONE,
    val exitCode: Int = -1,
    val remainingProcesses: Int = 0,
    val detail: String = "",
)

data class BatchStopItemResult(
    val app: AppTaskEntry,
    val result: ForceStopResult,
)

data class BatchStopSummary(
    val items: List<BatchStopItemResult> = emptyList(),
) {
    val succeededCount: Int get() = items.count { it.result.status == ForceStopStatus.SUCCESS_VERIFIED }
    val failedCount: Int get() = items.count {
        it.result.status == ForceStopStatus.FAILED || it.result.status == ForceStopStatus.SHIZUKU_DISCONNECTED
    }
    val skippedProtectedCount: Int get() = items.count { it.result.status == ForceStopStatus.PROTECTED_SKIPPED }
    val unverifiedCount: Int get() = items.count {
        it.result.status == ForceStopStatus.UNVERIFIED || it.result.status == ForceStopStatus.STILL_RUNNING
    }
}

/** A single real timestamped measurement for 60-second live charts; null records a gap. */
data class TimeSeriesPoint(
    val timestampMs: Long,
    val value: Double?,
)

/** Dual real timestamped series for Disk R/W and Network Down/Up 60-second charts. */
data class DualSeriesPoint(
    val timestampMs: Long,
    val primary: Double?,
    val secondary: Double?,
)

data class CpuCoreUsage(
    val coreIndex: Int,
    val usagePercent: Double,
)

data class DeviceCpuSnapshot(
    val usagePercent: Double? = null,
    val source: CpuSource = CpuSource.NONE,
    val isIntervalAverage: Boolean = true,
    val windowMs: Long? = null,
    val coreCount: Int = 0,
    val currentFreqMhz: Double? = null,
    val maxFreqMhz: Double? = null,
    val perCoreUsage: List<CpuCoreUsage> = emptyList(),
    val timestampMs: Long = 0L,
)

data class DeviceRamSnapshot(
    val totalBytes: Long? = null,
    val usedBytes: Long? = null,
    val availableBytes: Long? = null,
    val usagePercent: Double? = null,
    val buffersBytes: Long? = null,
    val cachedBytes: Long? = null,
    val source: RamSource = RamSource.NONE,
    val timestampMs: Long = 0L,
)

data class ZramSnapshot(
    val available: Boolean = false,
    val configuredBytes: Long? = null,
    val origDataBytes: Long? = null,
    val comprDataBytes: Long? = null,
    val memUsedTotalBytes: Long? = null,
    val compressionRatio: Double? = null,
    val usagePercent: Double? = null,
    val swapTotalBytes: Long? = null,
    val swapUsedBytes: Long? = null,
    val swapFreeBytes: Long? = null,
    val deviceCount: Int = 0,
    val timestampMs: Long = 0L,
)

data class GpuSnapshot(
    val available: Boolean = false,
    val modelName: String? = null,
    val usagePercent: Double? = null,
    val currentFreqMhz: Double? = null,
    val maxFreqMhz: Double? = null,
    val temperatureC: Double? = null,
    val sourceLabel: String = "unavailable",
    val timestampMs: Long = 0L,
)

data class StorageSnapshot(
    val totalDataBytes: Long? = null,
    val usedDataBytes: Long? = null,
    val freeDataBytes: Long? = null,
    val usagePercent: Double? = null,
    val readBytesPerSec: Double? = null,
    val writeBytesPerSec: Double? = null,
    val activePercent: Double? = null,
    val diskDeviceLabel: String? = null,
    val ioAvailable: Boolean = false,
    val timestampMs: Long = 0L,
)

data class NetworkSnapshot(
    val transport: NetworkTransportType = NetworkTransportType.NONE,
    val isVpnActive: Boolean = false,
    val downloadBytesPerSec: Double? = null,
    val uploadBytesPerSec: Double? = null,
    val sessionDownloadBytes: Long = 0L,
    val sessionUploadBytes: Long = 0L,
    val sourceLabel: String = "TrafficStats",
    val timestampMs: Long = 0L,
)

data class DeviceBatterySnapshot(
    val percent: Int? = null,
    val voltageMv: Int? = null,
    val currentUa: Long? = null,
    val signedPowerWatts: Double? = null,
    val temperatureC: Double? = null,
    val flowState: PowerFlowState = PowerFlowState.UNKNOWN,
    val plugged: Boolean? = null,
    val currentUnitAssumedMa: Boolean = false,
    val currentMethod: BatteryPowerMethod = BatteryPowerMethod.NONE,
    val timestampMs: Long = 0L,
) {
    /**
     * When plugged in with near-zero net battery flow (e.g., full battery or bypass charging),
     * battery power of 0 W does NOT mean the device consumes zero power.
     */
    val isPluggedZeroFlowNoteNeeded: Boolean
        get() = plugged == true && (
            flowState == PowerFlowState.PLUGGED_IDLE ||
                (signedPowerWatts != null && kotlin.math.abs(signedPowerWatts) < 0.15)
            )
}

data class AndroidUserInfo(
    val userId: Int,
    val name: String,
    val flagsHex: String = "",
    val badge: UserProfileBadge = UserProfileBadge.PRIMARY,
)

data class ProcStatTicks(
    val user: Long,
    val nice: Long,
    val system: Long,
    val idle: Long,
    val iowait: Long,
    val irq: Long,
    val softirq: Long,
    val steal: Long,
) {
    val idleTotal: Long get() = idle + iowait
    val busyTotal: Long get() = user + nice + system + irq + softirq + steal
    val grandTotal: Long get() = busyTotal + idleTotal
}

data class ProcessStatSample(
    val pid: Int,
    val startTimeTicks: Long,
    val cpuTicks: Long,
)

data class RawProcessEntry(
    val pid: Int,
    val ppid: Int,
    val uid: Int,
    val userId: Int,
    val processName: String,
    val packageName: String,
    val rssKb: Long?,
    val vszKb: Long?,
    val state: String,
    val startTimeTicks: Long? = null,
)

data class AppPowerStats(
    val uid: Int,
    val consumedMah: Double?,
    val avgPowerMw: Double?,
    val foregroundMs: Long?,
    val backgroundMs: Long?,
    val wakeLockMs: Long?,
    val wakeLockCount: Int?,
    val mobileRxBytes: Long?,
    val mobileTxBytes: Long?,
    val wifiRxBytes: Long?,
    val wifiTxBytes: Long?,
    val statsWindowMs: Long?,
    val estimateMode: PowerEstimateMode = PowerEstimateMode.CUMULATIVE_AVG,
    val deltaWindowMs: Long? = null,
) {
    val totalNetworkBytes: Long?
        get() {
            val parts = listOfNotNull(mobileRxBytes, mobileTxBytes, wifiRxBytes, wifiTxBytes)
            return if (parts.isEmpty()) null else parts.sum()
        }
}

data class BatteryStatsSnapshot(
    val available: Boolean = false,
    val formatLabel: String = "none",
    val windowMs: Long? = null,
    val startClockTimeMs: Long? = null,
    val bootId: String = "",
    val resetDetected: Boolean = false,
    val truncated: Boolean = false,
    val nominalVoltageV: Double = DEFAULT_NOMINAL_VOLTAGE_V,
    val byUid: Map<Int, AppPowerStats> = emptyMap(),
    val error: String = "",
    val timestampMs: Long = 0L,
) {
    companion object {
        const val DEFAULT_NOMINAL_VOLTAGE_V = 3.85
    }
}

data class AppTaskEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val userId: Int,
    val userBadge: UserProfileBadge = UserProfileBadge.PRIMARY,
    val userLabel: String = "Owner",
    val isSystemApp: Boolean = false,
    val isPersistent: Boolean = false,
    val isSharedUid: Boolean = false,
    val sharedUidPackages: List<String> = emptyList(),
    val protectionReason: ProtectionReason = ProtectionReason.NONE,
    val cpuPercent: Double? = null,
    val cpuSource: CpuSource = CpuSource.NONE,
    val ramBytes: Long? = null,
    val ramMetricType: MemoryMetricType = MemoryMetricType.NONE,
    val processCount: Int = 0,
    val processNames: List<String> = emptyList(),
    val powerStats: AppPowerStats? = null,
) {
    val stableKey: String get() = "$userId:$packageName"
    val isProtected: Boolean get() = protectionReason != ProtectionReason.NONE
    val canForceStop: Boolean get() = !isProtected && processCount > 0
}

data class TelemetryCapabilities(
    val probed: Boolean = false,
    val shellUid: Int = -1,
    val androidSdk: Int = 0,
    val oneUiPlatform: Int = 0,
    val bootId: String = "",
    val procStatReadable: Boolean = false,
    val procMeminfoReadable: Boolean = false,
    val procPidStatReadable: Boolean = false,
    val dumpsysCpuinfoReadable: Boolean = false,
    val dumpsysMeminfoReadable: Boolean = false,
    val dumpsysBatteryStatsReadable: Boolean = false,
    val psReadable: Boolean = false,
    val zramReadable: Boolean = false,
    val gpuReadable: Boolean = false,
    val diskstatsReadable: Boolean = false,
    val netDevReadable: Boolean = false,
    val userCount: Int = 1,
    val error: String = "",
)

data class StageDiagnostics(
    val bindMs: Long = -1L,
    val bindStatus: String = "idle",
    val inventoryMs: Long = -1L,
    val inventoryBytes: Int = 0,
    val inventoryCount: Int = 0,
    val inventoryError: String = "",
    val fastMs: Long = -1L,
    val fastBytes: Int = 0,
    val fastError: String = "",
    val psTruncated: Boolean = false,
    val psRawLines: Int = 0,
    val psParsedCount: Int = 0,
    val pssMs: Long = -1L,
    val pssBytes: Int = 0,
    val pssCount: Int = 0,
    val pssTruncated: Boolean = false,
    val pssError: String = "",
    val resourceMs: Long = -1L,
    val resourceBytes: Int = 0,
    val resourceError: String = "",
    val batteryStatsMs: Long = -1L,
    val batteryStatsBytes: Int = 0,
    val batteryStatsFormat: String = "none",
    val batteryStatsTruncated: Boolean = false,
    val batteryStatsError: String = "",
)

data class TaskManagerUiState(
    val shizukuReady: Boolean = false,
    val loadStage: TaskLoadStage = TaskLoadStage.IDLE,
    val loadError: String? = null,
    val batteryStatsStage: TaskLoadStage = TaskLoadStage.IDLE,
    val batteryStatsError: String? = null,
    val isRefreshing: Boolean = false,
    val isOperating: Boolean = false,
    val hasValidProcessSnapshot: Boolean = false,
    val capabilities: TelemetryCapabilities = TelemetryCapabilities(),
    val diagnostics: StageDiagnostics = StageDiagnostics(),
    val cpu: DeviceCpuSnapshot = DeviceCpuSnapshot(),
    val ram: DeviceRamSnapshot = DeviceRamSnapshot(),
    val zram: ZramSnapshot = ZramSnapshot(),
    val gpu: GpuSnapshot = GpuSnapshot(),
    val storage: StorageSnapshot = StorageSnapshot(),
    val network: NetworkSnapshot = NetworkSnapshot(),
    val battery: DeviceBatterySnapshot = DeviceBatterySnapshot(),
    val batteryStatsWindowMs: Long? = null,
    val batteryStatsAvailable: Boolean = false,
    val batteryStatsResetNotice: Boolean = false,
    val batteryStatsEstimateMode: PowerEstimateMode = PowerEstimateMode.NONE,
    val runningProcessCount: Int? = null,
    val apps: List<AppTaskEntry> = emptyList(),
    val cpuHistory: List<TimeSeriesPoint> = emptyList(),
    val ramHistory: List<TimeSeriesPoint> = emptyList(),
    val zramHistory: List<TimeSeriesPoint> = emptyList(),
    val gpuHistory: List<TimeSeriesPoint> = emptyList(),
    val storageIoHistory: List<DualSeriesPoint> = emptyList(),
    val networkHistory: List<DualSeriesPoint> = emptyList(),
    val powerHistory: List<TimeSeriesPoint> = emptyList(),
    val searchQuery: String = "",
    val sortField: TaskSortField = TaskSortField.CPU,
    val powerSortField: PowerSortField = PowerSortField.AVG_POWER_MW,
    val multiSelectEnabled: Boolean = false,
    val selectedKeys: Set<String> = emptySet(),
    val lastUpdatedMs: Long = 0L,
    val lastProcessUpdateMs: Long = 0L,
    val lastMeminfoDumpMs: Long = 0L,
    val lastBatteryStatsMs: Long = 0L,
    val isDataStale: Boolean = false,
    val statusMessage: String? = null,
) {
    val runningAppCount: Int? get() = if (hasValidProcessSnapshot) apps.count { it.processCount > 0 } else null
    val protectedAppCount: Int get() = apps.count { it.isProtected }
}

object TaskFormat {
    const val DASH = "—"

    fun percent(value: Double?, decimals: Int = 1): String {
        val v = value?.takeIf { it.isFinite() && it >= 0.0 } ?: return DASH
        return String.format(Locale.US, "%.${decimals}f%%", v.coerceAtMost(100.0))
    }

    fun bytes(bytes: Long?): String {
        val b = bytes?.takeIf { it >= 0L } ?: return DASH
        val mb = b / (1024.0 * 1024.0)
        return when {
            mb >= 1024.0 -> String.format(Locale.US, "%.2f GB", mb / 1024.0)
            mb >= 1.0 -> String.format(Locale.US, "%.0f MB", mb)
            b >= 1024L -> String.format(Locale.US, "%.0f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    fun speedBytesPerSec(bytesPerSec: Double?): String {
        val v = bytesPerSec?.takeIf { it.isFinite() && it >= 0.0 } ?: return DASH
        return when {
            v >= 1_048_576.0 -> String.format(Locale.US, "%.2f MB/s", v / 1_048_576.0)
            v >= 1024.0 -> String.format(Locale.US, "%.0f KB/s", v / 1024.0)
            else -> String.format(Locale.US, "%.0f B/s", v)
        }
    }

    fun mhz(value: Double?): String {
        val v = value?.takeIf { it.isFinite() && it > 0.0 } ?: return DASH
        return if (v >= 1000.0) {
            String.format(Locale.US, "%.2f GHz", v / 1000.0)
        } else {
            String.format(Locale.US, "%.0f MHz", v)
        }
    }

    fun ratio(value: Double?): String {
        val v = value?.takeIf { it.isFinite() && it > 0.0 } ?: return DASH
        return String.format(Locale.US, "%.2f:1", v)
    }

    fun watts(value: Double?, showSign: Boolean = false): String {
        val v = value?.takeIf { it.isFinite() } ?: return DASH
        val absVal = kotlin.math.abs(v)
        val sign = when {
            !showSign -> ""
            v > 0.05 -> "+"
            v < -0.05 -> "-"
            else -> ""
        }
        return String.format(Locale.US, "%s%.2f W", sign, absVal)
    }

    fun milliwatts(value: Double?): String {
        val v = value?.takeIf { it.isFinite() && it >= 0.0 } ?: return DASH
        return if (v >= 1000.0) {
            String.format(Locale.US, "%.2f W", v / 1000.0)
        } else {
            String.format(Locale.US, "%.0f mW", v)
        }
    }

    fun milliAmpHours(value: Double?): String {
        val v = value?.takeIf { it.isFinite() && it >= 0.0 } ?: return DASH
        return if (v >= 100.0) {
            String.format(Locale.US, "%.0f mAh", v)
        } else {
            String.format(Locale.US, "%.1f mAh", v)
        }
    }

    fun voltageVolts(voltageMv: Int?): String {
        val v = voltageMv?.takeIf { it > 0 } ?: return DASH
        return String.format(Locale.US, "%.2f V", v / 1000.0)
    }

    fun currentMilliamps(currentUa: Long?): String {
        val c = currentUa ?: return DASH
        return String.format(Locale.US, "%+.0f mA", c / 1000.0)
    }

    fun temperatureC(value: Double?): String {
        val v = value?.takeIf { it.isFinite() && it in -40.0..120.0 } ?: return DASH
        return String.format(Locale.US, "%.1f °C", v)
    }

    fun duration(ms: Long?): String {
        val totalMs = ms?.takeIf { it >= 0L } ?: return DASH
        val totalSec = totalMs / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> String.format(Locale.US, "%ds", s)
        }
    }

    fun networkBytes(bytes: Long?): String {
        val b = bytes?.takeIf { it >= 0L } ?: return DASH
        return when {
            b >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824.0)
            b >= 1_048_576L -> String.format(Locale.US, "%.1f MB", b / 1_048_576.0)
            b >= 1024L -> String.format(Locale.US, "%.0f KB", b / 1024.0)
            else -> "$b B"
        }
    }
}
