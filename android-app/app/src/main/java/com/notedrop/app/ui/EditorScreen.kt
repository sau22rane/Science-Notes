package com.notedrop.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.automirrored.outlined.StickyNote2
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.notedrop.app.render.PageRenderer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.notedrop.app.editor.NotebookView
import com.notedrop.app.editor.Tool
import com.notedrop.app.model.*
import com.notedrop.app.render.Invert
import com.notedrop.app.sync.Prefs
import com.notedrop.app.sync.SyncEvents
import com.notedrop.app.editor.TableDetector
import com.notedrop.app.editor.CircuitDetector
import com.notedrop.app.editor.GraphDetector
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import com.notedrop.app.latex.LatexClient
import androidx.compose.material.icons.filled.Sell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private val PEN_COLORS = listOf(
    0xFF1A1A1A, 0xFF1E4FD8, 0xFFD32F2F, 0xFF2E7D32, 0xFF7B1FA2, 0xFFEF6C00, 0xFF00838F, 0xFF757575,
).map { it.toInt() }
private val HL_COLORS = listOf(0xFFFFEB3B, 0xFF76FF03, 0xFF40C4FF, 0xFFFF80AB, 0xFFFFAB40).map { it.toInt() }

private data class TextRequest(val pageIndex: Int, val x: Float, val y: Float, val existing: TextItem?)

private val TOOL_HINTS = mapOf(
    Tool.PEN to "Hold the pen still at the end of a stroke to make a shape · scribble back and forth over ink to erase it",
    Tool.ERASER to "Erases whole strokes · tip: hold the S Pen button to erase from any tool",
    Tool.LASSO to "Circle ink, images or text · drag to move · drag the dot to resize · circle a drawn table, then To table · on a book, drag a box over a passage to note it",
    Tool.TEXT to "Tap the page to add text, or tap text or a table to edit it",
    Tool.STICKY to "Tap the page to add a sticky note, or tap one to edit it",
)

@Composable
fun EditorScreen(
    noteId: String, startPage: Int = -1, startPageId: String? = null,
    onClose: () -> Unit, onOpenNote: (String, Int) -> Unit = { _, _ -> },
    /** Open with the book beside the notes, at this book page (-1: where you left it). */
    showBook: Boolean = false, bookStartPage: Int = -1,
    /** The book these notes were opened from (a notebook can hold notes on several books). */
    bookId: String? = null,
    onOpenBook: (String, Int) -> Unit = { _, _ -> },
) {
    // A big notebook takes a moment to read: read it off the main thread, with the loading screen
    // showing meanwhile, so the tap answers at once.
    val loaded by produceState<Result<Note>?>(null, noteId) {
        val t0 = android.os.SystemClock.uptimeMillis()
        value = withContext(Dispatchers.IO) { runCatching { NoteStore.load(noteId) } }
        com.notedrop.app.latex.HwLog.i("Open", "read ${value?.getOrNull()?.pages?.size ?: 0} pages in ${android.os.SystemClock.uptimeMillis() - t0}ms")
    }
    val r = loaded
    when {
        r == null -> OpeningNote(NoteStore.index.collectAsState().value.notes.firstOrNull { it.id == noteId }?.title)
        r.isFailure -> LaunchedEffect(Unit) { onClose() }
        else -> key(noteId) {
            EditorBody(r.getOrThrow(), noteId, startPage, startPageId, onClose, onOpenNote, showBook, bookStartPage, bookId, onOpenBook)
        }
    }
}

/** Shown while a note is read: its name and a moving bar, after a short wait so quick opens don't flash. */
@Composable
private fun OpeningNote(title: String?) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(120); shown = true }
    Box(Modifier.fillMaxSize().background(Color(deskColor())), contentAlignment = Alignment.Center) {
        androidx.compose.animation.AnimatedVisibility(shown, enter = fadeIn(), exit = fadeOut()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title ?: "Opening…", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(16.dp))
                LinearProgressIndicator(Modifier.width(220.dp).clip(RoundedCornerShape(2.dp)))
            }
        }
    }
}

@Composable
private fun EditorBody(
    note: Note,
    noteId: String, startPage: Int, startPageId: String?,
    onClose: () -> Unit, onOpenNote: (String, Int) -> Unit,
    showBook: Boolean, bookStartPage: Int,
    bookId: String?,
    onOpenBook: (String, Int) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { Prefs(ctx) }
    val dir = remember(noteId) { NoteStore.dir(noteId) }
    val pagesDark = Appearance.pagesDark()
    val desk = deskColor()
    val density = LocalDensity.current

    var tool by remember { mutableStateOf(Tool.PEN) }
    var penInk by remember { mutableStateOf(Ink.PEN) }
    var penColor by remember { mutableIntStateOf(prefs.penColor) }
    var recentPen by remember { mutableStateOf(PenPalette.decode(prefs.recentPenColors)) }
    var penWidth by remember { mutableFloatStateOf(prefs.penWidth) }
    var hlColor by remember { mutableIntStateOf(HL_COLORS[0]) }
    var hlWidth by remember { mutableFloatStateOf(prefs.highlighterWidth) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var hasSelection by remember { mutableStateOf(false) }
    /** What was copied with the lasso, in this note or another (shows the paste button). */
    val clip by com.notedrop.app.model.Clip.current.collectAsState()
    var page by remember { mutableStateOf(0 to note.pages.size) }
    var edits by remember { mutableIntStateOf(0) }
    var structure by remember { mutableIntStateOf(0) } // bumps when pages/chapters/bookmarks change
    // [edits] a moment after writing stops: what is derived from the whole note (the outline, the
    // book's badges) is worked out once per pause, not once per stroke.
    var settled by remember { mutableIntStateOf(0) }
    LaunchedEffect(edits) { if (edits != settled) { delay(400); settled = edits } }
    val versions = remember { mutableStateMapOf<String, Int>() }
    var title by remember { mutableStateOf(note.title) }
    var menu by remember { mutableStateOf(false) }
    var stylePopup by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var templateDialog by remember { mutableStateOf(false) }
    var chapterPrompt by remember { mutableStateOf<Int?>(null) }
    var subtopicPrompt by remember { mutableStateOf<Int?>(null) }
    var textReq by remember { mutableStateOf<TextRequest?>(null) }
    var stickyReq by remember { mutableStateOf<StickyRequest?>(null) }
    var latex by remember { mutableStateOf<LatexRequest?>(null) }
    var fingerDraws by remember { mutableStateOf(prefs.fingerDraws) }
    var hint by remember { mutableStateOf<String?>(null) }
    var sidebar by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var quickBar by remember { mutableStateOf<Offset?>(null) }
    /** The wheel was opened over the book (its undo/redo act on the book). */
    var quickOnBook by remember { mutableStateOf(false) }
    var splitOrigin by remember { mutableStateOf(Offset.Zero) }
    var splitSize by remember { mutableStateOf(IntSize(0, 0)) }
    /** A point in [v] as a position in the notes-and-book area (where the wheel is placed). */
    fun inSplit(v: android.view.View, x: Float, y: Float): Offset {
        val loc = IntArray(2).also { v.getLocationInWindow(it) }
        return Offset(loc[0] + x - splitOrigin.x, loc[1] + y - splitOrigin.y)
    }
    var canvasSize by remember { mutableStateOf(IntSize(0, 0)) }
    var tagsFor by remember { mutableStateOf<Int?>(null) }
    var tagAllAsk by remember { mutableStateOf(false) }
    var tableDraft by remember { mutableStateOf<TableDraft?>(null) }
    var reading by remember { mutableStateOf(prefs.readingMode) }
    var toTextBusy by remember { mutableStateOf(false) }
    var liveType by remember { mutableStateOf(prefs.liveType) }
    val live = remember { LiveWriter(ctx, scope) }
    var tabsShown by remember { mutableStateOf(true) }
    var tabsPoke by remember { mutableIntStateOf(0) }
    // The typed headline above where you're reading (the "category" in the status line), and its page.
    var headline by remember { mutableStateOf<Pair<TextItem, Int>?>(null) }
    // Quantum tools: figure being made (kind) or edited (page, figure), formula sheet, symbol palette.
    var newFigure by remember { mutableStateOf<FigureKind?>(null) }
    var figureEdit by remember { mutableStateOf<Pair<Int, FigureItem>?>(null) }
    var insertMenu by remember { mutableStateOf(false) }
    var sheetOpen by remember { mutableStateOf(false) }
    var snippetName by remember { mutableStateOf(false) }
    var palette by remember { mutableStateOf(false) }
    var armedSymbol by remember { mutableStateOf<String?>(null) }
    // Tag handwriting already read, per page; reading happens shortly after the pen stops.
    var horizontal by remember { mutableStateOf(prefs.pageLayout == "HORIZONTAL") }

    lateinit var addPageAt: (Int) -> Unit
    var openPageRef: ((Int) -> Unit)? = null
    var leaveRef: (() -> Unit)? = null
    var headlineRef: ((Pair<TextItem, Int>?) -> Unit)? = null
    var goToRef: ((Int, Float) -> Unit)? = null
    var revealRef: (() -> Unit)? = null
    var openPinRef: ((com.notedrop.app.model.BookPin) -> Unit)? = null
    var goToNoteRef: ((com.notedrop.app.model.PinRef) -> Unit)? = null
    val view = remember(noteId) {
        NotebookView(ctx, note, dir).apply {
            this.fingerDraws = prefs.fingerDraws
            hiddenPages = hiddenPages(note)
            this.horizontal = prefs.pageLayout == "HORIZONTAL" // `this.`: a screen variable has the same name
            this.curl = prefs.pageCurl
            paperColor = Appearance.paperColor()
            // A search result opens its page; otherwise reopen where you last wrote.
            val resume = note.pages.indexOfFirst { it.id == note.lastEditedPage }
            val linked = startPageId?.let { pid -> note.pages.indexOfFirst { it.id == pid } } ?: -1
            if (linked >= 0) openAt(linked) else if (startPage >= 0) openAt(startPage) else if (resume > 0) openAt(resume)
            listener = object : NotebookView.Listener {
                override fun onContentChanged() { edits++ }
                override fun onPenStroke(pageIndex: Int, stroke: Stroke, downAt: Long, upAt: Long) { if (liveType) live.onStroke(pageIndex, stroke, downAt, upAt) }
                override fun onUndoStateChanged(u: Boolean, r: Boolean) { canUndo = u; canRedo = r }
                override fun onSelectionChanged(has: Boolean) { hasSelection = has; if (has) tool = Tool.LASSO }
                override fun onTextRequest(pageIndex: Int, x: Float, y: Float, existing: TextItem?) {
                    textReq = TextRequest(pageIndex, x, y, existing)
                }
                override fun onTableRequest(pageIndex: Int, table: TableItem) {
                    tableDraft = TableDraft(pageIndex, table)
                }
                override fun onFigureRequest(pageIndex: Int, figure: FigureItem) {
                    if (figure.kind != FigureKind.CONTENTS) figureEdit = pageIndex to figure
                }
                override fun onToolChanged(t: Tool) { tool = t }
                override fun onOpenPin(pin: com.notedrop.app.model.BookPin) { openPinRef?.invoke(pin) }
                override fun onCornerReveal() { revealRef?.invoke() }
                override fun onOpenSection(pageIndex: Int, y: Float) { openPageRef?.invoke(pageIndex); goToRef?.invoke(pageIndex, y) }
                override fun onSymbolPlaced() { armedSymbol = null }
                override fun onPlaceChanged(pageIndex: Int, headline: TextItem?, headlinePage: Int) {
                    headlineRef?.invoke(headline?.let { it to headlinePage })
                }
                override fun onOpenLink(link: LinkSpec) {
                    if (link.vaultPath != null) {
                        val uri = com.notedrop.app.sync.Vault.obsidianUri(ctx, link.vaultPath)
                        if (uri == null) SyncEvents.post("Choose the vault folder in Settings first")
                        else runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri)) }
                            .onFailure { SyncEvents.post("Couldn't open Obsidian") }
                        return
                    }
                    if (link.noteId == note.id) {
                        val i = note.pages.indexOfFirst { it.id == link.pageId }
                        if (i >= 0) openPageRef?.invoke(i) else SyncEvents.post("That page was deleted")
                    } else scope.launch {
                        val i = withContext(Dispatchers.IO) {
                            runCatching { NoteStore.load(link.noteId).pages.indexOfFirst { it.id == link.pageId } }.getOrNull()
                        }
                        if (i == null) { SyncEvents.post("That note was deleted"); return@launch }
                        leaveRef?.invoke()
                        onOpenNote(link.noteId, if (i < 0) 0 else i)
                    }
                }
                override fun onStickyRequest(pageIndex: Int, x: Float, y: Float, existing: Sticky?) {
                    stickyReq = StickyRequest(pageIndex, x, y, existing)
                }
                override fun onPageChanged(current: Int, total: Int) { page = current to total }
                override fun onQuickBar(x: Float, y: Float) { quickOnBook = false; quickBar = inSplit(this@apply, x, y) }
                override fun onAddPageAtEnd() { addPageAt(note.pages.size) }
                override fun onPageVersion(pageId: String) {
                    versions[pageId] = (versions[pageId] ?: 0) + 1
                }
            }
        }
    }
    live.view = view; live.note = note

    /** New page in the same size and template as its neighbour (or the defaults after a PDF page). */
    addPageAt = { at ->
        val ref = note.pages[(at - 1).coerceIn(0, note.pages.size - 1)]
        val fromPdf = ref.background == Background.PDF
        val bg = if (fromPdf) runCatching { Background.valueOf(prefs.defaultTemplate) }.getOrDefault(Background.GRID) else ref.background
        val sp = if (fromPdf) prefs.defaultSpacing.takeIf { it > 0f } ?: defaultSpacing(bg) else ref.spacing
        val h = if (fromPdf) pageHeightFor(ctx, prefs) else ref.height
        note.pages = note.pages.toMutableList().apply { add(at, Page(UUID.randomUUID().toString(), height = h, background = bg, spacing = sp)) }
        view.hiddenPages = hiddenPages(note)
        view.pagesChanged(); view.scrollToPage(at); structure++
    }

    // ---------- the book beside the notes ----------
    val books by com.notedrop.app.model.BookStore.books.collectAsState()
    // A notebook shared by several books shows the one it was opened from, or the one open on the
    // Mac, or else the book it was made for.
    // It stays on that book when the Mac closes it.
    val macBook = com.notedrop.app.sync.MacLink.session.collectAsState().value?.book?.id
        ?.takeIf { id -> books.any { it.id == id && it.notesId == note.id } }
    var pickedBook by remember { mutableStateOf(bookId ?: macBook) }
    val book = books.firstOrNull { it.id == pickedBook }
        ?: books.firstOrNull { it.id == note.bookId } ?: com.notedrop.app.model.BookStore.homeOf(books, note.id)
    var bookShown by remember { mutableStateOf(showBook && book != null) }
    var bookPage by remember { mutableIntStateOf(if (bookStartPage >= 0) bookStartPage else book?.lastPage ?: 0) }
    LaunchedEffect(macBook) {
        if (macBook == null || macBook == book?.id) return@LaunchedEffect
        pickedBook = macBook; bookPage = books.firstOrNull { it.id == macBook }?.lastPage ?: 0
    }
    var bookPopup by remember { mutableStateOf<BookPopup?>(null) }
    var coverage by remember { mutableStateOf(false) }
    var split by remember { mutableFloatStateOf(0.5f) }
    var notesShown by remember { mutableStateOf(true) }
    var bookPaged by remember { mutableStateOf(prefs.bookPaged) }
    // The book is opened (its PDF and renderer) the first time it is shown, not with every notebook.
    // The book on a laptop: shown in its browser over Wi‑Fi, the notes full-size here.
    // (or in the Science Notes Mac app: the same, with the Mac's own PDF viewer)
    var share by remember { mutableStateOf<com.notedrop.app.sync.BookRemote?>(null) }
    var shareDialog by remember { mutableStateOf(false) }
    /** Book on a laptop: the current page opened large here to write on (tap outside to close). */
    var bookBig by remember { mutableStateOf(false) }
    var miniOffset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(share) { if (share == null) bookBig = false }
    val bookOpened = remember(book?.id) { booleanArrayOf(false) }
    // On a laptop the book is also open here, small, as the floating page.
    if (bookShown || share != null) bookOpened[0] = true
    val bookView = remember(book?.id, bookOpened[0]) {
        if (!bookOpened[0]) null else book?.let { b -> com.notedrop.app.model.BookStore.pdf(b.id).takeIf { it.exists() }?.let { com.notedrop.app.editor.BookView(ctx, it) } }
    }
    DisposableEffect(bookView) { onDispose { bookView?.release() } }
    val bookPins = remember(settled, structure, book?.id) { book?.let { com.notedrop.app.model.Pins.byBookPage(note, it.id) } ?: emptyMap() }
    LaunchedEffect(bookPins, bookView) { bookView?.pins = bookPins }
    val pinsNow by rememberUpdatedState(bookPins)
    val bookPageNow by rememberUpdatedState(bookPage)
    DisposableEffect(share) { val s = share; onDispose { s?.close() } }
    LaunchedEffect(bookPins, share) { share?.updatePins(bookPins) }
    LaunchedEffect(books) { view.bookTitles = books.associate { it.id to shortTitle(it.title) } }
    LaunchedEffect(bookShown, bookView, share) {
        view.pinTarget = when {
            book == null -> null
            share != null -> ({ book.id to bookPageNow }) // the page open on the laptop
            bookShown && bookView != null -> ({ book.id to bookView.currentPage })
            else -> null
        }
        if (!bookShown && share == null) view.activePin = null
    }
    LaunchedEffect(pagesDark, desk, bookView) { bookView?.dark = pagesDark; bookView?.deskColor = desk }
    // Writing and highlighting on the book: the toolbar's pen, highlighter and eraser work there too
    // (the lasso boxes a passage to take a note on it). Saved beside the book, never in its PDF.
    // Ink changes are saved a moment after the last one, without recomposing the screen per stroke.
    val inkEdits = remember { kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST) }
    val inkDirty = remember { booleanArrayOf(false) }
    var bookUndo by remember { mutableStateOf(false to false) }
    LaunchedEffect(bookView) {
        val b = book ?: return@LaunchedEffect
        val ink = withContext(Dispatchers.IO) { com.notedrop.app.model.BookStore.loadInk(b.id) }
        bookView?.setInk(ink)
    }
    LaunchedEffect(bookView) {
        inkEdits.collectLatest {
            delay(1500)
            val b = book ?: return@collectLatest
            val snap = bookView?.inkSnapshot() ?: return@collectLatest
            inkDirty[0] = false
            withContext(Dispatchers.IO) { com.notedrop.app.model.BookStore.saveInk(b.id, snap) }
        }
    }
    DisposableEffect(bookView) {
        onDispose {
            val b = book; val v = bookView
            if (b != null && v != null && inkDirty[0]) { val snap = v.inkSnapshot(); AppScope.launch { com.notedrop.app.model.BookStore.saveInk(b.id, snap) } }
        }
    }
    LaunchedEffect(tool, penColor, penWidth, hlColor, hlWidth, penInk, bookView) {
        bookView?.let { v ->
            v.tool = when (tool) {
                Tool.PEN -> com.notedrop.app.editor.BookView.Tool.PEN
                Tool.HIGHLIGHTER -> com.notedrop.app.editor.BookView.Tool.HIGHLIGHTER
                Tool.ERASER -> com.notedrop.app.editor.BookView.Tool.ERASER
                else -> com.notedrop.app.editor.BookView.Tool.BOX
            }
            v.penColor = penColor; v.penWidth = penWidth; v.penInk = penInk; v.hlColor = hlColor; v.hlWidth = hlWidth
        }
    }
    LaunchedEffect(bookPaged, notesShown, bookView) { bookView?.paged = bookPaged; bookView?.spreadAllowed = !notesShown }
    LaunchedEffect(bookView) { if (bookView != null) bookView.goTo(bookPage) }
    // Remember where you are in the book.
    LaunchedEffect(bookPage) {
        delay(1500)
        book?.takeIf { it.lastPage != bookPage }?.let { b -> withContext(Dispatchers.IO) { com.notedrop.app.model.BookStore.update(b.id) { it.copy(lastPage = bookPage) } } }
    }
    bookView?.listener = object : com.notedrop.app.editor.BookView.Listener {
        override fun onPage(page: Int) {
            // Turned in the large page here: the laptop follows (not when the laptop turned it).
            val moved = page != bookPage; bookPage = page
            if (moved) share?.show(page)
        }
        override fun onPassage(page: Int, rect: List<Float>, sx: Float, sy: Float) {
            bookView?.pending = page to rect; bookPopup = BookPopup.Passage(page, rect, sx, sy)
        }
        // A tap on a page's badge or a highlight goes to the notes about it (a list when there are several).
        override fun onBadge(page: Int, sx: Float, sy: Float) {
            val refs = bookPins[page].orEmpty()
            if (refs.size == 1) goToNoteRef?.invoke(refs[0]) else bookPopup = BookPopup.Peek(page, null, sx, sy)
        }
        override fun onPin(pin: com.notedrop.app.model.BookPin, sx: Float, sy: Float) {
            bookPins[pin.bookPage]?.firstOrNull { it.pin.id == pin.id }?.let { goToNoteRef?.invoke(it); bookView?.flashPin = pin.id }
                ?: run { bookPopup = BookPopup.Peek(pin.bookPage, pin.id, sx, sy) }
        }
        override fun onInk() {
            inkDirty[0] = true; inkEdits.tryEmit(Unit); bookView?.let { bookUndo = it.canUndo to it.canRedo }
            share?.let { s -> bookView?.let { s.update(it.inkSnapshot().pages, pinsNow) } } // the laptop shows it too
        }
        override fun onQuickBar(x: Float, y: Float) { if (!reading) bookView?.let { quickOnBook = true; quickBar = inSplit(it, x, y) } }
    }
    /** A block's book label was tapped: show that place in the book. */
    openPinRef = { pin ->
        val sh = share
        if (book != null && pin.bookId == book.id && sh != null) {
            sh.show(pin.bookPage); bookPage = pin.bookPage; view.activePin = pin.id // the laptop turns to it
        } else if (book != null && pin.bookId == book.id) {
            bookShown = true; bookPage = pin.bookPage // a book not yet opened starts at this page
            bookView?.goTo(pin.bookPage, pin.rect?.get(1) ?: 0f)
            bookView?.flashPin = pin.id
            view.activePin = pin.id
        } else if (com.notedrop.app.model.BookStore.get(pin.bookId) != null) {
            leaveRef?.invoke(); onOpenBook(pin.bookId, pin.bookPage)
        } else SyncEvents.post("That book was removed")
    }
    fun noteThis(page: Int, rect: List<Float>) {
        val b = book ?: return
        notesShown = true
        bookView?.pending = null
        var r = view.addPassagePin(b.id, page, rect)
        if (r == null) {
            val at = view.currentPageIndex() + 1
            addPageAt(at)
            r = view.addPassagePin(b.id, page, rect, at)
        }
        if (r == null) { SyncEvents.post("No room for a note here"); return }
        view.goTo(r.first, r.second.top) // where the note goes
        bookView?.flashPin = r.second.id
        if (tool != Tool.PEN) tool = Tool.PEN
        hint = "Write your note on the passage here, next to the highlight label"
    }

    LaunchedEffect(tool) {
        view.tool = tool
        hint = TOOL_HINTS[tool]
    }
    // Every tip fades after a few seconds, whatever set it.
    LaunchedEffect(hint) { if (hint != null) { delay(3500); hint = null } }
    LaunchedEffect(penColor, penWidth, hlColor, hlWidth, penInk) {
        view.penColor = penColor; view.penWidth = penWidth; view.highlighterColor = hlColor; view.highlighterWidth = hlWidth
        view.penInk = penInk
        prefs.penWidth = penWidth; prefs.highlighterWidth = hlWidth // the current size becomes the default
        prefs.penColor = penColor
    }
    LaunchedEffect(pagesDark, desk) { view.darkPages = pagesDark; view.deskColor = desk }

    // Full screen: hide the system bars too (swipe from an edge shows them briefly).
    val activity = ctx as? android.app.Activity
    DisposableEffect(fullscreen) {
        activity?.window?.let { w ->
            val c = WindowCompat.getInsetsController(w, w.decorView)
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (fullscreen) c.hide(WindowInsetsCompat.Type.systemBars()) else c.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            activity?.window?.let { w -> WindowCompat.getInsetsController(w, w.decorView).show(WindowInsetsCompat.Type.systemBars()) }
        }
    }

    // Autosave once writing pauses. Saving rewrites the whole note, so not after every stroke.
    var savedEdits by remember { mutableIntStateOf(0) }
    var exportedEdits by remember { mutableIntStateOf(0) }
    // Not while a lasso selection is lifted off the page: the file would miss the selected items.
    // Saving resumes when the selection is put back.
    LaunchedEffect(edits, hasSelection) {
        if (edits == savedEdits || hasSelection) return@LaunchedEffect
        delay(5000)
        val n = edits
        withContext(Dispatchers.IO) { NoteStore.save(note) }
        savedEdits = n
    }

    /** Saves and sends the PDF to the Mac, only if something changed since the last time. */
    fun saveAndExport(force: Boolean = false) {
        view.dropSelection()
        if (!force && edits == exportedEdits && note.exportPath != null) return
        val n = edits
        exportedEdits = n; savedEdits = n
        AppScope.launch {
            NoteStore.save(note)
            Exporter.exportAndSync(ctx, note, force = force)
        }
    }

    fun close() { saveAndExport(); view.release(); onClose() }
    BackHandler {
        when {
            quickBar != null -> quickBar = null
            bookPopup != null -> { bookView?.pending = null; bookPopup = null }
            bookBig -> bookBig = false
            sidebar -> sidebar = false
            fullscreen -> fullscreen = false
            else -> close()
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) saveAndExport() }
        lifecycle.addObserver(obs)
        // Also when the screen goes away without Back (a link opened another note).
        onDispose { lifecycle.removeObserver(obs); saveAndExport() }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { copyImage(ctx, uri, dir) }
            if (r != null) view.insertImage(r.first, r.second, r.third)
        }
    }
    fun pickImage() = imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    // A picture boxed on the Mac's screen ("Send to Notes") lands on the page in view, like an image you add.
    DisposableEffect(view, dir) {
        val receiver: (ByteArray) -> Boolean = receiver@{ bytes ->
            if (reading) return@receiver false
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return@receiver false
            val name = "mac_${System.currentTimeMillis()}.png"
            runCatching { File(dir, name).writeBytes(bytes) }.getOrElse { return@receiver false }
            view.insertImage(name, opts.outWidth, opts.outHeight)
            hint = "Picture from the Mac added"
            true
        }
        com.notedrop.app.sync.MacLink.shotReceiver = receiver
        onDispose { if (com.notedrop.app.sync.MacLink.shotReceiver === receiver) com.notedrop.app.sync.MacLink.shotReceiver = null }
    }
    fun shown(c: Int) = Color(if (pagesDark) Invert.color(c) else c)

    /** Converted maths makes its page searchable: up to 3 named concepts as tags, and the words in the formulas. */
    fun applyMath(pageIndex: Int, tex: String) {
        val p = note.pages.getOrNull(pageIndex) ?: return
        val (kw, words) = LatexClient.searchTerms(tex)
        p.mathTags = (p.mathTags + kw).distinctBy { it.lowercase() }.takeLast(3)
        p.mathText = (p.mathText + " " + words).trim().split(' ').distinct().joinToString(" ").take(1500)
        structure++; edits++
    }

    fun pagesEdited() { view.hiddenPages = hiddenPages(note); view.pagesChanged(); structure++; edits++ }
    fun toggleBookmark(i: Int) { note.pages[i].bookmarked = !note.pages[i].bookmarked; structure++; edits++ }
    fun openPage(i: Int) {
        // Expand a collapsed chapter if the page is inside it.
        groupPages(note).firstOrNull { g -> i in g.pages && g.collapsed }?.let { g ->
            note.pages[g.startIndex].chapterCollapsed = false; view.hiddenPages = hiddenPages(note); structure++; edits++
        }
        view.scrollToPage(i)
    }
    openPageRef = ::openPage
    val remoteListener = object : com.notedrop.app.sync.BookRemote.Listener {
        override fun onPage(page: Int) { bookPage = page; bookView?.goTo(page) }
        override fun onOpen(page: Int) {
            pinsNow[page]?.minWithOrNull(compareBy({ it.pageIndex }, { it.pin.top }))?.let { goToNoteRef?.invoke(it) }
        }
        override fun onStopped(reason: String) { share = null; shareDialog = false; if (reason.isNotEmpty()) SyncEvents.post(reason) }
        // Highlights made on the Mac live with the book's ink here (and come back to the Mac from here).
        override fun onAddInk(page: Int, strokes: List<com.notedrop.app.model.Stroke>) { bookView?.addStrokes(page, strokes) }
        override fun onRemoveInk(page: Int, id: Long) { bookView?.removeStroke(page, id) }
        // "Note this" on the Mac: highlight the passage and start a note on it here.
        override fun onPassage(page: Int, rect: List<Float>) { if (bookPage != page) bookPage = page; noteThis(page, rect) }
    }
    // Keep the remote's listener current: an older one may hold a book view from before it existed.
    SideEffect { share?.listener = remoteListener }
    // The floating page shows the page open on the laptop or Mac.
    LaunchedEffect(bookPage, bookView, share) {
        val v = bookView ?: return@LaunchedEffect
        if (share != null && v.currentPage != bookPage) v.goTo(bookPage)
    }
    /** Shows the book on [r] (a laptop's browser or the Mac app), the notes full-size here. */
    suspend fun attachRemote(r: com.notedrop.app.sync.BookRemote, dialog: Boolean) {
        val b = book ?: return
        r.listener = remoteListener
        if (r.startPage >= 0) { bookPage = r.startPage; bookView?.goTo(r.startPage) }
        val ink = bookView?.inkSnapshot() ?: withContext(Dispatchers.IO) { com.notedrop.app.model.BookStore.loadInk(b.id) }
        r.update(ink.pages, pinsNow)
        share?.takeIf { it !== r }?.close()
        share = r; bookShown = false; notesShown = true; bookPopup = null; shareDialog = dialog
    }
    fun startShare() {
        val b = book ?: return
        scope.launch {
            val s = withContext(Dispatchers.IO) { runCatching { com.notedrop.app.sync.BookShare(ctx, b.copy(lastPage = bookPage), prefs.shareToken, null) }.getOrNull() }
            if (s == null) { SyncEvents.post("Couldn't start showing the book on a laptop"); return@launch }
            if (s.url == null) { s.close(); SyncEvents.post("Connect the tablet to Wi‑Fi first"); return@launch }
            attachRemote(s, dialog = true)
        }
    }
    // The Mac app opened this book: show it there, with the floating page here.
    val macSession by com.notedrop.app.sync.MacLink.session.collectAsState()
    LaunchedEffect(macSession, book?.id) {
        val m = macSession ?: return@LaunchedEffect
        if (book == null || m.book.id != book.id || share === m) return@LaunchedEffect
        attachRemote(m, dialog = false)
        SyncEvents.post("${book.title} is open on ${m.where}")
    }
    goToNoteRef = { ref -> notesShown = true; openPage(ref.pageIndex); view.goTo(ref.pageIndex, ref.pin.top); view.activePin = ref.pin.id }
    // Follow: turning to a page with notes shows them (unless they're already on screen).
    LaunchedEffect(bookPage, bookShown, reading, share) {
        // Only while reading: when writing, turning the book's pages leaves the notes where they are.
        if ((!bookShown && share == null) || !reading || book?.follow != true) return@LaunchedEffect
        delay(450)
        val refs = bookPins[bookPage] ?: return@LaunchedEffect
        val cur = view.currentPageIndex()
        val first = refs.minWithOrNull(compareBy({ it.pageIndex }, { it.pin.top })) ?: return@LaunchedEffect
        if (refs.none { it.pageIndex == cur }) { openPageRef?.invoke(first.pageIndex); view.goTo(first.pageIndex, first.pin.top) }
        view.activePin = first.pin.id
    }
    headlineRef = { headline = it }
    goToRef = { i, y -> view.goTo(i, y) }
    revealRef = { tabsPoke++ }
    LaunchedEffect(tabsPoke) { tabsShown = true; delay(4000); tabsShown = false }
    // The contents page follows the outline: refreshed shortly after titles or chapters change.
    LaunchedEffect(edits, structure) {
        delay(300)
        view.renumberTitles()
        val first = note.pages.firstOrNull()?.takeIf { it.contents } ?: return@LaunchedEffect
        delay(100)
        val toc = com.notedrop.app.render.FigureRenderer.tocEntries(note)
        val fig = first.figures.firstOrNull { it.kind == FigureKind.CONTENTS }
        if (fig != null && fig.toc != toc) view.refreshFigures(0, first.figures.map { if (it === fig) it.copy(toc = toc) else it })
    }
    fun addContentsPage() {
        val ref = note.pages.first()
        val w = ref.width - 140f; val h = ref.height - 160f
        val fig = FigureItem(newId(), 70f, 80f, w, h, FigureKind.CONTENTS, w, h, penColor,
            toc = com.notedrop.app.render.FigureRenderer.tocEntries(note).map { it.copy(page = it.page + 1) })
        note.pages = listOf(Page(UUID.randomUUID().toString(), ref.width, ref.height, Background.PLAIN, contents = true, figures = listOf(fig))) + note.pages
        view.hiddenPages = hiddenPages(note); view.pagesChanged(); view.scrollToPage(0); structure++; edits++
    }
    fun removeContentsPage() {
        if (note.pages.firstOrNull()?.contents != true || note.pages.size < 2) return
        note.pages = note.pages.drop(1)
        view.hiddenPages = hiddenPages(note); view.pagesChanged(); structure++; edits++
    }
    LaunchedEffect(reading) {
        view.readOnly = reading; prefs.readingMode = reading
        if (reading) {
            palette = false; armedSymbol = null; stylePopup = false; quickBar = null
            hint = "Reading mode · edits are off · pen and finger scroll and turn pages"
        }
    }
    leaveRef = { saveAndExport(); view.release() }
    val onPageAction: (PageAction) -> Unit = { a ->
        // Reading mode: only moving around (opening pages, folding chapters) is allowed.
        if (reading && a !is PageAction.Open && a !is PageAction.ToggleChapter) SyncEvents.post("Reading mode · tap Reading at the top to edit")
        else when (a) {
            is PageAction.Open -> openPage(a.index)
            is PageAction.ToggleChapter -> { val p = note.pages[a.startIndex]; p.chapterCollapsed = !p.chapterCollapsed; pagesEdited() }
            is PageAction.StartChapter -> chapterPrompt = a.index
            is PageAction.RenameChapter -> chapterPrompt = a.startIndex
            is PageAction.StartSubtopic -> subtopicPrompt = a.index
            is PageAction.RemoveSubtopic -> { note.pages[a.index].subtopic = null; pagesEdited() }
            is PageAction.RemoveChapter -> { note.pages[a.startIndex].chapter = null; note.pages[a.startIndex].chapterCollapsed = false; pagesEdited() }
            is PageAction.Bookmark -> toggleBookmark(a.index)
            is PageAction.Tags -> tagsFor = a.index
            is PageAction.MoveUp -> if (a.index > 0) {
                note.pages = note.pages.toMutableList().apply { add(a.index - 1, removeAt(a.index)) }; pagesEdited()
            }
            is PageAction.MoveDown -> if (a.index < note.pages.size - 1) {
                note.pages = note.pages.toMutableList().apply { add(a.index + 1, removeAt(a.index)) }; pagesEdited()
            }
            is PageAction.Duplicate -> {
                val s = note.pages[a.index]
                val copy = Page(UUID.randomUUID().toString(), s.width, s.height, s.background, s.spacing, s.pdfPage,
                    s.strokes, s.images, s.texts, s.stickies)
                note.pages = note.pages.toMutableList().apply { add(a.index + 1, copy) }; pagesEdited()
            }
            is PageAction.Delete -> if (note.pages.size > 1) {
                val removed = note.pages[a.index]
                val next = note.pages.getOrNull(a.index + 1)
                // Keep the chapter if its first page is deleted.
                if (removed.chapter != null && next != null && next.chapter == null) {
                    next.chapter = removed.chapter; next.chapterCollapsed = removed.chapterCollapsed
                }
                // Same for a subtopic (unless the next page starts a chapter, which ends it anyway).
                if (removed.subtopic != null && next != null && next.subtopic == null && next.chapter == null) next.subtopic = removed.subtopic
                note.pages = note.pages.toMutableList().apply { removeAt(a.index) }; pagesEdited()
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Color(desk))) {
        // ---------- one compact toolbar (hidden in full screen) ----------
        // Where you are: "Chapter › Subtopic", shown under the title and, in full screen, as a reader-style status line.
        val crumb = remember(page.first, structure) {
            val i = page.first.coerceIn(0, note.pages.size - 1)
            val ch = (0..i).lastOrNull { note.pages[it].chapterTitle() != null }?.let { note.pages[it].chapterTitle() }
            listOfNotNull(ch, com.notedrop.app.model.subtopics(note).getOrNull(i)).joinToString(" › ")
        }
        if (!fullscreen) Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shadowElevation = 1.dp) {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().height(48.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back") { close() }
                SmallIcon(Icons.AutoMirrored.Outlined.ViewSidebar, "Pages", tint = if (sidebar) MaterialTheme.colorScheme.primary else Color.Unspecified) {
                    sidebar = !sidebar
                }
                Column(Modifier.weight(1f).clickable { renaming = true }.padding(horizontal = 6.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Page ${page.first + 1} of ${page.second}" + if (crumb.isNotEmpty()) "  ·  $crumb" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }

                // Reading mode: no editing tools, nothing on the page can change.
                if (reading) {
                    FilledTonalButton(onClick = { reading = false }, contentPadding = PaddingValues(horizontal = 14.dp), modifier = Modifier.height(36.dp)) {
                        Icon(Icons.Outlined.AutoStories, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Reading · tap to edit")
                    }
                } else SmallIcon(Icons.Outlined.AutoStories, "Reading mode") { reading = true }

                if (!reading) {
                ToolPill(tool, onTool = { t ->
                    if (t == tool && (t == Tool.PEN || t == Tool.HIGHLIGHTER)) stylePopup = true else tool = t
                }, onImage = { pickImage() })

                Box {
                    SmallIcon(Icons.Outlined.Science, "Quantum tools", tint = if (palette) MaterialTheme.colorScheme.primary else Color.Unspecified) { insertMenu = true }
                    DropdownMenu(insertMenu, { insertMenu = false }, shape = RoundedCornerShape(14.dp)) {
                        MenuItem(Icons.Outlined.Public, "Bloch sphere…") { insertMenu = false; newFigure = FigureKind.BLOCH }
                        MenuItem(Icons.Outlined.ShowChart, "Graph / plot…") { insertMenu = false; newFigure = FigureKind.PLOT }
                        MenuItem(Icons.Outlined.BarChart, "Measurement probabilities…") { insertMenu = false; newFigure = FigureKind.BARS }
                        MenuItem(Icons.Outlined.DataArray, "Matrix…") { insertMenu = false; newFigure = FigureKind.MATRIX }
                        MenuItem(Icons.Outlined.Calculate, "Formula & gate sheet…") { insertMenu = false; sheetOpen = true }
                        MenuItem(Icons.Outlined.EmojiSymbols, if (palette) "Hide symbol palette" else "Symbol palette") {
                            insertMenu = false; palette = !palette
                            if (!palette) { armedSymbol = null; view.pendingSymbol = null }
                        }
                        MenuItem(Icons.Outlined.Link, "Link to a page or Obsidian note…") { insertMenu = false; newFigure = FigureKind.LINK }
                        HorizontalDivider()
                        MenuItem(Icons.Outlined.Timeline, "Sketch a graph: draw it, lasso it, To graph") {
                            insertMenu = false
                            hint = "Draw the axes as two long lines and any curves, no equation needed · lasso it all and tap To graph · strokes drawn over a graph can be added the same way"
                        }
                        MenuItem(Icons.Outlined.AccountTree, "Circuit: draw it, lasso it, To circuit") {
                            insertMenu = false
                            hint = "Draw wires as long lines, gates as boxes, controls as dots, targets as ⊕ · then lasso it and tap To circuit"
                        }
                        MenuItem(Icons.Outlined.Style, "Flashcard: lasso a question, tap Card") {
                            insertMenu = false
                            hint = "Lasso the question and tap Card · the writing just below it becomes the answer · review from the library"
                        }
                    }
                }

                Box {
                    val isHl = tool == Tool.HIGHLIGHTER
                    val current = if (isHl) hlColor else penColor
                    Box(
                        Modifier.padding(horizontal = 8.dp).size(26.dp).clip(CircleShape).background(shown(current))
                            .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape)
                            .clickable { if (tool != Tool.PEN && tool != Tool.HIGHLIGHTER) tool = Tool.PEN; stylePopup = true },
                    )
                    DropdownMenu(stylePopup, { stylePopup = false }, shape = RoundedCornerShape(16.dp)) {
                        StylePanel(
                            title = if (isHl) "Highlighter" else "Pen",
                            colors = if (isHl) HL_COLORS else PEN_COLORS,
                            selected = current,
                            width = if (isHl) hlWidth else penWidth,
                            range = if (isHl) 10f..48f else 1f..14f,
                            ink = if (isHl) Ink.HIGHLIGHTER else penInk,
                            shown = ::shown,
                            onColor = { if (isHl) hlColor = it else penColor = it },
                            onWidth = { if (isHl) hlWidth = it else penWidth = it },
                            onInk = { penInk = it },
                            recent = recentPen,
                            onPenPick = { c, final ->
                                penColor = c
                                if (final && c !in PEN_COLORS) {
                                    recentPen = PenPalette.pushRecent(recentPen, c); prefs.recentPenColors = PenPalette.encode(recentPen)
                                }
                            },
                        )
                    }
                }

                }

                VerticalDivider(Modifier.height(24.dp).padding(horizontal = 2.dp))
                val marked = note.pages.getOrNull(page.first)?.bookmarked == true && structure >= 0
                SmallIcon(if (marked) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder, "Bookmark page",
                    tint = if (marked) Color(0xFFE5484D) else Color.Unspecified) { toggleBookmark(page.first) }
                // Search tags for this page, typed (filled when the page has some).
                val tagged = note.pages.getOrNull(page.first)?.tags()?.isNotEmpty() == true && structure >= 0
                SmallIcon(if (tagged) Icons.Filled.Sell else Icons.Outlined.Sell, "Tags for this page",
                    tint = if (tagged) MaterialTheme.colorScheme.primary else Color.Unspecified) { tagsFor = page.first }
                if (!reading) {
                    SmallIcon(Icons.AutoMirrored.Outlined.Undo, "Undo", enabled = canUndo) { view.undo() }
                    SmallIcon(Icons.AutoMirrored.Outlined.Redo, "Redo", enabled = canRedo) { view.redo() }
                    clip?.let { c ->
                        SmallIcon(Icons.Outlined.ContentPaste, "Paste what you copied") {
                            view.insertContent(c.content(), c.w, c.h)
                            SyncEvents.post(if (c.from.isNotBlank() && c.from != note.title) "Pasted from ${c.from} · drag it into place" else "Pasted · drag it into place")
                        }
                    }
                }
                if (book != null && share != null) SmallIcon(Icons.Outlined.Laptop, "The book is on your laptop",
                    tint = MaterialTheme.colorScheme.primary) { shareDialog = true }
                else if (book != null) SmallIcon(Icons.Outlined.MenuBook, if (bookShown) "Hide the book" else "Show the book",
                    tint = if (bookShown) MaterialTheme.colorScheme.primary else Color.Unspecified) { bookShown = !bookShown; if (!bookShown) notesShown = true; bookPopup = null }
                SmallIcon(Icons.Outlined.Fullscreen, "Full screen") { fullscreen = true }
                Box {
                    SmallIcon(Icons.Default.MoreVert, "More") { menu = true }
                    DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(14.dp)) {
                        MenuItem(Icons.Outlined.GridOn, "Page template…", enabled = !reading) { menu = false; templateDialog = true }
                        MenuItem(Icons.Outlined.Sell, "Tags for this page…") { menu = false; tagsFor = view.currentPageIndex() }
                        MenuItem(Icons.Outlined.AutoAwesome, "Tag untagged pages with Claude…", enabled = !reading) { menu = false; tagAllAsk = true }
                        if (note.pages.firstOrNull()?.contents == true)
                            MenuItem(Icons.Outlined.FormatListNumbered, "Remove contents page", enabled = !reading) { menu = false; removeContentsPage() }
                        else MenuItem(Icons.Outlined.FormatListNumbered, "Add contents page", enabled = !reading) { menu = false; addContentsPage() }
                        MenuItem(Icons.Outlined.NoteAdd, "Add page after this one", enabled = !reading) { menu = false; addPageAt(view.currentPageIndex() + 1) }
                        MenuItem(Icons.AutoMirrored.Outlined.Label, "Start chapter at this page", enabled = !reading) { menu = false; chapterPrompt = view.currentPageIndex() }
                        MenuItem(Icons.Outlined.SubdirectoryArrowRight, "Start subtopic at this page", enabled = !reading) { menu = false; subtopicPrompt = view.currentPageIndex() }
                        MenuItem(Icons.Outlined.DeleteOutline, "Delete this page", enabled = note.pages.size > 1 && !reading) {
                            menu = false; onPageAction(PageAction.Delete(view.currentPageIndex()))
                        }
                        HorizontalDivider()
                        MenuItem(Icons.Outlined.Functions, "Convert this page to LaTeX") {
                            menu = false
                            val i = view.currentPageIndex()
                            latex = LatexRequest(i, view.renderPage(i), whole = true, strokes = note.pages[i].strokes)
                        }
                        MenuItem(if (horizontal) Icons.Outlined.ViewAgenda else Icons.Outlined.MenuBook,
                            if (horizontal) "Scroll pages up and down" else "Flip pages left and right") {
                            menu = false; horizontal = !horizontal
                            prefs.pageLayout = if (horizontal) "HORIZONTAL" else "VERTICAL"
                            view.horizontal = horizontal
                        }
                        if (horizontal) MenuItem(Icons.Outlined.AutoStories, if (view.curl) "Book-style page turn ✓" else "Book-style page turn") {
                            menu = false; view.curl = !view.curl; prefs.pageCurl = view.curl
                        }
                        MenuItem(Icons.Outlined.TextFields, if (liveType) "Type as I write ✓" else "Type as I write") {
                            menu = false; liveType = !liveType; prefs.liveType = liveType; live.reset()
                            SyncEvents.post(if (liveType) "Each word you finish is typed when the model is sure of it" else "Typing as you write is off")
                        }
                        MenuItem(Icons.Outlined.PanTool, if (fingerDraws) "Draw with finger ✓" else "Draw with finger") {
                            menu = false; fingerDraws = !fingerDraws; prefs.fingerDraws = fingerDraws; view.fingerDraws = fingerDraws
                        }
                        MenuItem(Icons.Outlined.Sync, "Save PDF to the vault now") { menu = false; saveAndExport(force = true) }
                        note.source?.takeIf { it.startsWith("arXiv:") }?.let { src ->
                            MenuItem(Icons.Outlined.OpenInBrowser, "Open this page on arXiv") {
                                menu = false
                                val url = "https://arxiv.org/pdf/${src.removePrefix("arXiv:")}#page=${view.currentPageIndex() + 1}"
                                runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                            }
                        }
                    }
                }
            }
        }

        // ---------- canvas (with the book beside it) ----------
        val canvasBody: @Composable BoxScope.() -> Unit = {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())

            val where = remember(page.first, headline, structure, settled) {
                outline(note, page.first, headline?.first, headline?.second ?: page.first)
            }
            ReadingStatus(note, where, page.first, page.second, settled + structure,
                onGo = { sec -> openPage(sec.page); view.goTo(sec.page, sec.y) },
                modifier = Modifier.align(Alignment.BottomStart))

            if (palette && !reading) SymbolPalette(armedSymbol, onPick = { sym ->
                armedSymbol = sym; view.pendingSymbol = sym
                if (sym != null && tool != Tool.PEN && tool != Tool.HIGHLIGHTER) tool = Tool.PEN
            }, onClose = { palette = false; armedSymbol = null; view.pendingSymbol = null },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 72.dp))

            // Chapter tabs: shown for a few seconds (on opening, after using them, or on a corner tap / swipe down), then hidden.
            androidx.compose.animation.AnimatedVisibility(tabsShown, Modifier.align(Alignment.TopEnd).padding(top = if (fullscreen) 56.dp else 16.dp),
                enter = slideInHorizontally { it } + fadeIn(), exit = slideOutHorizontally { it } + fadeOut()) {
                EdgeTabs(note, structure, page.first, onOpen = { openPage(it); tabsPoke++ })
            }

            // Sidebar open: a tap (finger or pen) anywhere outside it closes it.
            if (sidebar) Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.12f))
                    .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false).consume(); sidebar = false } },
            )
            androidx.compose.animation.AnimatedVisibility(
                sidebar, Modifier.align(Alignment.CenterStart),
                enter = slideInHorizontally { -it } + fadeIn(), exit = slideOutHorizontally { -it } + fadeOut(),
            ) {
                PagesPanel(
                    note, structure, versions, page.first, pagesDark,
                    thumb = { i -> view.renderThumb(i, 220) },
                    onAction = onPageAction,
                    onClose = { sidebar = false },
                    modifier = Modifier.width(250.dp).fillMaxHeight(),
                )
            }

            androidx.compose.animation.AnimatedVisibility(hasSelection && !reading, Modifier.align(Alignment.TopCenter).padding(top = 10.dp), enter = fadeIn(), exit = fadeOut()) {
                Row(
                    Modifier.shadow(8.dp, RoundedCornerShape(22.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(22.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    TextButton(onClick = { view.renderSelection()?.let { latex = LatexRequest(page.first, it, whole = false, strokes = view.selectionStrokes()) } }) {
                        Icon(Icons.Outlined.Functions, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text("To LaTeX", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(enabled = !toTextBusy, onClick = {
                        val (pi, ink) = view.selectedStrokes() ?: return@TextButton
                        toTextBusy = true
                        SyncEvents.post("Reading the handwriting…")
                        scope.launch {
                            try {
                                val lines = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                    runCatching { com.notedrop.app.latex.HwRecognizer.readLines(ctx, ink) }
                                }.getOrElse { SyncEvents.post("Couldn't read it: ${it.message}"); return@launch }
                                val (placed, used, kept) = handPlacement(ctx, lines, note.pages[pi])
                                if (placed.isEmpty()) { SyncEvents.post("Not sure about any of it · left as handwriting"); return@launch }
                                if (view.selectedStrokes()?.first != pi) return@launch // selection changed meanwhile
                                view.replaceSelectionInk(used, placed)
                                com.notedrop.app.latex.HwLog.i("Typed", "To text: " + placed.joinToString(" | ") { it.text } + " · $kept left as ink")
                                edits++; saveAndExport()
                                SyncEvents.post("Typed" + (if (kept > 0) " · $kept left as handwriting (maths, or not sure)" else "") + " · Undo to go back")
                            } finally { toTextBusy = false }
                        }
                    }) {
                        Icon(Icons.Outlined.TextFields, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text(if (toTextBusy) "Reading…" else "To text", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = {
                        val (_, strokes) = view.selectedStrokes() ?: return@TextButton
                        val r = TableDetector.detect(strokes)
                        if (r == null) {
                            SyncEvents.post("No table lines found · circle the whole table, lines included")
                            return@TextButton
                        }
                        val used = (r.rules + r.cells.values.flatten()).map { it.id }.toSet()
                        view.replaceSelectionWithTable(TableDetector.build(r, newId()), used)
                        SyncEvents.post("Table straightened (${r.rows} × ${r.cols}) · Undo to go back")
                    }) {
                        Icon(Icons.Outlined.TableChart, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text("To table", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = {
                        val (_, strokes) = view.selectedStrokes() ?: return@TextButton
                        val color = strokes.groupingBy { it.color }.eachCount().maxByOrNull { it.value }?.key ?: penColor
                        val r = CircuitDetector.detect(strokes, color)
                        if (r == null) {
                            SyncEvents.post("No circuit found · draw the wires as long horizontal lines and circle all of it")
                            return@TextButton
                        }
                        view.replaceSelectionWithFigure(r.figure, r.consumed)
                        SyncEvents.post("Circuit straightened (${r.wires} wire${if (r.wires == 1) "" else "s"}, ${r.gates} gate${if (r.gates == 1) "" else "s"}) · Undo to go back")
                    }) {
                        Icon(Icons.Outlined.AccountTree, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text("To circuit", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = {
                        val (_, strokes) = view.selectedStrokes() ?: return@TextButton
                        if (strokes.isEmpty()) { SyncEvents.post("Lasso the axes and curves you drew"); return@TextButton }
                        // Strokes over a graph figure become its curves; otherwise look for hand-drawn axes.
                        val graph = view.selectedFigures().firstOrNull { it.kind == FigureKind.PLOT }
                        if (graph != null) {
                            val r = GraphDetector.addTo(graph, strokes)
                            if (r == null) { SyncEvents.post("No curves on the graph · draw them inside its axes"); return@TextButton }
                            view.replaceSelectedFigure(graph, r.figure, r.consumed)
                            SyncEvents.post("${r.curves} curve${if (r.curves == 1) "" else "s"} added to the graph · Undo to go back")
                            return@TextButton
                        }
                        val color = strokes.groupingBy { it.color }.eachCount().maxByOrNull { it.value }?.key ?: penColor
                        val r = GraphDetector.detect(strokes, color)
                        if (r == null) {
                            SyncEvents.post("No axes found · draw a long horizontal and a long vertical line, then lasso them with the curves")
                            return@TextButton
                        }
                        view.replaceSelectionWithFigure(r.figure, r.consumed)
                        SyncEvents.post("Graph made (${r.curves} curve${if (r.curves == 1) "" else "s"}) · labels stay handwritten · Undo to go back")
                    }) {
                        Icon(Icons.Outlined.ShowChart, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text("To graph", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = {
                        val c = view.selectionContent(); val b = view.selectionBounds()?.second
                        if (c == null || b == null) return@TextButton
                        com.notedrop.app.model.Clip.set(com.notedrop.app.model.ClipData(b.width(), b.height(), c.strokes, c.texts, c.tables, c.figures, note.title))
                        SyncEvents.post("Copied · paste it here or in any note with the paste button at the top")
                    }) {
                        Icon(Icons.Outlined.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text("Copy", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = {
                        val c = view.makeCardFromSelection() ?: return@TextButton
                        edits++
                        SyncEvents.post(if (c.back.isEmpty()) "Card made · no writing found below it for the answer" else "Card made · the writing below it is the answer")
                    }) {
                        Icon(Icons.Outlined.Style, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text("Card", fontWeight = FontWeight.SemiBold)
                    }
                    view.selectedFigure()?.let { (pi, f) ->
                        TextButton(onClick = { figureEdit = pi to f }) { Text("Edit", fontWeight = FontWeight.SemiBold) }
                    }
                    PEN_COLORS.take(5).forEach { c -> Swatch(shown(c), false, 20.dp) { view.recolorSelection(c) } }
                    SmallIcon(Icons.Outlined.DeleteOutline, "Delete", tint = MaterialTheme.colorScheme.error) { view.deleteSelection() }
                    SmallIcon(Icons.Outlined.Check, "Done") { view.dropSelection() }
                }
            }

            // Full screen: a small, unobtrusive way back.
            if (fullscreen) Row(
                Modifier.align(Alignment.TopEnd).padding(10.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.75f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallIcon(Icons.Outlined.FullscreenExit, "Exit full screen") { fullscreen = false }
            }

            androidx.compose.animation.AnimatedVisibility(hint != null && !hasSelection && quickBar == null,
                Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp).navigationBarsPadding(),
                enter = fadeIn(), exit = fadeOut()) {
                Text(
                    hint ?: "",
                    Modifier.background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.9f), RoundedCornerShape(18.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.bodySmall,
                )
            }

        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { splitOrigin = it.positionInWindow(); splitSize = it.size }) {
            val landscape = maxWidth > maxHeight
            val bv = bookView
            val showPane = bookShown && book != null && bv != null
            val totalPx = with(density) { (if (landscape) maxWidth else maxHeight).toPx() }
            val pane: @Composable (Modifier, Boolean) -> Unit = { m, floating ->
                BookPane(book!!, bv!!, bookPage, bookPins, bookPopup, pagesDark,
                    onPopup = { bookPopup = it }, onNoteThis = { p, r -> noteThis(p, r) },
                    renderBand = { ref -> view.renderBand(ref.pageIndex, ref.pin.top, ref.pin.bottom) },
                    onGoToNote = { ref -> if (floating) bookBig = false; goToNoteRef?.invoke(ref) },
                    onRemovePin = { ref -> view.removePin(ref.pin.id); bookPopup = null },
                    onFollow = { f -> com.notedrop.app.model.BookStore.update(book.id) { it.copy(follow = f) } },
                    onCoverage = { coverage = true },
                    onHide = { if (floating) { bookBig = false; bv.pending = null } else bookShown = false; notesShown = true; bookPopup = null },
                    paged = bookPaged, onPaged = { bookPaged = it; prefs.bookPaged = it },
                    notesShown = notesShown, onNotes = if (floating) null else ({ notesShown = it; bookPopup = null }), reading = reading,
                    canUndo = bookUndo.first, canRedo = bookUndo.second, onUndo = { bv.undo() }, onRedo = { bv.redo() },
                    onLaptop = if (floating) null else ({ startShare() }), modifier = m)
            }
            // Drag the bar between the book and the notes to give either more room.
            val divider: @Composable (Modifier) -> Unit = { m ->
                Box(m.background(MaterialTheme.colorScheme.surfaceContainer).pointerInput(landscape, totalPx) {
                    detectDragGestures { ch, d -> ch.consume(); split = (split + (if (landscape) d.x else d.y) / totalPx).coerceIn(0.25f, 0.75f) }
                }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(if (landscape) 4.dp else 40.dp, if (landscape) 40.dp else 4.dp)
                        .background(MaterialTheme.colorScheme.outline, RoundedCornerShape(2.dp)))
                }
            }
            val bookOnly = showPane && !notesShown
            if (landscape) Row(Modifier.fillMaxSize()) {
                if (showPane) pane(Modifier.weight(if (bookOnly) 1f else split).fillMaxHeight(), false)
                if (showPane && !bookOnly) divider(Modifier.width(12.dp).fillMaxHeight())
                if (!bookOnly) Box(Modifier.weight(if (showPane) 1f - split else 1f).fillMaxHeight().onSizeChanged { canvasSize = it }, content = canvasBody)
            } else Column(Modifier.fillMaxSize()) {
                if (showPane) pane(Modifier.weight(if (bookOnly) 1f else split).fillMaxWidth(), false)
                if (showPane && !bookOnly) divider(Modifier.height(12.dp).fillMaxWidth())
                if (!bookOnly) Box(Modifier.weight(if (showPane) 1f - split else 1f).fillMaxWidth().onSizeChanged { canvasSize = it }, content = canvasBody)
            }
            // Book on a laptop: the page open there floats small over the notes. Tap it to open it
            // large and write or highlight on it; tap outside to go back to the notes.
            if (share != null && bv != null && book != null && !bookShown) {
                if (bookBig) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f))
                        .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) {
                            bookBig = false; bookPopup = null; bv.pending = null
                        })
                    Surface(Modifier.align(Alignment.Center).fillMaxWidth(if (landscape) 0.6f else 0.92f).fillMaxHeight(0.9f),
                        shape = RoundedCornerShape(12.dp), shadowElevation = 8.dp) { pane(Modifier.fillMaxSize(), true) }
                } else {
                    Surface(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 56.dp)
                        .offset { IntOffset(miniOffset.x.toInt(), miniOffset.y.toInt()) }.size(140.dp, 190.dp),
                        shape = RoundedCornerShape(10.dp), shadowElevation = 6.dp,
                        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Box {
                            AndroidView(factory = { (bv.parent as? android.view.ViewGroup)?.removeView(bv); bv }, modifier = Modifier.fillMaxSize())
                            // Above the page: a tap opens it large, a drag moves it out of the way.
                            Box(Modifier.fillMaxSize()
                                .pointerInput(Unit) { detectDragGestures { ch, d -> ch.consume(); miniOffset += d } }
                                .clickable { bookBig = true })
                            Text("p. ${bookPage + 1}", Modifier.align(Alignment.BottomStart).padding(4.dp)
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
                                color = Color.White, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            // Quick tool wheel: S Pen button clicked while the pen hovers over the notes or the book.
            quickBar?.let { at ->
                val d = with(density) { WHEEL_SIZE.toPx() }
                val m = with(density) { 8.dp.toPx() }
                val off = IntOffset(
                    (at.x - d / 2).coerceIn(m, (splitSize.width - d - m).coerceAtLeast(m)).toInt(),
                    (at.y - d / 2).coerceIn(m, (splitSize.height - d - m).coerceAtLeast(m)).toInt(),
                )
                Popup(offset = off, onDismissRequest = { quickBar = null }, properties = PopupProperties(focusable = true)) {
                    QuickWheel(
                        tool = tool, penInk = penInk, colors = PEN_COLORS.take(6), penColor = penColor, shown = ::shown,
                        canUndo = if (quickOnBook) bookUndo.first else canUndo, canRedo = if (quickOnBook) bookUndo.second else canRedo, fullscreen = fullscreen,
                        onTool = { t, ink -> tool = t; if (ink != null) penInk = ink; quickBar = null },
                        onColor = { penColor = it; if (tool != Tool.PEN) tool = Tool.PEN; quickBar = null },
                        onUndo = { if (quickOnBook) bookView?.undo() else view.undo() }, onRedo = { if (quickOnBook) bookView?.redo() else view.redo() },
                        onPages = { sidebar = !sidebar; quickBar = null },
                        onFullscreen = { fullscreen = !fullscreen; quickBar = null },
                        onClose = { quickBar = null },
                    )
                }
            }
        }
    }

    share?.let { s ->
        if (shareDialog) LaptopDialog(s,
            onShowHere = { shareDialog = false; share = null; bookShown = true; bookView?.goTo(bookPage) },
            onStop = { shareDialog = false; share = null },
            onDismiss = { shareDialog = false })
    }

    if (coverage && book != null) CoverageDialog(book, bookPins, bookPage,
        onGo = { p -> coverage = false; bookShown = true; bookPage = p; bookView?.goTo(p) },
        onChapters = { ch -> com.notedrop.app.model.BookStore.update(book.id) { it.copy(chapters = ch) } },
        onDismiss = { coverage = false })

    if (renaming) TextPrompt("Rename note", title, "Rename", onDismiss = { renaming = false }) { t ->
        title = t.trim().ifBlank { "Untitled" }; note.title = title; edits++; renaming = false
    }

    chapterPrompt?.let { i ->
        TextPrompt(if (note.pages[i].chapter == null) "New chapter from page ${i + 1}" else "Rename chapter",
            note.pages[i].chapter ?: "Chapter ${groupPages(note).count { it.title != null } + 1}", "Save",
            onDismiss = { chapterPrompt = null }) { name ->
            note.pages[i].chapter = name.trim(); chapterPrompt = null; pagesEdited()
        }
    }

    subtopicPrompt?.let { i ->
        TextPrompt(if (note.pages[i].subtopic == null) "New subtopic from page ${i + 1}" else "Rename subtopic",
            note.pages[i].subtopic ?: "", "Save", onDismiss = { subtopicPrompt = null }) { name ->
            note.pages[i].subtopic = name.trim().ifBlank { null }; subtopicPrompt = null; pagesEdited()
        }
    }

    if (templateDialog) {
        val cur = note.pages[view.currentPageIndex()]
        TemplateDialog(
            title = "Page template", initial = cur.background, initialSpacing = cur.spacing, showPageTargets = true,
            onDismiss = { templateDialog = false },
        ) { bg, sp, target, makeDefault, _ ->
            val pages = if (target == TemplateTarget.ALL_PAGES) note.pages else listOf(cur)
            pages.filter { it.background != Background.PDF }.forEach { it.background = bg; it.spacing = sp; view.invalidatePage(it) }
            if (makeDefault) { prefs.defaultTemplate = bg.name; prefs.defaultSpacing = sp }
            edits++; templateDialog = false
        }
    }

    tagsFor?.let { i ->
        val p = note.pages.getOrNull(i)
        if (p == null) tagsFor = null else TagsDialog(
            page = p, pageNo = i + 1, hasKey = prefs.apiKey.isNotBlank(),
            known = note.pages.flatMap { it.tags() }.distinctBy { it.lowercase() },
            suggest = {
                val img = withContext(Dispatchers.Default) { view.renderPage(i) }
                LatexClient.suggestTags(prefs.apiKey, img, p.tags())
            },
            onChanged = { edits++; structure++; view.invalidate() },
            onDismiss = { tagsFor = null },
        )
    }

    if (tagAllAsk) {
        val todo = note.pages.indices.filter { note.pages[it].aiTags.isEmpty() && note.pages[it].tags().isEmpty() }
        AlertDialog(
            onDismissRequest = { tagAllAsk = false },
            icon = { Icon(Icons.Outlined.AutoAwesome, null) },
            title = { Text("Tag pages with Claude") },
            text = {
                Text(when {
                    prefs.apiKey.isBlank() -> "Add your Anthropic API key in Settings first."
                    todo.isEmpty() -> "Every page already has tags."
                    else -> "Claude adds 1–3 search keywords to each of the ${todo.size} page(s) that have no tags yet. " +
                        "That's ${todo.size} request(s) with your API key. Pages you already tagged are left alone."
                })
            },
            confirmButton = {
                if (prefs.apiKey.isNotBlank() && todo.isNotEmpty()) Button({
                    tagAllAsk = false
                    scope.launch {
                        var done = 0
                        for (i in todo) {
                            SyncEvents.post("Tagging page ${i + 1} (${done + 1} of ${todo.size})…")
                            val p = note.pages.getOrNull(i) ?: continue
                            val img = withContext(Dispatchers.Default) { view.renderPage(i) }
                            val t = runCatching { LatexClient.suggestTags(prefs.apiKey, img, p.tags()) }.getOrElse {
                                SyncEvents.post((it as? LatexClient.LatexException)?.message ?: "Tagging stopped"); return@launch
                            }
                            p.aiTags = t.take(3); done++
                            edits++; structure++; view.invalidate()
                        }
                        SyncEvents.post("Tagged $done page(s)")
                    }
                }) { Text("Tag ${todo.size} page(s)") }
                else TextButton({ tagAllAsk = false }) { Text("OK") }
            },
            dismissButton = { if (prefs.apiKey.isNotBlank() && todo.isNotEmpty()) TextButton({ tagAllAsk = false }) { Text("Cancel") } },
        )
    }

    tableDraft?.let { d ->
        TableDialog(
            table = d.table,
            onDismiss = { tableDraft = null },
            onSave = { t -> view.updateTable(d.pageIndex, d.table, t); tableDraft = null },
            onDelete = { view.updateTable(d.pageIndex, d.table, null); tableDraft = null },
        )
    }

    textReq?.let { req ->
        TextEditDialog(
            initial = req.existing?.text ?: "",
            initialSize = req.existing?.size ?: 28f,
            editing = req.existing != null,
            onDismiss = { textReq = null },
            initialLevel = req.existing?.outlineLevel(),
            onSave = { text, size, level ->
                view.putText(req.pageIndex, req.existing, text, size, req.x, req.y, headline = level != null, level = level)
                textReq = null; structure++
            },
        )
    }

    stickyReq?.let { req ->
        StickyDialog(
            existing = req.existing,
            shown = { c -> Color(if (pagesDark) Invert.keptColor(c) else c) },
            onDismiss = { stickyReq = null },
            onSave = { text, color -> view.putSticky(req.pageIndex, req.existing, text, color, req.x, req.y); stickyReq = null },
            onDelete = { view.putSticky(req.pageIndex, req.existing, "", 0, 0f, 0f, delete = true); stickyReq = null },
        )
    }

    /** An edited figure keeps its place and its scale on the page. */
    fun placeLike(old: FigureItem, new: FigureItem): FigureItem {
        val k = old.w / old.baseW
        return new.copy(id = old.id, x = old.x, y = old.y, w = new.baseW * k, h = new.baseH * k)
    }
    newFigure?.let { kind ->
        FigureEditor(kind, null, note, penColor, onDismiss = { newFigure = null }, onDelete = null) { f ->
            newFigure = null
            view.insertFigure(f)
        }
    }
    figureEdit?.let { (pi, f) ->
        if (f.kind == FigureKind.CIRCUIT) CircuitDialog(
            f, hasKey = prefs.apiKey.isNotBlank(),
            toCode = { LatexClient.circuitCode(prefs.apiKey, view.renderFigure(f)) },
            onDismiss = { figureEdit = null },
            onDelete = { view.updateFigure(pi, f, null); figureEdit = null },
        ) else FigureEditor(f.kind, f, note, penColor, onDismiss = { figureEdit = null },
            onDelete = { view.updateFigure(pi, f, null); figureEdit = null }) { nf ->
            figureEdit = null
            view.updateFigure(pi, f, placeLike(f, nf))
        }
    }
    if (sheetOpen) FormulaSheet(penColor, canSave = hasSelection, onSaveSelection = { snippetName = true }, onPick = { e ->
        sheetOpen = false
        view.insertContent(e.content, e.w, e.h)
    }, onDismiss = { sheetOpen = false })
    if (snippetName) TextPrompt("Name for the sheet", "", "Save", onDismiss = { snippetName = false }) { name ->
        snippetName = false
        val c = view.selectionContent(); val b = view.selectionBounds()?.second
        if (c != null && b != null) {
            Snippets.add(Snippet(newId(), name.trim().ifBlank { "Untitled" }, b.width(), b.height(), c.strokes, c.texts, c.tables, c.figures))
            SyncEvents.post("Saved to your formula sheet")
        }
    }

    latex?.let { req ->
        LatexDialog(
            request = req,
            prefs = prefs,
            onDismiss = { latex = null },
            onAccepted = { first, kept, model ->
                com.notedrop.app.model.TrainingData.record(ctx, req.key, note.id, req.pageIndex, req.whole, req.image,
                    req.strokes, first, kept, model)
            },
            onSaveToNote = { tex ->
                applyMath(req.pageIndex, tex)
                note.latex = note.latex + LatexSnippet(req.pageIndex, tex, System.currentTimeMillis())
                edits++
                saveAndExport()
            },
            onInsertAsText = { tex, lines ->
                val p = note.pages[req.pageIndex]
                val body = tex.lines().filterNot { it.trim().startsWith("% keywords", ignoreCase = true) }.joinToString("\n").trim()
                applyMath(req.pageIndex, tex)
                // The LaTeX goes to the note's .tex; the page gets readable text (text boxes don't render LaTeX).
                note.latex = note.latex + LatexSnippet(req.pageIndex, tex, System.currentTimeMillis())
                val text = com.notedrop.app.latex.TexText.toText(body).lines().filter { it.isNotBlank() }.joinToString("\n")
                val sel = view.selectionBounds()?.takeIf { !req.whole && it.first == req.pageIndex }?.second
                if (sel != null) {
                    // Replace the handwriting: the ink goes (Undo brings it back), the text takes its place,
                    // each line at its handwritten baseline with lowercase letters as tall as yours.
                    com.notedrop.app.render.PageRenderer.init(ctx)
                    val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = 100f; com.notedrop.app.render.PageRenderer.handFace?.let { typeface = it } }
                    val xr = android.graphics.Rect().also { paint.getTextBounds("x", 0, 1, it) }.height() / 100f
                    fun sizeFor(xh: Float) = (xh / xr).coerceIn(8f, 60f)
                    fun topFor(baseline: Float, size: Float) = baseline + paint.apply { textSize = size }.fontMetrics.top
                    val typed = text.lines()
                    val unedited = lines != null && tex.trim() == lines.joinToString("\n\n") { it.tex }.trim()
                    if (unedited) {
                        // As read: each word where its ink was; words the model isn't sure of stay handwritten.
                        val (placed, used, kept) = handPlacement(ctx, lines!!, p)
                        if (placed.isEmpty()) SyncEvents.post("Not sure about any of it · left as handwriting")
                        else {
                            view.replaceSelectionInk(used, placed)
                            if (kept > 0) SyncEvents.post("$kept left as handwriting (maths, or not sure) · Undo to go back")
                        }
                    } else {
                    view.deleteSelection()
                    if (lines != null && lines.size == typed.size) {
                        typed.zip(lines).forEach { (t, l) ->
                            val size = sizeFor(lines.minOf { it.xHeight })
                            view.putText(req.pageIndex, null, t, size, l.x0, topFor(l.baseline, size), headline = false,
                                width = (p.width - l.x0 - 10f).coerceAtLeast(200f), font = "hand")
                        }
                    } else {
                        // Edited into a different number of lines: one box at the selection, average size.
                        val size = lines?.map { it.xHeight }?.sorted()?.let { sizeFor(it[it.size / 2]) } ?: (sel.height() / typed.size * 0.55f).coerceIn(16f, 30f)
                        view.putText(req.pageIndex, null, text, size, sel.left, sel.top, headline = false,
                            width = (p.width - sel.left - 10f).coerceAtLeast(200f), font = "hand")
                    }
                    }
                } else {
                    view.putText(req.pageIndex, null, text, 22f, 60f, (p.height * 0.1f), headline = false)
                }
                edits++
                saveAndExport()
            },
        )
    }
}

/** A page's search tags, typed: your own, the ones Claude suggested, and concepts from converted maths. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagsDialog(
    page: Page, pageNo: Int, hasKey: Boolean, known: List<String>,
    suggest: suspend () -> List<String>, onChanged: () -> Unit, onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var typed by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    fun changed() { tick++; onChanged() }
    /** Adds what's typed; commas separate several tags. */
    fun add(text: String) {
        val new = text.split(',', ';', '\n').map { it.trim().removePrefix("#").trim() }.filter { it.isNotEmpty() && it.length <= 40 }
        if (new.isEmpty()) return
        page.typedTags = (page.typedTags + new).distinctBy { it.lowercase() }
        typed = ""; changed()
    }
    AlertDialog(
        onDismissRequest = { add(typed); onDismiss() },
        icon = { Icon(Icons.Outlined.Sell, null) },
        title = { Text("Tags · page $pageNo") },
        text = {
            key(tick) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.widthIn(min = 420.dp)) {
                    OutlinedTextField(typed, { typed = it }, singleLine = true,
                        placeholder = { Text("Type a tag, e.g. Rabi oscillations") },
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { add(typed) }),
                        trailingIcon = { IconButton(onClick = { add(typed) }, enabled = typed.isNotBlank()) { Icon(Icons.Outlined.Add, "Add") } })
                    // Everything this page is found by; tap one to remove it.
                    val all = page.typedTags.map { it to 0 } + page.aiTags.map { it to 1 } + page.mathTags.map { it to 2 } +
                        page.handTags.filter { it !in page.hiddenTags }.map { it to 3 }
                    if (all.isEmpty()) Text("No tags yet. They make this page easy to find from the library and sidebar search, and show in Obsidian.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        all.forEach { (t, kind) ->
                            TagChip(when (kind) { 1 -> "✦ $t"; 2 -> "∑ $t"; else -> t }) {
                                when (kind) {
                                    0 -> page.typedTags = page.typedTags - t
                                    1 -> page.aiTags = page.aiTags - t
                                    2 -> page.mathTags = page.mathTags - t
                                    else -> page.hiddenTags = page.hiddenTags + t
                                }
                                changed()
                            }
                        }
                    }
                    // Tags used on other pages of this notebook, one tap to reuse.
                    val mine = page.tags().map { it.lowercase() }.toSet()
                    val reuse = known.filter { it.lowercase() !in mine }.filter { typed.isBlank() || it.contains(typed.trim(), ignoreCase = true) }.take(12)
                    if (reuse.isNotEmpty()) {
                        Text("Used in this notebook", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            reuse.forEach { t -> SuggestionChip(onClick = { add(t) }, label = { Text("+ $t") }) }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(enabled = hasKey && !busy && page.aiTags.size < 3, onClick = {
                            busy = true; error = null
                            scope.launch {
                                runCatching { suggest() }
                                    .onSuccess { new -> page.aiTags = (page.aiTags + new).distinctBy { it.lowercase() }.take(3); changed() }
                                    .onFailure { error = (it as? com.notedrop.app.latex.LatexClient.LatexException)?.message ?: "Couldn't get suggestions" }
                                busy = false
                            }
                        }) {
                            Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                            Text(if (busy) "Asking Claude…" else "Suggest with Claude")
                        }
                        if (busy) { Spacer(Modifier.width(12.dp)); CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                    }
                    when {
                        !hasKey -> Text("Claude suggestions need your Anthropic API key (Settings). ✦ marks Claude's tags, ∑ ones from converted maths.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        error != null -> Text(error!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = { TextButton({ add(typed); onDismiss() }) { Text("Done") } },
    )
}

@Composable
private fun TagChip(text: String, onRemove: () -> Unit) {
    InputChip(selected = false, onClick = onRemove, label = { Text(text) },
        trailingIcon = { Icon(Icons.Outlined.Close, "Remove $text", Modifier.size(16.dp)) })
}

private data class TableDraft(val pageIndex: Int, val table: TableItem)

/**
 * Adds a row/column at the end (as big as the average) or removes the last one (with its
 * handwriting). Existing cells keep their size.
 */
private fun TableItem.resized(rows: Int, cols: Int): TableItem {
    var t = this
    while (t.cols < cols) {
        val k = 1f + 1f / t.cols
        t = t.copy(w = t.w * k, colEdges = t.colEdges.map { it / k } + 1f)
    }
    while (t.cols > cols && t.cols > 1) {
        val e = t.colEdges[t.colEdges.size - 2]; val last = t.cols - 1
        t = t.copy(w = t.w * e, colEdges = t.colEdges.dropLast(1).map { it / e }, ink = t.ink.filter { it.col != last })
    }
    while (t.rows < rows) {
        val k = 1f + 1f / t.rows
        t = t.copy(h = t.h * k, rowEdges = t.rowEdges.map { it / k } + 1f)
    }
    while (t.rows > rows && t.rows > 1) {
        val e = t.rowEdges[t.rowEdges.size - 2]; val last = t.rows - 1
        t = t.copy(h = t.h * e, rowEdges = t.rowEdges.dropLast(1).map { it / e }, ink = t.ink.filter { it.row != last })
    }
    return t
}

/** Rows, columns and header shading of a table; or delete it. */
@Composable
private fun TableDialog(table: TableItem, onDismiss: () -> Unit, onSave: (TableItem) -> Unit, onDelete: () -> Unit) {
    var t by remember { mutableStateOf(table) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.TableChart, null) },
        title = { Text("Table · ${t.rows} × ${t.cols}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Rows", Modifier.width(80.dp))
                    TextButton({ t = t.resized(t.rows - 1, t.cols) }, enabled = t.rows > 1) { Text("− Remove last") }
                    TextButton({ t = t.resized(t.rows + 1, t.cols) }) { Text("+ Add") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Columns", Modifier.width(80.dp))
                    TextButton({ t = t.resized(t.rows, t.cols - 1) }, enabled = t.cols > 1) { Text("− Remove last") }
                    TextButton({ t = t.resized(t.rows, t.cols + 1) }) { Text("+ Add") }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { t = t.copy(header = !t.header) }) {
                    Checkbox(t.header, { t = t.copy(header = it) }); Text("Shade the first row (header)")
                }
                Text("Removing a row or column also removes the writing in it. Move or resize the table with the lasso.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { Button({ onSave(t) }) { Text("Save") } },
        dismissButton = {
            Row {
                TextButton(onDelete) { Text("Delete table", color = MaterialTheme.colorScheme.error) }
                TextButton(onDismiss) { Text("Cancel") }
            }
        },
    )
}

private data class StickyRequest(val pageIndex: Int, val x: Float, val y: Float, val existing: Sticky?)

/** Page height that matches this tablet's screen shape (portrait), or A4. */
fun pageHeightFor(ctx: android.content.Context, prefs: Prefs): Float =
    if (prefs.pageSize == "A4") A4_HEIGHT else tabletHeight(ctx)

/**
 * A page shaped exactly like the editor area in portrait (screen height minus the status bar and
 * the 48dp toolbar, by screen width), so at fit-width one page is exactly one screen.
 */
fun tabletHeight(ctx: android.content.Context): Float {
    val res = ctx.resources
    val dm = res.displayMetrics
    val long = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
    val short = minOf(dm.widthPixels, dm.heightPixels).toFloat()
    val sbId = res.getIdentifier("status_bar_height", "dimen", "android")
    val statusBar = if (sbId > 0) res.getDimensionPixelSize(sbId).toFloat() else 24 * dm.density
    val visible = long - statusBar - 48 * dm.density
    return (PAGE_WIDTH * visible / short).coerceIn(1200f, 2400f)
}

@Composable
private fun ToolPill(tool: Tool, onTool: (Tool) -> Unit, onImage: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 3.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolButton(Icons.Outlined.Draw, "Pen", tool == Tool.PEN) { onTool(Tool.PEN) }
        ToolButton(Icons.Outlined.BorderColor, "Highlighter", tool == Tool.HIGHLIGHTER) { onTool(Tool.HIGHLIGHTER) }
        ToolButton(EraserIcon, "Eraser", tool == Tool.ERASER) { onTool(Tool.ERASER) }
        ToolButton(Icons.Outlined.HighlightAlt, "Lasso", tool == Tool.LASSO) { onTool(Tool.LASSO) }
        ToolButton(Icons.Outlined.TextFields, "Text", tool == Tool.TEXT) { onTool(Tool.TEXT) }
        ToolButton(Icons.AutoMirrored.Outlined.StickyNote2, "Sticky note", tool == Tool.STICKY) { onTool(Tool.STICKY) }
        ToolButton(Icons.Outlined.Image, "Insert image", false) { onImage() }
    }
}

private val WHEEL_SIZE = 256.dp

/** Round quick tool wheel: tools around the rim, pen colours inside, close in the middle. */
@Composable
private fun QuickWheel(
    tool: Tool, penInk: Ink, colors: List<Int>, penColor: Int, shown: (Int) -> Color,
    canUndo: Boolean, canRedo: Boolean, fullscreen: Boolean,
    onTool: (Tool, Ink?) -> Unit, onColor: (Int) -> Unit, onUndo: () -> Unit, onRedo: () -> Unit,
    onPages: () -> Unit, onFullscreen: () -> Unit, onClose: () -> Unit,
) {
    val grow = remember { Animatable(0.7f) }
    LaunchedEffect(Unit) { grow.animateTo(1f, tween(140)) }
    data class Item(val icon: ImageVector, val desc: String, val selected: Boolean, val enabled: Boolean, val onClick: () -> Unit)
    val items = listOf(
        Item(Icons.Outlined.Draw, "Pen", tool == Tool.PEN && penInk == Ink.PEN, true) { onTool(Tool.PEN, Ink.PEN) },
        Item(Icons.Outlined.Create, "Pencil", tool == Tool.PEN && penInk == Ink.PENCIL, true) { onTool(Tool.PEN, Ink.PENCIL) },
        Item(Icons.Outlined.BorderColor, "Highlighter", tool == Tool.HIGHLIGHTER, true) { onTool(Tool.HIGHLIGHTER, null) },
        Item(EraserIcon, "Eraser", tool == Tool.ERASER, true) { onTool(Tool.ERASER, null) },
        Item(Icons.Outlined.HighlightAlt, "Lasso", tool == Tool.LASSO, true) { onTool(Tool.LASSO, null) },
        Item(Icons.Outlined.TextFields, "Text box", tool == Tool.TEXT, true) { onTool(Tool.TEXT, null) },
        Item(Icons.AutoMirrored.Outlined.StickyNote2, "Sticky note", tool == Tool.STICKY, true) { onTool(Tool.STICKY, null) },
        Item(Icons.AutoMirrored.Outlined.Undo, "Undo", false, canUndo) { onUndo() },
        Item(Icons.AutoMirrored.Outlined.Redo, "Redo", false, canRedo) { onRedo() },
        Item(Icons.AutoMirrored.Outlined.ViewSidebar, "Pages", false, true) { onPages() },
        Item(if (fullscreen) Icons.Outlined.FullscreenExit else Icons.Outlined.Fullscreen, "Full screen", false, true) { onFullscreen() },
    )
    val outerR = 100.dp; val innerR = 52.dp
    Box(
        Modifier.size(WHEEL_SIZE)
            .graphicsLayer { scaleX = grow.value; scaleY = grow.value; alpha = ((grow.value - 0.7f) / 0.3f).coerceIn(0f, 1f) }
            .shadow(14.dp, CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        // Inner ring separating tools from colours.
        Box(Modifier.size(innerR * 2 + 36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest))
        items.forEachIndexed { i, it ->
            val a = Math.toRadians(-90.0 + 360.0 * i / items.size)
            Box(Modifier.offset(outerR * kotlin.math.cos(a).toFloat(), outerR * kotlin.math.sin(a).toFloat())) {
                WheelButton(it.icon, it.desc, it.selected, it.enabled, it.onClick)
            }
        }
        colors.forEachIndexed { i, c ->
            val a = Math.toRadians(-90.0 + 360.0 * i / colors.size)
            Box(Modifier.offset(innerR * kotlin.math.cos(a).toFloat(), innerR * kotlin.math.sin(a).toFloat())) {
                Swatch(shown(c), c == penColor, 24.dp) { onColor(c) }
            }
        }
        Box(
            Modifier.size(34.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Outlined.Close, "Close", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun WheelButton(icon: ImageVector, desc: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    val fg = when {
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        enabled -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
    }
    Box(
        Modifier.size(42.dp).clip(CircleShape).background(bg).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, Modifier.size(22.dp), tint = fg) }
}

@Composable
private fun StickyDialog(existing: Sticky?, shown: (Int) -> Color, onDismiss: () -> Unit, onSave: (String, Int) -> Unit, onDelete: () -> Unit) {
    var text by remember { mutableStateOf(existing?.text ?: "") }
    var color by remember { mutableIntStateOf(existing?.color ?: STICKY_COLORS[0]) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Outlined.StickyNote2, null) },
        title = { Text(if (existing == null) "Sticky note" else "Edit sticky note") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(text, { text = it }, minLines = 4, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Something important…") })
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    STICKY_COLORS.forEach { c -> Swatch(shown(c), c == color) { color = c } }
                }
                Text("You can also write on it with the pen. Lasso it to move or resize.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { Button({ onSave(text, color) }) { Text(if (existing == null) "Add" else "Save") } },
        dismissButton = {
            Row {
                if (existing != null) TextButton(onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                TextButton(onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun SmallIcon(icon: ImageVector, desc: String, enabled: Boolean = true, tint: Color = Color.Unspecified, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(40.dp)) {
        Icon(icon, desc, Modifier.size(22.dp), tint = if (tint == Color.Unspecified) LocalContentColor.current else tint)
    }
}

@Composable
private fun ToolButton(icon: ImageVector, desc: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    val fg = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        Modifier.size(36.dp).clip(CircleShape).background(bg).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, Modifier.size(20.dp), tint = fg) }
}

@Composable
private fun MenuItem(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) }, onClick = onClick, enabled = enabled,
        leadingIcon = { Icon(icon, null, Modifier.size(20.dp)) },
    )
}

@Composable
private fun Swatch(color: Color, selected: Boolean, size: Dp = 28.dp, onClick: () -> Unit) {
    Box(
        Modifier.size(size).clip(CircleShape).background(color)
            .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, CircleShape)
            .clickable(onClick = onClick),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StylePanel(
    title: String, colors: List<Int>, selected: Int, width: Float, range: ClosedFloatingPointRange<Float>,
    ink: Ink, shown: (Int) -> Color, onColor: (Int) -> Unit, onWidth: (Float) -> Unit, onInk: (Ink) -> Unit,
    recent: List<Int> = emptyList(), onPenPick: ((Int, Boolean) -> Unit)? = null,
) {
    Column(Modifier.width(if (onPenPick != null && ink != Ink.HIGHLIGHTER) 300.dp else 280.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ink == Ink.HIGHLIGHTER) Text(title, style = MaterialTheme.typography.titleSmall)
        else SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(Ink.PEN to "Pen", Ink.PENCIL to "Pencil").forEachIndexed { i, (k, label) ->
                SegmentedButton(ink == k, { onInk(k) }, SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
            }
        }
        if (onPenPick != null && ink != Ink.HIGHLIGHTER) PenColorPicker(colors, recent, selected, shown, onPenPick)
        else FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            colors.forEach { c -> Swatch(shown(c), c == selected) { onColor(c) } }
        }
        // Live preview: a wavy stroke drawn with the real renderer, light → firm pressure.
        val dark = Appearance.pagesDark()
        Canvas(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(8.dp))) {
            drawIntoCanvas { cv ->
                val nc = cv.nativeCanvas
                if (dark) nc.saveLayer(0f, 0f, size.width, size.height, Invert.paint)
                nc.drawColor(android.graphics.Color.WHITE)
                val k = 1.6f
                nc.save(); nc.scale(k, k)
                val n = 60
                val pts = FloatArray(n * 3) { 0f }
                val w = size.width / k; val h = size.height / k
                for (i in 0 until n) {
                    val t = i / (n - 1f)
                    pts[i * 3] = 12f + (w - 24f) * t
                    pts[i * 3 + 1] = h / 2 + (h * 0.22f) * kotlin.math.sin(t * 9.4f)
                    pts[i * 3 + 2] = 0.1f + 0.8f * t
                }
                PageRenderer.drawStroke(nc, ink, selected, width, pts, n)
                nc.restore()
                if (dark) nc.restore()
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Size", style = MaterialTheme.typography.labelMedium)
            Slider(width, onWidth, valueRange = range, modifier = Modifier.weight(1f).padding(start = 12.dp))
        }
    }
}

@Composable
private fun TextEditDialog(
    initial: String, initialSize: Float, editing: Boolean, initialLevel: Int?,
    onDismiss: () -> Unit, onSave: (String, Float, Int?) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    var size by remember { mutableFloatStateOf(initialSize) }
    // null = body text; 1..4 = Title 1 (chapter), 2 (subtopic), 3 (category), 4.
    var level by remember { mutableStateOf(initialLevel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing) "Edit text" else "Add text") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(text, { text = it }, minLines = if (level == null) 3 else 1, modifier = Modifier.fillMaxWidth(),
                    textStyle = LocalTextStyle.current.copy(fontWeight = if (level != null) FontWeight.Bold else FontWeight.Normal))
                Text("Title", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "1 · Chapter", 2 to "2 · Subtopic", 3 to "3 · Category", 4 to "4").forEach { (l, label) ->
                        FilterChip(level == l, { level = l; size = TITLE_SIZES[l] ?: 28f }, label = { Text(label, fontWeight = FontWeight.SemiBold) })
                    }
                }
                Text("Text", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Small" to 22f, "Medium" to 28f, "Large" to 34f).forEach { (l, s) ->
                        FilterChip(level == null && size == s, { level = null; size = s }, label = { Text(l) })
                    }
                }
                Text(if (level != null) "Titles make up the outline: the status line under the page, the contents page and the Obsidian note. " +
                        "Title 1 also starts a chapter and Title 2 a subtopic in the sidebar." else "Plain text: not part of the outline.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { Button({ onSave(text, size, level) }) { Text(if (editing && text.isBlank()) "Delete" else "Save") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

/** Copies a picked image into the note folder. Returns (file name, width, height). */
private fun copyImage(ctx: android.content.Context, uri: Uri, dir: File): Triple<String, Int, Int>? = runCatching {
    val name = "img_${System.currentTimeMillis()}.jpg"
    val out = File(dir, name)
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }
    var sample = 1
    while (opts.outWidth / sample > 2400 || opts.outHeight / sample > 2400) sample *= 2
    val bmp = ctx.contentResolver.openInputStream(uri)!!.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: return null
    out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    Triple(name, bmp.width, bmp.height).also { bmp.recycle() }
}.getOrNull()

/**
 * Status line under the page, as in reading apps: where you are (chapter › subtopic › the typed
 * headline above what you're reading), numbered like 1.2.3, and the page count, over a hairline
 * showing how far through the notebook you are. Text only: the pen and fingers pass through.
 */
@Composable
private fun ReadingStatus(
    note: Note, where: List<Section>, index: Int, total: Int, version: Int,
    onGo: (Section) -> Unit, modifier: Modifier = Modifier,
) {
    val fg = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
    // Tapping a part lists the sections under it; the page count lists the whole outline.
    var open by remember { mutableStateOf<Section?>(null) }
    var openAll by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().background(Color(deskColor()).copy(alpha = 0.72f)).navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                where.forEachIndexed { k, sec ->
                    if (k > 0) Text("›", style = MaterialTheme.typography.labelSmall, color = fg.copy(alpha = 0.5f))
                    Text(sec.label, style = MaterialTheme.typography.labelSmall, color = fg, maxLines = 1,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { open = sec }.padding(horizontal = 6.dp, vertical = 4.dp))
                }
            }
            Text("${index + 1} / $total", style = MaterialTheme.typography.labelSmall, color = fg,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { openAll = true }.padding(horizontal = 6.dp, vertical = 4.dp))
        }
        if (open != null || openAll) {
            val list = remember(open, openAll, version) { sectionsUnder(note, if (openAll) null else open) }
            val here = where.lastOrNull()
            DropdownMenu(true, { open = null; openAll = false }, shape = RoundedCornerShape(14.dp),
                modifier = Modifier.heightIn(max = 480.dp).widthIn(min = 280.dp)) {
                if (list.isEmpty()) DropdownMenuItem(text = { Text("No chapters, subtopics or headlines yet") }, onClick = { openAll = false; open = null }, enabled = false)
                list.forEach { sec ->
                    DropdownMenuItem(
                        text = {
                            Text(sec.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (sec.level < 3) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (sec == here) MaterialTheme.colorScheme.primary else Color.Unspecified)
                        },
                        trailingIcon = { Text("p.${sec.page + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                        onClick = { open = null; openAll = false; onGo(sec) },
                        modifier = Modifier.padding(start = (12 * (sec.level - 1)).dp),
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(fg.copy(alpha = 0.12f))) {
            Box(Modifier.fillMaxWidth(((index + 1f) / maxOf(total, 1)).coerceIn(0f, 1f)).fillMaxHeight()
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)))
        }
    }
}

@Composable
private fun FigureEditor(
    kind: FigureKind, existing: FigureItem?, note: Note, color: Int,
    onDismiss: () -> Unit, onDelete: (() -> Unit)?, onDone: (FigureItem) -> Unit,
) {
    when (kind) {
        FigureKind.BLOCH -> BlochDialog(existing, color, onDismiss, onDelete, onDone)
        FigureKind.PLOT -> PlotDialog(existing, color, onDismiss, onDelete, onDone)
        FigureKind.BARS -> BarsDialog(existing, color, onDismiss, onDelete, onDone)
        FigureKind.MATRIX -> MatrixDialog(existing, color, onDismiss, onDelete, onDone)
        FigureKind.LINK -> LinkDialog(note, existing, color, onDismiss, onDelete, onDone)
        FigureKind.CIRCUIT, FigureKind.CONTENTS -> {}
    }
}

/** A book's name, short enough for a label on the notes ("Foot – Atomic Physics" -> "Foot"). */
fun shortTitle(t: String): String {
    val first = t.split(Regex("\\s+[-–—:]\\s+|:\\s*")).first().trim()
    return (if (first.length in 2..18) first else t.take(16).trim() + if (t.length > 16) "…" else "")
}

/** Where to open the book on the laptop, and whether it has. */
@Composable
private fun LaptopDialog(share: com.notedrop.app.sync.BookRemote, onShowHere: () -> Unit, onStop: () -> Unit, onDismiss: () -> Unit) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    // Only while this is open: is the laptop in touch?
    var connected by remember { mutableStateOf(share.connected) }
    LaunchedEffect(share) { while (true) { connected = share.connected; delay(2000) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Laptop, null) },
        title = { Text(if (share.url == null) "Book on ${share.where}" else "Book on your laptop") },
        text = {
            if (share.url == null) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (connected) "● Connected to ${share.where}" else "○ The Mac isn't connected",
                    color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                Text("The book is open in the Science Notes Mac app. What you write here is pinned to the page open there, " +
                    "and tapping a book label on your notes turns the Mac to that page.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("On a laptop on the same Wi‑Fi, open this in a browser. It stays the same every time, so you can bookmark it:")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f)) {
                        Text(share.url ?: "", style = MaterialTheme.typography.titleMedium, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                    IconButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(share.url ?: "")) }) { Icon(Icons.Outlined.ContentCopy, "Copy") }
                }
                Text(if (connected) "● Laptop connected" else "○ Waiting for the laptop…",
                    color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Turn pages there with the arrow keys or a click. What you write here is pinned to the page open on the laptop, " +
                    "and tapping a book label on your notes turns the laptop to that page. It stops by itself after 20 minutes without the laptop. " +
                    "(If your router gives the tablet a new number, the address changes; reserving its address in the router keeps it fixed.)",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        dismissButton = {
            Row {
                TextButton(onClick = onShowHere) { Text("Show on tablet") }
                TextButton(onClick = onStop) { Text("Stop") }
            }
        },
    )
}

/**
 * Where each word read from the handwriting goes: at its own ink's left edge, on its line's baseline,
 * lowercase letters as tall as yours. Words the model isn't sure of are skipped (their ink stays).
 * Returns the text to place, the strokes it replaces, and how many words were skipped.
 */
private fun handPlacement(ctx: android.content.Context, lines: List<com.notedrop.app.latex.HwRecognizer.Line>, page: Page, fixed: Float? = null):
    Triple<List<NotebookView.Placed>, Set<Long>, Int> {
    val pageW = page.width
    PageRenderer.init(ctx)
    val hand = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = 100f; PageRenderer.handFace?.let { typeface = it } }
    val plain = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = 100f }
    val xr = android.graphics.Rect().also { hand.getTextBounds("x", 0, 1, it) }.height() / 100f
    val placed = ArrayList<NotebookView.Placed>(); val used = HashSet<Long>(); var kept = 0
    val margin = PageRenderer.rightMarginX(page) // handwriting right of the margin line stays as it is
    fun shown(w: com.notedrop.app.latex.HwRecognizer.Word) = w.text
    fun widthAt100(t: String) = PageRenderer.handWidth(t, 100f)
    // One size for the whole selection: typed words about as wide as your handwritten ones (the lower
    // quartile, so a sprawling word doesn't blow it up), but letters at most 1.4× as tall as yours.
    val sure = lines.flatMap { l -> l.words.filter { it.sure && it.plain && it.strokes.isNotEmpty() && shown(it).length >= 2 }.map { l to it } }
    val fits = sure.map { (_, w) -> (w.x1 - w.x0) / widthAt100(shown(w)) * 100f }.filter { it > 0f }.sorted()
    val xhSize = (lines.filter { it.words.isNotEmpty() }.minOfOrNull { it.xHeight } ?: 10f) / xr
    // On ruled paper the text fits the squares: tall letters fill ~3/4 of a square (a gap left at the top)
    // and each line sits on the ruled line nearest its handwriting.
    val ruled = ruling(page)
    val asc = android.graphics.Rect().also { hand.getTextBounds("lhdkbAT", 0, 7, it) }.let { -it.top / 100f }
    val size = (ruled?.let { it.second * 0.72f / asc } ?: fixed
        ?: (if (fits.isEmpty()) xhSize else minOf(fits[fits.size / 4], xhSize * 1.4f)) * 1.3f).coerceIn(10f, 60f)
    fun snap(b: Float) = ruled?.let { (o, sp) -> o + Math.round((b - o) / sp) * sp } ?: b
    hand.textSize = size; plain.textSize = size
    val gap = hand.measureText(" ")
    for (l in lines) {
        // Each handwritten line, left to right: every sure word is centred over its own ink and never runs
        // into the word before it (typed, or left handwritten); unsure words stay as ink.
        for ((inkBase, ws) in l.words.groupBy { it.baseline }) {
            val baseline = snap(inkBase)
            var end = Float.NEGATIVE_INFINITY
            for (w in ws.sortedBy { it.x0 }) {
                val text = shown(w)
                if (!w.typable || w.strokes.isEmpty() || text.isEmpty() || (margin != null && (w.x0 + w.x1) / 2 > margin)) { kept++; end = maxOf(end, w.x1); continue }
                val tw = PageRenderer.handWidth(text, size)
                val x = maxOf((w.x0 + w.x1) / 2 - tw / 2, end + gap)
                // the layout's first baseline sits |top| below y; symbols use the system font, which may reach higher
                val top = if (text.all { PageRenderer.handChar(it) }) hand.fontMetrics.top else minOf(hand.fontMetrics.top, plain.fontMetrics.top)
                placed += NotebookView.Placed(text, x, baseline + top, size, (tw + size).coerceAtMost(pageW - x - 4f).coerceAtLeast(40f), "hand", w.strokes)
                used += w.strokes; end = x + tw
            }
        }
    }
    return Triple(placed, used, kept)
}

/**
 * Type as you write: strokes of the word being written collect here. A stroke starts a new word when it
 * is on another line, well to the right, or begins at or past the word's end after a pause (close-written
 * words); after a longer pause the word is taken as finished. A finished word is read on the Tab and, if
 * both readers agree on it, replaced by text. Words they don't agree on stay as ink.
 */
private class LiveWriter(val ctx: android.content.Context, val scope: kotlinx.coroutines.CoroutineScope) {
    companion object { const val IDLE_MS = 1500L; const val REJOIN_MS = 30_000L }
    var view: NotebookView? = null
    var note: Note? = null
    private var page = -1
    private val word = ArrayList<Stroke>()
    private var last: kotlinx.coroutines.Job? = null
    private var lastUp = 0L
    private var idle: kotlinx.coroutines.Job? = null
    /** The last group's strokes that stayed handwriting (not agreed on): a word paused in the middle. */
    private var left: List<Stroke> = emptyList(); private var leftPage = -1

    fun reset() { word.clear(); join = null; page = -1; idle?.cancel() }

    private fun box(s: Stroke): android.graphics.RectF = PageRenderer.strokeBounds(s)

    fun onStroke(pi: Int, s: Stroke, downAt: Long, upAt: Long) {
        // the column right of the page's margin line (quick reference, reasons) stays handwritten
        val margin = note?.pages?.getOrNull(pi)?.let { PageRenderer.rightMarginX(it) }
        if (margin != null && box(s).centerX() > margin) return
        // a table rule or an underline isn't writing: leave it as a line, and the word in progress as it is
        if (box(s).let { com.notedrop.app.editor.LiveRules.isRuledLine(it.width(), it.height()) }) return
        idle?.cancel()
        if (pi != page) { word.clear(); join = null; page = pi }
        if (word.isNotEmpty()) {
            val b = box(s)
            val g = android.graphics.RectF(box(word[0])).also { r -> word.forEach { r.union(box(it)) } }
            val hs = word.map { box(it).height() }.filter { it >= 4f }.sorted()
            val xh = if (hs.isEmpty()) 10f else hs[(hs.size * 0.35f).toInt().coerceAtMost(hs.size - 1)]
            val pause = downAt - lastUp
            val sameLine = b.centerY() in (g.top - xh)..(g.bottom + xh)
            val wideGap = b.left > g.right + maxOf(1.2f * xh, 9f)
            // close-written words: starts at or past the end of the word, after a pause (letters inside a word follow quickly)
            // measured on your writing: between words the pen moves on 9+ units after a short lift (0.14-0.37 s);
            // inside a word, strokes that start past its end do so by at most ~7 units. A pause alone doesn't
            // end a word (you pause inside words too).
            val pausedAfter = pause >= 120 && b.left - g.right >= 9f
            val newWord = !sameLine || wideGap || pausedAfter || b.right < g.left - 2 * xh
            com.notedrop.app.latex.HwLog.i("LiveWriter", "stroke pause=${pause}ms gap=${"%.1f".format(b.left - g.right)} xh=${"%.1f".format(xh)} -> ${if (newWord) "new word" else "same word"}")
            if (newWord) { convert(pi, word.toList(), join); word.clear(); join = null }
        }
        // the start of a group may continue ink left over from a pause mid-word (it wasn't typed): read them together
        if (word.isEmpty() && left.isNotEmpty() && leftPage == pi) {
            val b = box(s); val g = android.graphics.RectF(box(left[0])).also { r -> left.forEach { r.union(box(it)) } }
            val onPage = note?.pages?.getOrNull(pi)?.strokes?.map { it.id }?.toSet() ?: emptySet()
            val still = left.filter { it.id in onPage }
            if (still.isNotEmpty() && b.centerY() in g.top..g.bottom && b.left - g.right in -2 * g.height()..9f) word.addAll(still)
        }
        // ...or continue a word typed a moment ago (a long pause mid-word, or an "s" added to it): when the
        // group is read, that word's ink is read with it
        if (word.isEmpty()) join = typedBefore(pi, s)
        left = emptyList()
        word += s; lastUp = upAt
        // a longer pause: the word is finished
        idle = scope.launch {
            kotlinx.coroutines.delay(IDLE_MS)
            if (page == pi && word.isNotEmpty()) { convert(pi, word.toList(), join); word.clear(); join = null }
        }
    }

    /** Words typed lately: the ink stroke ids each replaced, and when. */
    private val recent = ArrayList<Pair<Set<Long>, Long>>()

    /** The typed word the group being written may continue (read with it when the group is finished). */
    private var join: TextItem? = null

    /**
     * A word typed in the last 30 s that stroke [s] continues: on the same line (the middle of the stroke
     * within the word's ink, so writing on the next line below it doesn't count), starting past the
     * middle of the word and no more than 9 units after its end.
     */
    private fun typedBefore(pi: Int, s: Stroke): TextItem? {
        val now = android.os.SystemClock.uptimeMillis()
        recent.removeAll { now - it.second > REJOIN_MS }
        if (recent.isEmpty()) return null
        val p = note?.pages?.getOrNull(pi) ?: return null
        val b = box(s)
        for (t in p.texts) {
            val ink = t.ink ?: continue
            if (t.font != "hand" || ink.isEmpty() || recent.none { r -> ink.any { it.id in r.first } }) continue
            val g = android.graphics.RectF(box(ink[0])).also { r -> ink.forEach { r.union(box(it)) } }
            val textRight = t.x + PageRenderer.handWidth(t.text, t.size)
            // measured from the end of the typed text (what you see; its ink, now hidden, can reach further)
            val gap = b.left - textRight
            if (b.centerY() !in g.top..g.bottom) continue
            if (b.left < g.left + g.width() / 2 || gap > 6f) continue
            com.notedrop.app.latex.HwLog.i("LiveWriter", "may continue typed '${t.text}' (gap=${"%.1f".format(gap)})")
            return t
        }
        return null
    }

    private fun convert(pi: Int, strokes: List<Stroke>, join: TextItem?) {
        val prev = last
        last = scope.launch {
            prev?.join() // one word at a time, in order
            // a continued typed word: read again together; it's replaced only if the whole is typed,
            // otherwise it stays as it was and the new strokes are read on their own
            val p0 = note?.pages?.getOrNull(pi)
            val j = join?.takeIf { t -> p0?.texts?.any { it.id == t.id } == true }
            if (j != null) {
                val ink = j.ink!!; val ids = ink.map { it.id }.toSet()
                val lines = read(ink + strokes) ?: return@launch
                val p = note?.pages?.getOrNull(pi) ?: return@launch
                val (placed, used, _) = handPlacement(ctx, lines, p, fixedSize(p))
                // the whole must be a real word: two close-written words read as one ("Coulombrepulsion") aren't
                val whole = placed.firstOrNull { pl -> pl.inkIds.any { it in ids } }?.text
                val real = whole != null && (letters(whole) == letters(j.text) || com.notedrop.app.latex.HwSpeller.known(letters(whole)) ||
                    !com.notedrop.app.latex.HwSpeller.known(letters(j.text)))
                if (used.containsAll(ids) && real) {
                    com.notedrop.app.latex.HwLog.i("LiveWriter", "rejoin typed '${j.text}' -> " + placed.joinToString(" | ") { it.text })
                    if (word.isEmpty()) { left = strokes.filter { it.id !in used }; leftPage = pi }
                    logTyped(lines, placed)
                    repeat(20) {
                        if (view?.retype(pi, j.id, used - ids, placed) == true) { placedOk(placed, ink + strokes); return@launch }
                        kotlinx.coroutines.delay(250)
                    }
                    return@launch
                }
                com.notedrop.app.latex.HwLog.i("LiveWriter", "rejoin typed '${j.text}' not typed as a whole (${whole ?: "-"}): kept; new strokes read alone")
            }
            val lines = read(strokes) ?: return@launch
            val p = note?.pages?.getOrNull(pi) ?: return@launch
            // letters added to a typed word, read on their own: "ar" + "e" makes "are" (a word in the dictionary)
            if (j != null) {
                val w = lines.flatMap { it.words }.singleOrNull()
                val combo = w?.takeIf { it.sure && it.plain }?.let { j.text + it.text }
                if (w != null && combo != null && com.notedrop.app.latex.HwSpeller.known(letters(combo)) && p.texts.any { it.id == j.id }) {
                    val inkIds = j.ink!!.map { it.id } + w.strokes
                    val pl = NotebookView.Placed(combo, j.x, j.y, j.size, PageRenderer.handWidth(combo, j.size) + j.size, "hand", inkIds.toSet())
                    com.notedrop.app.latex.HwLog.i("LiveWriter", "added to typed '${j.text}': $combo")
                    if (word.isEmpty()) { left = strokes.filter { it.id !in w.strokes }; leftPage = pi }
                    repeat(20) {
                        if (view?.retype(pi, j.id, w.strokes, listOf(pl)) == true) { placedOk(listOf(pl), j.ink + strokes); return@launch }
                        kotlinx.coroutines.delay(250)
                    }
                    return@launch
                }
            }
            val (placed, used, _) = handPlacement(ctx, lines, p, fixedSize(p))
            if (word.isEmpty()) { left = strokes.filter { it.id !in used }; leftPage = pi }
            logTyped(lines, placed)
            if (placed.isEmpty()) return@launch
            // the pen may be down on the page right now: try again shortly
            repeat(20) {
                if (view?.replaceInk(pi, used, placed) == true) { placedOk(placed, strokes); return@launch }
                kotlinx.coroutines.delay(250)
            }
        }
    }

    private fun letters(t: String) = t.filter { it.isLetter() }.lowercase()

    private suspend fun read(strokes: List<Stroke>) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        runCatching { com.notedrop.app.latex.HwRecognizer.readLines(ctx, strokes) }.getOrNull()
    }

    private fun fixedSize(p: Page): Float? { val sizes = p.texts.filter { it.font == "hand" }.map { it.size }.sorted(); return sizes.getOrNull(sizes.size / 2) }

    private fun logTyped(lines: List<com.notedrop.app.latex.HwRecognizer.Line>, placed: List<NotebookView.Placed>) =
        com.notedrop.app.latex.HwLog.i("Typed", "live: " + (if (placed.isEmpty()) "nothing" else placed.joinToString(" | ") { it.text }) +
            " · left as ink: " + lines.flatMap { it.words }.filter { !it.typable }.joinToString(" | ") { it.tex })

    private fun placedOk(placed: List<NotebookView.Placed>, strokes: List<Stroke>) {
        val now = android.os.SystemClock.uptimeMillis(); placed.forEach { recent += it.inkIds.toSet() to now }
        com.notedrop.app.latex.HwLog.i("Placed", placed.joinToString(" | ") { pl ->
            val ink = strokes.filter { it.id in pl.inkIds }.map { box(it) }
            val g = android.graphics.RectF(ink.firstOrNull() ?: android.graphics.RectF()).also { r -> ink.forEach { r.union(it) } }
            "${pl.text} text x=${pl.x.toInt()}..${(pl.x + PageRenderer.handWidth(pl.text, pl.size)).toInt()} y=${pl.y.toInt()} size=${"%.1f".format(pl.size)} " +
                "ink x=${g.left.toInt()}..${g.right.toInt()} y=${g.top.toInt()}..${g.bottom.toInt()}" })
    }
}

/** The ruled lines of a page: (y of the first line, spacing), or null on plain and PDF pages. */
private fun ruling(page: Page): Pair<Float, Float>? {
    val sp = (if (page.spacing > 0f) page.spacing else legacySpacing(page.background)).coerceAtLeast(6f)
    return when (page.background) {
        Background.GRID, Background.DOTTED -> (page.height % sp) / 2f to sp
        Background.ENGINEERING -> ((page.height % (sp * 5)) / 2f) % sp to sp
        Background.LINED, Background.DERIVATION -> sp * 3.5f to sp
        else -> null
    }
}
