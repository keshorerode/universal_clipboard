package com.kesho.linksync.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

/**
 * LinkSync Material3 dark theme.
 *
 * Defaults to dark mode because the companion Windows Tauri app uses a
 * dark UI (see App.tsx). This ensures a visually consistent experience
 * when the user interacts with both platforms side-by-side.
 */
private val LinkSyncDarkColorScheme = darkColorScheme(
    primary = LinkSyncBlue,
    secondary = LinkSyncCyan,
    tertiary = LinkSyncIndigo,
    background = DarkBackground,
    surface = DarkSurface,
    surfaceVariant = DarkSurfaceVariant,
    onPrimary = TextPrimary,
    onSecondary = TextPrimary,
    onTertiary = TextPrimary,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary,
)

@Composable
fun LinkSyncTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LinkSyncDarkColorScheme,
        content = content,
    )
}
