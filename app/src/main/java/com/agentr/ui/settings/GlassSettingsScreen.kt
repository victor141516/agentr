package com.agentr.ui.settings

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentr.core.settings.GlassSettings
import com.agentr.ui.glass.AppButton
import com.agentr.ui.glass.AppSlider
import com.agentr.ui.glass.LocalGlassBackdrop
import com.agentr.ui.glass.LocalGlassEditor
import com.agentr.ui.glass.LocalGlassSettings
import com.agentr.ui.glass.glass
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Glass tuning panel (only reachable while Liquid Glass is the active style). Every control edits the live
 * [GlassSettings]: the whole UI, this screen's own glass bar included, changes while the slider moves, and the
 * values are persisted by [LocalGlassEditor].
 */
@Composable
internal fun GlassSettingsScreen(onBack: () -> Unit) {
    val s = LocalGlassSettings.current
    val editor = LocalGlassEditor.current

    SettingsPage(title = "Ajustes del cristal", onBack = onBack) {
        item(key = "preview") { GlassPreview() }

        sectionHeader("Cristal")
        item(key = "blur") {
            GlassSliderRow("Desenfoque", s.blurDp, GlassSettings.BLUR_RANGE, "%.0f dp".format(s.blurDp)) {
                editor.change(s.copy(blurDp = it))
            }
        }
        item(key = "refraction") {
            GlassSliderRow("Intensidad de refracción", s.refraction, GlassSettings.REFRACTION_RANGE, "×%.1f".format(s.refraction)) {
                editor.change(s.copy(refraction = it))
            }
        }
        item(key = "alpha") {
            GlassSliderRow("Opacidad de la superficie", s.surfaceAlpha, GlassSettings.ALPHA_RANGE, "%.0f %%".format(s.surfaceAlpha * 100)) {
                editor.change(s.copy(surfaceAlpha = it))
            }
        }
        item(key = "chromatic") {
            SettingsSwitch(
                icon = null,
                title = "Aberración cromática",
                summary = "Separa los colores en los bordes de la lente, como un prisma",
                checked = s.chromatic,
            ) { editor.change(s.copy(chromatic = it)) }
        }
        item(key = "depth") {
            SettingsSwitch(
                icon = null,
                title = "Efecto de profundidad",
                summary = "Curva y ilumina el borde del cristal para darle volumen",
                checked = s.depth,
            ) { editor.change(s.copy(depth = it)) }
        }
        item(key = "reset") {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                AppButton(onClick = { editor.change(GlassSettings()) }, enabled = s != GlassSettings()) {
                    Text("Restablecer valores por defecto")
                }
            }
        }
        item(key = "note") {
            InfoNote(
                "El texto sobre cristal sube solo su opacidad para seguir siendo legible. Las tarjetas de las listas usan " +
                    "una versión ligera (sin lente) para que desplazarse siga siendo fluido.",
                icon = Icons.Outlined.Info,
            )
        }
    }
}

@Composable
private fun GlassSliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    shown: String,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(shown, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        AppSlider(value = value.coerceIn(range), onValueChange = onChange, valueRange = range)
    }
}

// ---- Live preview ---------------------------------------------------------------------------------

private val Scene = Color(0xFF0D0A1E)

/**
 * A small colourful scene with glass samples over it and a draggable lens: it has its own backdrop, so the
 * refraction is easy to see whatever the app's current screen looks like.
 */
@Composable
private fun GlassPreview() {
    val backdrop = rememberLayerBackdrop {
        drawRect(Scene)
        drawContent()
    }
    CompositionLocalProvider(LocalGlassBackdrop provides backdrop) {
        Box(
            Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .fillMaxWidth()
                .height(270.dp)
                .clip(RoundedCornerShape(28.dp)),
        ) {
            // What the glass refracts.
            Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) { PreviewScene() }

            Row(
                Modifier.align(Alignment.TopCenter).padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.height(48.dp).glass(CircleShape, 18.dp, 26.dp, boost = 0.2f).padding(horizontal = 22.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("Liquid Glass", color = Color.White, fontWeight = FontWeight.SemiBold) }
                Box(
                    Modifier.size(48.dp).glass(CircleShape, 18.dp, 26.dp, tint = Color(0xFF0088FF)),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Outlined.BlurOn, contentDescription = null, tint = Color.White) }
            }
            PreviewLens()
        }
    }
}

@Composable
private fun Icon(icon: androidx.compose.ui.graphics.vector.ImageVector, contentDescription: String?, tint: Color) {
    androidx.compose.material3.Icon(icon, contentDescription = contentDescription, tint = tint)
}

@Composable
private fun PreviewScene() {
    val t = rememberInfiniteTransition(label = "scene")
    val phase by t.animateFloat(
        0f, (2 * Math.PI).toFloat(),
        infiniteRepeatable(tween(16000, easing = LinearEasing)), label = "phase",
    )
    val pulse by t.animateFloat(
        0.85f, 1.15f,
        infiniteRepeatable(tween(3200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse",
    )
    Canvas(Modifier.fillMaxSize()) {
        val blobs = listOf(
            Triple(Color(0xFFFF2E93), 0.0f, 0.34f),
            Triple(Color(0xFF00C2FF), 2.1f, 0.30f),
            Triple(Color(0xFFFFB800), 4.2f, 0.24f),
            Triple(Color(0xFF7B2FFF), 1.0f, 0.38f),
        )
        blobs.forEachIndexed { i, (c, off, r) ->
            val cx = size.width * (0.5f + 0.32f * cos(phase + off))
            val cy = size.height * (0.5f + 0.28f * sin(phase * (1 + i * 0.25f) + off))
            val radius = size.minDimension * r * (if (i % 2 == 0) pulse else 2f - pulse)
            drawCircle(Brush.radialGradient(listOf(c, c.copy(alpha = 0f)), Offset(cx, cy), radius * 1.6f), radius * 1.6f, Offset(cx, cy))
        }
        // Thin bright bars: straight lines make the lens bending obvious.
        for (k in 0 until 9) {
            drawRect(Color.White.copy(alpha = 0.16f), Offset(size.width * (0.06f + k * 0.11f), 0f), androidx.compose.ui.geometry.Size(3.dp.toPx(), size.height))
        }
    }
    Column(Modifier.fillMaxSize().padding(start = 18.dp, top = 92.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Arrastra la lupa", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Black)
        Text("y mira cómo se curva el fondo", color = Color.White.copy(alpha = 0.85f), fontSize = 15.sp)
    }
}

@Composable
private fun PreviewLens() {
    val density = LocalDensity.current
    var offset by remember { mutableStateOf(with(density) { Offset(190.dp.toPx(), 100.dp.toPx()) }) }
    var dragging by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (dragging) 1.12f else 1f, spring(0.4f, 300f), label = "lens")
    // The lens shows only the refraction: no blur and almost no tint.
    CompositionLocalProvider(LocalGlassSettings provides LocalGlassSettings.current.copy(blurDp = 0f, surfaceAlpha = 0.02f)) {
        Box(
            Modifier
                .offset { IntOffset(offset.x.roundToInt(), offset.y.roundToInt()) }
                .size(120.dp)
                .glass(CircleShape, 34.dp, 56.dp, layerBlock = { scaleX = scale; scaleY = scale })
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { dragging = true },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, drag ->
                        change.consume()
                        offset += drag
                    }
                },
        )
    }
}
