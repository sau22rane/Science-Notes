package com.notedrop.app.editor

import com.notedrop.app.model.GateKind
import com.notedrop.app.model.Ink
import com.notedrop.app.model.Stroke
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class CircuitDetectorTest {
    private var id = 1L
    private fun line(vararg v: Pair<Float, Float>): Stroke {
        val pts = ArrayList<Float>()
        for (k in 0 until v.size - 1) {
            val (ax, ay) = v[k]; val (bx, by) = v[k + 1]
            val n = (kotlin.math.hypot(bx - ax, by - ay) / 3f).toInt().coerceAtLeast(1)
            for (i in 0 until n) { val t = i / n.toFloat(); val wob = 1.2f * sin(i * 0.7f); pts += ax + (bx - ax) * t + wob * 0.3f; pts += ay + (by - ay) * t + wob; pts += 0.5f }
        }
        pts += v.last().first; pts += v.last().second; pts += 0.5f
        return Stroke(id++, Ink.PEN, 0xFF000000.toInt(), 3f, pts.toFloatArray())
    }
    private fun circle(cx: Float, cy: Float, r: Float): Stroke {
        val pts = ArrayList<Float>()
        for (i in 0..40) { val a = 2 * Math.PI * i / 40; pts += cx + r * cos(a).toFloat(); pts += cy + r * sin(a).toFloat(); pts += 0.5f }
        return Stroke(id++, Ink.PEN, 0xFF000000.toInt(), 3f, pts.toFloatArray())
    }
    private fun dot(x: Float, y: Float) = line(x - 4 to y - 3, x + 4 to y + 3, x - 3 to y + 4, x + 3 to y - 4)
    private fun box(l: Float, t: Float, r: Float, b: Float) = line(l to t, r to t, r to b, l to b, l to t + 2)
    private fun letterH(cx: Float, cy: Float) = listOf(line(cx - 8 to cy - 12, cx - 8 to cy + 12), line(cx + 8 to cy - 12, cx + 8 to cy + 12), line(cx - 8 to cy, cx + 8 to cy))

    @Test fun bellCircuit() {
        // Two wires; H on qubit 0; CNOT 0 -> 1. Wires drawn in pieces around the gates.
        val strokes = listOf(
            line(100f to 200f, 180f to 201f), line(220f to 200f, 500f to 199f),     // wire 0, broken by the H box
            line(100f to 300f, 500f to 302f),                                       // wire 1
            box(180f, 175f, 222f, 226f),                                            // H box
            dot(330f, 201f), circle(332f, 300f, 15f), line(332f to 285f, 333f to 315f), line(317f to 300f, 347f to 301f), // control, ⊕
            line(331f to 203f, 332f to 286f),                                       // vertical line
        ) + letterH(201f, 200f)
        val r = CircuitDetector.detect(strokes, 0xFF000000.toInt())
        assertNotNull(r); r!!
        assertEquals(2, r.wires)
        val g = r.figure.circuit!!.gates
        assertEquals(1, g.count { it.kind == GateKind.BOX })
        assertEquals(1, g.count { it.kind == GateKind.CONTROL })
        assertEquals(1, g.count { it.kind == GateKind.TARGET })
        val ctrl = g.first { it.kind == GateKind.CONTROL }; val tgt = g.first { it.kind == GateKind.TARGET }
        assertEquals(ctrl.x, tgt.x, 0.01f) // lined up in one column
        assertEquals(1, r.figure.circuit!!.connectors.size)
        assertEquals(3, r.figure.ink.size) // the H, centred in its box
        val boxG = g.first { it.kind == GateKind.BOX }
        val inkMidX = r.figure.ink.flatMap { s -> (0 until s.pointCount).map { s.points[it * 3] } }.let { (it.min() + it.max()) / 2 }
        assertEquals(boxG.x, inkMidX, 2f)
    }

    @Test fun noWiresNoCircuit() {
        assertNull(CircuitDetector.detect(letterH(100f, 100f), 0))
    }
}
