package com.notedrop.app.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * A paper leaf turning over its left edge (the spine), drawn into a w × h box at the origin.
 * The leaf wraps round a cylinder whose ridge sweeps from the right edge (t = 0) past the spine
 * (t = 1); what lies under it is drawn by the caller first. [back] is what shows on the back of
 * the leaf (already mirrored), or null for plain paper with the print faintly showing through.
 */
class PageCurl {
    private val cols = 36
    private val rows = 26
    private val front = FloatArray((cols + 1) * (rows + 1) * 2)
    private val backMesh = FloatArray((cols + 1) * (rows + 1) * 2)
    private val shadeFront = IntArray((cols + 1) * (rows + 1))
    private val shadeBack = IntArray((cols + 1) * (rows + 1))
    private val mesh = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val shade = Paint()
    // One gradient, placed with a matrix each frame instead of allocated each frame.
    private val shadow = LinearGradient(0f, 0f, 1f, 0f, 0x80000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
    private val shadowMatrix = android.graphics.Matrix()
    private val half = Path()
    private val paper = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    private fun grey(k: Float): Int { val v = (k.coerceIn(0f, 1f) * 255).toInt(); return (0xFF shl 24) or (v shl 16) or (v shl 8) or v }

    fun draw(c: Canvas, top: Bitmap, w: Float, h: Float, t: Float, tilt: Float, back: Bitmap?, dark: Boolean) {
        val r = w * (0.045f + 0.075f * sin(PI * t).toFloat())
        val cs = cos(tilt); val sn = sin(tilt)
        val cy = h / 2
        val reach = (h / 2) * abs(sn)
        val start = w * cs + reach
        val end = -(r * PI.toFloat() / 2 + reach) - r
        val f = start + (end - start) * t
        if (t <= 0.0005f) { c.drawBitmap(top, null, android.graphics.RectF(0f, 0f, w, h), mesh); return }

        // Shadow on what's beneath, just beyond the ridge.
        val sw = w * (0.035f + 0.06f * sin(PI * t).toFloat())
        val rx = (f + r) * cs; val ry = cy + (f + r) * sn
        half.rewind()
        val big = 4 * (w + h)
        half.moveTo(rx - sn * big, ry + cs * big); half.lineTo(rx + sn * big, ry - cs * big)
        half.lineTo(rx + sn * big + cs * big, ry - cs * big + sn * big); half.lineTo(rx - sn * big + cs * big, ry + cs * big + sn * big)
        half.close()
        c.save(); c.clipRect(-w, 0f, w, h); c.clipPath(half)
        shadowMatrix.setScale(sw, 1f)
        shadowMatrix.postRotate(Math.toDegrees(kotlin.math.atan2(sn, cs).toDouble()).toFloat())
        shadowMatrix.postTranslate(rx, ry)
        shadow.setLocalMatrix(shadowMatrix); shade.shader = shadow
        c.drawRect(-w, 0f, w, h, shade); shade.shader = null
        c.restore()

        var anyBack = false
        val hp = PI.toFloat() / 2
        for (j in 0..rows) for (i in 0..cols) {
            val x = w * i / cols; val y = h * j / rows
            val d = x * cs + (y - cy) * sn - f
            val k = j * (cols + 1) + i
            fun put(arr: FloatArray, dd: Float) { arr[k * 2] = x + cs * (dd - d); arr[k * 2 + 1] = y + sn * (dd - d) }
            when {
                d <= 0f -> { put(front, d); put(backMesh, r); shadeFront[k] = grey(1f); shadeBack[k] = grey(0.5f) }
                d < r * hp -> {
                    val th = d / r
                    put(front, r * sin(th)); put(backMesh, r)
                    shadeFront[k] = grey(1f - 0.45f * th / hp); shadeBack[k] = grey(0.5f)
                }
                d < PI.toFloat() * r -> {
                    val th = d / r
                    put(front, r); put(backMesh, r * sin(th)); anyBack = true
                    shadeFront[k] = grey(0.55f)
                    val u = (th - hp) / hp
                    shadeBack[k] = grey(0.45f + 0.5f * u + 0.08f * sin(PI.toFloat() * u))
                }
                else -> { put(front, r); put(backMesh, -(d - PI.toFloat() * r)); anyBack = true; shadeFront[k] = grey(0.55f); shadeBack[k] = grey(0.97f) }
            }
        }
        mesh.alpha = 255
        c.drawBitmapMesh(top, cols, rows, front, 0, shadeFront, 0, mesh)
        if (!anyBack) return
        if (back != null) c.drawBitmapMesh(back, cols, rows, backMesh, 0, shadeBack, 0, mesh)
        else {
            paper.eraseColor(if (dark) 0xFF4A4B50.toInt() else 0xFFF6F4EE.toInt())
            c.drawBitmapMesh(paper, cols, rows, backMesh, 0, shadeBack, 0, mesh)
            mesh.alpha = 36
            c.drawBitmapMesh(top, cols, rows, backMesh, 0, null, 0, mesh)
            mesh.alpha = 255
        }
    }
}
