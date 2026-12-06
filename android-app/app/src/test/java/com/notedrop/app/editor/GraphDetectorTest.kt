package com.notedrop.app.editor

import com.notedrop.app.model.FigureKind
import com.notedrop.app.model.Ink
import com.notedrop.app.model.Stroke
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class GraphDetectorTest {
    private var id = 1L
    private fun line(vararg v: Pair<Float, Float>, color: Int = 0xFF000000.toInt()): Stroke {
        val pts = ArrayList<Float>()
        for (k in 0 until v.size - 1) {
            val (ax, ay) = v[k]; val (bx, by) = v[k + 1]
            val n = (kotlin.math.hypot(bx - ax, by - ay) / 3f).toInt().coerceAtLeast(1)
            for (i in 0 until n) { val t = i / n.toFloat(); val wob = 1.2f * sin(i * 0.7f); pts += ax + (bx - ax) * t + wob * 0.3f; pts += ay + (by - ay) * t + wob; pts += 0.5f }
        }
        pts += v.last().first; pts += v.last().second; pts += 0.5f
        return Stroke(id++, Ink.PEN, color, 3f, pts.toFloatArray())
    }
    /** A wavy curve from x = a to b around height y. */
    private fun wave(a: Float, b: Float, y: Float, amp: Float, color: Int = 0xFFE0553D.toInt()) =
        line(*((0..60).map { i -> val x = a + (b - a) * i / 60f; x to y - amp * sin(i / 60f * 6.28f) }.toTypedArray()), color = color)

    @Test fun separateAxesAndOneCurve() {
        val xAxis = line(100f to 500f, 600f to 501f)
        val yAxis = line(100f to 502f, 101f to 150f)
        val arrow = line(590f to 492f, 602f to 500f, 590f to 509f)
        val curve = wave(110f, 580f, 350f, 100f)
        val label = line(630f to 530f, 645f to 550f)              // a handwritten "x" stroke near the axis
        val r = GraphDetector.detect(listOf(xAxis, yAxis, arrow, curve, label), 0xFF000000.toInt())!!
        assertEquals(1, r.curves)
        assertTrue(xAxis.id in r.consumed && yAxis.id in r.consumed && curve.id in r.consumed && arrow.id in r.consumed)
        assertFalse(label.id in r.consumed)
        val f = r.figure
        assertEquals(FigureKind.PLOT, f.kind)
        val spec = f.plot!!
        assertFalse(spec.numbers); assertFalse(spec.frame)
        val sk = spec.sketches.single()
        assertEquals(0xFFE0553D.toInt(), sk.color)
        // The curve's first point: 10 units right of the y axis, 150 above the x axis (unit = span / 10 = 50).
        assertEquals(0.2f, sk.points[0], 0.05f)
        assertEquals(3.0f, sk.points[1], 0.05f)
        // The plot area sits on the drawn axes: origin maps back to (100, 500) on the page.
        val left = f.x + com.notedrop.app.render.FigureRenderer.ML
        val bottom = f.y + f.h - com.notedrop.app.render.FigureRenderer.MB
        assertEquals(100f, left + (0f - spec.xMin) / (spec.xMax - spec.xMin) * (f.w - com.notedrop.app.render.FigureRenderer.ML - com.notedrop.app.render.FigureRenderer.MR), 1.5f)
        assertEquals(500f, bottom - (0f - spec.yMin) / (spec.yMax - spec.yMin) * (f.h - com.notedrop.app.render.FigureRenderer.MT - com.notedrop.app.render.FigureRenderer.MB), 1.5f)
    }

    @Test fun lShapedAxesAndCurveBelowTheXAxis() {
        val axes = line(120f to 100f, 120f to 400f, 520f to 400f)
        val curve = wave(130f, 500f, 400f, 120f)                     // dips below the x axis
        val r = GraphDetector.detect(listOf(axes, curve), 0)!!
        assertEquals(1, r.curves)
        val spec = r.figure.plot!!
        assertTrue(spec.yMin < -1.5f)                                // area grew to hold the dip
        assertTrue(spec.sketches.single().points.size > 40)
    }

    @Test fun noAxesNoGraph() {
        assertNull(GraphDetector.detect(listOf(wave(100f, 400f, 300f, 50f)), 0))
    }

    @Test fun strokesOverAGraphBecomeItsCurves() {
        val base = GraphDetector.detect(listOf(line(100f to 500f, 600f to 500f), line(100f to 500f, 100f to 150f)), 0)!!.figure
        val over = wave(120f, 560f, 300f, 80f)
        val outside = line(700f to 700f, 900f to 700f)
        val r = GraphDetector.addTo(base, listOf(over, outside))!!
        assertEquals(setOf(over.id), r.consumed)
        assertEquals(1, r.figure.plot!!.sketches.size)
        assertTrue(abs(r.figure.plot!!.sketches[0].points[0] - 0.4f) < 0.1f)
    }

    @Test fun lineDrawnOnThePreviewMapsToGraphUnits() {
        val spec = com.notedrop.app.model.PlotSpec(xMin = 0f, xMax = 10f, yMin = -1f, yMax = 1f)
        val ml = com.notedrop.app.render.FigureRenderer.ML; val mt = com.notedrop.app.render.FigureRenderer.MT
        val w = 600f; val h = 400f
        val aw = w - ml - com.notedrop.app.render.FigureRenderer.MR; val ah = h - mt - com.notedrop.app.render.FigureRenderer.MB
        // A straight line from the area's bottom-left corner to its top-right corner.
        val pts = (0..50).map { i -> (ml + aw * i / 50f) to (mt + ah - ah * i / 50f) }
        val sk = GraphDetector.sketchFromBase(spec, w, h, pts, 7)!!
        assertEquals(7, sk.color)
        assertEquals(0f, sk.points[0], 0.02f); assertEquals(-1f, sk.points[1], 0.02f)
        assertEquals(10f, sk.points[sk.points.size - 2], 0.05f); assertEquals(1f, sk.points.last(), 0.02f)
        assertNull(GraphDetector.sketchFromBase(spec, w, h, listOf(100f to 100f, 101f to 100f), 7))   // a tap, not a line
    }
}
