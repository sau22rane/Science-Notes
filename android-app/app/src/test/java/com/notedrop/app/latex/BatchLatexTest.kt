package com.notedrop.app.latex

import com.notedrop.app.model.Ink
import com.notedrop.app.model.LatexSnippet
import com.notedrop.app.model.Note
import com.notedrop.app.model.Page
import com.notedrop.app.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Test

class BatchLatexTest {
    private fun page(vararg ink: Ink) = Page(id = "p", strokes = ink.mapIndexed { i, k -> Stroke(i.toLong(), k, 0, 2f, floatArrayOf(0f, 0f, 1f, 9f, 9f, 1f)) })

    @Test fun onlyHandwrittenPagesNotYetConverted() {
        val n = Note("n", "t", created = 0, modified = 0,
            pages = listOf(page(Ink.PEN), page(), page(Ink.HIGHLIGHTER), page(Ink.PENCIL), page(Ink.PEN)))
        n.latex = listOf(LatexSnippet(4, "x", 0))
        assertEquals(listOf(0, 3), BatchLatex.pagesToConvert(n))
    }
}
