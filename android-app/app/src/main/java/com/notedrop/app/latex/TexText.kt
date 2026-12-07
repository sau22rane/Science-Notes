package com.notedrop.app.latex

/**
 * LaTeX from the handwriting reader -> plain readable text for a note's text box (text boxes don't
 * render LaTeX): \ket{\psi} -> |ψ⟩, x_1 -> x₁, 2^{n} -> 2ⁿ, \frac{a}{b} -> a/b, \textcircled{2} -> ②.
 * Anything unknown keeps its LaTeX name without the backslash. The LaTeX itself goes to the .tex.
 */
object TexText {
    private val SYMBOLS = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ϵ", "varepsilon" to "ε", "zeta" to "ζ",
        "eta" to "η", "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν",
        "xi" to "ξ", "pi" to "π", "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "upsilon" to "υ", "phi" to "ϕ", "varphi" to "φ",
        "chi" to "χ", "psi" to "ψ", "omega" to "ω", "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ",
        "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "otimes" to "⊗", "oplus" to "⊕", "dagger" to "†", "cdot" to "·", "times" to "×", "pm" to "±", "mp" to "∓", "div" to "÷",
        "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "neq" to "≠", "ne" to "≠", "approx" to "≈", "sim" to "∼", "simeq" to "≃",
        "equiv" to "≡", "propto" to "∝", "ll" to "≪", "gg" to "≫", "in" to "∈", "notin" to "∉", "subset" to "⊂", "subseteq" to "⊆",
        "cup" to "∪", "cap" to "∩", "forall" to "∀", "exists" to "∃", "infty" to "∞", "partial" to "∂", "nabla" to "∇",
        "int" to "∫", "oint" to "∮", "sum" to "∑", "prod" to "∏", "sqrt" to "√", "hbar" to "ℏ", "ell" to "ℓ", "perp" to "⊥",
        "rightarrow" to "→", "to" to "→", "leftarrow" to "←", "Rightarrow" to "⇒", "Leftarrow" to "⇐", "leftrightarrow" to "↔",
        "Leftrightarrow" to "⇔", "longrightarrow" to "⟶", "longleftrightarrow" to "⟷", "mapsto" to "↦", "hookrightarrow" to "↪",
        "nearrow" to "↗", "uparrow" to "↑", "downarrow" to "↓", "therefore" to "∴", "because" to "∵", "langle" to "⟨", "rangle" to "⟩",
        "prime" to "′", "circ" to "∘", "star" to "⋆", "ast" to "∗", "angle" to "∠", "degree" to "°", "neg" to "¬", "wedge" to "∧", "vee" to "∨",
        "ldots" to "…", "cdots" to "⋯", "dots" to "…", "vdots" to "⋮", "quad" to "  ", "qquad" to "    ", "," to " ", ";" to " ", "!" to "",
        "&" to "&", "%" to "%", "\$" to "$", "#" to "#", "_" to "_", "{" to "{", "}" to "}", "|" to "‖", "\\" to "\n",
        "left" to "", "right" to "", "big" to "", "Big" to "", "bigg" to "", "Bigg" to "", "displaystyle" to "",
    )
    private val ARG1 = setOf("text", "mathrm", "mathbf", "mathit", "textbf", "textit", "operatorname", "boxed", "underline", "overline",
        "hat", "tilde", "bar", "vec", "dot", "ddot", "check", "mathcal", "mathbb", "ket", "bra", "textcircled", "sqrt")
    private val BB = mapOf('I' to "𝕀", 'C' to "ℂ", 'R' to "ℝ", 'N' to "ℕ", 'Z' to "ℤ", 'Q' to "ℚ", 'E' to "𝔼", 'M' to "𝕄", '1' to "𝟙")
    private val SUP = mapOf('0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾', 'n' to 'ⁿ', 'i' to 'ⁱ', 'k' to 'ᵏ', 'm' to 'ᵐ', 'j' to 'ʲ', 'x' to 'ˣ',
        'a' to 'ᵃ', 'b' to 'ᵇ', 'c' to 'ᶜ', 'd' to 'ᵈ', 'e' to 'ᵉ', 't' to 'ᵗ', 'T' to 'ᵀ', '*' to '*', '†' to '†', '′' to '′', '⊗' to '⊗')
    private val SUB = mapOf('0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄', '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎', 'a' to 'ₐ', 'e' to 'ₑ', 'i' to 'ᵢ', 'j' to 'ⱼ', 'k' to 'ₖ', 'n' to 'ₙ',
        'm' to 'ₘ', 'x' to 'ₓ', 'p' to 'ₚ', 's' to 'ₛ', 't' to 'ₜ', 'r' to 'ᵣ', 'o' to 'ₒ', 'l' to 'ₗ', 'h' to 'ₕ', 'u' to 'ᵤ', 'v' to 'ᵥ')
    private val CIRCLED = "⓪①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳"

    fun toText(tex: String): String = Parser(tex).run { parseUntil(null) }.replace(Regex("[ \t]+"), " ")
        .lines().joinToString("\n") { it.trim() }.replace(Regex("\n{3,}"), "\n\n").trim()

    private fun script(s: String, map: Map<Char, Char>, mark: Char): String =
        if (s.isNotEmpty() && s.all { it in map }) s.map { map[it] }.joinToString("") else if (s.length == 1) "$mark$s" else "$mark($s)"

    private class Parser(val s: String) {
        var i = 0
        fun parseUntil(end: Char?): String {
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                if (end != null && c == end) { i++; return sb.toString() }
                when (c) {
                    '$' -> i++
                    '{' -> { i++; sb.append(parseUntil('}')) }
                    '^' -> { i++; sb.append(script(arg(), SUP, '^')) }
                    '_' -> { i++; sb.append(script(arg(), SUB, '_')) }
                    '~' -> { i++; sb.append(' ') }
                    '\\' -> sb.append(command())
                    else -> { sb.append(c); i++ }
                }
            }
            return sb.toString()
        }
        /** One argument: a {group}, a \command, or one character. */
        fun arg(): String {
            while (i < s.length && s[i] == ' ') i++
            if (i >= s.length) return ""
            return when (s[i]) { '{' -> { i++; parseUntil('}') }; '\\' -> command(); else -> s[i++].toString() }
        }
        fun command(): String {
            i++ // backslash
            if (i >= s.length) return ""
            val start = i
            if (s[i].isLetter()) { while (i < s.length && s[i].isLetter()) i++ } else i++
            val name = s.substring(start, i)
            return when (name) {
                "frac", "dfrac", "tfrac" -> { val a = arg(); val b = arg(); "${wrap(a)}/${wrap(b)}" }
                "begin" -> { val env = arg(); matrix(env) }
                "end" -> { arg(); "" }
                in ARG1 -> one(name, arg())
                "xrightarrow", "xleftrightarrow", "xleftarrow" -> { val a = arg(); (if (name == "xrightarrow") "→" else if (name == "xleftarrow") "←" else "↔") + if (a.isBlank()) "" else "($a)" }
                else -> SYMBOLS[name] ?: name
            }
        }
        fun one(name: String, a: String): String = when (name) {
            "ket" -> "|$a⟩"; "bra" -> "⟨$a|"; "sqrt" -> "√${wrap(a)}"
            "mathbb" -> a.map { BB[it] ?: it.toString() }.joinToString("")
            "textcircled" -> a.trim().toIntOrNull()?.takeIf { it in 0..20 }?.let { CIRCLED[it].toString() } ?: "($a)"
            "hat" -> "$â"; "tilde" -> "$ã"; "bar", "overline" -> "$a̅"; "vec" -> "$a⃗"; "dot" -> "$ȧ"; "ddot" -> "$ä"
            "check" -> "$ǎ"; "boxed" -> "[$a]"
            else -> a
        }
        fun wrap(a: String) = if (a.length <= 1 || a.all { it.isLetterOrDigit() }) a else "($a)"
        /** \begin{pmatrix}a&b\\c&d\end{pmatrix} -> (a b; c d) */
        fun matrix(env: String): String {
            val body = StringBuilder(); var depth = 0
            while (i < s.length) {
                if (s.startsWith("\\end", i) && depth == 0) break
                if (s.startsWith("\\begin", i)) depth++
                if (s.startsWith("\\end", i)) depth--
                body.append(s[i]); i++
            }
            val inner = Parser(body.toString().replace("\\\\", "; ").replace("&", " ")).parseUntil(null).trim()
            val (l, r) = when (env) { "bmatrix" -> "[" to "]"; "vmatrix" -> "|" to "|"; "cases" -> "{" to ""; else -> "(" to ")" }
            return "$l$inner$r"
        }
    }
}
