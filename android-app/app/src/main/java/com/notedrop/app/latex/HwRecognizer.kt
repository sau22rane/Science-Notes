package com.notedrop.app.latex

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.notedrop.app.model.Stroke
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln1p
import kotlin.math.max

/**
 * On-device handwriting -> LaTeX (the stroke model trained in tools/hw_train.py, exported with
 * tools/hw_export.py to assets/hw). Reads one line at a time: strokes -> [dx, dy, pen_up] sequence
 * -> encoder (CTC log probs + the decoder's cross-attention keys/values) -> joint attention + CTC beam
 * search (tools/hw_decode.py joint_beam, without the lexicon), one decoder step per token with a
 * self-attention cache (hw_step.onnx). Beam 3 and a score-margin stop: same accuracy as beam 5 run to
 * the end on the validation and test lines, ~6x less decoder work.
 */
object HwRecognizer {
    private const val NEG = -1e30
    private const val TAG = "HwRecognizer"
    private class Model(val env: OrtEnvironment, val enc: OrtSession, val dec: OrtSession, val vocab: List<String>,
                        val step: Double, val clip: Float, val bos: Long, val eos: Int, val unk: Int,
                        val w: Double, val beta: Double, val beam: Int, val cand: Int, val name: String,
                        val layers: Int, val heads: Int, val dh: Int)
    /** Stop once the best unfinished hypothesis trails the best finished one by this much. */
    private const val MARGIN = 2.0
    @Volatile private var model: Model? = null

    /** Shown in the dialog and saved with training pairs. */
    fun name(ctx: Context) = load(ctx).name

    private fun load(ctx: Context): Model = model ?: synchronized(this) {
        model ?: run {
            val a = ctx.applicationContext.assets
            val cfg = Json.parseToJsonElement(a.open("hw/hw_vocab.json").use { String(it.readBytes()) }).jsonObject
            val env = OrtEnvironment.getEnvironment()
            // One thread per call and no spin-waiting between calls: as fast on these small models, and the
            // cores sleep between steps (lines still run in parallel, one per thread of readLines' pool).
            val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(1); setInterOpNumThreads(1)
                addConfigEntry("session.intra_op.allow_spinning", "0"); addConfigEntry("session.inter_op.allow_spinning", "0") }
            fun session(f: String) = env.createSession(a.open("hw/$f").use { it.readBytes() }, opts)
            Model(env, session("hw_encoder.onnx"), session("hw_step.onnx"),
                cfg["tokens"]!!.jsonArray.map { it.jsonPrimitive.content },
                cfg["step"]!!.jsonPrimitive.double, cfg["clip"]!!.jsonPrimitive.double.toFloat(),
                cfg["bos"]!!.jsonPrimitive.int.toLong(), cfg["eos"]!!.jsonPrimitive.int, cfg["unk"]!!.jsonPrimitive.int,
                cfg["w"]!!.jsonPrimitive.double, cfg["beta"]!!.jsonPrimitive.double,
                cfg["beam"]!!.jsonPrimitive.int, cfg["cand"]!!.jsonPrimitive.int,
                "on-device " + (cfg["source"]?.jsonPrimitive?.content?.substringAfter("models/")?.substringBefore("/") ?: "hw"),
                cfg["layers"]!!.jsonPrimitive.int, cfg["heads"]!!.jsonPrimitive.int, cfg["dh"]!!.jsonPrimitive.int,
            ).also { model = it }
        }
    }

    /** One handwritten line: its LaTeX and where it sat (page units): left edge, baseline, x-height. */
    data class Line(val tex: String, val x0: Float, val baseline: Float, val xHeight: Float, val words: List<Word> = emptyList())
    /**
     * One word (or one $...$ maths span): the left edge of its ink (page units), the ids of the strokes
     * it was read from, and how sure the model is (the lowest CTC posterior of its characters).
     */
    data class Word(val tex: String, val x0: Float, val strokes: Set<Long> = emptySet(), val conf: Float = 0f,
                    val x1: Float = x0, val baseline: Float = 0f) {
        val math get() = tex.contains('$') || tex.contains('\\')
        /** Sure enough to replace the ink (on the validation lines ~71% of such words were exactly right). */
        val sure get() = conf >= 0.5f
        /**
         * A plain word: letters (with an apostrophe or hyphen inside, punctuation after), or $..$ around two
         * or more letters (the model's way of writing a short word on its own). Maths, numbers and symbols
         * aren't typed: they look better in your hand.
         */
        val plain get() = WORD.matches(tex) || (MATH_WORD.matchEntire(tex) != null)
    }

    /** All handwriting in [strokes] as LaTeX: one output line per handwritten line. */
    fun read(ctx: Context, strokes: List<Stroke>): String = readLines(ctx, strokes).joinToString("\n\n") { it.tex }.trim()

    /**
     * x-height and baseline of a line from its ink: small letters (a, e, n, o...) fill one x-height, so a low
     * percentile of stroke heights (ignoring dots) is the x-height, and those strokes' bottoms are the baseline.
     */
    private fun metrics(strokes: List<Stroke>): Pair<Float, Float> {
        val boxes = strokes.map { s -> var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            for (k in 0 until s.pointCount) { val y = s.points[k * 3 + 1]; if (y < lo) lo = y; if (y > hi) hi = y }; lo to hi }
        val hs = boxes.map { it.second - it.first }.filter { it >= 4f }.sorted()
        val xh = if (hs.isEmpty()) 10f else hs[(hs.size * 0.35).toInt().coerceAtMost(hs.size - 1)]
        val bottoms = boxes.filter { (it.second - it.first) in xh * 0.6f..xh * 1.6f }.map { it.second }.sorted()
        val base = if (bottoms.isNotEmpty()) bottoms[bottoms.size / 2] else boxes.maxOf { it.second }
        return xh to base
    }

    /**
     * Each word's own baseline: a "row" can hold two handwritten lines (or a word written a little
     * higher), so words are grouped by where their ink sits and each group gets its own baseline.
     */
    private fun baselines(words: List<Word>, all: List<Stroke>, xh: Float, rowBase: Float): List<Word> {
        val byId = all.associateBy { it.id }
        fun bottomOf(w: Word): Float? {
            val bs = w.strokes.mapNotNull { byId[it] }.map { s -> var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
                for (k in 0 until s.pointCount) { val y = s.points[k * 3 + 1]; if (y < lo) lo = y; if (y > hi) hi = y }; lo to hi }
            if (bs.isEmpty()) return null
            val core = bs.filter { (it.second - it.first) in xh * 0.6f..xh * 1.6f }.ifEmpty { bs }.map { it.second }.sorted()
            return core[core.size / 2]
        }
        val own = words.map { bottomOf(it) }
        val order = words.indices.filter { own[it] != null }.sortedBy { own[it] }
        val group = IntArray(words.size) { -1 }; var g = -1; var last = Float.NEGATIVE_INFINITY
        for (i in order) { if (own[i]!! - last > xh * 1.2f) g++; group[i] = g; last = own[i]!! }
        val base = (0..g).associateWith { k -> metrics(words.indices.filter { group[it] == k }.flatMap { i -> words[i].strokes.mapNotNull { byId[it] } }).second }
        var prev = rowBase
        return words.mapIndexed { i, w -> val b = if (group[i] >= 0) base.getValue(group[i]) else prev; prev = b; w.copy(baseline = b) }
    }

    fun readLines(ctx: Context, strokes: List<Stroke>): List<Line> {
        val t0 = SystemClock.elapsedRealtime()
        val m = load(ctx)
        val t1 = SystemClock.elapsedRealtime()
        val rows = HwLines.split(strokes)
        // Lines are independent: read up to 4 at once (one thread each).
        val jobs = rows.flatMapIndexed { r, row -> row.map { r to it } }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val reads = try {
            jobs.map { (r, part) ->
                pool.submit<List<Word>> {
                    val ts = SystemClock.elapsedRealtime()
                    // spell-correct word by word, so each word keeps its place on the page
                    var prev = "<s>"
                    readLine(m, part.strokes).map { w ->
                        val c = HwSpeller.correct(ctx, w.tex, prev); prev = c.substringAfterLast(' ').lowercase(); w.copy(tex = c)
                    }.also { ws ->
                        Log.i(TAG, "row $r part x=${part.x0.toInt()}..${part.x1.toInt()} y=${part.y0.toInt()}..${part.y1.toInt()} " +
                            "strokes=${part.strokes.size} ${SystemClock.elapsedRealtime() - ts}ms: " + ws.joinToString(" ") { "${it.tex}@${it.x0.toInt()}(${"%.2f".format(it.conf)})" })
                    }
                }
            }.map { it.get() }
        } finally { pool.shutdown() }
        val words = rows.indices.map { r -> jobs.indices.filter { jobs[it].first == r }.flatMap { reads[it] } }
        val out = words.map { ws -> ws.joinToString(" ") { it.tex }.trim() }
        Log.i(TAG, "read ${rows.size} rows in ${SystemClock.elapsedRealtime() - t1}ms (model load ${t1 - t0}ms)")
        return rows.mapIndexed { r, row ->
            val all = row.flatMap { it.strokes }; val (xh, base) = metrics(all)
            Line(out[r], row.minOf { it.x0 }, base, xh, baselines(words[r], all, xh, base)).also { Log.i(TAG, "row $r x-height ${"%.1f".format(xh)} baseline ${"%.1f".format(base)}") }
        }.filter { it.tex.isNotBlank() }
    }

    private fun readLine(m: Model, strokes: List<Stroke>): List<Word> {
        val (x, owner) = features(strokes, m.step, m.clip)
        if (x.isEmpty()) return emptyList()
        val T = x.size / 3
        class Out(val ctc: FloatArray, val tm: Int, val ck: FloatArray, val cv: FloatArray)
        val o = OnnxTensor.createTensor(m.env, FloatBuffer.wrap(x), longArrayOf(1, T.toLong(), 3)).use { xt ->
            m.enc.run(mapOf("x" to xt)).use { r ->
                val ctcT = r[0] as OnnxTensor; val kT = r[1] as OnnxTensor; val vT = r[2] as OnnxTensor
                val cs = ctcT.info.shape
                fun arr(t: OnnxTensor) = FloatArray(t.info.shape.fold(1L) { a, b -> a * b }.toInt()).also { t.floatBuffer.get(it) }
                Out(arr(ctcT), cs[1].toInt(), arr(kT), arr(vT))
            }
        }
        val ids = beam(m, o.ck, o.cv, o.tm, o.ctc).filter { it > 3 }
        return words(m, ids, align(o.ctc, o.tm, m.vocab.size, ids), owner, strokes, o.ctc)
    }

    /** CTC forced alignment (Viterbi): the frame where each token is first emitted, or -1. */
    private fun align(ctc: FloatArray, tm: Int, V: Int, ids: List<Int>): IntArray {
        val n = ids.size; val S = 2 * n + 1
        if (n == 0 || tm == 0) return IntArray(n) { -1 }
        fun lab(s: Int) = if (s % 2 == 0) 0 else ids[s / 2]
        val dp = Array(tm) { DoubleArray(S) { NEG } }; val bp = Array(tm) { IntArray(S) }
        dp[0][0] = ctc[lab(0)].toDouble(); if (S > 1) dp[0][1] = ctc[lab(1)].toDouble()
        for (t in 1 until tm) for (st in 0 until S) {
            var best = dp[t - 1][st]; var from = st
            if (st >= 1 && dp[t - 1][st - 1] > best) { best = dp[t - 1][st - 1]; from = st - 1 }
            if (st >= 2 && lab(st) != 0 && lab(st) != lab(st - 2) && dp[t - 1][st - 2] > best) { best = dp[t - 1][st - 2]; from = st - 2 }
            dp[t][st] = best + ctc[t * V + lab(st)]; bp[t][st] = from
        }
        var st = if (S == 1 || dp[tm - 1][S - 1] >= dp[tm - 1][S - 2]) S - 1 else S - 2
        val first = IntArray(n) { -1 }
        for (t in tm - 1 downTo 0) { if (st % 2 == 1) first[st / 2] = t; if (t > 0) st = bp[t][st] }
        return first
    }

    /**
     * Splits the line's tokens into words (spaces in text; a whole $...$ span is one word; spaces inside
     * {...} don't split). Each stroke goes to the token emitted nearest to it (frame f of the encoder
     * covers input points 4f..4f+3), so each word knows its strokes and where its ink starts.
     */
    private fun words(m: Model, ids: List<Int>, frame: IntArray, owner: IntArray, strokes: List<Stroke>, ctc: FloatArray): List<Word> {
        val V = m.vocab.size
        // the units, as lists of token indices
        val units = ArrayList<MutableList<Int>>(); var cur = ArrayList<Int>(); var math = false; var depth = 0
        // an unpaired $ (the model missed one) would make the rest of the line one "word": then $ is just a character
        val paired = ids.count { m.vocab[it] == "$" } % 2 == 0
        ids.forEachIndexed { i, id ->
            val tok = m.vocab[id]
            if (tok == " " && !math && depth == 0) { if (cur.isNotEmpty()) { units += cur; cur = ArrayList() }; return@forEachIndexed }
            cur += i
            when (tok) {
                "$" -> if (paired) { math = !math; if (!math && depth == 0) { units += cur; cur = ArrayList() } }
                "{" -> depth++; "}" -> depth = (depth - 1).coerceAtLeast(0)
            }
        }
        if (cur.isNotEmpty()) units += cur
        val unitOf = IntArray(ids.size) { -1 }; units.forEachIndexed { u, l -> l.forEach { unitOf[it] = u } }
        // anchors: tokens that own ink
        val anchors = ids.indices.filter { frame[it] >= 0 && m.vocab[ids[it]] !in STRUCTURE && unitOf[it] >= 0 }
        val inkOf = Array(units.size) { HashSet<Int>() }
        if (anchors.isNotEmpty()) {
            val firstPt = IntArray(strokes.size) { -1 }; val lastPt = IntArray(strokes.size) { -1 }
            owner.forEachIndexed { p, s -> if (firstPt[s] < 0) firstPt[s] = p; lastPt[s] = p }
            for (s in strokes.indices) {
                if (firstPt[s] < 0) continue
                val a = firstPt[s] / 4f; val b = lastPt[s] / 4f; val c = (a + b) / 2
                // a token fired inside the stroke wins; else the nearest one
                val best = anchors.minByOrNull { i -> val f = frame[i]; if (f in a.toInt()..b.toInt()) -1e6f + kotlin.math.abs(f - c) else kotlin.math.abs(f - c) }!!
                inkOf[unitOf[best]] += s
            }
        }
        val left = FloatArray(strokes.size) { i -> val s = strokes[i]; var v = Float.MAX_VALUE; for (k in 0 until s.pointCount) v = minOf(v, s.points[k * 3]); v }
        val out = ArrayList<Word>()
        units.forEachIndexed { u, l ->
            val tex = l.joinToString("") { m.vocab[ids[it]] }.trim()
            if (tex.isEmpty()) return@forEachIndexed
            val ps = l.filter { frame[it] >= 0 && m.vocab[ids[it]] !in STRUCTURE }.map { kotlin.math.exp(ctc[frame[it] * V + ids[it]]) }
            val ink = inkOf[u]
            val x0 = if (ink.isEmpty()) (out.lastOrNull()?.x0 ?: 0f) else ink.minOf { left[it] }
            val x1 = if (ink.isEmpty()) x0 else ink.maxOf { i -> val st = strokes[i]; var v = -Float.MAX_VALUE; for (k in 0 until st.pointCount) v = maxOf(v, st.points[k * 3]); v }
            out += Word(tex, x0, ink.map { strokes[it].id }.toSet(), ps.minOrNull() ?: 0f, x1)
        }
        return out
    }
    private val WORD = Regex("[A-Za-z]+(['’-][A-Za-z]+)*[.,;:!?]?")
    private val MATH_WORD = Regex("\\$[A-Za-z]{2,}\\$[.,;:!?]?")
    private val STRUCTURE = setOf("$", "{", "}", " ", "^", "_")

    // ------------------------------------------------------------------ features (hw_data / hw_train)
    /** Model input, and for each input point the index of the stroke it came from. */
    private fun features(strokes: List<Stroke>, step: Double, clip: Float): Pair<FloatArray, IntArray> {
        val idx = strokes.indices.filter { strokes[it].pointCount > 0 }
        val lines = idx.map { i -> val s = strokes[i]; Array(s.pointCount) { doubleArrayOf(s.points[it * 3].toDouble(), s.points[it * 3 + 1].toDouble()) } }
        if (lines.isEmpty()) return FloatArray(0) to IntArray(0)
        val owner = ArrayList<Int>()
        val ys = lines.flatMap { l -> l.map { it[1] } }.sorted()
        val lo = quantile(ys, 0.10); val hi = quantile(ys, 0.90)
        val h = max(hi - lo, 1.0); val x0 = lines.minOf { l -> l.minOf { it[0] } }
        val out = ArrayList<Float>()
        var px = 0.0; var py = 0.0; var first = true
        for ((li, l) in lines.withIndex()) {
            val r = resample(l.map { doubleArrayOf((it[0] - x0) / h, (it[1] - hi) / h) }, step)
            r.forEachIndexed { j, q ->
                val dx = if (first) 0.0 else q[0] - px; val dy = if (first) 0.0 else q[1] - py
                out += dx.toFloat().coerceIn(-clip, clip); out += dy.toFloat().coerceIn(-clip, clip); out += if (j == r.size - 1) 1f else 0f
                px = q[0]; py = q[1]; first = false; owner += idx[li]
            }
        }
        return out.toFloatArray() to owner.toIntArray()
    }

    /** numpy.quantile, linear interpolation, on sorted values. */
    private fun quantile(sorted: List<Double>, q: Double): Double {
        val pos = q * (sorted.size - 1); val i = pos.toInt(); val f = pos - i
        return if (i + 1 < sorted.size) sorted[i] + f * (sorted[i + 1] - sorted[i]) else sorted[i]
    }

    /** hw_data.resample: equal arc-length steps; dots keep one point. */
    private fun resample(s: List<DoubleArray>, step: Double): List<DoubleArray> {
        if (s.size < 2) return listOf(s[0])
        val L = DoubleArray(s.size); for (i in 1 until s.size) L[i] = L[i - 1] + hypot(s[i][0] - s[i - 1][0], s[i][1] - s[i - 1][1])
        val total = L.last()
        if (total < step) return if (total > 1e-6) listOf(s.first(), s.last()) else listOf(s.first())
        val ts = ArrayList<Double>(); var t = 0.0
        while (t < total) { ts += t; t = ts.size * step }
        if (total - ts.last() > step * 0.3) ts += total
        var j = 0
        return ts.map { tv ->
            while (j < L.size - 2 && L[j + 1] < tv) j++
            val a = L[j]; val b = L[j + 1]; val f = if (b > a) ((tv - a) / (b - a)).coerceIn(0.0, 1.0) else 0.0
            doubleArrayOf(s[j][0] + f * (s[j + 1][0] - s[j][0]), s[j][1] + f * (s[j + 1][1] - s[j][1]))
        }
    }

    // ------------------------------------------------------------------ joint attention + CTC beam search
    private fun lae(a: Double, b: Double): Double { val mx = max(a, b); return mx + ln1p(exp(-abs(a - b))) }

    private class Ctc(val x: Array<DoubleArray>, val V: Int) {
        val T = x.size
        class State(val rn: DoubleArray, val rb: DoubleArray, val psi: Double)
        fun initial(): State {
            val rb = DoubleArray(T); var acc = 0.0
            for (t in 0 until T) { acc += x[t][0]; rb[t] = acc }
            return State(DoubleArray(T) { NEG }, rb, 0.0)
        }
        /** Prefix log probs for extending [st] (last token [last], null after <bos>) with each candidate. */
        fun extend(st: State, last: Int?, cands: IntArray, eos: Int): Array<State> = Array(cands.size) { ci ->
            val c = cands[ci]
            val rn = DoubleArray(T) { NEG }; val rb = DoubleArray(T) { NEG }
            fun phi(t: Int) = if (c == last) st.rb[t] else lae(st.rn[t], st.rb[t])
            rn[0] = if (last == null) x[0][c] else NEG
            var psi = rn[0]
            for (t in 1 until T) {
                val p = phi(t - 1)
                rn[t] = lae(rn[t - 1], p) + x[t][c]
                rb[t] = lae(rb[t - 1], rn[t - 1]) + x[t][0]
                psi = lae(psi, p + x[t][c])
            }
            if (c == eos) psi = lae(st.rn[T - 1], st.rb[T - 1])
            State(rn, rb, psi)
        }
    }

    private class Hyp(val toks: List<Int>, val att: Double, val ctc: Ctc.State, val score: Double, val parent: Int)

    private fun beam(m: Model, ck: FloatArray, cv: FloatArray, tm: Int, ctcLogp: FloatArray, maxLen: Int = 220): List<Int> {
        val V = m.vocab.size; val NL = m.layers; val H = m.heads; val dh = m.dh
        val ctc = Ctc(Array(tm) { t -> DoubleArray(V) { ctcLogp[t * V + it].toDouble() } }, V)
        fun total(att: Double, psi: Double, len: Int) = (1 - m.w) * att + m.w * psi + m.beta * len
        val crossShape = longArrayOf(NL.toLong(), H.toLong(), tm.toLong(), dh.toLong())
        val ckT = OnnxTensor.createTensor(m.env, FloatBuffer.wrap(ck), crossShape)
        val cvT = OnnxTensor.createTensor(m.env, FloatBuffer.wrap(cv), crossShape)
        try {
            var alive = listOf(Hyp(listOf(m.bos.toInt()), 0.0, ctc.initial(), 0.0, 0))
            // self-attention cache, (NL, B, H, P, dh)
            var K = FloatArray(0); var Vc = FloatArray(0); var P = 0
            val done = ArrayList<Pair<List<Int>, Double>>()
            for (step in 0 until maxLen) {
                val B = alive.size
                val shape = longArrayOf(NL.toLong(), B.toLong(), H.toLong(), P.toLong(), dh.toLong())
                val (lp, nk, nv) = OnnxTensor.createTensor(m.env, LongBuffer.wrap(LongArray(B) { alive[it].toks.last().toLong() }), longArrayOf(B.toLong())).use { tokT ->
                    OnnxTensor.createTensor(m.env, LongBuffer.wrap(longArrayOf(step.toLong())), longArrayOf(1)).use { posT ->
                        OnnxTensor.createTensor(m.env, FloatBuffer.wrap(K), shape).use { kT ->
                            OnnxTensor.createTensor(m.env, FloatBuffer.wrap(Vc), shape).use { vT ->
                                m.dec.run(mapOf("tok" to tokT, "pos" to posT, "self_k" to kT, "self_v" to vT, "cross_k" to ckT, "cross_v" to cvT)).use { r ->
                                    fun arr(i: Int) = (r[i] as OnnxTensor).let { t -> FloatArray(t.info.shape.fold(1L) { a, b -> a * b }.toInt()).also { t.floatBuffer.get(it) } }
                                    Triple(arr(0), arr(1), arr(2))
                                }
                            }
                        }
                    }
                }
                val next = ArrayList<Hyp>()
                alive.forEachIndexed { b, h ->
                    val row = DoubleArray(V) { lp[b * V + it].toDouble() }
                    var cands = row.indices.sortedByDescending { row[it] }.take(m.cand).toMutableList()
                    if (m.eos !in cands) cands += m.eos
                    cands = cands.filter { it != m.bos.toInt() && it != m.unk }.toMutableList()
                    val ca = cands.toIntArray()
                    val states = ctc.extend(h.ctc, if (h.toks.size == 1) null else h.toks.last(), ca, m.eos)
                    for (j in ca.indices) {
                        val c = ca[j]; val a2 = h.att + row[c]
                        val sc = total(a2, states[j].psi, h.toks.size)
                        if (c == m.eos) done += h.toks.drop(1) to sc
                        else next += Hyp(h.toks + c, a2, states[j], sc, b)
                    }
                }
                next.sortByDescending { it.score }
                alive = next.take(m.beam)
                if (alive.isEmpty()) break
                // keep the cache rows of the surviving hypotheses' parents
                val P1 = P + 1; val blk = H * P1 * dh; val nB = alive.size
                val k2 = FloatArray(NL * nB * blk); val v2 = FloatArray(NL * nB * blk)
                for (l in 0 until NL) for (j in 0 until nB) {
                    val src = (l * B + alive[j].parent) * blk; val dst = (l * nB + j) * blk
                    System.arraycopy(nk, src, k2, dst, blk); System.arraycopy(nv, src, v2, dst, blk)
                }
                K = k2; Vc = v2; P = P1
                val bestDone = done.maxOfOrNull { it.second } ?: continue
                if (next[0].score < bestDone - MARGIN) break
            }
            if (done.isEmpty()) return alive.firstOrNull()?.toks?.drop(1) ?: emptyList()
            return done.maxBy { it.second }.first
        } finally { ckT.close(); cvT.close() }
    }
}
