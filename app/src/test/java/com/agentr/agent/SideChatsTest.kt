package com.agentr.agent

import com.agentr.core.ConversationSearch
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.model.SideChat
import com.agentr.core.settings.AuthMethod
import com.agentr.ui.chat.ChatItem
import com.agentr.ui.chat.buildChatItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SideChatsTest {
    private fun msg(id: String, role: Role, text: String, at: Long, side: String? = null) =
        ChatMessage(id, role, listOf(Part.Text(text)), at, sideChatId = side)

    private val main = listOf(
        msg("u1", Role.USER, "hola", 10), msg("a1", Role.ASSISTANT, "dime", 20),
        msg("u2", Role.USER, "sigue", 50), msg("a2", Role.ASSISTANT, "hecho", 60),
    )
    private val side = SideChat("s", "a1", 30, listOf(msg("q", Role.USER, "¿y esto?", 30), msg("r", Role.ASSISTANT, "esto es", 40)))
    private fun conversation(messages: List<ChatMessage> = main, trim: String? = null) =
        Conversation("c", "c", 0, 0, messages = messages, trimBeforeId = trim, sideChats = listOf(side))

    @Test fun knowsTheConversationUpToWhereItStarted() {
        assertEquals(listOf("u1", "a1", "q", "r"), SideChats.context(conversation(), side, AuthMethod.CLAUDE_OAUTH).map { it.id })
        // The message it started after was dropped (an edit, a regenerated answer): its place comes from the time.
        assertEquals(listOf("u1", "q", "r"), SideChats.context(conversation(main - main[1]), side, AuthMethod.CLAUDE_OAUTH).map { it.id })
    }

    @Test fun trimsWhatTheMainOneTrimmedLater() {
        val tool = ChatMessage("t1", Role.TOOL, listOf(Part.ToolResult("1", "run_shell", "x".repeat(5_000))), 15)
        val messages = listOf(main[0], tool) + main.drop(1)
        fun size(trim: String?) = (SideChats.context(conversation(messages, trim), side, AuthMethod.CLAUDE_OAUTH)[1].parts[0] as Part.ToolResult).content.length
        assertEquals(5_000, size(null))
        assertTrue(size("a2") < 200)
    }

    @Test fun noticeGoesInTheUsersLastMessage() {
        val out = SideChats.withNotice(main, "NOTICE")
        assertTrue(out[2].text.endsWith("NOTICE"))
        assertEquals(main - main[2], out - out[2])
    }

    @Test fun onlyTheNewPartIsDeliveredAgain() {
        assertTrue(SideChats.canDeliver(side))
        assertEquals("USER: ¿y esto?\n\nASSISTANT: esto es", SideChats.transcript(SideChats.undelivered(side)))
        val delivered = side.copy(deliveredUpTo = "r")
        assertFalse(SideChats.canDeliver(delivered))
        val more = delivered.copy(messages = delivered.messages + msg("q2", Role.USER, "¿más?", 70))
        assertFalse("nothing answered yet", SideChats.canDeliver(more))
        assertEquals(listOf("q2"), SideChats.undelivered(more).map { it.id })
    }

    @Test fun shownWhereItStartedAndWhereItWasDelivered() {
        val messages = main + msg("d", Role.USER, "long text for the agent", 80, side = "s")
        val items = buildChatItems(messages, sideChats = listOf(side))
        val at = items.indexOfFirst { it is ChatItem.Side }
        assertTrue("after the turn it started in", items[at - 1] is ChatItem.TurnFooter && (items[at + 1] as ChatItem.User).message.id == "u2")
        assertEquals("s", (items.last() as ChatItem.SideDelivered).side?.id)
        assertEquals(SideChats.DELIVERED, SideChats.visibleText(messages.last()))
    }

    @Test fun searchReadsItButNotItsDelivery() {
        val c = conversation(main + msg("d", Role.USER, "text for the agent", 80, side = "s"))
        assertEquals(1, ConversationSearch.search(listOf(c), "esto es").size)
        assertEquals(0, ConversationSearch.search(listOf(c), "for the agent").size)
    }
}
