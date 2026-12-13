package com.agentr.ui.theme

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.core.settings.ThemeMode
import com.agentr.graph
import com.agentr.ui.glass.ProvideGlass

/** App theme: reads theme mode, dynamic color and pure black from the settings. */
@Composable
fun AgentrTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val settings by context.graph.settings.settings.collectAsStateWithLifecycle()
    val dark = when (settings.themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = remember(context, dark, settings.dynamicColor, settings.pureBlack) {
        val base = when {
            settings.dynamicColor && dark -> dynamicDarkColorScheme(context)
            settings.dynamicColor -> dynamicLightColorScheme(context)
            dark -> AgentrDarkColors
            else -> AgentrLightColors
        }
        if (dark && settings.pureBlack) base.toPureBlack() else base
    }

    val activity = LocalActivity.current
    SideEffect {
        val window = activity?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    MaterialTheme(colorScheme = colors, typography = AgentrTypography, shapes = AgentrShapes) {
        // Interface style (Classic or Liquid Glass) and the glass parameters, for every screen below.
        ProvideGlass(settings, content)
    }
}
