package com.notedrop.app.latex

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.ln

/**
 * Word-level spell correction for recognised lines (tools/hw_spell.py; assets/hw/hw_spell.json:
 * word and word-pair counts from your notes, the Vault PDFs and the training labels).
 * Only words outside $...$ and outside \commands are touched; a word already in the dictionary
 * stays. Settings picked on the validation pages: mu 2.5, lam 0.5, margin 1, first-letter cost 1.
 */
object HwSpeller {
    private const val MU = 2.5; private const val LAM = 0.5; private const val MARGIN = 1.0; private const val FIRST = 1.0
    private class Data(val uni: Map<String, Int>, val bi: Map<String, Int>, val n: Double, val prev: Map<String, Int>, val byLen: Map<Int, List<String>>)
    @Volatile private var data: Data? = null

    private fun load(ctx: Context): Data = data ?: synchronized(this) {
        data ?: parse(ctx.applicationContext.assets.open("hw/hw_spell.json").use { String(it.readBytes()) }).also { data = it }
    }

    /** Whether [word] is in the dictionary (false before the dictionary is loaded). */
    fun known(word: String): Boolean = data?.uni?.containsKey(word.lowercase()) == true

    /** For tests: load the counts from a JSON string. */
    internal fun loadFrom(json: String) { data = parse(json) }

    private fun parse(json: String): Data = run {
        run {
            val o = Json.parseToJsonElement(json).jsonObject
            val uni = o["uni"]!!.jsonObject.mapValues { it.value.jsonPrimitive.int }
            val bi = o["bi"]!!.jsonObject.mapValues { it.value.jsonPrimitive.int }
            val prev = HashMap<String, Int>(); bi.forEach { (k, n) -> val p = k.substringBefore(' '); prev[p] = (prev[p] ?: 0) + n }
            Data(uni, bi, uni.values.sum().toDouble(), prev, uni.keys.groupBy { it.length })
        }
    }

    private fun lp(d: Data, w: String, prev: String): Double {
        val pu = ((d.uni[w] ?: 0) + 0.1) / (d.n + 0.1 * d.uni.size)
        val pc = d.prev[prev] ?: 0
        val pb = if (pc > 0) (d.bi["$prev $w"] ?: 0).toDouble() / pc else 0.0
        return ln(LAM * pb + (1 - LAM) * pu)
    }

    /** Damerau-Levenshtein distance, giving up past [cap]. */
    private fun edits(a: String, b: String, cap: Int): Int {
        if (abs(a.length - b.length) > cap) return cap + 1
        var prev2: IntArray? = null; var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) {
                val c = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + c)
                if (prev2 != null && i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) cur[j] = minOf(cur[j], prev2[j - 2] + 1)
            }
            if (cur.min() > cap) return cap + 1
            prev2 = prev; prev = cur
        }
        return prev[b.length]
    }

    private fun best(d: Data, word: String, prev: String): String {
        if (word in d.uni || word.length < 3) return word
        val cap = if (word.length <= 4) 1 else 2
        val keep = lp(d, word, prev) - MARGIN
        var bestS = Double.NEGATIVE_INFINITY; var bestW = word
        for (len in word.length - cap..word.length + cap) for (w in d.byLen[len].orEmpty()) {
            var e = edits(word, w, cap).toDouble()
            if (e > cap) continue
            if (w[0] != word[0]) e += FIRST
            val s = lp(d, w, prev) - MU * e
            if (s > bestS || (s == bestS && w > bestW)) { bestS = s; bestW = w }
        }
        for (i in 1 until word.length) {   // glued words: "aphoton" -> "a photon"
            val l = word.substring(0, i); val r = word.substring(i)
            if (l in d.uni && r in d.uni && (l.length > 1 || l == "a" || l == "i") && r.length > 1) {
                val s = lp(d, l, prev) + lp(d, r, l) - MU * 0.5
                if (s > bestS || (s == bestS && "$l $r" > bestW)) { bestS = s; bestW = "$l $r" }
            }
        }
        return if (bestS > keep) bestW else word
    }

    private val TOKENS = Regex("""\$[^$]*\$|\\[A-Za-z]+|[A-Za-z]+""")

    fun correct(ctx: Context, line: String, prev: String = "<s>"): String { load(ctx); return correct(line, prev) }

    internal fun correct(line: String, prevWord: String = "<s>"): String {
        val d = data!!
        val sb = StringBuilder(); var pos = 0; var prev = prevWord
        for (m in TOKENS.findAll(line)) {
            val tok = m.value
            sb.append(line, pos, m.range.first); pos = m.range.last + 1
            if (tok[0] == '$' || tok[0] == '\\') { sb.append(tok); continue }
            var w = best(d, tok.lowercase(), prev)
            if (w != tok.lowercase()) { if (tok[0].isUpperCase()) w = w.replaceFirstChar { it.uppercaseChar() } } else w = tok
            sb.append(w); prev = w.substringAfterLast(' ').lowercase()
        }
        sb.append(line.substring(pos))
        return sb.toString()
    }
}
