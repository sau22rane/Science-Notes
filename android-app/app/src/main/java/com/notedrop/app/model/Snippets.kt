package com.notedrop.app.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** A formula-sheet entry you saved from a lasso selection: items with their box's top-left at 0,0. */
@Serializable
data class Snippet(
    val id: Long, val name: String, val w: Float, val h: Float,
    val strokes: List<Stroke> = emptyList(),
    val texts: List<TextItem> = emptyList(),
    val tables: List<TableItem> = emptyList(),
    val figures: List<FigureItem> = emptyList(),
) {
    fun content() = PageContent(strokes, emptyList(), texts, emptyList(), tables = tables, figures = figures)
}

@Serializable
private data class SnippetFile(val snippets: List<Snippet> = emptyList())

/** Your own formula-sheet entries, shared by every note (files/snippets.json). */
object Snippets {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private fun file() = File(NoteStore.rootDir().parentFile, "snippets.json")

    @Synchronized fun all(): List<Snippet> =
        runCatching { json.decodeFromString<SnippetFile>(file().readText()).snippets }.getOrDefault(emptyList())

    @Synchronized fun add(s: Snippet) = write(all() + s)
    @Synchronized fun remove(id: Long) = write(all().filter { it.id != id })

    private fun write(list: List<Snippet>) {
        val f = file(); val tmp = File(f.path + ".tmp")
        tmp.writeText(json.encodeToString(SnippetFile(list))); tmp.renameTo(f)
    }
}
