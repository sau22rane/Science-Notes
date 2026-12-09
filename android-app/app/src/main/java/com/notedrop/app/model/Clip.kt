package com.notedrop.app.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * What you copied with the lasso, to paste into this note or another one: handwriting, typed
 * words (with the ink they replaced), tables and figures, with their box's top-left at 0,0.
 * Kept in files/clip.json, so it survives opening another note or restarting the app.
 */
@Serializable
data class ClipData(
    val w: Float, val h: Float,
    val strokes: List<Stroke> = emptyList(),
    val texts: List<TextItem> = emptyList(),
    val tables: List<TableItem> = emptyList(),
    val figures: List<FigureItem> = emptyList(),
    /** The note it was copied from, for the message after pasting. */
    val from: String = "",
) {
    fun content() = PageContent(strokes, emptyList(), texts, emptyList(), tables = tables, figures = figures)
    val isEmpty get() = strokes.isEmpty() && texts.isEmpty() && tables.isEmpty() && figures.isEmpty()
}

object Clip {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private fun file() = File(NoteStore.rootDir().parentFile, "clip.json")
    private val state = MutableStateFlow<ClipData?>(null)
    private var loaded = false

    /** The copied items, or null. Read from disk the first time. */
    val current: StateFlow<ClipData?> get() { load(); return state }

    @Synchronized private fun load() {
        if (loaded) return
        loaded = true
        state.value = runCatching { json.decodeFromString<ClipData>(file().readText()) }.getOrNull()?.takeIf { !it.isEmpty }
    }

    @Synchronized fun set(c: ClipData) {
        loaded = true
        state.value = c
        runCatching {
            val f = file(); val tmp = File(f.path + ".tmp")
            tmp.writeText(json.encodeToString(c)); tmp.renameTo(f)
        }
    }

    /**
     * [c] scaled by [k] about 0,0, then moved by ([ox], [oy]), every item with a new id. A typed
     * word's hidden ink moves with it, so striking the word out later brings its handwriting back
     * beside it, not where it was first written. Table cell ink is relative to its cell and stays.
     */
    fun placed(c: PageContent, k: Float, ox: Float, oy: Float, id: () -> Long = ::newId): PageContent {
        fun stroke(st: Stroke, keepId: Boolean = false): Stroke {
            val pts = st.points.copyOf()
            for (i in 0 until st.pointCount) { pts[i * 3] = ox + pts[i * 3] * k; pts[i * 3 + 1] = oy + pts[i * 3 + 1] * k }
            return Stroke(if (keepId) st.id else id(), st.ink, st.color, st.width * k, pts)
        }
        return PageContent(
            c.strokes.map { stroke(it) },
            emptyList(),
            c.texts.map { t ->
                t.copy(id = id(), x = ox + t.x * k, y = oy + t.y * k, width = t.width * k, size = t.size * k,
                    ink = t.ink?.map { stroke(it) })
            },
            emptyList(),
            tables = c.tables.map { it.copy(id = id(), x = ox + it.x * k, y = oy + it.y * k, w = it.w * k, h = it.h * k) },
            figures = c.figures.map { it.copy(id = id(), x = ox + it.x * k, y = oy + it.y * k, w = it.w * k, h = it.h * k) },
        )
    }
}
