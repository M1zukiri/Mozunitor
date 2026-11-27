package com.mozunitor.app.core.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF5FD1C4),
    onPrimary = Color(0xFF06201D),
    primaryContainer = Color(0xFF143A37),
    onPrimaryContainer = Color(0xFFB8F1E9),
    secondary = Color(0xFFFFC857),
    onSecondary = Color(0xFF2A1F00),
    background = Color(0xFF0E1418),
    onBackground = Color(0xFFD7E2E6),
    surface = Color(0xFF151D22),
    onSurface = Color(0xFFD7E2E6),
    surfaceVariant = Color(0xFF1E2A31),
    onSurfaceVariant = Color(0xFF9FB4BC),
    outline = Color(0xFF33454E),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF2A0000),
)

@Composable
fun MozunitorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content,
    )
}
