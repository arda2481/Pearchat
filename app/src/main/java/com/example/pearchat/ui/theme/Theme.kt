package com.example.pearchat.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val PearLightColorScheme = lightColorScheme(
    primary = PearDarkGreen,
    onPrimary = Color.White,
    primaryContainer = PearSurfaceVariantLight,
    onPrimaryContainer = PearDarkGreen,
    secondary = PearDeepTeal,
    onSecondary = Color.White,
    tertiary = PearAudioBlue,
    onTertiary = Color.White,
    background = PearBackgroundLight,
    onBackground = PearTextPrimary,
    surface = PearSurfaceLight,
    onSurface = PearTextPrimary,
    surfaceVariant = PearSurfaceVariantLight,
    onSurfaceVariant = PearTextSecondary,
    error = PearCallRed,
    onError = Color.White
)

@Composable
fun PearChatTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = PearLightColorScheme,
        typography = AppTypography,
        content = content
    )
}
