package com.notedrop.app.editor

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Pure geometry, no Android types, so it can be unit-tested on any JVM.
 * Point arrays are x, y, pressure triples (the editor's stroke format).
 */

data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
    fun inset(d: Float) = Box(left + d, top + d, right - d, bottom - d)
    fun overlapArea(o: Box): Float {
        val w = min(right, o.right) - max(left, o.left)
        val h = min(bottom, o.bottom) - max(top, o.top)
        return if (w > 0 && h > 0) w * h else 0f
    }
}

private class Pt(val x: Float, val y: Float)

private fun points(pts: FloatArray, n: Int) = List(n) { Pt(pts[it * 3], pts[it * 3 + 1]) }
private fun dist(a: Pt, b: Pt) = hypot(a.x - b.x, a.y - b.y)
private fun pathLength(p: List<Pt>) = (1 until p.size).sumOf { dist(p[it - 1], p[it]).toDouble() }.toFloat()
private fun bounds(p: List<Pt>) = Box(p.minOf { it.x }, p.minOf { it.y }, p.maxOf { it.x }, p.maxOf { it.y })

/** Whether (x, y) is within [r] of the stroke's line (points every [step] floats: x, y, …). */
fun nearPolyline(p: FloatArray, n: Int, step: Int, x: Float, y: Float, r: Float): Boolean {
    if (n <= 0) return false
    if (n == 1) return hypot(p[0] - x, p[1] - y) <= r
    for (i in 1 until n) {
        val ax = p[(i - 1) * step]; val ay = p[(i - 1) * step + 1]
        val dx = p[i * step] - ax; val dy = p[i * step + 1] - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0f) 0f else (((x - ax) * dx + (y - ay) * dy) / len2).coerceIn(0f, 1f)
        if (hypot(ax + t * dx - x, ay + t * dy - y) <= r) return true
    }
    return false
}

/**
 * Palm rejection rules, kept free of Android types so they can be tested. A touch is a palm when
 * the system says so (tool type palm, or a pointer it cancelled), or when its contact is far wider
 * than a fingertip. Fingers are also ignored for a while after the pen was near the screen,
 * because a hand resting while writing is the common case.
 */
object PalmRules {
    /** MotionEvent.TOOL_TYPE_PALM (5): some devices report the hand as its own tool type. */
    const val TOOL_TYPE_PALM = 5
    /** A fingertip's contact is about 7-11 mm across; a palm or the side of the hand is much wider. */
    const val PALM_MM = 16f
    /** Fingers this soon after the pen touched or hovered belong to the writing hand. */
    const val PEN_RECENT_MS = 1000L

    fun isPalm(toolType: Int, touchMajorPx: Float, palmPx: Float, systemCancelled: Boolean): Boolean =
        systemCancelled || toolType == TOOL_TYPE_PALM || (touchMajorPx > 0f && touchMajorPx >= palmPx)

    fun penRecent(now: Long, lastPen: Long): Boolean = lastPen > 0L && now - lastPen < PEN_RECENT_MS
}

object ShapeRecognizer {
    const val SHAPE_PRESSURE = 0.6f

    /** Returns the perfected shape as stroke points, or null if the stroke doesn't look like a shape. */
    fun recognize(pts: FloatArray, n: Int): FloatArray? {
        if (n < 4) return null
        val p = points(pts, n)
        val box = bounds(p)
        val diag = hypot(box.width, box.height)
        if (diag < 12f) return null
        val len = pathLength(p)
        val gap = dist(p.first(), p.last())
        val closed = len > 1.5f * diag && gap < 0.2f * len

        if (!closed) {
            if (gap / len > 0.94f) return line(p.first(), p.last())
            val v = rdp(p, max(4f, 0.06f * diag))
            return when {
                v.size == 2 -> line(v[0], v[1])
                v.size == 3 -> bracket(v[0], v[1], v[2]) ?: sample(v, closed = false)
                v.size <= 6 -> sample(v, closed = false)
                else -> null
            }
        }

        // Closed: an ellipse fitted to the bounding box, or a polygon from corner detection.
        val ellipseErr = ellipseError(p, box)
        val poly = closedCorners(p, diag)
        return when {
            ellipseErr < 0.075f -> ellipse(box)
            poly.size in 3..8 -> {
                if (poly.size == 4 && axisAligned(poly)) rect(bounds(poly)) else sample(poly, closed = true)
            }
            ellipseErr < 0.15f -> ellipse(box)
            else -> null
        }
    }

    private fun ellipseError(p: List<Pt>, b: Box): Float {
        val cx = (b.left + b.right) / 2; val cy = (b.top + b.bottom) / 2
        val rx = max(b.width / 2, 1f); val ry = max(b.height / 2, 1f)
        val r = p.map { hypot((it.x - cx) / rx, (it.y - cy) / ry) }
        val mean = r.average().toFloat()
        val sd = sqrt(r.sumOf { ((it - mean) * (it - mean)).toDouble() } / r.size).toFloat()
        return sd / mean
    }

    /** Corner detection on a closed loop: split at the point farthest from the start, simplify each half. */
    private fun closedCorners(p: List<Pt>, diag: Float): List<Pt> {
        val far = p.indices.maxBy { dist(p[0], p[it]) }
        val eps = max(4f, 0.06f * diag)
        val a = rdp(p.subList(0, far + 1), eps)
        val b = rdp(p.subList(far, p.size), eps)
        var v = (a.dropLast(1) + b.dropLast(1)).toMutableList() // last of b ≈ start
        // Merge corners that are very close, then drop nearly straight ones (including the seam at the start).
        var changed = true
        while (changed && v.size > 3) {
            changed = false
            for (i in v.indices) {
                val prev = v[(i - 1 + v.size) % v.size]; val cur = v[i]; val next = v[(i + 1) % v.size]
                if (dist(prev, cur) < 0.1f * diag || angleAt(prev, cur, next) > 155.0) {
                    v.removeAt(i); changed = true; break
                }
            }
        }
        return v
    }

    private fun angleAt(a: Pt, b: Pt, c: Pt): Double {
        val ux = a.x - b.x; val uy = a.y - b.y; val vx = c.x - b.x; val vy = c.y - b.y
        val d = hypot(ux, uy) * hypot(vx, vy)
        if (d == 0f) return 180.0
        return Math.toDegrees(acos(((ux * vx + uy * vy) / d).toDouble().coerceIn(-1.0, 1.0)))
    }

    private fun axisAligned(v: List<Pt>): Boolean = v.indices.all { i ->
        val a = v[i]; val b = v[(i + 1) % v.size]
        val deg = Math.toDegrees(atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())).let { abs(it) % 90.0 }
        deg < 12 || deg > 78
    }

    /** Ramer–Douglas–Peucker polyline simplification. */
    private fun rdp(p: List<Pt>, eps: Float): List<Pt> {
        if (p.size < 3) return p
        val a = p.first(); val b = p.last()
        var idx = -1; var dmax = 0f
        for (i in 1 until p.size - 1) {
            val d = segDist(p[i], a, b)
            if (d > dmax) { dmax = d; idx = i }
        }
        if (dmax <= eps) return listOf(a, b)
        return rdp(p.subList(0, idx + 1), eps).dropLast(1) + rdp(p.subList(idx, p.size), eps)
    }

    private fun segDist(q: Pt, a: Pt, b: Pt): Float {
        val dx = b.x - a.x; val dy = b.y - a.y
        val l2 = dx * dx + dy * dy
        val t = if (l2 == 0f) 0f else (((q.x - a.x) * dx + (q.y - a.y) * dy) / l2).coerceIn(0f, 1f)
        return hypot(q.x - (a.x + t * dx), q.y - (a.y + t * dy))
    }

    // ---- shape builders (dense points so the eraser and lasso keep working) ----

    private fun line(a: Pt, b: Pt): FloatArray {
        var ex = b.x; var ey = b.y
        val deg = Math.toDegrees(atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble()))
        val m = abs(deg) % 90.0
        if (m < 6 || m > 84) { // snap nearly horizontal/vertical lines
            if (abs(b.x - a.x) > abs(b.y - a.y)) ey = a.y else ex = a.x
        }
        return sample(listOf(a, Pt(ex, ey)), closed = false)
    }

    /**
     * Dirac angle brackets: a "<" or ">" (ends roughly above each other, the tip off to one side)
     * becomes a clean, symmetric ⟨ or ⟩ — the ket and bra sides of |ψ⟩ and ⟨φ|.
     */
    private fun bracket(a: Pt, tip: Pt, c: Pt): FloatArray? {
        val h = abs(c.y - a.y)
        if (h < 10f) return null
        val endX = (a.x + c.x) / 2
        val depth = tip.x - endX
        if (abs(a.x - c.x) > 0.35f * h || abs(depth) < 0.15f * h || abs(depth) > 0.9f * h) return null
        val lo = min(a.y, c.y); val hi = max(a.y, c.y)
        if (tip.y < lo + 0.2f * h || tip.y > hi - 0.2f * h) return null
        val mid = (a.y + c.y) / 2
        return sample(listOf(Pt(endX, a.y), Pt(tip.x, mid), Pt(endX, c.y)), closed = false)
    }

    private fun rect(b: Box) = sample(
        listOf(Pt(b.left, b.top), Pt(b.right, b.top), Pt(b.right, b.bottom), Pt(b.left, b.bottom)), closed = true,
    )

    private fun ellipse(b: Box): FloatArray {
        val cx = (b.left + b.right) / 2; val cy = (b.top + b.bottom) / 2
        var rx = b.width / 2; var ry = b.height / 2
        if (rx / max(ry, 1f) in 0.85f..1.18f) { val r = (rx + ry) / 2; rx = r; ry = r } // near-circle → circle
        val perimeter = (2 * PI * sqrt((rx * rx + ry * ry) / 2.0)).toFloat()
        val k = (perimeter / 4f).roundToInt().coerceIn(24, 720)
        val out = FloatArray((k + 1) * 3)
        for (i in 0..k) {
            val t = 2 * PI * i / k
            out[i * 3] = cx + rx * cos(t).toFloat(); out[i * 3 + 1] = cy + ry * sin(t).toFloat(); out[i * 3 + 2] = SHAPE_PRESSURE
        }
        return out
    }

    private fun sample(v: List<Pt>, closed: Boolean): FloatArray {
        val verts = if (closed) v + v.first() else v
        val out = ArrayList<Float>()
        for (i in 0 until verts.size - 1) {
            val a = verts[i]; val b = verts[i + 1]
            val steps = max(1, (dist(a, b) / 4f).roundToInt())
            for (s in 0 until steps) {
                val t = s.toFloat() / steps
                out += a.x + (b.x - a.x) * t; out += a.y + (b.y - a.y) * t; out += SHAPE_PRESSURE
            }
        }
        val last = verts.last()
        out += last.x; out += last.y; out += SHAPE_PRESSURE
        return out.toFloatArray()
    }
}

object ScribbleDetector {
    /**
     * A scribble is a long stroke packed into a small area with many sharp reversals.
     * Returns the area it covers, or null.
     */
    fun scribbleArea(pts: FloatArray, n: Int): Box? {
        if (n < 10) return null
        val p = points(pts, n)
        val box = bounds(p)
        val diag = hypot(box.width, box.height)
        if (diag < 16f) return null
        val length = pathLength(p)
        if (length < 3f * diag) return null
        // Resample so pen jitter doesn't count as direction changes.
        val step = max(3f, diag * 0.04f)
        val r = ArrayList<Pt>().apply { add(p[0]) }
        for (q in p) if (dist(r.last(), q) >= step) r += q
        if (r.size < 6) return null
        val turns = ArrayList<Pt>()
        for (i in 1 until r.size - 1) if (angleBetween(r[i - 1], r[i], r[i + 1]) < 60.0) turns += r[i]
        // Quick scribble: two back-and-forths (3 turns) whose passes sweep most of the area.
        // Handwriting like "mmm" also turns sharply, but each turn is only a letter apart.
        if (turns.size >= 3) {
            val passes = (1 until turns.size).map { dist(turns[it - 1], turns[it]) }
            if (passes.average() >= 0.5 * diag) return box
        }
        // Long dense scribble (e.g. up and down across a word).
        return if (length >= 4f * diag && turns.size >= 5) box else null
    }

    /** Interior angle at b; small angles mean the pen doubled back. */
    private fun angleBetween(a: Pt, b: Pt, c: Pt): Double {
        val ux = a.x - b.x; val uy = a.y - b.y; val vx = c.x - b.x; val vy = c.y - b.y
        val d = hypot(ux, uy) * hypot(vx, vy)
        if (d == 0f) return 180.0
        return Math.toDegrees(acos(((ux * vx + uy * vy) / d).toDouble().coerceIn(-1.0, 1.0)))
    }

    /** True when at least half of a stroke's points lie under the scribble. */
    fun covers(area: Box, pts: FloatArray, n: Int): Boolean {
        if (n == 0) return false
        val a = area.inset(-4f)
        var inside = 0
        for (i in 0 until n) if (a.contains(pts[i * 3], pts[i * 3 + 1])) inside++
        return inside * 2 >= n
    }

    /** True when the scribble covers at least [fraction] of a box (text or image). */
    fun covers(area: Box, item: Box, fraction: Float): Boolean {
        val itemArea = item.width * item.height
        return itemArea > 0 && area.overlapArea(item) >= fraction * itemArea
    }
}

/** Type as I write: telling ruled lines (tables, underlines) from writing and corrections. */
object LiveRules {
    /**
     * A long, straight line: a table rule or a line under a heading, not a letter. Words are at most
     * ~40 units tall, and even long ones aren't 90 units long while staying this thin.
     */
    fun isRuledLine(w: Float, h: Float): Boolean {
        val long = max(w, h); val thin = min(w, h)
        return long >= 90f && thin <= 0.12f * long
    }

    /**
     * Is a line from [x0] to [x1] a strike through the typed words spanning [words] (left, right)?
     * Most of the line must lie over those words: a table rule drawn across a row passes over a few
     * words but runs on through the gaps and empty cells between them.
     */
    fun strikeCovers(x0: Float, x1: Float, words: List<Pair<Float, Float>>): Boolean {
        val w = x1 - x0
        if (w <= 0f) return false
        var covered = 0f; var end = x0
        for ((a, b) in words.sortedBy { it.first }) {
            val l = max(a, end); val r = min(b, x1)
            if (r > l) { covered += r - l; end = r }
        }
        return covered >= 0.6f * w
    }
}
