package com.notedrop.app.ui

import com.notedrop.app.model.Stroke
import com.notedrop.app.model.newId

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import com.notedrop.app.latex.HwRecognizer
import com.notedrop.app.latex.LatexClient
import com.notedrop.app.model.Ink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.notedrop.app.sync.Prefs

/** [strokes] are the ink that was converted, kept with the result as training data ([key] names the pair). */
data class LatexRequest(val pageIndex: Int, val image: Bitmap, val whole: Boolean,
                        val strokes: List<Stroke> = emptyList(), val key: Long = newId())

private sealed interface LatexState {
    data object NeedKey : LatexState
    data object Working : LatexState
    /** [model] says who read it: the on-device model or Claude. */
    data class Done(val tex: String, val model: String, val onDevice: Boolean, val lines: List<HwRecognizer.Line>? = null) : LatexState
    data class Failed(val message: String, val onDevice: Boolean = false) : LatexState
}

@Composable
fun LatexDialog(
    request: LatexRequest,
    prefs: Prefs,
    onDismiss: () -> Unit,
    onSaveToNote: (String) -> Unit,
    /** [lines]: where each handwritten line sat, when the on-device reader made the text (else null). */
    onInsertAsText: (tex: String, lines: List<HwRecognizer.Line>?) -> Unit,
    /** Called with the reader's LaTeX, the LaTeX you kept and the reader's name, when you accept a conversion. */
    onAccepted: (first: String, kept: String, model: String) -> Unit = { _, _, _ -> },
) {
    val ctx = LocalContext.current
    // The on-device model reads the ink; Claude is one tap away.
    val hasInk = remember(request) { request.strokes.any { it.ink != Ink.HIGHLIGHTER && it.pointCount > 0 } }
    // Claude (paid, uses API credit) only ever runs when you tap Ask Claude.
    var useClaude by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf<LatexState>(
        if (hasInk) LatexState.Working
        else LatexState.Failed("No handwriting here: the on-device model reads pen strokes only (typed text, images and PDF pages aren't ink). " +
            "Ask Claude can read it from the picture, using your API credit.", onDevice = true)) }
    var keyInput by remember { mutableStateOf("") }
    var edited by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt, state is LatexState.Working) {
        if (state !is LatexState.Working) return@LaunchedEffect
        if (!useClaude) {
            state = try {
                val lines = withContext(Dispatchers.Default) { HwRecognizer.readLines(ctx, request.strokes) }
                LatexState.Done(lines.joinToString("\n\n") { it.tex }, HwRecognizer.name(ctx), onDevice = true, lines = lines).also { edited = it.tex }
            } catch (e: Throwable) {
                LatexState.Failed("The on-device reader failed: ${e.message ?: e.javaClass.simpleName}", onDevice = true)
            }
            return@LaunchedEffect
        }
        state = try {
            val hint = if (request.whole) "Transcribe this whole page of handwritten notes into LaTeX."
                       else "Transcribe this handwriting into LaTeX."
            LatexState.Done(LatexClient.convert(prefs.apiKey, request.image, hint), LatexClient.MODEL, onDevice = false).also { edited = it.tex }
        } catch (e: LatexClient.LatexException) {
            LatexState.Failed(e.message ?: "Conversion failed.")
        } catch (e: Exception) {
            LatexState.Failed("Conversion failed: ${e.message}")
        }
    }

    val askClaude: () -> Unit = { useClaude = true; saved = false; state = if (prefs.apiKey.isBlank()) LatexState.NeedKey else LatexState.Working; attempt++ }

    AlertDialog(
        onDismissRequest = { if (state !is LatexState.Working) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.85f).fillMaxHeight(0.85f),
        title = { Text(if (request.whole) "Page → LaTeX" else "Selection → LaTeX") },
        text = {
            when (val s = state) {
                LatexState.NeedKey -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Handwriting → LaTeX uses Claude through your own Anthropic API key. " +
                        "Paste it once; it's stored only on this tablet. You can change it later in Settings.")
                    OutlinedTextField(keyInput, { keyInput = it }, label = { Text("Anthropic API key") },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                }
                LatexState.Working -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text(if (useClaude) "Claude is reading your handwriting…" else "Reading your handwriting on this tablet…")
                }
                is LatexState.Failed -> Text(s.message, color = MaterialTheme.colorScheme.error)
                is LatexState.Done -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Text("Your handwriting", style = MaterialTheme.typography.labelLarge)
                        Image(request.image.asImageBitmap(), null, Modifier.fillMaxWidth().weight(1f), contentScale = ContentScale.Fit)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (s.onDevice) "Preview · read on this tablet, line by line" else "Preview · read by Claude",
                            style = MaterialTheme.typography.labelLarge)
                        KatexPreview(edited, Modifier.fillMaxWidth().weight(1f))
                        Text("LaTeX (editable)", style = MaterialTheme.typography.labelLarge)
                        OutlinedTextField(
                            edited, { edited = it; saved = false },
                            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (state) {
                LatexState.NeedKey -> TextButton(
                    { prefs.apiKey = keyInput; state = LatexState.Working; attempt++ },
                    enabled = keyInput.isNotBlank(),
                ) { Text("Convert") }
                is LatexState.Failed -> Row {
                    if ((state as LatexState.Failed).onDevice) TextButton(askClaude) { Text("Ask Claude") }
                    TextButton({ state = if (useClaude && prefs.apiKey.isBlank()) LatexState.NeedKey else LatexState.Working; attempt++ }) { Text("Try again") }
                }
                is LatexState.Done -> Row {
                    if ((state as LatexState.Done).onDevice) TextButton(askClaude) { Text("Ask Claude") }
                    TextButton({ copy(ctx, edited) }) { Text("Copy") }
                    TextButton({ (state as? LatexState.Done)?.let { onAccepted(it.tex, edited, it.model) }; onInsertAsText(edited, (state as? LatexState.Done)?.lines); onDismiss() }) {
                        Text(if (request.whole) "Insert as text" else "Replace handwriting")
                    }
                    TextButton({ (state as? LatexState.Done)?.let { onAccepted(it.tex, edited, it.model) }; onSaveToNote(edited); saved = true }, enabled = !saved) {
                        Text(if (saved) "Saved to .tex ✓" else "Save to note's .tex")
                    }
                }
                LatexState.Working -> {}
            }
        },
        dismissButton = { if (state !is LatexState.Working) TextButton(onDismiss) { Text("Close") } },
    )
}

private fun copy(ctx: Context, text: String) {
    (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText("LaTeX", text))
}

/** Renders the math with KaTeX (loaded from a CDN, so the preview needs internet). */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun KatexPreview(tex: String, modifier: Modifier) {
    val html = remember(tex) { katexHtml(tex) }
    AndroidView(
        factory = { c -> WebView(c).apply { settings.javaScriptEnabled = true } },
        update = { it.loadDataWithBaseURL("https://cdn.jsdelivr.net/", html, "text/html", "utf-8", null) },
        modifier = modifier,
    )
}

private fun katexHtml(tex: String): String {
    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    // KaTeX renders math only, so turn the few text-mode commands we ask for into HTML first.
    val body = esc(tex)
        .replace(Regex("\\\\subsection\\*?\\{([^}]*)\\}")) { "<h3>${it.groupValues[1]}</h3>" }
        .replace(Regex("\\\\section\\*?\\{([^}]*)\\}")) { "<h2>${it.groupValues[1]}</h2>" }
        .replace(Regex("\\\\textbf\\{([^}]*)\\}")) { "<b>${it.groupValues[1]}</b>" }
        .replace(Regex("\\\\emph\\{([^}]*)\\}")) { "<i>${it.groupValues[1]}</i>" }
        .replace(Regex("\\\\begin\\{(itemize|enumerate)\\}|\\\\end\\{(itemize|enumerate)\\}"), "")
        .replace("\\item", "<br>•")
        .replace("\n\n", "<p>")
    return """
        <!doctype html><html><head><meta name="viewport" content="width=device-width">
        <link rel="stylesheet" href="https://cdn.jsdelivr.net/npm/katex@0.16.11/dist/katex.min.css">
        <script src="https://cdn.jsdelivr.net/npm/katex@0.16.11/dist/katex.min.js"></script>
        <script src="https://cdn.jsdelivr.net/npm/katex@0.16.11/dist/contrib/auto-render.min.js"></script>
        <style>body{font-family:serif;font-size:17px;padding:8px;line-height:1.5}</style></head>
        <body>$body
        <script>
          renderMathInElement(document.body, {
            delimiters: [
              {left: '$$', right: '$$', display: true}, {left: '\\[', right: '\\]', display: true},
              {left: '\\begin{align*}', right: '\\end{align*}', display: true},
              {left: '\\begin{align}', right: '\\end{align}', display: true},
              {left: '\\begin{equation*}', right: '\\end{equation*}', display: true},
              {left: '\\begin{equation}', right: '\\end{equation}', display: true},
              {left: '$', right: '$', display: false}, {left: '\\(', right: '\\)', display: false}
            ],
            macros: {'\\ket': '\\left|#1\\right\\rangle', '\\bra': '\\left\\langle#1\\right|',
                     '\\braket': '\\left\\langle#1\\middle|#2\\right\\rangle'},
            throwOnError: false
          });
        </script></body></html>
    """.trimIndent()
}
