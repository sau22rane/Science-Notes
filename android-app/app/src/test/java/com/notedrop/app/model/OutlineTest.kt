package com.notedrop.app.model

import org.junit.Assert.assertEquals
import org.junit.Test

class OutlineTest {
    private fun t(id: Long, y: Float, s: String) = TextItem(id, 10f, y, 300f, s, 40f, 0, headline = true)

    @Test fun numbersChaptersSubtopicsAndHeadlines() {
        val h1 = t(1, 100f, "Rabi"); val h2 = t(2, 400f, "Ramsey"); val h3 = t(3, 50f, "Echo")
        val pages = listOf(
            Page("a", chapter = "Optics"),
            Page("b", subtopic = "Lenses", texts = listOf(h1, h2)),
            Page("c", texts = listOf(h3)),
            Page("d", chapter = "Ions", subtopic = "Traps"),
        )
        val note = Note("n", "N", "", 0L, 0L, pages)
        assertEquals(listOf("1 Optics"), outline(note, 0, null, 0).map { it.label })
        assertEquals(listOf("1 Optics", "1.1 Lenses", "1.1.2 Ramsey"), outline(note, 1, h2, 1).map { it.label })
        assertEquals(listOf("1 Optics", "1.1 Lenses", "1.1.3 Echo"), outline(note, 2, h3, 2).map { it.label })
        assertEquals(listOf("1 Optics", "1.1 Lenses", "1.1.2 Ramsey"), outline(note, 2, h2, 1).map { it.label })
        assertEquals(listOf("2 Ions", "2.1 Traps"), outline(note, 3, null, 3).map { it.label })
    }

    @Test fun headlinesWithoutChapters() {
        val h = t(1, 10f, "Intro")
        val note = Note("n", "N", "", 0L, 0L, listOf(Page("a", texts = listOf(h))))
        assertEquals(listOf("1 Intro"), outline(note, 0, h, 0).map { it.label })
    }

    @Test fun sectionsUnderAChapterAndAHeadline() {
        val h1 = t(1, 100f, "Rabi"); val h2 = t(2, 400f, "Ramsey")
        val note = Note("n", "N", "", 0L, 0L, listOf(Page("a", chapter = "Optics", subtopic = "Lenses", texts = listOf(h1, h2)), Page("b", chapter = "Ions")))
        val all = sections(note)
        assertEquals(listOf("1 Optics", "1.1 Lenses", "1.1.1 Rabi", "1.1.2 Ramsey"), sectionsUnder(note, all[0]).map { it.label })
        assertEquals(listOf("1.1 Lenses", "1.1.1 Rabi", "1.1.2 Ramsey"), sectionsUnder(note, all[3]).map { it.label })
        assertEquals(5, sectionsUnder(note, null).size)
    }

    @Test fun titleLevelsBuildTheOutline() {
        fun title(id: Long, y: Float, s: String, l: Int) = TextItem(id, 10f, y, 300f, s, 30f, 0, headline = true, level = l)
        val note = Note("n", "N", "", 0L, 0L, listOf(
            Page("c", contents = true),
            Page("a", texts = listOf(title(1, 10f, "Optics", 1), title(2, 100f, "Lenses", 2), title(3, 200f, "Thin lens", 3))),
            Page("b", texts = listOf(title(4, 10f, "Mirrors", 2), TextItem(5, 10f, 300f, 300f, "plain words here", 28f, 0, headline = false))),
        ))
        assertEquals(listOf("1 Optics", "1.1 Lenses", "1.1.1 Thin lens", "1.2 Mirrors"), sections(note).map { it.label })
        assertEquals("Optics", note.pages[1].chapterTitle()); assertEquals("Mirrors", note.pages[2].subtopicTitle())
        val thin = note.pages[1].texts[2]
        assertEquals(listOf("1 Optics", "1.1 Lenses", "1.1.1 Thin lens"), outline(note, 1, thin, 1).map { it.label })
        assertEquals(listOf("1 Optics", "1.2 Mirrors"), outline(note, 2, note.pages[2].texts[0], 2).map { it.label })
    }

    @Test fun numberSearchMatchesWholeNumbers() {
        assertEquals(true, searchMatches("1.2 Two-qubit gates", "1.2"))
        assertEquals(true, searchMatches("1.2.3 CNOT", "1.2"))
        assertEquals(false, searchMatches("1.1.2 Hadamard", "1.2"))
        assertEquals(true, searchMatches("1.1.2 Hadamard", "hada"))
    }
}
