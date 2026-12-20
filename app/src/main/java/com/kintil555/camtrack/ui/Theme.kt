package com.kintil555.camtrack.ui

import android.os.Build
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val Fallback = darkColorScheme(
    primary = Color(0xFF7FD6FF),
    onPrimary = Color(0xFF00344A),
    primaryContainer = Color(0xFF004C6A),
    onPrimaryContainer = Color(0xFFC3E8FF),
    secondary = Color(0xFFB4CAD6),
    background = Color(0xFF0F1418),
    onBackground = Color(0xFFDEE3E8),
    surface = Color(0xFF0F1418),
    onSurface = Color(0xFFDEE3E8),
    onSurfaceVariant = Color(0xFFBFC8CF),
    surfaceContainer = Color(0xFF1B2024),
    error = Color(0xFFFF5A5F),
)

@Composable
fun CamTrackTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) dynamicDarkColorScheme(ctx) else Fallback
    MaterialTheme(colorScheme = scheme) {
        // Without a Surface at the root, LocalContentColor defaults to black: unreadable on dark UI.
        CompositionLocalProvider(LocalContentColor provides scheme.onBackground, content = content)
    }
}
