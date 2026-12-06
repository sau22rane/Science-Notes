package com.notedrop.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.notedrop.app.sync.Prefs

/** App-wide appearance, observable by Compose. Loaded from Prefs at start. */
object Appearance {
    var theme by mutableStateOf("dark")
    var darkPages by mutableStateOf(true)
    var paperTone by mutableStateOf("white")

    fun load(prefs: Prefs) { theme = prefs.theme; darkPages = prefs.darkPages; paperTone = prefs.paperTone }

    /** Sheet colour on screen for light pages (reader-style tones; easier on the eyes than pure white). */
    fun paperColor(): Int = when (paperTone) {
        "cream" -> 0xFFFBF6EA.toInt()
        "sepia" -> 0xFFF3E7CF.toInt()
        else -> 0xFFFFFFFF.toInt()
    }

    @Composable
    fun isDark(): Boolean = when (theme) {
        "light" -> false
        "system" -> isSystemInDarkTheme()
        else -> true
    }

    @Composable
    fun pagesDark(): Boolean = isDark() && darkPages
}

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4F8), onPrimary = Color(0xFF0B1E3A),
    primaryContainer = Color(0xFF233A5E), onPrimaryContainer = Color(0xFFD6E3FF),
    secondary = Color(0xFFB9C6DE), secondaryContainer = Color(0xFF2B3447), onSecondaryContainer = Color(0xFFD9E2F7),
    tertiary = Color(0xFFF2B8B5),
    background = Color(0xFF111216), onBackground = Color(0xFFE4E5EA),
    surface = Color(0xFF131418), onSurface = Color(0xFFE4E5EA),
    surfaceVariant = Color(0xFF24262D), onSurfaceVariant = Color(0xFF9DA2AD),
    surfaceContainerLowest = Color(0xFF0C0D10), surfaceContainerLow = Color(0xFF17181D),
    surfaceContainer = Color(0xFF1B1D22), surfaceContainerHigh = Color(0xFF23252B),
    surfaceContainerHighest = Color(0xFF2B2E35),
    outline = Color(0xFF454852), outlineVariant = Color(0xFF2E3138),
    error = Color(0xFFFF8A80),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF3557D4), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE3FF), onPrimaryContainer = Color(0xFF0E1E5B),
    secondaryContainer = Color(0xFFE2E7F5),
    background = Color(0xFFF6F7FA), surface = Color(0xFFFBFBFD),
    surfaceContainerLow = Color(0xFFF1F2F6), surfaceContainer = Color(0xFFECEEF3),
    surfaceContainerHigh = Color(0xFFE5E8EE), surfaceContainerHighest = Color(0xFFDDE1E8),
)

private val AppTypography = Typography().let { t ->
    t.copy(
        headlineSmall = t.headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = t.labelLarge.copy(fontWeight = FontWeight.Medium),
    )
}

@Composable
fun NoteDropTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (Appearance.isDark()) DarkColors else LightColors, typography = AppTypography, content = content)
}

/** Desk colour behind the pages. */
@Composable
fun deskColor(): Int = when {
    Appearance.isDark() -> 0xFF0D0E11.toInt()
    Appearance.paperTone == "white" -> 0xFFE6E8EE.toInt()
    else -> 0xFFE4DED2.toInt() // warm desk under warm paper
}

/** Material has no eraser icon in this icon set, so here is a small one in the same style. */
val EraserIcon: ImageVector by lazy {
    ImageVector.Builder("Eraser", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
            moveTo(15.2f, 3.8f); lineTo(20.2f, 8.8f); lineTo(10.5f, 18.5f); lineTo(6.5f, 18.5f)
            lineTo(3.8f, 15.8f); close()
            moveTo(9.0f, 10.0f); lineTo(14.0f, 15.0f)
            moveTo(10.5f, 18.5f); lineTo(20f, 18.5f)
        }
    }.build()
}
