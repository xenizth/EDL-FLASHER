package com.edlflasher.app.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Fallback seed palette (used below Android 12, where dynamic colour does not exist).
private val LightScheme = lightColorScheme(
    primary = Color(0xFF00677A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB8EAFF),
    onPrimaryContainer = Color(0xFF001F28),
    secondary = Color(0xFF4D6170),
    secondaryContainer = Color(0xFFD1E5F6),
    tertiary = Color(0xFF6A5D8F),
    tertiaryContainer = Color(0xFFEBDDFF),
    error = Color(0xFFBA1A1A),
    errorContainer = Color(0xFFFFDAD6),
    background = Color(0xFFF5FAFC),
    surface = Color(0xFFF5FAFC),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF5CD6F0),
    onPrimary = Color(0xFF003642),
    primaryContainer = Color(0xFF004E5E),
    onPrimaryContainer = Color(0xFFB8EAFF),
    secondary = Color(0xFFB5C9D9),
    secondaryContainer = Color(0xFF354857),
    tertiary = Color(0xFFD2BEFF),
    tertiaryContainer = Color(0xFF4F4375),
    error = Color(0xFFFFB4AB),
    errorContainer = Color(0xFF93000A),
    background = Color(0xFF0E1417),
    surface = Color(0xFF0E1417),
)

@Composable
fun EdlTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> DarkScheme
        else -> LightScheme
    }
    MaterialTheme(colorScheme = scheme, typography = Typography(), content = content)
}
