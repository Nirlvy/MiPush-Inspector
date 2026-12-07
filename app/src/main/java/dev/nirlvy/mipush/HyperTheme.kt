package dev.nirlvy.mipush

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

internal data class PillColors(val text: Color, val background: Color)

internal data class HyperColors(
    val canvas: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val hairline: Color,
    val accent: Color,
    val primaryButton: Color,
    val primaryContainer: Color,
    val text: Color,
    val muted: Color,
    val green: PillColors,
    val amber: PillColors,
    val slate: PillColors,
    val red: PillColors,
    val blue: PillColors
)

private val day = HyperColors(
    canvas = Color(0xFFF7F7F7), surface = Color(0xFFFFFFFF), surfaceVariant = Color(0xFFEFEFF1),
    hairline = Color(0xFFE8E8EC), accent = Color(0xFF3482FF), primaryButton = Color(0xFF1668E3),
    primaryContainer = Color(0xFFE8F1FF), text = Color(0xFF202124), muted = Color(0xFF60636A),
    green = PillColors(Color(0xFF14854E), Color(0xFFE6F7EE)),
    amber = PillColors(Color(0xFFB86B00), Color(0xFFFFF3DC)),
    slate = PillColors(Color(0xFF5E6775), Color(0xFFEFF1F5)),
    red = PillColors(Color(0xFFCC333B), Color(0xFFFDECEC)),
    blue = PillColors(Color(0xFF1668E3), Color(0xFFE8F1FF))
)

private val night = HyperColors(
    canvas = Color(0xFF000000), surface = Color(0xFF1C1C1E), surfaceVariant = Color(0xFF242426),
    hairline = Color(0xFF2C2C2E), accent = Color(0xFF4D94FF), primaryButton = Color(0xFF1F6FEB),
    primaryContainer = Color(0xFF172742), text = Color(0xFFF5F5F7), muted = Color(0xFFADB0B8),
    green = PillColors(Color(0xFF32D583), Color(0xFF132B20)),
    amber = PillColors(Color(0xFFFDB022), Color(0xFF332510)),
    slate = PillColors(Color(0xFF98A2B3), Color(0xFF26282C)),
    red = PillColors(Color(0xFFF97066), Color(0xFF361B1D)),
    blue = PillColors(Color(0xFF60A5FA), Color(0xFF172742))
)

private val LocalHyperColors = staticCompositionLocalOf { day }
internal val hyperColors: HyperColors @Composable get() = LocalHyperColors.current

@Composable
internal fun HyperTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (dark) night else day
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = colors.primaryButton, onPrimary = Color.White,
        primaryContainer = colors.primaryContainer, onPrimaryContainer = colors.blue.text,
        background = colors.canvas, onBackground = colors.text,
        surface = colors.surface, onSurface = colors.text,
        surfaceVariant = colors.surfaceVariant, onSurfaceVariant = colors.muted,
        outline = colors.hairline, outlineVariant = colors.hairline,
        error = colors.red.text, errorContainer = colors.red.background, onErrorContainer = colors.red.text
    )
    CompositionLocalProvider(LocalHyperColors provides colors) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
