package com.agentr.device

import com.agentr.device.VirtualScreenSpec.Orientation.LANDSCAPE
import com.agentr.device.VirtualScreenSpec.Orientation.PORTRAIT
import com.agentr.device.VirtualScreenSpec.Preset.COMPACT
import com.agentr.device.VirtualScreenSpec.Preset.PHONE
import com.agentr.device.VirtualScreenSpec.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VirtualScreenSpecTest {
    private fun resolve(
        preset: VirtualScreenSpec.Preset? = null,
        orientation: VirtualScreenSpec.Orientation? = null,
        width: Int? = null,
        height: Int? = null,
        density: Int? = null,
        nativeW: Int = 1440,
        nativeH: Int = 3168,
    ) = VirtualScreenSpec.resolve(nativeW, nativeH, 560, preset, orientation, width, height, density)

    @Test fun defaultIsPhonePortrait() = assertEquals(Size(1440, 3168, 560), resolve())

    @Test fun defaultIsPortraitEvenWhenThePhoneIsLandscape() =
        assertEquals(Size(1440, 3168, 560), resolve(nativeW = 3168, nativeH = 1440))

    @Test fun phoneLandscape() = assertEquals(Size(3168, 1440, 560), resolve(PHONE, LANDSCAPE))

    @Test fun compactIsHalfSizeAndHalfDensity() = assertEquals(Size(720, 1584, 280), resolve(COMPACT))

    @Test fun compactLandscape() = assertEquals(Size(1584, 720, 280), resolve(COMPACT, LANDSCAPE))

    @Test fun densityOverridesPreset() = assertEquals(Size(720, 1584, 320), resolve(COMPACT, density = 320))

    @Test fun customSizeOverridesPresetAndKeepsItsShape() =
        assertEquals(Size(1920, 1080, 280), resolve(COMPACT, width = 1920, height = 1080))

    @Test fun customSizeKeepsPresetDensityUnlessGiven() {
        assertEquals(280, resolve(COMPACT, width = 800, height = 1200).dpi)
        assertEquals(240, resolve(width = 800, height = 1200, density = 240).dpi)
    }

    @Test fun orientationRotatesCustomSize() {
        assertEquals(Size(1080, 1920, 400), resolve(orientation = PORTRAIT, width = 1920, height = 1080, density = 400))
        assertEquals(Size(1920, 1080, 400), resolve(orientation = LANDSCAPE, width = 1080, height = 1920, density = 400))
    }

    @Test fun squareStaysSquare() = assertEquals(Size(1000, 1000, 300), resolve(orientation = LANDSCAPE, width = 1000, height = 1000, density = 300))

    @Test fun widthWithoutHeightFails() {
        assertThrows(IllegalArgumentException::class.java) { resolve(width = 1000) }
    }

    @Test fun outOfRangeFails() {
        assertThrows(IllegalArgumentException::class.java) { resolve(width = 100, height = 1000) }
        assertThrows(IllegalArgumentException::class.java) { resolve(width = 1000, height = 9000) }
        assertThrows(IllegalArgumentException::class.java) { resolve(density = 20) }
    }
}
