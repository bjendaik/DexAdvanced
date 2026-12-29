package vn.spenairmouse.dex

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context

internal data class SpenBatteryReading(
    val percent: Int,
    val source: String,
) {
    init {
        require(percent in 0..100) { "Invalid S Pen battery percentage: $percent" }
    }
}

internal object SpenBatteryParser {
    private val SPEN_NAME_PATTERN = Regex("""(?i)\b(s[\s-]?pen|spen)\b""")
    private val SPEN_DUMP_PATTERN = Regex(
        """(?i)(\bs[\s-]?pen\b|\bspen\b|\bble[\s_]?spen|\bremote[\s_]?spen|\bspen(?:battery|manager|service|driver|device|remote|gesture|info))"""
    )
    private val DISCONNECTED_PATTERN = Regex(
        """(?i)(isConnected\s*[=:]\s*false|connected\s*[=:]\s*false|connectionState\s*[=:]\s*(0|DISCONNECTED)|state\s*[=:]\s*DISCONNECTED|\bdisconnected\b|\bunpaired\b|\boffline\b)"""
    )
    private val BATTERY_VALUE_PATTERNS = listOf(
        Regex("""(?i)\b(?:m?spenBattery(?:Level)?|bleSpenBattery(?:Level)?|batteryLevel|mBatteryLevel|batteryPercent(?:age)?|battery)\s*[=:]\s*(-?\d+)\s*%?"""),
        Regex("""(?i)\bbattery\s*\(\s*(-?\d+)\s*%?\s*\)"""),
    )
    private val COMPANION_SECTION_PATTERN = Regex(
        """(?i)(SemCompanionDeviceBatteryInfo|DeviceBatteryInfo|CompanionDeviceBattery)"""
    )

    fun isSpenDeviceName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return SPEN_NAME_PATTERN.containsMatchIn(name)
    }

    fun validateBluetoothBattery(
        deviceName: String?,
        connected: Boolean,
        rawBatteryLevel: Int,
    ): Int? {
        if (!connected) return null
        if (!isSpenDeviceName(deviceName)) return null
        return rawBatteryLevel.takeIf { it in 0..100 }
    }

    /**
     * Parses Samsung AirCommand service dump (`dumpsys activity service com.samsung.android.service.aircommand`).
     * Accepts a battery reading only from an S Pen block that is not marked disconnected and yields 0..100.
     */
    fun parseAirCommandDump(dump: String?): Int? {
        if (dump.isNullOrBlank()) return null
        return parseSpenTaggedBlocks(dump, requireSpenKeyword = true)
    }

    /**
     * Parses Samsung `spengestureservice` dump.
     */
    fun parseSpenGestureDump(dump: String?): Int? {
        if (dump.isNullOrBlank()) return null
        return parseSpenTaggedBlocks(dump, requireSpenKeyword = true)
    }

    /**
     * Parses Samsung companion device battery section in `dumpsys battery` or `dumpsys device_battery_info`.
     * Strictly ignores top-level phone BatteryService `level:` lines.
     */
    fun parseCompanionBatteryDump(dump: String?): Int? {
        if (dump.isNullOrBlank()) return null
        val lines = dump.lineSequence().toList()
        val companionStart = lines.indexOfFirst { COMPANION_SECTION_PATTERN.containsMatchIn(it) }
        if (companionStart < 0) return null
        val companionText = lines.subList(companionStart, lines.size).joinToString("\n")
        return parseSpenTaggedBlocks(companionText, requireSpenKeyword = true)
    }

    private val DEVICE_HEADER_PATTERN = Regex(
        """(?i)(SemCompanionDeviceBatteryInfo|deviceName\s*[=:]|mDeviceName\s*[=:]|DeviceInfo\s*[\{\[])"""
    )

    private fun parseSpenTaggedBlocks(text: String, requireSpenKeyword: Boolean): Int? {
        val lines = text.lineSequence().toList()
        var blockLines = mutableListOf<String>()
        var blockHasSpen = !requireSpenKeyword

        fun evaluateBlock(): Int? {
            if (!blockHasSpen || blockLines.isEmpty()) return null
            if (blockLines.any { DISCONNECTED_PATTERN.containsMatchIn(it) }) return null
            for (line in blockLines) {
                val parsed = extractBatteryLevel(line)
                if (parsed != null) return parsed
            }
            return null
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                evaluateBlock()?.let { return it }
                blockLines = mutableListOf()
                blockHasSpen = !requireSpenKeyword
                continue
            }
            val mentionsSpen = SPEN_DUMP_PATTERN.containsMatchIn(line)
            val startsNewDevice = DEVICE_HEADER_PATTERN.containsMatchIn(line)
            if (startsNewDevice && blockLines.isNotEmpty()) {
                evaluateBlock()?.let { return it }
                blockLines = mutableListOf()
                blockHasSpen = !requireSpenKeyword
            }
            if (mentionsSpen) {
                if (blockLines.isNotEmpty() && !blockHasSpen) {
                    blockLines = mutableListOf()
                }
                blockHasSpen = true
            }
            if (blockHasSpen) {
                blockLines.add(line)
                if (blockLines.size >= 10) {
                    evaluateBlock()?.let { return it }
                    blockLines = mutableListOf()
                    blockHasSpen = !requireSpenKeyword
                }
            }
        }
        return evaluateBlock()
    }

    private fun extractBatteryLevel(line: String): Int? {
        for (pattern in BATTERY_VALUE_PATTERNS) {
            val match = pattern.find(line) ?: continue
            val value = match.groupValues[1].toIntOrNull() ?: continue
            if (value in 0..100) return value
        }
        return null
    }
}

internal class SpenBatteryThrottle(
    private val minIntervalMillis: Long = DEFAULT_MIN_INTERVAL_MILLIS,
) {
    private var lastQueryAt: Long = -1L

    fun shouldQuery(nowMillis: Long, force: Boolean = false): Boolean {
        if (force || lastQueryAt < 0L || nowMillis - lastQueryAt >= minIntervalMillis) {
            lastQueryAt = nowMillis
            return true
        }
        return false
    }

    fun reset() {
        lastQueryAt = -1L
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MILLIS = 60_000L
    }
}

internal object SpenBatteryReader {
    /**
     * Read-only lookup from Android Bluetooth stack (bonded or currently connected GATT devices).
     * Never scans and never opens a Bluetooth/GATT connection to avoid interfering with AirCommand.
     */
    @SuppressLint("MissingPermission")
    fun readFromBluetooth(context: Context): SpenBatteryReading? {
        if (!context.hasPenPermission()) return null
        val manager = runCatching { context.getSystemService(BluetoothManager::class.java) }.getOrNull()
            ?: return null
        val adapter = manager.adapter ?: return null
        if (!adapter.isEnabled) return null

        val candidates = LinkedHashMap<String, Pair<BluetoothDevice, Boolean>>()
        runCatching {
            manager.getConnectedDevices(BluetoothProfile.GATT)
        }.getOrDefault(emptyList()).forEach { device ->
            candidates[device.address] = device to true
        }
        runCatching {
            adapter.bondedDevices.orEmpty()
        }.getOrDefault(emptySet()).forEach { device ->
            candidates.putIfAbsent(device.address, device to isDeviceConnected(device))
        }

        for ((device, connected) in candidates.values) {
            val displayName = runCatching { device.alias ?: device.name }.getOrNull()
                ?: runCatching { device.name }.getOrNull()
            val level = readDeviceBatteryLevel(device) ?: continue
            val valid = SpenBatteryParser.validateBluetoothBattery(displayName, connected, level)
            if (valid != null) {
                return SpenBatteryReading(valid, "bluetooth")
            }
        }
        return null
    }

    private fun isDeviceConnected(device: BluetoothDevice): Boolean = runCatching {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean
    }.getOrNull() == true

    private fun readDeviceBatteryLevel(device: BluetoothDevice): Int? = runCatching {
        BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(device) as? Int
    }.getOrNull()
}
