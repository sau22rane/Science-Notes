package com.notedrop.app.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import com.notedrop.app.model.BookInk
import com.notedrop.app.model.BookPin
import com.notedrop.app.model.BookStore
import com.notedrop.app.model.Ink
import com.notedrop.app.model.Stroke
import com.notedrop.app.model.compactPoints
import com.notedrop.app.model.newId
import com.notedrop.app.render.PageRenderer
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import com.notedrop.app.model.PinRef
import com.notedrop.app.render.Invert
import com.notedrop.app.render.PageCurl
import com.notedrop.app.render.PdfPages
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * A book's PDF, read-only, in one of two layouts:
 *  - turning pages (default): one page fitted to the view, or two side by side ([spread]) like
 *    an open book; swipe sideways and the page curls over like paper;
 *  - scrolling: pages one under another, fitted to the width.
 * One finger turns or scrolls, two zoom. Pages with notes carry a badge in the corner; noted
 * passages are highlighted. With the pen, drag a box over a passage to take a note on it.
 */
@SuppressLint("ViewConstructor")
class BookView(context: Context, file: File) : View(context) {
    interface Listener {
        fun onPage(page: Int) {}
        /** A passage was boxed with the pen: [rect] is left, top, right, bottom as fractions of the page. */
        fun onPassage(page: Int, rect: List<Float>, sx: Float, sy: Float) {}
        fun onBadge(page: Int, sx: Float, sy: Float) {}
        fun onPin(pin: BookPin, sx: Float, sy: Float) {}
        /** Writing or highlighting on the book changed (save it). */
        fun onInk() {}
        /** S Pen button clicked while the pen hovers: the quick tool wheel (view coordinates). */
        fun onQuickBar(x: Float, y: Float) {}
    }

    /** What the pen does on the book: box a passage, write, highlight or erase. */
    enum class Tool { BOX, PEN, HIGHLIGHTER, ERASER }
    var tool = Tool.BOX
    var penColor = 0xFF1A1A1A.toInt()
    var penWidth = 2.5f
    var penInk = Ink.PEN
    var hlColor = 0xFFFFEB3B.toInt()
    var hlWidth = 24f

    /** Writing and highlights, by page, in book-page units (1000 across). */
    private val ink = HashMap<Int, List<Stroke>>()
    private val undoStack = ArrayDeque<Pair<Int, List<Stroke>>>()
    private val redoStack = ArrayDeque<Pair<Int, List<Stroke>>>()
    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()

    fun setInk(b: BookInk) { ink.clear(); ink.putAll(b.pages); invalidate() }
    fun inkSnapshot() = BookInk(HashMap(ink))

    /** Strokes made elsewhere (highlights from the Mac); undoable like your own. */
    fun addStrokes(page: Int, list: List<Stroke>) { if (list.isNotEmpty()) changeInk(page, ink[page].orEmpty() + list) }

    /** Removes one stroke (a highlight removed on the Mac). */
    fun removeStroke(page: Int, id: Long) {
        val l = ink[page] ?: return
        val n = l.filter { it.id != id }
        if (n.size != l.size) changeInk(page, n)
    }

    private fun changeInk(page: Int, next: List<Stroke>) {
        undoStack.addLast(page to (ink[page] ?: emptyList())); if (undoStack.size > 200) undoStack.removeFirst()
        redoStack.clear()
        ink[page] = next; invalidate(); listener?.onInk()
    }
    fun undo() { val (p, before) = undoStack.removeLastOrNull() ?: return; redoStack.addLast(p to (ink[p] ?: emptyList())); ink[p] = before; invalidate(); listener?.onInk() }
    fun redo() { val (p, after) = redoStack.removeLastOrNull() ?: return; undoStack.addLast(p to (ink[p] ?: emptyList())); ink[p] = after; invalidate(); listener?.onInk() }
    var listener: Listener? = null

    // A book shows a page or two at a time: a smaller cache than the notes' PDFs needs.
    private val pdf = PdfPages(file, 96 * 1024 * 1024).also { p -> p.wanted = { i -> abs(i - currentPage) <= 3 } }
    private val sizesFile = File(file.parentFile, "sizes.txt")
    /** Pinching: show the pictures we have and render sharp ones once the fingers lift. */
    private var pinching = false
    private var sizes: List<Pair<Int, Int>> = emptyList()
    private val density = resources.displayMetrics.density
    private val gap get() = 10 * density

    /** Pins to this book, by book page (the badges and highlights). */
    var pins: Map<Int, List<PinRef>> = emptyMap()
        set(v) { if (field == v) return; field = v; invalidate() }
    var dark = false
        set(v) { field = v; invalidate() }
    var deskColor = 0xFF202124.toInt()
        set(v) { field = v; invalidate() }
    /** The passage boxed with the pen, waiting for "Note this" (page, fractions). */
    var pending: Pair<Int, List<Float>>? = null
        set(v) { field = v; invalidate() }
    /** A pin to flash (shown from the notes). */
    var flashPin: Long? = null
        set(v) { field = v; invalidate() }

    /** Turning pages (true) or scrolling (false). */
    var paged = true
        set(v) { if (field == v) return; val p = currentPage; field = v; relayout(); goTo(p) }
    /** Two pages side by side when the view is wide enough (turning pages only). */
    var spreadAllowed = false
        set(v) { if (field == v) return; val p = currentPage; field = v; relayout(); goTo(p) }
    val spread get() = paged && spreadAllowed && width > height * 1.05f

    private var zoom = 1f
    private var offX = 0f
    private var offY = 0f
    private val scroller = OverScroller(context)
    private var pendingGoTo: Int? = null
    var currentPage = 0
        private set
    val pageCount get() = sizes.size

    init {
        Thread {
            // Page sizes are read once per book (opening every page), then kept beside it.
            val s = pdf.sizesCached(sizesFile)
            post { sizes = s; relayout(); val g = pendingGoTo ?: currentPage; pendingGoTo = null; goTo(g); invalidate() }
        }.start()
    }

    // ---------- scrolling layout ----------
    private var tops = FloatArray(0)
    private var heights = FloatArray(0)
    private val pageW get() = width * zoom - 2 * PAD * density
    private val contentH get() = if (tops.isEmpty()) 0f else tops.last() + heights.last() + gap

    private fun layoutScroll() {
        if (sizes.isEmpty() || width == 0) return
        val w = pageW
        tops = FloatArray(sizes.size); heights = FloatArray(sizes.size)
        var y = gap
        sizes.forEachIndexed { i, (pw, ph) -> tops[i] = y; heights[i] = w * ph / pw.coerceAtLeast(1); y += heights[i] + gap }
    }

    // ---------- page-turning layout ----------
    /** The pages shown together: the cover alone, then pairs (2–3, 4–5…) as in a printed book. */
    private var units: List<List<Int>> = emptyList()
    private var unit = 0

    private fun buildUnits() {
        val n = sizes.size
        units = if (!spread) (0 until n).map { listOf(it) }
        else buildList { if (n > 0) add(listOf(0)); var i = 1; while (i < n) { add(if (i + 1 < n) listOf(i, i + 1) else listOf(i)); i += 2 } }
    }
    private fun unitOf(page: Int) = units.indexOfFirst { page in it }.coerceAtLeast(0)

    /** Where the pages of unit [u] sit on screen (at the current zoom and pan). */
    private fun unitRects(u: Int): List<Pair<Int, RectF>> {
        val pages = units.getOrNull(u) ?: return emptyList()
        val m = 12 * density
        val availW = width - 2 * m; val availH = height - 2 * m
        val aspects = pages.map { val (pw, ph) = sizes[it]; pw.toFloat() / ph.coerceAtLeast(1) }
        // A lone page in spread view sits on its side of the spine, as in a book.
        val slots = if (spread) 2 else 1
        val sumA = if (spread) max(aspects.sum(), aspects.first() * 2) else aspects.sum()
        val h = min(availH, availW / sumA) * zoom
        val totalW = (if (slots == 2 && pages.size == 1) aspects.first() * 2 else aspects.sum()) * h
        var x = (width - totalW) / 2 + offX
        val y = (height - h) / 2 + offY
        if (slots == 2 && pages.size == 1 && pages.first() == 0) x += aspects.first() * h // the cover: right of the spine
        return pages.mapIndexed { k, p -> val w = aspects[k] * h; val r = RectF(x, y, x + w, y + h); x += w; p to r }
    }

    private fun relayout() {
        if (sizes.isEmpty() || width == 0) return
        if (paged) { buildUnits(); unit = unitOf(currentPage) } else layoutScroll()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val keep = currentPage
        val frac = if (paged) 0f else pageFraction()
        relayout()
        if (sizes.isEmpty()) return
        if (paged) { zoom = 1f; offX = 0f; offY = 0f; unit = unitOf(keep); reportUnit() }
        else if (oldw > 0 && tops.isNotEmpty()) { offY = -(tops[keep] + frac * heights[keep]) + h * 0.35f; clamp() }
        else pendingGoTo?.let { pendingGoTo = null; goTo(it) }
    }

    /** How far down the current page the reading line is (scrolling). */
    private fun pageFraction(): Float {
        val i = currentPage
        if (i !in tops.indices || heights[i] <= 0f) return 0f
        return ((height * 0.35f - offY - tops[i]) / heights[i]).coerceIn(0f, 1f)
    }

    private fun clamp() {
        if (paged) {
            if (zoom <= 1.001f) { offX = 0f; offY = 0f; return }
            val r = unitRects(unit).map { it.second }
            if (r.isEmpty()) return
            val l = r.minOf { it.left } - offX; val rt = r.maxOf { it.right } - offX
            val t = r.first().top - offY; val b = r.first().bottom - offY
            offX = if (rt - l <= width) 0f else offX.coerceIn(width - rt, -l)
            offY = if (b - t <= height) 0f else offY.coerceIn(height - b, -t)
            return
        }
        val minY = min(0f, height - contentH)
        offY = offY.coerceIn(minY, 0f)
        val cw = width * zoom
        offX = if (zoom <= 1f) 0f else offX.coerceIn(width - cw, 0f)
    }

    /** Shows [page]; scrolling, [frac] of the way down puts that line near the top. */
    fun goTo(page: Int, frac: Float = 0f) {
        if (sizes.isEmpty() || width == 0) { pendingGoTo = page; return }
        val i = page.coerceIn(0, sizes.size - 1)
        scroller.forceFinished(true); turn = null
        if (paged) {
            if (units.isEmpty()) buildUnits()
            unit = unitOf(i); zoom = 1f; offX = 0f; offY = 0f
            currentPage = units[unit].first(); listener?.onPage(currentPage); invalidate(); return
        }
        if (tops.isEmpty()) layoutScroll()
        offY = -(tops[i] + heights[i] * frac) + if (frac > 0f) height * 0.2f else gap
        clamp(); report(); invalidate()
    }

    private fun report() {
        if (paged) { reportUnit(); return }
        if (tops.isEmpty()) return
        val line = height * 0.35f - offY
        var p = 0
        for (i in tops.indices) if (tops[i] <= line) p = i
        if (p != currentPage) { currentPage = p; listener?.onPage(p) }
    }

    private fun reportUnit() {
        val p = units.getOrNull(unit)?.first() ?: return
        if (p != currentPage) { currentPage = p; listener?.onPage(p) }
    }

    /** The pages on screen and where (for drawing, taps and the pen). */
    private fun shown(): List<Pair<Int, RectF>> {
        if (paged) return unitRects(unit)
        if (tops.isEmpty()) return emptyList()
        val left = offX + PAD * density; val w = pageW
        // Pages are laid out top to bottom: find the first one on screen, then walk down.
        var lo = 0; var hi = tops.size - 1
        while (lo < hi) { val mid = (lo + hi) / 2; if (tops[mid] + offY + heights[mid] < 0) lo = mid + 1 else hi = mid }
        val out = ArrayList<Pair<Int, RectF>>(3)
        var i = lo
        while (i < tops.size && tops[i] + offY <= height) {
            if (tops[i] + offY + heights[i] >= 0) out += i to RectF(left, tops[i] + offY, left + w, tops[i] + offY + heights[i])
            i++
        }
        return out
    }

    // ---------- drawing ----------
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val invPaint = Paint(Invert.paint).apply { isFilterBitmap = true }
    private val shadow = Paint().apply { color = 0x33000000 }
    private val hl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFD54F }
    private val hlFlash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FF9800.toInt() }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF3D6FE0.toInt() }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF03D6FE0.toInt() }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val blank = Paint()
    private val spine = Paint()
    // Made once and moved with a matrix, not rebuilt every frame.
    private val spineLight = LinearGradient(-1f, 0f, 1f, 0f, intArrayOf(0x00000000, 0x33000000, 0x00000000), null, Shader.TileMode.CLAMP)
    private val spineDark = LinearGradient(-1f, 0f, 1f, 0f, intArrayOf(0x00000000, 0x66000000, 0x00000000), null, Shader.TileMode.CLAMP)
    private val spineMatrix = android.graphics.Matrix()
    private val curl = PageCurl()

    private fun pxFor(r: RectF) = ((r.width().toInt() / 256 + 1) * 256).coerceAtMost(2600)

    private fun bitmapFor(i: Int, r: RectF): Bitmap? =
        (if (pinching) pdf.peek(i) else null) ?: pdf.get(i, pxFor(r)) { postInvalidate() }

    private fun drawPage(c: Canvas, i: Int, r: RectF) {
        if (!dark) c.drawRect(r.left + 2, r.top + 3, r.right + 2, r.bottom + 3, shadow)
        val bmp = bitmapFor(i, r)
        val inked = !ink[i].isNullOrEmpty() || livePage == i
        // Dark pages: the page and its ink are inverted together, so ink keeps its look.
        if (dark && inked) c.saveLayer(r, invPaint)
        if (bmp != null) c.drawBitmap(bmp, null, r, if (dark && !inked) invPaint else bmpPaint)
        else { blank.color = if (dark && !inked) 0xFF2A2B2E.toInt() else Color.WHITE; c.drawRect(r, blank) }
        if (inked) {
            c.save(); c.clipRect(r); c.translate(r.left, r.top); c.scale(r.width() / UNITS, r.width() / UNITS)
            drawInk(c, i)
            c.restore()
        }
        if (dark && inked) c.restore()
        decorate(c, i, r)
    }

    private val hlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT; strokeJoin = Paint.Join.ROUND
        xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY) // the print stays dark under the colour
    }
    private val hlPath = android.graphics.Path()

    /** A page's highlights (under) and writing (over), in book-page units. */
    private fun drawInk(c: Canvas, i: Int) {
        val list = ink[i].orEmpty()
        list.filter { it.ink == Ink.HIGHLIGHTER }.forEach { drawHighlight(c, it.color, it.width, it.points, it.pointCount) }
        if (livePage == i && liveTool == Tool.HIGHLIGHTER) drawHighlight(c, hlColor, hlWidth, livePts.toFloatArray(), livePts.size / 3)
        list.filter { it.ink != Ink.HIGHLIGHTER }.forEach { PageRenderer.drawStroke(c, it.ink, it.color, it.width, it.points, it.pointCount) }
        if (livePage == i && liveTool == Tool.PEN) { val a = livePts.toFloatArray(); PageRenderer.drawStroke(c, penInk, penColor, penWidth, a, a.size / 3) }
    }

    private fun drawHighlight(c: Canvas, color: Int, width: Float, pts: FloatArray, n: Int) {
        if (n == 0) return
        hlPaint.color = (color and 0x00FFFFFF) or 0xC0000000.toInt()
        hlPaint.strokeWidth = width
        hlPath.rewind(); hlPath.moveTo(pts[0], pts[1])
        if (n == 1) hlPath.lineTo(pts[0] + 0.1f, pts[1])
        for (k in 1 until n) hlPath.lineTo(pts[k * 3], pts[k * 3 + 1])
        c.drawPath(hlPath, hlPaint)
    }

    /** The page's picture with its ink on it (for the page turn). */
    private fun withInk(i: Int, b: Bitmap): Bitmap {
        if (ink[i].isNullOrEmpty()) return b
        val out = b.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out); c.scale(out.width / UNITS, out.width / UNITS)
        drawInk(c, i)
        return out
    }

    /** Highlights, the passage being boxed and the notes badge, over page [i] drawn in [r]. */
    private fun decorate(c: Canvas, i: Int, r: RectF) {
        val w = r.width(); val h = r.height()
        pins[i]?.forEach { ref ->
            val q = ref.pin.rect ?: return@forEach
            c.drawRoundRect(r.left + q[0] * w, r.top + q[1] * h, r.left + q[2] * w, r.top + q[3] * h, 4 * density, 4 * density,
                if (ref.pin.id == flashPin) hlFlash else hl)
        }
        pending?.takeIf { it.first == i }?.second?.let { q ->
            dash.strokeWidth = 2 * density; dash.pathEffect = DashPathEffect(floatArrayOf(8 * density, 5 * density), 0f)
            c.drawRect(r.left + q[0] * w, r.top + q[1] * h, r.left + q[2] * w, r.top + q[3] * h, dash)
        }
        val n = pins[i]?.size ?: 0
        if (n > 0) {
            val b = badgeRect(r)
            c.drawRoundRect(b, b.height() / 2, b.height() / 2, badgeBg)
            badgeText.textSize = 13 * density
            c.drawText("✎ $n", b.centerX(), b.centerY() + 4.5f * density, badgeText)
        }
    }

    private fun badgeRect(r: RectF): RectF {
        val right = r.right - 8 * density; val top = r.top + 8 * density
        return RectF(right - 46 * density, top, right, top + 26 * density)
    }

    override fun onDraw(canvas: Canvas) {
        // Stay inside our own bounds: Compose doesn't clip us, and the toolbar sits just above.
        canvas.clipRect(0, 0, width, height)
        if (scroller.computeScrollOffset()) { offY = scroller.currY.toFloat(); clamp(); report(); postInvalidateOnAnimation() }
        canvas.drawColor(deskColor)
        if (sizes.isEmpty()) return
        val tr = turn
        if (paged && tr != null) { stepTurn(tr); drawTurn(canvas, tr) }
        else {
            val pages = shown()
            pages.forEach { (i, r) -> drawPage(canvas, i, r) }
            if (spread && pages.isNotEmpty()) drawSpine(canvas, pages)
        }
        drag?.let { (i, q) ->
            val r = shown().firstOrNull { it.first == i }?.second ?: return@let
            dash.strokeWidth = 2 * density; dash.pathEffect = null
            canvas.drawRect(r.left + min(q[0], q[2]) * r.width(), r.top + min(q[1], q[3]) * r.height(),
                r.left + max(q[0], q[2]) * r.width(), r.top + max(q[1], q[3]) * r.height(), dash)
        }
    }

    /** A soft shadow down the middle of an open book. */
    private fun drawSpine(c: Canvas, pages: List<Pair<Int, RectF>>) {
        val r = pages.first().second
        val x = if (pages.size == 2) r.right else if (pages.first().first == 0) r.left else r.right
        val sw = 18 * density * zoom
        val g = if (dark) spineDark else spineLight
        spineMatrix.setScale(sw, 1f); spineMatrix.postTranslate(x, 0f); g.setLocalMatrix(spineMatrix)
        spine.shader = g
        c.drawRect(x - sw, r.top, x + sw, r.bottom, spine)
        spine.shader = null
    }

    // ---------- turning ----------
    private class Turn(val forward: Boolean, val from: Int, val to: Int) {
        var t = if (forward) 0f else 1f
        var tilt = 0f
        var animFrom = 0f; var animTo = 0f; var start = 0L; var ms = 0L; var animating = false
        var top: Bitmap? = null
        var back: Bitmap? = null
    }
    private var turn: Turn? = null
    private val ease = DecelerateInterpolator(1.4f)

    /** In a spread: the page on the left of unit [u] (null for the cover), and the one on the right. */
    private fun leftOf(u: Int): Int? = units.getOrNull(u)?.let { p -> if (!spread) null else if (p.size == 2) p[0] else p[0].takeIf { it != 0 } }
    private fun rightOf(u: Int): Int? = units.getOrNull(u)?.let { p -> if (!spread) p[0] else if (p.size == 2) p[1] else p[0].takeIf { it == 0 } }
    private fun rectOf(u: Int, page: Int?): RectF? = page?.let { pg -> unitRects(u).firstOrNull { it.first == pg }?.second }

    /**
     * The leaf that turns is always a right-hand page: going forward the current one, going back
     * the previous unit's, coming back over. Its back is the left page of the later unit.
     */
    private fun leafUnit(tr: Turn) = if (tr.forward) tr.from else tr.to

    private fun startTurn(forward: Boolean, grabY: Float): Turn? {
        val to = unit + if (forward) 1 else -1
        if (to !in units.indices) return null
        val tr = Turn(forward, unit, to)
        if (rightOf(leafUnit(tr)) == null) return null
        tr.tilt = ((grabY - height / 2f) / height.coerceAtLeast(1)) * -0.35f
        val leaf = rightOf(leafUnit(tr))!!
        val lr = rectOf(leafUnit(tr), leaf) ?: return null
        tr.top = bitmapFor(leaf, lr)?.let { withInk(leaf, it) }?.let { if (dark) inverted(it) else it }
        if (spread) {
            val later = if (forward) to else unit
            tr.back = leftOf(later)?.let { bp -> bitmapFor(bp, lr)?.let { withInk(bp, it) }?.let { b -> mirrored(if (dark) inverted(b) else b) } }
        }
        return tr
    }

    private fun inverted(b: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(b, 0f, 0f, invPaint)
        return out
    }

    private fun mirrored(b: Bitmap): Bitmap = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { preScale(-1f, 1f) }, true)

    private fun drawTurn(c: Canvas, tr: Turn) {
        val earlier = if (tr.forward) tr.from else tr.to
        val later = if (tr.forward) tr.to else tr.from
        if (spread) {
            // Beneath the leaf: the earlier spread's left page and the later spread's right page.
            leftOf(earlier)?.let { p -> rectOf(earlier, p)?.let { drawPage(c, p, it) } }
            rightOf(later)?.let { p -> rectOf(later, p)?.let { drawPage(c, p, it) } }
            drawSpine(c, unitRects(earlier))
        } else {
            val p = units[later][0]
            rectOf(later, p)?.let { drawPage(c, p, it) }
        }
        val leafRect = rectOf(earlier, rightOf(earlier)) ?: return
        val top = tr.top
        c.save()
        c.translate(leafRect.left, leafRect.top)
        if (top != null) curl.draw(c, top, leafRect.width(), leafRect.height(), tr.t, tr.tilt, tr.back, dark)
        else {
            // Not rendered yet: slide it away.
            c.translate(-tr.t * (leafRect.width() + leafRect.left), 0f)
            blank.color = if (dark) 0xFF2A2B2E.toInt() else Color.WHITE
            c.drawRect(0f, 0f, leafRect.width(), leafRect.height(), blank)
        }
        c.restore()
    }

    private fun animate(tr: Turn, target: Float) {
        tr.animFrom = tr.t; tr.animTo = target; tr.start = SystemClock.uptimeMillis()
        tr.ms = (90 + 360 * abs(target - tr.t)).toLong(); tr.animating = true
        postInvalidateOnAnimation()
    }

    private fun stepTurn(tr: Turn) {
        if (!tr.animating) return
        val k = ((SystemClock.uptimeMillis() - tr.start).toFloat() / tr.ms).coerceIn(0f, 1f)
        tr.t = tr.animFrom + (tr.animTo - tr.animFrom) * ease.getInterpolation(k)
        if (k < 1f) { postInvalidateOnAnimation(); return }
        turn = null
        val turned = if (tr.forward) tr.animTo >= 1f else tr.animTo <= 0f
        if (turned) { unit = tr.to; performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); reportUnit() }
        postInvalidateOnAnimation()
    }

    /** Turns a page (or spread) forward or back, as a tap on an edge or a key would. */
    fun turnPage(forward: Boolean) {
        if (!paged || turn != null) return
        val tr = startTurn(forward, height * 0.6f) ?: return
        turn = tr
        animate(tr, if (forward) 1f else 0f)
    }

    // ---------- input ----------
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var span = 0f
    private var velocity: VelocityTracker? = null
    private var pen = false
    private var moved = false
    private var multi = false
    /** Pen box being dragged: page and (x0, y0, x1, y1) fractions. */
    private var drag: Pair<Int, FloatArray>? = null
    /** A stroke being written or a highlight being drawn: its page and points (book-page units). */
    private var livePage = -1
    private var liveTool = Tool.BOX
    private val livePts = ArrayList<Float>()
    private var liveRect = RectF()
    private var eraseBefore: List<Stroke>? = null

    private fun toUnits(r: RectF, x: Float, y: Float) = floatArrayOf((x - r.left) / r.width() * UNITS, (y - r.top) / r.width() * UNITS)

    private fun eraseAt(page: Int, ux: Float, uy: Float) {
        val list = ink[page] ?: return
        val rad = 14f * density * UNITS / liveRect.width().coerceAtLeast(1f)
        // Distance to the line between points, not just the points: a highlight from the Mac is a
        // straight bar with a point at each end, and the eraser must catch it anywhere along it.
        val keep = list.filter { s -> !nearPolyline(s.points, s.pointCount, 3, ux, uy, rad + s.width / 2) }
        if (keep.size != list.size) { ink[page] = keep; invalidate() }
    }

    private fun pageAt(x: Float, y: Float): Pair<Int, RectF>? = shown().firstOrNull { (_, r) -> r.contains(x, y) }
        ?: if (!paged) shown().firstOrNull { (_, r) -> y >= r.top && y <= r.bottom } else null

    private fun frac(r: RectF, x: Float, y: Float) = floatArrayOf(((x - r.left) / r.width()).coerceIn(0f, 1f), ((y - r.top) / r.height()).coerceIn(0f, 1f))

    // The quick tool wheel, as on the notes: a short S Pen button click with the pen in the air and
    // held still, and no touch just before or during it (holding the button while writing erases).
    private var btnDownAt = 0L
    private var btnX = 0f
    private var btnY = 0f
    private var lastQuickBar = 0L
    private var lastPenContact = 0L
    private val penButtons = MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY

    private fun penButton(e: MotionEvent) {
        val pressed = (e.buttonState and penButtons) != 0
        val now = SystemClock.uptimeMillis()
        val busy = livePage >= 0 || drag != null
        if (pressed && btnDownAt == 0L) {
            btnDownAt = if (!busy && now - lastPenContact > 300) now else -1L
            btnX = e.x; btnY = e.y
        } else if (pressed && btnDownAt > 0L && hypot(e.x - btnX, e.y - btnY) > 28 * density) {
            btnDownAt = -1L
        } else if (!pressed && btnDownAt != 0L) {
            val started = btnDownAt; btnDownAt = 0L
            val ok = started > 0 && now - started in 40..450 && !busy && lastPenContact < started - 300 &&
                hypot(e.x - btnX, e.y - btnY) <= 28 * density && now - lastQuickBar > 800
            if (ok) { lastQuickBar = now; performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); listener?.onQuickBar(e.x, e.y) }
        }
    }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) penButton(e)
        return super.onHoverEvent(e)
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
            (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || e.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE)) { penButton(e); return true }
        return super.onGenericMotionEvent(e)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        for (p in 0 until e.pointerCount) if (e.getToolType(p) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(p) == MotionEvent.TOOL_TYPE_ERASER) {
            lastPenContact = SystemClock.uptimeMillis(); if (btnDownAt > 0L) btnDownAt = -1L
        }
        if (sizes.isEmpty()) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                scroller.forceFinished(true)
                pen = e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downAt = e.eventTime; moved = false; multi = false
                velocity?.recycle(); velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                val eraserTip = e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER || (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
                if (eraserTip) pen = true
                val t = if (eraserTip) Tool.ERASER else tool
                if (pen && turn == null) pageAt(e.x, e.y)?.let { (i, r) ->
                    when (t) {
                        Tool.BOX -> { val f = frac(r, e.x, e.y); drag = i to floatArrayOf(f[0], f[1], f[0], f[1]) }
                        Tool.PEN, Tool.HIGHLIGHTER -> {
                            livePage = i; liveTool = t; liveRect = RectF(r); livePts.clear()
                            val u = toUnits(r, e.x, e.y); livePts += u[0]; livePts += u[1]; livePts += e.pressure.coerceIn(0f, 1f)
                        }
                        Tool.ERASER -> {
                            livePage = i; liveTool = Tool.ERASER; liveRect = RectF(r); eraseBefore = ink[i] ?: emptyList()
                            val u = toUnits(r, e.x, e.y); eraseAt(i, u[0], u[1])
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (!pen && e.pointerCount == 2 && turn == null) {
                span = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)); moved = true; multi = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(e.x - downX, e.y - downY) > 8 * density) moved = true
                velocity?.addMovement(e)
                if (pen && livePage >= 0) {
                    for (h in 0 until e.historySize) {
                        val u = toUnits(liveRect, e.getHistoricalX(h), e.getHistoricalY(h))
                        if (liveTool == Tool.ERASER) eraseAt(livePage, u[0], u[1])
                        else { livePts += u[0]; livePts += u[1]; livePts += e.getHistoricalPressure(h).coerceIn(0f, 1f) }
                    }
                    val u = toUnits(liveRect, e.x, e.y)
                    if (liveTool == Tool.ERASER) eraseAt(livePage, u[0], u[1])
                    else { livePts += u[0]; livePts += u[1]; livePts += e.pressure.coerceIn(0f, 1f) }
                    invalidate()
                } else if (pen) {
                    drag?.let { (i, q) ->
                        val r = shown().firstOrNull { it.first == i }?.second ?: return@let
                        val f = frac(r, e.x, e.y); q[2] = f[0]; q[3] = f[1]; invalidate()
                    }
                } else if (e.pointerCount >= 2 && turn == null) {
                    val s = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
                    val fx = (e.getX(0) + e.getX(1)) / 2; val fy = (e.getY(0) + e.getY(1)) / 2
                    if (span > 10f && s > 10f) {
                        val nz = (zoom * s / span).coerceIn(1f, 4f)
                        val k = nz / zoom
                        if (paged) {
                            // Zoom about the fingers: the unit is centred, so offsets scale about the centre.
                            offX = (fx - width / 2f) - (fx - width / 2f - offX) * k; offY = (fy - height / 2f) - (fy - height / 2f - offY) * k
                            zoom = nz
                        } else {
                            offX = fx - (fx - offX) * k; offY = fy - (fy - offY) * k
                            zoom = nz; layoutScroll()
                        }
                        pinching = true
                        clamp(); report(); invalidate()
                    }
                    span = s; lastX = fx; lastY = fy
                } else if (!multi) {
                    val dx = e.x - lastX; val dy = e.y - lastY
                    lastX = e.x; lastY = e.y
                    if (paged && zoom <= 1.001f) {
                        // Turning: the leaf follows the finger.
                        val total = e.x - downX
                        var tr = turn
                        if (tr == null && abs(total) > 12 * density && abs(total) > abs(e.y - downY)) {
                            tr = startTurn(total < 0, downY); turn = tr
                        }
                        if (tr != null && !tr.animating) {
                            val leafW = rectOf(leafUnit(tr), rightOf(leafUnit(tr)))?.width() ?: width.toFloat()
                            val span2 = if (spread) leafW * 2 else leafW
                            tr.t = if (tr.forward) (-total / span2).coerceIn(0f, 1f) else (1f - total / span2).coerceIn(0f, 1f)
                            invalidate()
                        }
                    } else {
                        offY += dy; offX += dx
                        clamp(); report(); invalidate()
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val keep = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(keep); lastY = e.getY(keep); span = 0f
                if (pinching) { pinching = false; invalidate() }
            }
            MotionEvent.ACTION_UP -> {
                val tap = !moved && e.eventTime - downAt < 400
                if (pen && livePage >= 0) {
                    val p = livePage; livePage = -1
                    when (liveTool) {
                        Tool.ERASER -> { val before = eraseBefore; eraseBefore = null
                            if (before != null && before != ink[p]) { val after = ink[p] ?: emptyList(); ink[p] = before; changeInk(p, after) } }
                        Tool.PEN, Tool.HIGHLIGHTER -> if (livePts.size >= 3) {
                            val raw = livePts.toFloatArray()
                            val s = if (liveTool == Tool.HIGHLIGHTER)
                                Stroke(newId(), Ink.HIGHLIGHTER, hlColor, hlWidth, BookStore.straightenHighlight(compactPoints(raw, raw.size / 3)))
                            else Stroke(newId(), penInk, penColor, penWidth, compactPoints(raw, raw.size / 3))
                            changeInk(p, (ink[p] ?: emptyList()) + s)
                        }
                        Tool.BOX -> {}
                    }
                    livePts.clear(); invalidate()
                    velocity?.recycle(); velocity = null
                    return true
                }
                if (pen) {
                    val d = drag; drag = null
                    if (d != null && !tap) {
                        val (i, q) = d
                        val r = shown().firstOrNull { it.first == i }?.second
                        val rect = listOf(min(q[0], q[2]), min(q[1], q[3]), max(q[0], q[2]), max(q[1], q[3]))
                        if (r != null && (rect[2] - rect[0]) * r.width() > 16 * density && (rect[3] - rect[1]) * r.height() > 8 * density)
                            listener?.onPassage(i, rect, e.x, e.y)
                    }
                    invalidate()
                }
                val tr = turn
                if (tr != null && !tr.animating) {
                    val vx = velocity?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
                    val done = if (tr.forward) tr.t > 0.25f || vx < -1000f else tr.t < 0.75f || vx > 1000f
                    animate(tr, if (tr.forward == done) 1f else 0f)
                } else if (tap) tapAt(e.x, e.y)
                else if (!pen && !paged) {
                    velocity?.let { v ->
                        v.computeCurrentVelocity(1000)
                        if (abs(v.yVelocity) > 300) {
                            scroller.fling(0, offY.toInt(), 0, v.yVelocity.toInt(), 0, 0, min(0f, height - contentH).toInt(), 0)
                            postInvalidateOnAnimation()
                        }
                    }
                }
                velocity?.recycle(); velocity = null
            }
            MotionEvent.ACTION_CANCEL -> {
                pinching = false
                drag = null; velocity?.recycle(); velocity = null
                if (livePage >= 0) { eraseBefore?.let { ink[livePage] = it }; eraseBefore = null; livePage = -1; livePts.clear() }
                turn?.let { if (!it.animating) animate(it, if (it.forward) 0f else 1f) }
                invalidate()
            }
        }
        return true
    }

    private fun tapAt(x: Float, y: Float) {
        val hit = pageAt(x, y)
        if (hit == null) {
            // Turning pages: a tap beside the page turns it.
            if (paged && zoom <= 1.001f) turnPage(x > width / 2f)
            return
        }
        val (i, r) = hit
        if ((pins[i]?.size ?: 0) > 0 && badgeRect(r).apply { inset(-10 * density, -10 * density) }.contains(x, y)) { listener?.onBadge(i, x, y); return }
        val f = frac(r, x, y)
        pins[i]?.lastOrNull { ref -> ref.pin.rect?.let { q -> f[0] in q[0]..q[2] && f[1] in q[1]..q[3] } == true }
            ?.let { listener?.onPin(it.pin, x, y); return }
        // Turning pages: a tap near the outer edge turns.
        if (paged && zoom <= 1.001f) {
            if (x > r.right - r.width() * 0.12f && r.right >= width / 2f) turnPage(true)
            else if (x < r.left + r.width() * 0.12f && r.left <= width / 2f) turnPage(false)
        }
    }

    /** Screen position of a passage's bottom-left corner (for a popup under it). */
    fun screenOf(page: Int, rect: List<Float>): Pair<Float, Float>? {
        val r = shown().firstOrNull { it.first == page }?.second ?: return null
        return r.left + rect[0] * r.width() to r.top + rect[3] * r.height()
    }

    fun release() { pdf.close() }

    private companion object { const val PAD = 10f; const val UNITS = 1000f }
}
