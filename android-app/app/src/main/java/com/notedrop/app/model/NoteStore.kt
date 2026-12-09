package com.notedrop.app.model

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import java.io.File
import java.util.UUID

/**
 * Notes live in app storage:  files/notes/<id>/note.json  (+ images, imported PDF, thumb.png)
 * and an index (files/index.json) lists them for the library without loading every note.
 */
object NoteStore {
    private lateinit var root: File
    private lateinit var indexFile: File
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private val _index = MutableStateFlow(Index())
    val index: StateFlow<Index> = _index

    fun init(context: Context) {
        root = File(context.filesDir, "notes").apply { mkdirs() }
        indexFile = File(context.filesDir, "index.json")
        _index.value = runCatching { json.decodeFromString<Index>(indexFile.readText()) }.getOrDefault(Index())
    }

    fun dir(id: String) = File(root, id)
    fun rootDir(): File = root
    fun thumb(id: String) = File(dir(id), "thumb.png")

    /** Loads a note; strokes are compacted (see compactPoints), which keeps saves small and drawing light. */
    fun load(id: String): Note = synchronized(lock) {
        val text = File(dir(id), "note.json").readText()
        json.decodeFromString<Note>(text).also { n ->
            // What's on disk, so a save with nothing new can be skipped. Fingerprinting a big notebook
            // takes longer than reading it, so it's worked out in the background from the file's own
            // text (which can't change under it): the note opens without waiting, and a save (never on
            // the main thread) waits only if it isn't ready yet. If the text differs from how the app
            // would write the note now (an older format), the first save simply writes it again.
            saved[n.id] = Saved(java.util.concurrent.CompletableFuture.supplyAsync {
                keyOf(json.parseToJsonElement(text).jsonObject)
            }, n.modified, n.lastEditedPage, n.exportPath)
            n.pages.forEach { p ->
                p.strokes = p.strokes.map { it.compacted() }
                // Tags are typed now: words once read from handwritten tags become typed tags.
                if (p.handTags.isNotEmpty()) {
                    p.typedTags = (p.typedTags + p.handTags.filter { it !in p.hiddenTags }).distinctBy { it.lowercase() }
                    p.handTags = emptyList(); p.hiddenTags = emptyList()
                }
            }
        }
    }

    /**
     * A fingerprint of what a note holds, leaving out when it was last touched, the page it was
     * last written on and where it was exported: equal keys mean nothing in it changed.
     */
    fun contentKey(note: Note): String = keyOf(json.encodeToJsonElement(note).jsonObject)

    private fun keyOf(o: JsonObject): String {
        val bytes = JsonObject(o - setOf("modified", "exportPath", "lastEditedPage")).toString().toByteArray()
        return MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private class Saved(val keyF: java.util.concurrent.Future<String>, val modified: Long, val lastPage: String?, val exportPath: String?) {
        constructor(key: String, modified: Long, lastPage: String?, exportPath: String?) :
            this(java.util.concurrent.CompletableFuture.completedFuture(key), modified, lastPage, exportPath)
        val key: String get() = keyF.get()
    }
    private val saved = HashMap<String, Saved>()

    /** Writes the note, unless nothing in it changed since it was loaded or last saved. */
    fun save(note: Note): Unit = synchronized(lock) {
        // Serialised once: the same tree gives the fingerprint and the file.
        val tree = json.encodeToJsonElement(note).jsonObject
        val key = keyOf(tree)
        val prev = saved[note.id]
        if (prev != null && prev.key == key) {
            // Edited and put back (e.g. undone): it hasn't really been modified.
            note.modified = prev.modified
            if (prev.lastPage == note.lastEditedPage && prev.exportPath == note.exportPath) return
        }
        val d = dir(note.id).apply { mkdirs() }
        atomicWrite(File(d, "note.json"), tree.toString())
        val meta = NoteMeta(note.id, note.title, note.folder, note.created, note.modified, note.pages.size, note.exportPath, pageKeys(note),
            note.cards.map { it.due })
        updateIndex { idx -> idx.copy(notes = idx.notes.filter { it.id != note.id } + meta) }
        saved[note.id] = Saved(key, note.modified, note.lastEditedPage, note.exportPath)
    }

    fun create(title: String, folder: String, background: Background, spacing: Float = 0f, pageHeight: Float = A4_HEIGHT): Note {
        val now = System.currentTimeMillis()
        val note = Note(
            id = UUID.randomUUID().toString(), title = title, folder = folder,
            created = now, modified = now,
            pages = listOf(Page(UUID.randomUUID().toString(), height = pageHeight, background = background, spacing = spacing)),
        )
        save(note)
        return note
    }

    /** Copies a PDF into a new note; each PDF page becomes a page you can write on. */
    fun createFromPdf(context: Context, uri: Uri, title: String, folder: String, source: String? = null): Note {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val d = dir(id).apply { mkdirs() }
        val pdf = File(d, "source.pdf")
        context.contentResolver.openInputStream(uri)!!.use { input -> pdf.outputStream().use { input.copyTo(it) } }
        val pages = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { r ->
                (0 until r.pageCount).map { i ->
                    r.openPage(i).use { p ->
                        Page(
                            UUID.randomUUID().toString(), PAGE_WIDTH,
                            PAGE_WIDTH * p.height / p.width, Background.PDF, pdfPage = i,
                        )
                    }
                }
            }
        }
        val note = Note(id, title, folder, now, now, pages, pdfFile = pdf.name, source = source)
        save(note)
        return note
    }

    /** Records a note's export path in the index (cheap: the note itself isn't rewritten). */
    fun setIndexExportPath(id: String, path: String) = synchronized(lock) {
        val cur = _index.value.notes.firstOrNull { it.id == id } ?: return@synchronized
        if (cur.exportPath != path) updateIndex { idx -> idx.copy(notes = idx.notes.map { if (it.id == id) it.copy(exportPath = path) else it }) }
    }

    fun delete(id: String) = synchronized(lock) {
        dir(id).deleteRecursively()
        updateIndex { idx -> idx.copy(notes = idx.notes.filter { it.id != id }) }
    }

    fun addFolder(name: String) = synchronized(lock) {
        val n = name.trim()
        if (n.isNotEmpty()) updateIndex { it.copy(folders = (it.folders + n).distinct().sorted()) }
    }

    fun deleteFolder(name: String) = synchronized(lock) {
        updateIndex { it.copy(folders = it.folders - name) }
    }

    private fun updateIndex(f: (Index) -> Index) {
        val next = f(_index.value)
        atomicWrite(indexFile, json.encodeToString(next))
        _index.value = next
    }

    private fun atomicWrite(target: File, text: String) {
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) { target.delete(); tmp.renameTo(target) }
    }
}
