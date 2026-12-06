package com.notedrop.app.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt

/** A complex number. */
data class Cx(val re: Double, val im: Double = 0.0) {
    operator fun plus(o: Cx) = Cx(re + o.re, im + o.im)
    operator fun minus(o: Cx) = Cx(re - o.re, im - o.im)
    operator fun times(o: Cx) = Cx(re * o.re - im * o.im, re * o.im + im * o.re)
    operator fun div(o: Cx): Cx {
        val d = o.re * o.re + o.im * o.im
        if (d == 0.0) throw QMath.Error("Division by zero")
        return Cx((re * o.re + im * o.im) / d, (im * o.re - re * o.im) / d)
    }
    operator fun unaryMinus() = Cx(-re, -im)
    val abs get() = hypot(re, im)
    val abs2 get() = re * re + im * im
    val arg get() = atan2(im, re)
    fun isZero(eps: Double = 1e-12) = abs < eps

    companion object {
        val ZERO = Cx(0.0); val ONE = Cx(1.0); val I = Cx(0.0, 1.0)
        fun polar(r: Double, a: Double) = Cx(r * cos(a), r * sin(a))
    }
}

/**
 * Small maths for quantum notes: evaluates expressions with complex numbers and kets, e.g.
 * "(|0⟩ + i|1⟩)/√2", "cos(π/8)|0⟩ + e^(iπ/4) sin(π/8)|1⟩", "(|00⟩+|11⟩)/sqrt2", "sin(x/2)^2".
 * Kets may hold 0, 1, + and − (|+⟩ = (|0⟩+|1⟩)/√2); writing kets side by side is the tensor product.
 */
object QMath {
    class Error(message: String) : Exception(message)

    /** A value: scalar (the "" key only) or a combination of basis kets ("01" -> amplitude). */
    class Value(val terms: Map<String, Cx>) {
        val isScalar get() = terms.keys.all { it.isEmpty() }
        val scalar: Cx get() = terms[""] ?: Cx.ZERO
        companion object {
            fun of(c: Cx) = Value(mapOf("" to c))
        }
    }

    // ---------- parsing ----------
    private sealed interface Node
    private data class Num(val v: Cx) : Node
    private data class Var(val name: String) : Node
    private data class Ket(val bits: String) : Node
    private data class Bin(val op: Char, val a: Node, val b: Node) : Node
    private data class Neg(val a: Node) : Node
    private data class Fn(val name: String, val a: Node) : Node

    /** A parsed expression, evaluated as often as needed (e.g. for every point of a plot). */
    class Expr internal constructor(private val root: Any) {
        fun eval(vars: Map<String, Double> = emptyMap()): Value = ev(root as Node, vars)
        /** Real value at [vars] (NaN where undefined or complex). */
        fun real(vars: Map<String, Double>): Double = try {
            val v = eval(vars)
            if (!v.isScalar) Double.NaN else v.scalar.let { if (abs(it.im) > 1e-9 * (1 + abs(it.re))) Double.NaN else it.re }
        } catch (e: Error) { Double.NaN }
    }

    fun parse(src: String): Expr = Expr(Parser(normalise(src)).parseAll())

    fun eval(src: String, vars: Map<String, Double> = emptyMap()): Value = parse(src).eval(vars)

    private fun normalise(s: String) = s
        .replace('−', '-').replace('–', '-').replace('⟩', '>').replace('〉', '>').replace('·', '*').replace('×', '*')
        .replace('⋅', '*').replace("**", "^").replace('⊗', '*')

    private val FUNCS = setOf("sin", "cos", "tan", "exp", "sqrt", "abs", "ln", "log", "sinh", "cosh", "conj", "re", "im", "arg")
    private val NAMES = mapOf("pi" to "pi", "π" to "pi", "θ" to "theta", "theta" to "theta", "φ" to "phi", "phi" to "phi",
        "ω" to "omega", "Ω" to "Omega", "omega" to "omega", "Omega" to "Omega", "t" to "t", "x" to "x", "r" to "r", "e" to "e", "i" to "i", "j" to "i")

    private class Parser(val s: String) {
        var p = 0
        fun ws() { while (p < s.length && s[p].isWhitespace()) p++ }
        fun peek(): Char? { ws(); return s.getOrNull(p) }
        fun fail(msg: String): Nothing = throw Error(msg)

        fun parseAll(): Node {
            if (s.isBlank()) fail("Empty expression")
            val n = expr()
            if (peek() != null) fail("Unexpected '${s[p]}'")
            return n
        }

        fun expr(): Node {
            var n = term()
            while (true) {
                when (peek()) {
                    '+' -> { p++; n = Bin('+', n, term()) }
                    '-' -> { p++; n = Bin('-', n, term()) }
                    else -> return n
                }
            }
        }

        /** Products, including implicit ones: "2i", "i|1>", "cos(x)sin(x)", "|0>|1>". */
        fun term(): Node {
            var n = unary()
            while (true) {
                val c = peek() ?: return n
                n = when {
                    c == '*' -> { p++; Bin('*', n, unary()) }
                    c == '/' -> { p++; Bin('/', n, unary()) }
                    c == '(' || c == '|' || c == '√' || c.isLetterOrDigit() || c == '.' -> Bin('*', n, power())
                    else -> return n
                }
            }
        }

        fun unary(): Node = when (peek()) {
            '-' -> { p++; Neg(unary()) }
            '+' -> { p++; unary() }
            else -> power()
        }

        fun power(): Node {
            val base = atom()
            if (peek() == '^') { p++; return Bin('^', base, unary()) }
            return base
        }

        fun atom(): Node {
            val c = peek() ?: fail("Expression ends too soon")
            when {
                c == '(' -> { p++; val n = expr(); if (peek() != ')') fail("Missing )"); p++; return n }
                c == '√' -> { p++; return Fn("sqrt", atom()) }
                c == '|' -> {
                    p++
                    val start = p
                    while (p < s.length && s[p] != '>') p++
                    if (p >= s.length) fail("Ket not closed: write |0⟩ or |0>")
                    val bits = s.substring(start, p).trim(); p++
                    if (bits.isEmpty() || bits.any { it !in "01+-" }) fail("Kets may hold 0, 1, + and − (got |$bits⟩)")
                    return Ket(bits)
                }
                c.isDigit() || c == '.' -> {
                    val start = p
                    while (p < s.length && (s[p].isDigit() || s[p] == '.')) p++
                    return Num(Cx(s.substring(start, p).toDoubleOrNull() ?: fail("Bad number")))
                }
                c.isLetter() -> {
                    // Longest known name first ("sqrt2" = sqrt 2, "pi", "theta"); single letters otherwise.
                    val rest = s.substring(p)
                    FUNCS.sortedByDescending { it.length }.firstOrNull { rest.startsWith(it) }?.let { f ->
                        p += f.length
                        // sin(x)^2 is (sin x)^2: a bracketed argument binds first; "sqrt2" takes the next number.
                        return Fn(f, if (peek() == '(') atom() else power())
                    }
                    NAMES.keys.sortedByDescending { it.length }.firstOrNull { rest.startsWith(it) }?.let { k ->
                        p += k.length
                        return when (val v = NAMES[k]!!) {
                            "pi" -> Num(Cx(PI)); "e" -> Num(Cx(Math.E)); "i" -> Num(Cx.I)
                            else -> Var(v)
                        }
                    }
                    p++
                    return Var(c.toString())
                }
                else -> fail("Unexpected '$c'")
            }
        }
    }

    // ---------- evaluation ----------
    private val S = 1 / sqrt(2.0)

    private fun ket(bits: String): Value {
        var terms = mapOf("" to Cx.ONE)
        for (b in bits) {
            val one: Map<String, Cx> = when (b) {
                '0' -> mapOf("0" to Cx.ONE); '1' -> mapOf("1" to Cx.ONE)
                '+' -> mapOf("0" to Cx(S), "1" to Cx(S)); else -> mapOf("0" to Cx(S), "1" to Cx(-S))
            }
            terms = tensor(terms, one)
        }
        return Value(terms)
    }

    private fun tensor(a: Map<String, Cx>, b: Map<String, Cx>): Map<String, Cx> {
        val out = LinkedHashMap<String, Cx>()
        for ((ka, va) in a) for ((kb, vb) in b) { val k = ka + kb; out[k] = (out[k] ?: Cx.ZERO) + va * vb }
        return out
    }

    private fun ev(n: Node, vars: Map<String, Double>): Value = when (n) {
        is Num -> Value.of(n.v)
        is Var -> Value.of(Cx(vars[n.name] ?: throw Error("Unknown name '${n.name}'")))
        is Ket -> ket(n.bits)
        is Neg -> Value(ev(n.a, vars).terms.mapValues { -it.value })
        is Fn -> {
            val a = ev(n.a, vars)
            if (!a.isScalar) throw Error("${n.name}() needs a number, not a ket")
            Value.of(fn(n.name, a.scalar))
        }
        is Bin -> {
            val a = ev(n.a, vars); val b = ev(n.b, vars)
            when (n.op) {
                '+', '-' -> {
                    val out = LinkedHashMap(a.terms)
                    for ((k, v) in b.terms) out[k] = (out[k] ?: Cx.ZERO) + (if (n.op == '-') -v else v)
                    val cleaned = out.filter { it.key.isNotEmpty() || !it.value.isZero() || out.size == 1 }
                    val lens = cleaned.keys.map { it.length }.toSet()
                    if (lens.size > 1) throw Error(if (0 in lens) "Can't add a number to a ket" else "Kets of different sizes added")
                    Value(cleaned.ifEmpty { mapOf("" to Cx.ZERO) })
                }
                '*' -> Value(tensor(a.terms, b.terms))
                '/' -> {
                    if (!b.isScalar) throw Error("Can't divide by a ket")
                    Value(a.terms.mapValues { it.value / b.scalar })
                }
                else -> { // ^
                    if (!a.isScalar || !b.isScalar) throw Error("Powers need numbers")
                    Value.of(pow(a.scalar, b.scalar))
                }
            }
        }
    }

    private fun log(z: Cx): Cx { if (z.isZero(0.0)) throw Error("log of 0"); return Cx(ln(z.abs), z.arg) }
    private fun cexp(z: Cx) = Cx.polar(exp(z.re), z.im)

    private fun pow(a: Cx, b: Cx): Cx {
        if (b.im == 0.0 && a.im == 0.0 && (a.re >= 0 || b.re == Math.rint(b.re))) return Cx(Math.pow(a.re, b.re))
        if (a.isZero(0.0)) return Cx.ZERO
        return cexp(b * log(a))
    }

    private fun fn(name: String, z: Cx): Cx = when (name) {
        "sin" -> Cx(sin(z.re) * cosh(z.im), cos(z.re) * sinh(z.im))
        "cos" -> Cx(cos(z.re) * cosh(z.im), -sin(z.re) * sinh(z.im))
        "tan" -> fn("sin", z) / fn("cos", z)
        "exp" -> cexp(z)
        "sqrt" -> if (z.im == 0.0 && z.re >= 0) Cx(sqrt(z.re)) else Cx.polar(sqrt(z.abs), z.arg / 2)
        "abs" -> Cx(z.abs)
        "ln", "log" -> log(z)
        "sinh" -> (cexp(z) - cexp(-z)) / Cx(2.0)
        "cosh" -> (cexp(z) + cexp(-z)) / Cx(2.0)
        "conj" -> Cx(z.re, -z.im)
        "re" -> Cx(z.re); "im" -> Cx(z.im); "arg" -> Cx(z.arg)
        else -> throw Error("Unknown function $name")
    }

    // ---------- uses ----------

    /** Bloch angles (θ, φ) of a one-qubit state, or of "θ, φ" given directly ("π/3, π/4"). */
    fun bloch(src: String): Pair<Double, Double> {
        val t = normalise(src).trim()
        if (!t.contains('|') && t.contains(',')) {
            val parts = t.split(',').map { it.substringAfter('=').trim() }
            if (parts.size != 2) throw Error("Write θ, φ (e.g. π/2, π/4) or a state like (|0⟩+i|1⟩)/√2")
            val th = real(parts[0]); val ph = real(parts[1])
            return th to ph
        }
        val v = eval(t)
        if (v.isScalar) throw Error("That's a number; write a state like (|0⟩+i|1⟩)/√2")
        if (v.terms.keys.any { it.length != 1 }) throw Error("The Bloch sphere shows one qubit; use a two-term state of |0⟩ and |1⟩")
        val a = v.terms["0"] ?: Cx.ZERO; val b = v.terms["1"] ?: Cx.ZERO
        val norm = sqrt(a.abs2 + b.abs2)
        if (norm < 1e-12) throw Error("The state is zero")
        val theta = 2 * acos((a.abs / norm).coerceIn(0.0, 1.0))
        val phi = if (a.isZero(1e-9) || b.isZero(1e-9)) 0.0 else normAngle(b.arg - a.arg)
        return theta to phi
    }

    fun real(src: String, vars: Map<String, Double> = emptyMap()): Double {
        val v = eval(src, vars)
        if (!v.isScalar) throw Error("Expected a number")
        if (abs(v.scalar.im) > 1e-9) throw Error("Expected a real number")
        return v.scalar.re
    }

    private fun normAngle(a: Double): Double { var x = a % (2 * PI); if (x < 0) x += 2 * PI; return x }

    /**
     * Measurement probabilities for a bar chart. Either "label: value" pairs (counts or
     * probabilities, normalised to 1), or a state whose amplitudes give |a|².
     */
    fun probabilities(src: String): List<Pair<String, Double>> {
        val t = normalise(src).trim()
        if (t.contains(':')) {
            val pairs = t.split(',', ';', '\n').filter { it.isNotBlank() }.map { part ->
                val label = part.substringBefore(':').trim()
                val value = real(part.substringAfter(':').trim())
                if (value < 0) throw Error("Negative value for $label")
                prettyLabel(label) to value
            }
            val sum = pairs.sumOf { it.second }
            if (sum <= 0) throw Error("All values are zero")
            return pairs.map { it.first to it.second / sum }
        }
        val v = eval(t)
        if (v.isScalar) throw Error("Write a state like (|00⟩+|11⟩)/√2 or pairs like 00: 512, 11: 488")
        val n = v.terms.keys.first().length
        val total = v.terms.values.sumOf { it.abs2 }
        if (total < 1e-12) throw Error("The state is zero")
        val keys = if (n <= 4) (0 until (1 shl n)).map { Integer.toBinaryString(it).padStart(n, '0') }
                   else v.terms.keys.sorted()
        return keys.map { k -> "|$k⟩" to ((v.terms[k]?.abs2 ?: 0.0) / total) }
    }

    private fun prettyLabel(l: String): String {
        val b = l.trim().removePrefix("|").removeSuffix(">").removeSuffix("⟩")
        return if (b.isNotEmpty() && b.all { it in "01+-" }) "|$b⟩" else l.trim()
    }

    /** Points for the complex-plane plot: each line "1+i" or "e^(iπ/4)/√2". */
    fun complexPoint(src: String): Cx {
        val v = eval(src)
        if (!v.isScalar) throw Error("Expected a complex number, not a ket")
        return v.scalar
    }
}
