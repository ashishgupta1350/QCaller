/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFA4E9C6),
    onPrimary = Color(0xFF0E3126),
    primaryContainer = Color(0xFF21473C),
    onPrimaryContainer = Color(0xFFB8F4D6),
    secondaryContainer = Color(0xFF263B37),
    onSecondaryContainer = Color(0xFFD1E7DF),
    background = Color(0xFF101A1B),
    surface = Color(0xFF152121),
    surfaceContainer = Color(0xFF1B2A29),
    surfaceContainerHigh = Color(0xFF253534),
    surfaceVariant = Color(0xFF283936),
    onSurface = Color(0xFFF0F5EF),
    onBackground = Color(0xFFF0F5EF),
    onSurfaceVariant = Color(0xFFBCCDC5),
    outline = Color(0xFF82938C),
    outlineVariant = Color(0xFF394D47),
    inverseSurface = Color(0xFFDDF5E7),
    inverseOnSurface = Color(0xFF18352C),
    inversePrimary = Color(0xFF22523E),
    error = Color(0xFFFFB4A6)
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF205940),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBCEBCD),
    onPrimaryContainer = Color(0xFF15372A),
    secondaryContainer = Color(0xFFE1EBE4),
    onSecondaryContainer = Color(0xFF203A30),
    background = Color(0xFFF4F6F1),
    surface = Color(0xFFFEFFFC),
    surfaceContainer = Color(0xFFEBF0E9),
    surfaceContainerHigh = Color(0xFFE4ECE4),
    surfaceVariant = Color(0xFFE2EBE2),
    onSurface = Color(0xFF192B27),
    onBackground = Color(0xFF192B27),
    onSurfaceVariant = Color(0xFF485E55),
    outline = Color(0xFF778B80),
    outlineVariant = Color(0xFFCAD8CE),
    inverseSurface = Color(0xFF15362E),
    inverseOnSurface = Color(0xFFF4FBF5),
    inversePrimary = Color(0xFFB0ECCC),
    error = Color(0xFFA03532)
)

@Composable
fun ShizuCallRecorderTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Dynamic color is available on Android 12+
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current

    // Dynamic color scheme
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    // System Bar icon theme sync
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                val insetsController = WindowCompat.getInsetsController(window, view)
                insetsController.isAppearanceLightStatusBars = !darkTheme
                insetsController.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
