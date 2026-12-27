package com.haalawallet.app.ui.theme

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Blue = Color(0xFF246BFD)
private val Teal = Color(0xFF18A0A0)
private val Amber = Color(0xFFE39A31)

private val LightColors = lightColorScheme(
    primary = Blue,
    secondary = Teal,
    tertiary = Amber,
    background = Color(0xFFF7F9FC),
    surface = Color(0xFFFFFFFF)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF82AFFF),
    secondary = Color(0xFF62CACA),
    tertiary = Color(0xFFFFC66D),
    background = Color(0xFF111827),
    surface = Color(0xFF1F2937)
)

@Composable
fun HaalaTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = Typography(),
        content = content
    )
}
