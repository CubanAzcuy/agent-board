package board

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color

@Immutable
data class Colors(
    val page: Color, val panel: Color, val ink: Color, val muted: Color, val line: Color,
    val band: Color, val onBand: Color, val track: Color,
    val go: Color, val busy: Color, val warn: Color, val bad: Color,
    val keyword: Color, val call: Color,
    /** Lines that split the board into columns. Stronger than [line]. */
    val edge: Color,
    val teal: Color, val gold: Color,
)

private val light = Colors(
    Color(0xFFF3F5F7), Color.White, Color(0xFF10223A), Color(0xFF53647A), Color(0xFFD9E0E7),
    Color(0xFF4FB3E8), Color(0xFF10223A), Color(0xFFDCE6EE),
    Color(0xFF0B7A4B), Color(0xFF0B6CA8), Color(0xFFB04A00), Color(0xFFB3261E),
    Color(0xFF8A2A7B), Color(0xFF5B3FB0),
    Color(0xFFAFBCCA),
    Color(0xFF00707A), Color(0xFF7A5B00),
)
private val dark = Colors(
    Color(0xFF0B1726), Color(0xFF13243A), Color(0xFFE8F1F8), Color(0xFFA3B6C9), Color(0xFF284059),
    Color(0xFF12466B), Color(0xFFF2F9FF), Color(0xFF284059),
    Color(0xFF5BD6A0), Color(0xFF7CCBF5), Color(0xFFFFA564), Color(0xFFFF8F87),
    Color(0xFFF29AD0), Color(0xFFC3B2FF),
    Color(0xFF47637F),
    Color(0xFF5ED3DB), Color(0xFFE6CB6B),
)

val LocalColors = staticCompositionLocalOf { light }

@Composable
fun BoardTheme(content: @Composable () -> Unit) {
    val c = if (isSystemInDarkTheme()) dark else light
    val base = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    CompositionLocalProvider(LocalColors provides c) {
        MaterialTheme(
            base.copy(
                primary = c.busy, onPrimary = c.panel, background = c.page, onBackground = c.ink, surface = c.panel, onSurface = c.ink,
                onSurfaceVariant = c.muted, outline = c.muted, outlineVariant = c.line, error = c.bad,
                secondaryContainer = c.busy, onSecondaryContainer = c.panel, surfaceContainer = c.panel,
            ),
            content = content,
        )
    }
}
