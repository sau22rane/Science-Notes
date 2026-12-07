package com.notedrop.app.ui

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pen colours beyond the eight presets, laid out like Samsung Notes: a swatch grid (a grey row,
 * then ten hues in five shades from light to dark), a spectrum for any colour, and the colours
 * you used most recently. Pure Kotlin so it can be unit tested.
 */
object PenPalette {
    /** Hue (degrees) and saturation for each column: red, orange, yellow, lime, green, teal, sky, blue, violet, pink. */
    private val HUES = listOf(
        4f to 0.80f, 28f to 0.90f, 48f to 0.95f, 88f to 0.65f, 140f to 0.60f,
        178f to 0.80f, 202f to 0.85f, 222f to 0.80f, 272f to 0.60f, 330f to 0.70f,
    )
    /** HSL lightness of each shade row, light to dark. */
    private val SHADES = listOf(0.80f, 0.66f, 0.52f, 0.40f, 0.28f)

    const val COLUMNS = 10
    const val MAX_RECENT = 10

    /** Rows of ARGB colours: greys (white to black), then one row per shade. */
    val grid: List<List<Int>> by lazy {
        val greys = (0 until COLUMNS).map { i -> grey(255 - (i * 255f / (COLUMNS - 1)).roundToInt()) }
        listOf(greys) + SHADES.map { l -> HUES.map { (h, s) -> hsl(h, s, l) } }
    }

    fun grey(v: Int): Int = rgb(v, v, v)

    fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    fun hsl(h: Float, s: Float, l: Float): Int {
        val c = (1f - abs(2f * l - 1f)) * s
        return fromChroma(h, c, l - c / 2f)
    }

    /** [h] in degrees, [s] and [v] in 0..1. */
    fun hsv(h: Float, s: Float, v: Float): Int {
        val c = v * s
        return fromChroma(h, c, v - c)
    }

    private fun fromChroma(h: Float, c: Float, m: Float): Int {
        val hp = ((h % 360f + 360f) % 360f) / 60f
        val x = c * (1f - abs(hp % 2f - 1f))
        val (r, g, b) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
        }
        fun ch(v: Float) = ((v + m) * 255f).roundToInt()
        return rgb(ch(r), ch(g), ch(b))
    }

    /** ARGB to (hue degrees, saturation, value). */
    fun toHsv(color: Int): Triple<Float, Float, Float> {
        val r = ((color shr 16) and 0xFF) / 255f; val g = ((color shr 8) and 0xFF) / 255f; val b = (color and 0xFF) / 255f
        val max = maxOf(r, g, b); val min = minOf(r, g, b); val d = max - min
        val h = when {
            d == 0f -> 0f
            max == r -> 60f * (((g - b) / d) % 6f)
            max == g -> 60f * ((b - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }
        return Triple((h + 360f) % 360f, if (max == 0f) 0f else d / max, max)
    }

    fun hex(color: Int): String = "%06X".format(color and 0xFFFFFF)

    /** "#1E4FD8", "1e4fd8" or "1EF" → opaque colour, or null. */
    fun parseHex(text: String): Int? {
        var t = text.trim().removePrefix("#")
        if (t.length == 3) t = t.map { "$it$it" }.joinToString("")
        if (t.length != 6 || t.any { it.lowercaseChar() !in "0123456789abcdef" }) return null
        return (0xFF shl 24) or t.toInt(16)
    }

    /** [color] moved to the front of [recent], without duplicates, at most [MAX_RECENT]. */
    fun pushRecent(recent: List<Int>, color: Int): List<Int> =
        (listOf(color) + recent.filter { it != color }).take(MAX_RECENT)

    fun encode(colors: List<Int>): String = colors.joinToString(",") { hex(it) }

    fun decode(s: String): List<Int> = s.split(',').mapNotNull { parseHex(it) }.take(MAX_RECENT)
}
