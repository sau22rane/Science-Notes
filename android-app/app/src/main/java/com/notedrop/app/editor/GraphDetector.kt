package com.notedrop.app.editor

import com.notedrop.app.model.FigureItem
import com.notedrop.app.model.FigureKind
import com.notedrop.app.model.PlotSpec
import com.notedrop.app.model.PlotStyle
import com.notedrop.app.model.Sketch
import com.notedrop.app.model.Stroke
import com.notedrop.app.model.newId
import com.notedrop.app.render.FigureRenderer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Hand-drawn graphs, no equation needed: lasso axes and curves drawn with the pen and they
 * become a clean graph figure. The axes are the longest straight horizontal and vertical lines
 * (or one L-shaped stroke); long strokes become smoothed curves; small arrowheads at the axis
 * ends are tidied away; everything else (labels, ticks, notes) stays as handwriting.
 *
 * Strokes lassoed together with a graph figure are added to it as curves instead ([addTo]).
 */
object GraphDetector {
    class Result(val figure: FigureItem, val consumed: Set<Long>, val curves: Int)

    private class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
        val w get() = r - l
        val h get() = b - t
    }

    private fun box(s: Stroke): Box {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until s.pointCount) {
            val x = s.points[i * 3]; val y = s.points[i * 3 + 1]
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
        }
        return Box(l, t, r, b)
    }

    private fun length(s: Stroke): Float {
        var d = 0f
        for (i in 1 until s.pointCount) d += hypot(s.points[i * 3] - s.points[i * 3 - 3], s.points[i * 3 + 1] - s.points[i * 3 - 2])
        return d
    }

    /** Close to a straight line: the ends are almost as far apart as the stroke is long. */
    private fun straight(s: Stroke): Boolean {
        val n = s.pointCount
        if (n < 2) return false
        val chord = hypot(s.points[(n - 1) * 3] - s.points[0], s.points[(n - 1) * 3 + 1] - s.points[1])
        return chord > 0.93f * length(s)
    }

    private fun median(v: List<Float>) = v.sorted()[v.size / 2]

    private class Axes(val x0: Float, val x1: Float, val y: Float, val y0: Float, val y1: Float, val x: Float, val used: Set<Long>)

    private fun findAxes(strokes: List<Stroke>): Axes? {
        val boxes = strokes.associateWith(::box)
        val xa = strokes.filter { val b = boxes[it]!!; b.w > 100f && b.h < b.w * 0.12f && straight(it) }.maxByOrNull { boxes[it]!!.w }
        val ya = strokes.filter { val b = boxes[it]!!; b.h > 80f && b.w < b.h * 0.12f && straight(it) }.maxByOrNull { boxes[it]!!.h }
        if (xa != null && ya != null) {
            val bx = boxes[xa]!!; val by = boxes[ya]!!
            val y = median((0 until xa.pointCount).map { xa.points[it * 3 + 1] })
            val x = median((0 until ya.pointCount).map { ya.points[it * 3] })
            // They must meet (roughly): the y axis crosses the x axis's height, and vice versa.
            val tol = max(bx.w, by.h) * 0.12f
            if (y in by.t - tol..by.b + tol && x in bx.l - tol..bx.r + tol)
                return Axes(bx.l, bx.r, y, by.t, by.b, x, setOf(xa.id, ya.id))
        }
        // One L-shaped stroke: its points hug the left and bottom edges of its box.
        for (s in strokes.sortedByDescending { val b = boxes[it]!!; b.w + b.h }) {
            val b = boxes[s]!!
            if (b.w < 100f || b.h < 80f) continue
            val n = s.pointCount
            val near = (0 until n).count { i ->
                val px = s.points[i * 3]; val py = s.points[i * 3 + 1]
                px - b.l < b.w * 0.08f || b.b - py < b.h * 0.08f
            }
            if (near >= n * 0.9f) return Axes(b.l, b.r, b.b, b.t, b.b, b.l, setOf(s.id))
            break
        }
        return null
    }

    /** Evenly spaced, smoothed points of a stroke (page units). */
    fun smooth(s: Stroke, step: Float = 3f, half: Int = 3): List<Pair<Float, Float>> {
        val n = s.pointCount
        if (n == 0) return emptyList()
        val res = ArrayList<Pair<Float, Float>>()
        res += s.points[0] to s.points[1]
        var carry = 0f
        for (i in 1 until n) {
            val ax = s.points[i * 3 - 3]; val ay = s.points[i * 3 - 2]
            val bx = s.points[i * 3]; val by = s.points[i * 3 + 1]
            val d = hypot(bx - ax, by - ay)
            var at = step - carry
            while (at <= d) { val k = at / d; res += (ax + (bx - ax) * k) to (ay + (by - ay) * k); at += step }
            carry = d - (at - step)
        }
        res += s.points[(n - 1) * 3] to s.points[(n - 1) * 3 + 1]
        if (res.size <= 2 * half + 1) return res
        return res.indices.map { i ->
            if (i == 0 || i == res.lastIndex) res[i]
            else {
                val a = max(0, i - half); val b = min(res.lastIndex, i + half)
                var sx = 0f; var sy = 0f
                for (j in a..b) { sx += res[j].first; sy += res[j].second }
                (sx / (b - a + 1)) to (sy / (b - a + 1))
            }
        }
    }

    private fun round2(v: Float) = Math.round(v * 1000f) / 1000f

    /** Hand-drawn axes and curves -> a graph figure laid over them, or null if no axes were found. */
    fun detect(strokes: List<Stroke>, color: Int): Result? {
        val ax = findAxes(strokes) ?: return null
        val ox = ax.x; val oy = ax.y
        val span = max(ax.x1 - ax.x0, ax.y1 - ax.y0)
        val unit = span / 10f
        val consumed = HashSet(ax.used)
        val rest = strokes.filter { it.id !in ax.used }
        // Arrowheads: small strokes at an axis tip (drawn again by the figure).
        val tips = listOf(ax.x1 to oy, ax.x0 to oy, ox to ax.y0, ox to ax.y1)
        rest.forEach { s ->
            val b = box(s)
            if (max(b.w, b.h) < span * 0.08f && tips.any { (tx, ty) -> abs((b.l + b.r) / 2 - tx) < span * 0.06f && abs((b.t + b.b) / 2 - ty) < span * 0.06f })
                consumed += s.id
        }
        // Curves: long strokes that spread out (a written word is long but compact).
        val curves = rest.filter { it.id !in consumed }.filter { s ->
            val b = box(s); length(s) > span * 0.15f && max(b.w, b.h) > span * 0.18f
        }
        consumed += curves.map { it.id }

        // The plot area: the axes' box, grown to take in the curves.
        var l = min(ax.x0, ox); var r = max(ax.x1, ox); var t = min(ax.y0, oy); var b = max(ax.y1, oy)
        curves.forEach { val q = box(it); l = min(l, q.l); r = max(r, q.r); t = min(t, q.t); b = max(b, q.b) }
        fun dx(px: Float) = (px - ox) / unit
        fun dy(py: Float) = (oy - py) / unit
        val sketches = curves.map { s ->
            Sketch(smooth(s).flatMap { (x, y) -> listOf(round2(dx(x)), round2(dy(y))) }, s.color)
        }
        val spec = PlotSpec(PlotStyle.AXES, dx(l), dx(r), dy(b), dy(t), "", "", grid = false,
            sketches = sketches, numbers = false, frame = false)
        val ml = FigureRenderer.ML; val mr = FigureRenderer.MR; val mt = FigureRenderer.MT; val mb = FigureRenderer.MB
        val w = r - l + ml + mr; val h = b - t + mt + mb
        val fig = FigureItem(newId(), l - ml, t - mt, w, h, FigureKind.PLOT, w, h, color, plot = spec)
        return Result(fig, consumed, curves.size)
    }

    /**
     * A line drawn on a graph's preview (points in the figure's base units) as a smoothed curve in
     * the graph's own units; null if it is too short to be a curve.
     */
    fun sketchFromBase(spec: PlotSpec, baseW: Float, baseH: Float, pts: List<Pair<Float, Float>>, color: Int): Sketch? {
        if (pts.size < 2) return null
        val aw = baseW - FigureRenderer.ML - FigureRenderer.MR; val ah = baseH - FigureRenderer.MT - FigureRenderer.MB
        if (aw <= 0f || ah <= 0f) return null
        val arr = FloatArray(pts.size * 3)
        pts.forEachIndexed { i, (x, y) -> arr[i * 3] = x; arr[i * 3 + 1] = y; arr[i * 3 + 2] = 0.5f }
        val st = Stroke(0L, com.notedrop.app.model.Ink.PEN, color, 3f, arr)
        if (length(st) < aw * 0.03f) return null
        val x0 = spec.xMin; val x1 = if (spec.xMax > spec.xMin) spec.xMax else spec.xMin + 1
        val y0 = spec.yMin; val y1 = if (spec.yMax > spec.yMin) spec.yMax else spec.yMin + 1
        val data = smooth(st, step = max(1.5f, aw / 200f)).flatMap { (bx, by) ->
            listOf(round2(x0 + (bx - FigureRenderer.ML) / aw * (x1 - x0)), round2(y0 + (FigureRenderer.MT + ah - by) / ah * (y1 - y0)))
        }
        return Sketch(data, color)
    }

    /** Strokes drawn over a graph figure become its curves; null if none of them lie on it. */
    fun addTo(fig: FigureItem, strokes: List<Stroke>): Result? {
        val spec = fig.plot ?: return null
        if (spec.style == PlotStyle.POLAR) return null
        val sx = fig.w / fig.baseW; val sy = fig.h / fig.baseH
        // The plot area on the page.
        val al = fig.x + FigureRenderer.ML * sx; val ar = fig.x + (fig.baseW - FigureRenderer.MR) * sx
        val at = fig.y + FigureRenderer.MT * sy; val ab = fig.y + (fig.baseH - FigureRenderer.MB) * sy
        if (ar <= al || ab <= at) return null
        val x0 = spec.xMin; val x1 = if (spec.xMax > spec.xMin) spec.xMax else spec.xMin + 1
        val y0 = spec.yMin; val y1 = if (spec.yMax > spec.yMin) spec.yMax else spec.yMin + 1
        val on = strokes.filter { s ->
            val b = box(s)
            val cx = (b.l + b.r) / 2; val cy = (b.t + b.b) / 2
            cx in al..ar && cy in at..ab && length(s) > (ar - al) * 0.08f
        }
        if (on.isEmpty()) return null
        val added = on.map { s ->
            Sketch(smooth(s).flatMap { (x, y) ->
                listOf(round2(x0 + (x - al) / (ar - al) * (x1 - x0)), round2(y0 + (ab - y) / (ab - at) * (y1 - y0)))
            }, s.color)
        }
        val nf = fig.copy(plot = spec.copy(sketches = spec.sketches + added))
        return Result(nf, on.map { it.id }.toSet(), on.size)
    }
}
