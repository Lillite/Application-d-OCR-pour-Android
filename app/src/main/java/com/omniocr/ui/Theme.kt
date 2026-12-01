package com.omniocr.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val Light = lightColorScheme(
    primary = Color(0xFF3550D8), secondary = Color(0xFF00897B), tertiary = Color(0xFFE65100),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFB9C3FF), secondary = Color(0xFF7FD8C9), tertiary = Color(0xFFFFB68A),
)

@Composable
fun OmniTheme(darkMode: Int, dynamic: Boolean, content: @Composable () -> Unit) {
    val dark = when (darkMode) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val ctx = LocalContext.current
    val scheme = when {
        dynamic && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
