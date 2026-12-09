package com.notedrop.app.model

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/** A chapter you marked in a book: it starts at [page] (0-based). */
@Serializable
data class BookChapter(val page: Int, val title: String)

/**
 * A book: a PDF imported once and never changed, read next to its notes notebook ([notesId]).
 * Highlights live in the notebook as passage pins, so the PDF stays as it came.
 */
@Serializable
data class Book(
    val id: String,
    val title: String,
    val folder: String = "",
    val created: Long,
    val pageCount: Int,
    val notesId: String,
    val lastPage: Int = 0,
    val chapters: List<BookChapter> = emptyList(),
    /** Where the PDF was copied into the vault (for Obsidian page links), once it has been. */
    val vaultPath: String? = null,
    /** The notes follow the book: turning to a page with notes shows them. */
    val follow: Boolean = true,
    /** Other places in the vault with the same PDF (opened from there on the Mac). */
    val alsoAt: List<String> = emptyList(),
    /** Notebooks this book's notes used to go to, before it was moved to [notesId]. */
    val earlierNotes: List<String> = emptyList(),
)

/**
 * A block of notes pinned to a place in a book. [top]..[bottom] is the block's band on its note
 * page (page units). [rect] is the noted passage on the book page (left, top, right, bottom as
 * fractions of the page), or null when the block is pinned to the whole page.
 */
@Serializable
data class BookPin(
    val id: Long,
    val bookId: String,
    val bookPage: Int,
    val top: Float,
    val bottom: Float,
    val rect: List<Float>? = null,
)

/** A pin and the note page it sits on. */
data class PinRef(val pageIndex: Int, val pageId: String, val pin: BookPin)

/** Pin bookkeeping; pure, so it can be unit-tested. */
object Pins {
    /** New writing this close (page units) below or above a block joins it. */
    const val JOIN = 90f

    /**
     * New content spanning [top]..[bottom] was written while [bookPage] of [bookId] was open:
     * it joins the nearest block pinned to the same book page, or starts a new one.
     */
    fun add(pins: List<BookPin>, bookId: String, bookPage: Int, top: Float, bottom: Float): List<BookPin> {
        val near = pins.filter { it.bookId == bookId && it.bookPage == bookPage && top <= it.bottom + JOIN && bottom >= it.top - JOIN }
        // Writing inside another page's block belongs to that block, not to this page.
        if (near.isEmpty() && pins.any { it.bookId == bookId && top >= it.top && bottom <= it.bottom }) return pins
        if (near.isEmpty()) return pins + BookPin(newId(), bookId, bookPage, top, bottom)
        val keep = near.firstOrNull { it.rect != null } ?: near.first()
        val merged = keep.copy(top = min(top, near.minOf { it.top }), bottom = max(bottom, near.maxOf { it.bottom }))
        return pins.filter { it !in near } + merged
    }

    /**
     * Drops page pins whose band no longer holds anything (its writing was erased or undone) and
     * shrinks the rest to what is in them. Passage pins stay: their highlight is in the book.
     */
    fun prune(pins: List<BookPin>, bands: List<Pair<Float, Float>>): List<BookPin> = pins.mapNotNull { p ->
        val inside = bands.filter { (t, b) -> b >= p.top - 1f && t <= p.bottom + 1f && (t + b) / 2 in p.top - 1f..p.bottom + 1f }
        when {
            inside.isNotEmpty() -> p.copy(top = max(p.top, inside.minOf { it.first }), bottom = min(p.bottom, inside.maxOf { it.second }))
            p.rect != null -> p
            else -> null
        }
    }

    /** Vertical extents of everything on a page (page units). */
    fun bands(page: Page): List<Pair<Float, Float>> {
        val out = ArrayList<Pair<Float, Float>>()
        page.strokes.forEach { s ->
            var t = Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (i in 0 until s.pointCount) { val y = s.points[i * 3 + 1]; t = min(t, y); b = max(b, y) }
            if (s.pointCount > 0) out += t to b
        }
        page.texts.forEach { out += it.y to it.y + it.size * (1 + it.text.count { c -> c == '\n' }) * 1.3f }
        page.images.forEach { out += it.y to it.y + it.h }
        page.stickies.forEach { out += it.y to it.y + it.h }
        page.tables.forEach { out += it.y to it.y + it.h }
        page.figures.forEach { out += it.y to it.y + it.h }
        return out
    }

    /** Every pin to [bookId] in a notebook, by book page. */
    fun byBookPage(note: Note, bookId: String): Map<Int, List<PinRef>> =
        note.pages.flatMapIndexed { i, p -> p.pins.filter { it.bookId == bookId }.map { PinRef(i, p.id, it) } }
            .groupBy { it.pin.bookPage }

    /** Where new notes go on a note page: below what is already there. */
    fun freeY(page: Page): Float = (bands(page).maxOfOrNull { it.second } ?: 0f) + 40f
}

/**
 * Writing and highlighting on a book's pages, kept beside the PDF (never in it). Strokes are in
 * book-page units: 1000 across the page, the same scale as a notes page, so pen sizes match.
 */
@Serializable
data class BookInk(val pages: Map<Int, List<Stroke>> = emptyMap())

/** Books live in files/books/<id>/ (book.pdf, book.json, cover.png). */
object BookStore {
    private lateinit var root: File
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _books = MutableStateFlow<List<Book>>(emptyList())
    val books: StateFlow<List<Book>> = _books

    fun init(ctx: Context) {
        root = File(ctx.filesDir, "books").apply { mkdirs() }
        _books.value = root.listFiles()?.mapNotNull { d ->
            runCatching { json.decodeFromString<Book>(File(d, "book.json").readText()) }.getOrNull()
        }?.sortedByDescending { it.created } ?: emptyList()
    }

    fun dir(id: String) = File(root, id)
    fun pdf(id: String) = File(dir(id), "book.pdf")
    fun cover(id: String) = File(dir(id), "cover.png")
    fun get(id: String?): Book? = id?.let { i -> _books.value.firstOrNull { it.id == i } }
    /**
     * The book a notebook belongs with (its PDF goes next to that book in the vault). When several
     * books share the notebook, the one it was made for: a book never moved, then the oldest. A
     * notebook a book was moved away from still belongs with it.
     */
    fun forNotes(noteId: String): Book? = homeOf(_books.value, noteId)

    /** Every book whose notes go to [noteId]. */
    fun sharing(noteId: String): List<Book> = _books.value.filter { it.notesId == noteId }.sortedBy { it.created }

    fun homeOf(books: List<Book>, noteId: String): Book? =
        books.filter { it.notesId == noteId }.minWithOrNull(compareBy({ it.earlierNotes.isNotEmpty() }, { it.created }))
            ?: books.filter { noteId in it.earlierNotes }.minByOrNull { it.created }

    /**
     * From now on [bookId]'s notes go to the notebook [noteId]. Nothing is copied or removed: the
     * old notebook keeps its notes, and their labels still open the book.
     */
    fun moveNotes(bookId: String, noteId: String) = synchronized(this) {
        val b = get(bookId) ?: return@synchronized
        if (b.notesId == noteId) return@synchronized
        val n = NoteStore.load(noteId)
        if (get(n.bookId) == null) { n.bookId = bookId; NoteStore.save(n) }
        save(b.copy(notesId = noteId, earlierNotes = (b.earlierNotes - noteId + b.notesId).distinct()))
    }

    fun save(b: Book) = synchronized(this) {
        val d = dir(b.id).apply { mkdirs() }
        val tmp = File(d, ".book.json.tmp")
        tmp.writeText(json.encodeToString(b))
        if (!tmp.renameTo(File(d, "book.json"))) { File(d, "book.json").delete(); tmp.renameTo(File(d, "book.json")) }
        _books.value = (_books.value.filter { it.id != b.id } + b).sortedByDescending { it.created }
    }

    fun update(id: String, f: (Book) -> Book) { get(id)?.let { save(f(it)) } }

    /** Copies a PDF in as a book, its notes going to [notesId] or a new notebook (in [folder]). */
    fun import(ctx: Context, uri: Uri, title: String, folder: String, background: Background, spacing: Float, pageHeight: Float,
               notesId: String? = null): Book {
        val id = UUID.randomUUID().toString()
        val d = dir(id).apply { mkdirs() }
        val pdf = File(d, "book.pdf")
        try {
            ctx.contentResolver.openInputStream(uri)!!.use { input -> pdf.outputStream().use { input.copyTo(it) } }
            val count = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { it.pageCount } }
            val notes = notesId?.let { NoteStore.load(it) }
                ?: NoteStore.create("$title — notes", folder, background, spacing, pageHeight)
            if (get(notes.bookId) == null) { notes.bookId = id; NoteStore.save(notes) }
            val b = Book(id, title, folder, System.currentTimeMillis(), count, notes.id)
            save(b)
            return b
        } catch (e: Exception) {
            d.deleteRecursively(); throw e
        }
    }

    /** The book's notes notebook; a new one if it was deleted. Null if there is no such book. */
    fun notesFor(id: String): String? {
        val b = get(id) ?: return null
        if (NoteStore.index.value.notes.any { it.id == b.notesId }) return b.notesId
        val n = NoteStore.create("${b.title} — notes", b.folder, Background.GRID)
        n.bookId = b.id; NoteStore.save(n)
        save(b.copy(notesId = n.id))
        return n.id
    }

    fun loadInk(id: String): BookInk =
        runCatching { json.decodeFromString<BookInk>(File(dir(id), "ink.json").readText()) }.getOrDefault(BookInk())

    fun saveInk(id: String, ink: BookInk) = synchronized(this) {
        val d = dir(id).takeIf { it.exists() } ?: return@synchronized
        val tmp = File(d, ".ink.json.tmp")
        tmp.writeText(json.encodeToString(BookInk(ink.pages.filterValues { it.isNotEmpty() })))
        if (!tmp.renameTo(File(d, "ink.json"))) { File(d, "ink.json").delete(); tmp.renameTo(File(d, "ink.json")) }
    }

    /** A highlighter stroke drawn mostly along a line becomes a straight bar on that line. */
    fun straightenHighlight(pts: FloatArray): FloatArray {
        val n = pts.size / 3
        if (n < 2) return pts
        var l = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var t = Float.MAX_VALUE; var b = -Float.MAX_VALUE
        val ys = FloatArray(n)
        for (i in 0 until n) { val x = pts[i * 3]; val y = pts[i * 3 + 1]; ys[i] = y; l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y) }
        if (r - l < 20f || r - l < (b - t) * 3f) return pts
        ys.sort()
        val y = ys[n / 2]
        val startLeft = pts[0] <= pts[(n - 1) * 3]
        val (x0, x1) = if (startLeft) l to r else r to l
        return floatArrayOf(x0, y, 0.5f, x1, y, 0.5f)
    }

    /** Removes the book; its notes notebook stays (as an ordinary notebook). */
    fun delete(id: String) = synchronized(this) {
        dir(id).deleteRecursively()
        _books.value = _books.value.filter { it.id != id }
    }
}
