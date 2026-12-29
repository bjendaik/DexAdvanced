package vn.spenairmouse.dex

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.hardware.input.InputManager
import android.os.Build
import android.view.InputDevice
import kotlin.math.roundToInt

internal data class SpenBatteryReading(
    val percent: Int,
    val source: String,
) {
    init {
        require(percent in 0..100) { "Invalid S Pen battery percentage: $percent" }
    }
}

internal data class SpenBatteryProbeReport(
    val percent: Int?,
    val source: String?,
    val spenFound: Boolean,
    val supportedSources: List<String>,
    val reason: String,
    val discoveredServices: List<String> = emptyList(),
    val probeDetails: List<String> = emptyList(),
) {
    val reading: SpenBatteryReading?
        get() = percent?.takeIf { it in 0..100 }?.let { level ->
            SpenBatteryReading(level, source ?: "unknown")
        }

    fun serialize(): String {
        val parts = listOf(
            "percent=${percent ?: -1}",
            "source=${cleanField(source.orEmpty())}",
            "spenFound=$spenFound",
            "supported=${cleanField(supportedSources.joinToString(","))}",
            "reason=${cleanField(reason)}",
            "services=${cleanField(discoveredServices.joinToString(","))}",
            "probes=${cleanField(probeDetails.joinToString(" | "))}",
        )
        return SpenBatterySanitizer.redact(parts.joinToString("\n"))
    }

    fun diagnosticLines(): List<String> = buildList {
        val resultLabel = percent?.let { "$it% (${source ?: "unknown"})" } ?: "unavailable"
        add(
            SpenBatterySanitizer.redact(
                "battery.result=$resultLabel spenFound=$spenFound reason=$reason"
            )
        )
        add(
            SpenBatterySanitizer.redact(
                "battery.supported=${supportedSources.ifEmpty { listOf("none") }.joinToString(",")}"
            )
        )
        if (discoveredServices.isNotEmpty()) {
            add(
                SpenBatterySanitizer.redact(
                    "battery.services=${discoveredServices.joinToString(",")}"
                )
            )
        }
        if (probeDetails.isNotEmpty()) {
            add(
                SpenBatterySanitizer.redact(
                    "battery.probes=${probeDetails.joinToString(" ; ")}"
                )
            )
        }
    }

    companion object {
        private fun cleanField(value: String): String =
            value.replace('\n', ' ').replace('\r', ' ').trim()

        fun deserialize(raw: String?): SpenBatteryProbeReport? {
            if (raw.isNullOrBlank()) return null
            val map = LinkedHashMap<String, String>()
            raw.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            if (map.isEmpty()) return null
            val percent = map["percent"]?.toIntOrNull()?.takeIf { it in 0..100 }
            val source = map["source"]?.takeIf { it.isNotBlank() }
            val spenFound = map["spenFound"].equals("true", ignoreCase = true)
            val supported = map["supported"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            val reason = map["reason"]?.takeIf { it.isNotBlank() } ?: if (percent != null) "ok" else "unavailable"
            val services = map["services"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            val probes = map["probes"]?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            return SpenBatteryProbeReport(
                percent = percent,
                source = source,
                spenFound = spenFound,
                supportedSources = supported,
                reason = reason,
                discoveredServices = services,
                probeDetails = probes,
            )
        }

        fun merge(local: SpenBatteryProbeReport, remote: SpenBatteryProbeReport?): SpenBatteryProbeReport {
            if (remote == null) return local
            val winnerPercent = local.percent ?: remote.percent
            val winnerSource = if (local.percent != null) local.source else remote.source
            val spenFound = local.spenFound || remote.spenFound
            val supported = (local.supportedSources + remote.supportedSources).distinct()
            val details = (local.probeDetails + remote.probeDetails).distinct()
            val reason = when {
                winnerPercent != null -> "ok"
                spenFound -> remote.reason.takeIf { it != "unavailable" && it != "spen_not_found" }
                    ?: local.reason.takeIf { it != "unavailable" && it != "spen_not_found" }
                    ?: "spen_found_battery_unavailable"
                else -> "spen_not_found_in_bt_or_samsung_services"
            }
            return SpenBatteryProbeReport(
                percent = winnerPercent,
                source = winnerSource,
                spenFound = spenFound,
                supportedSources = supported,
                reason = reason,
                discoveredServices = (local.discoveredServices + remote.discoveredServices).distinct(),
                probeDetails = details,
            )
        }
    }
}

internal object SpenBatterySanitizer {
    private val MAC_PATTERN = Regex("""\b([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""")
    private val LONG_HEX_PATTERN = Regex("""\b(?:0x)?[0-9A-Fa-f]{12,}\b""")

    fun redact(text: String): String =
        text.replace(MAC_PATTERN, "[MAC]")
            .replace(LONG_HEX_PATTERN, "[HEX]")
            .trim()
}

internal data class SpenDumpParseResult(
    val percent: Int?,
    val spenFound: Boolean,
    val disconnectedFound: Boolean,
)

internal object SpenBatteryParser {
    private val SPEN_NAME_PATTERN = Regex("""(?i)(?:^|[^a-z0-9])(s[\s-]?pen|spen|e-?pen)(?:$|[^a-z0-9])""")
    private val SPEN_DUMP_PATTERN = Regex(
        """(?i)(?:^|[^a-z0-9])(s[\s-]?pen|spen|e-?pen)(?:$|[^a-z0-9])|(?:^|[^a-z0-9])(ble[\s_]?spen|remote[\s_]?spen|spen(?:battery|manager|service|driver|device|remote|gesture|info))"""
    )
    private val DISCONNECTED_PATTERN = Regex(
        """(?i)(isConnected\s*[=:]\s*false|connected\s*[=:]\s*false|connectionState\s*[=:]\s*(0|DISCONNECTED)|state\s*[=:]\s*DISCONNECTED|\bdisconnected\b|\bunpaired\b|\boffline\b)"""
    )
    private val BATTERY_VALUE_PATTERNS = listOf(
        Regex("""(?i)\b(?:m?spenBattery(?:Level)?|bleSpenBattery(?:Level)?|m?BatteryLevel|batteryPercent(?:age)?|extra_battery_level|battery_level|battery)\s*[=:]\s*(-?\d+)\s*%?"""),
        Regex("""(?i)\bbattery\s+level\s*[=:]\s*(-?\d+)\s*%?"""),
        Regex("""(?i)\bbattery\s*\(\s*(-?\d+)\s*%?\s*\)"""),
    )
    private val COMPANION_SECTION_PATTERN = Regex(
        """(?i)(SemCompanionDeviceBatteryInfo|DeviceBatteryInfo|CompanionDeviceBattery)"""
    )
    private val DEVICE_HEADER_PATTERN = Regex(
        """(?i)(SemCompanionDeviceBatteryInfo|deviceName\s*[=:]|mDeviceName\s*[=:]|DeviceInfo\s*[\{\[]|CachedBluetoothDevice|BluetoothDevice\s*[\{\[]|RemoteDevice\s*[\{\[])"""
    )
    private val SERVICE_DISCOVERY_PATTERN = Regex(
        """(?i)(battery|spen|aircommand)"""
    )
    private val SERVICE_DISCOVERY_EXCLUDE = Regex(
        """(?i)^(batterystats|batteryproperties)$"""
    )

    fun isSpenDeviceName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return SPEN_NAME_PATTERN.containsMatchIn(name)
    }

    fun filterCandidateSystemServices(serviceListOutput: String?): List<String> {
        if (serviceListOutput.isNullOrBlank()) return emptyList()
        return serviceListOutput.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Currently running") && !it.contains(' ') }
            .filter { SERVICE_DISCOVERY_PATTERN.containsMatchIn(it) && !SERVICE_DISCOVERY_EXCLUDE.matches(it) }
            .distinct()
            .take(16)
            .toList()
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

    fun validateInputDeviceBattery(
        deviceName: String?,
        isStylus: Boolean,
        batteryPresent: Boolean,
        capacity: Float,
    ): Int? {
        if (!batteryPresent) return null
        if (!isStylus && !isSpenDeviceName(deviceName)) return null
        if (isStylus && !deviceName.isNullOrBlank() && !isSpenDeviceName(deviceName)) {
            // Only accept unnamed/S Pen/e-pen stylus devices to avoid misreading external tablets.
            return null
        }
        if (!capacity.isFinite() || capacity < 0f || capacity > 1f) return null
        return (capacity * 100f).roundToInt().coerceIn(0, 100)
    }

    fun parseAirCommandDump(dump: String?): Int? = inspectAirCommandDump(dump).percent

    fun inspectAirCommandDump(dump: String?): SpenDumpParseResult {
        if (dump.isNullOrBlank()) return SpenDumpParseResult(null, spenFound = false, disconnectedFound = false)
        return inspectSpenTaggedBlocks(dump, requireSpenKeyword = true)
    }

    fun parseSpenGestureDump(dump: String?): Int? = inspectSpenGestureDump(dump).percent

    fun inspectSpenGestureDump(dump: String?): SpenDumpParseResult {
        if (dump.isNullOrBlank()) return SpenDumpParseResult(null, spenFound = false, disconnectedFound = false)
        return inspectSpenTaggedBlocks(dump, requireSpenKeyword = true)
    }

    fun parseBluetoothManagerDump(dump: String?): Int? = inspectBluetoothManagerDump(dump).percent

    fun inspectBluetoothManagerDump(dump: String?): SpenDumpParseResult {
        if (dump.isNullOrBlank()) return SpenDumpParseResult(null, spenFound = false, disconnectedFound = false)
        return inspectSpenTaggedBlocks(dump, requireSpenKeyword = true)
    }

    /**
     * Parses Samsung companion device battery section in `dumpsys battery`.
     * Strictly ignores top-level phone BatteryService `level:` lines.
     */
    fun parseCompanionBatteryDump(dump: String?): Int? = inspectCompanionBatteryDump(dump).percent

    fun inspectCompanionBatteryDump(dump: String?): SpenDumpParseResult {
        if (dump.isNullOrBlank()) return SpenDumpParseResult(null, spenFound = false, disconnectedFound = false)
        val lines = dump.lineSequence().toList()
        val companionStart = lines.indexOfFirst { COMPANION_SECTION_PATTERN.containsMatchIn(it) }
        if (companionStart < 0) return SpenDumpParseResult(null, spenFound = false, disconnectedFound = false)
        val companionText = lines.subList(companionStart, lines.size).joinToString("\n")
        return inspectSpenTaggedBlocks(companionText, requireSpenKeyword = true)
    }

    /**
     * Parses a dedicated Samsung companion battery service dump (e.g. DeviceBatteryInfoService).
     */
    fun inspectDedicatedCompanionServiceDump(dump: String?): SpenDumpParseResult {
        if (dump.isNullOrBlank()) return SpenDumpParseResult(null, spenFound = false, disconnectedFound = false)
        return inspectSpenTaggedBlocks(dump, requireSpenKeyword = true)
    }

    private fun inspectSpenTaggedBlocks(text: String, requireSpenKeyword: Boolean): SpenDumpParseResult {
        val lines = text.lineSequence().toList()
        var blockLines = mutableListOf<String>()
        var blockHasSpen = !requireSpenKeyword
        var anySpenFound = false
        var anyDisconnected = false

        fun evaluateBlock(): Int? {
            if (!blockHasSpen || blockLines.isEmpty()) return null
            anySpenFound = true
            if (blockLines.any { DISCONNECTED_PATTERN.containsMatchIn(it) }) {
                anyDisconnected = true
                return null
            }
            for (line in blockLines) {
                val parsed = extractBatteryLevel(line)
                if (parsed != null) return parsed
            }
            return null
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                evaluateBlock()?.let { return SpenDumpParseResult(it, spenFound = true, disconnectedFound = anyDisconnected) }
                blockLines = mutableListOf()
                blockHasSpen = !requireSpenKeyword
                continue
            }
            val mentionsSpen = SPEN_DUMP_PATTERN.containsMatchIn(line)
            val startsNewDevice = DEVICE_HEADER_PATTERN.containsMatchIn(line)
            if (startsNewDevice && blockLines.isNotEmpty()) {
                evaluateBlock()?.let { return SpenDumpParseResult(it, spenFound = true, disconnectedFound = anyDisconnected) }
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
                if (blockLines.size >= 12) {
                    evaluateBlock()?.let { return SpenDumpParseResult(it, spenFound = true, disconnectedFound = anyDisconnected) }
                    blockLines = mutableListOf()
                    blockHasSpen = !requireSpenKeyword
                }
            }
        }
        val finalPercent = evaluateBlock()
        return SpenDumpParseResult(finalPercent, spenFound = anySpenFound, disconnectedFound = anyDisconnected)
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
     * Read-only local probes (Bluetooth bonded/GATT state + Android InputDevice.batteryState).
     * Never scans Bluetooth and never opens any Bluetooth/GATT connection.
     */
    @SuppressLint("MissingPermission")
    fun probeLocal(context: Context): SpenBatteryProbeReport {
        val supported = mutableListOf<String>()
        val details = mutableListOf<String>()
        var spenFound = false
        var percent: Int? = null
        var source: String? = null
        var reason = "spen_not_found"

        // 1. Public S Pen Remote SDK note
        details.add("sdk=no_public_battery_api")

        // 2. Read-only Bluetooth bonded / active GATT devices
        if (!context.hasPenPermission()) {
            details.add("bt=missing_bluetooth_connect_permission")
            reason = "missing_bluetooth_connect_permission"
        } else {
            val manager = runCatching { context.getSystemService(BluetoothManager::class.java) }.getOrNull()
            val adapter = manager?.adapter
            if (adapter == null) {
                details.add("bt=no_adapter")
            } else if (!adapter.isEnabled) {
                details.add("bt=adapter_disabled")
            } else {
                supported.add("bluetooth")
                val gattConnected = runCatching {
                    manager.getConnectedDevices(BluetoothProfile.GATT)
                }.getOrDefault(emptyList())
                val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
                val candidates = LinkedHashMap<String, Pair<BluetoothDevice, Boolean>>()
                gattConnected.forEach { device -> candidates[device.address] = device to true }
                bonded.forEach { device -> candidates.putIfAbsent(device.address, device to isDeviceConnected(device)) }

                var btSpenMatched = false
                var btSpenConnected = false
                var btRawLevel: Int? = null
                for ((device, connected) in candidates.values) {
                    val displayName = runCatching { device.alias ?: device.name }.getOrNull()
                        ?: runCatching { device.name }.getOrNull()
                    if (!SpenBatteryParser.isSpenDeviceName(displayName)) continue
                    btSpenMatched = true
                    spenFound = true
                    if (connected) btSpenConnected = true
                    val level = readDeviceBatteryLevel(device)
                    btRawLevel = level
                    val valid = level?.let { SpenBatteryParser.validateBluetoothBattery(displayName, connected, it) }
                    if (valid != null) {
                        percent = valid
                        source = "bluetooth"
                        reason = "ok"
                        break
                    }
                }
                details.add(
                    when {
                        percent != null -> "bt=ok(${percent}%,bonded=${bonded.size},gatt=${gattConnected.size})"
                        btSpenMatched && !btSpenConnected -> {
                            reason = "bt_spen_disconnected"
                            "bt=spen_disconnected(bonded=${bonded.size},gatt=${gattConnected.size})"
                        }
                        btSpenMatched -> {
                            reason = "bt_spen_battery_unknown(${btRawLevel ?: "null"})"
                            "bt=spen_level_unknown(${btRawLevel ?: "null"},bonded=${bonded.size},gatt=${gattConnected.size})"
                        }
                        else -> "bt=no_spen(bonded=${bonded.size},gatt=${gattConnected.size})"
                    }
                )
            }
        }

        // 3. Android 12+ InputDevice.batteryState (read-only public API)
        if (percent == null && Build.VERSION.SDK_INT >= 31) {
            val inputManager = runCatching { context.getSystemService(InputManager::class.java) }.getOrNull()
            if (inputManager != null) {
                supported.add("input_device")
                var stylusCount = 0
                var spenInputFound = false
                var presentCount = 0
                for (id in inputManager.inputDeviceIds) {
                    val dev = inputManager.getInputDevice(id) ?: continue
                    val isStylus = dev.supportsSource(InputDevice.SOURCE_STYLUS)
                    val isSpenName = SpenBatteryParser.isSpenDeviceName(dev.name)
                    if (!isStylus && !isSpenName) continue
                    stylusCount++
                    if (isSpenName) {
                        spenInputFound = true
                        spenFound = true
                    }
                    val state = dev.batteryState
                    if (state.isPresent) {
                        presentCount++
                        val valid = SpenBatteryParser.validateInputDeviceBattery(
                            deviceName = dev.name,
                            isStylus = isStylus,
                            batteryPresent = true,
                            capacity = state.capacity,
                        )
                        if (valid != null) {
                            percent = valid
                            source = "input_device"
                            reason = "ok"
                            break
                        }
                    }
                }
                details.add(
                    when {
                        source == "input_device" -> "input=ok(${percent}%)"
                        spenInputFound -> {
                            if (reason == "spen_not_found") reason = "input_spen_battery_not_present"
                            "input=spen_no_battery(stylus=$stylusCount,present=$presentCount)"
                        }
                        else -> "input=no_spen_battery(stylus=$stylusCount,present=$presentCount)"
                    }
                )
            }
        }

        return SpenBatteryProbeReport(
            percent = percent,
            source = source,
            spenFound = spenFound,
            supportedSources = supported,
            reason = reason,
            probeDetails = details,
        )
    }

    fun readFromBluetooth(context: Context): SpenBatteryReading? = probeLocal(context).reading

    private fun isDeviceConnected(device: BluetoothDevice): Boolean = runCatching {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean
    }.getOrNull() == true

    private fun readDeviceBatteryLevel(device: BluetoothDevice): Int? = runCatching {
        BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(device) as? Int
    }.getOrNull()
}
