package com.notedrop.app.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notedrop.app.model.*
import com.notedrop.app.render.Invert
import com.notedrop.app.sync.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private const val ALL = "\u0000all"
/** The Books shelf (in the folder rail). */
private const val BOOKS = "\u0000books"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(onOpen: (String) -> Unit, onSettings: () -> Unit, onReview: () -> Unit = {}, onOpenBook: (String) -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { Prefs(ctx) }
    val index by NoteStore.index.collectAsStateWithLifecycle()
    var folder by remember { mutableStateOf(ALL) }
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<LibDialog?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var arxiv by remember { mutableStateOf(false) }
    val pagesDark = Appearance.pagesDark()

    val targetFolder = if (folder == ALL || folder == BOOKS) "" else folder
    val books by com.notedrop.app.model.BookStore.books.collectAsStateWithLifecycle()
    // A book: the PDF is copied in once, with a notes notebook to go beside it.
    fun addBook(uri: Uri, notesId: String?) {
        busy = "Adding the book…"
        scope.launch {
            val b = withContext(Dispatchers.IO) {
                runCatching {
                    val bg = runCatching { Background.valueOf(prefs.defaultTemplate) }.getOrDefault(Background.GRID)
                    val h = if (prefs.pageSize != "A4") tabletHeight(ctx) else A4_HEIGHT
                    com.notedrop.app.model.BookStore.import(ctx, uri, displayName(ctx, uri), targetFolder, bg, prefs.defaultSpacing, h, notesId)
                }.getOrNull()
            }
            busy = null
            if (b != null) onOpenBook(b.id) else dialog = LibDialog.Message("Couldn't open that PDF as a book.")
        }
    }
    // Then: a new notebook for its notes, or one you already have (several books can share one).
    val bookPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) dialog = LibDialog.BookNotes(uri)
    }
    val pdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            busy = "Importing PDF…"
            scope.launch {
                val note = withContext(Dispatchers.IO) {
                    runCatching { NoteStore.createFromPdf(ctx, uri, displayName(ctx, uri), targetFolder) }.getOrNull()
                }
                busy = null
                if (note != null) onOpen(note.id) else dialog = LibDialog.Message("Couldn't open that PDF.")
            }
        }
    }

    val notes = index.notes
        .filter { folder == ALL || it.folder == folder }
        .filter { query.isBlank() || it.title.contains(query, ignoreCase = true) }
        .sortedByDescending { it.modified }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    if (searching) OutlinedTextField(
                        query, { query = it }, singleLine = true, placeholder = { Text("Search titles, tags, chapters") },
                        leadingIcon = { Icon(Icons.Outlined.Search, null) }, shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.fillMaxWidth(0.7f).height(52.dp),
                    ) else Column {
                        Text("Science Notes", style = MaterialTheme.typography.headlineSmall)
                        Text(if (folder == ALL) "All notes" else folder, style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = {
                    IconButton(onClick = { searching = !searching; if (!searching) query = "" }) {
                        Icon(if (searching) Icons.Outlined.Close else Icons.Outlined.Search, "Search")
                    }
                    // Flashcards due now, across all notes.
                    val now = remember(index) { System.currentTimeMillis() }
                    val due = index.notes.sumOf { m -> m.cardsDue.count { it <= now } }
                    if (index.notes.any { it.cardsDue.isNotEmpty() }) {
                        if (due > 0) FilledTonalButton(onClick = onReview, Modifier.padding(end = 4.dp)) {
                            Icon(Icons.Outlined.Style, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Review $due")
                        } else IconButton(onClick = onReview) { Icon(Icons.Outlined.Style, "Flashcards") }
                    }
                    IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Settings") }
                },
            )
        },
        floatingActionButton = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SmallFloatingActionButton(
                    onClick = { arxiv = true },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ) { Text("arXiv", style = MaterialTheme.typography.labelSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) }
                SmallFloatingActionButton(
                    onClick = { bookPicker.launch(arrayOf("application/pdf")) },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ) { Icon(Icons.Outlined.MenuBook, "Add a book to read and take notes on") }
                SmallFloatingActionButton(
                    onClick = { pdfPicker.launch(arrayOf("application/pdf")) },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ) { Icon(Icons.Outlined.PictureAsPdf, "Import PDF") }
                ExtendedFloatingActionButton(
                    onClick = { dialog = LibDialog.NewNote },
                    icon = { Icon(Icons.Default.Add, null) }, text = { Text("New note") },
                )
            }
        },
    ) { pad ->
        BoxWithConstraints(Modifier.padding(pad).fillMaxSize()) {
            val railWidth = if (maxWidth < 700.dp) 190.dp else 240.dp
            Row(Modifier.fillMaxSize()) {
                // Folders
                LazyColumn(
                    Modifier.width(railWidth).fillMaxHeight().padding(start = 12.dp, end = 4.dp, top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    item { FolderRow(Icons.Outlined.Notes, "All notes", index.notes.size, folder == ALL) { folder = ALL } }
                    item { FolderRow(Icons.Outlined.MenuBook, "Books", books.size, folder == BOOKS) { folder = BOOKS } }
                    if (index.folders.isNotEmpty()) item {
                        Text("FOLDERS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp))
                    }
                    items(index.folders) { f ->
                        FolderRow(Icons.Outlined.Folder, f, index.notes.count { it.folder == f }, folder == f,
                            onLongClick = { dialog = LibDialog.FolderActions(f) }) { folder = f }
                    }
                    item {
                        TextButton(onClick = { dialog = LibDialog.NewFolder }, Modifier.padding(top = 8.dp, start = 4.dp)) {
                            Icon(Icons.Outlined.CreateNewFolder, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("New folder")
                        }
                    }
                }
                // Notes
                Surface(
                    Modifier.fillMaxSize().padding(end = 12.dp, bottom = 12.dp),
                    shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    if (folder == BOOKS && query.isBlank()) {
                        BooksShelf(books, pagesDark, onOpen = { onOpenBook(it.id) }, onLongClick = { dialog = LibDialog.BookActions(it) },
                            onAdd = { bookPicker.launch(arrayOf("application/pdf")) })
                    } else if (query.isNotBlank()) {
                        SearchResults(index.notes.filter { folder == ALL || it.folder == folder }, query, onOpen)
                    } else if (notes.isEmpty()) {
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Icon(Icons.Outlined.Draw, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.outline)
                            Spacer(Modifier.height(12.dp))
                            Text(if (query.isBlank()) "No notes yet" else "No matches", style = MaterialTheme.typography.titleMedium)
                            if (query.isBlank()) Text("Tap New note to start writing, or import a PDF to annotate.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(170.dp),
                            contentPadding = PaddingValues(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 140.dp),
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                            verticalArrangement = Arrangement.spacedBy(22.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(notes, key = { it.id }) { meta ->
                                NoteCard(meta, pagesDark, onClick = { onOpen(meta.id) }, onLongClick = { dialog = LibDialog.NoteActions(meta) })
                            }
                        }
                    }
                }
            }
        }
    }

    busy?.let { msg ->
        AlertDialog(onDismissRequest = {}, confirmButton = {}, text = {
            Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(); Spacer(Modifier.width(16.dp)); Text(msg) }
        })
    }

    if (arxiv) ArxivDialog(targetFolder, onDismiss = { arxiv = false }) { id -> arxiv = false; onOpen(id) }

    when (val d = dialog) {
        null -> {}
        LibDialog.NewNote -> TemplateDialog(
            title = "New note",
            initial = runCatching { Background.valueOf(prefs.defaultTemplate) }.getOrDefault(Background.GRID),
            initialSpacing = prefs.defaultSpacing,
            showPageTargets = false,
            initialTabletSize = prefs.pageSize != "A4",
            onDismiss = { dialog = null },
        ) { bg, sp, _, makeDefault, tablet ->
            if (makeDefault) { prefs.defaultTemplate = bg.name; prefs.defaultSpacing = sp; prefs.pageSize = if (tablet) "TABLET" else "A4" }
            dialog = null
            val h = if (tablet) tabletHeight(ctx) else A4_HEIGHT
            val n = NoteStore.create("Untitled ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date())}", targetFolder, bg, sp, h)
            onOpen(n.id)
        }
        is LibDialog.BookActions -> {
            var name by remember(d.book.id) { mutableStateOf(d.book.title) }
            var sure by remember(d.book.id) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                icon = { Icon(Icons.Outlined.MenuBook, null) },
                title = { Text(if (sure) "Remove this book?" else "Book") },
                text = {
                    if (sure) Text("The PDF is removed from Science Notes. Your notes notebook stays, with its labels pointing to a missing book.")
                    else Column {
                        OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Title") }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        val notes = index.notes.firstOrNull { it.id == d.book.notesId }?.title ?: "a new notebook"
                        val others = books.count { it.id != d.book.id && it.notesId == d.book.notesId }
                        ActionRow(Icons.Outlined.MenuBook, "Notes go to: $notes" + if (others > 0) " (shared with $others other book${if (others == 1) "" else "s"})" else "") {
                            dialog = LibDialog.MoveBookNotes(d.book)
                        }
                    }
                },
                confirmButton = {
                    if (sure) TextButton({ com.notedrop.app.model.BookStore.delete(d.book.id); dialog = null }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                    else TextButton({
                        if (name.isNotBlank() && name.trim() != d.book.title) com.notedrop.app.model.BookStore.update(d.book.id) { it.copy(title = name.trim()) }
                        dialog = null
                    }) { Text("Save") }
                },
                dismissButton = {
                    if (sure) TextButton({ sure = false }) { Text("Cancel") }
                    else TextButton({ sure = true }) { Text("Remove book…", color = MaterialTheme.colorScheme.error) }
                },
            )
        }
        is LibDialog.BookNotes -> NotebookChooser("Notes for this book",
            "Its notes can go to a new notebook, or to one you already have: several books can share one notebook.",
            index.notes, books, current = null, onDismiss = { dialog = null }) { id -> dialog = null; addBook(d.uri, id) }
        is LibDialog.MoveBookNotes -> NotebookChooser("Where should ${d.book.title}'s notes go?",
            "New notes on this book go to the notebook you pick. Notes it already has stay where they are, and their labels still open the book.",
            index.notes, books, current = d.book.notesId, onDismiss = { dialog = null }) { id ->
            dialog = null
            scope.launch(Dispatchers.IO) {
                val target = id ?: NoteStore.create("${d.book.title} — notes", d.book.folder,
                    runCatching { Background.valueOf(prefs.defaultTemplate) }.getOrDefault(Background.GRID), prefs.defaultSpacing,
                    if (prefs.pageSize != "A4") tabletHeight(ctx) else A4_HEIGHT).id
                com.notedrop.app.model.BookStore.moveNotes(d.book.id, target)
            }
        }
        is LibDialog.Message -> AlertDialog({ dialog = null }, confirmButton = { TextButton({ dialog = null }) { Text("OK") } }, text = { Text(d.text) })
        LibDialog.NewFolder -> TextPrompt("New folder", "", "Create", onDismiss = { dialog = null }) {
            NoteStore.addFolder(it); folder = it.trim(); dialog = null
        }
        is LibDialog.FolderActions -> AlertDialog(
            onDismissRequest = { dialog = null },
            icon = { Icon(Icons.Outlined.Folder, null) },
            title = { Text(d.name) },
            text = { Text("Delete this folder? Its notes move to All notes; nothing is deleted.") },
            confirmButton = {
                TextButton({
                    scope.launch(Dispatchers.IO) {
                        index.notes.filter { it.folder == d.name }.forEach { m ->
                            val n = NoteStore.load(m.id); n.folder = ""; NoteStore.save(n); Exporter.exportAndSync(ctx, n)
                        }
                        NoteStore.deleteFolder(d.name)
                    }
                    if (folder == d.name) folder = ALL
                    dialog = null
                }) { Text("Delete folder") }
            },
            dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } },
        )
        is LibDialog.NoteActions -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(d.meta.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    ActionRow(Icons.Outlined.Edit, "Rename") { dialog = LibDialog.Rename(d.meta) }
                    ActionRow(Icons.Outlined.DriveFileMove, "Move to folder") { dialog = LibDialog.Move(d.meta) }
                    ActionRow(Icons.Outlined.DeleteOutline, "Delete", MaterialTheme.colorScheme.error) { dialog = LibDialog.ConfirmDelete(d.meta) }
                }
            },
            confirmButton = { TextButton({ dialog = null }) { Text("Close") } },
        )
        is LibDialog.Rename -> TextPrompt("Rename note", d.meta.title, "Rename", onDismiss = { dialog = null }) { t ->
            scope.launch(Dispatchers.IO) { val n = NoteStore.load(d.meta.id); val nt = t.trim().ifBlank { "Untitled" }
                if (nt != n.title) { n.title = nt; NoteStore.save(n); Exporter.exportAndSync(ctx, n) } }
            dialog = null
        }
        is LibDialog.Move -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Move to folder") },
            text = {
                Column {
                    (listOf("") + index.folders).forEach { f ->
                        ActionRow(Icons.Outlined.Folder, if (f.isEmpty()) "No folder" else f,
                            if (f == d.meta.folder) MaterialTheme.colorScheme.primary else Color.Unspecified) {
                            scope.launch(Dispatchers.IO) { if (f != d.meta.folder) { val n = NoteStore.load(d.meta.id); n.folder = f; NoteStore.save(n); Exporter.exportAndSync(ctx, n) } }
                            dialog = null
                        }
                    }
                }
            },
            confirmButton = { TextButton({ dialog = null }) { Text("Cancel") } },
        )
        is LibDialog.ConfirmDelete -> AlertDialog(
            onDismissRequest = { dialog = null },
            icon = { Icon(Icons.Outlined.DeleteOutline, null) },
            title = { Text("Delete \"${d.meta.title}\"?") },
            text = { Text("The note and its PDF are removed from this tablet and the vault. Syncthing keeps the Mac's copy for 30 days in the vault's .stversions folder.") },
            confirmButton = {
                TextButton({
                    scope.launch(Dispatchers.IO) {
                        runCatching { Exporter.removeExport(ctx, NoteStore.load(d.meta.id)) }
                        NoteStore.delete(d.meta.id)
                    }
                    dialog = null
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } },
        )
    }
}

private sealed interface LibDialog {
    data object NewNote : LibDialog
    data class Message(val text: String) : LibDialog
    data object NewFolder : LibDialog
    data class FolderActions(val name: String) : LibDialog
    data class NoteActions(val meta: NoteMeta) : LibDialog
    data class Rename(val meta: NoteMeta) : LibDialog
    data class Move(val meta: NoteMeta) : LibDialog
    data class ConfirmDelete(val meta: NoteMeta) : LibDialog
    data class BookActions(val book: com.notedrop.app.model.Book) : LibDialog
    data class BookNotes(val uri: Uri) : LibDialog
    data class MoveBookNotes(val book: com.notedrop.app.model.Book) : LibDialog
}

/**
 * Picks the notebook a book's notes go to: a new one (null) or one in the library, with the books
 * already sharing each one shown under it. [current] is marked and can't be picked again.
 */
@Composable
private fun NotebookChooser(title: String, explain: String, notes: List<NoteMeta>, books: List<com.notedrop.app.model.Book>,
                            current: String?, onDismiss: () -> Unit, onPick: (String?) -> Unit) {
    var q by remember { mutableStateOf("") }
    val shown = notes.filter { q.isBlank() || it.title.contains(q.trim(), true) || it.folder.contains(q.trim(), true) }
        .sortedWith(compareBy<NoteMeta>({ it.id != current }, { b -> books.none { it.notesId == b.id } }, { -it.modified }))
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.MenuBook, null) },
        title = { Text(title) },
        text = {
            Column {
                Text(explain, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                ActionRow(Icons.Filled.Add, "A new notebook") { onPick(null) }
                OutlinedTextField(q, { q = it }, singleLine = true, placeholder = { Text("Find a notebook") },
                    leadingIcon = { Icon(Icons.Outlined.Search, null) }, modifier = Modifier.fillMaxWidth())
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    items(shown, key = { it.id }) { m ->
                        val with = books.filter { it.notesId == m.id }.joinToString(", ") { it.title }
                        val here = m.id == current
                        TextButton({ if (!here) onPick(m.id) }, Modifier.fillMaxWidth(), enabled = !here) {
                            Icon(Icons.Outlined.Description, null, Modifier.size(20.dp)); Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(m.title + if (here) " (now)" else "", maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = if (here) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                val sub = listOfNotNull(m.folder.ifBlank { null }, with.ifBlank { null }?.let { "notes on $it" }).joinToString(" · ")
                                if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

fun Background.label() = when (this) {
    Background.PLAIN -> "plain"; Background.LINED -> "lined"; Background.GRID -> "grid"
    Background.DOTTED -> "dotted"; Background.ENGINEERING -> "engineering"; Background.PDF -> "PDF"
    Background.DERIVATION -> "derivation"; Background.CIRCUIT -> "circuit"
}

@Composable
private fun ActionRow(icon: ImageVector, label: String, color: Color = Color.Unspecified, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        val c = if (color == Color.Unspecified) MaterialTheme.colorScheme.onSurface else color
        Icon(icon, null, Modifier.size(20.dp), tint = c); Spacer(Modifier.width(12.dp))
        Text(label, color = c, modifier = Modifier.weight(1f))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderRow(icon: ImageVector, name: String, count: Int, selected: Boolean, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val fg = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp))
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = fg)
        Spacer(Modifier.width(12.dp))
        Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = fg,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
        Text("$count", color = fg, style = MaterialTheme.typography.labelMedium)
    }
}

private val invertFilter by lazy { ColorFilter.colorMatrix(ColorMatrix(Invert.matrix.array)) }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BooksShelf(
    books: List<com.notedrop.app.model.Book>, pagesDark: Boolean,
    onOpen: (com.notedrop.app.model.Book) -> Unit, onLongClick: (com.notedrop.app.model.Book) -> Unit, onAdd: () -> Unit,
) {
    if (books.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Outlined.MenuBook, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.height(12.dp))
            Text("No books yet", style = MaterialTheme.typography.titleMedium)
            Text("Add a PDF book to read with your notes beside it. What you write is pinned to the page you're reading.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(onClick = onAdd) { Icon(Icons.Outlined.MenuBook, null); Spacer(Modifier.width(8.dp)); Text("Add a book") }
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(170.dp),
        contentPadding = PaddingValues(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 140.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(22.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(books, key = { it.id }) { b ->
            val cover by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, b.id) {
                value = withContext(Dispatchers.IO) {
                    runCatching {
                        val f = com.notedrop.app.model.BookStore.cover(b.id)
                        if (!f.exists()) com.notedrop.app.render.PdfPages(com.notedrop.app.model.BookStore.pdf(b.id)).use { p ->
                            val bmp = p.renderSync(0, 360)
                            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) }
                            bmp.recycle()
                        }
                        BitmapFactory.decodeFile(f.path)?.asImageBitmap()
                    }.getOrNull()
                }
            }
            val shape = RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp, topEnd = 8.dp, bottomEnd = 8.dp)
            Column(Modifier.combinedClickable(onClick = { onOpen(b) }, onLongClick = { onLongClick(b) })) {
                Box(Modifier.fillMaxWidth().aspectRatio(0.72f).shadow(6.dp, shape).clip(shape).background(Color.White)) {
                    cover?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, colorFilter = if (pagesDark) invertFilter else null) }
                    Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(8.dp)
                        .background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.3f), Color.Transparent))))
                }
                Spacer(Modifier.height(10.dp))
                Text(b.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${b.pageCount} pages · at p. ${b.lastPage + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NoteCard(meta: NoteMeta, pagesDark: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val thumbFile = NoteStore.thumb(meta.id)
    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, meta.modified) {
        value = withContext(Dispatchers.IO) {
            thumbFile.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }
        }
    }
    val shape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 12.dp, bottomEnd = 12.dp)
    val paper = if (pagesDark) Color(0xFF1E1F23) else Color(Appearance.paperColor())
    Column(Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        // A small book on a shelf: sheets peeking out behind multi-page notes, a soft shadow and a spine.
        Box(Modifier.fillMaxWidth().aspectRatio(0.72f)) {
            if (meta.pageCount > 1) Box(
                Modifier.matchParentSize().padding(start = 6.dp, top = 6.dp).clip(shape)
                    .background(paper.copy(alpha = 0.55f)).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape),
            )
            Box(
                Modifier.matchParentSize().padding(end = 6.dp, bottom = 6.dp)
                    .shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.3f))
                    .clip(shape).background(paper)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), shape),
            ) {
                thumb?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, colorFilter = if (pagesDark) invertFilter else null) }
                Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(5.dp)
                    .background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.18f), Color.Transparent))))
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(meta.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(meta.modified)) + " · ${meta.pageCount} p",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (meta.folder.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(meta.folder, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp))
        }
    }
}

@Composable
fun TextPrompt(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value, { value = it }, singleLine = true, modifier = Modifier.focusRequester(focus)) },
        confirmButton = { Button({ onConfirm(value.text) }, enabled = value.text.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

private fun displayName(ctx: android.content.Context, uri: Uri): String =
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0)?.removeSuffix(".pdf") else null
    } ?: "Imported PDF"

/** One search hit: a note (by title) or a page (by tag, chapter or "bookmark"). */
private data class Hit(val meta: NoteMeta, val page: Int?, val matched: List<String>)

private fun search(notes: List<NoteMeta>, query: String): List<Hit> {
    val q = query.trim().lowercase()
    val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
    fun hits(text: String) = words.all { text.lowercase().contains(it) }
    val out = ArrayList<Hit>()
    for (m in notes.sortedByDescending { it.modified }) {
        if (hits(m.title)) out += Hit(m, null, emptyList())
        for (k in m.pages) {
            val fields = k.titles + k.tags + listOfNotNull(k.chapter, k.subtopic) + (if (k.bookmarked) listOf("bookmark") else emptyList())
            val all = fields + k.math + m.title
            // Every word must appear in this page's titles/tags/chapter/maths (or the note title), and at least one in the page itself.
            if (!words.all { w -> all.any { searchMatches(it, w) } } || (fields + k.math).none { f -> words.any { searchMatches(f, it) } }) continue
            val shown = fields.filter { f -> words.any { searchMatches(f, it) } } +
                (if (words.any { searchMatches(k.math, it) }) listOf("in converted maths") else emptyList())
            out += Hit(m, k.index, shown.distinct())
        }
    }
    return out
}

@Composable
private fun SearchResults(notes: List<NoteMeta>, query: String, onOpen: (String) -> Unit) {
    val hits = remember(notes, query) { search(notes, query) }
    if (hits.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text("No matches", style = MaterialTheme.typography.titleMedium)
            Text("Searches note titles, titles (by name or number, e.g. 1.2), page tags, converted maths, chapter and subtopic names and bookmarks.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(hits) { h ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                    .combinedClickableCompat { onOpen(if (h.page == null) h.meta.id else "${h.meta.id}@${h.page}") }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(if (h.page == null) Icons.Outlined.Description else Icons.Outlined.Sell, null,
                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (h.page == null) h.meta.title else "${h.meta.title} · page ${h.page + 1}",
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (h.matched.isNotEmpty()) Text(h.matched.joinToString("  ·  "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    else Text("${h.meta.pageCount} pages", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit) = this.combinedClickable(onClick = onClick)
