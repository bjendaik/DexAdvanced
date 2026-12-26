package com.dexadvanced.cursorfx

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs

/**
 * Pure binary decoder for Windows `.cur` (and `.ico` fallback) cursor files.
 *
 * Supports:
 * - Multi-resolution ICONDIR entries with smart size selection.
 * - Original hotspot `(hotspotX, hotspotY)` extraction.
 * - Embedded PNG frames (alpha preserved).
 * - Uncompressed DIB/BITMAPINFOHEADER frames: 32-bpp BGRA (with legacy alpha=0 AND-mask fallback),
 *   24-bpp BGR + AND mask, 8-bpp / 4-bpp / 1-bpp paletted DIB + AND mask.
 */
object WindowsCurDecoder {
    private const val MAX_FILE_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRIES = 64
    private const val MAX_DIMENSION = 512

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    data class CurEntryHeader(
        val index: Int,
        val width: Int,
        val height: Int,
        val hotspotX: Int,
        val hotspotY: Int,
        val bytesInRes: Int,
        val imageOffset: Int,
        val isPng: Boolean,
        val bitCount: Int,
    )

    data class DecodedPixels(
        val width: Int,
        val height: Int,
        val argbPixels: IntArray,
        val hotspotX: Float,
        val hotspotY: Float,
        val entryCount: Int,
    )

    data class DecodedCurBitmap(
        val bitmap: Bitmap,
        val hotspotX: Float,
        val hotspotY: Float,
        val entryCount: Int,
    )

    /** Parses the ICONDIR directory and returns validated entry headers (pure JVM-testable). */
    fun parseHeaders(data: ByteArray): List<CurEntryHeader> {
        if (data.size < 6 || data.size > MAX_FILE_BYTES) {
            throw IllegalArgumentException("Invalid CUR size: ${data.size}")
        }
        val reserved = readU16Le(data, 0)
        val type = readU16Le(data, 2)
        val count = readU16Le(data, 4)
        if (reserved != 0 || (type != 2 && type != 1)) {
            throw IllegalArgumentException("Not a valid CUR/ICO header (reserved=$reserved, type=$type)")
        }
        if (count !in 1..MAX_ENTRIES) {
            throw IllegalArgumentException("Invalid CUR entry count: $count")
        }
        val dirEnd = 6 + count * 16
        if (data.size < dirEnd) {
            throw IllegalArgumentException("Truncated CUR directory")
        }

        val entries = ArrayList<CurEntryHeader>(count)
        for (i in 0 until count) {
            val base = 6 + i * 16
            val rawW = data[base].toInt() and 0xFF
            val rawH = data[base + 1].toInt() and 0xFF
            val width = if (rawW == 0) 256 else rawW
            val height = if (rawH == 0) 256 else rawH
            val hotspotX = if (type == 2) readU16Le(data, base + 4) else 0
            val hotspotY = if (type == 2) readU16Le(data, base + 6) else 0
            val bytesInRes = readU32Le(data, base + 8)
            val imageOffset = readU32Le(data, base + 12)
            if (bytesInRes <= 0 || imageOffset < dirEnd || imageOffset.toLong() + bytesInRes.toLong() > data.size.toLong()) {
                continue
            }
            val isPng = hasPngSignature(data, imageOffset, bytesInRes)
            val bpp = when {
                isPng -> 32
                bytesInRes >= 40 -> readU16Le(data, imageOffset + 14)
                else -> 0
            }
            entries.add(
                CurEntryHeader(
                    index = i,
                    width = width,
                    height = height,
                    hotspotX = hotspotX,
                    hotspotY = hotspotY,
                    bytesInRes = bytesInRes,
                    imageOffset = imageOffset,
                    isPng = isPng,
                    bitCount = bpp,
                ),
            )
        }
        if (entries.isEmpty()) {
            throw IllegalArgumentException("No valid entries in CUR file")
        }
        return entries
    }

    /**
     * Selects the best entry for [preferredSizePx]:
     * prefers smallest entry with `max(w,h) >= preferredSizePx`, otherwise largest available;
     * ties broken by higher bit depth and PNG payload.
     */
    fun selectBestEntry(entries: List<CurEntryHeader>, preferredSizePx: Int = 64): CurEntryHeader {
        require(entries.isNotEmpty()) { "Empty CUR entries" }
        val target = preferredSizePx.coerceIn(16, 256)
        return entries.sortedWith(
            compareBy<CurEntryHeader> { entry ->
                val edge = maxOf(entry.width, entry.height)
                if (edge >= target) 0 else 1
            }.thenBy { entry ->
                val edge = maxOf(entry.width, entry.height)
                if (edge >= target) edge - target else target - edge
            }.thenByDescending { it.bitCount }
                .thenByDescending { if (it.isPng) 1 else 0 },
        ).first()
    }

    /** Pure JVM-testable DIB payload decoder returning ARGB_8888 pixel array. */
    fun decodeDibPixels(data: ByteArray, entry: CurEntryHeader): DecodedPixels {
        val offset = entry.imageOffset
        val length = entry.bytesInRes
        if (length < 40 || offset + length > data.size) {
            throw IllegalArgumentException("Truncated DIB header")
        }
        val biSize = readU32Le(data, offset)
        if (biSize < 40 || biSize > length) {
            throw IllegalArgumentException("Unsupported DIB biSize=$biSize")
        }
        val biWidth = readS32Le(data, offset + 4)
        val biHeightRaw = readS32Le(data, offset + 8)
        val biBitCount = readU16Le(data, offset + 14)
        val biCompression = readU32Le(data, offset + 16)
        val biClrUsed = readU32Le(data, offset + 32)

        if (biCompression != 0 && biCompression != 3) {
            throw IllegalArgumentException("Unsupported DIB compression=$biCompression")
        }
        val width = if (biWidth > 0) biWidth else entry.width
        val topDown = biHeightRaw < 0
        // In CUR/ICO DIBs, biHeight is doubled to account for XOR + AND masks.
        val heightFromHeader = abs(biHeightRaw) / 2
        val height = if (heightFromHeader > 0) heightFromHeader else entry.height
        if (width !in 1..MAX_DIMENSION || height !in 1..MAX_DIMENSION) {
            throw IllegalArgumentException("CUR dimensions out of range: ${width}x${height}")
        }

        val paletteCount = when (biBitCount) {
            1, 4, 8 -> if (biClrUsed in 1..256) biClrUsed else (1 shl biBitCount)
            else -> if (biClrUsed in 1..256) biClrUsed else 0
        }
        val paletteOffset = offset + biSize
        val paletteBytes = paletteCount * 4
        val xorOffset = paletteOffset + paletteBytes
        val xorStride = ((width * biBitCount + 31) / 32) * 4
        val xorSize = xorStride * height
        if (xorOffset + xorSize > offset + length) {
            throw IllegalArgumentException("Truncated DIB XOR bitmap")
        }

        val andOffset = xorOffset + xorSize
        val andStride = ((width + 31) / 32) * 4
        val hasAndMask = andOffset + andStride * height <= offset + length

        val palette = IntArray(paletteCount) { idx ->
            val p = paletteOffset + idx * 4
            val b = data[p].toInt() and 0xFF
            val g = data[p + 1].toInt() and 0xFF
            val r = data[p + 2].toInt() and 0xFF
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val pixels = IntArray(width * height)
        var anyNonZeroAlpha32 = false

        for (y in 0 until height) {
            val srcRow = if (topDown) y else (height - 1 - y)
            val rowStart = xorOffset + srcRow * xorStride
            for (x in 0 until width) {
                val argb = when (biBitCount) {
                    32 -> {
                        val p = rowStart + x * 4
                        val b = data[p].toInt() and 0xFF
                        val g = data[p + 1].toInt() and 0xFF
                        val r = data[p + 2].toInt() and 0xFF
                        val a = data[p + 3].toInt() and 0xFF
                        if (a != 0) anyNonZeroAlpha32 = true
                        (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    24 -> {
                        val p = rowStart + x * 3
                        val b = data[p].toInt() and 0xFF
                        val g = data[p + 1].toInt() and 0xFF
                        val r = data[p + 2].toInt() and 0xFF
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    8 -> {
                        val idx = data[rowStart + x].toInt() and 0xFF
                        if (idx < palette.size) palette[idx] else 0xFF000000.toInt()
                    }
                    4 -> {
                        val byteVal = data[rowStart + (x ushr 1)].toInt() and 0xFF
                        val idx = if ((x and 1) == 0) (byteVal ushr 4) else (byteVal and 0x0F)
                        if (idx < palette.size) palette[idx] else 0xFF000000.toInt()
                    }
                    1 -> {
                        val byteVal = data[rowStart + (x ushr 3)].toInt() and 0xFF
                        val bit = (byteVal ushr (7 - (x and 7))) and 1
                        if (bit < palette.size) palette[bit] else (if (bit == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                    }
                    else -> throw IllegalArgumentException("Unsupported CUR bit depth: $biBitCount")
                }
                pixels[y * width + x] = argb
            }
        }

        // Apply 1-bpp AND mask for <=24bpp or legacy 32bpp cursors where every alpha byte was 0.
        val applyAndMask = hasAndMask && (biBitCount < 32 || !anyNonZeroAlpha32)
        if (applyAndMask) {
            for (y in 0 until height) {
                val srcRow = if (topDown) y else (height - 1 - y)
                val maskRow = andOffset + srcRow * andStride
                for (x in 0 until width) {
                    val maskByte = data[maskRow + (x ushr 3)].toInt() and 0xFF
                    val transparent = ((maskByte ushr (7 - (x and 7))) and 1) != 0
                    val idx = y * width + x
                    pixels[idx] = if (transparent) {
                        0x00000000
                    } else {
                        (0xFF shl 24) or (pixels[idx] and 0x00FFFFFF)
                    }
                }
            }
        }

        val hx = entry.hotspotX.toFloat().coerceIn(0f, (width - 1).toFloat())
        val hy = entry.hotspotY.toFloat().coerceIn(0f, (height - 1).toFloat())
        return DecodedPixels(width, height, pixels, hx, hy, entryCount = 1)
    }

    /** Decodes a `.cur` byte array into an Android `ARGB_8888` Bitmap + hotspot. */
    fun decode(data: ByteArray, preferredSizePx: Int = 64): DecodedCurBitmap {
        val headers = parseHeaders(data)
        val selected = selectBestEntry(headers, preferredSizePx)
        return if (selected.isPng) {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            val raw = BitmapFactory.decodeByteArray(data, selected.imageOffset, selected.bytesInRes, opts)
                ?: throw IllegalArgumentException("Failed to decode embedded PNG in CUR")
            val bmp = if (raw.config == Bitmap.Config.ARGB_8888) {
                raw
            } else {
                val copy = raw.copy(Bitmap.Config.ARGB_8888, false)
                raw.recycle()
                copy
            }
            if (bmp.width > MAX_DIMENSION || bmp.height > MAX_DIMENSION) {
                bmp.recycle()
                throw IllegalArgumentException("Embedded CUR PNG exceeds ${MAX_DIMENSION}px")
            }
            val hx = selected.hotspotX.toFloat().coerceIn(0f, (bmp.width - 1).toFloat())
            val hy = selected.hotspotY.toFloat().coerceIn(0f, (bmp.height - 1).toFloat())
            DecodedCurBitmap(bmp, hx, hy, headers.size)
        } else {
            val pix = decodeDibPixels(data, selected)
            val bmp = Bitmap.createBitmap(pix.argbPixels, pix.width, pix.height, Bitmap.Config.ARGB_8888)
            DecodedCurBitmap(bmp, pix.hotspotX, pix.hotspotY, headers.size)
        }
    }

    fun hasPngSignature(data: ByteArray, offset: Int, length: Int): Boolean {
        if (length < PNG_SIGNATURE.size || offset + PNG_SIGNATURE.size > data.size) return false
        for (i in PNG_SIGNATURE.indices) {
            if (data[offset + i] != PNG_SIGNATURE[i]) return false
        }
        return true
    }

    private fun readU16Le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun readS32Le(data: ByteArray, offset: Int): Int = readU32Le(data, offset)
}
