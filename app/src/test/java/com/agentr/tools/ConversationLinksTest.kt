package com.agentr.tools

import com.agentr.core.model.Part
import com.agentr.tools.history.ConversationLink
import com.agentr.tools.history.ConversationLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLinksTest {
    private val a = "11111111-2222-3333-4444-555555555555"
    private val b = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    private fun links(tool: String, content: String, args: String = "{}", error: Boolean = false) =
        ConversationLinks.of(Part.ToolCall("1", tool, args), Part.ToolResult("1", tool, content, isError = error))

    @Test fun searchResultsWithTheirFirstSnippet() {
        val text = "[$a] Tortilla — updated 2026-12-30 — 4 messages (#0-#3) — title matches\n  #1 Agentr: Con huevos y [$b]\n  #2 User: vale\n  … 3 more matches\n" +
            "[$b] Otra — updated 2026-12-29 — 2 messages (#0-#1)"
        assertEquals(listOf(ConversationLink(a, "Con huevos y [$b]"), ConversationLink(b)), links("search_conversations", text))
    }

    @Test fun safeModeNamesHiddenOnesById() {
        val text = "1 not-clean conversation(s) also match; … went into a box: box:box_0123456789abcdef0123. Use quarantine_ask on it (e.g. a choice among these ids: $b) to find it."
        assertEquals(listOf(ConversationLink(b)), links("search_conversations", text))
    }

    @Test fun otherToolsAndErrors() {
        assertEquals(listOf(ConversationLink(a)), links("read_conversation", "[$b] …", """{"id":"$a"}"""))
        assertEquals(listOf(ConversationLink(a)), links("create_conversation", "Created [$a] \"x\"."))
        assertTrue(links("search_conversations", "No conversation mentions \"x\".").isEmpty())
        assertTrue(links("read_conversation", "No conversation", """{"id":"$a"}""", error = true).isEmpty())
        assertTrue(links("run_shell", a).isEmpty())
    }

    @Test fun cardsShownByTheAgent() {
        val call = Part.ToolCall("1", ConversationLinks.SHOW, """{"conversations":[{"id":"$a","summary":"La receta"},{"id":"$a"},{"summary":"sin id"}]}""")
        assertEquals(listOf(ConversationLink(a, "La receta")), ConversationLinks.shown(call, Part.ToolResult("1", call.name, "ok")))
        assertTrue(ConversationLinks.shown(call, Part.ToolResult("1", call.name, "no", isError = true)).isEmpty())
        assertTrue(ConversationLinks.shown(call, null).isEmpty())
    }
}
