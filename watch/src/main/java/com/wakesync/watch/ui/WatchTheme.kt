package com.wakesync.watch.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object WatchColors {
    val Bg = Color(0xFF000000)
    val Card = Color(0xFF121722)
    val CardSoft = Color(0xFF1A2130)
    val Border = Color(0xFF253047)
    val Accent = Color(0xFF38BDF8)
    val Mint = Color(0xFF34D399)
    val Amber = Color(0xFFF59E0B)
    val Rose = Color(0xFFFB7185)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
}

private val WatchDarkScheme = darkColorScheme(
    primary = WatchColors.Accent,
    secondary = WatchColors.Mint,
    background = WatchColors.Bg,
    surface = WatchColors.Card,
    onBackground = WatchColors.TextPrimary,
    onSurface = WatchColors.TextPrimary
)

@Composable
fun WakeSyncWatchTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = WatchDarkScheme,
        content = content
    )
}
