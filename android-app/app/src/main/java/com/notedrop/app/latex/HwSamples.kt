package com.notedrop.app.latex

import android.content.Context
import com.notedrop.app.model.Stroke
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Handwriting the app didn't get right, with its ink, for fine-tuning the model later
 * (files/hwsamples/<date>.jsonl, one JSON object per line):
 *  - "missed": a piece of handwriting where some word wasn't typed: our reading, ML Kit's, and per word
 *    whether it was typed. ML Kit's text is a first guess at the label where the two disagree.
 *  - "removed": a typed word you then erased, scribbled away or struck out: the typed text was likely
 *    wrong (or you just rewrote it), with the ink it replaced.
 * Points are x, y, pressure in page units. A day's file stops at 20 MB; files older than 180 days are deleted.
 */
object HwSamples {
    @Volatile private var dir: File? = null
    private val io = Executors.newSingleThreadExecutor()
    private val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
    /** Ink already saved as removed (an erased word is erased letter by letter: saved once). */
    private val removedInk = HashSet<Long>()

    fun init(ctx: Context) {
        if (dir != null) return
        val d = File(ctx.applicationContext.filesDir, "hwsamples").apply { mkdirs() }
        dir = d
        io.execute {
            val cutoff = System.currentTimeMillis() - 180L * 24 * 3600 * 1000
            d.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        }
    }

    private fun ink(strokes: List<Stroke>): JsonArray = buildJsonArray {
        for (s in strokes) add(buildJsonObject {
            put("id", s.id)
            put("p", JsonArray(s.points.map { JsonPrimitive(Math.round(it * 10) / 10.0) }))
        })
    }

    private fun write(o: kotlinx.serialization.json.JsonObject) {
        val d = dir ?: return
        val now = Date()
        io.execute {
            runCatching {
                val f = File(d, day.format(now) + ".jsonl")
                if (f.length() < 20_000_000) f.appendText(o.toString() + "\n")
            }
        }
    }

    /** A read where some word wasn't typed. */
    fun missed(strokes: List<Stroke>, words: List<HwRecognizer.Word>, ml: String?) {
        if (words.all { it.typable } && words.isNotEmpty()) return
        write(buildJsonObject {
            put("kind", "missed"); put("time", time.format(Date()))
            put("ours", words.joinToString(" ") { it.tex }); ml?.let { put("mlkit", it) }
            put("words", buildJsonArray { for (w in words) add(buildJsonObject {
                put("tex", w.tex); put("typed", w.typable); w.agreed?.let { put("agreed", it) }; put("conf", Math.round(w.conf * 100) / 100.0)
                put("strokes", JsonArray(w.strokes.map { JsonPrimitive(it) }))
            }) })
            put("ink", ink(strokes))
        })
    }

    /** A typed word taken away again ([how]: erased, scribbled, struck). */
    fun removed(text: String, ink: List<Stroke>?, how: String) {
        if (ink.isNullOrEmpty()) return
        synchronized(removedInk) { if (ink.any { it.id in removedInk }) return; ink.forEach { removedInk += it.id } }
        write(buildJsonObject {
            put("kind", "removed"); put("how", how); put("time", time.format(Date()))
            put("typed", text); put("ink", ink(ink))
        })
    }
}
