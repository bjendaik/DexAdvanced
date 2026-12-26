package com.dexadvanced.cursorfx

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import java.io.ByteArrayOutputStream

/**
 * Generates the POC 64x64 ARGB_8888 custom cursor Bitmap (transparent background,
 * neon-green arrow with white outline) and provides PNG encoding/decoding for IPC.
 */
object CursorBitmapFactory {
    const val CURSOR_SIZE_PX = 64
    const val HOTSPOT_X = 6f
    const val HOTSPOT_Y = 6f

    /** Vivid neon green (#39FF14) so the custom pointer is unmistakable against Samsung's default cursor. */
    const val NEON_GREEN_ARGB: Int = 0xFF39FF14.toInt()
    const val BORDER_WHITE_ARGB: Int = 0xFFFFFFFF.toInt()
    const val BORDER_STROKE_WIDTH_PX: Float = 7f

    /**
     * Normalized 64x64 cursor arrow polygon vertices starting at the exact tip (HOTSPOT_X, HOTSPOT_Y).
     * Pure JVM-testable geometry kept well inside [0, 64) including the outer white border stroke.
     */
    fun arrowVertices(): List<Pair<Float, Float>> = listOf(
        HOTSPOT_X to HOTSPOT_Y,   // Tip (exact hotspot)
        6f to 48f,                // Left spine bottom
        18f to 37f,               // Inner left notch
        26f to 55f,               // Tail bottom-left
        34f to 51f,               // Tail bottom-right
        26f to 34f,               // Inner right notch
        42f to 34f,               // Right wing tip
    )

    /** Creates the 64x64 ARGB_8888 neon-green arrow with crisp white border on a transparent canvas. */
    fun createNeonArrowBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(CURSOR_SIZE_PX, CURSOR_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val vertices = arrowVertices()
        val path = Path().apply {
            val first = vertices.first()
            moveTo(first.first, first.second)
            for (i in 1 until vertices.size) {
                lineTo(vertices[i].first, vertices[i].second)
            }
            close()
        }

        // Draw white border stroke underneath, then fill neon green on top so the full arrow body stays vivid.
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = BORDER_WHITE_ARGB
            strokeWidth = BORDER_STROKE_WIDTH_PX
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = NEON_GREEN_ARGB
        }

        canvas.drawPath(path, borderPaint)
        canvas.drawPath(path, fillPaint)
        return bitmap
    }

    fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream(4096)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    fun decodeArgb8888(pngBytes: ByteArray): Bitmap? {
        if (pngBytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts) ?: return null
        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        val copy = decoded.copy(Bitmap.Config.ARGB_8888, false)
        decoded.recycle()
        return copy
    }
}
