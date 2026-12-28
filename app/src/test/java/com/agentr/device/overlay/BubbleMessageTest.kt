package com.agentr.device.overlay

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.safety.SafePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BubbleMessageTest {
    private fun msg(id: String, role: Role, text: String = "") =
        ChatMessage(id, role, if (text.isEmpty()) emptyList() else listOf(Part.Text(text)), 0)

    @Test fun latestMessageOfTheTurn() {
        val turn = listOf(msg("u1", Role.USER, "hi"), msg("a1", Role.ASSISTANT, "one"), msg("t1", Role.TOOL))
        assertEquals("a1", BubbleMessage.latest(turn)?.id)
        // A step with only tools has nothing to show, and the previous message is not repeated.
        assertNull(BubbleMessage.latest(turn + msg("a2", Role.ASSISTANT)))
        // A new turn does not show the previous answer.
        assertNull(BubbleMessage.latest(turn + msg("u2", Role.USER, "again")))
        assertNull(BubbleMessage.latest(emptyList()))
    }

    @Test fun untrustedPiecesAreKeptApart() {
        val s = SafePolicy.DIRTY_START
        val e = SafePolicy.DIRTY_END
        assertEquals(listOf("From " to false, "ACME" to true, "." to false), BubbleMessage("m", "From ${s}ACME$e.").pieces())
        // Cut in the middle of a value: still untrusted.
        assertEquals(listOf("ACM" to true), BubbleMessage("m", "${s}ACM").pieces())
        assertEquals(listOf("plain" to false), BubbleMessage("m", "plain").pieces())
    }
}
