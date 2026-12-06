package com.notedrop.app.sync

import android.content.Context
import android.os.SystemClock
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * The Obsidian vault on this tablet (a folder you pick once, e.g. Documents/Vault), which
 * Syncthing keeps in step with the Mac. Exported PDFs are written straight into it:
 *
 *  - a note in a NoteDrop folder named like one of the vault's top-level folders (a course,
 *    e.g. "QM") goes to  <Course>/Handwritten/<title>.pdf
 *  - any other note goes to  Handwritten/[<folder>/]<title>.pdf
 *  - a book's notes go next to the book: QC/lec2/slides.pdf -> QC/lec2/slides — notes.pdf
 *
 * Deleting or renaming a note removes its old file; Syncthing carries that to the Mac too.
 */
/** A title made safe as a file name. */
fun cleanName(s: String) = s.replace(Regex("[/\\\\:*?\"<>|\\n\\r]"), "_").trim().ifBlank { "Untitled" }

/** Where a book's notes go: in the book's own folder ([bookRel] is the book's path in the vault). */
fun relBookNotes(bookRel: String, title: String): String {
    val dir = bookRel.substringBeforeLast('/', "")
    return (if (dir.isEmpty()) "" else "$dir/") + cleanName(title) + ".pdf"
}

object Vault {
    const val HANDWRITTEN = "Handwritten"

    fun root(ctx: Context): DocumentFile? =
        Prefs(ctx).vaultUri?.let { runCatching { DocumentFile.fromTreeUri(ctx, it) }.getOrNull() }?.takeIf { it.isDirectory && it.canWrite() }

    @Volatile private var cached: Pair<Long, List<String>>? = null

    /** The vault's top-level folders (courses), cached for a minute. */
    fun courses(ctx: Context): List<String> {
        cached?.takeIf { SystemClock.uptimeMillis() - it.first < 60_000 }?.let { return it.second }
        val list = root(ctx)?.listFiles()?.filter { it.isDirectory }?.mapNotNull { it.name }
            ?.filter { !it.startsWith(".") && it != HANDWRITTEN }?.sorted() ?: emptyList()
        cached = SystemClock.uptimeMillis() to list
        return list
    }

    fun forgetCourses() { cached = null }

    private fun clean(s: String) = cleanName(s)

    /**
     * Where a note's PDF goes, relative to the vault. [sameNameTaken] says whether another note
     * would get the same file name; then a short id is added so neither overwrites the other.
     */
    fun relPdf(ctx: Context, id: String, title: String, folder: String, sameNameTaken: Boolean): String {
        val course = courses(ctx).firstOrNull { it.equals(folder.trim(), ignoreCase = true) }
        val dir = when {
            course != null -> "$course/$HANDWRITTEN"
            folder.isNotBlank() -> "$HANDWRITTEN/${clean(folder)}"
            else -> HANDWRITTEN
        }
        val name = clean(title) + if (sameNameTaken) " (${id.take(4)})" else ""
        return "$dir/$name.pdf"
    }

    /** Where a book's PDF goes in the vault: <Course>/Books/<title>.pdf, or Books/<title>.pdf. */
    fun relBook(ctx: Context, title: String, folder: String): String {
        val course = courses(ctx).firstOrNull { it.equals(folder.trim(), ignoreCase = true) }
        return (if (course != null) "$course/Books" else "Books") + "/" + clean(title) + ".pdf"
    }

    private fun dirFor(root: DocumentFile, parts: List<String>, create: Boolean): DocumentFile? {
        var d = root
        for (p in parts) {
            d = d.findFile(p)?.takeIf { it.isDirectory } ?: if (create) d.createDirectory(p) ?: return null else return null
        }
        return d
    }

    /** Whether [rel] is in the vault. */
    fun exists(ctx: Context, rel: String): Boolean {
        val root = root(ctx) ?: return false
        val parts = rel.split('/')
        return dirFor(root, parts.dropLast(1), create = false)?.findFile(parts.last()) != null
    }

    /** The file at [rel] in the vault, if it's there. */
    fun find(ctx: Context, rel: String): DocumentFile? {
        val root = root(ctx) ?: return null
        val parts = rel.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return dirFor(root, parts.dropLast(1), create = false)?.findFile(parts.last())?.takeIf { it.isFile }
    }

    fun readText(ctx: Context, rel: String): String? = find(ctx, rel)?.let { f ->
        runCatching { ctx.contentResolver.openInputStream(f.uri)!!.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
    }

    fun writeText(ctx: Context, rel: String, text: String): Boolean {
        val tmp = File.createTempFile("vault", ".txt", ctx.cacheDir)
        return try { tmp.writeText(text); write(ctx, rel, tmp, "text/plain") } finally { tmp.delete() }
    }

    /** Copies [src] into the vault at [rel], replacing what's there. */
    fun write(ctx: Context, rel: String, src: File, mime: String): Boolean {
        val root = root(ctx) ?: return false
        val parts = rel.split('/')
        val dir = dirFor(root, parts.dropLast(1), create = true) ?: return false
        val name = parts.last()
        val f = dir.findFile(name) ?: dir.createFile(mime, name) ?: return false
        // createFile may append an extension; keep the exact name.
        if (f.name != name) f.renameTo(name)
        return runCatching {
            ctx.contentResolver.openOutputStream(f.uri, "wt")!!.use { out -> src.inputStream().use { it.copyTo(out) } }
        }.isSuccess
    }

    /** The vault's name in Obsidian (Obsidian names a vault after its folder). */
    fun name(ctx: Context): String? = root(ctx)?.name

    /** Opens a vault note in Obsidian. */
    fun obsidianUri(ctx: Context, path: String): android.net.Uri? {
        val vault = name(ctx) ?: return null
        return android.net.Uri.parse("obsidian://open?vault=" + android.net.Uri.encode(vault) + "&file=" + android.net.Uri.encode(path.removeSuffix(".md")))
    }

    /**
     * Every Markdown note in the vault (paths relative to it), without hidden folders and without
     * the notes NoteDrop writes next to its PDFs.
     */
    fun markdownNotes(ctx: Context): List<String> {
        val root = root(ctx) ?: return emptyList()
        val out = ArrayList<String>()
        fun walk(d: DocumentFile, prefix: String) {
            val kids = d.listFiles()
            val pdfs = kids.mapNotNull { it.name }.filter { it.endsWith(".pdf") }.toSet()
            for (f in kids) {
                val n = f.name ?: continue
                if (n.startsWith(".")) continue
                if (f.isDirectory) walk(f, "$prefix$n/")
                else if (n.endsWith(".md") && !(HANDWRITTEN in prefix.split('/') && n.removeSuffix(".md") + ".pdf" in pdfs)) out += prefix + n
            }
        }
        walk(root, "")
        return out.sortedBy { it.lowercase() }
    }

    /** Removes [rel] from the vault, and the folders it leaves empty under Handwritten. */
    fun delete(ctx: Context, rel: String) {
        val root = root(ctx) ?: return
        val parts = rel.split('/')
        val dir = dirFor(root, parts.dropLast(1), create = false) ?: return
        dir.findFile(parts.last())?.delete()
        // Tidy up an emptied Handwritten/<folder>, but never a course folder.
        if (parts.size >= 3 && parts[0] == HANDWRITTEN && dir.listFiles().isEmpty()) dir.delete()
    }
}
