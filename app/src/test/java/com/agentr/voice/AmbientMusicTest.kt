package com.agentr.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class AmbientMusicTest {
    private val pcm = AmbientMusic.render()

    @Test fun loopsWithoutAJump() {
        val steps = (1 until pcm.size).maxOf { abs(pcm[it] - pcm[it - 1]) }
        assertTrue("jump at the seam", abs(pcm.first() - pcm.last()) <= steps)
    }

    @Test fun neverSilentNorClipped() {
        assertEquals(24 * AmbientMusic.SAMPLE_RATE, pcm.size)
        assertTrue(pcm.maxOf { abs(it.toInt()) } < Short.MAX_VALUE)
        // Half a second at a time: always something to hear.
        pcm.toList().chunked(AmbientMusic.SAMPLE_RATE / 2).forEach { part ->
            assertTrue(sqrt(part.sumOf { it.toDouble() * it } / part.size) > 1_500)
        }
    }
}
