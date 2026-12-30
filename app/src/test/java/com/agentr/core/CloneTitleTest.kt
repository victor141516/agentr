package com.agentr.core

import com.agentr.core.store.cloneTitle
import org.junit.Assert.assertEquals
import org.junit.Test

class CloneTitleTest {
    @Test fun numbersGoUp() {
        assertEquals("Viaje (1)", cloneTitle("Viaje", listOf("Viaje")))
        assertEquals("Viaje (2)", cloneTitle("Viaje", listOf("Viaje", "Viaje (1)")))
        // A clone of a clone follows the same count, and a deleted one does not make a number repeat.
        assertEquals("Viaje (4)", cloneTitle("Viaje (1)", listOf("Viaje", "Viaje (1)", "Viaje (3)", "Viajes (9)")))
    }

    @Test fun otherParenthesesArePartOfTheTitle() {
        assertEquals("Plan (2026) (1)", cloneTitle("Plan (2026)", listOf("Plan (2026)")))
        assertEquals("a.b* (1)", cloneTitle("a.b*", listOf("a.b*", "aXb (7)")))
    }
}
