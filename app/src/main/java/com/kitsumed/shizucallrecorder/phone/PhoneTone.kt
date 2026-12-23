package com.kitsumed.shizucallrecorder.phone

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

// Semantic accents are independent of the wallpaper hue. Always use ink on its matching tint.
internal enum class PhoneTone(
    private val lightInk: Color, private val lightTint: Color,
    private val darkInk: Color, private val darkTint: Color
) {
    Jade(Color(0xFF17614F), Color(0xFFD8F0E7), Color(0xFF95DBC1), Color(0xFF1B423B)),
    Blue(Color(0xFF285684), Color(0xFFDFECFB), Color(0xFFA9CFFF), Color(0xFF253C56)),
    Plum(Color(0xFF60478B), Color(0xFFEDE6F9), Color(0xFFCFBCF6), Color(0xFF403352)),
    Clay(Color(0xFF844C23), Color(0xFFFAE9D6), Color(0xFFF3C794), Color(0xFF503B28)),
    Rose(Color(0xFF9E3742), Color(0xFFFCE3E3), Color(0xFFF9A9AF), Color(0xFF542E37));

    val ink: Color @Composable get() = if (darkSurface()) darkInk else lightInk
    val tint: Color @Composable get() = if (darkSurface()) darkTint else lightTint
}

@Composable
internal fun darkSurface() = MaterialTheme.colorScheme.surface.luminance() < 0.4f
