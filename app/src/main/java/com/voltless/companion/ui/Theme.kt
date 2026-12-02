package com.voltless.companion.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

private val Dark = darkColorScheme(
    primary = Color(0xFF8AB4FF), onPrimary = Color(0xFF00255C),
    primaryContainer = Color(0xFF1B3566), onPrimaryContainer = Color(0xFFD8E4FF),
    secondary = Color(0xFF5FE0B8), onSecondary = Color(0xFF00382A),
    background = Color(0xFF0C1016), onBackground = Color(0xFFE6EAF2),
    surface = Color(0xFF151A22), onSurface = Color(0xFFE6EAF2),
    surfaceVariant = Color(0xFF1D2430), onSurfaceVariant = Color(0xFF9AA5B8),
    outline = Color(0xFF3A4352), outlineVariant = Color(0xFF262D3A),
    error = Color(0xFFFF8A80), onError = Color(0xFF3B0A06),
    errorContainer = Color(0xFF4A1A16), onErrorContainer = Color(0xFFFFDAD6),
)

private val Light = lightColorScheme(
    primary = Color(0xFF2B5CD6), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE6FF), onPrimaryContainer = Color(0xFF0A2255),
    secondary = Color(0xFF0E8F6E), onSecondary = Color.White,
    background = Color(0xFFF5F7FB), onBackground = Color(0xFF12161D),
    surface = Color.White, onSurface = Color(0xFF12161D),
    surfaceVariant = Color(0xFFE9EDF5), onSurfaceVariant = Color(0xFF5A6578),
    outline = Color(0xFFB4BDCC), outlineVariant = Color(0xFFDDE2EC),
    error = Color(0xFFB3261E), onError = Color.White,
    errorContainer = Color(0xFFFCE0DD), onErrorContainer = Color(0xFF410E0B),
)

@Composable
fun VoltlessTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(22.dp), extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
}
