package com.dexadvanced.cursorfx

import android.graphics.Bitmap
import kotlin.math.roundToLong

/**
 * Pure RIFF `ACON` decoder for Windows animated cursor (`.ani`) files.
 *
 * Parses:
 * - `anih` header (`nFrames`, `nSteps`, `iDispRate` jiffies, `bfAttributes`)
 * - `rate` chunk (per-step jiffies, 1 jiffy = 1/60 s)
 * - `seq ` chunk (playback frame indices)
 * - `LIST / fram` (`icon` subchunks containing `.cur` binaries)
 * - `LIST / INFO` (`INAM` title, `IART` author)
 */
object WindowsAniDecoder {
    private const val MAX_ANI_BYTES = 8 * 1024 * 1024
    private const val MAX_FRAMES = 120
    private const val MAX_STEPS = 240
    private const val MIN_PREVIEW_STEP_MS = 33L
    private const val MAX_STEP_MS = 5_000L

    data class AniHeader(
        val numFrames: Int,
        val numSteps: Int,
        val width: Int,
        val height: Int,
        val bitCount: Int,
        val defaultRateJiffies: Int,
        val flags: Int,
    )

    data class ParsedAniContainer(
        val header: AniHeader,
        val title: String,
        val author: String,
        val rawIconFrames: List<ByteArray>,
        val stepFrameIndices: List<Int>,
        val stepDurationsMs: List<Long>,
    )

    data class DecodedAniFrame(
        val bitmap: Bitmap,
        val hotspotX: Float,
        val hotspotY: Float,
    )

    data class DecodedAni(
        val title: String,
        val author: String,
        val frames: List<DecodedAniFrame>,
        val stepFrameIndices: List<Int>,
        val stepDurationsMs: List<Long>,
    ) {
        fun recycle() {
            frames.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
        }
    }

    /** Pure JVM-testable RIFF `ACON` parser returning raw `.cur` frames + playback schedule. */
    fun parseContainer(data: ByteArray): ParsedAniContainer {
        if (data.size < 12 || data.size > MAX_ANI_BYTES) {
            throw IllegalArgumentException("Invalid ANI file size: ${data.size}")
        }
        if (fourCc(data, 0) != "RIFF" || fourCc(data, 8) != "ACON") {
            throw IllegalArgumentException("Not a valid RIFF ACON (.ani) file")
        }

        var header: AniHeader? = null
        var rates: IntArray? = null
        var seq: IntArray? = null
        val iconFrames = mutableListOf<ByteArray>()
        var title = ""
        var author = ""

        var pos = 12
        while (pos + 8 <= data.size) {
            val id = fourCc(data, pos)
            val chunkSize = readU32Le(data, pos + 4)
            val bodyStart = pos + 8
            if (chunkSize < 0 || bodyStart.toLong() + chunkSize.toLong() > data.size.toLong()) {
                break
            }
            when (id) {
                "anih" -> {
                    if (chunkSize >= 36) {
                        header = AniHeader(
                            numFrames = readU32Le(data, bodyStart + 4),
                            numSteps = readU32Le(data, bodyStart + 8),
                            width = readU32Le(data, bodyStart + 12),
                            height = readU32Le(data, bodyStart + 16),
                            bitCount = readU32Le(data, bodyStart + 20),
                            defaultRateJiffies = readU32Le(data, bodyStart + 28).coerceAtLeast(1),
                            flags = readU32Le(data, bodyStart + 32),
                        )
                    }
                }
                "rate" -> {
                    val count = (chunkSize / 4).coerceAtMost(MAX_STEPS)
                    rates = IntArray(count) { i -> readU32Le(data, bodyStart + i * 4).coerceAtLeast(1) }
                }
                "seq " -> {
                    val count = (chunkSize / 4).coerceAtMost(MAX_STEPS)
                    seq = IntArray(count) { i -> readU32Le(data, bodyStart + i * 4) }
                }
                "LIST" -> {
                    if (chunkSize >= 4) {
                        val listType = fourCc(data, bodyStart)
                        var sub = bodyStart + 4
                        val listEnd = bodyStart + chunkSize
                        while (sub + 8 <= listEnd) {
                            val subId = fourCc(data, sub)
                            val subSize = readU32Le(data, sub + 4)
                            val subBody = sub + 8
                            if (subSize < 0 || subBody + subSize > listEnd) break
                            when {
                                listType == "fram" && subId == "icon" -> {
                                    if (iconFrames.size < MAX_FRAMES && subSize > 0) {
                                        iconFrames.add(data.copyOfRange(subBody, subBody + subSize))
                                    }
                                }
                                listType == "INFO" && subId == "INAM" -> {
                                    title = readZString(data, subBody, subSize)
                                }
                                listType == "INFO" && subId == "IART" -> {
                                    author = readZString(data, subBody, subSize)
                                }
                            }
                            sub = subBody + subSize + (subSize and 1)
                        }
                    }
                }
            }
            pos = bodyStart + chunkSize + (chunkSize and 1)
        }

        if (iconFrames.isEmpty()) {
            throw IllegalArgumentException("ANI contains no icon frames")
        }
        val effHeader = header ?: AniHeader(
            numFrames = iconFrames.size,
            numSteps = iconFrames.size,
            width = 32,
            height = 32,
            bitCount = 32,
            defaultRateJiffies = 6,
            flags = 1,
        )

        val stepCount = when {
            seq != null && seq.isNotEmpty() -> seq.size
            effHeader.numSteps in 1..MAX_STEPS -> effHeader.numSteps
            else -> iconFrames.size
        }.coerceIn(1, MAX_STEPS)

        val stepIndices = ArrayList<Int>(stepCount)
        val stepDurations = ArrayList<Long>(stepCount)
        for (i in 0 until stepCount) {
            val rawFrameIdx = if (seq != null && i < seq.size) seq[i] else (i % iconFrames.size)
            val safeIdx = rawFrameIdx.coerceIn(0, iconFrames.lastIndex)
            val jiffies = if (rates != null && i < rates.size) rates[i] else effHeader.defaultRateJiffies
            val ms = jiffiesToMs(jiffies)
            stepIndices.add(safeIdx)
            stepDurations.add(ms)
        }

        return ParsedAniContainer(
            header = effHeader,
            title = title,
            author = author,
            rawIconFrames = iconFrames,
            stepFrameIndices = stepIndices,
            stepDurationsMs = stepDurations,
        )
    }

    /** Decodes all `.ani` icon frames into Android `ARGB_8888` Bitmaps with original hotspots. */
    fun decode(data: ByteArray, preferredSizePx: Int = 64): DecodedAni {
        val container = parseContainer(data)
        val decodedFrames = ArrayList<DecodedAniFrame>(container.rawIconFrames.size)
        try {
            for (raw in container.rawIconFrames) {
                val cur = WindowsCurDecoder.decode(raw, preferredSizePx)
                decodedFrames.add(DecodedAniFrame(cur.bitmap, cur.hotspotX, cur.hotspotY))
            }
        } catch (t: Throwable) {
            decodedFrames.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
            throw t
        }
        return DecodedAni(
            title = container.title,
            author = container.author,
            frames = decodedFrames,
            stepFrameIndices = container.stepFrameIndices,
            stepDurationsMs = container.stepDurationsMs,
        )
    }

    fun jiffiesToMs(jiffies: Int): Long =
        ((jiffies.coerceAtLeast(1) * 1000.0) / 60.0).roundToLong().coerceIn(MIN_PREVIEW_STEP_MS, MAX_STEP_MS)

    /** Caps system PointerIcon step duration so real Binder animation stays smooth and safe. */
    fun systemStepDurationMs(previewDurationMs: Long, maxFps: Int): Long {
        val minSystemMs = (1000L / maxFps.coerceIn(4, 20)).coerceAtLeast(50L)
        return previewDurationMs.coerceAtLeast(minSystemMs)
    }

    private fun fourCc(data: ByteArray, offset: Int): String =
        String(data, offset, 4, Charsets.US_ASCII)

    private fun readU32Le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun readZString(data: ByteArray, offset: Int, length: Int): String {
        var end = offset + length
        while (end > offset && data[end - 1] == 0.toByte()) end--
        return String(data, offset, (end - offset).coerceAtLeast(0), Charsets.UTF_8).trim()
    }
}
