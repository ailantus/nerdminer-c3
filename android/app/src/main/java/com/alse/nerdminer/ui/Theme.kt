package com.alse.nerdminer.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val MinerColors = darkColorScheme(
    primary = Color(0xFFF7931A),
    onPrimary = Color(0xFF1A1200),
    secondary = Color(0xFF4CC38A),
    onSecondary = Color(0xFF00200F),
    background = Color(0xFF121212),
    onBackground = Color(0xFFEDEDED),
    surface = Color(0xFF1C1C1E),
    onSurface = Color(0xFFEDEDED),
    surfaceVariant = Color(0xFF2A2A2E),
    onSurfaceVariant = Color(0xFFB8B8BC),
    error = Color(0xFFFF6B6B),
)

@Composable
fun NerdMinerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = MinerColors, content = content)
}
