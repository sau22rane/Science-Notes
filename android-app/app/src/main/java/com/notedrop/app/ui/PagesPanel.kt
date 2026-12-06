package com.notedrop.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notedrop.app.model.Note
import com.notedrop.app.model.Page
import com.notedrop.app.render.Invert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val CHAPTER_COLORS = listOf(0xFF5B8DEF, 0xFFEF7B5B, 0xFF4CAF7D, 0xFFB57BE0, 0xFFE0B04C, 0xFF4CB8C4).map { Color(it) }

/** A run of pages: either before the first chapter (title null) or one chapter. */
data class PageGroup(val title: String?, val startIndex: Int, val pages: List<Int>, val collapsed: Boolean, val colorIndex: Int)

fun groupPages(note: Note): List<PageGroup> {
    val groups = ArrayList<PageGroup>()
    var current: MutableList<Int>? = null
    var title: String? = null; var start = 0; var collapsed = false; var chapterNo = -1
    fun flush() { current?.let { if (it.isNotEmpty() || title != null) groups += PageGroup(title, start, it.toList(), collapsed, maxOf(chapterNo, 0)) } }
    note.pages.forEachIndexed { i, p ->
        val ch = p.chapterTitle()
        if (ch != null || current == null) {
            flush()
            title = ch; start = i; collapsed = ch != null && p.chapterCollapsed
            if (ch != null) chapterNo++
            current = mutableListOf()
        }
        current!!.add(i)
    }
    flush()
    return groups
}

/** Pages hidden in the editor because their chapter is collapsed (never every page). */
fun hiddenPages(note: Note): Set<String> {
    val hidden = groupPages(note).filter { it.collapsed }.flatMap { g -> g.pages.map { note.pages[it].id } }.toSet()
    return if (hidden.size >= note.pages.size) hidden - note.pages.first().id else hidden
}

private val invert by lazy { ColorFilter.colorMatrix(ColorMatrix(Invert.matrix.array)) }

sealed interface PageAction {
    data class Open(val index: Int) : PageAction
    data class ToggleChapter(val startIndex: Int) : PageAction
    data class StartChapter(val index: Int) : PageAction
    data class RenameChapter(val startIndex: Int) : PageAction
    data class RemoveChapter(val startIndex: Int) : PageAction
    data class StartSubtopic(val index: Int) : PageAction
    data class RemoveSubtopic(val index: Int) : PageAction
    data class Bookmark(val index: Int) : PageAction
    data class MoveUp(val index: Int) : PageAction
    data class MoveDown(val index: Int) : PageAction
    data class Duplicate(val index: Int) : PageAction
    data class Delete(val index: Int) : PageAction
    data class Tags(val index: Int) : PageAction
}

/** Left sidebar: page thumbnails grouped by chapter (collapsible), plus a bookmarks tab. */
@Composable
fun PagesPanel(
    note: Note,
    structure: Int,
    versions: Map<String, Int>,
    current: Int,
    pagesDark: Boolean,
    thumb: (Int) -> Bitmap?,
    onAction: (PageAction) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    val groups = remember(structure) { groupPages(note) }
    var dragged by remember { mutableFloatStateOf(0f) }
    val closeDistance = with(LocalDensity.current) { 60.dp.toPx() }
    Surface(
        // Swipe the panel to the left to hide it.
        modifier.draggable(
            rememberDraggableState { dragged += it },
            Orientation.Horizontal,
            onDragStarted = { dragged = 0f },
            onDragStopped = { if (dragged < -closeDistance) onClose() },
        ),
        color = MaterialTheme.colorScheme.surfaceContainerLow, shadowElevation = 6.dp,
    ) {
        Column(Modifier.fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TabRow(tab, Modifier.weight(1f), containerColor = Color.Transparent, divider = {}) {
                    Tab(tab == 0, { tab = 0 }, text = { Text("Pages") })
                    Tab(tab == 1, { tab = 1 }, text = { Text("Bookmarks") })
                }
                IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Hide sidebar") }
            }
            HorizontalDivider()
            OutlinedTextField(
                query, { query = it }, singleLine = true,
                placeholder = { Text("Search titles, tags, chapters", style = MaterialTheme.typography.bodySmall) },
                leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(18.dp)) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, "Clear", Modifier.size(18.dp)) } },
                textStyle = MaterialTheme.typography.bodySmall, shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp).heightIn(min = 44.dp),
            )
            if (query.isNotBlank()) {
                // Matching pages, across chapters (collapsed ones included).
                val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val hits = remember(query, structure) {
                    val chapterOf = HashMap<Int, String?>()
                    var ch: String? = null
                    note.pages.forEachIndexed { i, p -> p.chapterTitle()?.let { ch = it }; chapterOf[i] = ch }
                    val subs = com.notedrop.app.model.subtopics(note)
                    val titleLabels = com.notedrop.app.model.sections(note).filter { it.textId != null }.groupBy { it.page }
                    note.pages.indices.filter { i ->
                        val p = note.pages[i]
                        val text = (p.tags() + listOfNotNull(chapterOf[i], subs[i], p.mathText.ifBlank { null }) + titleLabels[i].orEmpty().map { it.label } + (if (p.bookmarked) listOf("bookmark") else emptyList()))
                            .joinToString(" ").lowercase()
                        words.all { com.notedrop.app.model.searchMatches(text, it) }
                    }
                }
                if (hits.isEmpty()) Text("No pages match. Tags come from the Tags dialog or Claude.",
                    Modifier.padding(20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyVerticalGrid(
                    GridCells.Fixed(2), Modifier.weight(1f), contentPadding = PaddingValues(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(hits, key = { "q" + note.pages[it].id }) { i ->
                        PageThumb(note.pages[i], i, i == current, versions[note.pages[i].id] ?: 0, pagesDark, thumb, onAction, accent = null)
                    }
                }
            } else if (tab == 0) {
                LazyVerticalGrid(
                    GridCells.Fixed(2), Modifier.weight(1f), contentPadding = PaddingValues(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    groups.forEach { g ->
                        if (g.title != null) item(key = "ch${g.startIndex}", span = { GridItemSpan(maxLineSpan) }) {
                            ChapterHeader(g, onAction)
                        }
                        if (!g.collapsed) {
                            // Split the chapter at each subtopic start.
                            val runs = ArrayList<MutableList<Int>>()
                            g.pages.forEach { i -> if (runs.isEmpty() || note.pages[i].subtopicTitle() != null) runs += mutableListOf<Int>(); runs.last() += i }
                            val accent = if (g.title != null) CHAPTER_COLORS[g.colorIndex % CHAPTER_COLORS.size] else null
                            runs.forEach { run ->
                                val first = run.first()
                                note.pages[first].subtopicTitle()?.let { name ->
                                    item(key = "st" + note.pages[first].id, span = { GridItemSpan(maxLineSpan) }) {
                                        SubtopicHeader(name, first, run.size, accent ?: MaterialTheme.colorScheme.primary, onAction)
                                    }
                                }
                                items(run, key = { note.pages[it].id }) { i ->
                                    PageThumb(note.pages[i], i, i == current, versions[note.pages[i].id] ?: 0, pagesDark, thumb, onAction, accent = accent)
                                }
                            }
                        }
                    }
                }
                TextButton(onClick = { onAction(PageAction.StartChapter(current)) }, Modifier.padding(8.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.Label, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text("Start chapter at page ${current + 1}")
                }
            } else {
                val marks = note.pages.indices.filter { note.pages[it].bookmarked }
                if (marks.isEmpty()) {
                    Text("No bookmarks yet. Use the bookmark button in the toolbar, or long-press a page.",
                        Modifier.padding(20.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                LazyVerticalGrid(
                    GridCells.Fixed(2), contentPadding = PaddingValues(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(marks, key = { "b" + note.pages[it].id }) { i ->
                        PageThumb(note.pages[i], i, i == current, versions[note.pages[i].id] ?: 0, pagesDark, thumb, onAction, accent = null)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChapterHeader(g: PageGroup, onAction: (PageAction) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val color = CHAPTER_COLORS[g.colorIndex % CHAPTER_COLORS.size]
    Box {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = 0.16f))
                .combinedClickable(onClick = { onAction(PageAction.ToggleChapter(g.startIndex)) }, onLongClick = { menu = true })
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.ExpandMore, if (g.collapsed) "Show pages" else "Hide pages",
                Modifier.size(20.dp).rotate(if (g.collapsed) -90f else 0f), tint = color)
            Spacer(Modifier.width(6.dp))
            Text(g.title ?: "", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${g.pages.size}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text("Rename chapter") }, onClick = { menu = false; onAction(PageAction.RenameChapter(g.startIndex)) })
            DropdownMenuItem(text = { Text("Remove chapter (keep pages)") }, onClick = { menu = false; onAction(PageAction.RemoveChapter(g.startIndex)) })
        }
    }
}

/** A subtopic inside a chapter: an indented, lighter header. Tap opens it, long-press renames or removes it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SubtopicHeader(name: String, index: Int, count: Int, color: Color, onAction: (PageAction) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, top = 2.dp).clip(RoundedCornerShape(8.dp))
                .combinedClickable(onClick = { onAction(PageAction.Open(index)) }, onLongClick = { menu = true })
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(width = 3.dp, height = 16.dp).clip(RoundedCornerShape(2.dp)).background(color))
            Spacer(Modifier.width(8.dp))
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface)
            Text("$count", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text("Rename subtopic") }, onClick = { menu = false; onAction(PageAction.StartSubtopic(index)) })
            DropdownMenuItem(text = { Text("Remove subtopic (keep pages)") }, onClick = { menu = false; onAction(PageAction.RemoveSubtopic(index)) })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PageThumb(
    page: Page, index: Int, selected: Boolean, version: Int, pagesDark: Boolean,
    thumb: (Int) -> Bitmap?, onAction: (PageAction) -> Unit, accent: Color?,
) {
    var menu by remember { mutableStateOf(false) }
    val img by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, page.id, version, index) {
        value = withContext(Dispatchers.IO) { runCatching { thumb(index)?.asImageBitmap() }.getOrNull() }
    }
    val shape = RoundedCornerShape(8.dp)
    Box {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                .combinedClickable(onClick = { onAction(PageAction.Open(index)) }, onLongClick = { menu = true })
                .padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(page.width / page.height).clip(shape)
                    .background(if (pagesDark) Color(0xFF1E1F23) else Color(Appearance.paperColor()))
                    .border(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape),
            ) {
                img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, colorFilter = if (pagesDark) invert else null) }
                if (page.bookmarked) Icon(Icons.Filled.Bookmark, "Bookmarked", Modifier.align(Alignment.TopEnd).padding(2.dp).size(16.dp),
                    tint = Color(0xFFE5484D))
                if (accent != null) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(accent))
            }
            Text("${index + 1}", style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 3.dp))
            val tags = page.tags()
            if (tags.isNotEmpty()) Text(tags.joinToString(" · "), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text(if (page.bookmarked) "Remove bookmark" else "Bookmark") },
                leadingIcon = { Icon(Icons.Outlined.BookmarkBorder, null) }, onClick = { menu = false; onAction(PageAction.Bookmark(index)) })
            DropdownMenuItem(text = { Text("Tags…") },
                leadingIcon = { Icon(Icons.Outlined.Sell, null) }, onClick = { menu = false; onAction(PageAction.Tags(index)) })
            DropdownMenuItem(text = { Text("Start chapter here") },
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Label, null) }, onClick = { menu = false; onAction(PageAction.StartChapter(index)) })
            DropdownMenuItem(text = { Text(if (page.subtopic == null) "Start subtopic here" else "Rename subtopic") },
                leadingIcon = { Icon(Icons.Outlined.SubdirectoryArrowRight, null) }, onClick = { menu = false; onAction(PageAction.StartSubtopic(index)) })
            DropdownMenuItem(text = { Text("Move up") }, leadingIcon = { Icon(Icons.Outlined.ArrowUpward, null) },
                onClick = { menu = false; onAction(PageAction.MoveUp(index)) })
            DropdownMenuItem(text = { Text("Move down") }, leadingIcon = { Icon(Icons.Outlined.ArrowDownward, null) },
                onClick = { menu = false; onAction(PageAction.MoveDown(index)) })
            DropdownMenuItem(text = { Text("Duplicate") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                onClick = { menu = false; onAction(PageAction.Duplicate(index)) })
            DropdownMenuItem(text = { Text("Delete page", color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                onClick = { menu = false; onAction(PageAction.Delete(index)) })
        }
    }
}

/** Notebook-style tabs on the right edge: one per chapter, plus bookmarked pages. */
@Composable
fun EdgeTabs(note: Note, structure: Int, current: Int, onOpen: (Int) -> Unit, modifier: Modifier = Modifier) {
    val groups = remember(structure) { groupPages(note).filter { it.title != null } }
    val marks = remember(structure) { note.pages.indices.filter { note.pages[it].bookmarked } }
    if (groups.isEmpty() && marks.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        groups.forEach { g ->
            val color = CHAPTER_COLORS[g.colorIndex % CHAPTER_COLORS.size]
            val inside = current in g.startIndex until g.startIndex + maxOf(g.pages.size, 1)
            val subs = if (inside) g.pages.filter { note.pages[it].subtopicTitle() != null } else emptyList()
            Text(
                g.title ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall, color = Color.White, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.widthIn(max = if (inside) 140.dp else 96.dp)
                    .clip(RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp))
                    .background(if (inside) color else color.copy(alpha = 0.75f))
                    .clickable { onOpen(g.startIndex) }
                    .padding(start = 10.dp, end = if (inside) 14.dp else 8.dp, top = 6.dp, bottom = 6.dp),
            )
            // The current chapter's subtopics hang below its tab, the one you're in highlighted.
            val curSub = subs.lastOrNull { it <= current }
            subs.forEach { i ->
                Text(
                    note.pages[i].subtopicTitle() ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall, color = if (i == curSub) Color.White else color,
                    modifier = Modifier.widthIn(max = 120.dp)
                        .clip(RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp))
                        .background(if (i == curSub) color.copy(alpha = 0.85f) else color.copy(alpha = 0.16f))
                        .clickable { onOpen(i) }
                        .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                )
            }
        }
        marks.forEach { i ->
            Row(
                Modifier.clip(RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp))
                    .background(Color(0xFFE5484D).copy(alpha = if (i == current) 1f else 0.8f))
                    .clickable { onOpen(i) }.padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Bookmark, null, Modifier.size(14.dp), tint = Color.White)
                Text(" ${i + 1}", style = MaterialTheme.typography.labelSmall, color = Color.White)
            }
        }
    }
}
