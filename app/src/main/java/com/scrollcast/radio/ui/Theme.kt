package com.scrollcast.radio.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** High-contrast, black-and-white palette with a single warm accent. */
private val Colors = darkColorScheme(
    primary = Color(0xFFFFC857),
    onPrimary = Color.Black,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color(0xFF121212),
    onSurface = Color.White,
    surfaceVariant = Color(0xFF1E1E1E),
    onSurfaceVariant = Color(0xFFCFCFCF),
    outline = Color(0xFF9E9E9E),
    error = Color(0xFFFF8A80),
)

@Composable
fun ScrollCastTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, content = content)
}

/** Pause glyph (not part of material-icons-core). */
val PauseIcon: ImageVector by lazy {
    ImageVector.Builder("Pause", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.White)) {
            moveTo(6f, 5f); lineTo(10f, 5f); lineTo(10f, 19f); lineTo(6f, 19f); close()
            moveTo(14f, 5f); lineTo(18f, 5f); lineTo(18f, 19f); lineTo(14f, 19f); close()
        }
    }.build()
}

/** Cast glyph: a screen with waves reaching it (not part of material-icons-core). */
val CastIcon: ImageVector by lazy {
    ImageVector.Builder("Cast", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = addPathNodes(
                "M21 3H3c-1.1 0-2 .9-2 2v3h2V5h18v14h-7v2h7c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2z" +
                    "M1 18v3h3c0-1.66-1.34-3-3-3zM1 14v2c2.76 0 5 2.24 5 5h2c0-3.87-3.13-7-7-7z" +
                    "M1 10v2c4.97 0 9 4.03 9 9h2c0-6.08-4.93-11-11-11z",
            ),
            fill = SolidColor(Color.White),
        )
    }.build()
}

/** Music note glyph for "Identify song" (not part of material-icons-core). */
val MusicNoteIcon: ImageVector by lazy {
    ImageVector.Builder("MusicNote", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = addPathNodes("M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z"),
            fill = SolidColor(Color.White),
        )
    }.build()
}
