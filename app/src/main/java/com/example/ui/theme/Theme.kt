package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val ColorBoxDarkScheme = darkColorScheme(
    primary = PrismCyan,
    onPrimary = OnPrismCyan,
    primaryContainer = PrismCyanContainer,
    onPrimaryContainer = PrismCyan,
    secondary = EmeraldOk,
    onSecondary = OnEmerald,
    secondaryContainer = EmeraldContainer,
    onSecondaryContainer = EmeraldOk,
    tertiary = AmberWarn,
    onTertiary = OnAmber,
    tertiaryContainer = AmberContainer,
    onTertiaryContainer = AmberWarn,
    error = CoralError,
    onError = OnCoral,
    errorContainer = CoralContainer,
    onErrorContainer = CoralError,
    background = ObsidianBg,
    onBackground = InkPrimary,
    surface = CarbonSurface,
    onSurface = InkPrimary,
    surfaceVariant = GraphiteCard,
    onSurfaceVariant = InkSecondary,
    surfaceContainerLow = CarbonSurface,
    surfaceContainer = GraphiteCard,
    surfaceContainerHigh = Color(0xFF1F2A3B),
    outline = SlateBorder,
    outlineVariant = Color(0xFF1E293B)
)

private val ColorBoxShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp)
)

@Composable
fun ColorBoxTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = ColorBoxDarkScheme,
        typography = ColorBoxTypography,
        shapes = ColorBoxShapes,
        content = content
    )
}
