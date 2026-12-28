package com.agentr.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageZoomTest {
    private val view = Size(1000f, 2000f)
    private val center = Offset(500f, 1000f)

    // Regression: lifting the last finger has no centroid, and the position became NaN (the image vanished).
    @Test fun liftingTheFingersKeepsTheImage() {
        val zoomed = ImageZoom().transform(2f, Offset.Zero, Offset(700f, 1200f), view, view)
        assertEquals(zoomed, zoomed.transform(1f, Offset.Zero, Offset.Unspecified, view, view))
        assertTrue(zoomed.offset.x.isFinite() && zoomed.offset.y.isFinite())
    }

    @Test fun zoomsAroundThePoint() {
        val z = ImageZoom().transform(2f, Offset.Zero, Offset(700f, 1200f), view, view)
        assertEquals(2f, z.scale)
        assertEquals(Offset(-200f, -200f), z.offset)
    }

    // A wide image leaves black above and below: it must not be dragged out into it.
    @Test fun wideImageStaysInView() {
        val wide = Size(1600f, 800f) // fitted: 1000x500
        val z = ImageZoom().transform(2f, Offset(5000f, 5000f), center, view, wide)
        assertEquals(Offset(500f, 0f), z.offset)
        // Tall enough at 6x (3000) to move up and down, only as far as its edge.
        assertEquals(500f, ImageZoom().transform(6f, Offset(0f, 9000f), center, view, wide).offset.y)
    }

    @Test fun limitsAndReset() {
        val z = ImageZoom().transform(100f, Offset.Zero, center, view, Size.Unspecified)
        assertEquals(ImageZoom.MAX, z.scale)
        assertEquals(ImageZoom(), z.transform(0.01f, Offset(50f, 50f), center, view, Size.Unspecified))
    }
}
