package com.notedrop.app.model

import org.junit.Assert.*
import org.junit.Test

class CompanionTest {
    private fun note(): Note {
        val p1 = Page("p1", chapter = "Optics", typedTags = listOf("Bell state"))
        val p2 = Page("p2", subtopic = "Lenses", bookmarked = true,
            figures = listOf(FigureItem(1, 0f, 0f, 10f, 10f, FigureKind.LINK, 10f, 10f, 0,
                link = LinkSpec("", "", "Week 3", vaultPath = "QM/Week 3.md")),
                FigureItem(2, 0f, 0f, 10f, 10f, FigureKind.LINK, 10f, 10f, 0, link = LinkSpec("n1", "p1", "Start"))))
        return Note("n1", "QM", "QM", 0L, 0L, listOf(p1, p2),
            latex = listOf(LatexSnippet(1, "\\subsection*{Bell}\nThe state \\[ \\ket{\\Phi^+} = \\frac{1}{\\sqrt2}(\\ket{00}+\\ket{11}) \\]\n% keywords: Bell state", 0L)))
    }

    @Test fun companionHasTagsPagesLinksAndMaths() {
        val md = Companion.markdown(note(), "QM/Handwritten/QM.pdf") { null }
        assertTrue(md.contains("  - Bell-state"))
        assertTrue(md.contains("### 1 Optics")); assertTrue(md.contains("#### 1.1 Lenses"))
        assertTrue(md.contains("[[QM/Handwritten/QM.pdf#page=2|Page 2]]"))
        assertTrue(md.contains("[edit](notedrop://open?note=n1&page=p2)"))
        assertTrue(md.contains("[[QM/Week 3|Week 3]]"))
        assertTrue(md.contains("[[QM/Handwritten/QM.pdf#page=1|Start]]"))
        assertTrue(md.contains("\$\$\\ket{\\Phi^+}"))
        assertFalse(md.contains("% keywords"))
    }

    @Test fun tagsAreObsidianSafe() {
        assertEquals("Lamb-Dicke-regime", Companion.tag("Lamb-Dicke regime"))
        assertEquals("Bell-state", Companion.tag(" Bell  state! "))
        assertNull(Companion.tag("2026"))
    }
}
