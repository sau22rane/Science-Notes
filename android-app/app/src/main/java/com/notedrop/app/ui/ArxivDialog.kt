package com.notedrop.app.ui

import android.content.Context
import android.net.Uri
import android.util.Xml
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notedrop.app.model.Note
import com.notedrop.app.model.NoteStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class ArxivPaper(val id: String, val title: String, val authors: List<String>, val year: String, val summary: String)

/** arXiv's public API: search, and fetching a paper's PDF. Only what you type is sent, and only to arxiv.org. */
object Arxiv {
    private val ID = Regex("""(\d{4}\.\d{4,5})(v\d+)?|([a-z\-]+(\.[A-Z]{2})?/\d{7})(v\d+)?""")

    /** An arXiv id in text such as "2101.01234", "arXiv:2101.01234v2" or an arxiv.org link. */
    fun idIn(text: String): String? = ID.find(text.trim())?.value

    private fun get(url: String, timeout: Int = 20000): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeout; readTimeout = timeout * 3
            setRequestProperty("User-Agent", "ScienceNotes/1.0 (Android notes app)")
            instanceFollowRedirects = true
        }

    fun search(query: String): List<ArxivPaper> {
        val id = idIn(query)
        val url = if (id != null && query.trim().length <= id.length + 30)
            "https://export.arxiv.org/api/query?id_list=${URLEncoder.encode(id, "UTF-8")}"
        else "https://export.arxiv.org/api/query?search_query=${URLEncoder.encode("all:" + query.trim(), "UTF-8")}&max_results=20&sortBy=relevance"
        val conn = get(url)
        try {
            if (conn.responseCode !in 200..299) throw java.io.IOException("arXiv answered ${conn.responseCode}")
            return conn.inputStream.use { parse(it) }
        } finally { conn.disconnect() }
    }

    private fun parse(input: java.io.InputStream): List<ArxivPaper> {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(input, "UTF-8")
        val out = ArrayList<ArxivPaper>()
        var inEntry = false
        var id = ""; var title = ""; var year = ""; var summary = ""; val authors = ArrayList<String>()
        var tag = ""
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = p.name
                    if (tag == "entry") { inEntry = true; id = ""; title = ""; year = ""; summary = ""; authors.clear() }
                }
                XmlPullParser.TEXT -> if (inEntry) {
                    val t = p.text ?: ""
                    when (tag) {
                        "id" -> id += t
                        "title" -> title += t
                        "published" -> if (year.isEmpty()) year = t.trim().take(4)
                        "summary" -> summary += t
                        "name" -> authors += t.trim()
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (p.name == "entry") {
                        inEntry = false
                        val pid = id.trim().substringAfter("/abs/").ifBlank { null }
                        if (pid != null && !id.contains("/api/errors"))
                            out += ArxivPaper(pid, title.replace(Regex("\\s+"), " ").trim(), authors.toList(), year, summary.replace(Regex("\\s+"), " ").trim())
                    }
                    tag = ""
                }
            }
        }
        return out
    }

    /** Downloads the PDF and makes a note from it, remembering where it came from. */
    fun import(ctx: Context, paper: ArxivPaper, folder: String): Note {
        val f = File(ctx.cacheDir, "arxiv-${paper.id.replace('/', '_')}.pdf")
        val conn = get("https://arxiv.org/pdf/${paper.id}", 30000)
        try {
            if (conn.responseCode !in 200..299) throw java.io.IOException("arXiv answered ${conn.responseCode}")
            conn.inputStream.use { input -> f.outputStream().use { input.copyTo(it) } }
        } finally { conn.disconnect() }
        try {
            val title = paper.title.take(120).ifBlank { "arXiv ${paper.id}" }
            return NoteStore.createFromPdf(ctx, Uri.fromFile(f), title, folder, source = "arXiv:${paper.id}")
        } finally { f.delete() }
    }
}

@Composable
fun ArxivDialog(folder: String, onDismiss: () -> Unit, onOpened: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<ArxivPaper>?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun search() {
        if (query.isBlank() || busy != null) return
        busy = "Searching arXiv…"; error = null
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { Arxiv.search(query) } }
                .onSuccess { results = it; if (it.isEmpty()) error = "Nothing found" }
                .onFailure { error = "Couldn't reach arXiv (${it.message ?: "no connection"})" }
            busy = null
        }
    }
    AlertDialog(
        onDismissRequest = { if (busy == null) onDismiss() },
        title = { Text("Import from arXiv") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.heightIn(max = 560.dp)) {
                OutlinedTextField(query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Search words, or an arXiv id / link such as 2101.01234") },
                    trailingIcon = { IconButton(onClick = ::search) { Icon(Icons.Outlined.Search, "Search") } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { search() }))
                busy?.let { Row { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text(it) } }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(results.orEmpty(), key = { it.id }) { p ->
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = busy == null) {
                            busy = "Downloading ${p.id}…"; error = null
                            scope.launch {
                                runCatching { withContext(Dispatchers.IO) { Arxiv.import(ctx, p, folder) } }
                                    .onSuccess { busy = null; onOpened(it.id) }
                                    .onFailure { busy = null; error = "Couldn't download the PDF (${it.message ?: "no connection"})" }
                            }
                        }.padding(10.dp)) {
                            Text(p.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(listOf(p.authors.take(3).joinToString(", ") + if (p.authors.size > 3) " et al." else "", p.year, p.id).filter { it.isNotBlank() }.joinToString(" · "),
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(p.summary, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Text("Tap a paper to download it as a note you can write on. Only your search is sent, to arxiv.org. In the note, ⋮ › Open this page on arXiv goes back to the original.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, enabled = busy == null) { Text("Close") } },
        modifier = Modifier.widthIn(min = 640.dp),
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    )
}
