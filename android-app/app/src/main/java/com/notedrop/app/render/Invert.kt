package com.notedrop.app.render

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint

/**
 * "Smart invert" for dark pages: flips lightness but keeps hue, so white paper turns charcoal,
 * black ink turns white, and blue ink stays blue (just lighter). Only used on screen; exports stay light.
 */
object Invert {
    val matrix: ColorMatrix = ColorMatrix().apply {
        val invert = ColorMatrix(floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f,
        ))
        // 180° hue rotation (luminance-preserving), which undoes the hue flip of the inversion.
        val hue = ColorMatrix(floatArrayOf(
            -0.574f, 1.430f, 0.144f, 0f, 0f,
            0.426f, 0.430f, 0.144f, 0f, 0f,
            0.426f, 1.430f, -0.856f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ))
        // Soften: paper becomes dark grey rather than pure black, ink a soft white.
        val soften = ColorMatrix(floatArrayOf(
            0.86f, 0f, 0f, 0f, 30f,
            0f, 0.86f, 0f, 0f, 31f,
            0f, 0f, 0.86f, 0f, 35f,
            0f, 0f, 0f, 1f, 0f,
        ))
        setConcat(hue, invert)
        postConcat(soften)
    }

    val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) }

    /**
     * The exact opposite transform. Drawing something through this inside an inverted page layer
     * cancels the inversion, so sticky notes and photos keep their real colours on dark pages.
     */
    val inverseMatrix: ColorMatrix = run {
        val m = matrix.array
        val a = arrayOf(floatArrayOf(m[0], m[1], m[2]), floatArrayOf(m[5], m[6], m[7]), floatArrayOf(m[10], m[11], m[12]))
        val b = floatArrayOf(m[4], m[9], m[14])
        val det = a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) -
            a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) +
            a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])
        val inv = Array(3) { FloatArray(3) }
        inv[0][0] = (a[1][1] * a[2][2] - a[1][2] * a[2][1]) / det
        inv[0][1] = (a[0][2] * a[2][1] - a[0][1] * a[2][2]) / det
        inv[0][2] = (a[0][1] * a[1][2] - a[0][2] * a[1][1]) / det
        inv[1][0] = (a[1][2] * a[2][0] - a[1][0] * a[2][2]) / det
        inv[1][1] = (a[0][0] * a[2][2] - a[0][2] * a[2][0]) / det
        inv[1][2] = (a[0][2] * a[1][0] - a[0][0] * a[1][2]) / det
        inv[2][0] = (a[1][0] * a[2][1] - a[1][1] * a[2][0]) / det
        inv[2][1] = (a[0][1] * a[2][0] - a[0][0] * a[2][1]) / det
        inv[2][2] = (a[0][0] * a[1][1] - a[0][1] * a[1][0]) / det
        val off = FloatArray(3) { r -> -(inv[r][0] * b[0] + inv[r][1] * b[1] + inv[r][2] * b[2]) }
        ColorMatrix(floatArrayOf(
            inv[0][0], inv[0][1], inv[0][2], 0f, off[0],
            inv[1][0], inv[1][1], inv[1][2], 0f, off[1],
            inv[2][0], inv[2][1], inv[2][2], 0f, off[2],
            0f, 0f, 0f, 1f, 0f,
        ))
    }

    /** How a sticky/image colour actually appears on a dark page (inverse, clamped, then forward). */
    fun keptColor(c: Int): Int {
        val m = inverseMatrix.array
        val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
        fun ch(o: Int) = (m[o] * r + m[o + 1] * g + m[o + 2] * b + m[o + 4]).toInt().coerceIn(0, 255)
        return color((c and 0xFF000000.toInt()) or (ch(0) shl 16) or (ch(5) shl 8) or ch(10))
    }

    val inversePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(inverseMatrix) }

    /** How a colour looks on a dark page (for palette swatches). */
    fun color(c: Int): Int {
        val m = matrix.array
        val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
        fun ch(o: Int) = (m[o] * r + m[o + 1] * g + m[o + 2] * b + m[o + 4]).toInt().coerceIn(0, 255)
        return (c and 0xFF000000.toInt()) or (ch(0) shl 16) or (ch(5) shl 8) or ch(10)
    }
}
