package com.notedrop.app.model

import android.content.Context
import android.graphics.Bitmap
import com.notedrop.app.sync.Vault
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import kotlin.math.roundToInt

/**
 * Handwriting → LaTeX pairs kept as training data for a handwriting model: each conversion you
 * accept saves the strokes it was made from, the image Claude saw, Claude's LaTeX and the LaTeX
 * you kept (with your corrections). Files go to files/training on the tablet and are copied to
 * the vault's .scinotes/training, which Syncthing brings to the Mac (Obsidian doesn't show it).
 */
object TrainingData {
    const val VAULT_DIR = ".scinotes/training"

    fun dir(ctx: Context) = File(ctx.filesDir, "training").apply { mkdirs() }

    /**
     * Saves one pair; [key] names it, so accepting the same conversion twice (save, then insert)
     * updates the pair instead of adding another.
     */
    fun record(ctx: Context, key: Long, noteId: String, pageIndex: Int, whole: Boolean, image: Bitmap,
               strokes: List<Stroke>, claude: String, kept: String, model: String) {
        val app = ctx.applicationContext
        val img = image.copy(Bitmap.Config.ARGB_8888, false) // the dialog's bitmap may be recycled
        val w = img.width; val h = img.height
        AppScope.launch {
            runCatching {
                val name = "pair-$key"
                val d = dir(app)
                val png = File(d, "$name.png")
                if (!png.exists()) png.outputStream().use { img.compress(Bitmap.CompressFormat.PNG, 100, it) }
                img.recycle()
                File(d, "$name.json").writeText(json(key, noteId, pageIndex, whole, w, h, strokes, claude, kept, model, System.currentTimeMillis()))
                copyToVault(app)
            }
        }
    }

    /** Copies pairs not yet in the vault (also catches up pairs saved before a vault was chosen). */
    @Synchronized fun copyToVault(ctx: Context) {
        if (Vault.root(ctx) == null) return
        val d = dir(ctx)
        val sent = File(d, ".in-vault")
        val done = runCatching { sent.readLines().toMutableSet() }.getOrDefault(mutableSetOf())
        d.listFiles { f -> !f.name.startsWith(".") }?.sortedBy { it.name }?.forEach { f ->
            val stamp = "${f.name}@${f.lastModified()}"
            if (stamp in done) return@forEach
            val mime = if (f.name.endsWith(".png")) "image/png" else "application/json"
            if (Vault.write(ctx, "$VAULT_DIR/${f.name}", f, mime)) {
                done.removeAll { it.startsWith(f.name + "@") }; done += stamp
            }
        }
        sent.writeText(done.joinToString("\n"))
    }

    /** One pair as JSON. Points are x, y, pressure in page units (1000 across the page), y down. */
    fun json(key: Long, noteId: String, pageIndex: Int, whole: Boolean, imageW: Int, imageH: Int,
             strokes: List<Stroke>, claude: String, kept: String, model: String, saved: Long): String =
        buildJsonObject {
            put("version", 1)
            put("id", key)
            put("saved", saved)
            put("note", noteId)
            put("page", pageIndex)
            put("scope", if (whole) "page" else "selection")
            put("image", buildJsonObject { put("file", "pair-$key.png"); put("w", imageW); put("h", imageH) })
            put("model", model)
            put("claude", claude)
            put("latex", kept)
            put("corrected", claude.trim() != kept.trim())
            putJsonArray("strokes") {
                strokes.filter { it.ink != Ink.HIGHLIGHTER }.forEach { s ->
                    add(buildJsonObject {
                        put("ink", s.ink.name.lowercase())
                        put("w", r(s.width))
                        put("p", JsonArray((0 until s.pointCount * 3).map { JsonPrimitive(if (it % 3 == 2) r2(s.points[it]) else r(s.points[it])) }))
                    })
                }
            }
        }.toString()

    private fun r(v: Float) = (v * 10).roundToInt() / 10.0
    private fun r2(v: Float) = (v * 100).roundToInt() / 100.0
}
