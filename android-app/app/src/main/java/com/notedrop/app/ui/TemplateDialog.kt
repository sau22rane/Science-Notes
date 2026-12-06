package com.notedrop.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.notedrop.app.model.A4_HEIGHT
import com.notedrop.app.model.Background
import com.notedrop.app.model.MM_PER_UNIT
import com.notedrop.app.model.PAGE_WIDTH
import com.notedrop.app.model.defaultSpacing
import com.notedrop.app.render.Invert
import com.notedrop.app.render.PageRenderer
import java.util.Locale
import kotlin.math.roundToInt

enum class TemplateTarget { NEW_NOTE, THIS_PAGE, ALL_PAGES }

val TEMPLATES = listOf(
    Background.GRID to "Grid",
    Background.DOTTED to "Dotted",
    Background.ENGINEERING to "Engineering",
    Background.LINED to "Lined",
    Background.PLAIN to "Plain",
    Background.DERIVATION to "Derivation",
    Background.CIRCUIT to "Circuit",
)

private val PRESETS_MM = listOf("Fine" to 3f, "Small" to 5.5f, "Medium" to 7f, "Large" to 10f)

/**
 * Pick a paper template and its spacing. In the editor it can apply to this page or all pages;
 * "Make default" also uses it for new notes.
 */
@Composable
fun TemplateDialog(
    title: String,
    initial: Background,
    initialSpacing: Float,
    showPageTargets: Boolean,
    onDismiss: () -> Unit,
    initialTabletSize: Boolean = true,
    onApply: (Background, Float, TemplateTarget, Boolean, Boolean) -> Unit,
) {
    var tablet by remember { mutableStateOf(initialTabletSize) }
    var bg by remember { mutableStateOf(if (initial == Background.PDF) Background.GRID else initial) }
    var spacing by remember { mutableFloatStateOf(if (initialSpacing > 0f) initialSpacing else defaultSpacing(bg)) }
    var target by remember { mutableStateOf(if (showPageTargets) TemplateTarget.THIS_PAGE else TemplateTarget.NEW_NOTE) }
    var makeDefault by remember { mutableStateOf(!showPageTargets) }
    val dark = Appearance.pagesDark()
    val mm = spacing * MM_PER_UNIT

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TEMPLATES.forEach { (b, label) ->
                        TemplateCard(label, b, spacing, b == bg, dark) {
                            if (b != bg && spacing == defaultSpacing(bg)) spacing = defaultSpacing(b)
                            bg = b
                        }
                    }
                }
                if (bg != Background.PLAIN) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Spacing", style = MaterialTheme.typography.labelLarge)
                            Spacer(Modifier.weight(1f))
                            Text(String.format(Locale.US, "%.1f mm", mm), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        Slider(spacing, { spacing = it.roundToInt().toFloat() }, valueRange = 12f..60f)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PRESETS_MM.forEach { (name, v) ->
                                val units = (v / MM_PER_UNIT).roundToInt().toFloat()
                                FilterChip(spacing == units, { spacing = units }, label = { Text("$name ${if (v % 1f == 0f) v.toInt().toString() else v.toString()} mm") })
                            }
                        }
                    }
                }
                if (!showPageTargets) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Page size", style = MaterialTheme.typography.labelLarge)
                        FilterChip(tablet, { tablet = true }, label = { Text("Fit tablet screen") })
                        FilterChip(!tablet, { tablet = false }, label = { Text("A4") })
                    }
                }
                if (showPageTargets) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Apply to", style = MaterialTheme.typography.labelLarge)
                        FilterChip(target == TemplateTarget.THIS_PAGE, { target = TemplateTarget.THIS_PAGE }, label = { Text("This page") })
                        FilterChip(target == TemplateTarget.ALL_PAGES, { target = TemplateTarget.ALL_PAGES }, label = { Text("All pages") })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { makeDefault = !makeDefault }) {
                    Checkbox(makeDefault, { makeDefault = it })
                    Text("Use for new notes")
                }
            }
        },
        confirmButton = {
            Button({ onApply(bg, if (bg == Background.PLAIN) 0f else spacing, target, makeDefault, tablet) }) {
                Text(if (showPageTargets) "Apply" else "Create")
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun TemplateCard(label: String, bg: Background, spacing: Float, selected: Boolean, dark: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(84.dp).clickable(onClick = onClick)) {
        Canvas(
            Modifier.width(80.dp).aspectRatio(PAGE_WIDTH / A4_HEIGHT).clip(shape)
                .border(
                    if (selected) BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary)
                    else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shape,
                ),
        ) {
            drawIntoCanvas { c ->
                val nc = c.nativeCanvas
                val k = size.width / PAGE_WIDTH
                nc.save()
                nc.scale(k * 2.4f, k * 2.4f) // zoom in so small spacing is visible in the thumbnail
                if (dark) nc.saveLayer(0f, 0f, PAGE_WIDTH, A4_HEIGHT, Invert.paint)
                PageRenderer.drawPaper(nc, PAGE_WIDTH, A4_HEIGHT, bg, spacing)
                if (dark) nc.restore()
                nc.restore()
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary else Color.Unspecified)
    }
}
