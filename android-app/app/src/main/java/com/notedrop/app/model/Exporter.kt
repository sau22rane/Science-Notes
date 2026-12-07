package com.notedrop.app.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.pdf.PdfDocument
import com.notedrop.app.render.PageRenderer
import com.notedrop.app.render.PdfPages
import com.notedrop.app.sync.Prefs
import com.notedrop.app.sync.SyncEvents
import com.notedrop.app.sync.Vault
import com.notedrop.app.sync.relBookNotes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Background work that must finish even after the user leaves a screen. */
object AppScope : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Turns a note into a PDF (+ .tex when it has LaTeX conversions). A copy is kept under
 * files/export, and the file is written into the Obsidian vault on this tablet (see [Vault]),
 * which Syncthing keeps in step with the Mac.
 */
object Exporter {
    private val mutex = Mutex()

    fun root(ctx: Context) = File(ctx.filesDir, "export")

    /**
     * The note's path in the vault; a short id is added only when another note would get the same
     * name. A book's notes go next to the book, wherever it is in the vault.
     */
    private fun relPdf(ctx: Context, id: String, title: String, folder: String): String {
        BookStore.forNotes(id)?.let { b -> return relBookNotes(b.vaultPath ?: Vault.relBook(ctx, b.title, b.folder), title) }
        val key = { t: String, f: String -> t.trim().lowercase() + "|" + f.trim().lowercase() }
        val taken = NoteStore.index.value.notes.any { it.id != id && key(it.title, it.folder) == key(title, folder) }
        return Vault.relPdf(ctx, id, title, folder, taken)
    }

    /** Export in the background; with [notify], a small message at the bottom says where it went. */
    fun exportAndSync(ctx: Context, note: Note, notify: Boolean = true, force: Boolean = false) {
        val app = ctx.applicationContext
        AppScope.launch {
            val r = runCatching { export(app, note, force) }
            if (notify && !(r.isSuccess && r.getOrNull() == null)) SyncEvents.post(when {
                r.isFailure -> "Couldn't save the PDF"
                r.getOrNull() == true -> "Saved to vault · ${note.exportPath?.substringBeforeLast('/')}"
                else -> "Saved on the tablet · choose the vault folder in Settings to sync it"
            })
        }
    }

    /**
     * Returns true if the PDF also went into the vault, or null if nothing was written because
     * the note, its place and the vault are the same as at its last export ([force] writes anyway).
     */
    suspend fun export(ctx: Context, note: Note, force: Boolean = false): Boolean? = mutex.withLock {
        com.notedrop.app.render.PageRenderer.init(ctx)
        val dir = NoteStore.dir(note.id)
        // A book's notes sit next to it, so the book goes into the vault first.
        BookStore.forNotes(note.id)?.let { runCatching { bookInVault(ctx, it) } }
        val rel = relPdf(ctx, note.id, note.title, note.folder)
        val out = File(root(ctx), rel).apply { parentFile?.mkdirs() }
        // Books this notebook has notes on: their PDFs go into the vault once, for page links.
        val books = note.pages.flatMap { p -> p.pins.map { it.bookId } }.distinct().mapNotNull { BookStore.get(it) }
            .associate { b -> b.id to (b to bookInVault(ctx, b)) }
        val mdText = Companion.markdown(note, rel, bookOf = { books[it] }) { id -> NoteStore.index.value.notes.firstOrNull { it.id == id }?.exportPath }
        val vaultRoot = Vault.root(ctx)
        val sig = listOf(NoteStore.contentKey(note), rel, vaultRoot?.uri?.toString() ?: "", mdText.hashCode().toString()).joinToString("|")
        val sigFile = File(dir, "export.sig")
        if (!force && note.exportPath == rel && out.exists() && runCatching { sigFile.readText() }.getOrNull() == sig &&
            (vaultRoot == null || Vault.exists(ctx, rel))) {
            out.setLastModified(System.currentTimeMillis()) // up to date: launch catch-up can skip it
            return@withLock null
        }
        val pdfPages = note.pdfFile?.let { File(dir, it) }?.takeIf { it.exists() }?.let { PdfPages(it) }
        try {
            val doc = PdfDocument()
            note.pages.forEachIndexed { i, page ->
                // 1000 page units -> 595 pt (A4 width); ink stays vector in the PDF.
                val k = 595f / page.width
                val info = PdfDocument.PageInfo.Builder(595, (page.height * k).toInt(), i + 1).create()
                val p = doc.startPage(info)
                p.canvas.scale(k, k)
                val bg = if (page.background == Background.PDF) pdfPages?.renderSync(page.pdfPage, 1600) else null
                PageRenderer.drawBackground(p.canvas, page, bg)
                PageRenderer.drawContent(p.canvas, page, dir)
                doc.finishPage(p)
                bg?.recycle()
            }
            val tmp = File(out.parentFile, ".${out.name}.tmp")
            tmp.outputStream().use { doc.writeTo(it) }
            doc.close()
            tmp.renameTo(out)
            writeThumb(note, pdfPages)
        } finally {
            pdfPages?.close()
        }

        val tex = File(out.path.removeSuffix(".pdf") + ".tex")
        val texRel = rel.removeSuffix(".pdf") + ".tex"
        if (note.latex.isNotEmpty()) tex.writeText(latexDocument(note)) else tex.delete()

        // Into the vault (Syncthing takes it to the Mac).
        val inVault = Vault.write(ctx, rel, out, "application/pdf")
        if (inVault) {
            if (tex.exists()) Vault.write(ctx, texRel, tex, "application/x-tex") else Vault.delete(ctx, texRel)
            // The Markdown companion: makes the handwriting part of Obsidian's search, tags and graph.
            val md = File(out.path.removeSuffix(".pdf") + ".md")
            md.writeText(mdText)
            Vault.write(ctx, rel.removeSuffix(".pdf") + ".md", md, "text/markdown")
        }

        // Title or folder changed: remove the old copy here and in the vault.
        val old = note.exportPath
        if (old != null && old != rel) {
            listOf(old, old.removeSuffix(".pdf") + ".tex", old.removeSuffix(".pdf") + ".md").forEach { path -> File(root(ctx), path).delete(); Vault.delete(ctx, path) }
        }
        if (note.exportPath != rel) { note.exportPath = rel; NoteStore.save(note) }
        else NoteStore.setIndexExportPath(note.id, rel)
        if (inVault) Prefs(ctx).vaultExported = Prefs(ctx).vaultUri?.toString()
        sigFile.writeText(sig)
        inVault
    }

    /** The book's PDF in the vault (copied there the first time); null without a vault. */
    private fun bookInVault(ctx: Context, b: Book): String? {
        if (Vault.root(ctx) == null) return null
        // Already in the vault (copied before, or opened from it on the Mac): link to it where it is.
        b.vaultPath?.let { return it }
        val rel = Vault.relBook(ctx, b.title, b.folder)
        if (!Vault.exists(ctx, rel) && !Vault.write(ctx, rel, BookStore.pdf(b.id), "application/pdf")) return null
        BookStore.update(b.id) { it.copy(vaultPath = rel) }
        return rel
    }

    /** On launch: export any note edited since its last export (e.g. the app was killed mid-edit). */
    fun catchUp(ctx: Context) {
        val app = ctx.applicationContext
        AppScope.launch {
            val prefs = Prefs(app)
            // A new vault folder was chosen: every note goes into it once.
            val all = prefs.vaultUri != null && prefs.vaultExported != prefs.vaultUri.toString() && Vault.root(app) != null
            for (meta in NoteStore.index.value.notes) {
                // Up to date? Decided from the index alone: loading a big note just to check costs a lot.
                val known = meta.exportPath?.let { File(root(app), it) }
                val moved = meta.exportPath != null && meta.exportPath != relPdf(app, meta.id, meta.title, meta.folder)
                if (!all && !moved && known != null && known.exists() && known.lastModified() >= meta.modified) continue
                runCatching {
                    val note = NoteStore.load(meta.id)
                    val out = note.exportPath?.let { File(root(app), it) }
                    if (all || moved || out == null || !out.exists() || out.lastModified() < note.modified) export(app, note)
                    else NoteStore.setIndexExportPath(note.id, note.exportPath!!) // next launch can skip loading it
                }
            }
            if (all && Vault.root(app) != null) prefs.vaultExported = prefs.vaultUri.toString()
            runCatching { TrainingData.copyToVault(app) } // pairs saved while there was no vault
        }
    }

    /** Remove a deleted note's export here and from the vault (Syncthing keeps the Mac's old copy for 30 days). */
    fun removeExport(ctx: Context, note: Note) {
        val rel = note.exportPath ?: return
        listOf(rel, rel.removeSuffix(".pdf") + ".tex", rel.removeSuffix(".pdf") + ".md").forEach { path -> File(root(ctx), path).delete(); Vault.delete(ctx, path) }
    }

    private fun writeThumb(note: Note, pdfPages: PdfPages?) {
        val page = note.pages.firstOrNull() ?: return
        val w = 360
        val k = w / page.width
        val bmp = Bitmap.createBitmap(w, (page.height * k).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(k, k)
        val bg = if (page.background == Background.PDF) pdfPages?.renderSync(page.pdfPage, 400) else null
        PageRenderer.drawBackground(c, page, bg)
        PageRenderer.drawContent(c, page, NoteStore.dir(note.id))
        NoteStore.thumb(note.id).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
        bmp.recycle(); bg?.recycle()
    }

    fun latexDocument(note: Note): String = buildString {
        appendLine("\\documentclass[11pt]{article}")
        appendLine("\\usepackage[margin=2.5cm]{geometry}")
        appendLine("\\usepackage{amsmath,amssymb,amsthm}")
        appendLine("\\newcommand{\\ket}[1]{\\left|#1\\right\\rangle}")
        appendLine("\\newcommand{\\bra}[1]{\\left\\langle#1\\right|}")
        appendLine("\\newcommand{\\braket}[2]{\\left\\langle#1\\middle|#2\\right\\rangle}")
        appendLine("\\title{${note.title.replace("&", "\\&").replace("%", "\\%").replace("_", "\\_")}}")
        appendLine("\\date{}")
        appendLine("\\begin{document}")
        appendLine("\\maketitle")
        note.latex.sortedWith(compareBy({ it.pageIndex }, { it.created })).groupBy { it.pageIndex }.forEach { (pi, snippets) ->
            appendLine()
            appendLine("% ---- page ${pi + 1} ----")
            snippets.forEach { appendLine(it.latex.trim()); appendLine() }
        }
        appendLine("\\end{document}")
    }
}
