package com.dexadvanced.gamemapper

/**
 * Pure, JVM-testable multi-source input device discovery, `/proc/bus/input/devices` parser,
 * bounded `getevent -lp/-i` parser, Android `InputDevice` correlation, and compact 12-line
 * TXT diagnostic formatter.
 *
 * Zero Android framework runtime imports so all discovery and classification logic is unit-testable.
 */
object InputDeviceDiscovery {
    // Canonical Android InputDevice source bitmasks (android.view.InputDevice)
    const val SOURCE_KEYBOARD = 0x00000101
    const val SOURCE_DPAD = 0x00000201
    const val SOURCE_GAMEPAD = 0x00000401
    const val SOURCE_TOUCHSCREEN = 0x00001002
    const val SOURCE_MOUSE = 0x00002002
    const val SOURCE_STYLUS = 0x00004002
    const val SOURCE_BLUETOOTH_STYLUS = 0x0000C002
    const val SOURCE_MOUSE_RELATIVE = 0x00020004
    const val SOURCE_TOUCHPAD = 0x00100008

    const val KEYBOARD_TYPE_NONE = 0
    const val KEYBOARD_TYPE_NON_ALPHABETIC = 1
    const val KEYBOARD_TYPE_ALPHABETIC = 2

    const val MAX_DIAGNOSTIC_LINES = 12
    const val MAX_DIAGNOSTIC_LINE_LENGTH = 480

    private val EVENT_TOKEN_REGEX = Regex("""\bevent(\d+)\b""")
    private val HEX_ID_REGEX = Regex("""Bus=([0-9a-fA-F]+)\s+Vendor=([0-9a-fA-F]+)\s+Product=([0-9a-fA-F]+)""")
    private val NAME_FIELD_REGEX = Regex("""Name="([^"]*)"""")
    private val GETEVENT_ADD_REGEX = Regex("""^add\s+device\s+\d+:\s+/dev/input/(event\d+)""")
    private val GETEVENT_NAME_REGEX = Regex("""^\s*name:\s*"([^"]*)"""")
    private val GETEVENT_BUS_REGEX = Regex("""^\s*bus:\s*([0-9a-fA-FxX]+)""")
    private val GETEVENT_VENDOR_REGEX = Regex("""^\s*vendor\s+([0-9a-fA-FxX]+)""")
    private val GETEVENT_PRODUCT_REGEX = Regex("""^\s*product\s+([0-9a-fA-FxX]+)""")
    private val GETEVENT_EVENT_HEADER_REGEX = Regex("""^\s*(EV|KEY|REL|ABS|MSC|SW|LED|SND|REP|FF)\s*\(([0-9a-fA-Fa-f]+)\):\s*(.*)$""")
    private val GETEVENT_ERROR_REGEX = Regex("""/dev/input/(event\d+)[^\n]*?(permission denied|no such file|not found|denied|error)""", RegexOption.IGNORE_CASE)
    private val HEX_CODE_REGEX = Regex("""^[0-9a-fA-F]{1,4}$""")

    private val SYMBOLIC_KEY_CODES: Map<String, Int> = mapOf(
        "KEY_ESC" to InputBindings.EVDEV_ESC,
        "KEY_1" to InputBindings.EVDEV_1,
        "KEY_2" to InputBindings.EVDEV_2,
        "KEY_3" to InputBindings.EVDEV_3,
        "KEY_4" to InputBindings.EVDEV_4,
        "KEY_5" to InputBindings.EVDEV_5,
        "KEY_6" to InputBindings.EVDEV_6,
        "KEY_7" to InputBindings.EVDEV_7,
        "KEY_8" to InputBindings.EVDEV_8,
        "KEY_9" to InputBindings.EVDEV_9,
        "KEY_0" to InputBindings.EVDEV_0,
        "KEY_TAB" to InputBindings.EVDEV_TAB,
        "KEY_Q" to InputBindings.EVDEV_Q,
        "KEY_W" to InputBindings.EVDEV_W,
        "KEY_E" to InputBindings.EVDEV_E,
        "KEY_R" to InputBindings.EVDEV_R,
        "KEY_T" to InputBindings.EVDEV_T,
        "KEY_Y" to InputBindings.EVDEV_Y,
        "KEY_U" to InputBindings.EVDEV_U,
        "KEY_I" to InputBindings.EVDEV_I,
        "KEY_O" to InputBindings.EVDEV_O,
        "KEY_P" to InputBindings.EVDEV_P,
        "KEY_ENTER" to InputBindings.EVDEV_ENTER,
        "KEY_LEFTCTRL" to InputBindings.EVDEV_LEFTCTRL,
        "KEY_RIGHTCTRL" to InputBindings.EVDEV_RIGHTCTRL,
        "KEY_A" to InputBindings.EVDEV_A,
        "KEY_S" to InputBindings.EVDEV_S,
        "KEY_D" to InputBindings.EVDEV_D,
        "KEY_F" to InputBindings.EVDEV_F,
        "KEY_G" to InputBindings.EVDEV_G,
        "KEY_H" to InputBindings.EVDEV_H,
        "KEY_J" to InputBindings.EVDEV_J,
        "KEY_K" to InputBindings.EVDEV_K,
        "KEY_L" to InputBindings.EVDEV_L,
        "KEY_LEFTSHIFT" to InputBindings.EVDEV_LEFTSHIFT,
        "KEY_RIGHTSHIFT" to InputBindings.EVDEV_RIGHTSHIFT,
        "KEY_Z" to InputBindings.EVDEV_Z,
        "KEY_X" to InputBindings.EVDEV_X,
        "KEY_C" to InputBindings.EVDEV_C,
        "KEY_V" to InputBindings.EVDEV_V,
        "KEY_B" to InputBindings.EVDEV_B,
        "KEY_N" to InputBindings.EVDEV_N,
        "KEY_M" to InputBindings.EVDEV_M,
        "KEY_LEFTALT" to InputBindings.EVDEV_LEFTALT,
        "KEY_RIGHTALT" to InputBindings.EVDEV_RIGHTALT,
        "KEY_SPACE" to InputBindings.EVDEV_SPACE,
        "KEY_CAPSLOCK" to InputBindings.EVDEV_CAPSLOCK,
        "KEY_F1" to InputBindings.EVDEV_F1,
        "KEY_F2" to InputBindings.EVDEV_F2,
        "KEY_F3" to InputBindings.EVDEV_F3,
        "KEY_F4" to InputBindings.EVDEV_F4,
        "KEY_F5" to InputBindings.EVDEV_F5,
        "KEY_F6" to InputBindings.EVDEV_F6,
        "KEY_F7" to InputBindings.EVDEV_F7,
        "KEY_F8" to InputBindings.EVDEV_F8,
        "KEY_F9" to InputBindings.EVDEV_F9,
        "KEY_F10" to InputBindings.EVDEV_F10,
        "KEY_F11" to InputBindings.EVDEV_F11,
        "KEY_F12" to InputBindings.EVDEV_F12,
        "KEY_UP" to InputBindings.EVDEV_UP,
        "KEY_DOWN" to InputBindings.EVDEV_DOWN,
        "KEY_LEFT" to InputBindings.EVDEV_LEFT,
        "KEY_RIGHT" to InputBindings.EVDEV_RIGHT,
        "BTN_LEFT" to InputBindings.EVDEV_BTN_LEFT,
        "BTN_MOUSE" to InputBindings.EVDEV_BTN_LEFT,
        "BTN_RIGHT" to InputBindings.EVDEV_BTN_RIGHT,
        "BTN_MIDDLE" to InputBindings.EVDEV_BTN_MIDDLE,
        "BTN_SIDE" to InputBindings.EVDEV_BTN_SIDE,
        "BTN_EXTRA" to InputBindings.EVDEV_BTN_EXTRA,
    )

    private val SYMBOLIC_REL_CODES: Map<String, Int> = mapOf(
        "REL_X" to EvdevInputParser.REL_X,
        "REL_Y" to EvdevInputParser.REL_Y,
        "REL_WHEEL" to EvdevInputParser.REL_WHEEL,
    )

    private val SYMBOLIC_ABS_CODES: Map<String, Int> = mapOf(
        "ABS_MT_POSITION_X" to EvdevInputParser.ABS_MT_POSITION_X,
        "ABS_MT_POSITION_Y" to EvdevInputParser.ABS_MT_POSITION_Y,
    )

    data class AndroidInputDeviceInfo(
        val id: Int,
        val name: String,
        val descriptor: String = "",
        val vendorId: Int = 0,
        val productId: Int = 0,
        val sources: Int = 0,
        val keyboardType: Int = KEYBOARD_TYPE_NONE,
        val isVirtual: Boolean = false,
        val isExternal: Boolean = false,
        val hasGameplayKeys: Boolean = false,
        val hasMouseMotion: Boolean = false,
        val hasRelativeMotion: Boolean = false,
    )

    data class AndroidDiscoverySummary(
        val classifiedDevices: List<Pair<AndroidInputDeviceInfo, EvdevInputParser.DeviceRole>>,
        val keyboardCount: Int,
        val mouseCount: Int,
        val externalCount: Int,
        val virtualSkippedCount: Int,
        val error: String = "",
    )

    data class LinuxNodeMetadata(
        val eventName: String,
        val name: String? = null,
        val bus: Int = 0,
        val vendorId: Int = 0,
        val productId: Int = 0,
        val sysfsPath: String? = null,
        val evCapsHex: String? = null,
        val keyCapsHex: String? = null,
        val relCapsHex: String? = null,
        val absCapsHex: String? = null,
        val source: String = "unknown",
    ) {
        val devPath: String get() = "/dev/input/$eventName"
        val hasCapabilities: Boolean get() = !evCapsHex.isNullOrBlank() || !keyCapsHex.isNullOrBlank() || !relCapsHex.isNullOrBlank()
    }

    data class GetEventParseResult(
        val nodes: List<LinuxNodeMetadata>,
        val errors: List<String>,
    )

    data class ClassifiedLinuxNode(
        val eventName: String,
        val devPath: String,
        val name: String?,
        val role: EvdevInputParser.DeviceRole,
        val classificationSource: String,
        val vendorId: Int,
        val productId: Int,
        val sysfsPath: String?,
    )

    data class MergedDiscoveryResult(
        val classifiedNodes: List<ClassifiedLinuxNode>,
        val totalCandidateNodes: Int,
        val detectedKeyboards: Int,
        val detectedMice: Int,
        val unclassifiedNodesCount: Int,
        val discoverySource: String,
        val hadMissingCaps: Boolean,
        val hadExcludedOnly: Boolean,
    )

    /**
     * Classifies an Android `InputDevice` using actual input sources, keyboard type,
     * supported gameplay keys, and motion capabilities.
     *
     * Does NOT assume `InputDevice.id` equals Linux `/dev/input/eventN`, and does NOT reject
     * physical Bluetooth HID/UHID devices merely because of their kernel sysfs hierarchy.
     */
    fun classifyAndroidDevice(info: AndroidInputDeviceInfo): EvdevInputParser.DeviceRole {
        if (info.id < 0 || info.isVirtual) return EvdevInputParser.DeviceRole.NONE
        if (EvdevInputParser.isExcludedDeviceName(info.name)) return EvdevInputParser.DeviceRole.NONE

        val hasMouseSrc = (info.sources and SOURCE_MOUSE) == SOURCE_MOUSE ||
            (info.sources and SOURCE_MOUSE_RELATIVE) == SOURCE_MOUSE_RELATIVE
        val hasKbdSrc = (info.sources and SOURCE_KEYBOARD) == SOURCE_KEYBOARD
        val hasTouchSrc = (info.sources and SOURCE_TOUCHSCREEN) == SOURCE_TOUCHSCREEN
        val hasStylusSrc = (info.sources and SOURCE_STYLUS) == SOURCE_STYLUS ||
            (info.sources and SOURCE_BLUETOOTH_STYLUS) == SOURCE_BLUETOOTH_STYLUS
        val isTouchOnly = (hasTouchSrc || hasStylusSrc) && !hasMouseSrc

        val isMouse = hasMouseSrc && (info.hasMouseMotion || info.hasRelativeMotion || info.isExternal || !isTouchOnly)

        val isNonPrimaryKbd = EvdevInputParser.isNonPrimarySubDeviceName(info.name)
        val isKeyboard = hasKbdSrc && !isTouchOnly && !isNonPrimaryKbd && (
            info.keyboardType == KEYBOARD_TYPE_ALPHABETIC ||
                info.hasGameplayKeys ||
                (info.isExternal && info.keyboardType != KEYBOARD_TYPE_NONE && !isMouse)
            )

        return when {
            isKeyboard && isMouse -> EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE
            isKeyboard -> EvdevInputParser.DeviceRole.KEYBOARD
            isMouse -> EvdevInputParser.DeviceRole.MOUSE
            else -> EvdevInputParser.DeviceRole.NONE
        }
    }

    fun summarizeAndroidDevices(
        devices: List<AndroidInputDeviceInfo>,
        error: String = "",
    ): AndroidDiscoverySummary {
        var kb = 0
        var mouse = 0
        var ext = 0
        var virtSkipped = 0
        val classified = mutableListOf<Pair<AndroidInputDeviceInfo, EvdevInputParser.DeviceRole>>()
        for (d in devices) {
            if (d.id < 0 || d.isVirtual) {
                virtSkipped++
                continue
            }
            if (d.isExternal) ext++
            val role = classifyAndroidDevice(d)
            if (role == EvdevInputParser.DeviceRole.NONE) continue
            classified.add(d to role)
            if (role == EvdevInputParser.DeviceRole.KEYBOARD || role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE) kb++
            if (role == EvdevInputParser.DeviceRole.MOUSE || role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE) mouse++
        }
        return AndroidDiscoverySummary(
            classifiedDevices = classified,
            keyboardCount = kb,
            mouseCount = mouse,
            externalCount = ext,
            virtualSkippedCount = virtSkipped,
            error = error,
        )
    }

    /**
     * Parses Linux `/proc/bus/input/devices` (zero shell spawns).
     * Never rejects Bluetooth HID/UHID devices whose `S: Sysfs=` path contains `virtual` or `uhid`.
     */
    fun parseProcBusInputDevices(content: String): List<LinuxNodeMetadata> {
        if (content.isBlank()) return emptyList()
        val blocks = content.replace("\r\n", "\n").split(Regex("\n{2,}"))
        val out = mutableListOf<LinuxNodeMetadata>()

        for (block in blocks) {
            if (block.isBlank()) continue
            var bus = 0
            var vendor = 0
            var product = 0
            var name: String? = null
            var sysfsPath: String? = null
            val eventNames = LinkedHashSet<String>()
            var evHex: String? = null
            var keyHex: String? = null
            var relHex: String? = null
            var absHex: String? = null

            for (rawLine in block.lineSequence()) {
                val line = rawLine.trim()
                when {
                    line.startsWith("I:") -> {
                        HEX_ID_REGEX.find(line)?.let { m ->
                            bus = m.groupValues[1].toIntOrNull(16) ?: 0
                            vendor = m.groupValues[2].toIntOrNull(16) ?: 0
                            product = m.groupValues[3].toIntOrNull(16) ?: 0
                        }
                    }
                    line.startsWith("N:") -> {
                        NAME_FIELD_REGEX.find(line)?.let { m ->
                            name = m.groupValues[1].trim().ifEmpty { null }
                        }
                    }
                    line.startsWith("S:") -> {
                        sysfsPath = line.removePrefix("S:").trim().removePrefix("Sysfs=").trim().ifEmpty { null }
                    }
                    line.startsWith("H:") -> {
                        EVENT_TOKEN_REGEX.findAll(line).forEach { m ->
                            eventNames.add("event${m.groupValues[1]}")
                        }
                    }
                    line.startsWith("B: EV=") -> evHex = line.removePrefix("B: EV=").trim().ifEmpty { null }
                    line.startsWith("B: KEY=") -> keyHex = line.removePrefix("B: KEY=").trim().ifEmpty { null }
                    line.startsWith("B: REL=") -> relHex = line.removePrefix("B: REL=").trim().ifEmpty { null }
                    line.startsWith("B: ABS=") -> absHex = line.removePrefix("B: ABS=").trim().ifEmpty { null }
                }
            }

            for (eventName in eventNames) {
                out.add(
                    LinuxNodeMetadata(
                        eventName = eventName,
                        name = name,
                        bus = bus,
                        vendorId = vendor,
                        productId = product,
                        sysfsPath = sysfsPath,
                        evCapsHex = evHex,
                        keyCapsHex = keyHex,
                        relCapsHex = relHex,
                        absCapsHex = absHex,
                        source = "proc",
                    ),
                )
            }
        }
        return out
    }

    /**
     * Parses bounded one-time output from `/system/bin/getevent -lp` (or `-p` / `-ilp`).
     * Supports both symbolic event names (`KEY_W`, `BTN_LEFT`, `REL_X`) and hex codes (`0011`, `0110`).
     */
    fun parseGetEventOutput(output: String, wordBits: Int = 64): GetEventParseResult {
        if (output.isBlank()) return GetEventParseResult(emptyList(), emptyList())
        val nodes = mutableListOf<LinuxNodeMetadata>()
        val errors = LinkedHashSet<String>()

        var currentEvent: String? = null
        var currentName: String? = null
        var currentBus = 0
        var currentVendor = 0
        var currentProduct = 0
        var currentSection = ""
        val evBits = LinkedHashSet<Int>()
        val keyBits = LinkedHashSet<Int>()
        val relBits = LinkedHashSet<Int>()
        val absBits = LinkedHashSet<Int>()

        fun flush() {
            val evName = currentEvent ?: return
            nodes.add(
                LinuxNodeMetadata(
                    eventName = evName,
                    name = currentName,
                    bus = currentBus,
                    vendorId = currentVendor,
                    productId = currentProduct,
                    evCapsHex = if (evBits.isNotEmpty()) buildHexMaskFromBits(evBits, wordBits) else null,
                    keyCapsHex = if (keyBits.isNotEmpty()) buildHexMaskFromBits(keyBits, wordBits) else null,
                    relCapsHex = if (relBits.isNotEmpty()) buildHexMaskFromBits(relBits, wordBits) else null,
                    absCapsHex = if (absBits.isNotEmpty()) buildHexMaskFromBits(absBits, wordBits) else null,
                    source = "getevent",
                ),
            )
            currentEvent = null
            currentName = null
            currentBus = 0
            currentVendor = 0
            currentProduct = 0
            currentSection = ""
            evBits.clear()
            keyBits.clear()
            relBits.clear()
            absBits.clear()
        }

        fun consumeTokens(section: String, tail: String) {
            if (tail.isBlank()) return
            val tokens = tail.trim().split(Regex("[\\s,*]+"))
            for (tok in tokens) {
                if (tok.isEmpty()) continue
                when (section) {
                    "KEY" -> {
                        val code = SYMBOLIC_KEY_CODES[tok]
                            ?: if (HEX_CODE_REGEX.matches(tok)) tok.toIntOrNull(16) else null
                        if (code != null) {
                            evBits.add(EvdevInputParser.EV_KEY)
                            keyBits.add(code)
                        }
                    }
                    "REL" -> {
                        val code = SYMBOLIC_REL_CODES[tok]
                            ?: if (HEX_CODE_REGEX.matches(tok)) tok.toIntOrNull(16) else null
                        if (code != null) {
                            evBits.add(EvdevInputParser.EV_REL)
                            relBits.add(code)
                        }
                    }
                    "ABS" -> {
                        val code = SYMBOLIC_ABS_CODES[tok]
                            ?: if (HEX_CODE_REGEX.matches(tok)) tok.toIntOrNull(16) else null
                        if (code != null) {
                            evBits.add(EvdevInputParser.EV_ABS)
                            absBits.add(code)
                        }
                    }
                }
            }
        }

        for (rawLine in output.lineSequence()) {
            GETEVENT_ERROR_REGEX.find(rawLine)?.let { m ->
                val shortErr = m.groupValues[2].trim().lowercase().replace(" ", "_")
                if (errors.size < 4) errors.add("${m.groupValues[1]}:$shortErr")
            }

            val addMatch = GETEVENT_ADD_REGEX.find(rawLine.trim())
            if (addMatch != null) {
                flush()
                currentEvent = addMatch.groupValues[1]
                continue
            }
            if (currentEvent == null) continue

            val nameMatch = GETEVENT_NAME_REGEX.find(rawLine)
            if (nameMatch != null) {
                currentName = nameMatch.groupValues[1].trim().ifEmpty { null }
                currentSection = ""
                continue
            }
            val busMatch = GETEVENT_BUS_REGEX.find(rawLine)
            if (busMatch != null) {
                currentBus = parseHexOrInt(busMatch.groupValues[1])
                continue
            }
            val vendorMatch = GETEVENT_VENDOR_REGEX.find(rawLine)
            if (vendorMatch != null) {
                currentVendor = parseHexOrInt(vendorMatch.groupValues[1])
                continue
            }
            val productMatch = GETEVENT_PRODUCT_REGEX.find(rawLine)
            if (productMatch != null) {
                currentProduct = parseHexOrInt(productMatch.groupValues[1])
                continue
            }

            val trimmed = rawLine.trim()
            if (trimmed.startsWith("events:") || trimmed.startsWith("input props:") || trimmed.startsWith("location:") ||
                trimmed.startsWith("version:") || trimmed.startsWith("id:") || trimmed.startsWith("idstr:")
            ) {
                currentSection = ""
                continue
            }

            val headerMatch = GETEVENT_EVENT_HEADER_REGEX.find(rawLine)
            if (headerMatch != null) {
                val section = headerMatch.groupValues[1]
                val sectionCode = headerMatch.groupValues[2].toIntOrNull(16)
                if (sectionCode != null) evBits.add(sectionCode)
                currentSection = section
                consumeTokens(section, headerMatch.groupValues[3])
            } else if (currentSection.isNotEmpty() && rawLine.startsWith("  ")) {
                consumeTokens(currentSection, trimmed)
            }
        }
        flush()
        return GetEventParseResult(nodes, errors.toList())
    }

    private fun parseHexOrInt(raw: String): Int {
        val clean = raw.trim().removePrefix("0x").removePrefix("0X")
        return clean.toIntOrNull(16) ?: 0
    }

    fun buildHexMaskFromBits(bits: Collection<Int>, wordBits: Int = 64): String {
        val valid = bits.filter { it >= 0 }
        if (valid.isEmpty()) return "0"
        val bitsPerWord = if (wordBits == 32) 32 else 64
        val maxBit = valid.maxOrNull() ?: 0
        val wordCount = (maxBit / bitsPerWord) + 1
        val words = ULongArray(wordCount)
        for (bit in valid) {
            val wordFromLsb = bit / bitsPerWord
            val bitInWord = bit % bitsPerWord
            val idx = wordCount - 1 - wordFromLsb
            words[idx] = words[idx] or (1UL shl bitInWord)
        }
        return words.joinToString(" ") { it.toString(16) }
    }

    /**
     * Merges node metadata from sysfs, `/proc/bus/input/devices`, `getevent`, and `/dev/input`,
     * classifies nodes with [EvdevInputParser.classifyDevice], and safely correlates metadata-less
     * nodes against Android-classified physical keyboards/mice (without assuming ID == eventN).
     */
    fun mergeAndClassifyNodes(
        sysfsNodes: List<LinuxNodeMetadata>,
        procNodes: List<LinuxNodeMetadata>,
        getEventNodes: List<LinuxNodeMetadata>,
        devEventNames: Set<String>,
        androidDevices: List<Pair<AndroidInputDeviceInfo, EvdevInputParser.DeviceRole>>,
        wordBits: Int = 64,
    ): MergedDiscoveryResult {
        val merged = LinkedHashMap<String, LinuxNodeMetadata>()

        fun mergeOne(incoming: LinuxNodeMetadata) {
            val existing = merged[incoming.eventName]
            if (existing == null) {
                merged[incoming.eventName] = incoming
                return
            }
            val srcTag = if (existing.source.contains(incoming.source)) existing.source else "${existing.source}+${incoming.source}"
            merged[incoming.eventName] = LinuxNodeMetadata(
                eventName = existing.eventName,
                name = existing.name?.takeIf { it.isNotBlank() } ?: incoming.name,
                bus = if (existing.bus != 0) existing.bus else incoming.bus,
                vendorId = if (existing.vendorId != 0) existing.vendorId else incoming.vendorId,
                productId = if (existing.productId != 0) existing.productId else incoming.productId,
                sysfsPath = existing.sysfsPath ?: incoming.sysfsPath,
                evCapsHex = existing.evCapsHex?.takeIf { it.isNotBlank() } ?: incoming.evCapsHex,
                keyCapsHex = existing.keyCapsHex?.takeIf { it.isNotBlank() } ?: incoming.keyCapsHex,
                relCapsHex = existing.relCapsHex?.takeIf { it.isNotBlank() } ?: incoming.relCapsHex,
                absCapsHex = existing.absCapsHex?.takeIf { it.isNotBlank() } ?: incoming.absCapsHex,
                source = srcTag,
            )
        }

        sysfsNodes.forEach(::mergeOne)
        procNodes.forEach(::mergeOne)
        getEventNodes.forEach(::mergeOne)
        for (evName in devEventNames) {
            if (!merged.containsKey(evName)) {
                merged[evName] = LinuxNodeMetadata(eventName = evName, source = "dev")
            }
        }

        val sorted = merged.values.sortedBy {
            it.eventName.removePrefix("event").toIntOrNull() ?: Int.MAX_VALUE
        }

        val classified = mutableListOf<ClassifiedLinuxNode>()
        var kbCount = 0
        var mouseCount = 0
        var unclassified = 0
        var hadMissingCaps = false
        var hadExcludedOnly = false
        var sawExcluded = false
        val usedSources = LinkedHashSet<String>()

        for (node in sorted) {
            if (EvdevInputParser.isExcludedDeviceName(node.name)) {
                sawExcluded = true
                continue
            }
            var role = EvdevInputParser.classifyDevice(
                deviceName = node.name,
                evCapsHex = node.evCapsHex,
                keyCapsHex = node.keyCapsHex,
                relCapsHex = node.relCapsHex,
                wordBits = wordBits,
                absCapsHex = node.absCapsHex,
            )
            var clsSource = when {
                role != EvdevInputParser.DeviceRole.NONE -> node.source
                else -> ""
            }

            if (role == EvdevInputParser.DeviceRole.NONE && !node.hasCapabilities) {
                hadMissingCaps = true
                val correlated = correlateWithAndroid(node, androidDevices)
                if (correlated != EvdevInputParser.DeviceRole.NONE) {
                    role = correlated
                    clsSource = "android_correlate"
                }
            }

            if (role == EvdevInputParser.DeviceRole.NONE) {
                unclassified++
                continue
            }

            usedSources.add(clsSource)
            classified.add(
                ClassifiedLinuxNode(
                    eventName = node.eventName,
                    devPath = node.devPath,
                    name = node.name,
                    role = role,
                    classificationSource = clsSource,
                    vendorId = node.vendorId,
                    productId = node.productId,
                    sysfsPath = node.sysfsPath,
                ),
            )
            if (role == EvdevInputParser.DeviceRole.KEYBOARD || role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE) kbCount++
            if (role == EvdevInputParser.DeviceRole.MOUSE || role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE) mouseCount++
        }

        if (classified.isEmpty() && sawExcluded && !hadMissingCaps && unclassified == 0) {
            hadExcludedOnly = true
        }

        val overallSource = when {
            usedSources.isNotEmpty() -> usedSources.joinToString("+")
            procNodes.isNotEmpty() -> "proc"
            getEventNodes.isNotEmpty() -> "getevent"
            sysfsNodes.isNotEmpty() -> "sysfs"
            devEventNames.isNotEmpty() -> "dev"
            androidDevices.isNotEmpty() -> "android"
            else -> "none"
        }

        return MergedDiscoveryResult(
            classifiedNodes = classified,
            totalCandidateNodes = sorted.size,
            detectedKeyboards = kbCount,
            detectedMice = mouseCount,
            unclassifiedNodesCount = unclassified,
            discoverySource = overallSource,
            hadMissingCaps = hadMissingCaps,
            hadExcludedOnly = hadExcludedOnly,
        )
    }

    private fun correlateWithAndroid(
        node: LinuxNodeMetadata,
        androidDevices: List<Pair<AndroidInputDeviceInfo, EvdevInputParser.DeviceRole>>,
    ): EvdevInputParser.DeviceRole {
        if (androidDevices.isEmpty()) return EvdevInputParser.DeviceRole.NONE
        if (EvdevInputParser.isNonPrimarySubDeviceName(node.name)) return EvdevInputParser.DeviceRole.NONE

        val normNodeName = normalizeName(node.name)
        var bestRole = EvdevInputParser.DeviceRole.NONE

        for ((dev, role) in androidDevices) {
            if (role == EvdevInputParser.DeviceRole.NONE) continue
            val vidPidMatch = node.vendorId > 0 && node.productId > 0 &&
                node.vendorId == dev.vendorId && node.productId == dev.productId
            val normDevName = normalizeName(dev.name)
            val nameMatch = normNodeName.length >= 4 && normDevName.length >= 4 &&
                (normNodeName == normDevName || normNodeName.contains(normDevName) || normDevName.contains(normNodeName))

            if (vidPidMatch && (normNodeName.isEmpty() || nameMatch)) {
                bestRole = combineRoles(bestRole, role)
            } else if (nameMatch && normNodeName == normDevName) {
                bestRole = combineRoles(bestRole, role)
            }
        }
        return bestRole
    }

    private fun combineRoles(a: EvdevInputParser.DeviceRole, b: EvdevInputParser.DeviceRole): EvdevInputParser.DeviceRole {
        val k = a == EvdevInputParser.DeviceRole.KEYBOARD || a == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE ||
            b == EvdevInputParser.DeviceRole.KEYBOARD || b == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE
        val m = a == EvdevInputParser.DeviceRole.MOUSE || a == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE ||
            b == EvdevInputParser.DeviceRole.MOUSE || b == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE
        return when {
            k && m -> EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE
            k -> EvdevInputParser.DeviceRole.KEYBOARD
            m -> EvdevInputParser.DeviceRole.MOUSE
            else -> EvdevInputParser.DeviceRole.NONE
        }
    }

    private fun normalizeName(raw: String?): String =
        raw.orEmpty().trim().lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    /**
     * Classifies the honest end-to-end input pipeline state so diagnostics never conflate
     * missing hardware, denied sysfs capabilities, denied `/dev/input` open, and working readers.
     */
    fun classifyPipelineState(
        androidKb: Int,
        androidMouse: Int,
        totalCandidateNodes: Int,
        linuxKb: Int,
        linuxMouse: Int,
        readableNodes: Int,
        activeReaders: Int,
        eventsReceived: Long,
        hadMissingCaps: Boolean,
        hadPermissionDenied: Boolean,
        hadReaderError: Boolean,
    ): String = when {
        eventsReceived > 0L -> "events_received"
        activeReaders > 0 -> "reader_operational"
        hadPermissionDenied -> "event_node_access_denied"
        hadReaderError -> "reader_init_failed"
        readableNodes > 0 -> "readable_not_attached"
        linuxKb > 0 || linuxMouse > 0 -> "reader_init_failed"
        (androidKb > 0 || androidMouse > 0) && totalCandidateNodes == 0 -> "event_node_not_found"
        hadMissingCaps && totalCandidateNodes > 0 -> "sysfs_caps_denied"
        androidKb > 0 || androidMouse > 0 -> "android_found_linux_unclassified"
        else -> "no_hardware_connected"
    }

    /**
     * Formats sanitized TXT diagnostics into EXACTLY 12 compact lines (each <= 480 chars)
     * so Base `BugReport`'s `lines.takeLast(12)` never drops input discovery or reader errors.
     *
     * Never logs typed text, keystroke history, pointer coordinates, MAC addresses, or serials.
     */
    fun formatCompactDiagnostics(
        moduleVersion: String,
        serviceVersion: Int,
        session: SessionRuntimeSnapshot,
        caps: GameMapperCapabilities,
        shizukuStatus: String,
        overlayGranted: Boolean,
        editorOpen: Boolean,
        mappingPointsCount: Int,
        localAndroidKb: Int? = null,
        localAndroidMouse: Int? = null,
    ): List<String> {
        val bounds = session.gameBounds
        val winBoundsText = if (bounds != null) {
            "${bounds.windowBounds.width}x${bounds.windowBounds.height}@(${bounds.windowBounds.left},${bounds.windowBounds.top})"
        } else {
            "unavailable"
        }
        val contentBoundsText = if (bounds != null) {
            "${bounds.contentBounds.width}x${bounds.contentBounds.height}@(${bounds.contentBounds.left},${bounds.contentBounds.top}):${bounds.source}"
        } else {
            "unavailable"
        }

        val aKb = if (caps.probed) caps.androidKeyboardCount else (localAndroidKb ?: session.androidKeyboardsCount)
        val aMouse = if (caps.probed) caps.androidMouseCount else (localAndroidMouse ?: session.androidMiceCount)
        val lKb = if (session.phase.isRunning) session.connectedKeyboardsCount else caps.keyboardNodesCount
        val lMouse = if (session.phase.isRunning) session.connectedMiceCount else caps.mouseNodesCount
        val discoverySrc = session.discoverySource.takeIf { it.isNotBlank() && it != "none" } ?: caps.discoverySource.ifBlank { "none" }
        val backend = session.selectedInputBackend.takeIf { it.isNotBlank() && it != "none" } ?: caps.selectedInputBackend.ifBlank { "none" }
        val pipelineState = session.inputPipelineState.takeIf { it.isNotBlank() && it != "unknown" } ?: caps.inputPipelineState.ifBlank { "unknown" }
        val sessionErr = session.inputReaderFailures.ifBlank { "none" }
        val probeErr = caps.inputProbeError.ifBlank { "none" }
        val lastFail = session.lastMeaningfulInputFailure.ifBlank { session.inputReaderFailures }.ifBlank { caps.inputProbeError }.ifBlank { "none" }

        val lines = listOf(
            "module=ver:$moduleVersion,svc:$serviceVersion,session:${session.phase.key},end:${session.endReason},shizuku:$shizukuStatus,display:${session.targetDisplayId},editor:$editorOpen,overlay:$overlayGranted",
            "game_bounds=win:$winBoundsText,content:$contentBoundsText,focus:${bounds?.focused == true}(${session.focusReason.ifBlank { "none" }}),mappings:$mappingPointsCount",
            "android_input=kb:$aKb,mouse:$aMouse,ext:${caps.androidExternalCount},virtSkipped:${caps.androidVirtualSkippedCount},err:${caps.androidInputError.ifBlank { "none" }}",
            "linux_input=src:$discoverySrc,sysfs:${caps.sysfsNodesCount},dev:${caps.devInputNodesCount},proc:${caps.procInputNodesCount},getevent:${caps.getEventStatus},kb:$lKb,mouse:$lMouse",
            "evdev_access=readKb:${caps.readableKeyboardNodesCount},readMouse:${caps.readableMouseNodesCount},activeReaders:${session.activeEvdevReadersCount},activeMouse:${session.activeMouseReadersCount},backend:$backend",
            "input_status=state:$pipelineState,evdev:${caps.evdevReadable},shellInput:${caps.shellInputReady},atm:${caps.taskStackListenerReady},monitorProbe:${caps.monitorGestureApiProbe}",
            "input_failures=session:$sessionErr|probe:$probeErr|last:$lastFail",
            "input_events=keyDown:${session.receivedKeyDownCount},keyUp:${session.receivedKeyUpCount},mouse:${session.receivedMouseEventCount},synDrop:${session.synDroppedCount},matched:${session.matchedMappingEventCount}",
            "touch_injection=attempts:${session.injectionAttemptCount},accepted:${session.injectionAcceptedCount},failed:${session.injectionFailedCount},active:${session.activeTouchCount},lastErr:${session.lastInjectionError.ifBlank { "none" }}",
            "cursor_probe=state:${caps.cursorLockCapabilityState.key},hideApi:${caps.cursorHideSupported},recenterApi:${caps.cursorRecenterSupported},rtVerified:${caps.forceHideRuntimeVerified},transient:${caps.cursorProbeTransientError},err:${caps.cursorProbeError.ifBlank { "none" }}",
            "multicontrol=alive:${caps.multiControlServiceAlive},descriptorOk:${caps.multiControlDescriptorOk},method:${caps.forceHideMethodFound},conflict:${caps.multiControlConflict}",
            "cursor_runtime=req:${session.cursorLockRequested},lockActive:${session.cursorLockActive},released:${session.cursorReleasedByUser},hide:${session.cursorHideRuntimeStatus},confine:${session.cursorConfinementRuntimeStatus},lastErr:${session.lastCursorError.ifBlank { "none" }}",
        )
        return lines.takeLast(MAX_DIAGNOSTIC_LINES).map { it.take(MAX_DIAGNOSTIC_LINE_LENGTH) }
    }
}
