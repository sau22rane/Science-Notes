package com.notedrop.app.latex

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.notedrop.app.model.Background
import com.notedrop.app.model.Exporter
import com.notedrop.app.model.Ink
import com.notedrop.app.model.LatexSnippet
import com.notedrop.app.model.Note
import com.notedrop.app.model.NoteStore
import com.notedrop.app.model.Page
import com.notedrop.app.model.TrainingData
import com.notedrop.app.model.newId
import com.notedrop.app.render.PageRenderer
import com.notedrop.app.render.PdfPages
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Converts every handwritten page of every note to LaTeX, as "Page → LaTeX" would one at a time:
 * the LaTeX is kept in the note (exported as its .tex next to the PDF), the page gets its maths
 * search terms, and each page becomes a training pair. Pages already converted are skipped, so a
 * stopped run picks up where it left off.
 */
object BatchLatex {
    data class Todo(val noteId: String, val title: String, val pages: List<Int>)

    /** Pages with pen or pencil ink and no LaTeX yet (contents pages left out). */
    fun pagesToConvert(note: Note): List<Int> {
        val done = note.latex.map { it.pageIndex }.toSet()
        return note.pages.indices.filter { i ->
            val p = note.pages[i]
            i !in done && !p.contents && p.strokes.any { it.ink != Ink.HIGHLIGHTER }
        }
    }

    fun plan(): List<Todo> = NoteStore.index.value.notes.mapNotNull { m ->
        runCatching { NoteStore.load(m.id) }.getOrNull()?.let { n ->
            pagesToConvert(n).takeIf { it.isNotEmpty() }?.let { Todo(n.id, n.title, it) }
        }
    }

    /** The page as the editor sends it: white, background included, longest side at most 1568 px. */
    fun render(page: Page, noteDir: File, pdf: PdfPages?): Bitmap {
        val k = min(1568f / max(page.width, page.height), 2f)
        val bmp = Bitmap.createBitmap((page.width * k).toInt().coerceAtLeast(1), (page.height * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        c.scale(k, k)
        val bg = if (page.background == Background.PDF && pdf != null) pdf.renderSync(page.pdfPage, 1600) else null
        PageRenderer.drawBackground(c, page, bg)
        PageRenderer.drawContent(c, page, noteDir)
        bg?.recycle()
        return bmp
    }

    /**
     * Runs the conversion; [progress] gets (pages done, pages in all, the note being converted).
     * Returns the pages converted; throws [LatexClient.LatexException] when Claude refuses (bad key,
     * no credit), after saving what was done.
     */
    suspend fun run(ctx: Context, apiKey: String, todo: List<Todo>, progress: (Int, Int, String) -> Unit): Int {
        val total = todo.sumOf { it.pages.size }
        var done = 0
        for (t in todo) {
            val note = runCatching { NoteStore.load(t.noteId) }.getOrNull() ?: continue
            val dir = NoteStore.dir(note.id)
            val pdf = note.pdfFile?.let { File(dir, it) }?.takeIf { it.exists() }?.let { PdfPages(it) }
            var changed = false
            try {
                for (i in pagesToConvert(note)) {
                    progress(done, total, t.title)
                    val page = note.pages[i]
                    val img = render(page, dir, pdf)
                    val tex = try {
                        LatexClient.convert(apiKey, img, "Transcribe this whole page of handwritten notes into LaTeX.")
                    } catch (e: Exception) {
                        img.recycle(); throw e
                    }
                    addMath(page, tex)
                    note.latex = note.latex + LatexSnippet(i, tex, System.currentTimeMillis())
                    note.modified = System.currentTimeMillis()
                    NoteStore.save(note) // after each page, so a stop loses nothing
                    changed = true
                    TrainingData.record(ctx, newId(), note.id, i, true, img, page.strokes, tex, tex, LatexClient.MODEL)
                    img.recycle()
                    done++
                }
            } finally {
                pdf?.close()
                if (changed) runCatching { Exporter.export(ctx, note) }
            }
        }
        progress(done, total, "")
        return done
    }

    /** The page's maths search terms from converted LaTeX (as the editor adds them). */
    fun addMath(p: Page, tex: String) {
        val (kw, words) = LatexClient.searchTerms(tex)
        p.mathTags = (p.mathTags + kw).distinctBy { it.lowercase() }.takeLast(3)
        p.mathText = (p.mathText + " " + words).trim().split(' ').distinct().joinToString(" ").take(1500)
    }
}
