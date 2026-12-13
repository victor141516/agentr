package com.agentr.ui.glass

import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agentr.core.settings.GlassSettings
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow

/**
 * Liquid glass over the current screen's backdrop: saturation boost → blur → lens refraction (always in this
 * order), plus rim highlight and shadow. The lens height must not exceed the shape's smallest corner radius.
 *
 * Without a backdrop (dialogs are separate windows, nothing to refract) or before Android 13 it falls back to a
 * frosted look: translucent tint with a rim, no shader.
 *
 * @param boost extra surface opacity for elements that carry text, so it stays readable over any content.
 */
@Composable
fun Modifier.glass(
    shape: CornerBasedShape,
    lensHeight: Dp = 20.dp,
    lensAmount: Dp = 30.dp,
    boost: Float = 0f,
    tint: Color = Color.Unspecified,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
): Modifier {
    val backdrop = LocalGlassBackdrop.current
    val settings = LocalGlassSettings.current
    val surface = glassSurfaceColor()
    return if (backdrop != null && GlassSupport.available) {
        glassLens(backdrop, shape, settings, lensHeight.value, lensAmount.value, surface, (settings.surfaceAlpha + boost).coerceAtMost(0.8f), tint, layerBlock)
    } else if (tint.isSpecified) {
        frosted(shape, tint, 0.85f)
    } else {
        frosted(shape, surface, (settings.surfaceAlpha + boost + 0.2f).coerceAtMost(0.85f))
    }
}

/** The shader part, kept apart so no library class is touched on devices below Android 13. */
@RequiresApi(33)
private fun Modifier.glassLens(
    backdrop: Backdrop,
    shape: CornerBasedShape,
    s: GlassSettings,
    lensHeightDp: Float,
    lensAmountDp: Float,
    surface: Color,
    surfaceAlpha: Float,
    tint: Color,
    layerBlock: (GraphicsLayerScope.() -> Unit)?,
): Modifier = drawBackdrop(
    backdrop = backdrop,
    shape = { shape },
    effects = {
        vibrancy()
        if (s.blurDp > 0f) blur(s.blurDp.dp.toPx())
        lens(
            refractionHeight = lensHeightDp.dp.toPx(),
            refractionAmount = (lensAmountDp * s.refraction).dp.toPx(),
            depthEffect = s.depth,
            chromaticAberration = s.chromatic,
        )
    },
    highlight = { Highlight.Default },
    shadow = { Shadow.Default },
    layerBlock = layerBlock,
    onDrawSurface = {
        if (tint.isSpecified) {
            drawRect(tint, blendMode = BlendMode.Hue)
            drawRect(tint.copy(alpha = 0.55f))
        } else {
            drawRect(surface.copy(alpha = surfaceAlpha))
        }
    },
)

/**
 * Cheap glass for list cards and dialogs: translucent tint and a thin lit rim, with no shader, so long lists stay
 * smooth. Cards live inside the backdrop layer, so a real lens there would refract itself.
 */
fun Modifier.frosted(shape: Shape, color: Color, alpha: Float): Modifier = this
    .clip(shape)
    .background(color.copy(alpha = alpha))
    .border(
        0.8.dp,
        Brush.linearGradient(listOf(Color.White.copy(alpha = 0.55f), Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = 0.22f))),
        shape,
    )
