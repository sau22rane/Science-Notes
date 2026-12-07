package com.notedrop.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The pen's colour section, after Samsung Notes: presets, recently used colours, then a
 * Swatches tab (greys and ten hues in five shades) or a Spectrum tab (saturation/brightness
 * square, hue bar and a hex field). [shown] maps a stored colour to how it looks on the page
 * (dark pages invert it). [onPick] gets final = false while dragging in the spectrum, so only
 * a finished choice goes into the recent colours.
 */
@Composable
fun PenColorPicker(
    presets: List<Int>, recent: List<Int>, selected: Int, shown: (Int) -> Color,
    onPick: (color: Int, final: Boolean) -> Unit,
) {
    var spectrum by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SwatchRow(presets, selected, shown, 26.dp) { onPick(it, true) }
        if (recent.isNotEmpty()) {
            Text("Recent", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SwatchRow(recent, selected, shown, 22.dp, gap = 5.dp) { onPick(it, true) }
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().height(36.dp)) {
            SegmentedButton(!spectrum, { spectrum = false }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Swatches") }
            SegmentedButton(spectrum, { spectrum = true }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Spectrum") }
        }
        if (!spectrum) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                PenPalette.grid.forEach { row -> SwatchRow(row, selected, shown, 22.dp, gap = 5.dp, square = true) { onPick(it, true) } }
            }
        } else Spectrum(selected, onPick)
    }
}

@Composable
private fun SwatchRow(
    colors: List<Int>, selected: Int, shown: (Int) -> Color, size: Dp, gap: Dp = 8.dp, square: Boolean = false,
    onClick: (Int) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
        colors.forEach { c ->
            val shape = if (square) RoundedCornerShape(5.dp) else CircleShape
            val on = c == selected
            Box(
                Modifier.size(size).clip(shape).background(shown(c))
                    .border(if (on) 3.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
                    .clickable { onClick(c) },
            )
        }
    }
}

@Composable
private fun Spectrum(selected: Int, onPick: (Int, Boolean) -> Unit) {
    // Keep hue and saturation while dragging to grey/black, where the colour alone loses them.
    var hsv by remember { mutableStateOf(PenPalette.toHsv(selected)) }
    LaunchedEffect(selected) {
        val (h, s, v) = PenPalette.toHsv(selected)
        if (PenPalette.hsv(hsv.first, hsv.second, hsv.third) != selected) hsv = Triple(if (s == 0f) hsv.first else h, s, v)
    }
    fun emit(t: Triple<Float, Float, Float>, final: Boolean) { hsv = t; onPick(PenPalette.hsv(t.first, t.second, t.third), final) }
    val (h, s, v) = hsv
    val hueColor = Color(PenPalette.hsv(h, 1f, 1f))

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Saturation left→right, brightness top→bottom.
        Canvas(
            Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(8.dp))
                .pointerInput(Unit) {
                    fun at(o: Offset, final: Boolean) {
                        val cur = hsv
                        emit(Triple(cur.first, (o.x / size.width).coerceIn(0f, 1f), 1f - (o.y / size.height).coerceIn(0f, 1f)), final)
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown(); down.consume(); at(down.position, false)
                        var last = down.position
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            if (ch.positionChange() != Offset.Zero) { ch.consume(); last = ch.position; at(last, false) }
                        }
                        at(last, true)
                    }
                },
        ) {
            drawRect(Brush.horizontalGradient(listOf(Color.White, hueColor)))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
            val c = Offset(s * size.width, (1f - v) * size.height)
            drawCircle(Color.White, 9.dp.toPx(), c, style = Stroke(2.5.dp.toPx()))
            drawCircle(Color.Black.copy(alpha = 0.4f), 10.5.dp.toPx(), c, style = Stroke(1.dp.toPx()))
        }
        // Hue bar.
        val hues = (0..6).map { Color(PenPalette.hsv(it * 60f, 1f, 1f)) }
        Canvas(
            Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(11.dp))
                .pointerInput(Unit) {
                    fun at(x: Float, final: Boolean) { val cur = hsv; emit(Triple((x / size.width).coerceIn(0f, 1f) * 359.9f, cur.second, cur.third), final) }
                    awaitEachGesture {
                        val down = awaitFirstDown(); down.consume(); at(down.position.x, false)
                        var last = down.position.x
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            if (ch.positionChange() != Offset.Zero) { ch.consume(); last = ch.position.x; at(last, false) }
                        }
                        at(last, true)
                    }
                },
        ) {
            drawRect(Brush.horizontalGradient(hues))
            val x = h / 360f * size.width
            drawRoundRect(Color.White, Offset(x - 3.dp.toPx(), 1.dp.toPx()), Size(6.dp.toPx(), size.height - 2.dp.toPx()),
                androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = Stroke(2.dp.toPx()))
        }
        HexField(selected) { onPick(it, true) }
    }
}

@Composable
private fun HexField(selected: Int, onPick: (Int) -> Unit) {
    var text by remember(selected) { mutableStateOf(PenPalette.hex(selected)) }
    val parsed = PenPalette.parseHex(text)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(Color(selected))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)))
        OutlinedTextField(
            text, { t -> text = t.uppercase().filter { it != '#' }.take(6); PenPalette.parseHex(text)?.let { if (text.length == 6) onPick(it) } },
            Modifier.weight(1f), singleLine = true, isError = parsed == null,
            prefix = { Text("#") }, textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { parsed?.let(onPick) }),
        )
    }
}
