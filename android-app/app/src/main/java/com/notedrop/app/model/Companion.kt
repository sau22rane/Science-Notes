package com.notedrop.app.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Markdown note NoteDrop writes next to each PDF in the Obsidian vault, so handwriting takes
 * part in Obsidian's search, tags, graph and backlinks:
 *  - properties with the notebook's tags;
 *  - chapters and subtopics as headings, each page as a link into the PDF plus a
 *    notedrop:// link that opens it in NoteDrop on the tablet;
 *  - links drawn in the notebook (to other notebooks, or to vault notes) as [[wikilinks]];
 *  - handwriting converted to LaTeX, as Markdown maths.
 * It is rewritten on every save, so edits made to it in Obsidian don't last.
 */
object Companion {
    /** Notebooks with more pages than this list only the pages that have something to show. */
    private const val LIST_ALL_UP_TO = 40

    fun tag(t: String): String? {
        val s = t.trim().replace(Regex("\\s+"), "-").replace(Regex("[^\\p{L}\\p{N}_/-]"), "").trim('-', '/')
        return s.takeIf { it.isNotEmpty() && !it.all(Char::isDigit) }
    }

    fun editLink(noteId: String, pageId: String? = null) =
        "notedrop://open?note=$noteId" + (pageId?.let { "&page=$it" } ?: "")

    /**
     * [pdfRel] is the PDF's path in the vault (e.g. "QM/Handwritten/QM.pdf"); [exportPathOf]
     * gives another notebook's PDF path, for links to it.
     */
    fun markdown(note: Note, pdfRel: String, bookOf: (String) -> Pair<Book, String?>? = { null },
                 exportPathOf: (String) -> String?): String = buildString {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US)
        val allTags = note.pages.flatMap { it.tags() }.mapNotNull(::tag).distinctBy { it.lowercase() }
        appendLine("---")
        appendLine("notedrop-id: ${note.id}")
        appendLine("created: ${day.format(Date(note.created))}")
        appendLine("modified: ${time.format(Date(note.modified))}")
        appendLine("pages: ${note.pages.size}")
        appendLine("tags:")
        appendLine("  - handwritten")
        allTags.forEach { appendLine("  - $it") }
        appendLine("---")
        appendLine()
        appendLine("> [!note] Handwritten in Science Notes")
        appendLine("> [[$pdfRel|Open the PDF]] · [Edit in Science Notes](${editLink(note.id)})")
        appendLine("> Science Notes rewrites this note when the notebook is saved: write your own notes elsewhere and link here.")
        appendLine()

        // Pages, under their chapters and subtopics.
        appendLine("## Pages")
        val listAll = note.pages.size <= LIST_ALL_UP_TO
        val outlineOf = sections(note)
        note.pages.forEachIndexed { i, p ->
            if (p.contents) return@forEachIndexed
            // Chapters, subtopics and titles starting on this page, as numbered headings (### = level 1).
            outlineOf.filter { it.page == i }.forEach { sec ->
                appendLine(); appendLine("#".repeat((sec.level + 2).coerceAtMost(6)) + " ${sec.number} ${sec.title}")
            }
            val links = p.figures.mapNotNull { it.link }
            val maths = note.latex.any { it.pageIndex == i }
            val interesting = p.texts.any { it.isHeadline() } || p.chapterTitle() != null || p.subtopicTitle() != null || p.tags().isNotEmpty() || p.bookmarked || links.isNotEmpty() || maths
            if (!listAll && !interesting) return@forEachIndexed
            val bits = ArrayList<String>()
            bits += "[[$pdfRel#page=${i + 1}|Page ${i + 1}]]"
            bits += "[edit](${editLink(note.id, p.id)})"
            if (p.bookmarked) bits += "🔖"
            p.tags().mapNotNull(::tag).distinct().takeIf { it.isNotEmpty() }?.let { bits += it.joinToString(" ") { t -> "#$t" } }
            appendLine("- " + bits.joinToString(" · "))
            if (links.isNotEmpty()) {
                val ls = links.mapNotNull { l -> linkText(l, note, pdfRel, exportPathOf) }
                if (ls.isNotEmpty()) appendLine("  - Links: " + ls.joinToString(", "))
            }
        }

        // Handwriting converted to LaTeX.
        val snippets = note.latex.sortedWith(compareBy({ it.pageIndex }, { it.created }))
        if (snippets.isNotEmpty()) {
            appendLine()
            appendLine("## Maths")
            // The ket macros the conversions use (MathJax keeps them for the rest of the note).
            appendLine("\$\$\\newcommand{\\ket}[1]{\\left|#1\\right\\rangle}\\newcommand{\\bra}[1]{\\left\\langle#1\\right|}\\newcommand{\\braket}[2]{\\left\\langle#1\\middle|#2\\right\\rangle}\$\$")
            snippets.groupBy { it.pageIndex }.forEach { (pi, list) ->
                appendLine()
                appendLine("### Page ${pi + 1}")
                appendLine("[[$pdfRel#page=${pi + 1}|See the handwriting]]")
                list.forEach { appendLine(); appendLine(latexToMarkdown(it.latex)) }
            }
        }

        // Notes pinned to books: each book page links into the book's PDF and back to the notes.
        val pins = note.pages.flatMapIndexed { i, p -> p.pins.map { i to it } }
        pins.groupBy { it.second.bookId }.forEach { (bookId, list) ->
            val (book, bookRel) = bookOf(bookId) ?: return@forEach
            appendLine()
            appendLine("## Notes on " + (if (bookRel != null) "[[$bookRel|${book.title}]]" else book.title))
            val chapters = book.chapters.sortedBy { it.page }
            var lastChapter: BookChapter? = null
            list.sortedWith(compareBy({ it.second.bookPage }, { it.first }, { it.second.top })).groupBy { it.second.bookPage }.forEach { (bp, refs) ->
                val ch = chapters.lastOrNull { it.page <= bp }
                if (ch != null && ch != lastChapter) { appendLine(); appendLine("### ${ch.title}"); lastChapter = ch }
                val where = if (bookRel != null) "[[$bookRel#page=${bp + 1}|p. ${bp + 1}]]" else "p. ${bp + 1}"
                val notes = refs.map { it.first }.distinct().joinToString(", ") { "[[$pdfRel#page=${it + 1}|notes p. ${it + 1}]]" }
                val passages = refs.count { it.second.rect != null }
                appendLine("- $where → $notes" + if (passages > 0) " · $passages highlighted passage${if (passages == 1) "" else "s"}" else "")
            }
            appendLine()
            appendLine("*Notes on ${list.map { it.second.bookPage }.distinct().size} of ${book.pageCount} pages.*")
        }

        val cards = note.cards.size
        if (cards > 0) { appendLine(); appendLine("*$cards flashcard${if (cards == 1) "" else "s"} in this notebook — review them in Science Notes.*") }
    }

    private fun linkText(l: LinkSpec, note: Note, pdfRel: String, exportPathOf: (String) -> String?): String? {
        val label = l.label.replace("|", "/").replace("]", ")")
        l.vaultPath?.let { return "[[${it.removeSuffix(".md")}|$label]]" }
        if (l.noteId == note.id) {
            val i = note.pages.indexOfFirst { it.id == l.pageId }
            return if (i >= 0) "[[$pdfRel#page=${i + 1}|$label]]" else null
        }
        val other = exportPathOf(l.noteId) ?: return null
        return "[[${other.removeSuffix(".pdf")}|$label]]"
    }

    /** Rough LaTeX body -> Markdown with maths, enough for Obsidian to show it well. */
    fun latexToMarkdown(tex: String): String {
        var s = tex.lines().filterNot { it.trim().startsWith("% keywords", ignoreCase = true) }.joinToString("\n")
        s = s.replace(Regex("""\\(sub)*section\*?\{([^}]*)\}""")) { "#### " + it.groupValues[2] }
        s = s.replace(Regex("""\\textbf\{([^}]*)\}"""), "**$1**").replace(Regex("""\\(emph|textit)\{([^}]*)\}"""), "*$2*")
        s = s.replace(Regex("""\\begin\{(itemize|enumerate)\}|\\end\{(itemize|enumerate)\}"""), "")
        s = s.replace(Regex("""^\s*\\item\s*""", RegexOption.MULTILINE), "- ")
        s = s.replace(Regex("""\\\[(.*?)\\\]""", RegexOption.DOT_MATCHES_ALL)) { "\n\$\$" + it.groupValues[1].trim() + "\$\$\n" }
        s = s.replace(Regex("""\\begin\{(align|equation|gather)\*?\}(.*?)\\end\{\1\*?\}""", RegexOption.DOT_MATCHES_ALL)) {
            val body = it.groupValues[2].trim()
            if (it.groupValues[1] == "equation") "\n\$\$$body\$\$\n" else "\n\$\$\\begin{aligned}$body\\end{aligned}\$\$\n"
        }
        return s.replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
