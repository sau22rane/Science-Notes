package com.notedrop.app.render

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.LruCache
import com.notedrop.app.model.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Draws [FigureItem]s. Each figure is drawn in its own units and scaled to its box, so the same
 * code serves the page, the selection and the PDF export. Accent colours are pre-inverted on
 * dark pages ([keepColors]) so they keep their hue; the main colour inverts like ink.
 */
object FigureRenderer {
    private class Tools {
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val text = Paint(Paint.ANTI_ALIAS_FLAG)
        val path = Path()
    }
    private val tools = ThreadLocal.withInitial { Tools() }
    private val dash = DashPathEffect(floatArrayOf(7f, 6f), 0f)

    val ACCENTS = listOf(0xFF3D6FE0, 0xFFE0553D, 0xFF2E9E6A, 0xFF9B59D0, 0xFFD89B1E).map { it.toInt() }
    private const val PAPER = 0xFFFFFFFF.toInt()

    fun bounds(f: FigureItem) = RectF(f.x, f.y, f.x + f.w, f.y + f.h)

    /**
     * Graphs sit on a white card that keeps its colours on dark pages (the page draws them, and
     * any ink over them, through an un-inverting layer: see PageRenderer.drawItems).
     */
    fun isCard(f: FigureItem) = f.kind == FigureKind.PLOT

    fun draw(c: Canvas, f: FigureItem, keepColors: Boolean) {
        c.save()
        c.translate(f.x, f.y)
        c.scale(f.w / f.baseW, f.h / f.baseH)
        val acc: (Int) -> Int = { if (keepColors) Invert.color(it) else it }
        if (isCard(f)) {
            val t = tools.get()!!
            t.fill.color = PAPER; t.fill.alpha = 255
            c.drawRoundRect(0f, 0f, f.baseW, f.baseH, 12f, 12f, t.fill)
            t.line.color = f.color; t.line.alpha = 28; t.line.strokeWidth = 1.2f; t.line.pathEffect = null
            c.drawRoundRect(0.6f, 0.6f, f.baseW - 0.6f, f.baseH - 0.6f, 12f, 12f, t.line)
            t.line.alpha = 255
        }
        when (f.kind) {
            FigureKind.BLOCH -> drawBloch(c, f, acc)
            FigureKind.PLOT -> drawPlot(c, f, acc)
            FigureKind.BARS -> drawBars(c, f, acc)
            FigureKind.CIRCUIT -> drawCircuit(c, f)
            FigureKind.MATRIX -> drawMatrix(c, f)
            FigureKind.LINK -> drawLink(c, f, acc)
            FigureKind.CONTENTS -> drawContents(c, f, acc)
        }
        for (s in f.ink) PageRenderer.drawStroke(c, s.ink, s.color, s.width, s.points, s.pointCount)
        c.restore()
    }

    // ---------- Bloch sphere ----------
    const val BLOCH_W = 420f
    const val BLOCH_H = 440f
    private const val BR = 150f
    private const val BCX = 210f
    private const val BCY = 222f

    /** Oblique view: x comes out of the page towards the lower left, y goes right, z up. */
    private fun bx(x: Float, y: Float, @Suppress("UNUSED_PARAMETER") z: Float) = BCX + BR * (y - 0.42f * x)
    private fun by(x: Float, @Suppress("UNUSED_PARAMETER") y: Float, z: Float) = BCY - BR * (z - 0.3f * x)

    private fun drawBloch(c: Canvas, f: FigureItem, acc: (Int) -> Int) {
        val t = tools.get()!!
        val l = t.line; val tx = t.text
        // Sphere and equator (front half solid, back dashed), with a faint meridian.
        l.color = f.color; l.alpha = 255; l.strokeWidth = 2.2f; l.pathEffect = null
        c.drawCircle(BCX, BCY, BR, l)
        l.strokeWidth = 1.4f; l.alpha = 150
        ellipseHalf(c, t.path, front = true); c.drawPath(t.path, l)
        l.pathEffect = dash; ellipseHalf(c, t.path, front = false); c.drawPath(t.path, l)
        l.alpha = 70; l.pathEffect = null
        c.drawOval(BCX - BR * 0.42f, BCY - BR, BCX + BR * 0.42f, BCY + BR, l)
        // Axes.
        l.alpha = 170; l.strokeWidth = 1.4f
        axis(c, l, 1.25f, 0f, 0f); axis(c, l, 0f, 1.25f, 0f); axis(c, l, 0f, 0f, 1.25f)
        l.alpha = 255
        tx.color = f.color; tx.textSize = 22f; tx.textAlign = Paint.Align.CENTER; tx.isFakeBoldText = false
        c.drawText("|0⟩", bx(0f, 0f, 1.32f), by(0f, 0f, 1.32f) - 4f, tx)
        c.drawText("|1⟩", bx(0f, 0f, -1.1f), by(0f, 0f, -1.1f) + 26f, tx)
        tx.textSize = 19f
        c.drawText("x", bx(1.42f, 0f, 0f), by(1.42f, 0f, 0f) + 6f, tx)
        c.drawText("y", bx(0f, 1.4f, 0f), by(0f, 1.4f, 0f) + 7f, tx)
        tx.alpha = 150; tx.textSize = 16f
        c.drawText("|+⟩", bx(1.42f, 0f, 0f), by(1.42f, 0f, 0f) + 26f, tx)
        c.drawText("|i⟩", bx(0f, 1.4f, 0f), by(0f, 1.4f, 0f) + 26f, tx)
        tx.alpha = 255
        // State vectors: projection on the equator, then the arrow on top.
        for (v in f.bloch) {
            val x = (sin(v.theta) * cos(v.phi)).toFloat(); val y = (sin(v.theta) * sin(v.phi)).toFloat(); val z = cos(v.theta).toFloat()
            val col = acc(v.color)
            l.color = col; l.alpha = 140; l.strokeWidth = 1.3f; l.pathEffect = dash
            c.drawLine(BCX, BCY, bx(x, y, 0f), by(x, y, 0f), l)
            c.drawLine(bx(x, y, 0f), by(x, y, 0f), bx(x, y, z), by(x, y, z), l)
            l.pathEffect = null; l.alpha = 255; l.strokeWidth = 3.2f
            arrow(c, t, BCX, BCY, bx(x, y, z), by(x, y, z), col)
            if (v.label.isNotBlank()) {
                tx.color = col; tx.textSize = 21f; tx.textAlign = Paint.Align.LEFT; tx.isFakeBoldText = true
                c.drawText(v.label, bx(x, y, z) + 8f, by(x, y, z) - 8f, tx)
                tx.isFakeBoldText = false
            }
        }
        if (f.title.isNotBlank()) {
            tx.color = f.color; tx.textSize = 20f; tx.textAlign = Paint.Align.CENTER
            c.drawText(f.title, BCX, BLOCH_H - 6f, tx)
        }
    }

    private fun ellipseHalf(@Suppress("UNUSED_PARAMETER") c: Canvas, p: Path, front: Boolean) {
        p.rewind()
        val n = 48
        for (i in 0..n) {
            val a = (if (front) -PI / 2 + PI * i / n else PI / 2 + PI * i / n)
            val x = cos(a).toFloat(); val y = sin(a).toFloat()
            if (i == 0) p.moveTo(bx(x, y, 0f), by(x, y, 0f)) else p.lineTo(bx(x, y, 0f), by(x, y, 0f))
        }
    }

    private fun axis(c: Canvas, l: Paint, x: Float, y: Float, z: Float) {
        c.drawLine(bx(-x * 0.85f, -y * 0.85f, -z * 0.85f), by(-x * 0.85f, -y * 0.85f, -z * 0.85f), bx(x, y, z), by(x, y, z), l)
    }

    private fun arrow(c: Canvas, t: Tools, x0: Float, y0: Float, x1: Float, y1: Float, color: Int) {
        val l = t.line
        val dx = x1 - x0; val dy = y1 - y0
        val len = sqrt(dx * dx + dy * dy)
        t.fill.color = color
        if (len < 2f) { c.drawCircle(x1, y1, 5f, t.fill); return }
        val ux = dx / len; val uy = dy / len
        val head = min(18f, len * 0.4f)
        c.drawLine(x0, y0, x1 - ux * head * 0.7f, y1 - uy * head * 0.7f, l)
        t.path.rewind()
        t.path.moveTo(x1, y1)
        t.path.lineTo(x1 - ux * head - uy * head * 0.45f, y1 - uy * head + ux * head * 0.45f)
        t.path.lineTo(x1 - ux * head + uy * head * 0.45f, y1 - uy * head - ux * head * 0.45f)
        t.path.close()
        c.drawPath(t.path, t.fill)
    }

    // ---------- plots ----------
    const val PLOT_W = 600f
    const val PLOT_H = 420f
    /** Margins around a graph's plot area (base units): tick numbers and labels go there. */
    const val ML = 64f; const val MR = 22f; const val MT = 20f; const val MB = 52f

    /** Sampled curves, cached by spec so pages don't re-evaluate functions every frame. */
    private val curveCache = LruCache<String, List<FloatArray>>(64)

    private fun niceStep(range: Float, target: Int = 6): Float {
        if (range <= 0f || range.isNaN()) return 1f
        val raw = range / target
        val mag = 10f.pow(floor(log10(raw)))
        val n = raw / mag
        return mag * when { n < 1.5f -> 1f; n < 3f -> 2f; n < 7f -> 5f; else -> 10f }
    }

    private fun fmt(v: Float): String {
        if (abs(v) < 1e-6f) return "0"
        val piK = v / PI.toFloat()
        // Multiples of π/4 read better as π fractions on angle axes.
        if (abs(v) >= 0.7f && abs(piK * 4 - Math.round(piK * 4)) < 1e-3f) {
            val q = Math.round(piK * 4)
            return when {
                q % 4 == 0 -> if (q / 4 == 1) "π" else if (q / 4 == -1) "−π" else "${q / 4}π".replace("-", "−")
                q % 2 == 0 -> (if (q / 2 == 1) "π/2" else if (q / 2 == -1) "−π/2" else "${q / 2}π/2").replace("-", "−")
                else -> (if (q == 1) "π/4" else if (q == -1) "−π/4" else "${q}π/4").replace("-", "−")
            }
        }
        val s = if (abs(v) >= 100 || v == Math.round(v).toFloat()) Math.round(v).toString() else String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
        return s.replace("-", "−")
    }

    private fun drawPlot(c: Canvas, f: FigureItem, acc: (Int) -> Int) {
        val spec = f.plot ?: return
        when (spec.style) {
            PlotStyle.POLAR -> drawPolar(c, f, spec, acc)
            else -> drawCartesian(c, f, spec, acc)
        }
    }

    private fun drawCartesian(c: Canvas, f: FigureItem, s: PlotSpec, acc: (Int) -> Int) {
        val t = tools.get()!!; val l = t.line; val tx = t.text
        val w = f.baseW; val h = f.baseH
        val area = RectF(ML, MT, w - MR, h - MB)
        val x0 = s.xMin; val x1 = if (s.xMax > s.xMin) s.xMax else s.xMin + 1
        val y0 = s.yMin; val y1 = if (s.yMax > s.yMin) s.yMax else s.yMin + 1
        fun px(x: Float) = area.left + (x - x0) / (x1 - x0) * area.width()
        fun py(y: Float) = area.bottom - (y - y0) / (y1 - y0) * area.height()
        val xs = if (s.style == PlotStyle.AXES && x1 - x0 > 2 && abs((x1 - x0) / PI.toFloat() * 4 - Math.round((x1 - x0) / PI.toFloat() * 4)) < 1e-3f)
            PI.toFloat() / 4 * max(1, Math.round((x1 - x0) / PI.toFloat() * 4 / 8)) else niceStep(x1 - x0)
        val ys = niceStep(y1 - y0, 5)
        tx.textSize = 17f; tx.color = f.color; tx.isFakeBoldText = false
        // Grid and tick labels.
        l.color = f.color; l.pathEffect = null; l.strokeWidth = 1f
        var gx = ceil(x0 / xs) * xs
        while (gx <= x1 + xs * 1e-3f) {
            l.alpha = if (s.grid) 45 else 0
            if (s.grid) c.drawLine(px(gx), area.top, px(gx), area.bottom, l)
            tx.alpha = 200; tx.textAlign = Paint.Align.CENTER
            if (s.numbers) c.drawText(fmt(gx), px(gx), area.bottom + 22f, tx)
            gx += xs
        }
        var gy = ceil(y0 / ys) * ys
        while (gy <= y1 + ys * 1e-3f) {
            l.alpha = if (s.grid) 45 else 0
            if (s.grid) c.drawLine(area.left, py(gy), area.right, py(gy), l)
            tx.alpha = 200; tx.textAlign = Paint.Align.RIGHT
            if (s.numbers) c.drawText(fmt(gy), area.left - 8f, py(gy) + 6f, tx)
            gy += ys
        }
        // Frame and the axes through 0.
        l.alpha = 255; l.strokeWidth = 1.8f
        val xl = if (s.style == PlotStyle.COMPLEX) "Re" else s.xLabel
        val yl = if (s.style == PlotStyle.COMPLEX) "Im" else s.yLabel
        tx.alpha = 255; tx.textSize = 19f; tx.textAlign = Paint.Align.CENTER
        if (s.frame) {
            c.drawRect(area, l.also { it.alpha = 110 })
            l.alpha = 230
            if (0f in y0..y1) c.drawLine(area.left, py(0f), area.right, py(0f), l)
            if (0f in x0..x1) c.drawLine(px(0f), area.top, px(0f), area.bottom, l)
            if (xl.isNotBlank()) c.drawText(xl, area.centerX(), h - 8f, tx)
            if (yl.isNotBlank()) { c.save(); c.rotate(-90f, 18f, area.centerY()); c.drawText(yl, 18f, area.centerY() + 6f, tx); c.restore() }
        } else {
            // Sketch style: the axes as arrows, labels at their tips.
            l.alpha = 255; l.strokeWidth = 2.2f; l.pathEffect = null
            val oy = py(0f.coerceIn(y0, y1)); val ox = px(0f.coerceIn(x0, x1))
            arrow(c, t, area.left, oy, area.right + 10f, oy, f.color)
            arrow(c, t, ox, area.bottom, ox, area.top - 10f, f.color)
            if (xl.isNotBlank()) { tx.textAlign = Paint.Align.RIGHT; c.drawText(xl, area.right + 10f, oy + 26f, tx) }
            if (yl.isNotBlank()) { tx.textAlign = Paint.Align.LEFT; c.drawText(yl, ox + 12f, area.top + 8f, tx) }
        }

        c.save(); c.clipRect(area)
        if (s.style == PlotStyle.COMPLEX) {
            // Unit circle, then each number as an arrow from 0.
            l.color = f.color; l.alpha = 110; l.strokeWidth = 1.4f; l.pathEffect = dash
            c.drawOval(px(-1f), py(1f), px(1f), py(-1f), l)
            l.pathEffect = null
            s.functions.forEachIndexed { i, src ->
                val z = runCatching { QMath.complexPoint(src) }.getOrNull() ?: return@forEachIndexed
                val col = acc(ACCENTS[i % ACCENTS.size])
                l.color = col; l.alpha = 255; l.strokeWidth = 3f
                arrow(c, t, px(0f), py(0f), px(z.re.toFloat()), py(z.im.toFloat()), col)
                tx.color = col; tx.textSize = 17f; tx.textAlign = Paint.Align.LEFT
                c.drawText(src.trim(), px(z.re.toFloat()) + 6f, py(z.im.toFloat()) - 6f, tx)
            }
        } else {
            s.functions.forEachIndexed { i, src ->
                val col = acc(ACCENTS[i % ACCENTS.size])
                l.color = col; l.alpha = 255; l.strokeWidth = 3f; l.pathEffect = null
                for (seg in curve(src, x0, x1, polar = false)) {
                    t.path.rewind()
                    var k = 0
                    while (k < seg.size) {
                        val X = px(seg[k]); val Y = py(seg[k + 1].coerceIn(y0 - (y1 - y0) * 4, y1 + (y1 - y0) * 4))
                        if (k == 0) t.path.moveTo(X, Y) else t.path.lineTo(X, Y)
                        k += 2
                    }
                    c.drawPath(t.path, l)
                }
            }
            // Curves drawn by hand: smooth paths through their points.
            for (sk in s.sketches) {
                val p = sk.points
                if (p.size < 4) continue
                l.color = acc(sk.color); l.alpha = 255; l.strokeWidth = 3f; l.pathEffect = null
                t.path.rewind(); t.path.moveTo(px(p[0]), py(p[1]))
                var k = 2
                while (k + 3 < p.size) {
                    val cx = px(p[k]); val cy = py(p[k + 1])
                    t.path.quadTo(cx, cy, (cx + px(p[k + 2])) / 2, (cy + py(p[k + 3])) / 2)
                    k += 2
                }
                t.path.lineTo(px(p[p.size - 2]), py(p[p.size - 1]))
                c.drawPath(t.path, l)
            }
        }
        c.restore()
        legend(c, f, s, acc, area)
    }

    private fun legend(c: Canvas, f: FigureItem, s: PlotSpec, acc: (Int) -> Int, area: RectF) {
        if (s.style == PlotStyle.COMPLEX || s.functions.size < 2) return
        val tx = tools.get()!!.text; val fill = tools.get()!!.fill
        tx.textSize = 16f; tx.textAlign = Paint.Align.LEFT
        var y = area.top + 20f
        s.functions.forEachIndexed { i, src ->
            fill.color = acc(ACCENTS[i % ACCENTS.size])
            c.drawRect(area.right - 150f, y - 9f, area.right - 132f, y - 5f, fill)
            tx.color = f.color
            c.drawText(src.take(16), area.right - 126f, y, tx)
            y += 22f
        }
    }

    private fun drawPolar(c: Canvas, f: FigureItem, s: PlotSpec, acc: (Int) -> Int) {
        val t = tools.get()!!; val l = t.line; val tx = t.text
        val cx = f.baseW / 2; val cy = f.baseH / 2 - 6f
        val R = min(f.baseW, f.baseH) / 2 - 34f
        val rMax = if (s.yMax > 0) s.yMax else 1f
        val step = niceStep(rMax, 4)
        l.color = f.color; l.strokeWidth = 1f; l.pathEffect = null
        tx.color = f.color; tx.textSize = 15f; tx.textAlign = Paint.Align.LEFT
        var r = step
        while (r <= rMax + step * 1e-3f) {
            l.alpha = 60; c.drawCircle(cx, cy, R * r / rMax, l)
            tx.alpha = 170; c.drawText(fmt(r), cx + R * r / rMax + 3f, cy - 3f, tx)
            r += step
        }
        tx.textAlign = Paint.Align.CENTER
        for (k in 0 until 12) {
            val a = k * PI / 6
            l.alpha = if (k % 3 == 0) 140 else 50
            c.drawLine(cx, cy, cx + R * cos(a).toFloat(), cy - R * sin(a).toFloat(), l)
            if (k % 3 == 0) { tx.alpha = 220; c.drawText(fmt((a).toFloat()), cx + (R + 18f) * cos(a).toFloat(), cy - (R + 18f) * sin(a).toFloat() + 6f, tx) }
        }
        val a0 = if (s.xMax > s.xMin) s.xMin else 0f
        val a1 = if (s.xMax > s.xMin) s.xMax else (2 * PI).toFloat()
        s.functions.forEachIndexed { i, src ->
            val col = acc(ACCENTS[i % ACCENTS.size])
            l.color = col; l.alpha = 255; l.strokeWidth = 3f
            for (seg in curve(src, a0, a1, polar = true)) {
                t.path.rewind()
                var k = 0
                while (k < seg.size) {
                    val a = seg[k]; val rr = (seg[k + 1] / rMax).coerceIn(-2f, 2f) * R
                    val X = cx + rr * cos(a); val Y = cy - rr * sin(a)
                    if (k == 0) t.path.moveTo(X, Y) else t.path.lineTo(X, Y)
                    k += 2
                }
                c.drawPath(t.path, l)
            }
        }
    }

    /** Samples a function into continuous segments [x0, y0, x1, y1, ...]; gaps where undefined. */
    private fun curve(src: String, a: Float, b: Float, polar: Boolean): List<FloatArray> {
        val key = "$src|$a|$b|$polar"
        curveCache.get(key)?.let { return it }
        val expr = runCatching { QMath.parse(src) }.getOrNull() ?: return emptyList<FloatArray>().also { curveCache.put(key, it) }
        val n = 360
        val out = ArrayList<FloatArray>()
        val cur = ArrayList<Float>()
        val vars = HashMap<String, Double>()
        for (i in 0..n) {
            val x = a + (b - a) * i / n
            vars["x"] = x.toDouble(); vars["t"] = x.toDouble(); vars["theta"] = x.toDouble(); vars["phi"] = x.toDouble()
            val y = expr.real(vars)
            if (y.isNaN() || y.isInfinite()) { if (cur.size >= 4) out += cur.toFloatArray(); cur.clear(); continue }
            cur += x; cur += y.toFloat()
        }
        if (cur.size >= 4) out += cur.toFloatArray()
        curveCache.put(key, out)
        return out
    }

    // ---------- measurement bars ----------
    fun barsSize(n: Int) = max(300f, 70f * n + 90f) to 340f

    private fun drawBars(c: Canvas, f: FigureItem, acc: (Int) -> Int) {
        val t = tools.get()!!; val l = t.line; val tx = t.text; val fill = t.fill
        val area = RectF(56f, 30f, f.baseW - 16f, f.baseH - 48f)
        val top = max(1f, f.bars.maxOfOrNull { it.value } ?: 1f).let { if (it <= 1f) 1f else it }
        l.color = f.color; l.strokeWidth = 1f; l.pathEffect = null
        tx.color = f.color; tx.textSize = 15f; tx.textAlign = Paint.Align.RIGHT
        for (k in 0..4) {
            val v = top * k / 4; val y = area.bottom - area.height() * k / 4
            l.alpha = if (k == 0) 220 else 45
            c.drawLine(area.left, y, area.right, y, l)
            tx.alpha = 190; c.drawText(fmt(v), area.left - 6f, y + 5f, tx)
        }
        val n = max(1, f.bars.size)
        val slot = area.width() / n
        val bw = min(54f, slot * 0.7f)
        f.bars.forEachIndexed { i, b ->
            val cx = area.left + slot * (i + 0.5f)
            val hgt = area.height() * (b.value / top)
            fill.color = acc(ACCENTS[0]); fill.alpha = 220
            c.drawRoundRect(cx - bw / 2, area.bottom - hgt, cx + bw / 2, area.bottom, 4f, 4f, fill)
            fill.alpha = 255
            tx.alpha = 255; tx.textAlign = Paint.Align.CENTER; tx.textSize = 17f
            c.drawText(b.label, cx, area.bottom + 24f, tx)
            if (b.value > 0.0005f) {
                tx.textSize = 14f; tx.alpha = 210
                c.drawText(String.format(java.util.Locale.US, "%.3f", b.value).trimEnd('0').trimEnd('.'), cx, area.bottom - hgt - 6f, tx)
            }
        }
        if (f.title.isNotBlank()) { tx.alpha = 255; tx.textSize = 18f; tx.textAlign = Paint.Align.CENTER; c.drawText(f.title, f.baseW / 2, 20f, tx) }
    }

    // ---------- circuits ----------
    private fun drawCircuit(c: Canvas, f: FigureItem) {
        val cs = f.circuit ?: return
        val t = tools.get()!!; val l = t.line; val fill = t.fill
        l.color = f.color; l.alpha = 255; l.strokeWidth = 2.2f; l.pathEffect = null
        for (y in cs.wires) c.drawLine(cs.x0, y, cs.x1, y, l)
        for (k in cs.connectors) c.drawLine(k.x, k.y1, k.x, k.y2, l)
        for (g in cs.gates) {
            when (g.kind) {
                GateKind.BOX, GateKind.METER -> {
                    val r = RectF(g.x - g.w / 2, g.y - g.h / 2, g.x + g.w / 2, g.y + g.h / 2)
                    fill.color = PAPER; c.drawRect(r, fill)
                    l.strokeWidth = 2.2f; c.drawRect(r, l)
                    if (g.kind == GateKind.METER) {
                        val rr = min(r.width(), r.height()) * 0.32f
                        val arc = RectF(r.centerX() - rr, r.centerY() - rr * 0.3f, r.centerX() + rr, r.centerY() + rr * 1.7f)
                        c.drawArc(arc, 200f, 140f, false, l)
                        c.drawLine(r.centerX(), r.centerY() + rr * 0.7f, r.centerX() + rr * 0.8f, r.centerY() - rr * 0.45f, l)
                    }
                }
                GateKind.CONTROL -> { fill.color = f.color; c.drawCircle(g.x, g.y, 7f, fill) }
                GateKind.OPEN_CONTROL -> { fill.color = PAPER; c.drawCircle(g.x, g.y, 7f, fill); c.drawCircle(g.x, g.y, 7f, l) }
                GateKind.TARGET -> {
                    val r = max(12f, g.w / 2)
                    fill.color = PAPER; c.drawCircle(g.x, g.y, r, fill)
                    c.drawCircle(g.x, g.y, r, l)
                    c.drawLine(g.x - r, g.y, g.x + r, g.y, l); c.drawLine(g.x, g.y - r, g.x, g.y + r, l)
                }
                GateKind.SWAP -> {
                    val r = 9f
                    c.drawLine(g.x - r, g.y - r, g.x + r, g.y + r, l); c.drawLine(g.x - r, g.y + r, g.x + r, g.y - r, l)
                }
            }
        }
    }

    // ---------- text with ^(superscripts) and _subscripts ----------
    private class Run(val text: String, val shift: Int) // 0 normal, 1 superscript, -1 subscript

    private fun runs(s: String): List<Run> {
        val out = ArrayList<Run>(); val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if ((ch == '^' || ch == '_') && i + 1 < s.length) {
                if (cur.isNotEmpty()) { out += Run(cur.toString(), 0); cur.clear() }
                val shift = if (ch == '^') 1 else -1
                if (s[i + 1] == '(' || s[i + 1] == '{') {
                    val close = if (s[i + 1] == '(') ')' else '}'
                    var depth = 0; var j = i + 1
                    while (j < s.length) { if (s[j] == s[i + 1]) depth++; if (s[j] == close) { depth--; if (depth == 0) break }; j++ }
                    out += Run(s.substring(i + 2, minOf(j, s.length)), shift); i = j + 1
                } else { out += Run(s[i + 1].toString(), shift); i += 2 }
                continue
            }
            cur.append(ch); i++
        }
        if (cur.isNotEmpty()) out += Run(cur.toString(), 0)
        return out
    }

    /** Width of [s] drawn with [richText]. */
    fun richWidth(s: String, p: Paint): Float {
        val size = p.textSize; var w = 0f
        for (r in runs(s)) { p.textSize = if (r.shift == 0) size else size * 0.66f; w += p.measureText(r.text) }
        p.textSize = size
        return w
    }

    /** Draws [s] left-aligned at ([x], baseline [y]) with ^(…) raised and _(…) lowered. */
    fun richText(c: Canvas, s: String, x: Float, y: Float, p: Paint) {
        val align = p.textAlign; val size = p.textSize
        var cx = when (align) { Paint.Align.CENTER -> x - richWidth(s, p) / 2; Paint.Align.RIGHT -> x - richWidth(s, p); else -> x }
        p.textAlign = Paint.Align.LEFT
        for (r in runs(s)) {
            p.textSize = if (r.shift == 0) size else size * 0.66f
            val dy = when (r.shift) { 1 -> -size * 0.42f; -1 -> size * 0.22f; else -> 0f }
            c.drawText(r.text, cx, y + dy, p); cx += p.measureText(r.text)
        }
        p.textSize = size; p.textAlign = align
    }

    // ---------- matrices ----------
    private const val M_TEXT = 30f

    /** Size of a matrix figure in its own units (also used when making one). */
    fun matrixSize(m: MatrixSpec): Pair<Float, Float> {
        val tx = tools.get()!!.text; tx.textSize = M_TEXT; tx.isFakeBoldText = false
        val cols = m.rows.maxOfOrNull { it.size } ?: 1
        val colW = (0 until cols).map { j -> max(30f, m.rows.maxOf { r -> richWidth(r.getOrElse(j) { "" }, tx) }) }
        val pre = if (m.prefix.isBlank()) 0f else richWidth(m.prefix, tx) + 16f
        val suf = if (m.suffix.isBlank()) 0f else richWidth(m.suffix, tx) + 12f
        val w = pre + 28f + colW.sum() + 26f * (cols - 1) + 28f + suf + 8f
        val h = m.rows.size * 44f + 22f
        return w to h
    }

    private fun drawMatrix(c: Canvas, f: FigureItem) {
        val m = f.matrix ?: return
        val t = tools.get()!!; val tx = t.text; val l = t.line
        tx.color = f.color; tx.alpha = 255; tx.textSize = M_TEXT; tx.isFakeBoldText = false
        l.color = f.color; l.alpha = 255; l.strokeWidth = 2.2f; l.pathEffect = null
        val cols = m.rows.maxOfOrNull { it.size } ?: 1
        val colW = (0 until cols).map { j -> max(30f, m.rows.maxOf { r -> richWidth(r.getOrElse(j) { "" }, tx) }) }
        val h = m.rows.size * 44f + 22f
        var x = 4f
        tx.textAlign = Paint.Align.LEFT
        if (m.prefix.isNotBlank()) { richText(c, m.prefix, x, h / 2 + 10f, tx); x += richWidth(m.prefix, tx) + 16f }
        // Left bracket.
        t.path.rewind(); t.path.moveTo(x + 10f, 4f); t.path.lineTo(x, 4f); t.path.lineTo(x, h - 4f); t.path.lineTo(x + 10f, h - 4f)
        c.drawPath(t.path, l)
        x += 28f
        tx.textAlign = Paint.Align.CENTER
        var cx = x
        for (j in 0 until cols) {
            m.rows.forEachIndexed { i, r -> richText(c, r.getOrElse(j) { "" }, cx + colW[j] / 2, 11f + 44f * i + 32f, tx) }
            cx += colW[j] + 26f
        }
        val right = cx - 26f + 28f
        t.path.rewind(); t.path.moveTo(right - 10f, 4f); t.path.lineTo(right, 4f); t.path.lineTo(right, h - 4f); t.path.lineTo(right - 10f, h - 4f)
        c.drawPath(t.path, l)
        if (m.suffix.isNotBlank()) { tx.textAlign = Paint.Align.LEFT; richText(c, m.suffix, right + 12f, h / 2 + 10f, tx) }
    }

    // ---------- contents page ----------
    private const val TOC_TOP = 120f
    private const val TOC_LINE = 40f

    /** The entry under page-unit [y] on a contents figure, if any. */
    fun tocEntryAt(f: FigureItem, y: Float): TocEntry? {
        val local = (y - f.y) * f.baseH / f.h
        val k = ((local - TOC_TOP) / TOC_LINE).toInt()
        return if (local >= TOC_TOP && k in f.toc.indices && TOC_TOP + (k + 1) * TOC_LINE <= f.baseH) f.toc[k] else null
    }

    private fun drawContents(c: Canvas, f: FigureItem, acc: (Int) -> Int) {
        val t = tools.get()!!; val tx = t.text; val l = t.line
        tx.color = f.color; tx.alpha = 255; tx.textAlign = Paint.Align.LEFT
        tx.textSize = 44f; tx.isFakeBoldText = true
        c.drawText("Contents", 0f, 56f, tx)
        l.color = f.color; l.alpha = 90; l.strokeWidth = 1.5f; l.pathEffect = null
        c.drawLine(0f, 82f, f.baseW, 82f, l)
        if (f.toc.isEmpty()) {
            tx.textSize = 22f; tx.isFakeBoldText = false; tx.alpha = 150
            c.drawText("Add titles with the Text tool (Title 1 = chapter, Title 2 = subtopic, …); they appear here.", 0f, TOC_TOP + 28f, tx)
            return
        }
        val dots = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = f.color; alpha = 90; style = Paint.Style.STROKE; strokeWidth = 2f; pathEffect = DashPathEffect(floatArrayOf(2f, 8f), 0f) }
        f.toc.forEachIndexed { k, e ->
            val base = TOC_TOP + (k + 1) * TOC_LINE - 12f
            if (base + 12f > f.baseH) {
                tx.textSize = 22f; tx.isFakeBoldText = false; tx.alpha = 150
                c.drawText("…", 0f, base - TOC_LINE, tx); return
            }
            val indent = 34f * (e.level - 1)
            tx.alpha = 255
            tx.textSize = if (e.level == 1) 26f else 23f
            tx.isFakeBoldText = e.level == 1
            val num = e.number + "  "
            tx.color = acc(0xFF3D6FE0.toInt()); c.drawText(num, indent, base, tx)
            val nw = tx.measureText(num)
            tx.color = f.color
            var title = e.title
            val right = f.baseW - 70f
            while (tx.measureText(title) > right - indent - nw - 30f && title.length > 3) title = title.dropLast(2) + "…"
            c.drawText(title, indent + nw, base, tx)
            val tw = tx.measureText(title)
            tx.isFakeBoldText = false; tx.textAlign = Paint.Align.RIGHT
            c.drawText("${e.page}", f.baseW, base, tx)
            tx.textAlign = Paint.Align.LEFT
            if (right - (indent + nw + tw) > 30f) c.drawLine(indent + nw + tw + 12f, base - 4f, right, base - 4f, dots)
        }
        tx.isFakeBoldText = false
    }

    /** The entries of a contents page for [note]'s outline. */
    fun tocEntries(note: Note): List<TocEntry> = sections(note).map { s ->
        TocEntry(s.level, s.number, s.title, s.page + 1, note.pages[s.page].id, s.y)
    }

    // ---------- page links ----------
    fun linkSize(label: String): Pair<Float, Float> {
        val tx = tools.get()!!.text; tx.textSize = 22f; tx.isFakeBoldText = true
        return (tx.measureText("◆ $label") + 32f) to 42f
    }

    private fun drawLink(c: Canvas, f: FigureItem, acc: (Int) -> Int) {
        val lk = f.link ?: return
        val t = tools.get()!!
        // NoteDrop pages in blue with ↗; Obsidian notes in Obsidian's purple with ◆.
        val obsidian = lk.vaultPath != null
        val blue = acc(if (obsidian) 0xFF7C4DDB.toInt() else 0xFF2F62D8.toInt())
        t.fill.color = (blue and 0x00FFFFFF) or 0x22000000
        c.drawRoundRect(0f, 0f, f.baseW, f.baseH, f.baseH / 2, f.baseH / 2, t.fill)
        t.line.color = blue; t.line.alpha = 150; t.line.strokeWidth = 1.6f; t.line.pathEffect = null
        c.drawRoundRect(1f, 1f, f.baseW - 1f, f.baseH - 1f, f.baseH / 2, f.baseH / 2, t.line)
        t.text.color = blue; t.text.alpha = 255; t.text.textSize = 22f; t.text.isFakeBoldText = true; t.text.textAlign = Paint.Align.LEFT
        c.drawText((if (obsidian) "◆ " else "↗ ") + lk.label, 16f, f.baseH / 2 + 8f, t.text)
        t.text.isFakeBoldText = false
    }
}
