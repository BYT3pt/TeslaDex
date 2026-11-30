package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

private val DexLinkColorScheme = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = OnElectricCyan,
    primaryContainer = DeepCyanContainer,
    onPrimaryContainer = ElectricCyan,
    secondary = SignalEmerald,
    onSecondary = OnElectricCyan,
    secondaryContainer = SignalEmeraldContainer,
    onSecondaryContainer = SignalEmerald,
    tertiary = SignalAmber,
    onTertiary = OnElectricCyan,
    tertiaryContainer = SignalAmberContainer,
    onTertiaryContainer = SignalAmber,
    error = SignalCrimson,
    onError = TextPrimary,
    errorContainer = SignalCrimsonContainer,
    onErrorContainer = SignalCrimson,
    background = ObsidianBackground,
    onBackground = TextPrimary,
    surface = GraphiteSurface,
    onSurface = TextPrimary,
    surfaceVariant = GraphiteSurfaceHigh,
    onSurfaceVariant = TextSecondary,
    surfaceContainer = GraphiteSurfaceContainer,
    surfaceContainerHigh = GraphiteSurfaceHigh,
    outline = GraphiteBorder,
    outlineVariant = GraphiteBorder
)

val DexLinkShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp)
)

@Composable
fun DexLinkTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = DexLinkColorScheme,
        typography = Typography,
        shapes = DexLinkShapes,
        content = content
    )
}
