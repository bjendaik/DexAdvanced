package com.dexadvanced.camera

import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Parses USB Video Class (UVC) VideoStreaming descriptors from raw USB descriptors
 * and/or libUVCCamera's supported-size JSON into normalized stream profiles.
 */
object UvcDescriptorParser {
    private const val USB_DT_INTERFACE = 0x04
    private const val USB_DT_CS_INTERFACE = 0x24
    private const val USB_CLASS_VIDEO = 0x0E
    private const val USB_SUBCLASS_VIDEOSTREAMING = 0x02

    private const val VS_FORMAT_UNCOMPRESSED = 0x04
    private const val VS_FRAME_UNCOMPRESSED = 0x05
    private const val VS_FORMAT_MJPEG = 0x06
    private const val VS_FRAME_MJPEG = 0x07

    private val standardContinuousFps = listOf(60, 50, 30, 25, 24, 20, 15, 10, 5)

    fun parseRawDescriptors(rawDescriptors: ByteArray?): List<CameraStreamProfile> {
        if (rawDescriptors == null || rawDescriptors.size < 4) return emptyList()
        val buckets = LinkedHashMap<Pair<CameraStreamFormat, CameraResolution>, LinkedHashSet<Int>>()
        var inVideoStreamingInterface = false
        var currentFormat: CameraStreamFormat? = null
        var offset = 0

        while (offset + 2 <= rawDescriptors.size) {
            val length = rawDescriptors[offset].toInt() and 0xFF
            if (length < 2 || offset + length > rawDescriptors.size) break
            val type = rawDescriptors[offset + 1].toInt() and 0xFF

            when (type) {
                USB_DT_INTERFACE -> {
                    if (length >= 9) {
                        val ifaceClass = rawDescriptors[offset + 5].toInt() and 0xFF
                        val ifaceSubClass = rawDescriptors[offset + 6].toInt() and 0xFF
                        inVideoStreamingInterface =
                            ifaceClass == USB_CLASS_VIDEO && ifaceSubClass == USB_SUBCLASS_VIDEOSTREAMING
                        if (!inVideoStreamingInterface) {
                            currentFormat = null
                        }
                    }
                }
                USB_DT_CS_INTERFACE -> {
                    if (inVideoStreamingInterface && length >= 3) {
                        val subtype = rawDescriptors[offset + 2].toInt() and 0xFF
                        when (subtype) {
                            VS_FORMAT_UNCOMPRESSED -> currentFormat = CameraStreamFormat.YUYV
                            VS_FORMAT_MJPEG -> currentFormat = CameraStreamFormat.MJPEG
                            VS_FRAME_UNCOMPRESSED, VS_FRAME_MJPEG -> {
                                val fmt = currentFormat
                                if (fmt != null && length >= 26) {
                                    val width = uint16Le(rawDescriptors, offset + 5)
                                    val height = uint16Le(rawDescriptors, offset + 7)
                                    if (width > 0 && height > 0) {
                                        val fpsSet = buckets.getOrPut(fmt to CameraResolution(width, height)) {
                                            LinkedHashSet()
                                        }
                                        val defaultInterval = uint32Le(rawDescriptors, offset + 21)
                                        val intervalType = rawDescriptors[offset + 25].toInt() and 0xFF
                                        if (intervalType == 0) {
                                            if (length >= 38) {
                                                val minInt = uint32Le(rawDescriptors, offset + 26)
                                                val maxInt = uint32Le(rawDescriptors, offset + 30)
                                                val minFps = intervalToFps(maxInt).coerceAtLeast(1)
                                                val maxFps = intervalToFps(minInt).coerceAtLeast(minFps)
                                                standardContinuousFps.filter { it in minFps..maxFps }.forEach {
                                                    fpsSet.add(it)
                                                }
                                                intervalToFps(defaultInterval).takeIf { it > 0 }?.let { fpsSet.add(it) }
                                                if (fpsSet.isEmpty() && maxFps > 0) fpsSet.add(maxFps)
                                            }
                                        } else {
                                            for (i in 0 until intervalType) {
                                                val intOffset = offset + 26 + (i * 4)
                                                if (intOffset + 4 > offset + length) break
                                                val fps = intervalToFps(uint32Le(rawDescriptors, intOffset))
                                                if (fps > 0) fpsSet.add(fps)
                                            }
                                            if (fpsSet.isEmpty()) {
                                                intervalToFps(defaultInterval).takeIf { it > 0 }?.let { fpsSet.add(it) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            offset += length
        }

        return normalizeBuckets(buckets)
    }

    fun parseSupportedSizeJson(json: String?): List<CameraStreamProfile> {
        if (json.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val formats = root.optJSONArray("formats") ?: return emptyList()
        val buckets = LinkedHashMap<Pair<CameraStreamFormat, CameraResolution>, LinkedHashSet<Int>>()

        for (i in 0 until formats.length()) {
            val fmtObj = formats.optJSONObject(i) ?: continue
            val fmt = resolveJsonFormat(fmtObj) ?: continue

            val frameDescriptors = fmtObj.optJSONArray("frameDescriptors")
            if (frameDescriptors != null && frameDescriptors.length() > 0) {
                for (j in 0 until frameDescriptors.length()) {
                    val fd = frameDescriptors.optJSONObject(j) ?: continue
                    val res = parseResolutionFromFrameDescriptor(fd) ?: continue
                    val fpsSet = buckets.getOrPut(fmt to res) { LinkedHashSet() }
                    val defaultFps = fd.optInt("defaultFps", 0)
                    if (defaultFps in 1..240) fpsSet.add(defaultFps)
                    val intervals = fd.optJSONArray("intervals")
                    if (intervals != null) {
                        for (k in 0 until intervals.length()) {
                            val item = intervals.opt(k)
                            when (item) {
                                is JSONObject -> {
                                    val fps = item.optInt("fps", 0).takeIf { it > 0 }
                                        ?: intervalToFps(item.optLong("value", 0L))
                                    if (fps in 1..240) fpsSet.add(fps)
                                }
                                is Number -> {
                                    val v = item.toLong()
                                    val fps = if (v > 1000L) intervalToFps(v) else v.toInt()
                                    if (fps in 1..240) fpsSet.add(fps)
                                }
                            }
                        }
                    }
                }
            }

            val sizeArray = fmtObj.optJSONArray("size") ?: continue
            for (j in 0 until sizeArray.length()) {
                val res = parseResolutionString(sizeArray.optString(j)) ?: continue
                buckets.getOrPut(fmt to res) { LinkedHashSet() }
            }
        }

        return normalizeBuckets(buckets)
    }

    fun mergeProfiles(
        rawProfiles: List<CameraStreamProfile>,
        jsonProfiles: List<CameraStreamProfile>,
    ): List<CameraStreamProfile> {
        if (rawProfiles.isEmpty()) return jsonProfiles
        if (jsonProfiles.isEmpty()) return rawProfiles

        val rawMap = rawProfiles.associateBy { it.format to it.resolution }
        val jsonMap = jsonProfiles.associateBy { it.format to it.resolution }
        val keys = jsonMap.keys.intersect(rawMap.keys).ifEmpty { jsonMap.keys.union(rawMap.keys) }

        val merged = keys.map { key ->
            val rawFps = rawMap[key]?.fpsOptions.orEmpty()
            val jsonFps = jsonMap[key]?.fpsOptions.orEmpty()
            val fps = rawFps
                .ifEmpty { jsonFps }
                .distinct()
                .sortedByDescending { it.maxFps }
                .ifEmpty { listOf(CameraFpsRange(1, 30)) }
            CameraStreamProfile(
                resolution = key.second,
                format = key.first,
                fpsOptions = fps,
            )
        }
        return sortProfiles(merged)
    }

    private fun resolveJsonFormat(fmtObj: JSONObject): CameraStreamFormat? {
        val subType = fmtObj.optString("subType", "").uppercase()
        if ("MJPEG" in subType || "MJPG" in subType) return CameraStreamFormat.MJPEG
        if ("YUYV" in subType || "YUY2" in subType || "UNCOMPRESSED" in subType) return CameraStreamFormat.YUYV
        return when (fmtObj.optInt("type", -1)) {
            1, VS_FORMAT_MJPEG -> CameraStreamFormat.MJPEG
            0, VS_FORMAT_UNCOMPRESSED -> CameraStreamFormat.YUYV
            else -> null
        }
    }

    private fun parseResolutionFromFrameDescriptor(fd: JSONObject): CameraResolution? {
        val w = fd.optInt("width", 0)
        val h = fd.optInt("height", 0)
        if (w > 0 && h > 0) return CameraResolution(w, h)
        return parseResolutionString(fd.optString("size"))
    }

    private fun parseResolutionString(raw: String?): CameraResolution? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().lowercase().split('x')
        if (parts.size != 2) return null
        val w = parts[0].trim().toIntOrNull() ?: return null
        val h = parts[1].trim().toIntOrNull() ?: return null
        return if (w > 0 && h > 0) CameraResolution(w, h) else null
    }

    private fun normalizeBuckets(
        buckets: Map<Pair<CameraStreamFormat, CameraResolution>, Set<Int>>,
    ): List<CameraStreamProfile> {
        val all = buckets.entries.map { (key, fpsValues) ->
            val fpsOptions = fpsValues
                .filter { it in 1..240 }
                .sortedDescending()
                .map { fps -> CameraFpsRange(fps, fps) }
                .ifEmpty { listOf(CameraFpsRange(1, 30)) }
            CameraStreamProfile(
                resolution = key.second,
                format = key.first,
                fpsOptions = fpsOptions,
            )
        }
        val filtered = all.filter { it.resolution.shortEdge >= 240 }.ifEmpty { all }
        return sortProfiles(filtered)
    }

    private fun sortProfiles(profiles: List<CameraStreamProfile>): List<CameraStreamProfile> =
        profiles.sortedWith(
            compareBy<CameraStreamProfile> { formatPriority(it.format) }
                .thenByDescending { it.resolution.pixelCount }
                .thenByDescending { it.resolution.width },
        )

    private fun formatPriority(format: CameraStreamFormat): Int = when (format) {
        CameraStreamFormat.MJPEG -> 0
        CameraStreamFormat.YUYV -> 1
        CameraStreamFormat.AUTO -> 2
    }

    private fun intervalToFps(interval100ns: Long): Int {
        if (interval100ns <= 0L) return 0
        return (10_000_000.0 / interval100ns.toDouble()).roundToInt().coerceIn(1, 240)
    }

    private fun uint16Le(data: ByteArray, index: Int): Int =
        (data[index].toInt() and 0xFF) or ((data[index + 1].toInt() and 0xFF) shl 8)

    private fun uint32Le(data: ByteArray, index: Int): Long =
        (data[index].toLong() and 0xFFL) or
            ((data[index + 1].toLong() and 0xFFL) shl 8) or
            ((data[index + 2].toLong() and 0xFFL) shl 16) or
            ((data[index + 3].toLong() and 0xFFL) shl 24)
}
