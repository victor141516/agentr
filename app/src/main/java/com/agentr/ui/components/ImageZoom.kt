package com.agentr.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified

/** Zoom and position of an image shown whole (fitted) in a view: [offset] moves its centre from the view's centre. */
data class ImageZoom(val scale: Float = 1f, val offset: Offset = Offset.Zero) {

    /**
     * After zooming by [zoom] around [centroid] and moving by [pan]. The image never leaves the view: an edge can only
     * be dragged up to the view's own. [centroid] is unspecified when the last finger lifts: then nothing zooms.
     * [image] is the picture's size in any unit; unspecified or empty while it loads.
     */
    fun transform(zoom: Float, pan: Offset, centroid: Offset, view: Size, image: Size): ImageZoom {
        val newScale = (scale * zoom).coerceIn(1f, MAX)
        if (newScale == 1f) return ImageZoom()
        val center = Offset(view.width / 2, view.height / 2)
        val around = if (centroid.isSpecified) (centroid - center - offset) * (1 - newScale / scale) else Offset.Zero
        val moved = offset + pan + around
        val shown = fitted(view, image)
        val maxX = ((shown.width * newScale - view.width) / 2).coerceAtLeast(0f)
        val maxY = ((shown.height * newScale - view.height) / 2).coerceAtLeast(0f)
        return ImageZoom(newScale, Offset(moved.x.coerceIn(-maxX, maxX), moved.y.coerceIn(-maxY, maxY)))
    }

    private fun fitted(view: Size, image: Size): Size {
        if (!image.isSpecified || image.width <= 0 || image.height <= 0) return view
        val fit = minOf(view.width / image.width, view.height / image.height)
        return Size(image.width * fit, image.height * fit)
    }

    companion object {
        const val MAX = 6f
        const val DOUBLE_TAP = 2.5f
    }
}
