package com.agentr.ui.voice

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentr.voice.ConversationMode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Palette shared by the edge glow and the orb (blue → violet → pink → amber, like Siri/Gemini). */
private val GLOW = listOf(Color(0xFF4F8CFF), Color(0xFF8B5CF6), Color(0xFFEC4899), Color(0xFFF59E0B), Color(0xFF22D3EE), Color(0xFF4F8CFF))

/**
 * Full-screen assistant layer drawn over whatever app is open: a rotating colour glow around the screen edge,
 * a dark gradient rising from the bottom, an orb that breathes with the voice and the transcript floating in
 * large type. Tapping outside the bottom area cancels.
 */
@Composable
fun AssistantOverlay(
    state: ConversationMode.State?,
    level: Float,
    onCancel: () -> Unit,
    onKeyboard: (() -> Unit)? = null,
) {
    val phase = state?.phase ?: ConversationMode.Phase.LISTENING
    val t = rememberInfiniteTransition(label = "assistant")
    val spin by t.animateFloat(0f, 360f, infiniteRepeatable(tween(6000, easing = LinearEasing)), label = "spin")
    val breathe by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1400), RepeatMode.Reverse), label = "breathe")
    val voice by animateFloatAsState(if (phase == ConversationMode.Phase.LISTENING) level else 0f, spring(stiffness = 300f), label = "voice")
    val glowStrength = when (phase) {
        ConversationMode.Phase.LISTENING -> 0.55f + voice * 0.45f
        ConversationMode.Phase.THINKING -> 0.35f + breathe * 0.4f
        ConversationMode.Phase.SPEAKING -> 0.7f
    }

    Box(
        Modifier
            .fillMaxSize()
            .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = "Cancelar", onClick = onCancel),
    ) {
        // Bottom scrim: transparent at the top of the screen, deep and slightly tinted at the bottom.
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.45f to Color.Black.copy(alpha = 0.10f),
                    0.75f to Color(0xFF0B0B1A).copy(alpha = 0.62f),
                    1f to Color(0xFF05050F).copy(alpha = 0.92f),
                ),
            ),
        )
        EdgeGlow(spin, glowStrength)

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(22.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 28.dp, end = 28.dp, bottom = 28.dp)
                .clickable(remember { MutableInteractionSource() }, indication = null) {},
        ) {
            // What the user is saying now, or else their last message of this turn.
            // Of a long message, its end: what is being said now.
            val partial = state?.saying?.takeIf { it.isNotBlank() }?.let { if (it.length > 220) "…" + it.takeLast(220) else it } ?: state?.said.orEmpty()
            val reply = state?.reply.orEmpty()
            if (phase != ConversationMode.Phase.LISTENING && reply.isNotBlank()) {
                // What the user said, small, and the reply as it arrives, large and scrollable.
                if (partial.isNotBlank()) {
                    Text(
                        partial,
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val scroll = androidx.compose.foundation.rememberScrollState()
                androidx.compose.runtime.LaunchedEffect(reply) { scroll.animateScrollTo(scroll.maxValue) }
                Text(
                    reply,
                    color = Color.White.copy(alpha = 0.97f),
                    fontSize = 21.sp,
                    lineHeight = 29.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(scroll),
                )
            } else AnimatedContent(
                targetState = when {
                    partial.isNotBlank() -> partial
                    phase == ConversationMode.Phase.THINKING -> "Pensando…"
                    phase == ConversationMode.Phase.SPEAKING -> "Respondiendo…"
                    else -> "¿En qué te ayudo?"
                },
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(180)) },
                label = "text",
            ) { text ->
                Text(
                    text,
                    color = Color.White.copy(alpha = if (partial.isNotBlank()) 0.98f else 0.78f),
                    fontSize = if (partial.isNotBlank()) 26.sp else 22.sp,
                    lineHeight = 32.sp,
                    fontWeight = if (partial.isNotBlank()) FontWeight.Medium else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Orb(spin, breathe, voice, phase)
            Row(horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onKeyboard != null) GlassButton(Icons.Rounded.Keyboard, "Escribir", onKeyboard)
                Text(
                    when (phase) {
                        ConversationMode.Phase.LISTENING -> state?.hold?.let { "Esperando a que digas «${it.phrases.first()}»" }
                            ?: "Te escucho · se envía al terminar la frase"
                        ConversationMode.Phase.THINKING -> "Agentr está trabajando"
                        ConversationMode.Phase.SPEAKING -> "Toca la esfera para interrumpir"
                    },
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 13.sp,
                )
                if (state?.hold != null && state.saying.isNotBlank()) GlassButton(Icons.Rounded.ArrowUpward, "Enviar ya", ConversationMode::sendNow)
                GlassButton(Icons.Rounded.Close, "Terminar", onCancel)
            }
        }
    }
}

/** Gradient stroke around the rounded screen edge, rotating, drawn three times for a soft glow. */
@Composable
private fun EdgeGlow(spin: Float, strength: Float) {
    Canvas(Modifier.fillMaxSize()) {
        val rad = spin * PI.toFloat() / 180f
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = maxOf(size.width, size.height)
        val brush = Brush.linearGradient(
            colors = GLOW,
            start = Offset(c.x + cos(rad) * r, c.y + sin(rad) * r),
            end = Offset(c.x - cos(rad) * r, c.y - sin(rad) * r),
        )
        val corner = CornerRadius(44.dp.toPx())
        listOf(26.dp to 0.18f, 12.dp to 0.35f, 4.dp to 0.9f).forEach { (w, a) ->
            val px = w.toPx()
            drawRoundRect(
                brush = brush,
                topLeft = Offset(px / 2, px / 2),
                size = androidx.compose.ui.geometry.Size(size.width - px, size.height - px),
                cornerRadius = corner,
                style = Stroke(px),
                alpha = (a * strength).coerceIn(0f, 1f),
            )
        }
    }
}

/** Fluid orb: three offset radial gradients orbiting each other, scaled by the voice level. */
@Composable
private fun Orb(spin: Float, breathe: Float, voice: Float, phase: ConversationMode.Phase) {
    val scale = when (phase) {
        ConversationMode.Phase.LISTENING -> 1f + voice * 0.45f + breathe * 0.04f
        ConversationMode.Phase.THINKING -> 0.82f + breathe * 0.1f
        ConversationMode.Phase.SPEAKING -> 1f + breathe * 0.12f
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(132.dp)
            .clickable(
                remember { MutableInteractionSource() }, indication = null, onClickLabel = "Interrumpir",
                onClick = ConversationMode::interrupt,
            ),
    ) {
        Canvas(
            Modifier
                .size(96.dp)
                .graphicsLayer { scaleX = scale; scaleY = scale },
        ) {
            val r = size.minDimension / 2f
            val center = Offset(size.width / 2f, size.height / 2f)
            // Halo
            drawCircle(Brush.radialGradient(listOf(Color(0x664F8CFF), Color.Transparent), center, r * 1.6f), r * 1.6f, center)
            val rad = spin * PI.toFloat() / 180f
            listOf(0 to 0f, 1 to 2.1f, 2 to 4.2f).forEach { (i, phaseOffset) ->
                val a = rad * (if (i == 1) -1.3f else 1f) + phaseOffset
                val p = Offset(center.x + cos(a) * r * 0.28f, center.y + sin(a) * r * 0.28f)
                val color = GLOW[(i * 2) % GLOW.size]
                drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.9f), color.copy(alpha = 0f)), p, r * 0.95f), r * 0.95f, p)
            }
            // Bright core
            drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.85f), Color.Transparent), center, r * 0.55f), r * 0.55f, center)
        }
    }
}

@Composable
private fun GlassButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.12f))
            .clickable(onClickLabel = description, onClick = onClick),
    ) {
        Icon(icon, contentDescription = description, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(22.dp))
    }
}
