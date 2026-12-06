package com.notedrop.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.notedrop.app.editor.BookView
import com.notedrop.app.model.Book
import com.notedrop.app.model.BookChapter
import com.notedrop.app.model.PinRef
import com.notedrop.app.render.Invert

/** Something to show in the book pane: the "Note this" button, or the notes on a page. */
sealed class BookPopup {
    data class Passage(val page: Int, val rect: List<Float>, val x: Float, val y: Float) : BookPopup()
    data class Peek(val page: Int, val focus: Long?, val x: Float, val y: Float) : BookPopup()
}

/** The book beside the notes: a slim header and the pages. */
@Composable
fun BookPane(
    book: Book, view: BookView, page: Int, pins: Map<Int, List<PinRef>>, popup: BookPopup?, pagesDark: Boolean,
    onPopup: (BookPopup?) -> Unit,
    onNoteThis: (Int, List<Float>) -> Unit,
    renderBand: (PinRef) -> Bitmap?,
    onGoToNote: (PinRef) -> Unit,
    onRemovePin: (PinRef) -> Unit,
    onFollow: (Boolean) -> Unit,
    onCoverage: () -> Unit,
    onHide: () -> Unit,
    paged: Boolean, onPaged: (Boolean) -> Unit,
    notesShown: Boolean, onNotes: ((Boolean) -> Unit)?,
    canUndo: Boolean = false, canRedo: Boolean = false, onUndo: () -> Unit = {}, onRedo: () -> Unit = {},
    /** Reading mode: the notes can follow the book's pages. */
    reading: Boolean = false,
    /** Show the book on a laptop instead (over Wi‑Fi). */
    onLaptop: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest)) {
        Row(
            Modifier.fillMaxWidth().height(40.dp).background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.MenuBook, null, Modifier.padding(horizontal = 6.dp).size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(book.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val ch = book.chapters.filter { it.page <= page }.maxByOrNull { it.page }
                Text("p. ${page + 1} of ${book.pageCount}" + (ch?.let { " · ${it.title}" } ?: ""),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (reading) FilterChip(book.follow, { onFollow(!book.follow) }, label = { Text("Follow") },
                leadingIcon = { Icon(if (book.follow) Icons.Outlined.Link else Icons.Outlined.LinkOff, null, Modifier.size(16.dp)) },
                modifier = Modifier.height(30.dp))
            // Undo / redo writing and highlighting on the book.
            if (canUndo || canRedo) {
                IconButton(onClick = onUndo, Modifier.size(36.dp), enabled = canUndo) { Icon(Icons.AutoMirrored.Outlined.Undo, "Undo on the book", Modifier.size(20.dp)) }
                IconButton(onClick = onRedo, Modifier.size(36.dp), enabled = canRedo) { Icon(Icons.AutoMirrored.Outlined.Redo, "Redo on the book", Modifier.size(20.dp)) }
            }
            // Turn pages like a book, or scroll.
            IconButton(onClick = { onPaged(!paged) }, Modifier.size(36.dp)) {
                Icon(if (paged) Icons.Outlined.AutoStories else Icons.Outlined.ViewAgenda,
                    if (paged) "Turning pages · tap to scroll" else "Scrolling · tap to turn pages", Modifier.size(20.dp))
            }
            // Hide the notes to read the book alone (two pages side by side when there's room).
            if (onNotes != null) IconButton(onClick = { onNotes(!notesShown) }, Modifier.size(36.dp)) {
                Icon(Icons.Outlined.EditNote, if (notesShown) "Hide the notes" else "Show the notes", Modifier.size(20.dp),
                    tint = if (notesShown) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onCoverage, Modifier.size(36.dp)) { Icon(Icons.Outlined.GridView, "Coverage", Modifier.size(20.dp)) }
            if (onLaptop != null) IconButton(onClick = onLaptop, Modifier.size(36.dp)) { Icon(Icons.Outlined.Laptop, "Show the book on a laptop", Modifier.size(20.dp)) }
            IconButton(onClick = onHide, Modifier.size(36.dp)) { Icon(Icons.Outlined.Close, "Hide the book", Modifier.size(20.dp)) }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // The view may still be in the floating page (book on a laptop): take it from there.
            AndroidView(factory = { (view.parent as? android.view.ViewGroup)?.removeView(view); view }, modifier = Modifier.fillMaxSize())
            when (val p = popup) {
                is BookPopup.Passage -> Popup(offset = IntOffset(p.x.toInt(), p.y.toInt() + 12), onDismissRequest = { view.pending = null; onPopup(null) },
                    properties = PopupProperties(focusable = false)) {
                    Surface(shape = RoundedCornerShape(20.dp), shadowElevation = 6.dp, color = MaterialTheme.colorScheme.inverseSurface) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
                            TextButton(onClick = { onNoteThis(p.page, p.rect); onPopup(null) }) {
                                Icon(Icons.Outlined.EditNote, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.inverseOnSurface)
                                Spacer(Modifier.width(6.dp)); Text("Note this", color = MaterialTheme.colorScheme.inverseOnSurface)
                            }
                            IconButton(onClick = { view.pending = null; onPopup(null) }, Modifier.size(32.dp)) {
                                Icon(Icons.Outlined.Close, "Cancel", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.inverseOnSurface)
                            }
                        }
                    }
                }
                is BookPopup.Peek -> {
                    val list = pins[p.page].orEmpty().sortedWith(compareBy({ it.pin.id != p.focus }, { it.pageIndex }, { it.pin.top }))
                    if (list.isEmpty()) LaunchedEffect(Unit) { onPopup(null) }
                    else Popup(alignment = Alignment.TopCenter, offset = IntOffset(0, 60), onDismissRequest = { onPopup(null) },
                        properties = PopupProperties(focusable = true)) {
                        Surface(shape = RoundedCornerShape(18.dp), shadowElevation = 10.dp, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.widthIn(max = 460.dp).heightIn(max = 520.dp)) {
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Your notes on p. ${p.page + 1}", style = MaterialTheme.typography.titleSmall)
                                list.forEach { ref ->
                                    val bmp = remember(ref) { renderBand(ref) }
                                    Column(Modifier.clip(RoundedCornerShape(12.dp))
                                        .border(if (ref.pin.id == p.focus) 2.dp else 1.dp,
                                            if (ref.pin.id == p.focus) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                                        .clickable { onGoToNote(ref); onPopup(null) }) {
                                        bmp?.let {
                                            Image(it.asImageBitmap(), null, contentScale = ContentScale.FillWidth,
                                                colorFilter = if (pagesDark) ColorFilter.colorMatrix(ColorMatrix(Invert.matrix.array)) else null,
                                                modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).background(Color.White))
                                        }
                                        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text((if (ref.pin.rect != null) "Passage · " else "") + "notes p. ${ref.pageIndex + 1}",
                                                style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                                            if (ref.pin.rect != null) TextButton(onClick = { onRemovePin(ref) }) { Text("Remove highlight") }
                                            TextButton(onClick = { onGoToNote(ref); onPopup(null) }) { Text("Go to note") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                null -> {}
            }
        }
    }
}

/**
 * Which pages of the book have notes, by chapter (chapters you mark yourself). Tap a page to go
 * there; mark where a chapter starts.
 */
@Composable
fun CoverageDialog(
    book: Book, pins: Map<Int, List<PinRef>>, current: Int,
    onGo: (Int) -> Unit, onChapters: (List<BookChapter>) -> Unit, onDismiss: () -> Unit,
) {
    var naming by remember { mutableStateOf(false) }
    val chapters = book.chapters.sortedBy { it.page }
    val noted = pins.keys.count { it in 0 until book.pageCount }
    // Sections: before the first chapter, then each chapter to the next.
    val sections = buildList {
        val starts = chapters.map { it.page to it.title }
        if (starts.isEmpty() || starts.first().first > 0) add(Triple("", 0, (starts.firstOrNull()?.first ?: book.pageCount) - 1))
        starts.forEachIndexed { i, (p, t) -> add(Triple(t, p, (starts.getOrNull(i + 1)?.first ?: book.pageCount) - 1)) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.GridView, null) },
        title = { Text("Notes on ${book.title}") },
        text = {
            Column(Modifier.heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val touched = sections.count { (_, a, b) -> (a..b).any { pins.containsKey(it) } }
                Text("Notes on $noted of ${book.pageCount} pages" + if (chapters.isNotEmpty()) " · ${touched} of ${sections.size} chapters started" else "",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyVerticalGrid(GridCells.Adaptive(40.dp), Modifier.weight(1f, fill = false),
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    sections.forEach { (title, a, b) ->
                        if (title.isNotEmpty() || chapters.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                            val n = (a..b).count { pins.containsKey(it) }
                            Text((title.ifEmpty { "Front matter" }) + "  ·  p. ${a + 1}–${b + 1}  ·  $n with notes",
                                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                        }
                        items((a..b).toList(), key = { it }) { i ->
                            val n = pins[i]?.size ?: 0
                            val bg = when {
                                n >= 3 -> MaterialTheme.colorScheme.primary
                                n > 0 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                else -> MaterialTheme.colorScheme.surfaceContainerHighest
                            }
                            Box(Modifier.size(40.dp).clip(RoundedCornerShape(6.dp)).background(bg)
                                .then(if (i == current) Modifier.border(2.dp, MaterialTheme.colorScheme.tertiary, RoundedCornerShape(6.dp)) else Modifier)
                                .clickable { onGo(i) }, contentAlignment = Alignment.Center) {
                                Text("${i + 1}", style = MaterialTheme.typography.labelSmall,
                                    color = if (n > 0) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (chapters.isNotEmpty()) Text("To remove a chapter, go to its first page and save it with an empty name.",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Done") } },
        dismissButton = { TextButton({ naming = true }) { Text("Chapter starts at p. ${current + 1}…") } },
    )
    if (naming) TextPrompt("Chapter starting at p. ${current + 1}", chapters.firstOrNull { it.page == current }?.title ?: "", "Save",
        onDismiss = { naming = false }) { name ->
        val rest = chapters.filter { it.page != current }
        onChapters(if (name.isBlank()) rest else (rest + BookChapter(current, name.trim())).sortedBy { it.page })
        naming = false
    }
}
