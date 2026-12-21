package com.agentr.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test fun newerMinor() = assertTrue(AppUpdater.isNewer("0.5.0", "0.4.0"))
    @Test fun sameIsNotNewer() = assertFalse(AppUpdater.isNewer("0.4.0", "0.4.0"))
    @Test fun olderIsNotNewer() = assertFalse(AppUpdater.isNewer("0.3.9", "0.4.0"))
    @Test fun numericNotLexical() = assertTrue(AppUpdater.isNewer("0.10.0", "0.9.1"))
    @Test fun missingPartsAreZero() {
        assertFalse(AppUpdater.isNewer("0.4", "0.4.0"))
        assertTrue(AppUpdater.isNewer("0.4.1", "0.4"))
    }
    @Test fun suffixIgnored() = assertFalse(AppUpdater.isNewer("0.4.0-beta", "0.4.0"))
}
