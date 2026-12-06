package com.notedrop.app.model

import org.junit.Assert.*
import org.junit.Test

class PinsTest {
    private fun stroke(y0: Float, y1: Float) = Stroke(newId(), Ink.PEN, 0, 2.5f, floatArrayOf(100f, y0, 0.5f, 300f, y1, 0.5f))

    @Test fun writingNearABlockJoinsIt() {
        var pins = Pins.add(emptyList(), "b", 4, 100f, 140f)
        pins = Pins.add(pins, "b", 4, 170f, 200f)            // the next line, same book page
        assertEquals(1, pins.size)
        assertEquals(100f, pins[0].top); assertEquals(200f, pins[0].bottom)
    }

    @Test fun anotherBookPageStartsANewBlock() {
        var pins = Pins.add(emptyList(), "b", 4, 100f, 140f)
        pins = Pins.add(pins, "b", 5, 170f, 200f)
        assertEquals(listOf(4, 5), pins.map { it.bookPage })
    }

    @Test fun farAwayStartsANewBlockOnTheSamePage() {
        var pins = Pins.add(emptyList(), "b", 4, 100f, 140f)
        pins = Pins.add(pins, "b", 4, 600f, 640f)
        assertEquals(2, pins.size)
    }

    @Test fun writingInsideAnotherPagesBlockStaysWithIt() {
        var pins = Pins.add(emptyList(), "b", 4, 100f, 400f)
        pins = Pins.add(pins, "b", 9, 200f, 230f)            // a correction inside the p.5 block
        assertEquals(1, pins.size); assertEquals(4, pins[0].bookPage)
    }

    @Test fun aPassageBlockKeepsItsHighlightWhenJoined() {
        val passage = BookPin(1, "b", 4, 300f, 360f, listOf(0.1f, 0.2f, 0.9f, 0.3f))
        val pins = Pins.add(listOf(passage), "b", 4, 310f, 350f)
        assertEquals(1, pins.size); assertNotNull(pins[0].rect)
    }

    @Test fun emptyPageBlocksArePrunedButPassagesStay() {
        val page = Page("p", strokes = listOf(stroke(110f, 130f)))
        val pins = listOf(
            BookPin(1, "b", 1, 100f, 200f),                      // shrinks to its writing
            BookPin(2, "b", 2, 500f, 560f),                      // its writing was erased
            BookPin(3, "b", 3, 700f, 760f, listOf(0f, 0f, 1f, 0.1f)), // a passage still waiting for notes
        )
        val out = Pins.prune(pins, Pins.bands(page))
        assertEquals(listOf(1L, 3L), out.map { it.id })
        assertEquals(110f, out[0].top); assertEquals(130f, out[0].bottom)
    }

    @Test fun byBookPageIndexesEveryNotePage() {
        val n = Note("n", "t", "", 0, 0, listOf(
            Page("a", pins = listOf(BookPin(1, "b", 3, 0f, 10f), BookPin(2, "x", 3, 20f, 30f))),
            Page("c", pins = listOf(BookPin(3, "b", 3, 0f, 10f), BookPin(4, "b", 7, 50f, 60f))),
        ))
        val idx = Pins.byBookPage(n, "b")
        assertEquals(setOf(3, 7), idx.keys)
        assertEquals(listOf(0, 1), idx[3]!!.map { it.pageIndex })
    }

    @Test fun obsidianNoteLinksBookPagesToNotes() {
        val n = Note("n", "Foot notes", "", 0, 0, listOf(
            Page("a", pins = listOf(BookPin(1, "b", 41, 0f, 10f, listOf(0f, 0f, 1f, 0.2f)))),
            Page("c", pins = listOf(BookPin(2, "b", 41, 0f, 10f), BookPin(3, "b", 99, 50f, 60f))),
        ))
        val book = Book("b", "Foot – Atomic Physics", "", 0, 400, "n", chapters = listOf(BookChapter(90, "Fine structure")))
        val md = Companion.markdown(n, "QM/Handwritten/Foot notes.pdf", bookOf = { if (it == "b") book to "QM/Books/Foot.pdf" else null }) { null }
        assertTrue(md.contains("## Notes on [[QM/Books/Foot.pdf|Foot – Atomic Physics]]"))
        assertTrue(md.contains("- [[QM/Books/Foot.pdf#page=42|p. 42]] → [[QM/Handwritten/Foot notes.pdf#page=1|notes p. 1]], [[QM/Handwritten/Foot notes.pdf#page=2|notes p. 2]] · 1 highlighted passage"))
        assertTrue(md.contains("### Fine structure"))
        assertTrue(md.contains("Notes on 2 of 400 pages"))
    }

    @Test fun aHighlightAlongALineBecomesStraight() {
        val wobbly = floatArrayOf(100f, 502f, 0.5f, 200f, 497f, 0.6f, 300f, 503f, 0.4f, 400f, 500f, 0.5f)
        val s = BookStore.straightenHighlight(wobbly)
        assertEquals(6, s.size)
        assertEquals(100f, s[0]); assertEquals(400f, s[3])
        assertEquals(s[1], s[4]); assertTrue(s[1] in 497f..503f)
        // A circle or a short dab stays as drawn.
        val loop = floatArrayOf(100f, 100f, 0.5f, 150f, 60f, 0.5f, 200f, 100f, 0.5f, 150f, 140f, 0.5f)
        assertArrayEquals(loop, BookStore.straightenHighlight(loop), 0f)
    }
}
