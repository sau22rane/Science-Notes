package com.notedrop.app.latex

import com.notedrop.app.model.Ink
import com.notedrop.app.model.Stroke
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Splits handwriting into lines the way the on-device model's training lines were cut
 * (tools/line_pairs.py split_rows + hsplit_row, tools/samsung_pairs.py attach_fragments):
 * horizontal bands at valleys of the ink-density profile, each band split at wide gaps, and small
 * pieces (denominators, superscripts, the tail of an integral) joined to the line they almost touch.
 * Coordinates are page units (1000 across). Strokes keep writing order inside each part.
 */
object HwLines {
    class Part(val strokes: List<Stroke>) {
        val x0 = strokes.minOf { s -> xs(s).min() }; val y0 = strokes.minOf { s -> ys(s).min() }
        val x1 = strokes.maxOf { s -> xs(s).max() }; val y1 = strokes.maxOf { s -> ys(s).max() }
    }

    /** Rows top to bottom; each row is its parts left to right. */
    fun split(all: List<Stroke>): List<List<Part>> {
        val strokes = all.filter { it.ink != Ink.HIGHLIGHTER && it.pointCount > 0 }
        if (strokes.isEmpty()) return emptyList()
        val order = strokes.withIndex().associate { it.value to it.index }
        val parts = rows(strokes).flatMap { hsplit(it, 70f) }
        val joined = attachFragments(parts).map { g -> Part(g.sortedBy { order[it] }) }
        // group parts back into rows: same band = vertically overlapping centre lines
        val sorted = joined.sortedWith(compareBy({ Math.round(it.y0 / 8f) }, { it.x0 }))
        val out = mutableListOf<MutableList<Part>>()
        for (p in sorted) {
            val row = out.lastOrNull()
            val cy = (p.y0 + p.y1) / 2
            if (row != null && row.any { cy in it.y0..it.y1 || (it.y0 + it.y1) / 2 in p.y0..p.y1 }) row += p else out += mutableListOf(p)
        }
        return out.map { r -> r.sortedBy { it.x0 } }
    }

    private fun xs(s: Stroke) = FloatArray(s.pointCount) { s.points[it * 3] }
    private fun ys(s: Stroke) = FloatArray(s.pointCount) { s.points[it * 3 + 1] }
    private fun bb(s: Stroke) = floatArrayOf(xs(s).min(), ys(s).min(), xs(s).max(), ys(s).max())
    private fun bb(g: List<Stroke>): FloatArray {
        val b = g.map { bb(it) }
        return floatArrayOf(b.minOf { it[0] }, b.minOf { it[1] }, b.maxOf { it[2] }, b.maxOf { it[3] })
    }

    /**
     * line_pairs.split_rows (sigma 3). The valley ratio is 0.45, not 0.3: a short line under a long one
     * (with descenders reaching down into the gap) otherwise merges into it. Pieces split off a line by
     * this are joined back by attachFragments.
     */
    private fun rows(strokes: List<Stroke>, sigma: Double = 3.0, ratio: Double = 0.45): List<List<Stroke>> {
        val y0 = strokes.minOf { bb(it)[1] }.toInt() - 10; val y1 = strokes.maxOf { bb(it)[3] }.toInt() + 10
        val prof = DoubleArray(y1 - y0 + 1)
        for (s in strokes) {
            val p = s.points
            var i = 0
            while (i < s.pointCount * 3 - 3) {
                val ya = p[i + 1]; val yb = p[i + 4]
                val len = hypot((p[i + 3] - p[i]).toDouble(), (yb - ya).toDouble())
                val a = min(ya, yb).toInt() - y0; val b = max(ya, yb).toInt() - y0
                if (a == b) prof[a] += len else for (k in a..b) prof[k] += len / (b - a + 1)
                i += 3
            }
        }
        val ker = DoubleArray(25) { exp(-0.5 * ((it - 12) / sigma).let { v -> v * v }) }.let { k -> val s = k.sum(); DoubleArray(25) { k[it] / s } }
        val sm = DoubleArray(prof.size) { i -> var v = 0.0; for (j in 0 until 25) { val q = i + j - 12; if (q in prof.indices) v += prof[q] * ker[24 - j] }; v }
        val mx = sm.max()
        val peaks = (1 until sm.size - 1).filter { sm[it] >= sm[it - 1] && sm[it] > sm[it + 1] && sm[it] > 0.05 * mx }
        val pk = mutableListOf<Int>()
        for (i in peaks) { if (pk.isNotEmpty() && i - pk.last() < 14) { if (sm[i] > sm[pk.last()]) pk[pk.size - 1] = i } else pk += i }
        val cuts = mutableListOf<Double>()
        var last = pk.firstOrNull() ?: 0
        for (i in pk.drop(1)) {
            var j = last; for (q in last..i) if (sm[q] < sm[j]) j = q
            if (sm[j] < ratio * min(sm[last], sm[i])) { cuts += (j + y0).toDouble(); last = i } else if (sm[i] > sm[last]) last = i
        }
        val bands = listOf(-1e9) + cuts + listOf(1e9)
        val rows = List(bands.size - 1) { mutableListOf<Stroke>() }
        for (s in strokes) {
            val b = bb(s); var best = 0; var bo = -1e9
            for (r in 0 until bands.size - 1) { val o = min(bands[r + 1], b[3].toDouble()) - max(bands[r], b[1].toDouble()); if (o > bo) { best = r; bo = o } }
            rows[best] += s
        }
        return rows.filter { it.isNotEmpty() }
    }

    private fun hsplit(row: List<Stroke>, xgap: Float): List<List<Stroke>> {
        val parts = mutableListOf<MutableList<Stroke>>(); var right = 0f
        for (s in row.sortedBy { bb(it)[0] }) {
            val b = bb(s)
            if (parts.isNotEmpty() && b[0] - right <= xgap) { parts.last() += s; right = max(right, b[2]) } else { parts += mutableListOf(s); right = b[2] }
        }
        return parts
    }

    private fun attachFragments(groups: List<List<Stroke>>, near: Float = 28f): List<List<Stroke>> {
        fun small(g: List<Stroke>): Boolean { val b = bb(g); val w = b[2] - b[0]; val h = b[3] - b[1]; val rule = h < 8 && w > 60; return !rule && ((h < 26 && w < 160) || w < 22) }
        fun dist(a: List<Stroke>, c: List<Stroke>): Float { val p = bb(a); val q = bb(c); return hypot(max(0f, max(p[0], q[0]) - min(p[2], q[2])), max(0f, max(p[1], q[1]) - min(p[3], q[3]))) }
        val gs = groups.map { it.toMutableList() }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            for (g in gs.sortedBy { it.size }) {
                if (!small(g)) continue
                val others = gs.filter { it !== g }
                if (others.isEmpty()) break
                val h = others.minWith(compareBy({ dist(g, it) }, { -it.size }))
                if (dist(g, h) <= near && !(small(h) && h.size < g.size)) { h += g; gs.remove(g); changed = true; break }
            }
        }
        return gs
    }
}
