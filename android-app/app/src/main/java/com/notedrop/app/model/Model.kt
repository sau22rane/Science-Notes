package com.notedrop.app.model

import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicLong

/*
 * Coordinates: every page is 1000 units wide; height follows the paper (A4 = 1414) or the
 * imported PDF page's aspect ratio. Everything on a page is stored in these page units.
 */

const val PAGE_WIDTH = 1000f
const val A4_HEIGHT = 1414f

private val idCounter = AtomicLong(System.currentTimeMillis() shl 8)
fun newId(): Long = idCounter.incrementAndGet()

@Serializable
enum class Background { PLAIN, LINED, GRID, DOTTED, ENGINEERING, PDF,
    /** Lined, with a narrow column on the right for justifying each step. */
    DERIVATION,
    /** Faint horizontal wires for drawing quantum circuits. */
    CIRCUIT }

/** Page units: 1000 across an A4 page, so 1 unit ≈ 0.21 mm. */
const val MM_PER_UNIT = 0.21f

/** Default ruling spacing for new pages: 26 units ≈ 5.5 mm, for every template. */
@Suppress("UNUSED_PARAMETER")
fun defaultSpacing(bg: Background) = 26f

/** What a page saved with spacing 0 has always been drawn with; kept so old pages don't shift. */
fun legacySpacing(bg: Background) = when (bg) {
    Background.LINED -> 34f
    else -> 24f
}

/**
 * Shrinks a stroke's points without a visible change: drops points closer than [minDist] page
 * units (≈0.08 mm) to the last one kept unless the pressure changed, and rounds the numbers so
 * the saved note is much smaller. The first and last points are always kept.
 *
 * Decided on the rounded numbers that are saved, so compacting compacted points changes nothing:
 * a note that's opened and saved without an edit stays exactly as it was (no rewrite, no new PDF).
 */
fun compactPoints(pts: FloatArray, n: Int, minDist: Float = 0.4f): FloatArray {
    if (n <= 2) return FloatArray(n * 3) { round(pts[it], if (it % 3 == 2) 1000f else 10f) }
    val out = FloatArray(n * 3)
    var m = 0
    fun keep(x: Float, y: Float, p: Float) { out[m++] = x; out[m++] = y; out[m++] = p }
    var lx = round(pts[0], 10f); var ly = round(pts[1], 10f); var lp = round(pts[2], 1000f)
    keep(lx, ly, lp)
    val d2 = minDist * minDist - 1e-4f // a hair less, so exactly minDist on the 0.1 grid counts as far enough
    for (i in 1 until n - 1) {
        val x = round(pts[i * 3], 10f); val y = round(pts[i * 3 + 1], 10f); val p = round(pts[i * 3 + 2], 1000f)
        val dx = x - lx; val dy = y - ly
        if (dx * dx + dy * dy >= d2 || kotlin.math.abs(p - lp) > 0.05f) { keep(x, y, p); lx = x; ly = y; lp = p }
    }
    keep(round(pts[(n - 1) * 3], 10f), round(pts[(n - 1) * 3 + 1], 10f), round(pts[(n - 1) * 3 + 2], 1000f))
    return out.copyOf(m)
}

private fun round(v: Float, k: Float) = kotlin.math.round(v * k) / k

@Serializable
enum class Ink { PEN, PENCIL, HIGHLIGHTER }

/** One pen or highlighter stroke. [points] is x, y, pressure triples in page units. */
@Serializable
class Stroke(
    val id: Long,
    val ink: Ink,
    val color: Int,
    val width: Float,
    val points: FloatArray,
) {
    val pointCount get() = points.size / 3
    fun withColor(c: Int) = Stroke(newId(), ink, c, width, points)
    /** Same stroke with compacted points (see [compactPoints]); `this` when nothing would change. */
    fun compacted(): Stroke {
        val c = compactPoints(points, pointCount)
        return if (c.size == points.size && c.contentEquals(points)) this else Stroke(id, ink, color, width, c)
    }
}

@Serializable
data class ImageItem(val id: Long, val file: String, val x: Float, val y: Float, val w: Float, val h: Float)

@Serializable
data class TextItem(
    val id: Long, val x: Float, val y: Float, val width: Float,
    val text: String, val size: Float, val color: Int,
    /** A headline (shown in the status line and outline). Null: decided by [isHeadline]. */
    val headline: Boolean? = null,
    /** A title: 1 = chapter, 2 = subtopic, 3 = sub-subtopic / category, 4 = below that. */
    val level: Int? = null,
    /** A title's outline number ("1.2"), shown in front of it; kept up to date by the editor. */
    val number: String? = null,
    /** "hand": shown in the handwriting font (text that replaced your handwriting); null: the normal font. */
    val font: String? = null,
    /** For text that replaced handwriting: the strokes it replaced (striking the text out brings them back). */
    val ink: List<Stroke>? = null,
) {
    /** Typed titles, and older headlines (marked, or a single short line). */
    fun isHeadline() = level != null || (headline ?: (!text.contains('\n') && text.trim().length in 1..80))
    /** The outline level: a title's own, or 3 for an older headline; null for body text. */
    fun outlineLevel(): Int? = level ?: if (isHeadline()) 3 else null
    fun firstLine() = text.trim().lineSequence().firstOrNull().orEmpty()
}

/** Font sizes of the title levels (page units). */
val TITLE_SIZES = mapOf(1 to 34f, 2 to 29f, 3 to 25f, 4 to 22f)

/** Title numbers from the outline, by text id (titles only, not older headlines). */
fun titleNumbers(note: Note): Map<Long, String> =
    sections(note).mapNotNull { s -> s.textId?.let { id -> id to s.number } }.toMap()

/** A sticky note on a page: coloured square with typed text (you can also write on it with the pen). */
@Serializable
data class Sticky(
    val id: Long, val x: Float, val y: Float, val w: Float, val h: Float,
    val text: String, val color: Int, val textSize: Float = 24f,
)

/**
 * A clean table (converted from a hand-drawn one). Column and row edges are fractions (0..1) of
 * the table's width and height, so moving or resizing the table keeps its shape.
 */
@Serializable
data class TableItem(
    val id: Long, val x: Float, val y: Float, val w: Float, val h: Float,
    val colEdges: List<Float>, val rowEdges: List<Float>,
    /** rows × columns of typed cell text (unused by tables made from drawings). */
    val cells: List<List<String>> = emptyList(),
    val color: Int,
    val header: Boolean = false,
    /** Handwriting kept in the cells; each stroke's points are relative to its cell's top-left corner. */
    val ink: List<CellInk> = emptyList(),
) {
    val cols get() = colEdges.size - 1
    val rows get() = rowEdges.size - 1
}

@Serializable
data class CellInk(val row: Int, val col: Int, val stroke: Stroke)

/**
 * A drawn figure: Bloch sphere, plot, bar chart, quantum circuit, matrix or page link.
 * Everything inside is laid out in its own units (0..baseW × 0..baseH) and scaled to w × h, so
 * moving or resizing it keeps its shape.
 */
@Serializable
data class FigureItem(
    val id: Long, val x: Float, val y: Float, val w: Float, val h: Float,
    val kind: FigureKind,
    val baseW: Float, val baseH: Float,
    val color: Int,
    val bloch: List<BlochVector> = emptyList(),
    val plot: PlotSpec? = null,
    val bars: List<BarSpec> = emptyList(),
    val circuit: CircuitSpec? = null,
    val matrix: MatrixSpec? = null,
    val link: LinkSpec? = null,
    /** The contents page's entries (kind CONTENTS). */
    val toc: List<TocEntry> = emptyList(),
    /** Handwriting kept inside the figure (circuit gate labels), in the figure's own units. */
    val ink: List<Stroke> = emptyList(),
    /** What was typed to make it (a state, amplitudes...), shown again when editing. */
    val source: String = "",
    val title: String = "",
)

@Serializable
enum class FigureKind { BLOCH, PLOT, BARS, CIRCUIT, MATRIX, LINK, CONTENTS }

/** One line of the contents page; [page] counts from 1, [y] is where the title sits on it. */
@Serializable
data class TocEntry(val level: Int, val number: String, val title: String, val page: Int, val pageId: String, val y: Float)

/** A state on the Bloch sphere: polar angle θ from |0⟩ and azimuth φ, in radians. */
@Serializable
data class BlochVector(val label: String, val theta: Float, val phi: Float, val color: Int)

@Serializable
enum class PlotStyle { AXES, POLAR, COMPLEX }

@Serializable
data class PlotSpec(
    val style: PlotStyle = PlotStyle.AXES,
    val xMin: Float = -1f, val xMax: Float = 1f, val yMin: Float = -1f, val yMax: Float = 1f,
    val xLabel: String = "x", val yLabel: String = "y",
    val grid: Boolean = true,
    /** Functions of x (or θ in polar), one per curve, e.g. "sin(x/2)^2". */
    val functions: List<String> = emptyList(),
    /** Curves drawn by hand (no equation), smoothed; see [Sketch]. */
    val sketches: List<Sketch> = emptyList(),
    /** Numbers on the axes. Off for hand-drawn graphs, whose scale means nothing. */
    val numbers: Boolean = true,
    /** A frame around the plot area; without it the axes are drawn as arrows (sketch style). */
    val frame: Boolean = true,
)

/** A curve drawn by hand on a graph: x, y pairs in the graph's own units, in the pen's colour. */
@Serializable
data class Sketch(val points: List<Float>, val color: Int)

@Serializable
data class BarSpec(val label: String, val value: Float)

/** A quantum circuit: horizontal wires and the gates on them, in the figure's units. */
@Serializable
data class CircuitSpec(
    val wires: List<Float>,          // y of each wire
    val x0: Float, val x1: Float,    // where the wires start and end
    val gates: List<Gate> = emptyList(),
    val connectors: List<Connector> = emptyList(),
)

@Serializable
enum class GateKind { BOX, CONTROL, OPEN_CONTROL, TARGET, METER, SWAP }

/** A gate centred at (x, y); boxes are w × h. */
@Serializable
data class Gate(val kind: GateKind, val x: Float, val y: Float, val w: Float = 0f, val h: Float = 0f)

/** A vertical line joining gates on different wires (CNOT, controlled gates). */
@Serializable
data class Connector(val x: Float, val y1: Float, val y2: Float)

/** Entries of a matrix, typed (e.g. "1", "−i", "e^{iπ/4}"), with an optional prefix such as "H = 1/√2". */
@Serializable
data class MatrixSpec(val prefix: String = "", val rows: List<List<String>>, val suffix: String = "")

/**
 * A link to a page of this or another note (page by id, so it survives reordering), or, with
 * [vaultPath], to a note in the Obsidian vault (path relative to the vault, e.g. "QM/Week 3.md").
 */
@Serializable
data class LinkSpec(val noteId: String, val pageId: String, val label: String, val vaultPath: String? = null)

/** A flashcard: the front and back are regions of one page (page units), reviewed with spaced repetition. */
@Serializable
data class Card(
    val id: Long, val pageId: String,
    val front: List<Float>, val back: List<Float>,
    val due: Long = 0L, val interval: Float = 0f, val ease: Float = 2.5f, val reps: Int = 0,
    val created: Long = System.currentTimeMillis(),
)

val STICKY_COLORS = listOf(0xFFFFE57F, 0xFFFFAB91, 0xFFA5D6A7, 0xFF90CAF9, 0xFFCE93D8).map { it.toInt() }

/** Everything drawn on a page; immutable lists, so a reference is a cheap snapshot for undo. */
data class PageContent(
    val strokes: List<Stroke>, val images: List<ImageItem>, val texts: List<TextItem>, val stickies: List<Sticky>,
    val tagStrokes: List<Stroke> = emptyList(),
    val tables: List<TableItem> = emptyList(),
    val figures: List<FigureItem> = emptyList(),
    /** The page's book pins (null: leave them as they are), so undo puts a pin back with its writing. */
    val pins: List<BookPin>? = null,
)

/** Width of the tag strip on the right of a page, in page units (≈27 mm). */
const val TAG_STRIP_W = 130f

@Serializable
class Page(
    val id: String,
    val width: Float = PAGE_WIDTH,
    val height: Float = A4_HEIGHT,
    var background: Background = Background.PLAIN,
    /** Ruling spacing in page units; 0 means the template's default. */
    var spacing: Float = 0f,
    /** Page index inside the note's imported PDF, when background == PDF. */
    val pdfPage: Int = -1,
    var strokes: List<Stroke> = emptyList(),
    var images: List<ImageItem> = emptyList(),
    var texts: List<TextItem> = emptyList(),
    var stickies: List<Sticky> = emptyList(),
    var tables: List<TableItem> = emptyList(),
    var figures: List<FigureItem> = emptyList(),
    /** The optional contents page at the start of a notebook (kept up to date by the app). */
    var contents: Boolean = false,
    var bookmarked: Boolean = false,
    /** Non-null when a chapter starts at this page; it runs until the next chapter start. */
    var chapter: String? = null,
    /** Collapsed chapters hide their pages in the editor (only meaningful on a chapter's first page). */
    var chapterCollapsed: Boolean = false,
    /** Non-null when a subtopic starts at this page; it runs until the next subtopic or chapter. */
    var subtopic: String? = null,
    /** Handwriting in the tag strip (right edge). Not part of the page itself or its PDF. */
    var tagStrokes: List<Stroke> = emptyList(),
    /** Words read from [tagStrokes] on the tablet, one per handwritten line. */
    var handTags: List<String> = emptyList(),
    /** Recognised words the user removed (e.g. misread). */
    var hiddenTags: List<String> = emptyList(),
    /** Tags typed in the Tags dialog. */
    var typedTags: List<String> = emptyList(),
    /** At most 3 keywords Claude suggested, only when asked. */
    var aiTags: List<String> = emptyList(),
    /** Concepts named by handwriting -> LaTeX on this page (searchable, at most a few). */
    var mathTags: List<String> = emptyList(),
    /** Words from the page's converted LaTeX (\ket{\psi} -> "ket psi"), searchable but not shown. */
    var mathText: String = "",
    /** Blocks of this page pinned to places in books (see [BookPin]). */
    var pins: List<BookPin> = emptyList(),
) {
    fun content() = PageContent(strokes, images, texts, stickies, tagStrokes, tables, figures, pins)
    fun set(c: PageContent) { strokes = c.strokes; images = c.images; texts = c.texts; stickies = c.stickies; tagStrokes = c.tagStrokes; tables = c.tables; figures = c.figures; c.pins?.let { pins = it } }
    /** All of this page's search words. */
    /** The chapter starting on this page: set from the sidebar, or the page's first Title 1. */
    fun chapterTitle(): String? = chapter ?: texts.filter { it.level == 1 }.minByOrNull { it.y }?.firstLine()?.ifBlank { null }
    /** The subtopic starting on this page: set from the sidebar, or the page's first Title 2. */
    fun subtopicTitle(): String? = subtopic ?: texts.filter { it.level == 2 }.minByOrNull { it.y }?.firstLine()?.ifBlank { null }
    fun tags(): List<String> = (handTags.filter { it !in hiddenTags } + typedTags + aiTags + mathTags).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val isEmpty get() = strokes.isEmpty() && images.isEmpty() && texts.isEmpty() && stickies.isEmpty() && tables.isEmpty() && figures.isEmpty()
}

@Serializable
data class LatexSnippet(val pageIndex: Int, val latex: String, val created: Long)

@Serializable
class Note(
    val id: String,
    var title: String,
    var folder: String = "",
    val created: Long,
    var modified: Long,
    var pages: List<Page>,
    /** File name (inside the note's folder) of an imported PDF used as page backgrounds. */
    var pdfFile: String? = null,
    var latex: List<LatexSnippet> = emptyList(),
    /** Id of the page last written on; the note reopens there. */
    var lastEditedPage: String? = null,
    /** Where the last export was written, relative to the export root (e.g. "Notes/QC/Lecture 1.pdf"). */
    var exportPath: String? = null,
    var cards: List<Card> = emptyList(),
    /** Where an imported paper came from, e.g. "arXiv:2101.01234". */
    var source: String? = null,
    /** The book this notebook was made for, if any (its notes open next to it). */
    var bookId: String? = null,
)

/** Lightweight listing entry kept in the index so the library never loads full notes. */
@Serializable
data class NoteMeta(
    val id: String,
    val title: String,
    val folder: String,
    val created: Long,
    val modified: Long,
    val pageCount: Int,
    /** Copy of Note.exportPath, so launch can check exports without loading every note. */
    val exportPath: String? = null,
    /** Searchable pages (tags, chapter, bookmark), so the library can search without loading notes. */
    val pages: List<PageKey> = emptyList(),
    /** When each flashcard in the note is next due, so the library can count due cards. */
    val cardsDue: List<Long> = emptyList(),
)

@Serializable
data class PageKey(val index: Int, val tags: List<String> = emptyList(), val chapter: String? = null, val bookmarked: Boolean = false,
                   val subtopic: String? = null, val math: String = "",
                   /** Titles on the page with their numbers, e.g. "1.2 Mirrors". */
                   val titles: List<String> = emptyList())

/** One entry of a notebook's outline: a chapter (level 1), subtopic (2) or typed headline (3), numbered like "1.2.3". */
data class Section(val level: Int, val number: String, val title: String, val page: Int, val y: Float, val textId: Long? = null) {
    val label get() = "$number $title".trim()
}

/**
 * The whole outline, in reading order: chapters and subtopics set on pages (levels 1 and 2) and
 * typed titles (their level; older headlines count as level 3). Numbered like "1.2.3"; a level
 * the notebook skips is left out of the number. The contents page itself is not part of it.
 */
fun sections(note: Note): List<Section> {
    val out = ArrayList<Section>()
    val n = IntArray(8)
    note.pages.forEachIndexed { i, p ->
        if (p.contents) return@forEachIndexed
        val items = ArrayList<Section>()
        p.chapter?.let { items += Section(1, "", it, i, -2f) }
        p.subtopic?.let { items += Section(2, "", it, i, -1f) }
        p.texts.forEach { t ->
            val l = t.outlineLevel() ?: return@forEach
            val title = t.firstLine().ifBlank { return@forEach }
            // A title repeating the page's chapter/subtopic name isn't a second entry.
            if ((l == 1 && title.equals(p.chapter, true)) || (l == 2 && title.equals(p.subtopic, true))) return@forEach
            items += Section(l.coerceIn(1, 6), "", title, i, t.y, t.id)
        }
        items.sortBy { it.y }
        for (sec in items) {
            n[sec.level]++
            for (k in sec.level + 1 until n.size) n[k] = 0
            out += sec.copy(number = (1..sec.level).map { n[it] }.filter { it > 0 }.joinToString("."))
        }
    }
    return out
}

/**
 * Where you are: the section you're in ([headline] on [headlinePage], or the last one starting
 * before page [page]) and the sections it sits under, outermost first.
 */
fun outline(note: Note, page: Int, headline: TextItem?, headlinePage: Int): List<Section> {
    val all = sections(note)
    val idx = if (headline != null) all.indexOfFirst { it.textId == headline.id && it.page == headlinePage }
        else all.indexOfLast { it.page < page || (it.page == page && it.textId == null) }
    if (idx < 0) return emptyList()
    val chain = arrayListOf(all[idx])
    var lvl = all[idx].level
    for (k in idx - 1 downTo 0) if (all[k].level < lvl) { chain += all[k]; lvl = all[k].level }
    return chain.reversed()
}

/** The sections to offer when [s] is tapped: it and everything under it; for one with nothing under it, its neighbours. */
fun sectionsUnder(note: Note, s: Section?): List<Section> {
    val all = sections(note)
    if (s == null) return all
    val start = all.indexOfFirst { it.level == s.level && it.page == s.page && it.number == s.number }
    if (start < 0) return all
    var end = start + 1
    while (end < all.size && all[end].level > s.level) end++
    if (end > start + 1) return all.subList(start, end)
    // Nothing under it: the parent's sections.
    val parent = (start - 1 downTo 0).firstOrNull { all[it].level < s.level } ?: return all
    var pe = parent + 1
    while (pe < all.size && all[pe].level > all[parent].level) pe++
    return all.subList(parent, pe)
}

/**
 * Search matching: a word like "1.2" matches only a whole title number (1.2, and 1.2.x under it,
 * not 1.1.2); any other word matches anywhere in [field], ignoring case.
 */
fun searchMatches(field: String, word: String): Boolean =
    if (word.matches(Regex("\\d+(\\.\\d+)*"))) Regex("(^|\\s)" + Regex.escape(word) + "(\\s|\\.|$)").containsMatchIn(field)
    else field.lowercase().contains(word.lowercase())

/** The subtopic each page belongs to (a chapter start ends the previous subtopic). */
fun subtopics(note: Note): List<String?> {
    var cur: String? = null
    return note.pages.map { p -> if (p.chapterTitle() != null) cur = null; p.subtopicTitle()?.let { cur = it }; cur }
}

/** The searchable entries of a note, for the index. Chapter names apply to every page of the chapter. */
fun pageKeys(note: Note): List<PageKey> {
    var chapter: String? = null
    val subs = subtopics(note)
    val titles = sections(note).filter { it.textId != null }.groupBy { it.page }
    return note.pages.mapIndexedNotNull { i, p ->
        p.chapterTitle()?.let { chapter = it }
        val tags = p.tags()
        val t = titles[i].orEmpty().map { it.label }
        if (tags.isEmpty() && chapter == null && subs[i] == null && !p.bookmarked && p.mathText.isEmpty() && t.isEmpty()) null
        else PageKey(i, tags, chapter, p.bookmarked, subs[i], p.mathText.take(1500), t)
    }
}

@Serializable
data class Index(val notes: List<NoteMeta> = emptyList(), val folders: List<String> = emptyList())
