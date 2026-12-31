package com.raaka.agent.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val RaakaDarkColors = darkColorScheme(
    primary = Color(0xFFA3E635),
    onPrimary = Color(0xFF0B1120),
    secondary = Color(0xFF10B981),
    onSecondary = Color(0xFF022C22),
    tertiary = Color(0xFFFBBF24),
    background = Color(0xFF0B1120),
    onBackground = Color(0xFFF8FAFC),
    surface = Color(0xFF111827),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = Color(0xFFCBD5E1),
    error = Color(0xFFF87171),
)

@Composable
fun RaakaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RaakaDarkColors,
        content = content,
    )
}
