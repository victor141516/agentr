package com.agentr.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/** Handcrafted deep indigo/violet scheme with a teal tertiary accent, used when dynamic color is off. */
internal val AgentrLightColors = lightColorScheme(
    primary = Color(0xFF5946D2),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE5DEFF),
    onPrimaryContainer = Color(0xFF1A0063),
    inversePrimary = Color(0xFFC8BFFF),
    secondary = Color(0xFF5E5C71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE4DFF9),
    onSecondaryContainer = Color(0xFF1B192C),
    tertiary = Color(0xFF00687A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFAEECFF),
    onTertiaryContainer = Color(0xFF001F26),
    background = Color(0xFFFDF8FF),
    onBackground = Color(0xFF1C1B20),
    surface = Color(0xFFFDF8FF),
    onSurface = Color(0xFF1C1B20),
    surfaceVariant = Color(0xFFE5E0EC),
    onSurfaceVariant = Color(0xFF48454F),
    surfaceTint = Color(0xFF5946D2),
    inverseSurface = Color(0xFF313036),
    inverseOnSurface = Color(0xFFF4EFF7),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFF79757F),
    outlineVariant = Color(0xFFC9C4D0),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFDF8FF),
    surfaceDim = Color(0xFFDDD8E0),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F2FA),
    surfaceContainer = Color(0xFFF1ECF4),
    surfaceContainerHigh = Color(0xFFEBE6EE),
    surfaceContainerHighest = Color(0xFFE6E1E9),
)

internal val AgentrDarkColors = darkColorScheme(
    primary = Color(0xFFC8BFFF),
    onPrimary = Color(0xFF2C1A9C),
    primaryContainer = Color(0xFF4331B9),
    onPrimaryContainer = Color(0xFFE5DEFF),
    inversePrimary = Color(0xFF5946D2),
    secondary = Color(0xFFC8C3DC),
    onSecondary = Color(0xFF302E42),
    secondaryContainer = Color(0xFF464559),
    onSecondaryContainer = Color(0xFFE4DFF9),
    tertiary = Color(0xFF85D2E7),
    onTertiary = Color(0xFF003640),
    tertiaryContainer = Color(0xFF004E5C),
    onTertiaryContainer = Color(0xFFAEECFF),
    background = Color(0xFF141318),
    onBackground = Color(0xFFE6E1E9),
    surface = Color(0xFF141318),
    onSurface = Color(0xFFE6E1E9),
    surfaceVariant = Color(0xFF48454F),
    onSurfaceVariant = Color(0xFFC9C4D0),
    surfaceTint = Color(0xFFC8BFFF),
    inverseSurface = Color(0xFFE6E1E9),
    inverseOnSurface = Color(0xFF313036),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF938F99),
    outlineVariant = Color(0xFF48454F),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF3A383E),
    surfaceDim = Color(0xFF141318),
    surfaceContainerLowest = Color(0xFF0F0D13),
    surfaceContainerLow = Color(0xFF1C1B20),
    surfaceContainer = Color(0xFF201F25),
    surfaceContainerHigh = Color(0xFF2B292F),
    surfaceContainerHighest = Color(0xFF36343A),
)

/** True-black surfaces for OLED screens; containers keep a faint elevation ladder so cards stay readable. */
internal fun ColorScheme.toPureBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0C0C0F),
    surfaceContainer = Color(0xFF121216),
    surfaceContainerHigh = Color(0xFF1A1A1F),
    surfaceContainerHighest = Color(0xFF242429),
)

/**
 * Safe mode: everything untrusted ("dirty") is yellow, in every theme, so the user tells it apart at a glance: values
 * from boxes inside the agent's text, show_to_user cards, the content of confirmations, a tainted conversation's marks.
 */
object DirtyColors {
    /** Background behind untrusted text inside a message (readable in light and dark). */
    val highlight = Color(0x66FFC83D)
    /** Card and box background. */
    val container = Color(0x33FFC83D)
    /** Border, icons and labels. */
    val accent = Color(0xFFE0A800)
}
