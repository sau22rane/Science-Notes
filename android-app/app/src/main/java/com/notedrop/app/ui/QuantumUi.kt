package com.notedrop.app.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import com.notedrop.app.editor.GraphDetector
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.notedrop.app.model.*
import com.notedrop.app.render.FigureRenderer
import com.notedrop.app.render.PageRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min

// ---------------------------------------------------------------- figure factories

/** On-page widths of new figures (page units; the page is 1000 wide). */
private const val BLOCH_SHOWN = 360f
private const val PLOT_SHOWN = 560f

fun blochFigure(states: List<BlochVector>, color: Int, source: String, title: String = "") = FigureItem(
    newId(), 0f, 0f, BLOCH_SHOWN, BLOCH_SHOWN * FigureRenderer.BLOCH_H / FigureRenderer.BLOCH_W, FigureKind.BLOCH,
    FigureRenderer.BLOCH_W, FigureRenderer.BLOCH_H, color, bloch = states, source = source, title = title,
)

fun plotFigure(spec: PlotSpec, color: Int): FigureItem {
    val (bw, bh) = if (spec.style == PlotStyle.POLAR) 460f to 460f else FigureRenderer.PLOT_W to FigureRenderer.PLOT_H
    val shown = if (spec.style == PlotStyle.POLAR) 420f else PLOT_SHOWN
    return FigureItem(newId(), 0f, 0f, shown, shown * bh / bw, FigureKind.PLOT, bw, bh, color, plot = spec)
}

fun barsFigure(bars: List<BarSpec>, color: Int, source: String, title: String = ""): FigureItem {
    val (bw, bh) = FigureRenderer.barsSize(bars.size)
    val shown = min(620f, bw * 0.9f)
    return FigureItem(newId(), 0f, 0f, shown, shown * bh / bw, FigureKind.BARS, bw, bh, color, bars = bars, source = source, title = title)
}

fun matrixFigure(spec: MatrixSpec, color: Int): FigureItem {
    val (bw, bh) = FigureRenderer.matrixSize(spec)
    return FigureItem(newId(), 0f, 0f, bw * 0.8f, bh * 0.8f, FigureKind.MATRIX, bw, bh, color, matrix = spec)
}

fun linkFigure(spec: LinkSpec, color: Int): FigureItem {
    val (bw, bh) = FigureRenderer.linkSize(spec.label)
    return FigureItem(newId(), 0f, 0f, bw * 0.85f, bh * 0.85f, FigureKind.LINK, bw, bh, color, link = spec)
}

/** Draws a figure scaled to fit, on white paper. */
@Composable
fun FigurePreview(f: FigureItem?, modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(Color.White).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))) {
        if (f != null) Canvas(Modifier.fillMaxSize().padding(8.dp)) {
            val k = min(size.width / f.w, size.height / f.h)
            drawIntoCanvas { c ->
                val n = c.nativeCanvas
                n.save()
                n.translate((size.width - f.w * k) / 2, (size.height - f.h * k) / 2)
                n.scale(k, k); n.translate(-f.x, -f.y)
                FigureRenderer.draw(n, f, keepColors = false)
                n.restore()
            }
        }
    }
}

/**
 * A figure preview you can draw on with the pen or a finger. Each line drawn is reported in the
 * figure's base units (see [GraphDetector.sketchFromBase]); [ink] is the colour shown while drawing.
 */
@Composable
fun DrawablePreview(f: FigureItem?, ink: Color, modifier: Modifier = Modifier, onLine: (List<Pair<Float, Float>>) -> Unit) {
    var live by remember { mutableStateOf<List<Offset>>(emptyList()) }
    val fig by rememberUpdatedState(f)
    val report by rememberUpdatedState(onLine)
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(Color.White).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))) {
        Canvas(Modifier.fillMaxSize().padding(8.dp).pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val pts = mutableListOf(down.position)
                live = pts.toList()
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) break
                    pts += ch.position; ch.consume()
                    live = pts.toList()
                }
                live = emptyList()
                val cur = fig ?: return@awaitEachGesture
                // Screen -> page units -> the figure's base units.
                val k = min(size.width / cur.w, size.height / cur.h)
                val ox = (size.width - cur.w * k) / 2; val oy = (size.height - cur.h * k) / 2
                report(pts.map { p -> ((p.x - ox) / k) * cur.baseW / cur.w to ((p.y - oy) / k) * cur.baseH / cur.h })
            }
        }) {
            val cur = f
            if (cur != null) {
                val k = min(size.width / cur.w, size.height / cur.h)
                drawIntoCanvas { c ->
                    val n = c.nativeCanvas
                    n.save()
                    n.translate((size.width - cur.w * k) / 2, (size.height - cur.h * k) / 2)
                    n.scale(k, k); n.translate(-cur.x, -cur.y)
                    FigureRenderer.draw(n, cur, keepColors = false)
                    n.restore()
                }
            }
            for (i in 1 until live.size) drawLine(ink, live[i - 1], live[i], strokeWidth = 3.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
        }
    }
}

@Composable
private fun ContentPreview(c: PageContent, w: Float, h: Float, modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(Color.White)) {
        Canvas(Modifier.fillMaxSize().padding(6.dp)) {
            val k = min(size.width / max(w, 1f), size.height / max(h, 1f))
            drawIntoCanvas { cv ->
                val n = cv.nativeCanvas
                n.save(); n.translate((size.width - w * k) / 2, (size.height - h * k) / 2); n.scale(k, k)
                PageRenderer.drawItems(n, c.strokes, c.images, c.texts, c.stickies, File("."), tables = c.tables, figures = c.figures)
                n.restore()
            }
        }
    }
}

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun ErrorText(text: String?) { if (text != null) Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(items: List<Pair<String, String>>, onPick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach { (label, value) -> AssistChip(onClick = { onPick(value) }, label = { Text(label) }) }
    }
}

@Composable
private fun FigureDialogFrame(
    title: String, preview: FigureItem?, error: String?, confirm: String, onConfirm: () -> Unit,
    onDismiss: () -> Unit, onDelete: (() -> Unit)?, previewHeight: Int = 260,
    /** Replaces the plain preview (the graph dialog's drawable one). */
    customPreview: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    content()
                    ErrorText(error)
                }
                if (customPreview != null) customPreview() else FigurePreview(preview, Modifier.width(300.dp).height(previewHeight.dp))
            }
        },
        confirmButton = { Button(onClick = onConfirm, enabled = preview != null) { Text(confirm) } },
        dismissButton = {
            Row {
                if (onDelete != null) TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
        modifier = Modifier.widthIn(min = 720.dp),
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    )
}

// ---------------------------------------------------------------- Bloch sphere

private val BLOCH_PRESETS = listOf("|0⟩" to "|0⟩", "|1⟩" to "|1⟩", "|+⟩" to "|+⟩", "|−⟩" to "|−⟩",
    "|i⟩" to "(|0⟩+i|1⟩)/√2", "|−i⟩" to "(|0⟩−i|1⟩)/√2", "T|+⟩" to "(|0⟩+e^(iπ/4)|1⟩)/√2", "θ, φ" to "π/3, π/4")

/** States as "label = state" lines; the label is optional. */
private fun parseBloch(src: String): Pair<List<BlochVector>?, String?> {
    val lines = src.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return null to "Write a state, e.g. (|0⟩+i|1⟩)/√2"
    if (lines.size > 5) return null to "At most 5 states"
    return try {
        lines.mapIndexed { i, l ->
            val hasLabel = l.contains('=') && !l.substringBefore('=').contains('|') && l.substringBefore('=').length <= 8 &&
                !l.substringBefore('=').trim().let { it == "θ" || it == "theta" || it == "φ" || it == "phi" }
            val label = if (hasLabel) l.substringBefore('=').trim() else if (l.length <= 6) l else ""
            val (th, ph) = QMath.bloch(if (hasLabel) l.substringAfter('=') else l)
            BlochVector(label, th.toFloat(), ph.toFloat(), FigureRenderer.ACCENTS[i % FigureRenderer.ACCENTS.size])
        } to null
    } catch (e: QMath.Error) { null to e.message }
}

@Composable
fun BlochDialog(existing: FigureItem?, color: Int, onDismiss: () -> Unit, onDelete: (() -> Unit)?, onDone: (FigureItem) -> Unit) {
    var src by remember { mutableStateOf(existing?.source ?: "ψ = (|0⟩+i|1⟩)/√2") }
    var title by remember { mutableStateOf(existing?.title ?: "") }
    val (states, error) = remember(src) { parseBloch(src) }
    val preview = states?.let { (existing?.copy(bloch = it, source = src, title = title) ?: blochFigure(it, color, src, title)) }
    FigureDialogFrame("Bloch sphere", preview, error, if (existing == null) "Insert" else "Save",
        { preview?.let(onDone) }, onDismiss, onDelete, previewHeight = 300) {
        OutlinedTextField(src, { src = it }, label = { Text("States, one per line") }, minLines = 3, modifier = Modifier.fillMaxWidth(),
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace))
        Hint("A state like (|0⟩+i|1⟩)/√2 or cos(π/8)|0⟩ + e^(iπ/4) sin(π/8)|1⟩, or angles θ, φ. Start a line with a name and = to label it (ψ = …). Several lines draw several vectors, e.g. before and after a gate.")
        Chips(BLOCH_PRESETS) { p -> src = if (src.isBlank()) p else src.trimEnd() + "\n" + p }
        OutlinedTextField(title, { title = it }, singleLine = true, label = { Text("Caption (optional)") }, modifier = Modifier.fillMaxWidth())
    }
}

// ---------------------------------------------------------------- plots

private fun parseRange(a: String, b: String, what: String): Pair<Float, Float>? {
    if (a.isBlank() && b.isBlank()) return null
    val lo = QMath.real(a.ifBlank { "0" }).toFloat(); val hi = QMath.real(b.ifBlank { "1" }).toFloat()
    if (hi <= lo) throw QMath.Error("$what: the second value must be larger")
    return lo to hi
}

private fun fmtRange(v: Float): String {
    val k = v / PI.toFloat()
    if (v != 0f && kotlin.math.abs(k * 4 - Math.round(k * 4)) < 1e-4f) {
        val q = Math.round(k * 4)
        return when { q % 4 == 0 -> "${q / 4}π"; q % 2 == 0 -> "${q / 2}π/2"; else -> "${q}π/4" }.replace("1π", "π").replace("-", "−")
    }
    return if (v == Math.round(v).toFloat()) Math.round(v).toString() else v.toString()
}

@Composable
fun PlotDialog(existing: FigureItem?, color: Int, onDismiss: () -> Unit, onDelete: (() -> Unit)?, onDone: (FigureItem) -> Unit) {
    val e = existing?.plot
    var style by remember { mutableStateOf(e?.style ?: PlotStyle.AXES) }
    var funcs by remember { mutableStateOf(e?.functions?.joinToString("\n") ?: "sin(x/2)^2") }
    var x0 by remember { mutableStateOf(e?.let { fmtRange(it.xMin) } ?: "0") }
    var x1 by remember { mutableStateOf(e?.let { fmtRange(it.xMax) } ?: "4π") }
    var y0 by remember { mutableStateOf(e?.let { fmtRange(it.yMin) } ?: "") }
    var y1 by remember { mutableStateOf(e?.let { fmtRange(it.yMax) } ?: "") }
    var xl by remember { mutableStateOf(e?.xLabel ?: "t") }
    var yl by remember { mutableStateOf(e?.yLabel ?: "P(1)") }
    var grid by remember { mutableStateOf(e?.grid ?: true) }
    var numbers by remember { mutableStateOf(e?.numbers ?: true) }
    var frame by remember { mutableStateOf(e?.frame ?: true) }
    var sketches by remember { mutableStateOf(e?.sketches ?: emptyList()) }

    val result = remember(style, funcs, x0, x1, y0, y1, xl, yl, grid, numbers, frame, sketches) {
        try {
            val fs = funcs.lines().map { it.trim() }.filter { it.isNotEmpty() }
            fs.forEach { f ->
                if (style == PlotStyle.COMPLEX) QMath.complexPoint(f)
                else { val ex = QMath.parse(f); ex.eval(mapOf("x" to 0.5, "t" to 0.5, "theta" to 0.5, "phi" to 0.5)) }
            }
            val spec = when (style) {
                PlotStyle.COMPLEX -> {
                    val pts = fs.map { QMath.complexPoint(it) }
                    val m = max(1.2, (pts.maxOfOrNull { max(kotlin.math.abs(it.re), kotlin.math.abs(it.im)) } ?: 1.0) * 1.15).toFloat()
                    val xr = parseRange(x0, x1, "Re range") ?: (-m to m); val yr = parseRange(y0, y1, "Im range") ?: (-m to m)
                    PlotSpec(style, xr.first, xr.second, yr.first, yr.second, "Re", "Im", grid, fs)
                }
                PlotStyle.POLAR -> {
                    val ar = parseRange(x0, x1, "θ range") ?: (0f to (2 * PI).toFloat())
                    val rMax = y1.takeIf { it.isNotBlank() }?.let { QMath.real(it).toFloat() } ?: autoMax(fs, ar.first, ar.second)
                    PlotSpec(style, ar.first, ar.second, 0f, rMax, xl, yl, grid, fs)
                }
                PlotStyle.AXES -> {
                    val xr = parseRange(x0, x1, "x range") ?: (0f to (2 * PI).toFloat())
                    val yr = parseRange(y0, y1, "y range") ?: autoRange(fs, xr.first, xr.second)
                    PlotSpec(style, xr.first, xr.second, yr.first, yr.second, xl, yl, grid, fs)
                }
            }.let { if (it.style == PlotStyle.POLAR) it else it.copy(sketches = sketches, numbers = numbers, frame = frame) }
            spec to null
        } catch (ex: QMath.Error) { null to ex.message }
    }
    val preview = result.first?.let { spec -> existing?.copy(plot = spec)?.let { if (it.plot?.style != e?.style) plotFigure(spec, color) else it } ?: plotFigure(spec, color) }
    val nextInk = FigureRenderer.ACCENTS[(funcs.lines().count { it.isNotBlank() } + sketches.size) % FigureRenderer.ACCENTS.size]
    val drawable: (@Composable () -> Unit)? = if (style == PlotStyle.POLAR) null else ({
        DrawablePreview(preview, Color(nextInk), Modifier.width(380.dp).height(300.dp)) { pts ->
            val f = preview ?: return@DrawablePreview
            val spec = f.plot ?: return@DrawablePreview
            GraphDetector.sketchFromBase(spec, f.baseW, f.baseH, pts, nextInk)?.let { sketches = sketches + it }
        }
    })
    FigureDialogFrame(if (existing == null) "Graph" else "Edit graph", preview, result.second, if (existing == null) "Insert" else "Save",
        { preview?.let(onDone) }, onDismiss, onDelete, customPreview = drawable) {
        if (style != PlotStyle.POLAR) Hint("Draw on the graph on the right with the pen or a finger: each line becomes a smooth curve on these axes, no equation needed.")
        SingleChoiceSegmentedButtonRow {
            listOf(PlotStyle.AXES to "Graph", PlotStyle.POLAR to "Polar", PlotStyle.COMPLEX to "Complex plane").forEachIndexed { i, (s, l) ->
                SegmentedButton(style == s, {
                    style = s
                    when (s) {
                        PlotStyle.COMPLEX -> { funcs = "1/√2\ne^(iπ/4)/√2\ni/2"; x0 = ""; x1 = ""; y0 = ""; y1 = "" }
                        PlotStyle.POLAR -> { funcs = "cos(x)^2"; x0 = "0"; x1 = "2π"; y0 = ""; y1 = "" }
                        PlotStyle.AXES -> { funcs = "sin(x/2)^2"; x0 = "0"; x1 = "4π"; y0 = ""; y1 = "" }
                    }
                }, SegmentedButtonDefaults.itemShape(i, 3)) { Text(l) }
            }
        }
        OutlinedTextField(funcs, { funcs = it }, minLines = 2, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (style == PlotStyle.COMPLEX) "Complex numbers, one per line" else if (style == PlotStyle.POLAR) "r(x), one curve per line" else "f(x), one curve per line") },
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace))
        Hint(when (style) {
            PlotStyle.COMPLEX -> "Each number is drawn as an arrow from 0, with the unit circle: amplitudes and phases, e.g. e^(iπ/3)/√2."
            PlotStyle.POLAR -> "The angle is x (0 to 2π by default)."
            PlotStyle.AXES -> "Use x as the variable: sin(x/2)^2, e^(-x/4) cos(x), abs(cos(x))^2. π, √, i, sqrt, exp, ln work. Leave the y range empty to fit the curves. No equation? Leave it empty (Blank) and draw the curves on the graph with the pen, then lasso them with it and tap To graph."
        })
        if (style == PlotStyle.AXES) Chips(listOf("Blank" to "", "Rabi" to "sin(x/2)^2", "Ramsey" to "cos(x/2)^2", "Decay" to "e^(-x/4)", "Damped" to "e^(-x/6)cos(x)")) {
            funcs = it
            if (it.isEmpty()) { numbers = false; grid = false; frame = false; xl = "x"; yl = "y"; y0 = "-1"; y1 = "1"; x0 = "-1"; x1 = "1" }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val xn = when (style) { PlotStyle.COMPLEX -> "Re"; PlotStyle.POLAR -> "θ"; else -> "x" }
            OutlinedTextField(x0, { x0 = it }, singleLine = true, label = { Text("$xn from") }, modifier = Modifier.weight(1f))
            OutlinedTextField(x1, { x1 = it }, singleLine = true, label = { Text("to") }, modifier = Modifier.weight(1f))
            if (style != PlotStyle.POLAR) OutlinedTextField(y0, { y0 = it }, singleLine = true, label = { Text(if (style == PlotStyle.COMPLEX) "Im from" else "y from") }, modifier = Modifier.weight(1f))
            OutlinedTextField(y1, { y1 = it }, singleLine = true, label = { Text(if (style == PlotStyle.POLAR) "r max" else "to") }, modifier = Modifier.weight(1f))
        }
        if (style == PlotStyle.AXES) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(xl, { xl = it }, singleLine = true, label = { Text("x label") }, modifier = Modifier.weight(1f))
            OutlinedTextField(yl, { yl = it }, singleLine = true, label = { Text("y label") }, modifier = Modifier.weight(1f))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(grid, { grid = it }); Spacer(Modifier.width(10.dp)); Text("Grid")
            if (style != PlotStyle.POLAR) {
                Spacer(Modifier.width(20.dp)); Switch(numbers, { numbers = it }); Spacer(Modifier.width(10.dp)); Text("Numbers")
                Spacer(Modifier.width(20.dp)); Switch(frame, { frame = it }); Spacer(Modifier.width(10.dp)); Text("Frame")
            }
        }
        if (sketches.isNotEmpty()) Row {
            TextButton({ sketches = sketches.dropLast(1) }) { Text("Undo last curve") }
            TextButton({ sketches = emptyList() }) { Text("Remove all ${sketches.size} drawn curve${if (sketches.size == 1) "" else "s"}") }
        }
    }
}

private fun samples(fs: List<String>, a: Float, b: Float): List<Double> {
    val out = ArrayList<Double>()
    fs.forEach { f ->
        val ex = QMath.parse(f)
        for (i in 0..200) {
            val x = a + (b - a) * i / 200.0
            val y = ex.real(mapOf("x" to x, "t" to x, "theta" to x, "phi" to x))
            if (!y.isNaN() && !y.isInfinite()) out += y
        }
    }
    return out
}

private fun autoRange(fs: List<String>, a: Float, b: Float): Pair<Float, Float> {
    val ys = samples(fs, a, b)
    if (ys.isEmpty()) return -1f to 1f
    var lo = ys.min().toFloat(); var hi = ys.max().toFloat()
    if (hi - lo < 1e-6f) { lo -= 1f; hi += 1f }
    val pad = (hi - lo) * 0.08f
    return (if (lo >= 0f && lo < (hi - lo) * 0.3f) 0f else lo - pad) to hi + pad
}

private fun autoMax(fs: List<String>, a: Float, b: Float): Float =
    (samples(fs, a, b).maxOfOrNull { kotlin.math.abs(it) }?.toFloat() ?: 1f).let { if (it <= 0f) 1f else it * 1.05f }

// ---------------------------------------------------------------- measurement bars

@Composable
fun BarsDialog(existing: FigureItem?, color: Int, onDismiss: () -> Unit, onDelete: (() -> Unit)?, onDone: (FigureItem) -> Unit) {
    var src by remember { mutableStateOf(existing?.source ?: "(|00⟩+|11⟩)/√2") }
    var title by remember { mutableStateOf(existing?.title ?: "") }
    val (bars, error) = remember(src) {
        try { QMath.probabilities(src).map { BarSpec(it.first, it.second.toFloat()) }.let { if (it.size > 16) throw QMath.Error("At most 16 bars") else it } to null }
        catch (e: QMath.Error) { null to e.message }
    }
    val preview = bars?.let { barsFigure(it, color, src, title) }
    FigureDialogFrame("Measurement probabilities", preview, error, if (existing == null) "Insert" else "Save",
        { preview?.let { onDone(if (existing != null) it.copy(id = existing.id) else it) } }, onDismiss, onDelete) {
        OutlinedTextField(src, { src = it }, minLines = 2, modifier = Modifier.fillMaxWidth(), label = { Text("State or counts") },
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace))
        Hint("A state gives |amplitude|² for every basis state: (|00⟩+|11⟩)/√2, |+⟩|0⟩, (|000⟩+|111⟩)/√2. Or counts from a run, which are normalised: 00: 498, 11: 526.")
        Chips(listOf("Bell" to "(|00⟩+|11⟩)/√2", "GHZ" to "(|000⟩+|111⟩)/√2", "|+⟩|+⟩" to "|++⟩", "Counts" to "00: 498, 01: 12, 10: 9, 11: 505")) { src = it }
        OutlinedTextField(title, { title = it }, singleLine = true, label = { Text("Caption (optional)") }, modifier = Modifier.fillMaxWidth())
    }
}

// ---------------------------------------------------------------- matrices

@Composable
fun MatrixDialog(existing: FigureItem?, color: Int, onDismiss: () -> Unit, onDelete: (() -> Unit)?, onDone: (FigureItem) -> Unit) {
    val m = existing?.matrix
    var prefix by remember { mutableStateOf(m?.prefix ?: "") }
    var entries by remember { mutableStateOf(m?.rows?.joinToString("\n") { it.joinToString(", ") } ?: "1, 0\n0, 1") }
    var suffix by remember { mutableStateOf(m?.suffix ?: "") }
    val rows = entries.lines().map { r -> r.split(',').map { it.trim() } }.filter { r -> r.any { it.isNotEmpty() } }
    val error = if (rows.isEmpty()) "Type the entries" else if (rows.size > 8 || rows.any { it.size > 8 }) "At most 8 × 8" else null
    val preview = if (error == null) MatrixSpec(prefix.trim(), rows, suffix.trim()).let { spec ->
        val f = matrixFigure(spec, color); if (existing != null) f.copy(id = existing.id, x = existing.x, y = existing.y) else f
    } else null
    FigureDialogFrame("Matrix", preview, error, if (existing == null) "Insert" else "Save", { preview?.let(onDone) }, onDismiss, onDelete, previewHeight = 200) {
        OutlinedTextField(prefix, { prefix = it }, singleLine = true, label = { Text("Before (e.g. H = 1/√2)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(entries, { entries = it }, minLines = 2, label = { Text("Entries: a row per line, commas between; e^(iπ/4) is a superscript") }, modifier = Modifier.fillMaxWidth(),
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace))
        OutlinedTextField(suffix, { suffix = it }, singleLine = true, label = { Text("After (optional)") }, modifier = Modifier.fillMaxWidth())
    }
}

// ---------------------------------------------------------------- page links

private data class PageChoice(val index: Int, val id: String, val label: String)

@Composable
fun LinkDialog(current: Note, existing: FigureItem?, color: Int, onDismiss: () -> Unit, onDelete: (() -> Unit)?, onDone: (FigureItem) -> Unit) {
    val index by NoteStore.index.collectAsState()
    var noteId by remember { mutableStateOf(existing?.link?.noteId ?: current.id) }
    var pageId by remember { mutableStateOf(existing?.link?.pageId) }
    var label by remember { mutableStateOf(existing?.link?.label ?: "") }
    var labelEdited by remember { mutableStateOf(existing != null) }
    // Link to a NoteDrop page, or to a note in the Obsidian vault.
    var toObsidian by remember { mutableStateOf(existing?.link?.vaultPath != null) }
    var vaultPath by remember { mutableStateOf(existing?.link?.vaultPath) }
    var query by remember { mutableStateOf("") }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val mdNotes by produceState<List<String>?>(null, toObsidian) {
        if (toObsidian) value = withContext(Dispatchers.IO) { runCatching { com.notedrop.app.sync.Vault.markdownNotes(ctx) }.getOrDefault(emptyList()) }
    }
    val target by produceState<Note?>(null, noteId) {
        value = if (noteId == current.id) current else withContext(Dispatchers.IO) { runCatching { NoteStore.load(noteId) }.getOrNull() }
    }
    val pages = remember(target) {
        val t = target ?: return@remember emptyList()
        var ch: String? = null
        val subs = subtopics(t)
        t.pages.mapIndexed { i, p ->
            p.chapterTitle()?.let { ch = it }
            val bits = listOfNotNull(ch, subs[i]) + p.tags().take(2)
            PageChoice(i, p.id, "Page ${i + 1}" + if (bits.isNotEmpty()) " · " + bits.joinToString(" · ") else "")
        }
    }
    fun autoLabel(pc: PageChoice?): String {
        val t = target ?: return ""
        pc ?: return ""
        val p = t.pages[pc.index]
        val name = p.tags().firstOrNull() ?: subtopics(t)[pc.index] ?: (0..pc.index).lastOrNull { t.pages[it].chapterTitle() != null }?.let { t.pages[it].chapterTitle() }
        val where = if (t.id == current.id) "p.${pc.index + 1}" else "${t.title.take(24)} p.${pc.index + 1}"
        return if (name != null) "$name · $where" else where
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (existing == null) "Link to…" else "Edit link", Modifier.weight(1f))
                SingleChoiceSegmentedButtonRow {
                    SegmentedButton(!toObsidian, { toObsidian = false; if (!labelEdited) label = "" }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Science Notes page") }
                    SegmentedButton(toObsidian, { toObsidian = true; if (!labelEdited) label = vaultPath?.substringAfterLast('/')?.removeSuffix(".md") ?: "" }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Obsidian note") }
                }
            }
        },
        text = {
            if (toObsidian) Column(Modifier.height(420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search your vault's notes") }, modifier = Modifier.fillMaxWidth())
                val list = mdNotes
                when {
                    list == null -> CircularProgressIndicator(Modifier.padding(16.dp))
                    list.isEmpty() -> Hint("No Markdown notes found. Choose the vault folder in Settings → Sync with Mac.")
                    else -> LazyColumn(Modifier.weight(1f)) {
                        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
                        items(list.filter { p -> words.all { p.lowercase().contains(it) } }, key = { it }) { p ->
                            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(if (p == vaultPath) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                .clickable { vaultPath = p; if (!labelEdited) label = p.substringAfterLast('/').removeSuffix(".md") }.padding(10.dp)) {
                                Text(p.substringAfterLast('/').removeSuffix(".md"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = if (p == vaultPath) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                if (p.contains('/')) Text(p.substringBeforeLast('/'), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                OutlinedTextField(label, { label = it; labelEdited = true }, singleLine = true, label = { Text("Link text") }, modifier = Modifier.fillMaxWidth())
                Hint("Tap the link with a finger to open the note in Obsidian. The link also appears in this notebook's Markdown note in the vault.")
            } else
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.height(420.dp)) {
                LazyColumn(Modifier.weight(1f)) {
                    items(index.notes.sortedByDescending { it.modified }, key = { it.id }) { n ->
                        Text(n.title + if (n.id == current.id) "  (this note)" else "", maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontWeight = if (n.id == noteId) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (n.id == noteId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(if (n.id == noteId) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                .clickable { noteId = n.id; pageId = null; if (!labelEdited) label = "" }.padding(10.dp))
                    }
                }
                Column(Modifier.weight(1.3f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyColumn(Modifier.weight(1f)) {
                        items(pages, key = { it.id }) { pc ->
                            Text(pc.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = if (pc.id == pageId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                    .background(if (pc.id == pageId) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                    .clickable { pageId = pc.id; if (!labelEdited) label = autoLabel(pc) }.padding(10.dp))
                        }
                    }
                    OutlinedTextField(label, { label = it; labelEdited = true }, singleLine = true, label = { Text("Link text") }, modifier = Modifier.fillMaxWidth())
                    Hint("Tap the link with a finger to jump there. Back returns to the library.")
                }
            }
        },
        confirmButton = {
            Button(enabled = label.isNotBlank() && (if (toObsidian) vaultPath != null else pageId != null), onClick = {
                val spec = if (toObsidian) LinkSpec("", "", label.trim(), vaultPath = vaultPath) else LinkSpec(noteId, pageId!!, label.trim())
                val f = linkFigure(spec, color)
                onDone(if (existing != null) f.copy(id = existing.id, x = existing.x, y = existing.y) else f)
            }) { Text(if (existing == null) "Insert link" else "Save") }
        },
        dismissButton = {
            Row {
                if (onDelete != null) TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
        modifier = Modifier.widthIn(min = 760.dp),
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    )
}

// ---------------------------------------------------------------- circuits

@Composable
fun CircuitDialog(
    figure: FigureItem, hasKey: Boolean, toCode: suspend () -> String,
    onDismiss: () -> Unit, onDelete: () -> Unit,
) {
    var code by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(busy) {
        if (!busy) return@LaunchedEffect
        runCatching { toCode() }.onSuccess { code = it }.onFailure { error = it.message ?: "Couldn't get the code" }
        busy = false
    }
    val cs = figure.circuit
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Circuit") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                FigurePreview(figure, Modifier.fillMaxWidth().height(200.dp))
                Hint("${cs?.wires?.size ?: 0} wire(s), ${cs?.gates?.size ?: 0} gate(s). Erase handwriting in a gate with the eraser; move or resize the circuit with the lasso. Undo right after converting brings your drawing back.")
                if (code == null) OutlinedButton(enabled = hasKey && !busy, onClick = { error = null; busy = true }) {
                    if (busy) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
                    Text(if (hasKey) "Get quantikz LaTeX and Qiskit code (Claude)" else "Add an Anthropic API key in Settings for code export")
                }
                ErrorText(error)
                code?.let { c ->
                    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                        Text(c, Modifier.padding(10.dp), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(c)) }) {
                        Icon(Icons.Outlined.ContentCopy, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Copy")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        dismissButton = {
            TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        },
        modifier = Modifier.widthIn(min = 640.dp),
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    )
}

// ---------------------------------------------------------------- formula & gate sheet

class SheetEntry(val name: String, val group: String, val content: PageContent, val w: Float, val h: Float, val snippetId: Long? = null)

private fun textEntry(name: String, group: String, text: String, color: Int): SheetEntry {
    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 30f }
    val w = p.measureText(text) + 20f
    return SheetEntry(name, group, PageContent(emptyList(), emptyList(), listOf(TextItem(newId(), 0f, 0f, w, text, 30f, color, headline = false)), emptyList()), w, 44f)
}

private fun matrixEntry(name: String, prefix: String, rows: List<List<String>>, color: Int): SheetEntry {
    val f = matrixFigure(MatrixSpec(prefix, rows), color).copy(x = 0f, y = 0f)
    return SheetEntry(name, "Gates", PageContent(emptyList(), emptyList(), emptyList(), emptyList(), figures = listOf(f)), f.w, f.h)
}

fun builtInSheet(color: Int): List<SheetEntry> = listOf(
    matrixEntry("Pauli X", "X =", listOf(listOf("0", "1"), listOf("1", "0")), color),
    matrixEntry("Pauli Y", "Y =", listOf(listOf("0", "−i"), listOf("i", "0")), color),
    matrixEntry("Pauli Z", "Z =", listOf(listOf("1", "0"), listOf("0", "−1")), color),
    matrixEntry("Hadamard", "H = 1/√2", listOf(listOf("1", "1"), listOf("1", "−1")), color),
    matrixEntry("Phase S", "S =", listOf(listOf("1", "0"), listOf("0", "i")), color),
    matrixEntry("T gate", "T =", listOf(listOf("1", "0"), listOf("0", "e^(iπ/4)")), color),
    matrixEntry("Rx(θ)", "Rx(θ) =", listOf(listOf("cos θ/2", "−i sin θ/2"), listOf("−i sin θ/2", "cos θ/2")), color),
    matrixEntry("Rz(θ)", "Rz(θ) =", listOf(listOf("e^(−iθ/2)", "0"), listOf("0", "e^(iθ/2)")), color),
    matrixEntry("CNOT", "CNOT =", listOf(listOf("1", "0", "0", "0"), listOf("0", "1", "0", "0"), listOf("0", "0", "0", "1"), listOf("0", "0", "1", "0")), color),
    matrixEntry("CZ", "CZ =", listOf(listOf("1", "0", "0", "0"), listOf("0", "1", "0", "0"), listOf("0", "0", "1", "0"), listOf("0", "0", "0", "−1")), color),
    matrixEntry("SWAP", "SWAP =", listOf(listOf("1", "0", "0", "0"), listOf("0", "0", "1", "0"), listOf("0", "1", "0", "0"), listOf("0", "0", "0", "1")), color),
    textEntry("|±⟩", "States", "|±⟩ = (|0⟩ ± |1⟩)/√2", color),
    textEntry("|±i⟩", "States", "|±i⟩ = (|0⟩ ± i|1⟩)/√2", color),
    textEntry("Bloch state", "States", "|ψ⟩ = cos(θ/2)|0⟩ + eⁱᵠ sin(θ/2)|1⟩", color),
    textEntry("Φ⁺", "States", "|Φ⁺⟩ = (|00⟩ + |11⟩)/√2", color),
    textEntry("Φ⁻", "States", "|Φ⁻⟩ = (|00⟩ − |11⟩)/√2", color),
    textEntry("Ψ⁺", "States", "|Ψ⁺⟩ = (|01⟩ + |10⟩)/√2", color),
    textEntry("Ψ⁻", "States", "|Ψ⁻⟩ = (|01⟩ − |10⟩)/√2", color),
    textEntry("GHZ", "States", "|GHZ⟩ = (|000⟩ + |111⟩)/√2", color),
    textEntry("Density matrix", "Rules", "ρ = Σᵢ pᵢ |ψᵢ⟩⟨ψᵢ|,  Tr ρ = 1", color),
    textEntry("Born rule", "Rules", "P(m) = ⟨ψ|Mₘ†Mₘ|ψ⟩", color),
    textEntry("Unitary", "Rules", "U†U = UU† = 𝟙", color),
    textEntry("Pauli algebra", "Rules", "σⱼσₖ = δⱼₖ𝟙 + i εⱼₖₗ σₗ", color),
    textEntry("Rotation", "Rules", "R_n(θ) = e^(−iθ n·σ/2) = cos(θ/2)𝟙 − i sin(θ/2) n·σ", color),
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FormulaSheet(color: Int, canSave: Boolean, onSaveSelection: () -> Unit, onPick: (SheetEntry) -> Unit, onDismiss: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    val mine = remember(tick) {
        Snippets.all().map { SheetEntry(it.name, "Mine", it.content(), it.w, it.h, it.id) }
    }
    val builtIn = remember(color) { builtInSheet(color) }
    var deleting by remember { mutableStateOf<SheetEntry?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Formula & gate sheet", Modifier.weight(1f))
                if (canSave) TextButton(onClick = onSaveSelection) { Text("Save selection to sheet") }
            }
        },
        text = {
            LazyVerticalGrid(GridCells.Adaptive(190.dp), Modifier.height(520.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val groups = (if (mine.isEmpty()) emptyList() else listOf("Mine")) + listOf("Gates", "States", "Rules")
                groups.forEach { g ->
                    item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                        Text(g.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                    }
                    items((mine + builtIn).filter { it.group == g }) { e ->
                        Column(
                            Modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .combinedClickable(onClick = { onPick(e) }, onLongClick = { if (e.snippetId != null) deleting = e }).padding(8.dp),
                        ) {
                            ContentPreview(e.content, e.w, e.h, Modifier.fillMaxWidth().height(76.dp))
                            Text(e.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
                if (mine.isEmpty()) item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                    Hint("Add your own: circle something with the lasso, open this sheet and tap Save selection to sheet. Long-press one of yours to remove it.")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        modifier = Modifier.widthIn(min = 760.dp),
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    )
    deleting?.let { e ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Remove “${e.name}” from the sheet?") },
            confirmButton = { TextButton(onClick = { e.snippetId?.let(Snippets::remove); deleting = null; tick++ }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } })
    }
}

// ---------------------------------------------------------------- symbol palette

val SYMBOLS = listOf(
    "|ψ⟩", "⟨ψ|", "⟨ψ|φ⟩", "|0⟩", "|1⟩", "|+⟩", "|−⟩", "⟨", "⟩", "|", "⊗", "⊕", "†", "𝟙",
    "ψ", "φ", "θ", "ℏ", "α", "β", "γ", "δ", "ε", "λ", "μ", "ν", "ρ", "σ", "τ", "ω", "Ω", "Δ", "π",
    "∑", "∏", "∫", "√", "∂", "∇", "∞", "±", "≈", "≠", "≤", "≥", "≡", "∝", "→", "↦", "⇒", "⇔", "∈", "⊂", "∀", "∃", "·", "×",
)

/** A floating palette: tap a symbol, then tap the page with the pen to place it. */
@Composable
fun SymbolPalette(armed: String?, onPick: (String?) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.width(330.dp).shadow(10.dp, RoundedCornerShape(18.dp)), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (armed != null) "Tap the page to place $armed" else "Pick a symbol", Modifier.weight(1f).padding(start = 6.dp),
                    style = MaterialTheme.typography.labelLarge, color = if (armed != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                IconButton(onClick = onClose, Modifier.size(32.dp)) { Icon(Icons.Outlined.Close, "Close", Modifier.size(18.dp)) }
            }
            LazyVerticalGrid(GridCells.Fixed(7), Modifier.heightIn(max = 300.dp)) {
                items(SYMBOLS) { s ->
                    Box(
                        Modifier.padding(2.dp).height(40.dp).clip(RoundedCornerShape(8.dp))
                            .background(if (s == armed) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .clickable { onPick(if (s == armed) null else s) },
                        contentAlignment = Alignment.Center,
                    ) { Text(s, fontSize = if (s.length > 2) 13.sp else 19.sp, maxLines = 1) }
                }
            }
        }
    }
}
