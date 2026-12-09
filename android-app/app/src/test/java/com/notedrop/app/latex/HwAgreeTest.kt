package com.notedrop.app.latex

import org.junit.Assert.assertEquals
import org.junit.Test

/** The agreement between our reader and ML Kit, on cases from the handwriting log. */
class HwAgreeTest {
    init { HwSpeller.loadFrom(java.io.File("src/main/assets/hw/hw_spell.json").readText()) }
    private fun w(tex: String, x: Float, id: Long) = HwRecognizer.Word(tex, x, setOf(id), 0.5f, x + 10f)
    private fun typed(ours: List<HwRecognizer.Word>, ml: String) =
        HwRecognizer.agree(ours, ml).filter { it.typable }.map { it.text }

    @Test fun ourCapitals() {
        assertEquals(listOf("For"), typed(listOf(w("For", 0f, 1)), "for"))
        assertEquals(listOf("The", "equation"), typed(listOf(w("\$The", 0f, 1), w("equation", 20f, 2)), "The equation"))
        assertEquals(listOf("electron:"), typed(listOf(w("electron:", 0f, 1)), "electron:"))
    }

    @Test fun loneLettersStayInk() {
        assertEquals(emptyList<String>(), typed(listOf(w("\$C\$", 0f, 1)), "c"))
        assertEquals(emptyList<String>(), typed(listOf(w("f", 0f, 1)), "f"))
        assertEquals(listOf("with", "m"), HwRecognizer.agree(listOf(w("with", 0f, 1), w("m", 20f, 2)), "with m").map { it.text })
        assertEquals(listOf("with"), typed(listOf(w("with", 0f, 1), w("m", 20f, 2)), "with m"))
        assertEquals(listOf("a"), typed(listOf(w("a", 0f, 1)), "a"))
    }

    @Test fun flattenedSubscripts() {
        assertEquals(listOf("How"), typed(listOf(w("\$H_{ow}\$", 0f, 1)), "How"))
        assertEquals(listOf("Okay"), typed(listOf(w("\$O_{kay}\$", 0f, 1)), "Okay"))
        assertEquals(listOf("with"), typed(listOf(w("\$w_{ith}\$", 0f, 1)), "with"))
        assertEquals(emptyList<String>(), typed(listOf(w("\$H_{e|10}\$", 0f, 1)), "Hello"))
        assertEquals(emptyList<String>(), typed(listOf(w("\$x_{i}\$", 0f, 1)), "xi"))
        assertEquals(emptyList<String>(), typed(listOf(w("\$E_{kin}\$", 0f, 1)), "Ekin"))
    }

    @Test fun accents() {
        assertEquals(listOf("The", "schrodinger", "equation"),
            typed(listOf(w("The", 0f, 1), w("schrodinger", 20f, 2), w("equation", 40f, 3)), "The Schrödinger equation"))
    }

    @Test fun twoWordsReadAsOne() {
        val out = HwRecognizer.agree(listOf(w("are", 0f, 1), w("eigen", 20f, 2), w("functions", 40f, 3)), "are eigenfunctions")
        assertEquals(listOf("are", "eigenfunctions"), out.filter { it.typable }.map { it.text })
        assertEquals(setOf(2L, 3L), out[1].strokes)
        assertEquals(20f, out[1].x0); assertEquals(50f, out[1].x1)
    }

    @Test fun disagreementsUnchanged() {
        val out = HwRecognizer.agree(listOf(w("in", 0f, 1), w("the", 20f, 2), w("simple", 40f, 3), w("Harmonic", 60f, 4)), "in the simple Harmonie")
        assertEquals(listOf("in", "the", "simple"), out.filter { it.typable }.map { it.text })
        assertEquals(4, out.size)
        assertEquals(listOf("orbital"), HwRecognizer.agree(listOf(w("orbital", 0f, 1)), "arbital").map { it.text })
        assertEquals(emptyList<String>(), typed(listOf(w("orbital", 0f, 1)), "arbital"))
    }

    @Test fun brackets() {
        assertEquals(listOf("energy)"), typed(listOf(w("\$energy)", 0f, 1)), "energy"))
        assertEquals(listOf("(they"), typed(listOf(w("(they", 0f, 1)), "(they"))
        assertEquals(emptyList<String>(), typed(listOf(w("(m)", 0f, 1)), "(m)"))
    }

    @Test fun repeatedLetters() {
        assertEquals(emptyList<String>(), typed(listOf(w("SS", 0f, 1)), "SS"))
        assertEquals(listOf("NP"), typed(listOf(w("NP", 0f, 1)), "NP"))
    }
}
