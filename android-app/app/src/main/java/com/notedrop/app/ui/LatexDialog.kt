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
import com.notedrop.app.latex.LatexClient
import com.notedrop.app.sync.Prefs

/** [strokes] are the ink that was converted, kept with the result as training data ([key] names the pair). */
data class LatexRequest(val pageIndex: Int, val image: Bitmap, val whole: Boolean,
                        val strokes: List<Stroke> = emptyList(), val key: Long = newId())

private sealed interface LatexState {
    data object NeedKey : LatexState
    data object Working : LatexState
    data class Done(val tex: String) : LatexState
    data class Failed(val message: String) : LatexState
}

@Composable
fun LatexDialog(
    request: LatexRequest,
    prefs: Prefs,
    onDismiss: () -> Unit,
    onSaveToNote: (String) -> Unit,
    onInsertAsText: (String) -> Unit,
    /** Called with Claude's LaTeX and the LaTeX you kept, when you accept a conversion. */
    onAccepted: (claude: String, kept: String) -> Unit = { _, _ -> },
) {
    val ctx = LocalContext.current
    var state by remember { mutableStateOf<LatexState>(if (prefs.apiKey.isBlank()) LatexState.NeedKey else LatexState.Working) }
    var keyInput by remember { mutableStateOf("") }
    var edited by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt, state is LatexState.Working) {
        if (state !is LatexState.Working) return@LaunchedEffect
        state = try {
            val hint = if (request.whole) "Transcribe this whole page of handwritten notes into LaTeX."
                       else "Transcribe this handwriting into LaTeX."
            LatexState.Done(LatexClient.convert(prefs.apiKey, request.image, hint)).also { edited = it.tex }
        } catch (e: LatexClient.LatexException) {
            LatexState.Failed(e.message ?: "Conversion failed.")
        } catch (e: Exception) {
            LatexState.Failed("Conversion failed: ${e.message}")
        }
    }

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
                    Text("Reading your handwriting…")
                }
                is LatexState.Failed -> Text(s.message, color = MaterialTheme.colorScheme.error)
                is LatexState.Done -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Text("Your handwriting", style = MaterialTheme.typography.labelLarge)
                        Image(request.image.asImageBitmap(), null, Modifier.fillMaxWidth().weight(1f), contentScale = ContentScale.Fit)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Preview", style = MaterialTheme.typography.labelLarge)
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
                is LatexState.Failed -> TextButton({ state = if (prefs.apiKey.isBlank()) LatexState.NeedKey else LatexState.Working; attempt++ }) { Text("Try again") }
                is LatexState.Done -> Row {
                    TextButton({ copy(ctx, edited) }) { Text("Copy") }
                    TextButton({ (state as? LatexState.Done)?.let { onAccepted(it.tex, edited) }; onInsertAsText(edited); onDismiss() }) { Text("Insert as text") }
                    TextButton({ (state as? LatexState.Done)?.let { onAccepted(it.tex, edited) }; onSaveToNote(edited); saved = true }, enabled = !saved) {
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
