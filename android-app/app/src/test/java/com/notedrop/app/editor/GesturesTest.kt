package com.notedrop.app.editor

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*
import kotlin.random.Random

class GesturesTest {
    private val rnd = Random(7)

    /** Hand-drawn-ish stroke: points along a path with jitter. */
    private fun stroke(n: Int, jitter: Float = 2.5f, f: (Float) -> Pair<Float, Float>): FloatArray {
        val out = FloatArray(n * 3)
        for (i in 0 until n) {
            val (x, y) = f(i / (n - 1f))
            out[i * 3] = x + (rnd.nextFloat() - 0.5f) * 2 * jitter
            out[i * 3 + 1] = y + (rnd.nextFloat() - 0.5f) * 2 * jitter
            out[i * 3 + 2] = 0.5f
        }
        return out
    }
    private fun poly(vararg v: Pair<Float, Float>, n: Int = 120, jitter: Float = 2.5f) = stroke(n, jitter) { t ->
        val segs = v.size - 1; val s = min((t * segs).toInt(), segs - 1); val u = t * segs - s
        (v[s].first + (v[s + 1].first - v[s].first) * u) to (v[s].second + (v[s + 1].second - v[s].second) * u)
    }
    private fun shape(p: FloatArray) = ShapeRecognizer.recognize(p, p.size / 3)
    private fun bbox(p: FloatArray): Box {
        val xs = p.filterIndexed { i, _ -> i % 3 == 0 }; val ys = p.filterIndexed { i, _ -> i % 3 == 1 }
        return Box(xs.min(), ys.min(), xs.max(), ys.max())
    }
    /** Mean distance of shape points from centre / radius spread → is it a true circle? */
    private fun isCircle(p: FloatArray): Boolean {
        val b = bbox(p); val cx = (b.left + b.right) / 2; val cy = (b.top + b.bottom) / 2
        val r = (0 until p.size / 3).map { hypot(p[it * 3] - cx, p[it * 3 + 1] - cy) }
        return r.max() - r.min() < 1f
    }
    /** Count distinct corners in an output polyline by direction changes. */
    private fun corners(p: FloatArray): Int {
        var c = 0; var last = Double.NaN
        for (i in 1 until p.size / 3) {
            val a = atan2((p[i * 3 + 1] - p[i * 3 - 2]).toDouble(), (p[i * 3] - p[i * 3 - 3]).toDouble())
            if (!last.isNaN() && abs(((a - last + 3 * PI) % (2 * PI)) - PI) > 0.3) c++
            last = a
        }
        return c
    }

    @Test fun wobblyCircleBecomesPerfectCircle() {
        val p = stroke(150) { t -> val a = t * 2 * PI.toFloat() * 1.02f; 300 + 100 * (1 + 0.04f * sin(5 * a)) * cos(a) to 300 + 100 * sin(a) }
        val s = shape(p); assertNotNull(s); assertTrue("circle", isCircle(s!!))
    }
    @Test fun ellipseStaysEllipse() {
        val p = stroke(150) { t -> val a = t * 2 * PI.toFloat() * 1.02f; 300 + 160 * cos(a) to 300 + 80 * sin(a) }
        val s = shape(p)!!; val b = bbox(s)
        assertEquals(320f, b.width, 25f); assertEquals(160f, b.height, 20f); assertFalse(isCircle(s))
    }
    @Test fun squareBecomesAxisAlignedRectangle() {
        val p = poly(100f to 100f, 300f to 104f, 297f to 300f, 102f to 296f, 101f to 104f)
        val s = shape(p)!!; val b = bbox(s)
        // every output point sits on the bounding box edge
        for (i in 0 until s.size / 3) {
            val x = s[i * 3]; val y = s[i * 3 + 1]
            assertTrue(min(min(abs(x - b.left), abs(x - b.right)), min(abs(y - b.top), abs(y - b.bottom))) < 0.01f)
        }
    }
    @Test fun triangleKeepsThreeCorners() {
        val p = poly(100f to 300f, 200f to 100f, 300f to 300f, 104f to 297f)
        val s = shape(p)!!; assertEquals(3, corners(s) + 1) // closed loop: 2 direction changes inside + closing corner
    }
    @Test fun roughLineBecomesStraight() {
        val p = poly(100f to 100f, 400f to 260f, n = 60)
        val s = shape(p)!!
        val x0 = s[0]; val y0 = s[1]; val x1 = s[s.size - 3]; val y1 = s[s.size - 2]
        for (i in 0 until s.size / 3) {
            val cross = (x1 - x0) * (s[i * 3 + 1] - y0) - (y1 - y0) * (s[i * 3] - x0)
            assertTrue(abs(cross) / hypot(x1 - x0, y1 - y0) < 0.01f)
        }
    }
    @Test fun nearlyHorizontalLineSnapsFlat() {
        val s = shape(poly(100f to 200f, 500f to 215f, n = 60))!!
        assertEquals(s[1], s[s.size - 2], 0.01f)
    }
    @Test fun angleBecomesTwoSegmentPolyline() {
        val s = shape(poly(100f to 100f, 250f to 300f, 400f to 100f))!!
        assertEquals(1, corners(s))
    }
    @Test fun messyWritingIsNotAShape() {
        val p = stroke(200, 1f) { t -> 100 + 400 * t to 200 + 40 * sin(t * 37) * cos(t * 11) + 30 * sin(t * 90) }
        assertNull(shape(p))
    }

    // ---- scribble ----
    private fun zigzag(passes: Int, w: Float, h: Float) = stroke(passes * 12, 1.5f) { t ->
        val k = t * passes; val dir = if (k.toInt() % 2 == 0) k % 1 else 1 - k % 1
        200 + w * dir to 300 + h * t
    }
    @Test fun denseZigzagIsScribble() {
        val area = ScribbleDetector.scribbleArea(zigzag(10, 120f, 40f), 120)
        assertNotNull(area)
    }
    @Test fun twoBackAndForthsIsScribble() {
        assertNotNull(ScribbleDetector.scribbleArea(zigzag(4, 140f, 24f), 48))
    }
    @Test fun writingZigzagLetterIsNotScribble() {
        // a "W": four strokes, each short compared with the word, drifting right
        val p = poly(0f to 0f, 20f to 60f, 40f to 0f, 60f to 60f, 80f to 0f, n = 60)
        assertNull(ScribbleDetector.scribbleArea(p, 60))
    }
    @Test fun writingMmmIsNotScribble() {
        // three humps per "m", three m's: up-down strokes across a wide word
        val p = stroke(240, 1f) { t -> 100 + 300 * t to 300 - 60 * abs(sin(t * 9 * PI.toFloat())) }
        assertNull(ScribbleDetector.scribbleArea(p, 240))
    }
    @Test fun straightStrokeIsNotScribble() {
        assertNull(ScribbleDetector.scribbleArea(poly(0f to 0f, 300f to 10f, n = 60), 60))
    }
    @Test fun coversStrokeUnderScribble() {
        val area = Box(190f, 290f, 330f, 350f)
        val word = poly(200f to 310f, 320f to 330f, n = 30, jitter = 1f)
        val elsewhere = poly(600f to 310f, 700f to 330f, n = 30, jitter = 1f)
        assertTrue(ScribbleDetector.covers(area, word, 30))
        assertFalse(ScribbleDetector.covers(area, elsewhere, 30))
    }

    @Test fun angleBracketBecomesSymmetric() {
        // A wobbly ">" drawn top to bottom.
        val pts = ArrayList<Float>()
        for (i in 0..20) { pts += 100f + i * 1.6f; pts += 100f + i * 2f; pts += 0.5f }
        for (i in 1..20) { pts += 132f - i * 1.4f; pts += 140f + i * 2.1f; pts += 0.5f }
        val out = ShapeRecognizer.recognize(pts.toFloatArray(), pts.size / 3)
        assertNotNull(out); out!!
        val n = out.size / 3
        // Both ends at the same x, the tip halfway down.
        assertEquals(out[0], out[(n - 1) * 3], 0.01f)
        val tip = (0 until n).maxBy { out[it * 3] }
        assertEquals((out[1] + out[(n - 1) * 3 + 1]) / 2, out[tip * 3 + 1], 0.6f)
    }

    @Test fun eraserCatchesALongBarAnywhereAlongIt() {
        // A highlight from the Mac: one straight bar, a point at each end (x, y, pressure).
        val bar = floatArrayOf(100f, 400f, 0.5f, 800f, 400f, 0.5f)
        assertTrue(nearPolyline(bar, 2, 3, 450f, 405f, 12f))   // the middle
        assertTrue(nearPolyline(bar, 2, 3, 795f, 390f, 12f))   // near an end
        assertFalse(nearPolyline(bar, 2, 3, 450f, 430f, 12f))  // the line below
        assertFalse(nearPolyline(bar, 2, 3, 830f, 400f, 12f))  // past the end
        assertTrue(nearPolyline(floatArrayOf(10f, 10f, 0.5f), 1, 3, 15f, 10f, 6f)) // a dot
    }

    @Test fun palmsAreWideContactsOrFlaggedBySystem() {
        val palmPx = 100f // 16 mm on this imaginary screen
        assertFalse(PalmRules.isPalm(1, 55f, palmPx, false))   // fingertip
        assertTrue(PalmRules.isPalm(1, 140f, palmPx, false))   // side of the hand
        assertFalse(PalmRules.isPalm(1, 0f, palmPx, false))    // device reports no size: not enough to tell
        assertTrue(PalmRules.isPalm(1, 0f, palmPx, true))      // the system cancelled it as a palm
        assertTrue(PalmRules.isPalm(PalmRules.TOOL_TYPE_PALM, 0f, palmPx, false))
    }

    @Test fun fingersSoonAfterThePenAreTheWritingHand() {
        assertTrue(PalmRules.penRecent(10_500L, 10_000L))
        assertFalse(PalmRules.penRecent(11_200L, 10_000L))
        assertFalse(PalmRules.penRecent(5_000L, 0L)) // pen never used
    }

    @Test fun ruledLinesAreNotWriting() {
        assertTrue(LiveRules.isRuledLine(4f, 574f))    // a table's column line
        assertTrue(LiveRules.isRuledLine(778f, 6f))    // a row line
        assertTrue(LiveRules.isRuledLine(120f, 9f))    // underlining a heading
        assertFalse(LiveRules.isRuledLine(4f, 30f))    // an "l" or a "1"
        assertFalse(LiveRules.isRuledLine(180f, 40f))  // a long word
        assertFalse(LiveRules.isRuledLine(60f, 3f))    // a dash or a fraction bar
    }

    @Test fun strikeMustLieOverTheWords() {
        // one word, struck with a little overshoot
        assertTrue(LiveRules.strikeCovers(95f, 175f, listOf(100f to 170f)))
        // two neighbouring words struck together
        assertTrue(LiveRules.strikeCovers(95f, 260f, listOf(100f to 170f, 182f to 255f)))
        // a header row's line under the table: passes "Rule", "why", "Applies to" across 780 units
        assertFalse(LiveRules.strikeCovers(27f, 805f, listOf(80f to 125f, 420f to 455f, 720f to 800f)))
    }
}
