package com.notedrop.app.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import com.notedrop.app.model.*
import com.notedrop.app.render.FigureRenderer
import com.notedrop.app.render.Invert
import com.notedrop.app.render.PageRenderer
import com.notedrop.app.render.PdfPages
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class Tool { PEN, HIGHLIGHTER, ERASER, LASSO, TEXT, STICKY }

/** How long the book labels on pinned blocks show, and how long they take to fade. */
private const val LABELS_SHOW = 4000L
private const val LABELS_FADE = 500L

/** Pen width for tag handwriting (page units). */

/**
 * The notebook canvas: pages stacked vertically, or one page at a time (book mode).
 * - S Pen (or mouse) writes; fingers scroll and pinch-zoom. Optional finger drawing.
 * - Palm rejection: while the pen is down, hovering or was near in the last second, and whenever a
 *   touch is palm-sized or the system flags it, the gesture's fingers are ignored (a zoom or scroll
 *   it started is undone).
 * - S Pen side button / eraser end erases.
 *
 * Rendering (battery): each page is rendered once, off the main thread, into a bitmap; frames
 * then only draw those bitmaps plus the stroke being written. New strokes are painted straight
 * into the bitmaps. When zoomed in, a sharp "detail" bitmap of the visible area is rendered
 * after scrolling stops. Vector drawing is only a fallback while a bitmap is being re-rendered.
 */
@SuppressLint("ViewConstructor")
class NotebookView(context: Context, val note: Note, private val noteDir: File) : View(context) {

    interface Listener {
        fun onContentChanged()
        fun onUndoStateChanged(canUndo: Boolean, canRedo: Boolean)
        fun onSelectionChanged(hasSelection: Boolean)
        fun onTextRequest(pageIndex: Int, x: Float, y: Float, existing: TextItem?)
        fun onPageChanged(current: Int, total: Int)
        fun onStickyRequest(pageIndex: Int, x: Float, y: Float, existing: Sticky?) {}
        /** Text tool tapped a table: edit it. */
        fun onTableRequest(pageIndex: Int, table: TableItem) {}
        /** S Pen button clicked while the pen hovers (not touching): show the quick tool wheel. */
        fun onQuickBar(x: Float, y: Float) {}
        /** Pulled past the last page. */
        fun onAddPageAtEnd() {}
        /** A page's content changed (for thumbnails). */
        fun onPageVersion(pageId: String) {}
        /** Text tool (or the selection's Edit) on a figure: edit it. */
        fun onFigureRequest(pageIndex: Int, figure: FigureItem) {}
        /** A finger tapped a page link. */
        fun onOpenLink(link: LinkSpec) {}
        /** The view switched tools itself (back to the pen after a long-press selection is let go). */
        fun onToolChanged(tool: Tool) {}
        /** A finger tap on a block's book label ("Foot p.42 ↗"). */
        fun onOpenPin(pin: BookPin) {}
        /** A symbol from the palette was placed (the palette stays armed only for one tap). */
        fun onSymbolPlaced() {}
        /** A finger tap or downward swipe in the top-right corner: show the chapter tabs. */
        fun onCornerReveal() {}
        /** A contents entry was tapped: go to page [pageIndex], [y]. */
        fun onOpenSection(pageIndex: Int, y: Float) {}
        /** The reading position moved: page [pageIndex], under [headline] (on page [headlinePage]; null: none above it). */
        fun onPlaceChanged(pageIndex: Int, headline: TextItem?, headlinePage: Int) {}
        /** A pen stroke was added to page [pageIndex] (not highlighter, not a scribble-erase); pen down/up times (uptime ms). */
        fun onPenStroke(pageIndex: Int, stroke: Stroke, downAt: Long, upAt: Long) {}
    }

    var listener: Listener? = null
    /** While a book is open beside the notes: (book id, book page) that new writing gets pinned to. */
    var pinTarget: (() -> Pair<String, Int>?)? = null
    /** Short names of books, for the labels on pinned blocks. */
    var bookTitles: Map<String, String> = emptyMap()
        set(v) { field = v; invalidate() }
    /** A pinned block to mark (the one the book is showing). */
    var activePin: Long? = null
        set(v) { field = v; if (v != null) showPinLabels() else invalidate() }

    /** Book labels show for a few seconds (page change, new block, a jump from the book), then fade. */
    private var labelsAt = -1_000_000L
    private val labelsFade = Runnable { postInvalidateOnAnimation() }
    fun showPinLabels() {
        labelsAt = SystemClock.uptimeMillis()
        removeCallbacks(labelsFade); postDelayed(labelsFade, LABELS_SHOW)
        invalidate()
    }
    private fun labelsAlpha(): Float {
        val e = SystemClock.uptimeMillis() - labelsAt
        return when {
            e < LABELS_SHOW -> 1f
            e < LABELS_SHOW + LABELS_FADE -> { postInvalidateOnAnimation(); 1f - (e - LABELS_SHOW).toFloat() / LABELS_FADE }
            else -> 0f
        }
    }
    /** Set just before [commit] when the edit added new content spanning these heights. */
    private var newBand: Pair<Float, Float>? = null

    var tool = Tool.PEN
        set(v) { if (v != Tool.LASSO) dropSelection(); field = v; invalidate() }
    var penColor = 0xFF1A1A1A.toInt()
    var penWidth = 3.5f
    var highlighterColor = 0xFFFFEB3B.toInt()
    var highlighterWidth = 24f
    /** Which ink the Pen tool writes with: PEN or PENCIL. */
    var penInk = Ink.PEN
    var fingerDraws = false
    /** Reading mode: nothing on the page can change; the pen scrolls and turns pages like a finger. */
    var readOnly = false
        set(v) { if (v) { dropSelection(); pendingSymbol = null }; field = v; invalidate() }
    /** Pages hidden because their chapter is collapsed. */
    var hiddenPages: Set<String> = emptySet()
        set(v) { field = v; relayout(); clampViewport(); reportPage() }

    private val density = resources.displayMetrics.density
    private val pdf: PdfPages? = note.pdfFile?.let { f -> File(noteDir, f).takeIf { it.exists() }?.let { PdfPages(it) } }

    // ---------- layout & viewport ----------
    /**
     * Vertical: pages scroll top to bottom. Horizontal (book mode): exactly one page is shown,
     * fitted to the screen; a sideways swipe flips to the next or previous page.
     */
    var horizontal = false
        set(v) {
            if (field == v) return
            val cur = currentPageIndex()
            field = v
            hPage = cur
            relayout(); fitToView(); scrollToPage(cur)
        }
    /** Book mode: the page on screen. */
    private var hPage = 0
    private val gap = 36f
    private var pageTops = FloatArray(0)
    private var pageLefts = FloatArray(0)
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private var fitted = false
    private val scroller = OverScroller(context)

    init { isFocusable = true }

    fun relayout() {
        val n = note.pages.size
        pageTops = FloatArray(n); pageLefts = FloatArray(n)
        var pos = 0f
        note.pages.forEachIndexed { i, p ->
            when {
                p.id in hiddenPages -> { pageTops[i] = Float.NaN; pageLefts[i] = Float.NaN }
                horizontal -> { pageLefts[i] = 0f; pageTops[i] = 0f } // one page at a time, all at the origin
                else -> { pageTops[i] = pos; pageLefts[i] = 0f; pos += p.height + gap }
            }
        }
        if (horizontal && n > 0 && !visible(hPage)) hPage = nearestVisible(hPage.coerceIn(0, n - 1))
        val ids = note.pages.map { it.id }.toSet()
        pictures.keys.retainAll(ids)
        cache.keys.retainAll(ids)
        if (detail?.pageId !in ids) detail = null
        invalidate()
    }

    private fun visible(i: Int) = i in pageTops.indices && !pageTops[i].isNaN()
    private fun firstVisible() = pageTops.indices.firstOrNull { visible(it) } ?: 0
    private fun lastVisible() = pageTops.indices.lastOrNull { visible(it) } ?: 0
    private fun visibleList() = pageTops.indices.filter { visible(it) }
    private fun nearestVisible(i: Int): Int =
        (0 until note.pages.size).filter { visible(it) }.minByOrNull { abs(it - i) } ?: 0

    private val contentHeight: Float get() {
        if (pageTops.size != note.pages.size) return 0f
        if (horizontal) return note.pages.getOrNull(hPage)?.height ?: 0f
        for (i in pageTops.indices.reversed()) if (visible(i)) return pageTops[i] + note.pages[i].height
        return 0f
    }

    private val portrait get() = height > width

    /** Vertical gap above the first page: none in portrait, so a screen-shaped page fills the screen exactly. */
    private val topMargin get() = if (!horizontal && portrait) 0f else 16 * density

    /** Scale that shows the whole of [p] (book mode). In portrait a screen-shaped page fills the screen. */
    private fun bookFit(p: Page): Float =
        if (portrait) min(width / p.width, height / p.height)
        else width * 0.94f / p.width // landscape: full width (readable); scroll up and down within the page

    /** Fit: portrait = page width edge to edge; landscape = small side margins; book = whole page visible. */
    private fun fitScale(): Float {
        if (width == 0) return 1f
        if (horizontal) return note.pages.getOrNull(hPage)?.let { bookFit(it) } ?: 1f
        return if (portrait) width / PAGE_WIDTH else width * 0.94f / PAGE_WIDTH
    }

    private fun fitToView() {
        if (width == 0) return
        scale = fitScale()
        offX = (width - PAGE_WIDTH * scale) / 2f
        offY = topMargin
        clampViewport()
    }

    private fun minScrollY() = min(topMargin, height - contentHeight * scale - 96 * density)
    private fun maxScrollY() = topMargin

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val cur = if (fitted) currentPageIndexFor(oldw, oldh) else 0
        relayout()
        if (!fitted && w > 0) {
            fitToView(); fitted = true
            pendingPage?.let { pendingPage = null; scrollToPage(it) }
        } else if ((w != oldw || h != oldh) && oldw > 0) {
            // Rotation / full screen: stay fitted (or keep the zoom) and keep the content that was in
            // the middle of the screen in the middle, instead of jumping back to the page's top.
            scroller.forceFinished(true)
            val cx = (oldw / 2f - offX) / scale
            val cy = (oldh / 2f - offY) / scale
            val oldFit = if (horizontal) note.pages.getOrNull(hPage)?.let { p ->
                if (oldh > oldw) min(oldw / p.width, oldh / p.height) else oldw * 0.94f / p.width
            } ?: scale else if (oldh > oldw) oldw / PAGE_WIDTH else oldw * 0.94f / PAGE_WIDTH
            val wasFitted = abs(scale - oldFit) / oldFit < 0.04f
            // Full screen on/off (the height changes): same zoom. The width changed (rotation, or the
            // book beside the notes was shown, hidden or resized): fit the new pane, keeping any zoom-in.
            val widthChanged = abs(w - oldw) > oldw * 0.03f
            scale = when {
                wasFitted -> fitScale()
                widthChanged -> fitScale() * (scale / oldFit).coerceAtLeast(1f)
                else -> scale
            }
            if (horizontal) { flip = null; flipDx = 0f; hPage = cur }
            offX = w / 2f - cx * scale
            offY = h / 2f - cy * scale
        }
        clampViewport()
        reportPage()
    }

    private fun clampViewport() {
        if (width == 0 || pageTops.size != note.pages.size || note.pages.isEmpty()) return
        if (horizontal) {
            val p = note.pages.getOrNull(hPage) ?: return
            val pw = p.width * scale; val ph = p.height * scale
            val m = 16 * density
            offX = if (pw <= width) (width - pw) / 2f else offX.coerceIn(width - pw - m, m)
            offY = if (ph <= height) (height - ph) / 2f else offY.coerceIn(height - ph - m, m)
        } else {
            val cw = PAGE_WIDTH * scale
            offX = if (cw <= width) (width - cw) / 2f else offX.coerceIn(width - cw - 24 * density, 24 * density)
            offY = offY.coerceIn(min(minScrollY(), maxScrollY()), maxScrollY())
        }
    }

    fun currentPageIndex(): Int = currentPageIndexFor(width, height)

    private fun currentPageIndexFor(@Suppress("UNUSED_PARAMETER") w: Int, h: Int): Int {
        if (pageTops.size != note.pages.size || note.pages.isEmpty()) return 0
        if (horizontal) return hPage.coerceIn(0, note.pages.size - 1)
        val centreY = (h / 2f - offY) / scale
        var best = firstVisible()
        for (i in pageTops.indices) if (visible(i) && pageTops[i] <= centreY) best = i
        return best
    }

    private var pendingPage: Int? = null

    /** Opens at page [i]; works before the view is laid out. */
    fun openAt(i: Int) {
        if (width == 0) pendingPage = i else scrollToPage(i)
    }

    /** Shows page [i] with [y] (page units) near the top of the screen. */
    fun goTo(i: Int, y: Float) {
        if (!visible(i)) return
        scrollToPage(i)
        val top = max(0f, y - 40f)
        if (horizontal) offY = 16 * density - top * scale else offY = topMargin - (pageTops[i] + top) * scale
        clampViewport(); invalidate(); reportPage()
    }

    fun scrollToPage(i: Int) {
        if (!visible(i)) return
        scroller.forceFinished(true)
        if (horizontal) {
            flip = null; flipDx = 0f
            landOn(i)
        } else offY = topMargin - pageTops[i] * scale
        clampViewport(); invalidate(); reportPage()
    }

    private var lastReportedPage = -1
    private fun reportPage() {
        val p = currentPageIndex()
        if (p != lastReportedPage) {
            lastReportedPage = p; listener?.onPageChanged(p, note.pages.size)
            if (note.pages.getOrNull(p)?.pins?.isNotEmpty() == true) showPinLabels()
        }
        reportPlace()
    }

    private var lastHeadline: String? = null
    private var lastHeadlinePage = -1

    /**
     * Where you're reading: the last typed headline above the reading line (the middle of the
     * screen; higher up in book mode), looking back through earlier pages of the same subtopic.
     */
    private fun reportPlace() {
        if (width == 0 || note.pages.isEmpty() || pageTops.size != note.pages.size) return
        val p = currentPageIndex()
        val line = if (horizontal) (height * 0.4f - offY) / scale else (height / 2f - offY) / scale - (pageTops.getOrNull(p) ?: 0f)
        if (note.pages[p].contents) { if (lastHeadlinePage != p) { lastHeadline = null; lastHeadlinePage = p; listener?.onPlaceChanged(p, null, p) }; return }
        var h = note.pages[p].texts.filter { it.isHeadline() && it.y <= line }.maxByOrNull { it.y }
        var hp = p
        var i = p - 1
        while (h == null && i >= 0 && note.pages[i + 1].chapter == null && note.pages[i + 1].subtopic == null) {
            h = note.pages[i].texts.filter { it.isHeadline() }.maxByOrNull { it.y }; hp = i
            i--
        }
        val key = "$p|${h?.id}|${h?.text}"
        if (key != lastHeadline || p != lastHeadlinePage) {
            lastHeadline = key; lastHeadlinePage = p
            listener?.onPlaceChanged(p, h, hp)
        }
    }

    private fun toContent(sx: Float, sy: Float) = PointF((sx - offX) / scale, (sy - offY) / scale)

    private fun pageAt(@Suppress("UNUSED_PARAMETER") cx: Float, cy: Float): Int {
        if (horizontal) return hPage
        for (i in pageTops.indices.reversed()) if (visible(i) && cy >= pageTops[i] - gap / 2) return i
        return firstVisible()
    }

    // ---------- book mode: page flip ----------
    /** Sideways offset of the shown page while dragging or animating (screen px). */
    private var flipDx = 0f
    private class FlipAnim(val from: Float, val start: Long, val fadeIn: Boolean)
    private var flip: FlipAnim? = null
    private val ease = DecelerateInterpolator(1.6f)
    private val flipMs = 190L

    /** Shows page [to] sliding in from the side it comes from (the old page is already gone). */
    private fun flipTo(to: Int, forward: Boolean) {
        landOn(to)
        flip = FlipAnim(if (forward) width * 0.22f else -width * 0.22f, SystemClock.uptimeMillis(), fadeIn = true)
        reportPage(); postInvalidateOnAnimation()
    }

    private fun snapBack() {
        flip = FlipAnim(flipDx, SystemClock.uptimeMillis(), fadeIn = false)
        postInvalidateOnAnimation()
    }

    // ---------- book mode: page curl ----------
    /** Book-style turn (the page folds over, showing the next one beneath); off = one-page slide. */
    var curl = true

    /**
     * A page turn in progress. [top] is the leaf being turned, [under] the page beneath it;
     * t = 0: [top] lies flat, t = 1: it has turned over fully. Turning back plays it in reverse.
     */
    private class Turn(val top: Int, val under: Int, val forward: Boolean) {
        var t = if (forward) 0f else 1f
        var from = 0f; var to = 0f; var start = 0L; var ms = 0L; var animating = false
        /** Turning the last page onto a new blank one (under = -1); [blank] is that page's paper. */
        val adding get() = under < 0
        var blank: Bitmap? = null
        /** Fold tilt (radians): grabbing low peels the bottom corner first, high the top corner. */
        var tilt = 0f
    }
    private var turn: Turn? = null
    private val turnEase = DecelerateInterpolator(1.4f)
    private val turnPaint = Paint()
    private val turnShade = Paint()

    private fun animateTurn(tr: Turn, target: Float) {
        tr.from = tr.t; tr.to = target; tr.start = SystemClock.uptimeMillis()
        tr.ms = (80 + 340 * abs(target - tr.t)).toLong(); tr.animating = true
        postInvalidateOnAnimation()
    }

    private fun stepTurn() {
        val tr = turn ?: return
        if (!tr.animating) return
        val k = ((SystemClock.uptimeMillis() - tr.start).toFloat() / tr.ms).coerceIn(0f, 1f)
        tr.t = tr.from + (tr.to - tr.from) * turnEase.getInterpolation(k)
        if (k < 1f) { postInvalidateOnAnimation(); return }
        // Finished: the page now on top is either `under` (turned forward) or `top` (turned back).
        turn = null
        if (tr.adding) {
            if (tr.to >= 1f) { performHapticFeedback(HapticFeedbackConstants.CONFIRM); listener?.onAddPageAtEnd() }
            invalidate(); return
        }
        val landed = if (tr.to >= 1f) tr.under else tr.top
        if (landed != hPage) landOn(landed)
        invalidate()
    }

    /** Paper of a new blank page in [p]'s template, for turning the last page onto. */
    private fun blankFor(p: Page): Bitmap? = runCatching {
        val bg = if (p.background == Background.PDF) Background.GRID else p.background
        render(Snapshot(p.width, p.height, bg, if (p.background == Background.PDF) 26f else p.spacing, -1,
            PageContent(emptyList(), emptyList(), emptyList(), emptyList()), 0, darkPages), baseScaleFor(p), RectF(0f, 0f, p.width, p.height))
    }.getOrNull()

    private val meshCols = 40
    private val meshRows = 28
    private val meshFront = FloatArray((meshCols + 1) * (meshRows + 1) * 2)
    private val meshBack = FloatArray((meshCols + 1) * (meshRows + 1) * 2)
    private val shadeFront = IntArray((meshCols + 1) * (meshRows + 1))
    private val shadeBack = IntArray((meshCols + 1) * (meshRows + 1))
    private val meshPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val PI = Math.PI.toFloat()
    private val paperBmp: Bitmap by lazy { Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888) }
    private val halfPlane = Path()

    private fun grey(k: Float): Int { val v = (k.coerceIn(0f, 1f) * 255).toInt(); return (0xFF shl 24) or (v shl 16) or (v shl 8) or v }

    /**
     * A page turn in page units. The turning leaf wraps round a cylinder (radius r) lying along the
     * fold line, which tilts towards where the finger holds the page: before the fold the paper lies
     * flat; on the cylinder it bends up and over; after it the back of the paper lies flat on top.
     * Drawn as a bent mesh of the page's bitmap, lit by how much each part faces up, with shadows on
     * the paper beneath.
     */
    private fun drawTurn(c: Canvas, tr: Turn) {
        val a = note.pages[tr.top]
        val w = a.width; val h = a.height
        val top = cache[a.id]?.takeIf { current(it, a) }
        // 1. The page beneath.
        if (tr.adding) {
            val blank = tr.blank
            if (blank != null) c.drawBitmap(blank, null, RectF(0f, 0f, w, h), bmpPaint)
            else { turnPaint.color = deskColor; c.drawRect(0f, 0f, w, h, turnPaint) }
        } else drawPage(c, tr.under, note.pages[tr.under], 255)
        val r = w * (0.045f + 0.075f * kotlin.math.sin(PI * tr.t))   // widest bend mid-turn
        val cs = kotlin.math.cos(tr.tilt); val sn = kotlin.math.sin(tr.tilt)
        val cy = h / 2
        // Fold position along the normal n = (cos, sin): from just off the right edge to past the spine.
        val reach = (h / 2) * abs(sn)
        val start = (w - 0f) * cs + reach
        val end = -(r * PI / 2 + reach) - r
        val f = start + (end - start) * tr.t                // fold offset: d = x·cos + (y−cy)·sin − f
        if (top == null) { drawTurnFlat(c, tr, (f / cs).coerceIn(0f, w)); return }
        if (tr.t <= 0.0005f) { c.drawBitmap(top.bmp, null, RectF(0f, 0f, w, h), bmpPaint); return }

        // 2. Shadow cast on the page beneath, just beyond the ridge of the bend.
        val sw = w * (0.035f + 0.06f * kotlin.math.sin(PI * tr.t))
        val rx = (f + r) * cs; val ry = cy + (f + r) * sn      // a point on the ridge line
        halfPlane.rewind()
        val big = 4 * (w + h)
        halfPlane.moveTo(rx - sn * big, ry + cs * big); halfPlane.lineTo(rx + sn * big, ry - cs * big)
        halfPlane.lineTo(rx + sn * big + cs * big, ry - cs * big + sn * big); halfPlane.lineTo(rx - sn * big + cs * big, ry + cs * big + sn * big)
        halfPlane.close()
        c.save(); c.clipRect(0f, 0f, w, h); c.clipPath(halfPlane)
        turnShade.shader = LinearGradient(rx, ry, rx + cs * sw, ry + sn * sw, 0x80000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, turnShade); turnShade.shader = null
        c.restore()

        // 3. Bend the mesh. Front: flat part and the lower half of the bend (the rest collapses onto
        //    the ridge). Back: upper half of the bend and the turned-over flat part.
        var anyBack = false
        for (j in 0..meshRows) for (i in 0..meshCols) {
            val x = w * i / meshCols; val y = h * j / meshRows
            val d = x * cs + (y - cy) * sn - f
            val k = j * (meshCols + 1) + i
            fun put(arr: FloatArray, dd: Float) { arr[k * 2] = x + cs * (dd - d); arr[k * 2 + 1] = y + sn * (dd - d) }
            when {
                d <= 0f -> { put(meshFront, d); put(meshBack, r); shadeFront[k] = grey(1f); shadeBack[k] = grey(0.5f) }
                d < PI * r / 2 -> {
                    val th = d / r
                    put(meshFront, r * kotlin.math.sin(th)); put(meshBack, r)
                    shadeFront[k] = grey(1f - 0.45f * th / (PI / 2)); shadeBack[k] = grey(0.5f)
                }
                d < PI * r -> {
                    val th = d / r
                    put(meshFront, r); put(meshBack, r * kotlin.math.sin(th)); anyBack = true
                    shadeFront[k] = grey(0.55f)
                    // Back of the bend: dark at the ridge, brightening as it lies down, with a soft highlight.
                    val u = (th - PI / 2) / (PI / 2)
                    shadeBack[k] = grey(0.45f + 0.5f * u + 0.08f * kotlin.math.sin(PI * u))
                }
                else -> { put(meshFront, r); put(meshBack, -(d - PI * r)); anyBack = true; shadeFront[k] = grey(0.55f); shadeBack[k] = grey(0.97f) }
            }
        }
        meshPaint.alpha = 255
        c.drawBitmapMesh(top.bmp, meshCols, meshRows, meshFront, 0, shadeFront, 0, meshPaint)
        if (!anyBack) return
        // 4. Back of the leaf: paper (lighter than the page in dark mode, so the shading reads), lit
        //    by the bend, with the writing faintly showing through (mirrored, as on real paper).
        paperBmp.eraseColor(if (darkPages) 0xFF4A4B50.toInt() else 0xFFF6F4EE.toInt())
        c.drawBitmapMesh(paperBmp, meshCols, meshRows, meshBack, 0, shadeBack, 0, meshPaint)
        meshPaint.alpha = 36
        c.drawBitmapMesh(top.bmp, meshCols, meshRows, meshBack, 0, null, 0, meshPaint)
        meshPaint.alpha = 255
    }

    /** Fallback when the page's bitmap isn't ready: a straight fold. */
    private fun drawTurnFlat(c: Canvas, tr: Turn, xf: Float) {
        val a = note.pages[tr.top]
        val w = a.width; val h = a.height
        val flapL = 2 * xf - w
        c.save(); c.clipRect(0f, 0f, xf, h); drawPage(c, tr.top, a, 255); c.restore()
        if (tr.t <= 0.001f) return
        c.save()
        c.clipRect(flapL, 0f, xf, h)
        c.translate(2 * xf, 0f); c.scale(-1f, 1f)
        turnPaint.color = if (darkPages) Invert.color(0xFFF2F0EA.toInt()) else 0xFFF2F0EA.toInt()
        c.drawRect(xf, 0f, w, h, turnPaint)
        c.restore()
        turnShade.shader = LinearGradient(xf, 0f, flapL, 0f, 0x55000000, 0x08000000, Shader.TileMode.CLAMP)
        c.drawRect(flapL, 0f, xf, h, turnShade); turnShade.shader = null
    }

    /** Advances the flip animation; returns the page's alpha (0..255). */
    private fun stepFlip(): Int {
        val f = flip ?: return 255
        val t = ((SystemClock.uptimeMillis() - f.start).toFloat() / flipMs).coerceIn(0f, 1f)
        val e = ease.getInterpolation(t)
        flipDx = f.from * (1f - e)
        if (t >= 1f) { flip = null; flipDx = 0f; invalidate(); return 255 }
        postInvalidateOnAnimation()
        return if (f.fadeIn) (60 + 195 * e).toInt() else 255
    }

    // ---------- page rendering cache ----------
    /** A rendered area of a page (page units [rect]) at [scale] px per unit. */
    private class Cached(val pageId: String, val bmp: Bitmap, val scale: Float, val rect: RectF, var version: Int, val dark: Boolean)

    private val cache = HashMap<String, Cached>()          // whole pages, about screen resolution
    private var detail: Cached? = null                     // sharp visible area when zoomed in
    private val versions = HashMap<String, Int>()
    private val inFlight = HashSet<String>()
    /** Painted into incrementally but not exactly (highlighter goes under ink): re-render quietly. */
    private val staleBase = HashSet<String>()
    private val staleDetail = HashSet<String>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "page-render").apply { priority = Thread.NORM_PRIORITY - 1 } }
    @Volatile private var released = false
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private fun ver(p: Page) = versions[p.id] ?: 0
    private fun current(c: Cached?, p: Page) = c != null && c.version == ver(p) && c.dark == darkPages

    /** Whole-page bitmap scale: the fitted zoom, capped at ~6 MP (24 MB) per page. */
    private fun baseScaleFor(p: Page): Float {
        val fit = if (horizontal) bookFit(p) else if (portrait) width / PAGE_WIDTH else width * 0.94f / PAGE_WIDTH
        return min(fit, sqrt(6_000_000f / (p.width * p.height))).coerceAtLeast(0.15f)
    }

    private class Snapshot(
        val w: Float, val h: Float, val bg: Background, val spacing: Float, val pdfPage: Int,
        val content: PageContent, val version: Int, val dark: Boolean,
    )

    private fun snapshot(p: Page) = Snapshot(p.width, p.height, p.background, p.spacing, p.pdfPage, p.content(), ver(p), darkPages)

    /** Renders [rect] of a page into a new bitmap (background thread). */
    private fun render(s: Snapshot, k: Float, rect: RectF): Bitmap {
        val bmp = Bitmap.createBitmap(ceil(rect.width() * k).toInt().coerceAtLeast(1), ceil(rect.height() * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(k, k); c.translate(-rect.left, -rect.top)
        c.clipRect(rect)
        if (s.dark) c.saveLayer(rect, Invert.paint)
        val bg = if (s.bg == Background.PDF)
            pdf?.let { runCatching { it.renderSync(s.pdfPage, (s.w * k).toInt().coerceIn(600, 2600)) }.getOrNull() } else null
        PageRenderer.drawPaper(c, s.w, s.h, s.bg, s.spacing, bg, if (s.dark) Color.WHITE else paperColor)
        val ct = s.content
        PageRenderer.drawItems(c, ct.strokes, ct.images, ct.texts, ct.stickies, noteDir, keepColors = s.dark, tables = ct.tables, figures = ct.figures)
        if (s.dark) c.restore()
        bg?.recycle()
        return bmp
    }

    private fun requestBase(p: Page) {
        val k = baseScaleFor(p)
        val c = cache[p.id]
        if (current(c, p) && abs(c!!.scale - k) / k < 0.02f && p.id !in staleBase) return
        val key = "b:" + p.id
        if (!inFlight.add(key)) return
        val snap = snapshot(p)
        worker.execute {
            val bmp = runCatching { render(snap, k, RectF(0f, 0f, snap.w, snap.h)) }.getOrNull()
            post {
                inFlight.remove(key)
                if (released || bmp == null) return@post
                if (snap.version == ver(p) && snap.dark == darkPages && note.pages.any { it === p }) {
                    cache[p.id] = Cached(p.id, bmp, k, RectF(0f, 0f, snap.w, snap.h), snap.version, snap.dark)
                    staleBase.remove(p.id)
                    trimCache()
                    invalidate()
                } else invalidate() // changed while rendering: the next frame asks again
            }
        }
    }

    private var detailJob = 0

    /** Zoomed in and settled: render the visible area of the current page at the exact zoom. */
    private fun requestDetail(i: Int, p: Page) {
        val base = cache[p.id]
        val baseK = base?.scale ?: baseScaleFor(p)
        if (scale <= baseK * 1.08f) { detail = null; return }
        val top = pageTops[i]; val left = pageLefts[i]
        val vis = RectF((-offX / scale) - left, (-offY / scale) - top, (width - offX) / scale - left, (height - offY) / scale - top)
        if (!vis.intersect(0f, 0f, p.width, p.height)) return
        val d = detail
        if (d != null && d.pageId == p.id && current(d, p) && abs(d.scale - scale) / scale < 0.02f && d.rect.contains(vis) && p.id !in staleDetail) return
        if (!inFlight.add("d")) return
        // A margin around the screen, so small pans stay sharp; capped at ~1.6 screens of pixels.
        val mx = vis.width() * 0.2f; val my = vis.height() * 0.2f
        val want = RectF(vis.left - mx, vis.top - my, vis.right + mx, vis.bottom + my)
        want.intersect(0f, 0f, p.width, p.height)
        val k = scale
        val maxPx = width.toFloat() * height * 1.6f
        if (want.width() * want.height() * k * k > maxPx) want.set(vis)
        val snap = snapshot(p)
        val job = ++detailJob
        worker.execute {
            val bmp = runCatching { render(snap, k, want) }.getOrNull()
            post {
                inFlight.remove("d")
                if (released || bmp == null || job != detailJob) return@post
                if (snap.version == ver(p) && snap.dark == darkPages) {
                    detail = Cached(p.id, bmp, k, RectF(want), snap.version, snap.dark)
                    staleDetail.remove(p.id)
                }
                invalidate()
            }
        }
    }

    /** Keeps the pages around the current one; at most 5 page bitmaps. */
    private fun trimCache() {
        if (cache.size <= 5) return
        val cur = currentPageIndex()
        val idx = note.pages.withIndex().associate { it.value.id to it.index }
        cache.keys.sortedByDescending { abs((idx[it] ?: Int.MAX_VALUE / 2) - cur) }.take(cache.size - 5).forEach { cache.remove(it) }
    }

    /** Paints a new stroke straight into the page's cached bitmaps instead of re-rendering the page. */
    private fun paintStroke(p: Page, s: Stroke, oldVersion: Int) {
        // Over a graph card on dark pages the stroke keeps its real colour: re-render the page instead.
        if (darkPages && PageRenderer.overCard(p, PageRenderer.strokeBounds(s))) { invalidatePage(p); return }
        val color = if (darkPages) Invert.color(s.color) else s.color
        for (c in listOfNotNull(cache[p.id], detail?.takeIf { it.pageId == p.id })) {
            if (c.version != oldVersion || c.dark != darkPages) continue
            val cv = Canvas(c.bmp)
            cv.scale(c.scale, c.scale); cv.translate(-c.rect.left, -c.rect.top)
            PageRenderer.drawStroke(cv, s.ink, color, s.width, s.points, s.pointCount)
            c.version = ver(p)
        }
        if (s.ink == Ink.HIGHLIGHTER) { staleBase += p.id; staleDetail += p.id }
    }

    // ---------- vector fallback (while a page bitmap is being rendered) ----------
    private val pictures = HashMap<String, Picture>()

    fun invalidatePage(page: Page) {
        versions[page.id] = ver(page) + 1
        pictures.remove(page.id); invalidate(); listener?.onPageVersion(page.id)
    }

    private fun pictureFor(page: Page): Picture = pictures.getOrPut(page.id) {
        Picture().also { pic ->
            val c = pic.beginRecording(page.width.toInt(), page.height.toInt())
            PageRenderer.drawContent(c, page, noteDir, keepColors = darkPages)
            pic.endRecording()
        }
    }

    // ---------- drawing ----------
    /** Desk colour around the pages; set by the screen to match the theme. */
    var deskColor = 0xFFE8E8EC.toInt()
        set(v) { field = v; invalidate() }
    /** Show pages colour-inverted (dark paper, light ink). Exports are unaffected. */
    /** On-screen paper colour for light pages; set before the first frame (the editor reopens when it changes). */
    var paperColor = Color.WHITE
    var darkPages = false
        set(v) { if (field != v) { pictures.clear(); detail = null }; field = v; invalidate() }
    private val shadowPaint = Paint().apply { color = 0x22000000 }
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xFF3D7BF7.toInt()
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D7BF7.toInt() }
    private val lassoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xFF3D7BF7.toInt()
    }
    private val pageRect = RectF()

    override fun onDraw(canvas: Canvas) {
        if (scroller.computeScrollOffset()) {
            offY = scroller.currY.toFloat(); offX = scroller.currX.toFloat()
            clampViewport(); postInvalidateOnAnimation(); reportPage()
        }
        val alpha = if (horizontal) stepFlip() else 255
        if (horizontal) stepTurn()
        canvas.clipRect(0, 0, width, height) // Compose's host doesn't clip us, so stay inside our bounds
        canvas.drawColor(deskColor)
        canvas.save()
        canvas.translate(offX + (if (horizontal) flipDx else 0f), offY)
        canvas.scale(scale, scale)
        val visTop = -offY / scale
        val visBottom = (height - offY) / scale
        val settled = mode == Mode.NONE && scroller.isFinished && flip == null && pull == 0f && turn == null
        val shown = ArrayList<Int>(3)
        val tr = turn
        if (horizontal && tr != null && tr.top in note.pages.indices && (tr.adding || tr.under in note.pages.indices)) {
            drawTurn(canvas, tr); shown += tr.top; if (!tr.adding) shown += tr.under
        } else note.pages.forEachIndexed { i, page ->
            if (horizontal && i != hPage) return@forEachIndexed // book mode: only ever one page
            val top = pageTops.getOrElse(i) { Float.NaN }
            val left = pageLefts.getOrElse(i) { Float.NaN }
            if (top.isNaN() || left.isNaN()) return@forEachIndexed
            if (top + page.height < visTop || top > visBottom) return@forEachIndexed
            shown += i
            canvas.save()
            canvas.translate(left, top)
            drawPage(canvas, i, page, alpha)
            canvas.restore()
        }
        canvas.restore()
        if (pull > 0f) drawPullHint(canvas)

        // Keep bitmaps for the pages on screen and their neighbours; sharpen when zoomed in.
        if (!(mode == Mode.DRAW && activeTool == Tool.ERASER)) {
            val vis = visibleList()
            val want = LinkedHashSet<Int>()
            shown.forEach { want += it }
            shown.forEach { i -> val at = vis.indexOf(i); vis.getOrNull(at - 1)?.let(want::add); vis.getOrNull(at + 1)?.let(want::add) }
            if (settled) {
                val main = shown.maxByOrNull { visibleHeight(it) } ?: currentPageIndex()
                note.pages.getOrNull(main)?.let { if (visible(main)) requestDetail(main, it) }
            }
            want.forEach { note.pages.getOrNull(it)?.let(::requestBase) }
        }
    }

    private fun visibleHeight(i: Int): Float {
        val top = pageTops[i] * scale + offY
        val bottom = top + note.pages[i].height * scale
        return min(bottom, height.toFloat()) - max(top, 0f)
    }

    private fun drawPage(canvas: Canvas, i: Int, page: Page, alpha: Int) {
        pageRect.set(0f, 0f, page.width, page.height)
        if (!darkPages && alpha == 255) canvas.drawRect(3f, 4f, page.width + 3f, page.height + 4f, shadowPaint)
        val base = cache[page.id]?.takeIf { current(it, page) }
        val sharp = detail?.takeIf { it.pageId == page.id && current(it, page) && it.rect.width() > 0f }
        if (base != null) {
            bmpPaint.alpha = alpha
            canvas.drawBitmap(base.bmp, null, pageRect, bmpPaint)
            if (sharp != null) canvas.drawBitmap(sharp.bmp, null, sharp.rect, bmpPaint)
            bmpPaint.alpha = 255
            drawLive(canvas, i)
            drawSelection(canvas, i)
        } else {
            // Not rendered yet (or just changed): draw the vector page this frame.
            if (alpha < 255) canvas.saveLayerAlpha(pageRect, alpha)
            if (darkPages) canvas.saveLayer(pageRect, Invert.paint)
            val bmp = if (page.background == Background.PDF && pdf != null)
                pdf.get(page.pdfPage, pdfWidthPx()) { postInvalidate() } else null
            PageRenderer.drawBackground(canvas, page, bmp, if (darkPages) Color.WHITE else paperColor)
            canvas.drawPicture(pictureFor(page))
            if (darkPages) canvas.restore()
            drawLive(canvas, i)
            drawSelection(canvas, i)
            if (alpha < 255) canvas.restore()
        }
        drawChrome(canvas, i)
    }

    private val hintBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6303238.toInt() }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }

    private fun drawPullHint(c: Canvas) {
        val ready = pullReady()
        val label = if (ready) "Release to add a page" else if (horizontal) "Keep pulling left to add a page" else "Keep pulling up to add a page"
        hintText.textSize = 15 * density
        val w = hintText.measureText(label) + 36 * density
        val cy = height - 40 * density
        hintBg.color = if (ready) 0xF23D6FE0.toInt() else 0xE6303238.toInt()
        c.drawRoundRect(width / 2f - w / 2, cy - 20 * density, width / 2f + w / 2, cy + 20 * density, 20 * density, 20 * density, hintBg)
        // Progress towards the 1/3-of-the-screen threshold.
        val prog = (pull / pullNeeded()).coerceIn(0f, 1f)
        hintBg.color = 0x553D6FE0
        if (!ready) c.drawRoundRect(width / 2f - w / 2, cy - 20 * density, width / 2f - w / 2 + w * prog, cy + 20 * density, 20 * density, 20 * density, hintBg)
        c.drawText(label, width / 2f, cy + 5 * density, hintText)
    }

    private fun pdfWidthPx(): Int {
        val want = PAGE_WIDTH * scale
        return when { want <= 1100 -> 1100; want <= 1800 -> 1800; else -> 2600 }
    }

    /** The stroke being written starts on a graph card: on dark pages it is shown in its real colour. */
    private var liveOnCard = false

    /** The stroke being written. On dark pages its colour is pre-inverted, so no offscreen layer is needed. */
    private fun drawLive(c: Canvas, pageIndex: Int) {
        if (livePage != pageIndex) return
        fun col(x: Int) = if (darkPages && !liveOnCard) Invert.color(x) else x
        when (activeTool) {
            Tool.PEN, Tool.HIGHLIGHTER -> if (activeTool == Tool.PEN) PageRenderer.drawStroke(c, penInk, col(penColor), penWidth, livePts.data, livePts.size / 3)
            else PageRenderer.drawStroke(c, Ink.HIGHLIGHTER, col(highlighterColor), highlighterWidth, livePts.data, livePts.size / 3)
            else -> {}
        }
    }

    /** Lifted (lasso-selected) items float above the page. */
    private fun drawSelection(c: Canvas, pageIndex: Int) {
        val s = selection?.takeIf { it.pageIndex == pageIndex } ?: return
        val b = s.currentBounds().apply { inset(-8f, -8f) }
        if (darkPages) c.saveLayer(b, Invert.paint)
        c.save(); c.concat(s.matrix)
        PageRenderer.drawItems(c, s.strokes, s.images, s.texts, s.stickies, noteDir, keepColors = darkPages, tables = s.tables, figures = s.figures)
        c.restore()
        if (darkPages) c.restore()
    }

    /** Selection box and lasso outline: drawn outside the dark-page layer so they keep their colour. */
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0A21E.toInt() }
    private val cardText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13f; isFakeBoldText = true; letterSpacing = 0.08f }
    private val cardEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99E0A21E.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f }

    /** Flashcards: a small tag at the question's corner (on screen only, never exported). */
    private fun drawCardMarks(c: Canvas, page: Page) {
        for (card in note.cards) {
            if (card.pageId != page.id || card.front.size < 4) continue
            val l = card.front[0]; val t = card.front[1]; val b = card.front[3]
            c.drawLine(l - 6f, t, l - 6f, b, cardEdge)
            c.drawRoundRect(l - 8f, t - 24f, l + 48f, t - 4f, 6f, 6f, cardPaint)
            c.drawText("CARD", l - 1f, t - 9f, cardText)
        }
    }

    private val pinLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x993D6FE0.toInt(); strokeCap = Paint.Cap.ROUND }
    private val pinBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE63D6FE0.toInt() }
    private val pinBgActive = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0EF6C00.toInt() }
    private val pinText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }

    private fun pinLabel(p: BookPin): String {
        val t = bookTitles[p.bookId] ?: "Book"
        return (if (p.rect != null) "❝ " else "") + t + " p." + (p.bookPage + 1) + " ↗"
    }

    /** Where a pinned block's book label sits (page units): at the right edge, level with the block's top. */
    private fun pinChip(page: Page, p: BookPin): RectF {
        val k = density / scale
        pinText.textSize = 12 * k
        val w = pinText.measureText(pinLabel(p)) + 16 * k
        val right = page.width - 6 * k
        return RectF(right - w, p.top, right, p.top + 22 * k)
    }

    private fun drawPins(c: Canvas, page: Page) {
        val k = density / scale
        val a = labelsAlpha()
        page.pins.forEach { p ->
            // A thin line at the edge always marks a pinned block; its label fades after a while.
            pinLine.strokeWidth = 3 * k
            pinLine.alpha = (0x55 + (0x99 - 0x55) * a).toInt()
            val x = page.width - 3 * k
            c.drawLine(x, p.top, x, max(p.bottom, p.top + 22 * k), pinLine)
            if (a <= 0f) return@forEach
            val r = pinChip(page, p)
            val bg = if (p.id == activePin) pinBgActive else pinBg
            val base = bg.alpha
            bg.alpha = (base * a).toInt(); pinText.alpha = (255 * a).toInt()
            c.drawRoundRect(r, 11 * k, 11 * k, bg)
            pinText.textSize = 12 * k
            c.drawText(pinLabel(p), r.centerX(), r.centerY() + 4.2f * k, pinText)
            bg.alpha = base; pinText.alpha = 255
        }
    }

    /** The pin whose label is at this page point (only while the labels show). */
    private fun pinAt(page: Page, lx: Float, ly: Float): BookPin? = if (labelsAlpha() <= 0f) null else
        page.pins.lastOrNull { pinChip(page, it).apply { inset(-6f * density / scale, -6f * density / scale) }.contains(lx, ly) }

    /** A tap on the edge line of a pinned block (labels hidden) brings the labels back. */
    private fun pinEdgeAt(page: Page, lx: Float, ly: Float): Boolean {
        val k = density / scale
        return page.pins.any { p -> lx > page.width - 36 * k && ly in p.top - 10 * k..max(p.bottom, p.top + 22 * k) + 10 * k }
    }

    private fun drawChrome(c: Canvas, pageIndex: Int) {
        if (note.cards.isNotEmpty()) note.pages.getOrNull(pageIndex)?.let { drawCardMarks(c, it) }
        note.pages.getOrNull(pageIndex)?.takeIf { it.pins.isNotEmpty() }?.let { drawPins(c, it) }
        selection?.takeIf { it.pageIndex == pageIndex }?.let { s ->
            val b = s.currentBounds()
            selPaint.strokeWidth = 1.5f * density / scale
            selPaint.pathEffect = DashPathEffect(floatArrayOf(8 * density / scale, 6 * density / scale), 0f)
            c.drawRect(b, selPaint)
            c.drawCircle(b.right, b.bottom, 9 * density / scale, handlePaint)
        }
        if (livePage == pageIndex) {
            when (activeTool) {
                Tool.ERASER -> if (!eraseX.isNaN()) {
                    // Where the eraser is touching: anything inside the ring is removed.
                    val r = eraserRadius()
                    c.drawCircle(eraseX, eraseY, r, eraserFill)
                    eraserRing.strokeWidth = 1.5f * density / scale
                    c.drawCircle(eraseX, eraseY, r, eraserRing)
                }
                Tool.LASSO -> if (lassoPath != null) {
                    lassoPaint.strokeWidth = 1.5f * density / scale
                    lassoPaint.pathEffect = DashPathEffect(floatArrayOf(6 * density / scale, 5 * density / scale), 0f)
                    c.drawPath(lassoPath!!, lassoPaint)
                }
                else -> {}
            }
        }
    }

    // ---------- input ----------
    private enum class Mode { NONE, DRAW, NAV }
    private var mode = Mode.NONE
    private var drawPointer = -1
    private var lastPenTime = 0L
    /** Last time the pen actually touched the screen (hover doesn't count). */
    private var lastPenContact = 0L
    private var velocity: VelocityTracker? = null
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var lastSpan = 0f
    private var lastPointerCount = 0
    /** This touch gesture involves a palm: its fingers are ignored until every pointer is up. */
    private var palmGesture = false
    /** Where the view was when the current finger gesture began, to put back if it was a palm. */
    private var navSnapScale = 0f
    private var navSnapX = 0f
    private var navSnapY = 0f
    private val palmPx by lazy { PalmRules.PALM_MM * resources.displayMetrics.xdpi / 25.4f }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) {
            lastPenTime = SystemClock.uptimeMillis()
            // The pen came near during a finger gesture: that "finger" is the writing hand.
            if (mode == Mode.NAV && !readOnly) { palmGesture = true; undoNav() }
            penButton(e)
        }
        return super.onHoverEvent(e)
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
            (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || e.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE)) {
            penButton(e); return true
        }
        return super.onGenericMotionEvent(e)
    }

    /*
     * The quick tool wheel opens on a deliberate S Pen button click while the pen hovers:
     * press and release both in the air, a short click (40-450 ms), the pen held still, and no
     * touch on the screen shortly before or during it. Holding the button while writing is the
     * eraser, so anything involving contact is ignored. Missing a click is fine; a false open isn't.
     */
    private var btnDownAt = 0L      // 0 = up, -1 = press we ignore, else press time
    private var btnX = 0f
    private var btnY = 0f
    private var lastQuickBar = 0L
    private val penButtons = MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY

    private fun penButton(e: MotionEvent) {
        val pressed = (e.buttonState and penButtons) != 0
        val now = SystemClock.uptimeMillis()
        if (pressed && btnDownAt == 0L) {
            val inAir = mode != Mode.DRAW && now - lastPenContact > 300
            btnDownAt = if (inAir) now else -1L
            btnX = e.x; btnY = e.y
        } else if (pressed && btnDownAt > 0L && hypot(e.x - btnX, e.y - btnY) > 28 * density) {
            btnDownAt = -1L // moved too far while holding: not a click
        } else if (!pressed && btnDownAt != 0L) {
            val started = btnDownAt; btnDownAt = 0L
            val dur = now - started
            val ok = started > 0 && dur in 40..450 && mode != Mode.DRAW &&
                lastPenContact < started - 300 && hypot(e.x - btnX, e.y - btnY) <= 28 * density &&
                now - lastQuickBar > 800
            if (ok) {
                lastQuickBar = now
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                if (!readOnly) listener?.onQuickBar(e.x, e.y)
            }
        }
    }

    private fun isPen(e: MotionEvent, i: Int) = e.getToolType(i).let {
        it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER || it == MotionEvent.TOOL_TYPE_MOUSE
    }

    /** Whether any non-pen pointer of [e] is a palm (see [PalmRules]). */
    private fun palmIn(e: MotionEvent): Boolean {
        val cancelled = (e.flags and 0x20) != 0 // MotionEvent.FLAG_CANCELED (Android 13): the system rejected it as a palm
        val a = e.actionMasked
        for (i in 0 until e.pointerCount) {
            if (isPen(e, i)) continue
            val sys = cancelled && (a == MotionEvent.ACTION_CANCEL || (a == MotionEvent.ACTION_POINTER_UP && i == e.actionIndex))
            if (PalmRules.isPalm(e.getToolType(i), e.getTouchMajor(i), palmPx, sys)) return true
        }
        return false
    }

    /** A finger gesture turned out to be a palm: put the view back where it was and stop. */
    private fun undoNav() {
        if (mode != Mode.NAV) return
        stopItemPress()
        scroller.forceFinished(true)
        turn?.takeIf { !it.animating }?.let { animateTurn(it, if (it.forward) 0f else 1f) }
        pull = 0f
        if (horizontal && flipDx != 0f) snapBack()
        if (navSnapScale > 0f) { scale = navSnapScale; offX = navSnapX; offY = navSnapY }
        rawX = offX; rawY = offY
        clampViewport()
        velocity?.recycle(); velocity = null; mode = Mode.NONE
        invalidate(); reportPage()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN) palmGesture = false
        if (!readOnly) {
            val now = SystemClock.uptimeMillis()
            // A finger that lands while the pen is (or just was) near belongs to the writing hand.
            val fingerSoonAfterPen = (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) &&
                !isPen(e, e.actionIndex) && PalmRules.penRecent(now, lastPenTime)
            if (!palmGesture && (fingerSoonAfterPen || palmIn(e))) {
                palmGesture = true
                when {
                    mode == Mode.NAV -> undoNav()
                    mode == Mode.DRAW && !liveIsStylus -> { cancelDraw(); mode = Mode.NONE } // finger drawing was a palm
                }
            }
            if (palmGesture && mode != Mode.DRAW) {
                // Only the pen gets through until the hand lifts.
                if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) && isPen(e, e.actionIndex)) {
                    scroller.forceFinished(true); stopItemPress(); startDraw(e, e.actionIndex)
                }
                return true
            }
        }
        for (p in 0 until e.pointerCount) if (e.getToolType(p) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(p) == MotionEvent.TOOL_TYPE_ERASER) {
            lastPenContact = SystemClock.uptimeMillis()
            if (btnDownAt > 0L) btnDownAt = -1L // touched during a button press: not a quick-bar click
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                if (readOnly) { startNav(e); return true } // reading: pen and finger both scroll and turn pages
                if (isPen(e, 0) || (fingerDraws && SystemClock.uptimeMillis() - lastPenTime > 600)) {
                    startDraw(e, 0); return true
                }
                startNav(e)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                stopItemPress()
                val i = e.actionIndex
                if (readOnly) { if (mode == Mode.NAV) { turn = null; pull = 0f; flipDx = 0f; flip = null; resetNavAnchor(e); invalidate() }; return true }
                when {
                    isPen(e, i) && mode != Mode.DRAW -> { startDraw(e, i); return true }
                    mode == Mode.DRAW && isPen(e, e.findPointerIndex(drawPointer).coerceAtLeast(0)) -> return true // palm
                    mode == Mode.DRAW -> { cancelDraw(); startNav(e); return true } // second finger: zoom instead
                    mode == Mode.NAV -> {
                        // Second finger: this is a pinch, not a page turn or pull.
                        turn = null; pull = 0f; flipDx = 0f; flip = null
                        resetNavAnchor(e); invalidate(); return true
                    }
                    else -> return true
                }
            }
        }
        when (mode) {
            Mode.DRAW -> {
                val i = e.findPointerIndex(drawPointer)
                when (action) {
                    MotionEvent.ACTION_MOVE -> if (i >= 0) {
                        for (h in 0 until e.historySize) moveDraw(e.getHistoricalX(i, h), e.getHistoricalY(i, h), e.getHistoricalPressure(i, h), e)
                        moveDraw(e.getX(i), e.getY(i), e.getPressure(i), e)
                        invalidate()
                    }
                    MotionEvent.ACTION_UP -> { endDraw(); mode = Mode.NONE }
                    MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(e.actionIndex) == drawPointer) { endDraw(); mode = Mode.NONE }
                    MotionEvent.ACTION_CANCEL -> { cancelDraw(); mode = Mode.NONE }
                }
                if (isPen(e, max(0, i))) lastPenTime = SystemClock.uptimeMillis()
                if (mode == Mode.NONE) invalidate() // settled: lets the page caches catch up
            }
            Mode.NAV -> nav(e)
            Mode.NONE -> {}
        }
        return true
    }

    // ----- navigation: one finger scrolls (or flips in book mode), two fingers pinch-zoom -----
    private var rawY = 0f
    private var rawX = 0f
    private var navStartX = 0f
    private var navStartY = 0f
    /** Book mode, one finger: 0 = not decided yet, 1 = sideways (turn pages), 2 = up/down (scroll the page). */
    private var navAxis = 0
    private fun pageTallerThanScreen() = (note.pages.getOrNull(hPage)?.height ?: 0f) * scale > height + 1
    private fun zoomedIn() = scale > fitScale() * 1.05f
    /** Zoom relative to fit, kept when the page changes in book mode. */
    private fun zoomFactor() = if (fitScale() > 0f) scale / fitScale() else 1f
    /** Book mode: shows page [i] at the current zoom and place (fitted if not zoomed in). */
    private fun landOn(i: Int) {
        val z = zoomFactor()
        hPage = i
        if (z > 1.05f) scale = fitScale() * z else { scale = fitScale(); offX = 0f; offY = 0f }
        clampViewport(); reportPage()
    }
    /** Zoomed in: the page's edge is already on screen, so a further drag that way turns the page. */
    private fun atEdgeFor(dx: Float): Boolean {
        val p = note.pages.getOrNull(hPage) ?: return false
        val pw = p.width * scale; val m = 16 * density
        return if (dx < 0) offX <= width - pw - m + 2f else offX >= m - 2f
    }
    /** How far (screen px) the finger has pulled past the last page. */
    private var pull = 0f
    /** Pull-to-add only counts when the drag starts near the end (within a screen); fast flings never add (see ACTION_UP). */
    private var startedAtEnd = false
    /** A new page needs a pull of a third of the screen. */
    private fun pullNeeded() = (if (horizontal) width else height) / 3f
    private fun pullShown() = min(pull * 0.5f, pullNeeded() * 0.5f + 24 * density)
    private fun pullReady() = pull >= pullNeeded()

    // A finger tap or downward swipe in the top-right corner shows the chapter tabs.
    private var cornerStart = false
    private var cornerFired = false
    private fun inCorner(x: Float, y: Float) = x > width - 120 * density && y < 180 * density

    // Long-press on a figure (graph, Bloch sphere…) or a title selects just that item, as the lasso would.
    private var longPage = -1
    private var longX = 0f
    private var longY = 0f
    private val longPressRunnable = Runnable { selectItemAt() }

    /** The figure or title under a point (page units), topmost first. */
    private fun itemAt(pi: Int, lx: Float, ly: Float): Pair<TextItem?, FigureItem?>? {
        val page = note.pages.getOrNull(pi) ?: return null
        page.figures.lastOrNull { it.kind != FigureKind.CONTENTS && FigureRenderer.bounds(it).apply { inset(-6f, -6f) }.contains(lx, ly) }
            ?.let { return null to it }
        page.texts.lastOrNull { it.isHeadline() && PageRenderer.textBounds(it).apply { inset(-8f, -8f) }.contains(lx, ly) }
            ?.let { return it to null }
        return null
    }

    /** The selection came from a long-press: a tap elsewhere lets it go and goes back to the pen. */
    private var longSelected = false
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    /** The dot left by the first pen tap of a possible double tap (removed if the second tap comes). */
    private var tapDotEdit: Edit? = null
    private var drawDownAt = 0L

    /** Records a quick tap at screen (sx, sy); true if it is the second of a double tap. */
    private fun secondTap(sx: Float, sy: Float, t: Long, near: Float = 32f): Boolean {
        val dbl = t - lastTapAt < 350 && hypot(sx - lastTapX, sy - lastTapY) < near * density
        if (dbl) lastTapAt = 0L else { lastTapAt = t; lastTapX = sx; lastTapY = sy }
        return dbl
    }

    /** Something with an edit box (text, sticky, table, figure) at this page point. */
    private fun editableAt(pi: Int, lx: Float, ly: Float): Boolean {
        val page = note.pages.getOrNull(pi) ?: return false
        return page.stickies.any { PageRenderer.stickyBounds(it).contains(lx, ly) } ||
            page.tables.any { PageRenderer.tableBounds(it).contains(lx, ly) } ||
            page.figures.any { it.kind != FigureKind.CONTENTS && FigureRenderer.bounds(it).apply { inset(-6f, -6f) }.contains(lx, ly) } ||
            page.texts.any { PageRenderer.textBounds(it).apply { inset(-6f, -6f) }.contains(lx, ly) }
    }

    /** Double tap: opens the edit box of what is at this page point; false if nothing editable is there. */
    private fun openEditorAt(pi: Int, lx: Float, ly: Float): Boolean {
        if (readOnly) return false
        val page = note.pages.getOrNull(pi) ?: return false
        page.stickies.lastOrNull { PageRenderer.stickyBounds(it).contains(lx, ly) }?.let { listener?.onStickyRequest(pi, lx, ly, it); return true }
        page.tables.lastOrNull { PageRenderer.tableBounds(it).contains(lx, ly) }?.let { listener?.onTableRequest(pi, it); return true }
        page.figures.lastOrNull { it.kind != FigureKind.CONTENTS && FigureRenderer.bounds(it).apply { inset(-6f, -6f) }.contains(lx, ly) }
            ?.let { listener?.onFigureRequest(pi, it); return true }
        page.texts.lastOrNull { PageRenderer.textBounds(it).apply { inset(-6f, -6f) }.contains(lx, ly) }
            ?.let { listener?.onTextRequest(pi, it.x, it.y, it); return true }
        return false
    }

    /** Lets go of a long-press selection and goes back to the pen. */
    private fun releaseToPen() {
        dropSelection()
        tool = Tool.PEN
        listener?.onToolChanged(Tool.PEN)
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    private fun armLongPress(pi: Int, lx: Float, ly: Float) {
        removeCallbacks(longPressRunnable)
        longPage = -1
        if (readOnly || itemAt(pi, lx, ly) == null) return
        longPage = pi; longX = lx; longY = ly
        postDelayed(longPressRunnable, 500)
    }

    private fun stopItemPress() { removeCallbacks(longPressRunnable); longPage = -1 }

    private fun selectItemAt() {
        val pi = longPage; longPage = -1
        val (text, fig) = itemAt(pi, longX, longY) ?: return
        // End the gesture that was starting (a scroll, or a pen stroke) without leaving anything behind.
        if (mode == Mode.DRAW) cancelDraw() else { velocity?.recycle(); velocity = null; mode = Mode.NONE; turn = null; pull = 0f; flipDx = 0f; flip = null }
        dropSelection()
        tool = Tool.LASSO
        liftSelection(pi, emptyList(), emptyList(), listOfNotNull(text), emptyList(), emptyList(), listOfNotNull(fig))
        longSelected = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    private fun startNav(e: MotionEvent) {
        if (mode != Mode.NAV) { navSnapScale = scale; navSnapX = offX; navSnapY = offY }
        mode = Mode.NAV
        if (e.pointerCount == 1) {
            val p = toContent(e.x, e.y)
            val pi = pageAt(p.x, p.y)
            if (pi in note.pages.indices) armLongPress(pi, p.x - pageLefts[pi], p.y - pageTops[pi]) else stopItemPress()
        } else stopItemPress()
        velocity?.recycle(); velocity = VelocityTracker.obtain()
        resetNavAnchor(e)
        rawY = offY; rawX = offX; pull = 0f
        navStartX = e.x; navStartY = e.y; navAxis = 0
        cornerStart = e.pointerCount == 1 && inCorner(e.x, e.y); cornerFired = false
        if (horizontal) { flip = null; turn?.let { if (!it.animating) animateTurn(it, if (it.t > 0.5f) 1f else 0f) } }
        // No adding pages by pulling past the end while reading.
        // Zoomed in, the drag only becomes a pull once the page's right edge is on screen (see navAxis).
        startedAtEnd = !readOnly && if (horizontal) hPage == lastVisible() else offY <= minScrollY() + height
    }

    private fun focus(e: MotionEvent, skip: Int = -1): Triple<Float, Float, Float> {
        var sx = 0f; var sy = 0f; var n = 0
        for (i in 0 until e.pointerCount) if (i != skip) { sx += e.getX(i); sy += e.getY(i); n++ }
        if (n == 0) return Triple(0f, 0f, 0f)
        val fx = sx / n; val fy = sy / n
        var span = 0f
        for (i in 0 until e.pointerCount) if (i != skip) span += hypot(e.getX(i) - fx, e.getY(i) - fy)
        return Triple(fx, fy, span / n)
    }

    private fun resetNavAnchor(e: MotionEvent, skip: Int = -1) {
        val (fx, fy, span) = focus(e, skip)
        lastFocusX = fx; lastFocusY = fy; lastSpan = span
        lastPointerCount = e.pointerCount - if (skip >= 0) 1 else 0
    }

    private fun nav(e: MotionEvent) {
        velocity?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (longPage >= 0 && (e.pointerCount > 1 || hypot(e.x - navStartX, e.y - navStartY) > 10 * density)) stopItemPress()
                if (!readOnly && PalmRules.penRecent(SystemClock.uptimeMillis(), lastPenTime) && e.pointerCount == 1) return
                if (cornerStart) {
                    if (e.pointerCount != 1) cornerStart = false
                    else {
                        val dx = e.x - navStartX; val dy = e.y - navStartY
                        val moved = hypot(dx, dy)
                        if (!cornerFired && dy > 24 * density && dy > abs(dx)) { cornerFired = true; listener?.onCornerReveal() }
                        if (cornerFired || moved < 24 * density) return // the swipe only shows the tabs; wait until it's clear what it is
                        cornerStart = false
                        lastFocusX = e.x; lastFocusY = e.y // another direction: carry on as a normal drag, without a jump
                    }
                }
                val (fx, fy, span) = focus(e)
                if (e.pointerCount != lastPointerCount) { resetNavAnchor(e); return }
                if (e.pointerCount == 1 && horizontal && zoomedIn() && navAxis == 0) {
                    // Zoomed in: pan, unless the drag is sideways past the page's edge (then it turns the page).
                    val dx0 = fx - navStartX; val dy0 = fy - navStartY
                    if (hypot(dx0, dy0) < 10 * density) { lastFocusX = fx; lastFocusY = fy; lastSpan = span; return }
                    navAxis = if (abs(dx0) > abs(dy0) * 1.5f && atEdgeFor(dx0)) 1 else 3
                }
                if (e.pointerCount == 1 && horizontal && (!zoomedIn() || navAxis == 1)) {
                    // Book mode: the one page follows the finger sideways; release flips or snaps back.
                    val atEnd = hPage == lastVisible(); val atStart = hPage == firstVisible()
                    val dx = fx - navStartX
                    if (navAxis == 0) {
                        val dy = fy - navStartY
                        if (hypot(dx, dy) < 10 * density) { lastFocusX = fx; lastFocusY = fy; lastSpan = span; return }
                        navAxis = if (abs(dy) > abs(dx) * 1.2f && pageTallerThanScreen()) 2 else 1
                    }
                    if (navAxis == 2) {
                        // Up/down within a page taller than the screen (landscape).
                        offY += fy - lastFocusY
                        lastFocusX = fx; lastFocusY = fy; lastSpan = span
                        clampViewport(); invalidate()
                        return
                    }
                    if (curl) {
                        // Page curl: the leaf folds over under the finger.
                        val vis = visibleList(); val pos = vis.indexOf(hPage)
                        val next = vis.getOrNull(pos + 1); val prev = vis.getOrNull(pos - 1)
                        if (turn == null && abs(dx) > 10 * density) {
                            if (dx < 0 && next != null) turn = Turn(hPage, next, forward = true)
                            else if (dx < 0 && next == null && atEnd && startedAtEnd)
                                turn = Turn(hPage, -1, forward = true).also { it.blank = blankFor(note.pages[hPage]) }
                            else if (dx > 0 && prev != null) turn = Turn(prev, hPage, forward = false)
                        }
                        turn?.let { tr ->
                            if (tr.t == 0f || tr.t == 1f) {
                                val ph = note.pages[tr.top].height
                                val py = ((fy - offY) / scale).coerceIn(0f, ph)
                                tr.tilt = 0.3f * ((py - ph / 2) / (ph / 2))
                            }
                            val wpx = min(note.pages[tr.top].width * scale, width.toFloat())
                            tr.t = if (tr.forward) (-dx / wpx).coerceIn(0f, 1f) else (1f - dx / wpx).coerceIn(0f, 1f)
                            // Adding a page: the hint shows progress towards a third of the screen.
                            pull = if (tr.adding) -dx else 0f; flipDx = 0f
                            lastFocusX = fx; lastFocusY = fy; lastSpan = span
                            invalidate()
                            return
                        }
                    }
                    when {
                        dx < 0 && atEnd && startedAtEnd -> { pull = -dx; flipDx = -pullShown() }
                        dx > 0 && atStart -> { pull = 0f; flipDx = dx * 0.3f } // nothing before: rubber band
                        else -> { pull = 0f; flipDx = dx }
                    }
                    lastFocusX = fx; lastFocusY = fy; lastSpan = span
                    invalidate()
                    return
                }
                if (e.pointerCount == 1 && horizontal) {
                    // Zoomed in: pan within the page.
                    offX += fx - lastFocusX; offY += fy - lastFocusY
                    lastFocusX = fx; lastFocusY = fy; lastSpan = span
                    clampViewport(); invalidate()
                    return
                }
                if (e.pointerCount == 1) {
                    // One finger: scroll, with a rubber-band pull past the last page.
                    offX += fx - lastFocusX
                    rawY += fy - lastFocusY
                    val minY = minScrollY()
                    if (rawY < minY && startedAtEnd) { pull = minY - rawY; offY = minY - pullShown() }
                    else if (rawY < minY) { pull = 0f; rawY = minY; offY = minY }
                    else { pull = 0f; offY = min(rawY, maxScrollY()); rawY = offY }
                    lastFocusX = fx; lastFocusY = fy; lastSpan = span
                    val cw = PAGE_WIDTH * scale
                    offX = if (cw <= width) (width - cw) / 2f else offX.coerceIn(width - cw - 24 * density, 24 * density)
                    invalidate(); reportPage()
                    return
                }
                pull = 0f
                if (horizontal && flipDx != 0f) { flipDx = 0f }
                offX += fx - lastFocusX
                offY += fy - lastFocusY
                if (e.pointerCount >= 2 && lastSpan > 10f && span > 10f) {
                    val newScale = (scale * span / lastSpan).coerceIn(fitScale() * 0.5f, fitScale() * 5f)
                    val f = newScale / scale
                    offX = fx - (fx - offX) * f
                    offY = fy - (fy - offY) * f
                    scale = newScale
                }
                lastFocusX = fx; lastFocusY = fy; lastSpan = span
                clampViewport(); rawY = offY; invalidate(); reportPage()
            }
            MotionEvent.ACTION_POINTER_UP -> resetNavAnchor(e, skip = e.actionIndex)
            MotionEvent.ACTION_UP -> {
                stopItemPress()
                // A quick finger tap on a page link follows it.
                if (turn == null && e.eventTime - e.downTime < 350 && hypot(e.x - navStartX, e.y - navStartY) < 12 * density) {
                    val p = toContent(e.x, e.y)
                    val pi = pageAt(p.x, p.y)
                    val page = note.pages.getOrNull(pi)
                    val lx = p.x - (pageLefts.getOrNull(pi) ?: 0f); val ly = p.y - (pageTops.getOrNull(pi) ?: 0f)
                    val sel = selection
                    val inSel = sel != null && sel.pageIndex == pi && sel.currentBounds().contains(lx, ly)
                    // A tap away from a long-press selection lets it go and goes back to the pen.
                    if (sel != null && longSelected && !inSel) {
                        velocity?.recycle(); velocity = null; mode = Mode.NONE; flipDx = 0f; pull = 0f
                        releaseToPen(); lastTapAt = 0L; invalidate(); return
                    }
                    // A double tap on something editable opens its edit box.
                    if (!readOnly && page != null && (inSel || editableAt(pi, lx, ly)) && secondTap(e.x, e.y, e.eventTime)) {
                        if (inSel) dropSelection()
                        if (openEditorAt(pi, lx, ly)) {
                            velocity?.recycle(); velocity = null; mode = Mode.NONE; flipDx = 0f; pull = 0f
                            invalidate(); return
                        }
                    }
                    // A pinned block's book label opens the book there.
                    page?.let { pinAt(it, lx, ly) }?.let { pin ->
                        velocity?.recycle(); velocity = null; mode = Mode.NONE; flipDx = 0f; pull = 0f
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        listener?.onOpenPin(pin); invalidate(); return
                    }
                    if (page != null && labelsAlpha() <= 0f && pinEdgeAt(page, lx, ly)) {
                        velocity?.recycle(); velocity = null; mode = Mode.NONE; flipDx = 0f; pull = 0f
                        showPinLabels(); return
                    }
                    // The contents page: a tap on an entry goes there.
                    page?.figures?.firstOrNull { it.kind == FigureKind.CONTENTS && FigureRenderer.bounds(it).contains(lx, ly) }
                        ?.let { FigureRenderer.tocEntryAt(it, ly) }?.let { entry ->
                            velocity?.recycle(); velocity = null; mode = Mode.NONE; flipDx = 0f; pull = 0f
                            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            val target = note.pages.indexOfFirst { p -> p.id == entry.pageId }
                            if (target >= 0) listener?.onOpenSection(target, entry.y)
                            invalidate(); return
                        }
                    page?.figures?.lastOrNull { it.kind == FigureKind.LINK && FigureRenderer.bounds(it).apply { inset(-8f, -8f) }.contains(lx, ly) }?.link?.let { link ->
                        velocity?.recycle(); velocity = null; mode = Mode.NONE; flipDx = 0f; pull = 0f
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        listener?.onOpenLink(link); invalidate()
                        return
                    }
                }
                if (cornerStart && (cornerFired || (e.eventTime - e.downTime < 350 && hypot(e.x - navStartX, e.y - navStartY) < 12 * density))) {
                    if (!cornerFired) listener?.onCornerReveal()
                    cornerStart = false; velocity?.recycle(); velocity = null; mode = Mode.NONE; invalidate()
                    return
                }
                turn?.takeIf { !it.animating }?.let { tr ->
                    // Finish the turn if it went a quarter of the way (or was flicked); otherwise fall back.
                    val vx = velocity?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
                    velocity?.recycle(); velocity = null; mode = Mode.NONE
                    val done = when {
                        tr.adding -> pullReady() && abs(vx) < 1500f // deliberate pull of a third of the screen, not a fling
                        tr.forward -> tr.t > 0.25f || vx < -1000f
                        else -> tr.t < 0.75f || vx > 1000f
                    }
                    pull = 0f
                    animateTurn(tr, if (tr.forward == done) 1f else 0f)
                    return
                }
                if (pull > 0f) {
                    // Deliberate pulls only: a fast fling that overshoots the end never adds a page.
                    val v = velocity?.let { it.computeCurrentVelocity(1000); if (horizontal) it.xVelocity else it.yVelocity } ?: 0f
                    val add = pullReady() && abs(v) < 1500f
                    pull = 0f; clampViewport()
                    velocity?.recycle(); velocity = null; mode = Mode.NONE
                    if (add) { flipDx = 0f; performHapticFeedback(HapticFeedbackConstants.CONFIRM); listener?.onAddPageAtEnd() }
                    else if (horizontal) snapBack()
                    invalidate()
                    return
                }
                if (horizontal && (!zoomedIn() || navAxis == 1) && navAxis != 2 && navAxis != 3) {
                    // Flip if the swipe went far enough or fast enough; otherwise snap back.
                    val vx = velocity?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
                    val vis = visibleList()
                    val pos = vis.indexOf(hPage).coerceAtLeast(0)
                    velocity?.recycle(); velocity = null; mode = Mode.NONE
                    val next = vis.getOrNull(pos + 1); val prev = vis.getOrNull(pos - 1)
                    when {
                        (flipDx < -width * 0.2f || (vx < -1000f && flipDx < -24 * density)) && next != null -> { flipDx = 0f; flipTo(next, forward = true) }
                        (flipDx > width * 0.2f || (vx > 1000f && flipDx > 24 * density)) && prev != null -> { flipDx = 0f; flipTo(prev, forward = false) }
                        flipDx != 0f -> snapBack()
                    }
                    invalidate()
                    return
                }
                velocity?.let { v ->
                    v.computeCurrentVelocity(1000)
                    val vy = v.yVelocity; val vx = v.xVelocity
                    if (abs(vy) > 400 || abs(vx) > 400) {
                        val p = note.pages.getOrNull(hPage)
                        val cw = (if (horizontal && p != null) p.width else PAGE_WIDTH) * scale
                        val ch = contentHeight * scale
                        if (horizontal) scroller.fling(
                            offX.toInt(), offY.toInt(), vx.toInt(), vy.toInt(),
                            min(width - cw, 0f).toInt() - 100, max(0f, width - cw).toInt() + 100,
                            min(height - ch, 0f).toInt() - 100, max(0f, height - ch).toInt() + 100,
                        ) else scroller.fling(
                            offX.toInt(), offY.toInt(), vx.toInt(), vy.toInt(),
                            min(width - cw, 0f).toInt() - 100, max(0f, width - cw).toInt() + 100,
                            min(minScrollY(), maxScrollY()).toInt(), maxScrollY().toInt(),
                        )
                        postInvalidateOnAnimation()
                    }
                    v.recycle()
                }
                velocity = null; mode = Mode.NONE
                invalidate() // settled: sharpen if zoomed in
            }
            MotionEvent.ACTION_CANCEL -> {
                // The system took the touch away (e.g. palm rejection when the pen comes near):
                // fold a half-started turn back flat instead of leaving it on screen.
                turn?.takeIf { !it.animating }?.let { animateTurn(it, if (it.forward) 0f else 1f) }
                pull = 0f; clampViewport()
                if (horizontal && flipDx != 0f) snapBack()
                velocity?.recycle(); velocity = null; mode = Mode.NONE
                invalidate()
            }
        }
    }


    // ----- tools -----
    private class FloatList { var data = FloatArray(768); var size = 0
        fun add(a: Float, b: Float, c: Float) {
            if (size + 3 > data.size) data = data.copyOf(data.size * 2)
            data[size++] = a; data[size++] = b; data[size++] = c
        }
        fun clear() { size = 0 }
    }

    private var activeTool = Tool.PEN
    private var livePage = -1
    private val livePts = FloatList()
    private var smoothX = 0f
    private var smoothY = 0f
    private var eraseBefore: PageContent? = null
    private var lassoPath: Path? = null
    private val lassoPts = ArrayList<PointF>()
    private var downX = 0f
    private var downY = 0f
    private var upX = 0f
    private var upY = 0f
    private var liveIsStylus = false

    // ----- hold still to turn the stroke into a shape -----
    private var snapped = false
    private var holdX = 0f
    private var holdY = 0f
    private val holdRunnable = Runnable { trySnapShape() }

    private fun armHold(x: Float, y: Float) {
        holdX = x; holdY = y
        removeCallbacks(holdRunnable)
        postDelayed(holdRunnable, 380)
    }

    private fun trySnapShape() {
        if (mode != Mode.DRAW || snapped || livePage < 0) return
        if (activeTool != Tool.PEN && activeTool != Tool.HIGHLIGHTER) return
        val shape = ShapeRecognizer.recognize(livePts.data, livePts.size / 3) ?: return
        livePts.clear()
        for (i in 0 until shape.size / 3) livePts.add(shape[i * 3], shape[i * 3 + 1], shape[i * 3 + 2])
        snapped = true
        performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        invalidate()
    }

    /**
     * Pen gestures on text typed in place of handwriting, across most of a word through its letters:
     * one pass (a strike) brings the handwriting back; going back and forth (two or more turns) deletes it.
     * One stroke (one undo step). Returns true if it did either.
     */
    private fun tryHandGesture(page: Page): Boolean {
        val n = livePts.size / 3
        if (n < 2 || page.texts.none { it.font == "hand" }) return false
        val d = livePts.data
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE; var ySum = 0f
        for (i in 0 until n) { val x = d[i * 3]; val y = d[i * 3 + 1]; x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y); ySum += y }
        val w = x1 - x0
        if (w < 10f) return false
        // turns in x: the pen reverses after travelling at least a third of the width
        var turns = 0; var dir = 0; var anchor = d[0]; val step = w / 3
        for (i in 1 until n) {
            val x = d[i * 3]
            if (dir >= 0 && x < anchor - step) { if (dir > 0) turns++; dir = -1; anchor = x }
            else if (dir <= 0 && x > anchor + step) { if (dir < 0) turns++; dir = 1; anchor = x }
            else if ((dir > 0 && x > anchor) || (dir < 0 && x < anchor)) anchor = x
        }
        var len = 0f
        for (i in 1 until n) len += hypot(d[i * 3] - d[i * 3 - 3], d[i * 3 + 1] - d[i * 3 - 2])
        val strike = turns == 0 && y1 - y0 <= w * 0.3f && len <= w * 1.3f
        val scribble = turns >= 2
        if (!strike && !scribble) return false
        val cy = ySum / n
        val hits = page.texts.filter { t ->
            if (t.font != "hand") return@filter false
            val l = PageRenderer.textLayout(t)
            if (l.lineCount != 1) return@filter false
            val tw = l.getLineWidth(0); val base = t.y + l.getLineBaseline(0)
            val over = min(x1, t.x + tw) - max(x0, t.x)
            over >= tw * 0.6f && cy in (base - t.size * 0.8f)..(base + t.size * 0.25f) &&
                (if (strike) !t.ink.isNullOrEmpty() && y1 - y0 <= t.size * 0.6f else true)
        }
        if (hits.isEmpty()) return false
        // a strike crosses out words; a ruled line (a table's row line) runs on past them
        if (strike && !LiveRules.strikeCovers(x0, x1, hits.map { it.x to it.x + PageRenderer.textLayout(it).getLineWidth(0) })) return false
        val before = page.content()
        val ids = hits.map { it.id }.toSet()
        page.texts = page.texts.filter { it.id !in ids }
        if (strike) {
            com.notedrop.app.latex.HwLog.i("Correction", "struck out (back to ink): " + hits.joinToString(" | ") { it.text })
            hits.forEach { com.notedrop.app.latex.HwSamples.removed(it.text, it.ink, "struck") }
            page.strokes = page.strokes + hits.flatMap { it.ink!! }
        } else {
            com.notedrop.app.latex.HwLog.i("Correction", "scribbled away: " + hits.joinToString(" | ") { it.text })
            hits.forEach { com.notedrop.app.latex.HwSamples.removed(it.text, it.ink, "scribbled") }
        }
        commit(note.pages.indexOf(page), before)
        return true
    }

    /** A scribble over existing content erases that content (one undo step). Returns true if it did. */
    private fun tryScribbleErase(page: Page): Boolean {
        val n = livePts.size / 3
        val area = ScribbleDetector.scribbleArea(livePts.data, n) ?: return false
        val strokes = page.strokes.filter { ScribbleDetector.covers(area, it.points, it.pointCount) }
        val texts = page.texts.filter { t ->
            if (t.font == "hand") {
                // typed in place of handwriting: judged by its letters, as ink is (the text box is roomier)
                val l = PageRenderer.textLayout(t)
                val w = (0 until l.lineCount).maxOfOrNull { l.getLineWidth(it) } ?: 0f
                val base = t.y + l.getLineBaseline(0)
                val bottom = t.y + l.getLineBaseline(l.lineCount - 1) + t.size * 0.2f
                ScribbleDetector.covers(area, Box(t.x, base - t.size * 0.7f, t.x + w, bottom), 0.4f)
            } else {
                val b = PageRenderer.textBounds(t); ScribbleDetector.covers(area, Box(b.left, b.top, b.right, b.bottom), 0.4f)
            }
        }
        val images = page.images.filter { ScribbleDetector.covers(area, Box(it.x, it.y, it.x + it.w, it.y + it.h), 0.6f) }
        val stickies = page.stickies.filter { ScribbleDetector.covers(area, Box(it.x, it.y, it.x + it.w, it.y + it.h), 0.4f) }
        val tables = page.tables.filter { ScribbleDetector.covers(area, Box(it.x, it.y, it.x + it.w, it.y + it.h), 0.4f) }
        val figures = page.figures.filter { ScribbleDetector.covers(area, Box(it.x, it.y, it.x + it.w, it.y + it.h), 0.4f) }
        if (strokes.isEmpty() && texts.isEmpty() && images.isEmpty() && stickies.isEmpty() && tables.isEmpty() && figures.isEmpty()) return false
        val before = page.content()
        val sIds = strokes.map { it.id }.toSet(); val tIds = texts.map { it.id }.toSet(); val iIds = images.map { it.id }.toSet()
        texts.filter { it.font == "hand" }.takeIf { it.isNotEmpty() }?.let { h -> com.notedrop.app.latex.HwLog.i("Correction", "scribbled away: " + h.joinToString(" | ") { it.text })
            h.forEach { com.notedrop.app.latex.HwSamples.removed(it.text, it.ink, "scribbled") } }
        page.strokes = page.strokes.filter { it.id !in sIds }
        page.texts = page.texts.filter { it.id !in tIds }
        page.images = page.images.filter { it.id !in iIds }
        val kIds = stickies.map { it.id }.toSet()
        page.stickies = page.stickies.filter { it.id !in kIds }
        val bIds = tables.map { it.id }.toSet()
        page.tables = page.tables.filter { it.id !in bIds }
        val fIds = figures.map { it.id }.toSet()
        page.figures = page.figures.filter { it.id !in fIds }
        commit(livePage, before)
        performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        return true
    }
    private var dragMode = 0 // 0 none, 1 move, 2 resize
    private var dragLast = PointF()
    private var resizeAnchor = PointF()
    private var resizeStartDist = 1f
    private var resizeStartMatrix = Matrix()

    /**
     * Book mode: ends any page turn, slide or pull before the pen writes. A palm resting on the
     * screen can start a turn a few pixels in; while a turn is on screen the page is drawn as a
     * bent bitmap, which doesn't include the stroke being written, so the ink only showed on lift.
     */
    private fun settlePageMotion() {
        turn?.let { tr ->
            if (tr.animating) { tr.start = 0L; stepTurn() } // jump to its end
            else turn = null                               // barely started: the page stays put
        }
        turn = null; flip = null; flipDx = 0f; pull = 0f
        scroller.forceFinished(true)
    }

    private fun startDraw(e: MotionEvent, i: Int) {
        settlePageMotion()
        mode = Mode.DRAW
        drawPointer = e.getPointerId(i)
        val stylusButton = (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        if (stylusButton) btnDownAt = -1L
        activeTool = if (e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER || stylusButton) Tool.ERASER else tool
        if (note.pages.isEmpty() || pageTops.size != note.pages.size) relayout()
        if (!visible(pageAt(toContent(e.getX(i), e.getY(i)).x, toContent(e.getX(i), e.getY(i)).y))) return
        if (note.pages.isEmpty()) return
        liveIsStylus = e.getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
        val p = toContent(e.getX(i), e.getY(i))
        livePage = pageAt(p.x, p.y)
        val lx = p.x - pageLefts[livePage]; val ly = p.y - pageTops[livePage]
        downX = e.getX(i); downY = e.getY(i); upX = downX; upY = downY
        drawDownAt = e.eventTime
        smoothX = lx; smoothY = ly
        val page = note.pages[livePage]
        val sym = pendingSymbol
        if (sym != null && (activeTool == Tool.PEN || activeTool == Tool.HIGHLIGHTER)) {
            // Symbol palette: this tap places the symbol, sized to the ruling.
            pendingSymbol = null
            val sp = if (page.spacing > 0f) page.spacing else legacySpacing(page.background)
            val size = (sp * 1.15f).coerceIn(18f, 60f)
            putText(livePage, null, sym, size, lx - size * 0.3f, ly - size * 0.75f, headline = false)
            livePage = -1
            listener?.onSymbolPlaced()
            return
        }
        // Holding still on a figure or title selects it (not with the eraser, nor inside a selection being moved).
        if (activeTool != Tool.ERASER && selection?.currentBounds()?.contains(lx, ly) != true) armLongPress(livePage, lx, ly) else stopItemPress()
        when (activeTool) {
            Tool.PEN, Tool.HIGHLIGHTER -> {
                if (selection != null) dropSelection()
                livePts.clear(); livePts.add(lx, ly, pressure(e, i))
                liveOnCard = page.figures.any { FigureRenderer.isCard(it) && FigureRenderer.bounds(it).contains(lx, ly) }
                snapped = false
                armHold(lx, ly)
            }
            Tool.ERASER -> { eraseBefore = page.content(); eraseAt(page, lx, ly) }
            Tool.LASSO -> startLasso(lx, ly)
            Tool.TEXT, Tool.STICKY -> {}
        }
        invalidate()
    }

    private fun pressure(e: MotionEvent, i: Int) = if (liveIsStylus) e.getPressure(i) else 0.55f

    private fun moveDraw(sx: Float, sy: Float, rawPressure: Float, e: MotionEvent) {
        if (livePage < 0) return
        upX = sx; upY = sy
        if (longPage >= 0 && hypot(sx - downX, sy - downY) > 8 * density) stopItemPress()
        val p = toContent(sx, sy)
        val lx = p.x - pageLefts[livePage]; val ly = p.y - pageTops[livePage]
        val page = note.pages[livePage]
        when (activeTool) {
            Tool.PEN, Tool.HIGHLIGHTER -> {
                if (snapped) return // shape is fixed until the pen lifts
                if (hypot(lx - holdX, ly - holdY) > 5f * density / scale) armHold(lx, ly)
                // Light stabilisation: smooths jitter without visible lag.
                smoothX += (lx - smoothX) * 0.6f; smoothY += (ly - smoothY) * 0.6f
                val pr = if (liveIsStylus) rawPressure else 0.55f
                livePts.add(smoothX, smoothY, pr)
            }
            Tool.ERASER -> eraseAt(page, lx, ly)
            Tool.LASSO -> moveLasso(lx, ly)
            Tool.TEXT, Tool.STICKY -> {}
        }
        invalidate()
    }

    private fun endDraw() {
        stopItemPress()
        if (livePage < 0) return
        val page = note.pages[livePage]
        // A quick tap on something editable: two of them open its edit box (the first tap's dot is taken back).
        val now = android.os.SystemClock.uptimeMillis()
        val tap = !readOnly && now - drawDownAt < 300 && hypot(upX - downX, upY - downY) < 12 * density
        val tp = toContent(downX, downY)
        val tlx = tp.x - pageLefts[livePage]; val tly = tp.y - pageTops[livePage]
        val sel = selection
        val inSel = sel != null && sel.pageIndex == livePage && sel.currentBounds().contains(tlx, tly)
        var firstDot = false
        if (tap && activeTool != Tool.ERASER && (inSel || editableAt(livePage, tlx, tly))) {
            if (secondTap(downX, downY, now, if (activeTool == Tool.LASSO) 32f else 10f)) {
                tapDotEdit?.let { ed -> if (undoStack.lastOrNull() === ed) { undoStack.removeLast(); page.set(ed.before); invalidatePage(page); changed() } }
                tapDotEdit = null
                if (inSel) dropSelection()
                dragMode = 0
                removeCallbacks(holdRunnable)
                livePts.clear(); lassoPath = null; eraseBefore = null; eraseX = Float.NaN
                val pi = livePage; livePage = -1
                openEditorAt(pi, tlx, tly)
                invalidate(); return
            }
            firstDot = activeTool == Tool.PEN || activeTool == Tool.HIGHLIGHTER
        } else lastTapAt = 0L
        tapDotEdit = null
        when (activeTool) {
            Tool.PEN, Tool.HIGHLIGHTER -> if (livePts.size >= 3 &&
                !(activeTool == Tool.PEN && !snapped && (tryHandGesture(page) || tryScribbleErase(page)))) {
                val before = page.content()
                val ink = if (activeTool == Tool.PEN) penInk else Ink.HIGHLIGHTER
                val stroke = Stroke(
                    newId(), ink,
                    if (ink != Ink.HIGHLIGHTER) penColor else highlighterColor,
                    if (ink != Ink.HIGHLIGHTER) penWidth else highlighterWidth,
                    compactPoints(livePts.data, livePts.size / 3),
                )
                val oldVersion = ver(page)
                page.strokes = page.strokes + stroke
                newBand = Pins.bands(Page("", strokes = listOf(stroke))).firstOrNull()
                commit(livePage, before)
                if (firstDot) tapDotEdit = undoStack.lastOrNull()
                paintStroke(page, stroke, oldVersion) // no page re-render for a new stroke
                if (ink != Ink.HIGHLIGHTER) listener?.onPenStroke(livePage, stroke, drawDownAt, android.os.SystemClock.uptimeMillis())
            }
            Tool.ERASER -> eraseBefore?.let { b -> if (b != page.content()) commit(livePage, b) }
            Tool.LASSO -> endLasso()
            Tool.TEXT -> if (hypot(downX - upX, downY - upY) < 24 * density) requestText()
            Tool.STICKY -> if (hypot(downX - upX, downY - upY) < 24 * density) requestSticky()
        }
        removeCallbacks(holdRunnable)
        livePts.clear(); livePage = -1; lassoPath = null; eraseBefore = null; eraseX = Float.NaN
        invalidate()
    }

    /** Symbol palette: the next pen tap places this text. */
    var pendingSymbol: String? = null

    private fun cancelDraw() {
        removeCallbacks(holdRunnable)
        stopItemPress()
        if (activeTool == Tool.ERASER && livePage >= 0) eraseBefore?.let { note.pages[livePage].set(it); invalidatePage(note.pages[livePage]) }
        livePts.clear(); livePage = -1; lassoPath = null; eraseBefore = null; mode = Mode.NONE; eraseX = Float.NaN
        invalidate()
    }

    // ----- eraser: removes whole strokes it touches -----
    private val boundsCache = HashMap<Long, RectF>()

    private var eraseX = Float.NaN
    private var eraseY = Float.NaN
    private val eraserRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xCC8A93A6.toInt() }
    private val eraserFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x228A93A6 }
    private fun eraserRadius() = 10f * density / scale

    private fun eraseAt(page: Page, x: Float, y: Float) {
        eraseX = x; eraseY = y
        val r = eraserRadius()
        if (page.tables.isNotEmpty()) eraseInTables(page, x, y, r)
        if (page.figures.isNotEmpty()) eraseInFigures(page, x, y, r)
        val hit = page.strokes.filter { s ->
            val b = boundsCache.getOrPut(s.id) { PageRenderer.strokeBounds(s) }
            if (x < b.left - r || x > b.right + r || y < b.top - r || y > b.bottom + r) return@filter false
            touches(s, x, y, r + s.width / 2f)
        }
        if (hit.isNotEmpty()) {
            val ids = hit.map { it.id }.toSet()
            page.strokes = page.strokes.filter { it.id !in ids }
            invalidatePage(page)
        }
        // Text typed in place of handwriting erases like ink, a character at a time; what is left either
        // side stays exactly where it was (the right part becomes its own piece).
        var texts = page.texts; var touched = false
        for (t in page.texts) {
            if (t.font != "hand") continue
            val l = PageRenderer.textLayout(t)
            if (l.lineCount != 1) continue
            val w = l.getLineWidth(0)
            if (x < t.x - r || x > t.x + w + r || y < t.y - r || y > t.y + l.height + r) continue
            val off = l.getOffsetForHorizontal(0, (x - t.x).coerceIn(0f, w))
            // the character under the eraser: the one whose box holds x
            val i = (if (off > 0 && l.getPrimaryHorizontal(off) > x - t.x) off - 1 else off).coerceIn(0, t.text.length - 1)
            val left = t.text.substring(0, i).trimEnd(); val right = t.text.substring(i + 1)
            com.notedrop.app.latex.HwLog.i("Correction", "erased '${t.text[i]}' from: ${t.text}")
            com.notedrop.app.latex.HwSamples.removed(t.text, t.ink, "erased")
            val rightTrim = right.trimStart()
            val rx = t.x + l.getPrimaryHorizontal(i + 1 + right.length - rightTrim.length)
            // the stored handwriting goes with the piece it sits under
            val cut = t.x + (l.getPrimaryHorizontal(i) + l.getPrimaryHorizontal(i + 1)) / 2
            val (inkL, inkR) = (t.ink ?: emptyList()).partition { PageRenderer.strokeBounds(it).centerX() < cut }
            texts = texts.filter { it.id != t.id } +
                listOfNotNull(left.takeIf { it.isNotBlank() }?.let { t.copy(text = it, ink = inkL.ifEmpty { null }) },
                    rightTrim.takeIf { it.isNotBlank() }?.let { t.copy(id = newId(), x = rx, text = it, ink = inkR.ifEmpty { null }) })
            touched = true
        }
        if (touched) { page.texts = texts; invalidatePage(page) }
    }

    /**
     * Eraser on tables: writing in a cell is erased stroke by stroke; touching a table line removes
     * the lines and leaves the writing on the page as ordinary ink.
     */
    private fun eraseInTables(page: Page, x: Float, y: Float, r: Float) {
        var changed = false
        val out = ArrayList<TableItem>()
        for (t in page.tables) {
            if (x < t.x - r || x > t.x + t.w + r || y < t.y - r || y > t.y + t.h + r) { out += t; continue }
            val xs = t.colEdges.map { t.x + it * t.w }; val ys = t.rowEdges.map { t.y + it * t.h }
            val onLine = ys.any { abs(y - it) <= r + 2f && x >= xs.first() - r && x <= xs.last() + r } ||
                xs.any { abs(x - it) <= r + 2f && y >= ys.first() - r && y <= ys.last() + r }
            // Cell writing first: a stroke near a line is more likely what you meant to erase.
            val inkHit = t.ink.filter { k ->
                k.row < t.rows && k.col < t.cols && touches(k.stroke, x - xs[k.col], y - ys[k.row], r + k.stroke.width / 2f)
            }
            when {
                inkHit.isNotEmpty() -> { out += t.copy(ink = t.ink - inkHit.toSet()); changed = true }
                onLine -> {
                    page.strokes = page.strokes + t.ink.filter { it.row < t.rows && it.col < t.cols }.map { k ->
                        val p = k.stroke.points.copyOf()
                        for (i in 0 until k.stroke.pointCount) { p[i * 3] += xs[k.col]; p[i * 3 + 1] += ys[k.row] }
                        Stroke(k.stroke.id, k.stroke.ink, k.stroke.color, k.stroke.width, p)
                    }
                    changed = true
                }
                else -> out += t
            }
        }
        if (changed) { page.tables = out; invalidatePage(page) }
    }

    /**
     * Eraser on figures: handwriting kept inside one (circuit gate labels) is erased stroke by
     * stroke. The figure itself stays: remove it with a scribble or the lasso.
     */
    private fun eraseInFigures(page: Page, x: Float, y: Float, r: Float) {
        var changed = false
        page.figures = page.figures.map { f ->
            if (f.ink.isEmpty() || x < f.x - r || x > f.x + f.w + r || y < f.y - r || y > f.y + f.h + r) return@map f
            val kx = f.baseW / f.w; val ky = f.baseH / f.h
            val hit = f.ink.filter { touches(it, (x - f.x) * kx, (y - f.y) * ky, r * kx + it.width / 2f) }
            if (hit.isEmpty()) f else { changed = true; f.copy(ink = f.ink - hit.toSet()) }
        }
        if (changed) invalidatePage(page)
    }

    private fun touches(s: Stroke, x: Float, y: Float, r: Float): Boolean {
        val p = s.points; val n = s.pointCount
        if (n == 1) return hypot(p[0] - x, p[1] - y) <= r
        for (i in 1 until n) {
            if (segDist(x, y, p[(i - 1) * 3], p[(i - 1) * 3 + 1], p[i * 3], p[i * 3 + 1]) <= r) return true
        }
        return false
    }

    private fun segDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
        val cx = ax + t * dx; val cy = ay + t * dy
        return sqrt((px - cx) * (px - cx) + (py - cy) * (py - cy))
    }

    // ----- text tool -----
    private fun requestText() {
        val page = note.pages[livePage]
        val p = toContent(downX, downY)
        val lx = p.x - pageLefts[livePage]; val ly = p.y - pageTops[livePage]
        page.stickies.lastOrNull { PageRenderer.stickyBounds(it).contains(lx, ly) }?.let {
            listener?.onStickyRequest(livePage, lx, ly, it); return
        }
        page.tables.lastOrNull { PageRenderer.tableBounds(it).contains(lx, ly) }?.let {
            listener?.onTableRequest(livePage, it); return
        }
        page.figures.lastOrNull { FigureRenderer.bounds(it).contains(lx, ly) }?.let {
            listener?.onFigureRequest(livePage, it); return
        }
        val existing = page.texts.lastOrNull { PageRenderer.textBounds(it).contains(lx, ly) }
        listener?.onTextRequest(livePage, lx, ly, existing)
    }

    private fun requestSticky() {
        val page = note.pages[livePage]
        val p = toContent(downX, downY)
        val lx = p.x - pageLefts[livePage]; val ly = p.y - pageTops[livePage]
        val existing = page.stickies.lastOrNull { PageRenderer.stickyBounds(it).contains(lx, ly) }
        listener?.onStickyRequest(livePage, lx, ly, existing)
    }

    /** Adds or edits a sticky note; blank text with an existing note deletes it. */
    fun putSticky(pageIndex: Int, existing: Sticky?, text: String, color: Int, x: Float, y: Float, delete: Boolean = false) {
        val page = note.pages[pageIndex]
        val before = page.content()
        val others = page.stickies.filter { it.id != existing?.id }
        val size = 240f
        page.stickies = if (delete) others else others + (existing?.copy(text = text, color = color) ?: Sticky(
            newId(), (x - size / 2).coerceIn(10f, page.width - size - 10f), (y - size / 2).coerceIn(10f, page.height - size - 10f),
            size, size, text, color,
        ))
        commit(pageIndex, before)
    }

    fun putText(
        pageIndex: Int, existing: TextItem?, text: String, size: Float, x: Float, y: Float,
        headline: Boolean? = existing?.headline, level: Int? = existing?.level, width: Float? = null, font: String? = existing?.font,
    ) {
        val page = note.pages[pageIndex]
        val before = page.content()
        val others = page.texts.filter { it.id != existing?.id }
        page.texts = if (text.isBlank()) others else others + TextItem(
            existing?.id ?: newId(), existing?.x ?: x, existing?.y ?: y,
            existing?.width ?: width ?: min(640f, page.width - x - 20f).coerceAtLeast(200f),
            text, size, existing?.color ?: penColor, headline, level, font = font,
        )
        if (existing == null && text.isNotBlank()) newBand = y to y + size * (1 + text.count { it == '\n' }) * 1.3f
        commit(pageIndex, before)
    }

    // ----- images -----
    fun insertImage(fileName: String, imgW: Int, imgH: Int) {
        val pi = currentPageIndex()
        val page = note.pages[pi]
        val w = min(600f, page.width * 0.6f)
        val h = w * imgH / imgW.coerceAtLeast(1)
        val visCentre = (height / 2f - offY) / scale - pageTops[pi]
        val y = (visCentre - h / 2).coerceIn(20f, max(20f, page.height - h - 20f))
        val before = page.content()
        val img = ImageItem(newId(), fileName, (page.width - w) / 2, y, w, h)
        page.images = page.images + img
        commit(pi, before)
        // Select it right away so it can be moved and resized.
        tool = Tool.LASSO
        liftSelection(pi, emptyList(), listOf(img), emptyList(), emptyList())
    }

    // ---------- lasso selection ----------
    private inner class Selection(
        val pageIndex: Int, val before: PageContent,
        var strokes: List<Stroke>, var images: List<ImageItem>, var texts: List<TextItem>, var stickies: List<Sticky>,
        var tables: List<TableItem> = emptyList(),
        var figures: List<FigureItem> = emptyList(),
    ) {
        val matrix = Matrix()
        var changed = false
        val base: RectF = RectF().also { r ->
            var first = true
            fun add(b: RectF) { if (first) { r.set(b); first = false } else r.union(b) }
            strokes.forEach { add(PageRenderer.strokeBounds(it)) }
            images.forEach { add(RectF(it.x, it.y, it.x + it.w, it.y + it.h)) }
            texts.forEach { add(PageRenderer.textBounds(it)) }
            stickies.forEach { add(PageRenderer.stickyBounds(it)) }
            tables.forEach { add(PageRenderer.tableBounds(it)) }
            figures.forEach { add(FigureRenderer.bounds(it)) }
        }
        fun currentBounds() = RectF(base).also { matrix.mapRect(it) }
    }

    private var selection: Selection? = null
    val hasSelection get() = selection != null

    private fun startLasso(x: Float, y: Float) {
        val s = selection
        if (s != null && s.pageIndex == livePage) {
            val b = s.currentBounds()
            val handleR = 22 * density / scale
            if (hypot(x - b.right, y - b.bottom) <= handleR) {
                dragMode = 2
                resizeAnchor.set(b.left, b.top)
                resizeStartDist = max(1f, hypot(x - b.left, y - b.top))
                resizeStartMatrix.set(s.matrix)
                return
            }
            if (b.contains(x, y)) { dragMode = 1; dragLast.set(x, y); return }
        }
        if (s != null && longSelected) { releaseToPen(); livePage = -1; return }
        dropSelection()
        dragMode = 0
        lassoPts.clear(); lassoPts.add(PointF(x, y))
        lassoPath = Path().apply { moveTo(x, y) }
    }

    private fun moveLasso(x: Float, y: Float) {
        val s = selection
        when {
            dragMode == 1 && s != null -> {
                s.matrix.postTranslate(x - dragLast.x, y - dragLast.y); dragLast.set(x, y); s.changed = true
            }
            dragMode == 2 && s != null -> {
                val f = (hypot(x - resizeAnchor.x, y - resizeAnchor.y) / resizeStartDist).coerceIn(0.1f, 10f)
                s.matrix.set(resizeStartMatrix)
                s.matrix.postScale(f, f, resizeAnchor.x, resizeAnchor.y)
                s.changed = true
            }
            else -> { lassoPts.add(PointF(x, y)); lassoPath?.lineTo(x, y) }
        }
    }

    private fun endLasso() {
        if (dragMode != 0) { dragMode = 0; return }
        if (lassoPts.size < 3) return
        val page = note.pages[livePage]
        val poly = lassoPts.toList()
        val strokes = page.strokes.filter { s ->
            val n = s.pointCount
            var inside = 0
            for (i in 0 until n) if (pointInPoly(s.points[i * 3], s.points[i * 3 + 1], poly)) inside++
            inside >= max(1, (n * 0.6f).toInt())
        }
        val images = page.images.filter { pointInPoly(it.x + it.w / 2, it.y + it.h / 2, poly) }
        val texts = page.texts.filter { t -> PageRenderer.textBounds(t).let { pointInPoly(it.centerX(), it.centerY(), poly) } }
        val stickies = page.stickies.filter { st -> PageRenderer.stickyBounds(st).let { pointInPoly(it.centerX(), it.centerY(), poly) } }
        val tables = page.tables.filter { t -> PageRenderer.tableBounds(t).let { pointInPoly(it.centerX(), it.centerY(), poly) } }
        val figures = page.figures.filter { f -> FigureRenderer.bounds(f).let { pointInPoly(it.centerX(), it.centerY(), poly) } }
        if (strokes.isEmpty() && images.isEmpty() && texts.isEmpty() && stickies.isEmpty() && tables.isEmpty() && figures.isEmpty()) return
        liftSelection(livePage, strokes, images, texts, stickies, tables, figures)
    }

    private fun pointInPoly(x: Float, y: Float, poly: List<PointF>): Boolean {
        var inside = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[j]
            if ((a.y > y) != (b.y > y) && x < (b.x - a.x) * (y - a.y) / (b.y - a.y) + a.x) inside = !inside
            j = i
        }
        return inside
    }

    /** Selected items are lifted off the page and drawn floating until dropped. */
    private fun liftSelection(
        pi: Int, strokes: List<Stroke>, images: List<ImageItem>, texts: List<TextItem>, stickies: List<Sticky>,
        tables: List<TableItem> = emptyList(),
        figures: List<FigureItem> = emptyList(),
    ) {
        val page = note.pages[pi]
        val before = page.content()
        val sIds = strokes.map { it.id }.toSet(); val iIds = images.map { it.id }.toSet(); val tIds = texts.map { it.id }.toSet()
        page.strokes = page.strokes.filter { it.id !in sIds }
        page.images = page.images.filter { it.id !in iIds }
        page.texts = page.texts.filter { it.id !in tIds }
        val kIds = stickies.map { it.id }.toSet()
        page.stickies = page.stickies.filter { it.id !in kIds }
        val bIds = tables.map { it.id }.toSet()
        page.tables = page.tables.filter { it.id !in bIds }
        val fIds = figures.map { it.id }.toSet()
        page.figures = page.figures.filter { it.id !in fIds }
        selection = Selection(pi, before, strokes, images, texts, stickies, tables, figures)
        invalidatePage(page)
        listener?.onSelectionChanged(true)
    }

    /** Puts the selection back on the page with any move/resize applied. */
    fun dropSelection() {
        longSelected = false
        val s = selection ?: return
        selection = null
        val page = note.pages[s.pageIndex]
        val m = s.matrix
        val f = FloatArray(9).also { m.getValues(it) }[Matrix.MSCALE_X]
        val moved = s.strokes.map { st ->
            val pts = st.points.copyOf()
            val xy = FloatArray(2)
            for (i in 0 until st.pointCount) {
                xy[0] = pts[i * 3]; xy[1] = pts[i * 3 + 1]; m.mapPoints(xy)
                pts[i * 3] = xy[0]; pts[i * 3 + 1] = xy[1]
            }
            Stroke(newId(), st.ink, st.color, st.width * f, pts).also { boundsCache.remove(st.id) }
        }
        val imgs = s.images.map { im ->
            val r = RectF(im.x, im.y, im.x + im.w, im.y + im.h).also { m.mapRect(it) }
            im.copy(x = r.left, y = r.top, w = r.width(), h = r.height())
        }
        val txts = s.texts.map { t ->
            val xy = floatArrayOf(t.x, t.y).also { m.mapPoints(it) }
            t.copy(x = xy[0], y = xy[1], width = t.width * f, size = t.size * f, ink = t.ink?.map { st ->
                val pts = st.points.copyOf(); val q = FloatArray(2)
                for (i in 0 until st.pointCount) { q[0] = pts[i * 3]; q[1] = pts[i * 3 + 1]; m.mapPoints(q); pts[i * 3] = q[0]; pts[i * 3 + 1] = q[1] }
                Stroke(st.id, st.ink, st.color, st.width * f, pts)
            })
        }
        page.strokes = page.strokes + moved
        page.images = page.images + imgs
        page.texts = page.texts + txts
        page.stickies = page.stickies + s.stickies.map { k ->
            val r = RectF(k.x, k.y, k.x + k.w, k.y + k.h).also { m.mapRect(it) }
            k.copy(x = r.left, y = r.top, w = r.width(), h = r.height(), textSize = k.textSize * f)
        }
        page.tables = page.tables + s.tables.map { t ->
            val r = RectF(t.x, t.y, t.x + t.w, t.y + t.h).also { m.mapRect(it) }
            val k = r.width() / t.w // uniform scale from a lasso resize (1 for a move)
            t.copy(x = r.left, y = r.top, w = r.width(), h = r.height(),
                ink = if (k == 1f) t.ink else t.ink.map { c ->
                    val p = c.stroke.points.copyOf(); for (i in 0 until c.stroke.pointCount) { p[i * 3] *= k; p[i * 3 + 1] *= k }
                    c.copy(stroke = Stroke(c.stroke.id, c.stroke.ink, c.stroke.color, c.stroke.width * k, p))
                })
        }
        page.figures = page.figures + s.figures.map { fg ->
            val r = RectF(fg.x, fg.y, fg.x + fg.w, fg.y + fg.h).also { m.mapRect(it) }
            fg.copy(x = r.left, y = r.top, w = r.width(), h = r.height())
        }
        if (s.changed) commit(s.pageIndex, s.before) else invalidatePage(page)
        listener?.onSelectionChanged(false)
    }

    fun deleteSelection() {
        val s = selection ?: return
        s.strokes = emptyList(); s.images = emptyList(); s.texts = emptyList(); s.stickies = emptyList(); s.tables = emptyList(); s.figures = emptyList(); s.changed = true
        dropSelection()
    }

    fun recolorSelection(color: Int) {
        val s = selection ?: return
        s.strokes = s.strokes.map { if (it.ink != Ink.HIGHLIGHTER) it.withColor(color) else it }
        s.texts = s.texts.map { it.copy(color = color) }
        s.tables = s.tables.map { t -> t.copy(color = color, ink = t.ink.map { it.copy(stroke = it.stroke.withColor(color)) }) }
        s.figures = s.figures.map { f -> f.copy(color = color, ink = f.ink.map { it.withColor(color) }) }
        s.changed = true; invalidate()
    }

    /** The lasso-selected ink (as originally drawn) and its page, for table detection. */
    fun selectedStrokes(): Pair<Int, List<Stroke>>? = selection?.let { it.pageIndex to it.strokes }

    /**
     * Replaces the hand-drawn table in the selection with [table] (in the selection's original
     * coordinates; any move/resize of the selection applies to it). One undo step.
     */
    fun replaceSelectionWithTable(table: TableItem, consumed: Set<Long>) {
        val s = selection ?: return
        s.strokes = s.strokes.filter { it.id !in consumed }
        s.tables = s.tables + table
        s.changed = true
        dropSelection()
    }

    /**
     * A flashcard from the selection: the selection is the question; the answer is the next block
     * of writing below it (items that start within a few lines of each other). Null if nothing selected.
     */
    fun makeCardFromSelection(): Card? {
        val s = selection ?: return null
        val page = note.pages[s.pageIndex]
        val front = s.currentBounds()
        dropSelection()
        val sp = if (page.spacing > 0f) page.spacing else legacySpacing(page.background)
        val boxes = ArrayList<RectF>()
        page.strokes.forEach { boxes += PageRenderer.strokeBounds(it) }
        page.texts.forEach { boxes += PageRenderer.textBounds(it) }
        page.figures.forEach { boxes += FigureRenderer.bounds(it) }
        page.tables.forEach { boxes += PageRenderer.tableBounds(it) }
        page.images.forEach { boxes += RectF(it.x, it.y, it.x + it.w, it.y + it.h) }
        val below = boxes.filter { b ->
            b.top >= front.bottom - sp * 0.3f && !(front.contains(b.centerX(), b.centerY())) &&
                b.right >= front.left - 40f && b.left <= page.width
        }.sortedBy { it.top }
        var back: RectF? = null
        for (b in below) {
            val cur = back
            if (cur == null) { if (b.top - front.bottom > sp * 6) break; back = RectF(b) }
            else if (b.top <= cur.bottom + sp * 2.2f) cur.union(b) else break
        }
        back?.inset(-8f, -8f)
        front.inset(-6f, -6f)
        val card = Card(newId(), page.id, listOf(front.left, front.top, front.right, front.bottom),
            back?.let { listOf(it.left, it.top, it.right, it.bottom) } ?: emptyList(), due = System.currentTimeMillis())
        note.cards = note.cards + card
        listener?.onContentChanged()
        invalidate()
        return card
    }

    /** A typed word put where its handwriting was (selection's original coordinates). */
    data class Placed(val text: String, val x: Float, val y: Float, val size: Float, val width: Float, val font: String?, val inkIds: Set<Long> = emptySet())

    /**
     * Replaces the strokes [consumed] in the selection with typed [placed] text, in the ink's colour;
     * the rest of the selected ink stays (one undo step).
     */
    fun replaceSelectionInk(consumed: Set<Long>, placed: List<Placed>) {
        val s = selection ?: return
        val color = s.strokes.filter { it.id in consumed && it.ink != Ink.HIGHLIGHTER }
            .groupingBy { it.color }.eachCount().maxByOrNull { it.value }?.key ?: penColor
        val byId = s.strokes.associateBy { it.id }
        s.strokes = s.strokes.filter { it.id !in consumed }
        s.texts = s.texts + placed.map { TextItem(newId(), it.x, it.y, it.width, it.text, it.size, color, false, null, font = it.font,
            ink = it.inkIds.mapNotNull { id -> byId[id] }.ifEmpty { null }) }
        s.changed = true
        dropSelection()
    }

    /**
     * Writing as you go: replaces the strokes [consumed] on page [pageIndex] with typed [placed] text
     * (one undo step). Does nothing if any of them is gone already (erased, undone, moved).
     */
    fun replaceInk(pageIndex: Int, consumed: Set<Long>, placed: List<Placed>): Boolean {
        val page = note.pages.getOrNull(pageIndex) ?: return false
        if (selection?.pageIndex == pageIndex || livePage == pageIndex) return false
        val ids = page.strokes.map { it.id }.toSet()
        if (!ids.containsAll(consumed)) return false
        val before = page.content()
        val color = page.strokes.filter { it.id in consumed }.groupingBy { it.color }.eachCount().maxByOrNull { it.value }?.key ?: penColor
        val byId = page.strokes.associateBy { it.id }
        page.strokes = page.strokes.filter { it.id !in consumed }
        page.texts = page.texts + placed.map { TextItem(newId(), it.x, it.y, it.width, it.text, it.size, color, false, null, font = it.font,
            ink = it.inkIds.mapNotNull { id -> byId[id] }.ifEmpty { null }) }
        consumed.forEach { boundsCache.remove(it) }
        commit(pageIndex, before)
        return true
    }

    /**
     * Writing as you go: the typed word [textId] on page [pageIndex] was continued: it and the new strokes
     * [consumed] are replaced by [placed] (whose ink may include the word's own, stored ink). One undo step.
     * Does nothing if any of them is gone already.
     */
    fun retype(pageIndex: Int, textId: Long, consumed: Set<Long>, placed: List<Placed>): Boolean {
        val page = note.pages.getOrNull(pageIndex) ?: return false
        if (selection?.pageIndex == pageIndex || livePage == pageIndex) return false
        val t = page.texts.firstOrNull { it.id == textId } ?: return false
        if (!page.strokes.map { it.id }.toSet().containsAll(consumed)) return false
        val before = page.content()
        val byId = page.strokes.filter { it.id in consumed }.associateBy { it.id } + (t.ink ?: emptyList()).associateBy { it.id }
        page.strokes = page.strokes.filter { it.id !in consumed }
        page.texts = page.texts.filter { it.id != textId } + placed.map { TextItem(newId(), it.x, it.y, it.width, it.text, it.size, t.color, false, null, font = it.font,
            ink = it.inkIds.mapNotNull { id -> byId[id] }.ifEmpty { null }) }
        consumed.forEach { boundsCache.remove(it) }
        commit(pageIndex, before)
        return true
    }

    /** Replaces the hand-drawn circuit in the selection with [figure] (one undo step). */
    fun replaceSelectionWithFigure(figure: FigureItem, consumed: Set<Long>) {
        val s = selection ?: return
        s.strokes = s.strokes.filter { it.id !in consumed }
        s.figures = s.figures + figure
        s.changed = true
        dropSelection()
    }

    /** The figures in the selection (e.g. a graph that lassoed strokes should be added to). */
    fun selectedFigures(): List<FigureItem> = selection?.figures ?: emptyList()

    /** Puts [new] in place of the selected figure [old] and removes the strokes it took in (one undo step). */
    fun replaceSelectedFigure(old: FigureItem, new: FigureItem, consumed: Set<Long>) {
        val s = selection ?: return
        s.strokes = s.strokes.filter { it.id !in consumed }
        s.figures = s.figures.map { if (it.id == old.id) new else it }
        s.changed = true
        dropSelection()
    }

    /** The one figure selected, if the selection is just that (for Edit). */
    fun selectedFigure(): Pair<Int, FigureItem>? = selection?.takeIf {
        it.figures.size == 1 && it.strokes.isEmpty() && it.images.isEmpty() && it.texts.isEmpty() && it.stickies.isEmpty() && it.tables.isEmpty()
    }?.let { it.pageIndex to it.figures.first() }

    /** The selection's current bounds and page (page units), e.g. to make a flashcard or a snippet. */
    fun selectionBounds(): Pair<Int, RectF>? = selection?.let { it.pageIndex to it.currentBounds() }

    /** A copy of the selected items, moved so the top-left of their box is at 0,0 (for the formula sheet and copying). */
    fun selectionContent(): PageContent? {
        val s = selection ?: return null
        val b = s.currentBounds()
        val m = Matrix(s.matrix).apply { postTranslate(-b.left, -b.top) }
        val f = FloatArray(9).also { m.getValues(it) }[Matrix.MSCALE_X]
        fun map(x: Float, y: Float) = floatArrayOf(x, y).also { m.mapPoints(it) }
        return PageContent(
            s.strokes.map { st ->
                val pts = st.points.copyOf()
                for (i in 0 until st.pointCount) { val q = map(pts[i * 3], pts[i * 3 + 1]); pts[i * 3] = q[0]; pts[i * 3 + 1] = q[1] }
                Stroke(newId(), st.ink, st.color, st.width * f, pts)
            },
            emptyList(),
            s.texts.map { t ->
                val q = map(t.x, t.y)
                t.copy(id = newId(), x = q[0], y = q[1], width = t.width * f, size = t.size * f, ink = t.ink?.map { st ->
                    // the handwriting a typed word replaced, moved with it
                    val pts = st.points.copyOf()
                    for (i in 0 until st.pointCount) { val r = map(pts[i * 3], pts[i * 3 + 1]); pts[i * 3] = r[0]; pts[i * 3 + 1] = r[1] }
                    Stroke(newId(), st.ink, st.color, st.width * f, pts)
                })
            },
            emptyList(),
            tables = s.tables.map { t -> val r = RectF(t.x, t.y, t.x + t.w, t.y + t.h).also { m.mapRect(it) }; t.copy(id = newId(), x = r.left, y = r.top, w = r.width(), h = r.height()) },
            figures = s.figures.map { g -> val r = RectF(g.x, g.y, g.x + g.w, g.y + g.h).also { m.mapRect(it) }; g.copy(id = newId(), x = r.left, y = r.top, w = r.width(), h = r.height()) },
        )
    }

    /**
     * Puts [c] (items with their box's top-left at 0,0, [w] × [h]) in the middle of what's on
     * screen, at [scaleTo] width if given, and selects it so it can be moved.
     */
    fun insertContent(c: PageContent, w: Float, h: Float, scaleTo: Float? = null) {
        dropSelection()
        val pi = currentPageIndex()
        val page = note.pages[pi]
        val k = (scaleTo?.let { it / w } ?: 1f).let { min(it, (page.width - 40f) / w) }
        val vw = w * k; val vh = h * k
        val vis = toContent(width / 2f, height / 2f)
        val cx = (vis.x - pageLefts[pi]).coerceIn(vw / 2 + 20f, max(vw / 2 + 20f, page.width - vw / 2 - 20f))
        val cy = (vis.y - pageTops[pi]).coerceIn(vh / 2 + 20f, max(vh / 2 + 20f, page.height - vh / 2 - 20f))
        val (ox, oy) = freeSpot(page, cx - vw / 2, cy - vh / 2, vw, vh, (toContent(0f, 0f).y - pageTops[pi]).coerceAtLeast(0f))
        val placed = com.notedrop.app.model.Clip.placed(c, k, ox, oy)
        val strokes = placed.strokes; val texts = placed.texts; val tables = placed.tables; val figures = placed.figures
        val before = page.content()
        page.strokes = page.strokes + strokes; page.texts = page.texts + texts
        page.tables = page.tables + tables; page.figures = page.figures + figures
        commit(pi, before)
        tool = Tool.LASSO
        liftSelection(pi, strokes, emptyList(), texts, emptyList(), tables, figures)
    }

    /**
     * Where to put something new of size [w] × [h]: the preferred spot if it's empty, otherwise the
     * nearest empty place on the page (scanning from the top of the screen down, then up), so new
     * figures don't land on writing or on each other.
     */
    private fun freeSpot(page: Page, px: Float, py: Float, w: Float, h: Float, visTop: Float): Pair<Float, Float> {
        val taken = ArrayList<RectF>()
        page.strokes.forEach { taken += boundsCache.getOrPut(it.id) { PageRenderer.strokeBounds(it) } }
        page.texts.forEach { taken += PageRenderer.textBounds(it) }
        page.figures.forEach { taken += FigureRenderer.bounds(it) }
        page.tables.forEach { taken += PageRenderer.tableBounds(it) }
        page.stickies.forEach { taken += PageRenderer.stickyBounds(it) }
        page.images.forEach { taken += RectF(it.x, it.y, it.x + it.w, it.y + it.h) }
        val pad = 14f
        fun free(x: Float, y: Float) = x >= 10f && y >= 10f && x + w <= page.width - 10f && y + h <= page.height - 10f &&
            taken.none { RectF.intersects(it, RectF(x - pad, y - pad, x + w + pad, y + h + pad)) }
        if (free(px, py)) return px to py
        val xs = listOf(px, 40f, page.width - w - 40f).filter { it >= 10f }
        var y = max(10f, visTop + 10f)
        while (y + h <= page.height - 10f) { for (x in xs) if (free(x, y)) return x to y; y += 16f }
        y = visTop
        while (y >= 10f) { for (x in xs) if (free(x, y)) return x to y; y -= 16f }
        return px to py
    }

    /** Adds [f] (its x/y ignored) in the middle of the screen, selected. */
    fun insertFigure(f: FigureItem, scaleTo: Float? = null) =
        insertContent(PageContent(emptyList(), emptyList(), emptyList(), emptyList(), figures = listOf(f.copy(x = 0f, y = 0f))), f.w, f.h, scaleTo)

    /**
     * Puts each title's outline number on it (no undo step: numbers follow the titles), redrawing
     * only the pages whose numbers changed.
     */
    fun renumberTitles() {
        val nums = titleNumbers(note)
        note.pages.forEach { page ->
            if (page.texts.none { it.level != null && it.number != nums[it.id] }) return@forEach
            page.texts = page.texts.map { if (it.level != null && it.number != nums[it.id]) it.copy(number = nums[it.id]) else it }
            invalidatePage(page)
        }
        reportPlace()
    }

    /** Replaces a page's figures without an undo step (the contents page keeping itself up to date). */
    fun refreshFigures(pageIndex: Int, figures: List<FigureItem>) {
        val page = note.pages.getOrNull(pageIndex) ?: return
        page.figures = figures
        invalidatePage(page)
    }

    /** Replaces (or with null, deletes) a figure on a page. */
    fun updateFigure(pageIndex: Int, old: FigureItem, new: FigureItem?) {
        val page = note.pages.getOrNull(pageIndex) ?: return
        val s = selection
        if (s != null && s.pageIndex == pageIndex && s.figures.any { it.id == old.id }) {
            // Editing the selected figure: keep its place and size.
            s.figures = s.figures.mapNotNull { if (it.id == old.id) new else it }; s.changed = true
            dropSelection(); return
        }
        val before = page.content()
        page.figures = page.figures.mapNotNull { if (it.id == old.id) new else it }
        commit(pageIndex, before)
    }

    /** Replaces (or with null, deletes) a table on a page. */
    fun updateTable(pageIndex: Int, old: TableItem, new: TableItem?) {
        val page = note.pages.getOrNull(pageIndex) ?: return
        val before = page.content()
        page.tables = page.tables.map { if (it.id == old.id) new else it }.filterNotNull()
        commit(pageIndex, before)
    }

    /** Renders the selected items (white background, cropped) for handwriting → LaTeX. */
    fun renderSelection(): Bitmap? {
        val s = selection ?: return null
        val b = s.currentBounds().apply { inset(-16f, -16f) }
        return renderRegion(b) { c ->
            c.concat(s.matrix)
            PageRenderer.drawItems(c, s.strokes, s.images, s.texts, s.stickies, noteDir, tables = s.tables, figures = s.figures)
        }
    }

    /** The selected strokes where they are on the page now (moved or scaled included), for training data. */
    fun selectionStrokes(): List<Stroke> {
        val s = selection ?: return emptyList()
        return s.strokes.map { st ->
            val pts = st.points.copyOf()
            val xy = FloatArray(2)
            for (i in 0 until st.pointCount) {
                xy[0] = pts[i * 3]; xy[1] = pts[i * 3 + 1]
                s.matrix.mapPoints(xy)
                pts[i * 3] = xy[0]; pts[i * 3 + 1] = xy[1]
            }
            Stroke(st.id, st.ink, st.color, st.width * s.matrix.mapRadius(1f), pts)
        }
    }

    /** A figure alone on white (for Claude). */
    fun renderFigure(f: FigureItem): Bitmap = renderRegion(FigureRenderer.bounds(f).apply { inset(-16f, -16f) }) { c ->
        FigureRenderer.draw(c, f, keepColors = false)
    }

    /** Renders a whole page, background included. */
    fun renderPage(pi: Int): Bitmap {
        val page = note.pages[pi]
        return renderRegion(RectF(0f, 0f, page.width, page.height)) { c ->
            val bmp = if (page.background == Background.PDF && pdf != null) pdf.renderSync(page.pdfPage, 1600) else null
            PageRenderer.drawBackground(c, page, bmp)
            PageRenderer.drawContent(c, page, noteDir)
        }
    }

    /**
     * Starts a block of notes on a passage of a book, below what is on the current note page, and
     * shows it; null if that page has no room left (add a page and try again).
     */
    fun addPassagePin(bookId: String, bookPage: Int, rect: List<Float>, pageIndex: Int = currentPageIndex()): Pair<Int, BookPin>? {
        val page = note.pages.getOrNull(pageIndex) ?: return null
        if (page.contents) return null
        val y = Pins.freeY(page).coerceAtLeast(30f)
        if (y + 120f > page.height) return null
        dropSelection()
        val before = page.content()
        val pin = BookPin(newId(), bookId, bookPage, y, y + 60f, rect)
        page.pins = page.pins + pin
        commit(pageIndex, before)
        goTo(pageIndex, y)
        activePin = pin.id
        return pageIndex to pin
    }

    /** Removes a pin (its writing stays). */
    fun removePin(pinId: Long) {
        val pi = note.pages.indexOfFirst { p -> p.pins.any { it.id == pinId } }
        if (pi < 0) return
        val page = note.pages[pi]
        val before = page.content()
        page.pins = page.pins.filter { it.id != pinId }
        commit(pi, before)
    }

    /** The pins changed outside the view (a passage noted in the book, a pin removed). */
    fun pinsChanged() { invalidate(); changed() }

    /** Picture of a pinned block (for the preview in the book). */
    fun renderBand(pi: Int, top: Float, bottom: Float): Bitmap? {
        val page = note.pages.getOrNull(pi) ?: return null
        val t = (top - 12f).coerceAtLeast(0f); val b = (max(bottom, top + 60f) + 12f).coerceAtMost(page.height)
        return renderRegion(RectF(0f, t, page.width, b)) { c ->
            val bmp = if (page.background == Background.PDF && pdf != null) pdf.renderSync(page.pdfPage, 1200) else null
            PageRenderer.drawBackground(c, page, bmp)
            PageRenderer.drawContent(c, page, noteDir)
        }
    }

    /** Small picture of a page for the sidebar (always light; the UI inverts it for dark pages). */
    fun renderThumb(pi: Int, widthPx: Int): Bitmap? {
        val page = note.pages.getOrNull(pi) ?: return null
        val k = widthPx / page.width
        val bmp = Bitmap.createBitmap(widthPx, (page.height * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(k, k)
        val bg = if (page.background == Background.PDF) pdf?.let { p -> runCatching { p.renderSync(page.pdfPage, widthPx) }.getOrNull() } else null
        PageRenderer.drawBackground(c, page, bg, if (darkPages) Color.WHITE else paperColor)
        PageRenderer.drawContent(c, page, noteDir)
        bg?.recycle()
        return bmp
    }

    private fun renderRegion(r: RectF, draw: (Canvas) -> Unit): Bitmap {
        val k = min(1568f / max(r.width(), r.height()), 2f)
        val bmp = Bitmap.createBitmap((r.width() * k).toInt().coerceAtLeast(1), (r.height() * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        c.scale(k, k); c.translate(-r.left, -r.top)
        draw(c)
        return bmp
    }

    // ---------- undo / redo ----------
    private data class Edit(val pageIndex: Int, val before: PageContent, val after: PageContent)
    private val undoStack = ArrayDeque<Edit>()
    private val redoStack = ArrayDeque<Edit>()

    /** [tagsOnly]: only the tag strip changed, so the page's rendered bitmap stays valid. */
    private fun commit(pi: Int, before: PageContent, tagsOnly: Boolean = false) {
        val page = note.pages[pi]
        val band = newBand; newBand = null
        if (!tagsOnly) {
            val target = pinTarget?.invoke()
            if (band != null && target != null && !page.contents) {
                val n = page.pins.size
                page.pins = Pins.add(page.pins, target.first, target.second, band.first, band.second)
                if (page.pins.size > n) showPinLabels() // a new block: show its label for a moment
            }
            // Adding can only grow blocks; only erasing, moving or undoing can empty or shrink one.
            if (band == null && page.pins.isNotEmpty()) page.pins = Pins.prune(page.pins, Pins.bands(page))
        }
        note.lastEditedPage = page.id
        undoStack.addLast(Edit(pi, before, page.content()))
        if (undoStack.size > 200) undoStack.removeFirst()
        redoStack.clear()
        if (tagsOnly) { invalidate(); listener?.onPageVersion(page.id) } else invalidatePage(page)
        changed()
        reportPlace()
    }

    fun undo() {
        dropSelection()
        val e = undoStack.removeLastOrNull() ?: return
        note.pages.getOrNull(e.pageIndex)?.let { it.set(e.before); invalidatePage(it) }
        redoStack.addLast(e); changed()
    }

    fun redo() {
        dropSelection()
        val e = redoStack.removeLastOrNull() ?: return
        note.pages.getOrNull(e.pageIndex)?.let { it.set(e.after); invalidatePage(it) }
        undoStack.addLast(e); changed()
    }

    /** Page add/delete changes indices, so the undo history is reset. */
    fun pagesChanged() {
        dropSelection(); undoStack.clear(); redoStack.clear(); relayout(); changed(); reportPage()
    }

    private fun changed() {
        note.modified = System.currentTimeMillis()
        listener?.onContentChanged()
        listener?.onUndoStateChanged(undoStack.isNotEmpty(), redoStack.isNotEmpty())
    }

    fun release() {
        released = true
        worker.shutdownNow()
        cache.clear(); detail = null; pictures.clear()
        pdf?.close()
    }
}
