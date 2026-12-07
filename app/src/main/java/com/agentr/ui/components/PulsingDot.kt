package com.agentr.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** "Live" dot with an expanding halo, used for running conversations. */
@Composable
fun PulsingDot(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary, dotSize: Dp = 10.dp) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1200, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "halo",
    )
    Canvas(modifier.size(dotSize * 2)) {
        val r = dotSize.toPx() / 2
        drawCircle(color.copy(alpha = 0.35f * (1 - progress)), radius = r * (1 + progress))
        drawCircle(color, radius = r * 0.8f)
    }
}
