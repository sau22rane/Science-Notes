package com.notedrop.app.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors

/**
 * Renders pages of a PDF to bitmaps, off the main thread, with a memory cache.
 * PdfRenderer allows one open page at a time, so all work goes through one thread.
 *
 * Rendering is the costly part, so it is kept to what is needed: a page asked for again at a new
 * size replaces its older request instead of queueing behind it, and [wanted] lets the caller
 * drop pages that scrolled away before their turn came.
 */
class PdfPages(file: File, cacheBytes: Int = 160 * 1024 * 1024) : Closeable {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(fd)
    private val worker = Executors.newSingleThreadExecutor()
    /** The width last asked for, per page; a queued render for any other width is skipped. */
    private val latest = HashMap<Int, Int>()
    private val pending = HashSet<String>()
    /** The largest cached width per page, so a stand-in is found without scanning the cache. */
    private val best = HashMap<Int, Int>()
    private val cache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            val i = key.substringBefore('@').toInt()
            synchronized(best) { if (best[i] == key.substringAfter('@').toInt()) best.remove(i) }
        }
    }
    /** Whether a page still needs rendering when its turn comes (null: always). */
    @Volatile var wanted: ((Int) -> Boolean)? = null

    /** Returns the cached bitmap, or a stand-in after scheduling a render that calls [onReady] when done. */
    fun get(index: Int, widthPx: Int, onReady: () -> Unit): Bitmap? {
        val key = "$index@$widthPx"
        cache.get(key)?.let { return it }
        synchronized(pending) {
            latest[index] = widthPx
            if (!pending.add(key)) return lowerRes(index)
        }
        worker.execute {
            val skip = synchronized(pending) { latest[index] != widthPx } || wanted?.invoke(index) == false
            if (!skip && cache.get(key) == null) {
                val bmp = runCatching { renderSync(index, widthPx) }.getOrNull()
                if (bmp != null) {
                    cache.put(key, bmp)
                    synchronized(best) { if ((best[index] ?: 0) < widthPx) best[index] = widthPx }
                    onReady()
                }
            }
            synchronized(pending) { pending.remove(key) }
        }
        return lowerRes(index)
    }

    /** Any cached version of the page, without rendering anything (while zooming or turning). */
    fun peek(index: Int): Bitmap? = lowerRes(index)

    /** While a sharp version renders, show the best version we already have. */
    private fun lowerRes(index: Int): Bitmap? {
        val w = synchronized(best) { best[index] } ?: return null
        return cache.get("$index@$w")
    }

    val pageCount: Int get() = synchronized(renderer) { renderer.pageCount }

    /** Every page's size in points (opening each page once). */
    fun sizes(): List<Pair<Int, Int>> = synchronized(renderer) {
        (0 until renderer.pageCount).map { i -> renderer.openPage(i).use { it.width to it.height } }
    }

    /** [sizes], read once and then kept in [cache] (a book's sizes.txt) for next time. */
    fun sizesCached(cache: File): List<Pair<Int, Int>> =
        runCatching {
            cache.readText().split(';').map { it.split(',').let { (w, h) -> w.toInt() to h.toInt() } }.takeIf { it.size == pageCount }
        }.getOrNull() ?: runCatching { sizes() }.getOrDefault(emptyList()).also { list ->
            if (list.isNotEmpty()) runCatching { cache.writeText(list.joinToString(";") { "${it.first},${it.second}" }) }
        }

    fun renderSync(index: Int, widthPx: Int): Bitmap = synchronized(renderer) {
        renderer.openPage(index).use { p ->
            val h = (widthPx.toLong() * p.height / p.width).toInt()
            val bmp = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    override fun close() {
        worker.shutdownNow()
        synchronized(renderer) { renderer.close() }
        fd.close()
        cache.evictAll()
    }
}
