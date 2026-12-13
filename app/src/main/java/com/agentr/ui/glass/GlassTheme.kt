package com.agentr.ui.glass

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import com.agentr.core.settings.AppSettings
import com.agentr.core.settings.GlassSettings
import com.agentr.core.settings.UiStyle
import com.agentr.graph
import com.kyant.backdrop.Backdrop
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What Liquid Glass needs from the device. */
object GlassSupport {
    /** The lens is an AGSL RuntimeShader, which only exists from Android 13. */
    const val MIN_API = Build.VERSION_CODES.TIRAMISU
    val available: Boolean get() = Build.VERSION.SDK_INT >= MIN_API
    const val UNAVAILABLE_REASON =
        "Liquid Glass necesita Android 13 o superior: la refracción del cristal usa shaders AGSL, que las versiones anteriores no tienen."
}

/** The style actually in use: Liquid Glass only when selected AND supported by the device. */
val LocalUiStyle = staticCompositionLocalOf { UiStyle.CLASSIC }

/** Live glass parameters (they follow the sliders while they are dragged, before being persisted). */
val LocalGlassSettings = compositionLocalOf { GlassSettings() }

/** Backdrop the glass elements of the current screen refract; null outside a glass screen. */
val LocalGlassBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * The theme's real surface colour. Inside a glass screen the content theme has a transparent `surface` (so the
 * gradient shows through list rows), so translucent glass tints must read this instead.
 */
val LocalGlassSurface = staticCompositionLocalOf { Color.Unspecified }

@Composable
fun glassSurfaceColor(): Color = LocalGlassSurface.current.takeOrElse { MaterialTheme.colorScheme.surface }

/** Applies new glass parameters to the whole UI at once and persists them shortly after the last change. */
class GlassEditor(val change: (GlassSettings) -> Unit)

val LocalGlassEditor = staticCompositionLocalOf { GlassEditor {} }

@Composable
fun isGlass(): Boolean = LocalUiStyle.current == UiStyle.GLASS && GlassSupport.available

/**
 * Provides the style and glass parameters to the whole UI from the persisted settings. Edits go through
 * [LocalGlassEditor]: they show up immediately and are written to disk 250 ms after the last one, so dragging a
 * slider does not hit storage on every frame.
 */
@Composable
fun ProvideGlass(settings: AppSettings, content: @Composable () -> Unit) {
    val graph = LocalContext.current.graph
    val style = if (settings.uiStyle == UiStyle.GLASS && GlassSupport.available) UiStyle.GLASS else UiStyle.CLASSIC
    val persisted = remember(settings.glass) { settings.glass.sanitized() }
    var live by remember { mutableStateOf<GlassSettings?>(null) }
    // Once storage catches up with the edit, go back to following it.
    LaunchedEffect(persisted) { if (live == persisted) live = null }
    val editor = remember(graph) {
        var pending: Job? = null
        GlassEditor { value ->
            val clean = value.sanitized()
            live = clean
            pending?.cancel()
            pending = graph.scope.launch {
                delay(250)
                graph.settings.update { it.copy(glass = clean) }
            }
        }
    }
    CompositionLocalProvider(
        LocalUiStyle provides style,
        LocalGlassSettings provides (live ?: persisted),
        LocalGlassEditor provides editor,
        content = content,
    )
}
