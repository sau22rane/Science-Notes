package com.notedrop.app.latex

import android.graphics.Bitmap
import android.util.Base64
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.errors.RateLimitException
import com.anthropic.models.messages.Base64ImageSource
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.ImageBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.TextBlockParam
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Sends an image of handwriting to Claude and returns LaTeX. */
object LatexClient {
    private const val MODEL = "claude-opus-5-5"

    private val SYSTEM = """
        You transcribe handwritten study notes into LaTeX.
        Output only the LaTeX body: no preamble, no \documentclass, no \begin{document}, and no Markdown code fences.
        Keep the notes' structure: headings become \subsection*{...}, lists become itemize/enumerate,
        prose stays as paragraphs with inline math in $...$, and display equations use \[...\] or align*.
        You may use amsmath/amssymb and these macros, which the document defines: \ket{x}, \bra{x}, \braket{x}{y}.
        The notes are mostly quantum computing. Read Dirac notation carefully and write it with the macros:
        |ψ⟩ is \ket{\psi}, ⟨φ| is \bra{\phi}, ⟨φ|ψ⟩ is \braket{\phi}{\psi}, |ψ⟩⟨ψ| is \ket{\psi}\bra{\psi},
        ⟨ψ|A|ψ⟩ is \bra{\psi}A\ket{\psi}; ⊗ is \otimes, † is ^\dagger, the identity is \mathbb{1} or I as written.
        Write matrices as pmatrix (bmatrix if drawn with square brackets), keep 1/\sqrt{2} prefactors where they are,
        and use \mathrm{Tr}, \langle, \rangle only where kets don't fit. Gate names stay upright (\mathrm{CNOT}, H, X).
        Transcribe what is written; don't solve, correct or add content. If something is illegible, write \textbf{[?]}.
        On the very last line, add a LaTeX comment naming the main concepts so the page can be found by search,
        at most 3, e.g. "% keywords: Hadamard gate, Bell state". Skip that line if nothing specific is on the page.
    """.trimIndent()

    /** Splits "% keywords: a, b" off converted LaTeX: (keywords, search words from the maths). */
    fun searchTerms(tex: String): Pair<List<String>, String> {
        val kw = Regex("""%\s*keywords?:\s*(.+)""", RegexOption.IGNORE_CASE).findAll(tex).lastOrNull()?.groupValues?.get(1)
            ?.split(',')?.map { it.trim().trim('.') }?.filter { it.isNotEmpty() && it.length <= 40 }?.take(3) ?: emptyList()
        // \ket{\psi} -> "ket psi", \otimes -> "otimes tensor", \dagger -> "dagger"; symbols dropped.
        val words = tex.replace(Regex("%.*"), " ")
            .replace("\\otimes", " otimes tensor ").replace("\\dagger", " dagger adjoint ").replace("\\braket", " braket inner product ")
            .replace(Regex("\\\\([A-Za-z]+)"), " $1 ")
            .replace(Regex("[^A-Za-z0-9]+"), " ").trim().lowercase()
            .split(' ').filter { it.length > 1 && it !in LATEX_NOISE }.distinct().joinToString(" ")
        return kw to words
    }

    private val LATEX_NOISE = setOf("begin", "end", "frac", "left", "right", "mathrm", "text", "textbf", "mathbb", "align", "pmatrix",
        "bmatrix", "subsection", "itemize", "enumerate", "item", "quad", "qquad", "cdot", "sqrt", "langle", "rangle", "displaystyle")

    private val CIRCUIT_SYSTEM = """
        You read a picture of a quantum circuit (horizontal wires are qubits, top wire = qubit 0; boxes are gates
        with the gate name handwritten inside; a filled dot joined by a vertical line to ⊕ is a CNOT, to a box a controlled gate;
        a box with a meter is a measurement). Reply with exactly two code blocks and nothing else:
        first ```latex with a quantikz environment (\begin{quantikz} ... \end{quantikz}), then ```python with Qiskit code that builds
        the same QuantumCircuit (named qc). Keep the gate order column by column. If a label is unreadable, use a placeholder gate named U.
    """.trimIndent()

    /** quantikz LaTeX and Qiskit code for a drawn circuit. */
    suspend fun circuitCode(apiKey: String, image: Bitmap): String =
        ask(apiKey, image, CIRCUIT_SYSTEM, "Write this circuit as quantikz and as Qiskit.", 4000L, OutputConfig.Effort.MEDIUM)

    class LatexException(message: String) : Exception(message)

    suspend fun convert(apiKey: String, image: Bitmap, hint: String = "Transcribe this handwriting into LaTeX."): String =
        stripFences(ask(apiKey, image, SYSTEM, hint, 16000L, OutputConfig.Effort.MEDIUM))

    private val TAG_SYSTEM = """
        You label pages of handwritten study notes so they can be found by search later.
        Reply with 1 to 3 search keywords for the page, comma separated, nothing else.
        Prefer the specific topic names, named results or methods a student would search for
        (e.g. "Lamb-Dicke regime, sideband transitions"), not generic words like "notes", "physics" or "equations".
        Fewer is better: give 1 or 2 if that covers the page. Each keyword at most 3 words.
    """.trimIndent()

    /** Up to 3 short search keywords for a page image. */
    suspend fun suggestTags(apiKey: String, image: Bitmap, existing: List<String>): List<String> {
        val hint = if (existing.isEmpty()) "Keywords for this page." else
            "Keywords for this page. It is already tagged: ${existing.joinToString(", ")}. Don't repeat those; reply with nothing if they already cover it."
        val text = ask(apiKey, image, TAG_SYSTEM, hint, 200L, OutputConfig.Effort.LOW)
        return text.split(',', '\n').map { it.trim().trim('"', '.', '-', '*', ' ') }
            .filter { it.isNotEmpty() && it.length <= 40 && existing.none { e -> e.equals(it, ignoreCase = true) } }
            .distinctBy { it.lowercase() }.take(3)
    }

    private suspend fun ask(apiKey: String, image: Bitmap, system: String, hint: String, maxTokens: Long, effort: OutputConfig.Effort): String =
        withContext(Dispatchers.IO) {
            val png = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            val b64 = Base64.encodeToString(png, Base64.NO_WRAP)

            val client = AnthropicOkHttpClient.builder().apiKey(apiKey).build()
            try {
                val params = MessageCreateParams.builder()
                    .model(MODEL)
                    .maxTokens(maxTokens)
                    .system(system)
                    .outputConfig(OutputConfig.builder().effort(effort).build())
                    .addUserMessageOfContentBlockParams(
                        listOf(
                            ContentBlockParam.ofImage(
                                ImageBlockParam.builder()
                                    .source(
                                        Base64ImageSource.builder()
                                            .data(b64)
                                            .mediaType(Base64ImageSource.MediaType.IMAGE_PNG)
                                            .build()
                                    )
                                    .build()
                            ),
                            ContentBlockParam.ofText(TextBlockParam.builder().text(hint).build()),
                        )
                    )
                    // If a safety classifier refuses, let the API retry on its default fallback model.
                    .putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                    .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
                    .build()

                val msg = client.messages().create(params)
                if (msg.stopReason().map { it.asString() }.orElse("") == "refusal") {
                    throw LatexException("Claude declined to read this page.")
                }
                val text = msg.content().mapNotNull { block -> block.text().orElse(null)?.text() }.joinToString("\n").trim()
                if (text.isEmpty() && system == SYSTEM) throw LatexException("No LaTeX came back. Try a larger or clearer selection.")
                text
            } catch (e: UnauthorizedException) {
                throw LatexException("The API key was rejected. Check it in Settings.")
            } catch (e: RateLimitException) {
                throw LatexException("Rate limited by the API. Wait a moment and try again.")
            } catch (e: AnthropicServiceException) {
                throw LatexException("API error (${e.statusCode()}): ${e.message}")
            } catch (e: AnthropicIoException) {
                throw LatexException("Couldn't reach the API. Check your internet connection.")
            } catch (e: IOException) {
                throw LatexException("Couldn't reach the API. Check your internet connection.")
            } finally {
                client.close()
            }
        }

    private fun stripFences(s: String): String {
        val t = s.trim()
        if (!t.startsWith("```")) return t
        return t.lines().drop(1).dropLastWhile { it.trim().startsWith("```") || it.isBlank() }.joinToString("\n").trim()
    }
}
