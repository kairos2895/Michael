package com.kairos.michael.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val NocturneMirrorColorScheme = darkColorScheme(
    primary = AmberSpark,
    onPrimary = OnAmber,
    primaryContainer = AmberContainer,
    onPrimaryContainer = IvoryText,
    secondary = IndigoGlow,
    onSecondary = ObsidianCanvas,
    secondaryContainer = IndigoContainer,
    onSecondaryContainer = IvoryText,
    tertiary = SageVerified,
    onTertiary = ObsidianCanvas,
    error = CoralAlert,
    onError = ObsidianCanvas,
    background = ObsidianCanvas,
    onBackground = IvoryText,
    surface = SlateSurface,
    onSurface = IvoryText,
    surfaceVariant = SlateElevated,
    onSurfaceVariant = MistText,
    outline = SlateBorder,
    outlineVariant = SlateBorder
)

@Composable
fun MichaelTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NocturneMirrorColorScheme,
        typography = Typography,
        content = content
    )
}
