package com.notedrop.app.editor

import com.notedrop.app.model.Ink
import com.notedrop.app.model.Stroke
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sin

class TableDetectorTest {
    private var id = 1L
    /** A hand-drawn polyline: points every 3 units with a little wobble. */
    private fun line(vararg v: Pair<Float, Float>): Stroke {
        val pts = ArrayList<Float>()
        for (k in 0 until v.size - 1) {
            val (ax, ay) = v[k]; val (bx, by) = v[k + 1]
            val n = (kotlin.math.hypot(bx - ax, by - ay) / 3f).toInt().coerceAtLeast(1)
            for (i in 0 until n) { val t = i / n.toFloat(); val wob = 1.5f * sin(i * 0.7f); pts += ax + (bx - ax) * t + wob * 0.3f; pts += ay + (by - ay) * t + wob; pts += 0.5f }
        }
        pts += v.last().first; pts += v.last().second; pts += 0.5f
        return Stroke(id++, Ink.PEN, 0xFF000000.toInt(), 3f, pts.toFloatArray())
    }
    /** A small scribble standing for a handwritten word around (x, y). */
    private fun word(x: Float, y: Float) = line(x - 20 to y, x - 10 to y - 12, x to y + 4, x + 10 to y - 12, x + 20 to y)

    @Test fun gridOfSeparateLines() {
        // 3 columns × 2 rows, 300 × 120, every line drawn separately
        val rules = listOf(
            line(100f to 100f, 400f to 102f), line(100f to 160f, 400f to 158f), line(101f to 220f, 399f to 221f),
            line(100f to 100f, 101f to 220f), line(200f to 99f, 198f to 221f), line(300f to 101f, 302f to 219f), line(400f to 100f, 399f to 220f),
        )
        val content = listOf(word(150f, 130f), word(350f, 190f))
        val r = TableDetector.detect(rules + content)
        assertNotNull(r); r!!
        assertEquals(2, r.rows); assertEquals(3, r.cols)
        assertEquals(1, r.cells[0 * 3 + 0]?.size); assertEquals(1, r.cells[1 * 3 + 2]?.size)
        assertEquals(7, r.rules.size)
    }

    @Test fun frameAsOneStrokePlusInnerLines() {
        val frame = line(100f to 100f, 500f to 100f, 500f to 300f, 100f to 300f, 100f to 100f)
        val inner = listOf(line(100f to 200f, 500f to 200f), line(300f to 100f, 300f to 300f))
        val r = TableDetector.detect(listOf(frame) + inner + word(200f, 150f))
        assertNotNull(r); r!!
        assertEquals(2, r.rows); assertEquals(2, r.cols)
        assertEquals(1, r.cells[0]?.size)
    }

    @Test fun handwritingAloneIsNotATable() {
        assertNull(TableDetector.detect(listOf(word(100f, 100f), word(160f, 100f), word(220f, 140f))))
    }

    @Test fun singleUnderlineIsNotATable() {
        assertNull(TableDetector.detect(listOf(line(100f to 100f, 400f to 101f), word(200f, 80f))))
    }

    @Test fun linesDrawnInPieces() {
        // a 2 × 2 table where the middle lines are each drawn as two halves
        val frame = line(100f to 100f, 500f to 100f, 500f to 300f, 100f to 300f, 100f to 100f)
        val pieces = listOf(line(100f to 200f, 290f to 202f), line(310f to 199f, 500f to 200f),
            line(300f to 100f, 301f to 190f), line(299f to 210f, 300f to 300f))
        val r = TableDetector.detect(listOf(frame) + pieces + word(200f, 150f))
        assertNotNull(r); r!!
        assertEquals(2, r.rows); assertEquals(2, r.cols)
    }

    @Test fun smallTable() {
        // 2 × 2, cells 50 × 36 units (about 10 × 7.5 mm)
        val rules = listOf(line(100f to 100f, 200f to 100f), line(100f to 136f, 200f to 136f), line(100f to 172f, 200f to 172f),
            line(100f to 100f, 100f to 172f), line(150f to 100f, 150f to 172f), line(200f to 100f, 200f to 172f))
        val r = TableDetector.detect(rules)
        assertNotNull(r); assertEquals(2, r!!.rows); assertEquals(2, r.cols)
    }

    @Test fun buildKeepsHandwritingInsideItsCell() {
        val rules = listOf(
            line(100f to 100f, 400f to 100f), line(100f to 160f, 400f to 160f), line(100f to 220f, 400f to 220f),
            line(100f to 100f, 100f to 220f), line(250f to 100f, 250f to 220f), line(400f to 100f, 400f to 220f),
        )
        // a word placed sloppily, partly over the cell's lower border
        val t = TableDetector.build(TableDetector.detect(rules + word(330f, 150f))!!, 1L)
        assertEquals(1, t.ink.map { it.row to it.col }.distinct().size)
        val k = t.ink.first(); assertEquals(0, k.row); assertEquals(1, k.col)
        val cw = t.w * (t.colEdges[2] - t.colEdges[1]); val ch = t.h * (t.rowEdges[1] - t.rowEdges[0])
        for (i in 0 until k.stroke.pointCount) {
            val x = k.stroke.points[i * 3]; val y = k.stroke.points[i * 3 + 1]
            assertTrue(x >= 0f && x <= cw && y >= 0f && y <= ch)
        }
    }

    @Test fun buildLeavesHandwritingWhereItWasWritten() {
        // Typed words stay put, so ink that fits its cell must not move, or the two drift apart.
        val rules = listOf(
            line(100f to 100f, 400f to 100f), line(100f to 200f, 400f to 200f), line(100f to 300f, 400f to 300f),
            line(100f to 100f, 100f to 300f), line(250f to 100f, 250f to 300f), line(400f to 100f, 400f to 300f),
        )
        val w = word(330f, 175f)  // low and to the right in cell (0, 1)
        val r = TableDetector.detect(rules + w)!!
        val t = TableDetector.build(r, 1L)
        val k = t.ink.single()
        val cellX = t.x + t.w * t.colEdges[k.col]; val cellY = t.y + t.h * t.rowEdges[k.row]
        for (i in 0 until k.stroke.pointCount) {
            assertEquals(w.points[i * 3], cellX + k.stroke.points[i * 3], 0.01f)
            assertEquals(w.points[i * 3 + 1], cellY + k.stroke.points[i * 3 + 1], 0.01f)
        }
    }
}
