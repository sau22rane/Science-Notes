package com.notedrop.app.editor

import com.notedrop.app.model.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Turns a hand-drawn quantum circuit into a clean one:
 * - long, nearly horizontal strokes are wires (pieces at the same height join into one wire);
 * - closed rectangles on a wire are gate boxes (spanning several wires if drawn that tall);
 * - small dots on a wire are controls, small circles are open controls, circles with a cross are ⊕ targets;
 * - nearly vertical strokes between wires are the lines joining controlled gates.
 * Gates in the same column are lined up. Everything else stays as handwriting: writing inside a
 * box is centred in it, and labels such as |0⟩ stay where they were written.
 */
object CircuitDetector {
    class Result(val figure: FigureItem, val consumed: Set<Long>, val wires: Int, val gates: Int)

    private class B(val l: Float, val t: Float, val r: Float, val b: Float) {
        val w get() = r - l; val h get() = b - t
        val cx get() = (l + r) / 2; val cy get() = (t + b) / 2
        fun contains(x: Float, y: Float, pad: Float = 0f) = x >= l - pad && x <= r + pad && y >= t - pad && y <= b + pad
    }

    private fun box(s: Stroke): B {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until s.pointCount) {
            val x = s.points[i * 3]; val y = s.points[i * 3 + 1]
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
        }
        return B(l, t, r, b)
    }

    private fun length(s: Stroke): Float {
        var d = 0f
        for (i in 1 until s.pointCount) d += hypot(s.points[i * 3] - s.points[i * 3 - 3], s.points[i * 3 + 1] - s.points[i * 3 - 2])
        return d
    }

    private fun closed(s: Stroke, bb: B): Boolean {
        val n = s.pointCount
        if (n < 6) return false
        val len = length(s)
        val gap = hypot(s.points[0] - s.points[(n - 1) * 3], s.points[1] - s.points[(n - 1) * 3 + 1])
        return len > 1.5f * hypot(bb.w, bb.h) && gap < 0.25f * len
    }

    /** Share of the stroke's points lying near its bounding box's edges (a rectangle is close to 1). */
    private fun rectangularity(s: Stroke, bb: B): Float {
        val tol = 0.14f * min(bb.w, bb.h) + 3f
        var near = 0
        for (i in 0 until s.pointCount) {
            val x = s.points[i * 3]; val y = s.points[i * 3 + 1]
            if (min(min(abs(x - bb.l), abs(x - bb.r)), min(abs(y - bb.t), abs(y - bb.b))) <= tol) near++
        }
        return near.toFloat() / s.pointCount
    }

    /** A rectangle reaches all four corners of its bounding box; a circle misses them all. */
    private fun hasCorners(s: Stroke, bb: B): Boolean {
        val tol = 0.1f * min(bb.w, bb.h) + 2f
        return listOf(bb.l to bb.t, bb.r to bb.t, bb.r to bb.b, bb.l to bb.b).all { (cx, cy) ->
            (0 until s.pointCount).any { hypot(s.points[it * 3] - cx, s.points[it * 3 + 1] - cy) <= tol }
        }
    }

    /** Spread of distances from the centre (a circle is close to 0). */
    private fun roundness(s: Stroke, bb: B): Float {
        val d = (0 until s.pointCount).map { hypot(s.points[it * 3] - bb.cx, s.points[it * 3 + 1] - bb.cy) }
        val mean = d.average().toFloat()
        if (mean <= 0f) return 1f
        val sd = sqrt(d.sumOf { ((it - mean) * (it - mean)).toDouble() } / d.size).toFloat()
        return sd / mean
    }

    fun detect(strokes: List<Stroke>, color: Int): Result? {
        if (strokes.isEmpty()) return null
        val boxes = strokes.associateWith { box(it) }
        val all = B(boxes.values.minOf { it.l }, boxes.values.minOf { it.t }, boxes.values.maxOf { it.r }, boxes.values.maxOf { it.b })
        val consumed = HashSet<Long>()

        // 1. Wires: nearly horizontal strokes, grouped by height.
        val segs = strokes.filter { s ->
            val b = boxes[s]!!
            b.w >= max(40f, all.w * 0.08f) && b.h <= max(14f, b.w * 0.12f) && !closed(s, b)
        }
        val groups = ArrayList<MutableList<Stroke>>()
        for (s in segs.sortedBy { boxes[it]!!.cy }) {
            val g = groups.lastOrNull()
            if (g != null && abs(boxes[s]!!.cy - g.map { boxes[it]!!.cy }.average().toFloat()) < 18f) g += s else groups += mutableListOf(s)
        }
        val wireGroups = groups.filter { g ->
            val span = g.maxOf { boxes[it]!!.r } - g.minOf { boxes[it]!!.l }
            span >= all.w * 0.35f || g.size >= 2
        }
        if (wireGroups.isEmpty()) return null
        val wires = wireGroups.map { g -> g.map { boxes[it]!!.cy }.average().toFloat() }.sorted()
        wireGroups.flatten().forEach { consumed += it.id }
        val x0 = wireGroups.flatten().minOf { boxes[it]!!.l }
        val x1 = wireGroups.flatten().maxOf { boxes[it]!!.r }
        val pitch = if (wires.size > 1) (1 until wires.size).minOf { wires[it] - wires[it - 1] } else 80f
        fun nearestWire(y: Float) = wires.minBy { abs(it - y) }
        fun onWire(y: Float, tol: Float = 0.3f * pitch + 6f) = abs(nearestWire(y) - y) <= tol

        val gates = ArrayList<Gate>()
        val gateInk = HashMap<Int, MutableList<Stroke>>() // gate index -> handwriting inside it
        val rest = strokes.filter { it.id !in consumed }

        // 2. Boxes and circles (closed strokes).
        for (s in rest) {
            val b = boxes[s]!!
            if (!closed(s, b) || b.w < 14f || b.h < 14f) continue
            val spanned = wires.filter { it >= b.t - 6f && it <= b.b + 6f }
            val rectish = rectangularity(s, b) > 0.8f && hasCorners(s, b)
            val round = !rectish && roundness(s, b) < 0.16f && b.w / b.h in 0.7f..1.4f
            if (round && b.w < 70f && onWire(b.cy)) {
                // Circle on a wire: ⊕ if there's a cross inside, open control if small.
                val cross = rest.filter { o -> o !== s && o.id !in consumed && boxes[o]!!.let { ob -> b.contains(ob.cx, ob.cy, 4f) && max(ob.w, ob.h) > 0.5f * b.w } }
                val y = nearestWire(b.cy)
                if (cross.isNotEmpty() || b.w >= 22f) {
                    gates += Gate(GateKind.TARGET, b.cx, y, w = max(26f, (b.w + b.h) / 2))
                    consumed += s.id; cross.forEach { consumed += it.id }
                } else {
                    gates += Gate(GateKind.OPEN_CONTROL, b.cx, y); consumed += s.id
                }
                continue
            }
            if (spanned.isNotEmpty() && rectish) {
                val top = spanned.first(); val bottom = spanned.last()
                val h = if (spanned.size == 1) b.h.coerceIn(40f, 80f) else (bottom - top) + max(40f, min(b.h - (bottom - top), 80f))
                gates += Gate(GateKind.BOX, b.cx, (top + bottom) / 2, w = max(40f, b.w), h = h)
                consumed += s.id
            }
        }

        // 3. Dots on wires: controls.
        for (s in strokes) {
            if (s.id in consumed) continue
            val b = boxes[s]!!
            if (max(b.w, b.h) <= 16f && onWire(b.cy, 12f) && gates.none { it.kind == GateKind.BOX && abs(it.x - b.cx) < it.w / 2 && abs(it.y - b.cy) < it.h / 2 }) {
                gates += Gate(GateKind.CONTROL, b.cx, nearestWire(b.cy)); consumed += s.id
            }
        }

        // 4. Vertical lines between wires.
        val connectors = ArrayList<Connector>()
        if (wires.size > 1) for (s in strokes) {
            if (s.id in consumed) continue
            val b = boxes[s]!!
            if (b.h >= 0.6f * pitch && b.w <= max(12f, b.h * 0.15f)) {
                val ws = wires.filter { it >= b.t - 0.35f * pitch && it <= b.b + 0.35f * pitch }
                if (ws.size >= 2) { connectors += Connector(b.cx, ws.first(), ws.last()); consumed += s.id }
            }
        }

        if (gates.isEmpty() && connectors.isEmpty() && wires.size < 2) return null

        // 5. Line gates up in columns.
        data class Col(var x: Float, val members: MutableList<Int> = ArrayList())
        val xs = gates.map { it.x } + connectors.map { it.x }
        val cols = ArrayList<Col>()
        xs.indices.sortedBy { xs[it] }.forEach { i ->
            val c = cols.lastOrNull()
            if (c != null && abs(xs[i] - c.x) < 22f) { c.members += i; c.x = c.members.map { xs[it] }.average().toFloat() }
            else cols += Col(xs[i], mutableListOf(i))
        }
        val colX = HashMap<Int, Float>()
        cols.forEach { c -> c.members.forEach { colX[it] = c.x } }
        val snappedGates = gates.mapIndexed { i, g -> g.copy(x = colX[i] ?: g.x) }
        val snappedConn = connectors.mapIndexed { i, k -> k.copy(x = colX[gates.size + i] ?: k.x) }
        // A connector should reach the controls/targets in its column even if drawn short.
        val finalConn = snappedConn.map { k ->
            val inCol = snappedGates.filter { abs(it.x - k.x) < 1f && it.kind != GateKind.BOX }
            if (inCol.isEmpty()) k else k.copy(y1 = min(k.y1, inCol.minOf { it.y }), y2 = max(k.y2, inCol.maxOf { it.y }))
        }.toMutableList()
        // Controls with a target or box in their column but no drawn line still get one.
        snappedGates.filter { it.kind == GateKind.CONTROL || it.kind == GateKind.OPEN_CONTROL }.groupBy { it.x }.forEach { (x, cs) ->
            if (finalConn.any { abs(it.x - x) < 1f }) return@forEach
            val others = snappedGates.filter { abs(it.x - x) < 1f && it.kind != GateKind.CONTROL && it.kind != GateKind.OPEN_CONTROL }
            if (others.isEmpty()) return@forEach
            val ys = cs.map { it.y } + others.map { it.y }
            finalConn += Connector(x, ys.min(), ys.max())
        }

        // 6. Handwriting: centred inside the box it's in, otherwise left where it was written.
        val ink = ArrayList<Stroke>()
        val leftover = strokes.filter { it.id !in consumed }
        val inBox = HashMap<Int, MutableList<Stroke>>()
        for (s in leftover) {
            val b = boxes[s]!!
            val gi = snappedGates.indexOfFirst { g -> g.kind == GateKind.BOX && abs(b.cx - g.x) <= g.w / 2 && abs(b.cy - g.y) <= g.h / 2 }
            if (gi >= 0) inBox.getOrPut(gi) { ArrayList() } += s else ink += s
        }
        for ((gi, list) in inBox) {
            val g = snappedGates[gi]
            val l = list.minOf { boxes[it]!!.l }; val r = list.maxOf { boxes[it]!!.r }
            val t = list.minOf { boxes[it]!!.t }; val b = list.maxOf { boxes[it]!!.b }
            // Shrink only if it doesn't fit, then centre it.
            val k = min(1f, min((g.w - 12f) / max(1f, r - l), (g.h - 10f) / max(1f, b - t)))
            val dx = g.x - (l + r) / 2 * k; val dy = g.y - (t + b) / 2 * k
            list.forEach { s -> ink += transform(s, k, dx, dy) }
            gateInk[gi] = list
        }
        leftover.forEach { consumed += it.id }

        // 7. Into the figure's own units (origin at its top-left).
        var l = x0; var t = wires.first(); var r = x1; var b = wires.last()
        snappedGates.forEach { g -> val hw = max(g.w / 2, 14f); val hh = max(g.h / 2, 14f); l = min(l, g.x - hw); r = max(r, g.x + hw); t = min(t, g.y - hh); b = max(b, g.y + hh) }
        ink.forEach { s -> val bb = box(s); l = min(l, bb.l); r = max(r, bb.r); t = min(t, bb.t); b = max(b, bb.b) }
        l -= 10f; t -= 10f; r += 10f; b += 10f
        val w = r - l; val h = b - t
        val spec = CircuitSpec(
            wires = wires.map { it - t }, x0 = x0 - l, x1 = x1 - l,
            gates = snappedGates.map { it.copy(x = it.x - l, y = it.y - t) },
            connectors = finalConn.map { Connector(it.x - l, it.y1 - t, it.y2 - t) },
        )
        val fig = FigureItem(
            newId(), l, t, w, h, FigureKind.CIRCUIT, w, h, color,
            circuit = spec, ink = ink.map { transform(it, 1f, -l, -t) },
        )
        return Result(fig, consumed, wires.size, snappedGates.size)
    }

    private fun transform(s: Stroke, k: Float, dx: Float, dy: Float): Stroke {
        val p = s.points.copyOf()
        for (i in 0 until s.pointCount) { p[i * 3] = p[i * 3] * k + dx; p[i * 3 + 1] = p[i * 3 + 1] * k + dy }
        return Stroke(newId(), s.ink, s.color, s.width * if (k < 1f) max(k, 0.6f) else 1f, p)
    }
}
