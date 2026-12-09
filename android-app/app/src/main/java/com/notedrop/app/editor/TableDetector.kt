package com.notedrop.app.editor

import com.notedrop.app.model.Stroke
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Finds a hand-drawn table in a set of strokes: the ruled lines (strokes made only of long,
 * roughly horizontal or vertical runs, such as single lines, an outer frame or L shapes) give the
 * row and column edges; every other stroke is cell content, placed by its centre.
 */
object TableDetector {

    class Result(
        val left: Float, val top: Float, val right: Float, val bottom: Float,
        /** Absolute x of column edges (left..right) and y of row edges (top..bottom). */
        val xs: List<Float>, val ys: List<Float>,
        val rules: List<Stroke>,
        /** Content strokes per cell, keyed row * cols + col. */
        val cells: Map<Int, List<Stroke>>,
        /** Content strokes outside the table (left on the page). */
        val outside: List<Stroke>,
        val color: Int,
    ) {
        val rows get() = ys.size - 1
        val cols get() = xs.size - 1
    }

    private class Seg(val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
        val len get() = hypot(x1 - x0, y1 - y0)
        val horizontal get() = abs(y1 - y0) <= abs(x1 - x0) * 0.33f   // within ~18°
        val vertical get() = abs(x1 - x0) <= abs(y1 - y0) * 0.33f
    }

    fun detect(strokes: List<Stroke>): Result? {
        val segsOf = HashMap<Long, List<Seg>>()
        val rules = strokes.filter { s ->
            val segs = simplify(s)
            val total = segs.sumOf { it.len.toDouble() }.toFloat()
            val axis = segs.filter { it.len >= 12f && (it.horizontal || it.vertical) }
            val ok = total >= 40f && axis.isNotEmpty() && axis.maxOf { it.len } >= 40f &&
                axis.sumOf { it.len.toDouble() } >= 0.85 * total
            if (ok) segsOf[s.id] = axis
            ok
        }
        if (rules.isEmpty()) return null
        val hs = rules.flatMap { segsOf[it.id]!! }.filter { it.horizontal && it.len >= 25f }
        val vs = rules.flatMap { segsOf[it.id]!! }.filter { it.vertical && it.len >= 25f }
        if (hs.isEmpty() && vs.isEmpty()) return null
        val left = min(vs.minOfOrNull { (it.x0 + it.x1) / 2 } ?: Float.MAX_VALUE, hs.minOfOrNull { min(it.x0, it.x1) } ?: Float.MAX_VALUE)
        val right = max(vs.maxOfOrNull { (it.x0 + it.x1) / 2 } ?: -Float.MAX_VALUE, hs.maxOfOrNull { max(it.x0, it.x1) } ?: -Float.MAX_VALUE)
        val top = min(hs.minOfOrNull { (it.y0 + it.y1) / 2 } ?: Float.MAX_VALUE, vs.minOfOrNull { min(it.y0, it.y1) } ?: Float.MAX_VALUE)
        val bottom = max(hs.maxOfOrNull { (it.y0 + it.y1) / 2 } ?: -Float.MAX_VALUE, vs.maxOfOrNull { max(it.y0, it.y1) } ?: -Float.MAX_VALUE)
        val w = right - left; val h = bottom - top
        if (w < 60f || h < 30f) return null

        // Edges: lines (possibly drawn in several pieces) covering a good part of the table, plus the border.
        val ys = edges(lines(hs.map { Triple((it.y0 + it.y1) / 2, min(it.x0, it.x1), max(it.x0, it.x1)) }, max(12f, 0.03f * h), 0.4f * w),
            top, bottom, max(12f, 0.03f * h), minGap = 20f)
        val xs = edges(lines(vs.map { Triple((it.x0 + it.x1) / 2, min(it.y0, it.y1), max(it.y0, it.y1)) }, max(12f, 0.03f * w), 0.4f * h),
            left, right, max(12f, 0.03f * w), minGap = 26f)
        val rowsN = ys.size - 1; val colsN = xs.size - 1
        if (rowsN < 1 || colsN < 1 || rowsN * colsN < 2) return null

        val cells = HashMap<Int, MutableList<Stroke>>()
        val outside = ArrayList<Stroke>()
        val ruleIds = rules.map { it.id }.toSet()
        for (s in strokes) {
            if (s.id in ruleIds) continue
            val (cx, cy) = centre(s)
            if (cx < left - 8f || cx > right + 8f || cy < top - 8f || cy > bottom + 8f) { outside += s; continue }
            val c = (xs.indexOfLast { it <= cx }).coerceIn(0, colsN - 1)
            val r = (ys.indexOfLast { it <= cy }).coerceIn(0, rowsN - 1)
            cells.getOrPut(r * colsN + c) { ArrayList() } += s
        }
        val color = rules.groupingBy { it.color }.eachCount().maxByOrNull { it.value }!!.key
        return Result(left, top, right, bottom, xs, ys, rules, cells, outside, color)
    }

    /**
     * Groups segments (position, from, to) at about the same position into one line and keeps the
     * lines whose pieces together cover at least [minCover]. Returns their positions.
     */
    private fun lines(segs: List<Triple<Float, Float, Float>>, tol: Float, minCover: Float): List<Float> {
        val out = ArrayList<Float>()
        var group = ArrayList<Triple<Float, Float, Float>>()
        fun flush() {
            if (group.isEmpty()) return
            var cover = 0f; var end = -Float.MAX_VALUE
            for ((_, a, b) in group.sortedBy { it.second }) {
                if (b <= end) continue
                cover += b - max(a, end); end = b
            }
            if (cover >= minCover) out += (group.sumOf { (it.first * (it.third - it.second)).toDouble() } /
                group.sumOf { (it.third - it.second).toDouble() }.coerceAtLeast(1e-3)).toFloat()
            group = ArrayList()
        }
        for (sg in segs.sortedBy { it.first }) {
            if (group.isNotEmpty() && sg.first - group.last().first > tol) flush()
            group += sg
        }
        flush()
        return out
    }

    /**
     * Builds a clean table from [r]: straight lines, and each cell's handwriting kept where it was
     * written. Ink only moves when it sticks out of its cell: then it is nudged in, and shrunk if it
     * is bigger than the cell. Moving it otherwise would part it from typed words (Type as I write)
     * in the same cell, which stay where they are.
     */
    fun build(r: Result, id: Long): com.notedrop.app.model.TableItem {
        val w = r.right - r.left; val h = r.bottom - r.top
        val ink = ArrayList<com.notedrop.app.model.CellInk>()
        for ((key, strokes) in r.cells) {
            val row = key / r.cols; val col = key % r.cols
            val cw = r.xs[col + 1] - r.xs[col]; val ch = r.ys[row + 1] - r.ys[row]
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var rr = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (s in strokes) for (i in 0 until s.pointCount) {
                l = min(l, s.points[i * 3]); rr = max(rr, s.points[i * 3]); t = min(t, s.points[i * 3 + 1]); b = max(b, s.points[i * 3 + 1])
            }
            val bw = max(rr - l, 1f); val bh = max(b - t, 1f)
            val pad = max(6f, min(cw, ch) * 0.1f)
            val k = minOf(1f, (cw - 2 * pad) / bw, (ch - 2 * pad) / bh).coerceAtLeast(0.2f)
            // where the ink already sits in the cell, kept inside the padding
            val ox = (l - r.xs[col]).coerceIn(min(pad, (cw - bw * k) / 2f), max(pad, cw - pad - bw * k))
            val oy = (t - r.ys[row]).coerceIn(min(pad, (ch - bh * k) / 2f), max(pad, ch - pad - bh * k))
            for (s in strokes) {
                val p = s.points.copyOf()
                for (i in 0 until s.pointCount) {
                    p[i * 3] = ox + (p[i * 3] - l) * k
                    p[i * 3 + 1] = oy + (p[i * 3 + 1] - t) * k
                }
                ink += com.notedrop.app.model.CellInk(row, col,
                    Stroke(s.id, s.ink, s.color, s.width * max(k, 0.6f), p))
            }
        }
        return com.notedrop.app.model.TableItem(
            id, r.left, r.top, w, h, r.xs.map { (it - r.left) / w }, r.ys.map { (it - r.top) / h },
            color = r.color, ink = ink,
        )
    }

    /** Sorted edge positions: [lo], clustered lines strictly inside, [hi]. */
    private fun edges(lines: List<Float>, lo: Float, hi: Float, tol: Float, minGap: Float): List<Float> {
        val inner = lines.filter { it > lo + tol && it < hi - tol }.sorted()
        val merged = ArrayList<Float>()
        var group = ArrayList<Float>()
        for (v in inner) {
            if (group.isNotEmpty() && v - group.last() > tol) { merged += group.average().toFloat(); group = ArrayList() }
            group += v
        }
        if (group.isNotEmpty()) merged += group.average().toFloat()
        val out = ArrayList<Float>().apply { add(lo) }
        for (v in merged) if (v - out.last() >= minGap) out += v
        if (hi - out.last() < minGap && out.size > 1) out.removeAt(out.size - 1)
        out += hi
        return out
    }

    private fun centre(s: Stroke): Pair<Float, Float> {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until s.pointCount) {
            val x = s.points[i * 3]; val y = s.points[i * 3 + 1]
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
        }
        return (l + r) / 2 to (t + b) / 2
    }

    /** Douglas-Peucker: the stroke as a few straight segments. */
    private fun simplify(s: Stroke): List<Seg> {
        val n = s.pointCount
        if (n < 2) return emptyList()
        val p = s.points
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until n) { l = min(l, p[i * 3]); r = max(r, p[i * 3]); t = min(t, p[i * 3 + 1]); b = max(b, p[i * 3 + 1]) }
        val eps = max(5f, 0.025f * hypot(r - l, b - t))
        val keep = BooleanArray(n).also { it[0] = true; it[n - 1] = true }
        val stack = ArrayDeque<Pair<Int, Int>>().apply { add(0 to n - 1) }
        while (stack.isNotEmpty()) {
            val (a, z) = stack.removeLast()
            if (z <= a + 1) continue
            val ax = p[a * 3]; val ay = p[a * 3 + 1]; val zx = p[z * 3]; val zy = p[z * 3 + 1]
            val len = hypot(zx - ax, zy - ay)
            var best = -1; var bestD = 0f
            for (i in a + 1 until z) {
                val d = if (len == 0f) hypot(p[i * 3] - ax, p[i * 3 + 1] - ay)
                else abs((zy - ay) * p[i * 3] - (zx - ax) * p[i * 3 + 1] + zx * ay - zy * ax) / len
                if (d > bestD) { bestD = d; best = i }
            }
            if (bestD > eps && best > 0) { keep[best] = true; stack.add(a to best); stack.add(best to z) }
        }
        val idx = (0 until n).filter { keep[it] }
        return (1 until idx.size).map { k ->
            Seg(p[idx[k - 1] * 3], p[idx[k - 1] * 3 + 1], p[idx[k] * 3], p[idx[k] * 3 + 1])
        }
    }

    @Suppress("unused") private fun angle(s: Seg) = atan2(s.y1 - s.y0, s.x1 - s.x0)
}
