package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

private val DarkColorScheme = darkColorScheme(
    primary = ElectricTeal,
    onPrimary = SlateBg,
    primaryContainer = ElectricTealContainer,
    onPrimaryContainer = ElectricTealLight,
    secondary = StatusTranslating,
    onSecondary = SlateBg,
    secondaryContainer = SlateSurfaceHigh,
    onSecondaryContainer = TextPrimary,
    tertiary = StatusWarning,
    onTertiary = SlateBg,
    background = SlateBg,
    onBackground = TextPrimary,
    surface = SlateSurface,
    onSurface = TextPrimary,
    surfaceVariant = SlateSurfaceHigh,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = SlateBg,
    surfaceContainerLow = SlateSurface,
    surfaceContainer = SlateSurface,
    surfaceContainerHigh = SlateSurfaceHigh,
    surfaceContainerHighest = SlateSurfaceHighest,
    outline = SlateBorderStrong,
    outlineVariant = SlateBorder,
    error = StatusError,
    onError = TextPrimary,
    errorContainer = StatusErrorBg,
    onErrorContainer = StatusError
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun RpgmTranslatorTheme(
    content: @Composable () -> Unit
) {
    // Enforce Arabic RTL layout direction cleanly across the entire app
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MaterialTheme(
            colorScheme = DarkColorScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content
        )
    }
}
