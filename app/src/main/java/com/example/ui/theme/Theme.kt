package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val LinkradarColorScheme =
  darkColorScheme(
    primary = ElectricCyan,
    onPrimary = OnElectricCyan,
    primaryContainer = ElectricCyanContainer,
    onPrimaryContainer = ElectricCyan,
    secondary = RadarBlue,
    onSecondary = TextPrimary,
    secondaryContainer = SlateSurfaceElevated,
    onSecondaryContainer = TextPrimary,
    tertiary = EmeraldLive,
    onTertiary = DeepObsidian,
    tertiaryContainer = EmeraldContainer,
    onTertiaryContainer = EmeraldLive,
    error = CrimsonStop,
    onError = TextPrimary,
    errorContainer = CrimsonContainer,
    onErrorContainer = CrimsonStop,
    background = DeepObsidian,
    onBackground = TextPrimary,
    surface = SlateSurface,
    onSurface = TextPrimary,
    surfaceVariant = SlateSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = SlateBorder,
  )

private val LinkradarShapes =
  Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
  )

@Composable
fun LinkradarReceiverTheme(content: @Composable () -> Unit) {
  MaterialTheme(
    colorScheme = LinkradarColorScheme,
    typography = Typography,
    shapes = LinkradarShapes,
    content = content,
  )
}
