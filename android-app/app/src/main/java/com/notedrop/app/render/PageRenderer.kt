package com.notedrop.app.render

import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache
import com.notedrop.app.model.*
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Draws page backgrounds and content. Shared by the editor, PDF export, thumbnails and LaTeX crops. */
object PageRenderer {

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB4C8E0.toInt(); strokeWidth = 1.1f }
    private val minorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFCDD6E2.toInt(); strokeWidth = 0.9f }
    private val majorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFAFC0D6.toInt(); strokeWidth = 1.3f }
    private val marginPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66E57373; strokeWidth = 1.4f }
    /** The quick-reference column rule: a step bolder than [majorPaint], so it reads above the grid. */
    private val refPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF9DB0CA.toInt(); strokeWidth = 1.8f }
    private val faintPaint = Paint().apply { color = 0x3397A3B4; strokeWidth = 0.8f }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF97A3B4.toInt() }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /**
     * Mutable paints and scratch paths, one set per thread: the editor draws on the main thread
     * while page caches, thumbnails and PDF export render on background threads.
     */
    private class Tools {
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val hl = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val path = Path()
        val penShader = grainShader(penGrain)
        val pencilShader = grainShader(pencilGrain)
        val stickyShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2A000000 }
        val stickyBody = Paint(Paint.ANTI_ALIAS_FLAG)
        val stickyFold = Paint(Paint.ANTI_ALIAS_FLAG)
        val stickyText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2B2B2B.toInt() }
        val tableLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.SQUARE }
        val tableText = Paint(Paint.ANTI_ALIAS_FLAG)
        val tableFill = Paint()
        val paper = Paint()
    }
    private val tools = ThreadLocal.withInitial { Tools() }

    /** White paper plus ruling, or the PDF page bitmap if [pdf] is given. */
    fun drawBackground(c: Canvas, page: Page, pdf: Bitmap?, paper: Int = Color.WHITE) =
        drawPaper(c, page.width, page.height, page.background, page.spacing, pdf, paper)

    /** [paper] tints the sheet on screen (cream/sepia); exports always use white. */
    fun drawPaper(c: Canvas, w: Float, h: Float, bg: Background, spacing: Float, pdf: Bitmap? = null, paper: Int = Color.WHITE) {
        val pp = tools.get()!!.paper; pp.color = paper
        c.drawRect(0f, 0f, w, h, pp)
        val sp = (if (spacing > 0f) spacing else legacySpacing(bg)).coerceAtLeast(6f)
        // Centre the grid so the margins are even on both sides.
        val ox = (w % sp) / 2f; val oy = (h % sp) / 2f
        when (bg) {
            Background.PLAIN -> {}
            Background.LINED -> {
                var y = sp * 3.5f
                while (y < h - sp) { c.drawLine(0f, y, w, y, linePaint); y += sp }
                c.drawLine(90f, 0f, 90f, h, marginPaint)
            }
            Background.GRID -> {
                var x = ox; while (x <= w) { c.drawLine(x, 0f, x, h, minorPaint); x += sp }
                var y = oy; while (y <= h) { c.drawLine(0f, y, w, y, minorPaint); y += sp }
                refColumn(c, w, h, ox, sp)
            }
            Background.ENGINEERING -> {
                val major = sp * 5
                val mx = (w % major) / 2f; val my = (h % major) / 2f
                var x = mx % sp; while (x <= w) { c.drawLine(x, 0f, x, h, minorPaint); x += sp }
                var y = my % sp; while (y <= h) { c.drawLine(0f, y, w, y, minorPaint); y += sp }
                x = mx; while (x <= w) { c.drawLine(x, 0f, x, h, majorPaint); x += major }
                y = my; while (y <= h) { c.drawLine(0f, y, w, y, majorPaint); y += major }
            }
            Background.DOTTED -> {
                val r = (sp * 0.07f).coerceIn(1.2f, 2.2f)
                var y = oy
                while (y <= h) {
                    var x = ox
                    while (x <= w) { c.drawCircle(x, y, r, dotPaint); x += sp }
                    y += sp
                }
            }
            Background.PDF -> if (pdf != null) c.drawBitmap(pdf, null, RectF(0f, 0f, w, h), bmpPaint)
            Background.DERIVATION -> {
                // Lines for the working, and a ruled-off column on the right for the reason behind each step.
                var y = sp * 3.5f
                while (y < h - sp) { c.drawLine(0f, y, w, y, linePaint); y += sp }
                val col = w - 230f
                c.drawLine(col, 0f, col, h, marginPaint)
            }
            Background.CIRCUIT -> {
                // Faint wires every three lines, with a light grid between them for lining up gates.
                var x = ox; while (x <= w) { c.drawLine(x, 0f, x, h, faintPaint); x += sp }
                var y = sp * 3f
                while (y < h - sp) { c.drawLine(60f, y, w - 40f, y, majorPaint); y += sp * 3 }
            }
        }
    }

    /**
     * Grid x where the quick-reference column (formulas, facts) starts: it takes the right
     * 11/60 of the page, halfway between a fifth and a sixth.
     */
    fun refColumnX(w: Float, first: Float, sp: Float): Float =
        first + Math.round((w * (1f - 11f / 60f) - first) / sp) * sp

    /**
     * The x of the page's right margin line, or null if it has none: the quick-reference column on grid
     * paper, the reasons column on derivation paper. Handwriting right of it isn't typed.
     */
    fun rightMarginX(page: com.notedrop.app.model.Page): Float? {
        val sp = (if (page.spacing > 0f) page.spacing else legacySpacing(page.background)).coerceAtLeast(6f)
        return when (page.background) {
            Background.GRID -> refColumnX(page.width, (page.width % sp) / 2f, sp)
            Background.DERIVATION -> page.width - 230f
            else -> null
        }
    }

    private fun refColumn(c: Canvas, w: Float, h: Float, first: Float, sp: Float) {
        val x = refColumnX(w, first, sp)
        c.drawLine(x, 0f, x, h, refPaint)
    }

    /** [keepColors]: the caller will invert this (dark pages), so pre-invert stickies and images to keep their colours. */
    fun drawContent(c: Canvas, page: Page, noteDir: File, keepColors: Boolean = false) =
        drawItems(c, page.strokes, page.images, page.texts, page.stickies, noteDir, keepColors, page.tables, page.figures)

    /** Images at the bottom, then sticky notes, highlighter, pen/pencil ink, and typed text on top. */
    fun drawItems(
        c: Canvas, strokes: List<Stroke>, images: List<ImageItem>, texts: List<TextItem>,
        stickies: List<Sticky>, noteDir: File, keepColors: Boolean = false, tables: List<TableItem> = emptyList(),
        figures: List<FigureItem> = emptyList(),
    ) {
        for (img in images) {
            val bmp = bitmap(File(noteDir, img.file)) ?: continue
            c.drawBitmap(bmp, null, RectF(img.x, img.y, img.x + img.w, img.y + img.h), if (keepColors) Invert.inversePaint else bmpPaint)
        }
        for (st in stickies) {
            if (keepColors) c.saveLayer(st.x - 2f, st.y - 2f, st.x + st.w + 8f, st.y + st.h + 10f, Invert.inversePaint)
            drawSticky(c, st)
            if (keepColors) c.restore()
        }
        for (t in tables) drawTable(c, t)
        // On dark pages graph cards are drawn last, through an un-inverting layer, with the ink over them.
        val cards = if (keepColors) figures.filter(FigureRenderer::isCard) else emptyList()
        for (f in figures) if (f !in cards) FigureRenderer.draw(c, f, keepColors)
        for (s in strokes) if (s.ink == Ink.HIGHLIGHTER) drawStroke(c, s.ink, s.color, s.width, s.points, s.pointCount)
        for (s in strokes) if (s.ink != Ink.HIGHLIGHTER) drawStroke(c, s.ink, s.color, s.width, s.points, s.pointCount)
        for (t in texts) drawText(c, t)
        for (f in cards) {
            val r = FigureRenderer.bounds(f)
            c.saveLayer(r, Invert.inversePaint)
            c.save(); c.clipRect(r)
            FigureRenderer.draw(c, f, keepColors = false)
            val over = strokes.filter { RectF.intersects(strokeBounds(it), r) }
            for (s in over) if (s.ink == Ink.HIGHLIGHTER) drawStroke(c, s.ink, s.color, s.width, s.points, s.pointCount)
            for (s in over) if (s.ink != Ink.HIGHLIGHTER) drawStroke(c, s.ink, s.color, s.width, s.points, s.pointCount)
            for (t in texts) if (RectF.intersects(textBounds(t), r)) drawText(c, t)
            c.restore(); c.restore()
        }
    }

    /** Whether something at this box sits over a graph card (drawn in its real colours on dark pages). */
    fun overCard(page: Page, r: RectF) = page.figures.any { FigureRenderer.isCard(it) && RectF.intersects(FigureRenderer.bounds(it), r) }

    // ---- ink texture: a tiled grain multiplied into the stroke's alpha ----
    private fun grain(seed: Int, lo: Int, hi: Int, clumps: Boolean): Bitmap {
        val n = 128
        val rnd = java.util.Random(seed.toLong())
        val raw = IntArray(n * n) { lo + rnd.nextInt(hi - lo + 1) }
        val out = ByteArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            // Pencil: average with neighbours so the grain clumps like graphite on paper.
            val v = if (!clumps) raw[y * n + x] else
                (raw[y * n + x] * 2 + raw[y * n + (x + 1) % n] + raw[((y + 1) % n) * n + x] + raw[((y + 1) % n) * n + (x + 1) % n]) / 5
            out[y * n + x] = v.coerceIn(0, 255).toByte()
        }
        return Bitmap.createBitmap(n, n, Bitmap.Config.ALPHA_8).apply { copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(out)) }
    }

    private fun grainShader(bmp: Bitmap) = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
        setLocalMatrix(Matrix().apply { setScale(0.45f, 0.45f) }) // fine grain at normal zoom
    }

    private val penGrain by lazy { grain(11, 205, 255, clumps = false) }
    private val pencilGrain by lazy { grain(23, 10, 255, clumps = true) }

    /**
     * Pen and pencil: pressure sets both width and darkness. A stroke is drawn as a few runs: a new
     * run starts only when width or darkness has drifted noticeably, so a stroke costs a handful of
     * draw calls instead of one per point (that was most of the drawing work, and battery).
     */
    fun drawStroke(c: Canvas, ink: Ink, color: Int, width: Float, pts: FloatArray, n: Int) {
        if (n == 0) return
        val t = tools.get()!!
        val path = t.path
        if (ink == Ink.HIGHLIGHTER) {
            // Translucent, and drawn before pen ink so writing stays crisp on top.
            t.hl.color = (color and 0x00FFFFFF) or 0x70000000
            t.hl.strokeWidth = width
            path.rewind()
            path.moveTo(pts[0], pts[1])
            if (n == 1) path.lineTo(pts[0] + 0.1f, pts[1])
            for (i in 1 until n) path.lineTo(pts[i * 3], pts[i * 3 + 1])
            c.drawPath(path, t.hl)
            return
        }
        val pencil = ink == Ink.PENCIL
        val paint = t.ink
        paint.shader = if (pencil) t.pencilShader else t.penShader
        paint.color = color
        fun w(i: Int) = if (pencil) pencilWidth(width, pts[i * 3 + 2]) else penWidth(width, pts[i * 3 + 2])
        fun a(i: Int) = if (pencil) pencilAlpha(pts[i * 3 + 2]) else penAlpha(pts[i * 3 + 2])
        if (n == 1) {
            paint.strokeWidth = w(0); paint.alpha = (a(0) * 255).roundToInt()
            c.drawPoint(pts[0], pts[1], paint)
            paint.shader = null
            return
        }
        val wTol = max(0.3f, width * 0.12f)
        path.rewind(); path.moveTo(pts[0], pts[1])
        var bw = w(0); var ba = a(0)
        var sw = 0f; var sa = 0f; var k = 0 // running sums: each run uses its average width/darkness
        for (i in 1 until n) {
            val x = pts[i * 3]; val y = pts[i * 3 + 1]
            val wi = w(i); val ai = a(i)
            path.lineTo(x, y)
            sw += wi; sa += ai; k++
            if (abs(wi - bw) > wTol || abs(ai - ba) > 0.09f || i == n - 1) {
                paint.strokeWidth = sw / k
                paint.alpha = (sa / k * 255).roundToInt().coerceIn(0, 255)
                c.drawPath(path, paint)
                path.rewind(); path.moveTo(x, y)
                bw = wi; ba = ai; sw = 0f; sa = 0f; k = 0
            }
        }
        paint.shader = null
    }

    /** Pressure 0..1 maps to 45%..125% of the nominal width. */
    fun penWidth(width: Float, pressure: Float) = width * (0.45f + 0.8f * pressure.coerceIn(0f, 1f))
    /** Light touch = lighter ink; normal writing pressure is close to full strength. */
    fun penAlpha(pressure: Float) = (0.5f + 1.0f * pressure).coerceIn(0.5f, 1f)
    fun pencilWidth(width: Float, pressure: Float) = width * (0.6f + 0.6f * pressure.coerceIn(0f, 1f))
    fun pencilAlpha(pressure: Float) = (0.2f + 1.1f * pressure).coerceIn(0.2f, 0.95f)

    // ---- tables ----
    fun tableBounds(t: TableItem) = RectF(t.x, t.y, t.x + t.w, t.y + t.h)

    /** Ruled grid with typed text; text shrinks to fit its cell (one line, ellipsised if still too long). */
    fun drawTable(c: Canvas, t: TableItem) {
        val tl = tools.get()!!
        val line = tl.tableLine; val text = tl.tableText; val fill = tl.tableFill
        line.color = t.color; text.color = t.color
        val xs = t.colEdges.map { t.x + it * t.w }; val ys = t.rowEdges.map { t.y + it * t.h }
        if (t.header && ys.size > 1) {
            fill.color = (t.color and 0x00FFFFFF) or 0x14000000
            c.drawRect(xs.first(), ys[0], xs.last(), ys[1], fill)
        }
        line.strokeWidth = 1.2f
        for (y in ys) c.drawLine(xs.first(), y, xs.last(), y, line)
        for (x in xs) c.drawLine(x, ys.first(), x, ys.last(), line)
        if (t.header && ys.size > 1) { line.strokeWidth = 1.8f; c.drawLine(xs.first(), ys[1], xs.last(), ys[1], line) }
        for (k in t.ink) {
            if (k.row >= t.rows || k.col >= t.cols) continue
            c.save(); c.translate(xs[k.col], ys[k.row])
            drawStroke(c, k.stroke.ink, k.stroke.color, k.stroke.width, k.stroke.points, k.stroke.pointCount)
            c.restore()
        }
        for (r in 0 until t.rows) for (col in 0 until t.cols) {
            val s = t.cells.getOrNull(r)?.getOrNull(col)?.trim().orEmpty()
            if (s.isEmpty()) continue
            val cw = xs[col + 1] - xs[col]; val ch = ys[r + 1] - ys[r]
            val pad = minOf(10f, cw * 0.08f)
            text.isFakeBoldText = t.header && r == 0
            var size = minOf(ch * 0.5f, 30f).coerceAtLeast(9f)
            text.textSize = size
            while (text.measureText(s) > cw - 2 * pad && size > 12f) { size -= 1f; text.textSize = size }
            var shown = s
            while (text.measureText(shown) > cw - 2 * pad && shown.length > 1) shown = shown.dropLast(2) + "…"
            val fm = text.fontMetrics
            val by = ys[r] + ch / 2f - (fm.ascent + fm.descent) / 2f
            c.drawText(shown, xs[col] + pad, by, text)
        }
    }

    // ---- sticky notes ----

    fun stickyBounds(s: Sticky) = RectF(s.x, s.y, s.x + s.w, s.y + s.h)

    fun drawSticky(c: Canvas, s: Sticky) {
        val t = tools.get()!!
        val stickyShadow = t.stickyShadow; val stickyBody = t.stickyBody; val stickyFold = t.stickyFold
        val fold = minOf(s.w, s.h) * 0.14f
        c.drawRoundRect(s.x + 4f, s.y + 6f, s.x + s.w + 4f, s.y + s.h + 6f, 6f, 6f, stickyShadow)
        stickyBody.color = s.color
        val body = Path().apply {
            moveTo(s.x, s.y); lineTo(s.x + s.w, s.y); lineTo(s.x + s.w, s.y + s.h - fold)
            lineTo(s.x + s.w - fold, s.y + s.h); lineTo(s.x, s.y + s.h); close()
        }
        c.drawPath(body, stickyBody)
        stickyFold.color = darker(s.color)
        c.drawPath(Path().apply {
            moveTo(s.x + s.w, s.y + s.h - fold); lineTo(s.x + s.w - fold, s.y + s.h - fold); lineTo(s.x + s.w - fold, s.y + s.h); close()
        }, stickyFold)
        if (s.text.isNotBlank()) {
            val pad = 16f
            val tp = TextPaint(t.stickyText).apply { textSize = s.textSize }
            val layout = StaticLayout.Builder.obtain(s.text, 0, s.text.length, tp, (s.w - 2 * pad).toInt().coerceAtLeast(20)).build()
            c.save()
            c.clipRect(s.x, s.y, s.x + s.w, s.y + s.h - fold * 0.5f)
            c.translate(s.x + pad, s.y + pad)
            layout.draw(c)
            c.restore()
        }
    }

    private fun darker(c: Int): Int {
        val r = ((c shr 16) and 0xFF) * 82 / 100; val g = ((c shr 8) and 0xFF) * 82 / 100; val b = (c and 0xFF) * 82 / 100
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private val textLayouts = LruCache<String, StaticLayout>(64)

    private val titleFace: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    /** Caveat (assets/fonts, OFL): text that replaced handwriting. Symbols it lacks fall back to the system font. */
    @Volatile var handFace: Typeface? = null; private set
    fun init(ctx: android.content.Context) {
        if (handFace == null) handFace = runCatching { Typeface.createFromAsset(ctx.applicationContext.assets, "fonts/Caveat.ttf") }.getOrNull()
    }

    /** Caveat on runs of Latin letters only; digits, Greek, symbols and punctuation stay in the system font. */
    private fun handSpans(text: String): CharSequence {
        val face = handFace ?: return text
        val sp = android.text.SpannableString(text)
        // the rest (digits, symbols, Greek) is the system font, scaled to Caveat's letter height
        val scale = symbolScale(face)
        var k = 0
        while (k < text.length) {
            if (handChar(text[k]) || text[k] == ' ') { k++; continue }
            var j = k
            while (j < text.length && !handChar(text[j]) && text[j] != ' ') j++
            sp.setSpan(android.text.style.RelativeSizeSpan(scale), k, j, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            k = j
        }
        var i = 0
        while (i < text.length) {
            if (!handChar(text[i])) { i++; continue }
            var j = i
            while (j < text.length && handChar(text[j])) j++
            sp.setSpan(FaceSpan(face), i, j, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = j
        }
        return sp
    }
    fun handChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z'
    @Volatile private var symScale = 0f
    /** Caveat's x-height over the system font's (about 0.75): symbols drawn at this fraction match the letters. */
    private fun symbolScale(face: Typeface): Float {
        if (symScale > 0f) return symScale
        fun xh(tf: Typeface?) = android.graphics.Rect().also { r ->
            TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 100f; if (tf != null) typeface = tf }.getTextBounds("x", 0, 1, r) }.height().toFloat()
        return (xh(face) / xh(null).coerceAtLeast(1f)).coerceIn(0.5f, 1f).also { symScale = it }
    }
    /** Width of [text] drawn as a "hand" text item (Caveat letters, system-font symbols) at [size]. */
    fun handWidth(text: String, size: Float): Float {
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size }
        return Layout.getDesiredWidth(handSpans(text), tp)
    }
    private class FaceSpan(val face: Typeface) : android.text.style.MetricAffectingSpan() {
        override fun updateDrawState(tp: TextPaint) { tp.typeface = face }
        override fun updateMeasureState(tp: TextPaint) { tp.typeface = face }
    }

    fun textLayout(t: TextItem): StaticLayout {
        val key = "${t.id}:${t.text.hashCode()}:${t.size}:${t.width}:${t.color}:${t.level}:${t.number}:${t.font}"
        return textLayouts.get(key) ?: run {
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = t.size; color = t.color
                if (t.level != null) typeface = titleFace // titles: medium weight, not heavy bold
            }
            // A title shows its outline number in front, a little lighter.
            val shown: CharSequence = if (t.level != null && !t.number.isNullOrBlank()) {
                android.text.SpannableString("${t.number}   ${t.text}").apply {
                    setSpan(android.text.style.ForegroundColorSpan((t.color and 0x00FFFFFF) or (0x99 shl 24)), 0, t.number.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else if (t.font == "hand") handSpans(t.text) else t.text
            StaticLayout.Builder.obtain(shown, 0, shown.length, tp, t.width.toInt().coerceAtLeast(40))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
                .also { textLayouts.put(key, it) }
        }
    }

    fun textBounds(t: TextItem): RectF {
        val l = textLayout(t)
        return RectF(t.x, t.y, t.x + t.width, t.y + l.height)
    }

    private fun drawText(c: Canvas, t: TextItem) {
        c.save(); c.translate(t.x, t.y); textLayout(t).draw(c); c.restore()
    }

    // ---- images ----
    private val bitmaps = object : LruCache<String, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun bitmap(f: File): Bitmap? {
        bitmaps.get(f.path)?.let { return it }
        if (!f.exists()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, opts)
        var sample = 1
        while (opts.outWidth / sample > 2048 || opts.outHeight / sample > 2048) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        bitmaps.put(f.path, bmp)
        return bmp
    }

    // ---- geometry helpers ----
    fun strokeBounds(s: Stroke): RectF {
        val p = s.points
        val r = RectF(p[0], p[1], p[0], p[1])
        for (i in 0 until s.pointCount) r.union(p[i * 3], p[i * 3 + 1])
        val pad = s.width
        r.inset(-pad, -pad)
        return r
    }
}
