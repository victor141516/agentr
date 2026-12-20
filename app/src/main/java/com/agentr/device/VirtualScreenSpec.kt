package com.agentr.device

/**
 * The size of a virtual screen, worked out from create_virtual_screen's arguments. Pure (no Android), so the rules
 * are easy to check:
 * - preset `phone`: the phone's native resolution and density (read from the physical display by the caller);
 * - preset `compact`: half of it in each dimension and half the density, so layouts in dp look the same with a quarter
 *   of the pixels (faster screenshots and OCR); 1440x3168 at 560 dpi becomes 720x1584 at 280 dpi;
 * - `width` + `height` (and optionally `density`) override the preset;
 * - `orientation` swaps width and height when needed; without it the result is portrait, unless a custom size was
 *   given, which is kept as passed.
 */
object VirtualScreenSpec {
    enum class Preset { PHONE, COMPACT }
    enum class Orientation { PORTRAIT, LANDSCAPE }

    data class Size(val width: Int, val height: Int, val dpi: Int) {
        val orientation: Orientation get() = if (width > height) Orientation.LANDSCAPE else Orientation.PORTRAIT
    }

    const val MIN_SIDE = 200
    const val MAX_SIDE = 4096
    const val MIN_DPI = 72
    const val MAX_DPI = 800

    /**
     * [nativeWidth]x[nativeHeight] at [nativeDpi] is the physical display in any orientation (it is normalised).
     * Throws IllegalArgumentException with a message for the model when the arguments do not make sense.
     */
    fun resolve(
        nativeWidth: Int,
        nativeHeight: Int,
        nativeDpi: Int,
        preset: Preset? = null,
        orientation: Orientation? = null,
        width: Int? = null,
        height: Int? = null,
        density: Int? = null,
    ): Size {
        require((width == null) == (height == null)) { "Pass both width and height for a custom size (or neither)." }
        // Native size as portrait (short side first).
        val shortSide = minOf(nativeWidth, nativeHeight)
        val longSide = maxOf(nativeWidth, nativeHeight)
        val base = when (preset ?: Preset.PHONE) {
            Preset.PHONE -> Size(shortSide, longSide, nativeDpi)
            Preset.COMPACT -> Size(even(shortSide / 2), even(longSide / 2), (nativeDpi / 2).coerceAtLeast(MIN_DPI))
        }
        val custom = width != null && height != null
        var size = if (custom) Size(width!!, height!!, density ?: base.dpi) else base.copy(dpi = density ?: base.dpi)
        val wanted = orientation ?: if (custom) null else Orientation.PORTRAIT
        if (wanted != null && size.orientation != wanted && size.width != size.height) {
            size = Size(size.height, size.width, size.dpi)
        }
        require(size.width in MIN_SIDE..MAX_SIDE && size.height in MIN_SIDE..MAX_SIDE) {
            "Width and height must be between $MIN_SIDE and $MAX_SIDE px (got ${size.width}x${size.height})."
        }
        require(size.dpi in MIN_DPI..MAX_DPI) { "Density must be between $MIN_DPI and $MAX_DPI dpi (got ${size.dpi})." }
        return size
    }

    /** Video encoders and some apps dislike odd sizes. */
    private fun even(n: Int) = n - n % 2
}
