package com.rvemu.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Dark = darkColorScheme(
    primary = Color(0xFFFDB515),
    onPrimary = Color(0xFF1B1300),
    secondary = Color(0xFF8AB4F8),
    background = Color(0xFF101418),
    surface = Color(0xFF151A20),
    surfaceVariant = Color(0xFF232A33),
    onSurface = Color(0xFFE3E6EA),
    onSurfaceVariant = Color(0xFFB7BEC7),
    error = Color(0xFFFF6B6B),
)


object CodeColors {
    val background = Color(0xFF0E1116)
    val gutter = Color(0xFF6B7380)
    val text = Color(0xFFE3E6EA)
    val comment = Color(0xFF6A9955)
    val directive = Color(0xFFC586C0)
    val mnemonic = Color(0xFF569CD6)
    val register = Color(0xFF9CDCFE)
    val number = Color(0xFFB5CEA8)
    val string = Color(0xFFCE9178)
    val label = Color(0xFFFDB515)
    val currentLine = Color(0x3366BB66)
    val errorLine = Color(0x40FF4444)
    val changed = Color(0xFFFFD54F)
    val breakpoint = Color(0xFFE53935)
}

@Composable
fun RvEmuTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Dark, content = content)
}
