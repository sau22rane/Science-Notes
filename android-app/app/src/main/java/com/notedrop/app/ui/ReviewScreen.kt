package com.notedrop.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.OpenInNew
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
import androidx.compose.ui.unit.dp
import com.notedrop.app.model.*
import com.notedrop.app.render.Invert
import com.notedrop.app.render.PageRenderer
import com.notedrop.app.render.PdfPages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

private class Due(val note: Note, val card: Card)

/** Renders a region of a page (page units) with its paper, about [targetW] px wide. */
private fun renderRegion(note: Note, page: Page, r: List<Float>, targetW: Int = 1400): Bitmap? {
    if (r.size < 4) return null
    val rect = RectF(r[0], r[1], r[2], r[3]).apply { intersect(0f, 0f, page.width, page.height) }
    if (rect.width() < 2f || rect.height() < 2f) return null
    val k = min(targetW / rect.width(), 3f)
    val bmp = Bitmap.createBitmap(max(1, (rect.width() * k).toInt()), max(1, (rect.height() * k).toInt()), Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    c.scale(k, k); c.translate(-rect.left, -rect.top)
    var pdf: PdfPages? = null
    val bg = if (page.background == Background.PDF && note.pdfFile != null) runCatching {
        pdf = PdfPages(File(NoteStore.dir(note.id), note.pdfFile!!)); pdf!!.renderSync(page.pdfPage, (page.width * k).toInt().coerceAtMost(3000))
    }.getOrNull() else null
    PageRenderer.drawBackground(c, page, bg)
    PageRenderer.drawContent(c, page, NoteStore.dir(note.id))
    bg?.recycle(); pdf?.close()
    return bmp
}

/** Flashcards due across all notes: question first, then the answer and how well you knew it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewScreen(onBack: () -> Unit, onOpenPage: (String, Int) -> Unit) {
    val scope = rememberCoroutineScope()
    var queue by remember { mutableStateOf<List<Due>?>(null) }
    var shown by remember { mutableStateOf(false) }
    var done by remember { mutableIntStateOf(0) }
    val pagesDark = Appearance.pagesDark()

    LaunchedEffect(Unit) {
        queue = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            NoteStore.index.value.notes.filter { m -> m.cardsDue.any { it <= now } }.flatMap { m ->
                val n = runCatching { NoteStore.load(m.id) }.getOrNull() ?: return@flatMap emptyList()
                n.cards.filter { it.due <= now && n.pages.any { p -> p.id == it.pageId } }.map { Due(n, it) }
            }.sortedBy { it.card.due }.take(100)
        }
    }

    val cur = queue?.firstOrNull()
    val images by produceState<Pair<Bitmap?, Bitmap?>?>(null, cur) {
        value = cur?.let { d ->
            withContext(Dispatchers.Default) {
                val page = d.note.pages.first { it.id == d.card.pageId }
                renderRegion(d.note, page, d.card.front) to renderRegion(d.note, page, d.card.back)
            }
        }
    }

    fun save(d: Due, newCard: Card?) {
        d.note.cards = d.note.cards.mapNotNull { if (it.id == d.card.id) newCard else it }
        scope.launch(Dispatchers.IO) { NoteStore.save(d.note) }
    }
    fun next(d: Due, again: Card?) {
        shown = false; done++
        queue = queue.orEmpty().drop(1).let { rest -> if (again != null && again.due - System.currentTimeMillis() < 20 * 60 * 1000L) rest + Due(d.note, again) else rest }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = {
                Column {
                    Text("Review cards")
                    queue?.let { Text("${it.size} left · $done done", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                cur?.let { d ->
                    IconButton(onClick = { onOpenPage(d.note.id, d.note.pages.indexOfFirst { it.id == d.card.pageId }) }) { Icon(Icons.Outlined.OpenInNew, "Open the page") }
                    IconButton(onClick = { save(d, null); next(d, null) }) { Icon(Icons.Outlined.DeleteOutline, "Delete this card") }
                }
            },
        )
    }) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when {
                queue == null -> CircularProgressIndicator(Modifier.padding(48.dp))
                cur == null -> {
                    Spacer(Modifier.height(80.dp))
                    Text(if (done > 0) "All done for now" else "No cards due", style = MaterialTheme.typography.headlineSmall)
                    Text("Make a card in a note: lasso a question and tap Card. The writing just below it becomes the answer.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> {
                    Text(cur.note.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    CardImage(images?.first, pagesDark)
                    if (!shown) Button(onClick = { shown = true }, Modifier.widthIn(min = 220.dp)) { Text("Show answer") }
                    else {
                        HorizontalDivider()
                        if (images?.second != null) CardImage(images?.second, pagesDark)
                        else Text("No answer area was found below the question. Open the page to check.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            listOf(Rating.AGAIN to "Again", Rating.HARD to "Hard", Rating.GOOD to "Good", Rating.EASY to "Easy").forEach { (r, label) ->
                                val nc = cur.card.reviewed(r)
                                OutlinedButton(onClick = { save(cur, nc); next(cur, if (r == Rating.AGAIN) nc else null) }) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(label, fontWeight = FontWeight.SemiBold)
                                        Text(cur.card.nextIn(r), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val invertFilter by lazy { ColorFilter.colorMatrix(ColorMatrix(Invert.matrix.array)) }

@Composable
private fun CardImage(bmp: Bitmap?, dark: Boolean) {
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.fillMaxWidth().clip(shape).background(if (dark) Color(0xFF1E1F23) else Color.White).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(8.dp),
        contentAlignment = Alignment.Center) {
        if (bmp == null) CircularProgressIndicator(Modifier.padding(24.dp))
        else Image(bmp.asImageBitmap(), null, Modifier.fillMaxWidth().heightIn(max = 520.dp), contentScale = ContentScale.Fit,
            colorFilter = if (dark) invertFilter else null)
    }
}
