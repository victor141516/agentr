package com.agentr.core.settings

import kotlinx.serialization.Serializable

/** Visual style of the whole interface. [CLASSIC] is the original Material look and the default. */
@Serializable
enum class UiStyle(val label: String) {
    CLASSIC("Clásica"),
    GLASS("Liquid Glass"),
}

/** Tunable parameters of the Liquid Glass style, shared by every glass element (persisted with the settings). */
@Serializable
data class GlassSettings(
    /** Gaussian blur behind the glass, in dp (0..20). */
    val blurDp: Float = 3f,
    /** Multiplier of the lens refraction at the glass edges (0..2). */
    val refraction: Float = 1f,
    /** Opacity of the glass surface tint (0..0.5). */
    val surfaceAlpha: Float = 0.10f,
    /** Splits the refracted colours at the edges, like a real prism. */
    val chromatic: Boolean = true,
    /** Adds depth (a brighter, curved rim) to the lens effect. */
    val depth: Boolean = true,
) {
    /** The same values forced into their valid ranges (settings come from disk). */
    fun sanitized() = copy(
        blurDp = blurDp.coerceIn(BLUR_RANGE),
        refraction = refraction.coerceIn(REFRACTION_RANGE),
        surfaceAlpha = surfaceAlpha.coerceIn(ALPHA_RANGE),
    )

    companion object {
        val BLUR_RANGE = 0f..20f
        val REFRACTION_RANGE = 0f..2f
        val ALPHA_RANGE = 0f..0.5f
    }
}
