package com.agentr.device.screen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeTextTest {
    // Telegram: empty field = text "Message", no hint; after writing, hint "Message".
    @Test fun placeholderGivenAsText() = assertTrue(wasPlaceholder("Message", null, "Message"))

    @Test fun realTextIsKept() {
        assertFalse("the user really wrote it", wasPlaceholder("Message", "Message", "Message"))
        assertFalse("no hint at all", wasPlaceholder("Hola", null, null))
        assertFalse("another hint", wasPlaceholder("Hola", null, "Message"))
        assertFalse("empty", wasPlaceholder("", null, ""))
    }
}
