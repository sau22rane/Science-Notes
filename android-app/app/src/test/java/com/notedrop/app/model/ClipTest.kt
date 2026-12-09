package com.notedrop.app.model

import org.junit.Assert.*
import org.junit.Test

class ClipTest {
    private var next = 100L
    private fun stroke(vararg xy: Float) = Stroke(1L, Ink.PEN, 0, 2f, FloatArray(xy.size / 2 * 3) { i -> if (i % 3 == 2) 0.5f else xy[i / 3 * 2 + i % 3] })

    @Test fun pasteMovesHandwritingAndTypedWordsTogether() {
        val word = TextItem(5L, 10f, 20f, 80f, "photon", 27.5f, 0, font = "hand", ink = listOf(stroke(12f, 30f, 60f, 32f)))
        val c = PageContent(listOf(stroke(0f, 0f, 40f, 10f)), emptyList(), listOf(word), emptyList())
        val p = Clip.placed(c, 1f, 300f, 500f) { next++ }
        // the handwriting
        assertEquals(300f, p.strokes[0].points[0], 0f); assertEquals(500f, p.strokes[0].points[1], 0f)
        assertEquals(340f, p.strokes[0].points[3], 0f); assertEquals(510f, p.strokes[0].points[4], 0f)
        // the typed word, and the ink it replaced, moved by the same amount
        val t = p.texts.single()
        assertEquals(310f, t.x, 0f); assertEquals(520f, t.y, 0f)
        val ink = t.ink!!.single()
        assertEquals(312f, ink.points[0], 0f); assertEquals(530f, ink.points[1], 0f)
        // new ids, so pasting twice doesn't make two items with one id
        assertTrue(p.strokes[0].id >= 100L && t.id >= 100L && ink.id >= 100L)
        assertNotEquals(t.id, ink.id)
    }

    @Test fun pasteScaled() {
        val c = PageContent(listOf(stroke(10f, 10f, 20f, 30f)), emptyList(), emptyList(), emptyList())
        val s = Clip.placed(c, 0.5f, 100f, 0f) { next++ }.strokes.single()
        assertEquals(105f, s.points[0], 0f); assertEquals(15f, s.points[4], 0f)
        assertEquals(1f, s.width, 0f)
    }
}
