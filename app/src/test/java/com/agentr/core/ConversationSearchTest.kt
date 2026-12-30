package com.agentr.core

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationSearchTest {
    private fun msg(role: Role, vararg parts: Part) = ChatMessage("m", role, parts.toList(), 0)
    private fun conversation(title: String, vararg messages: ChatMessage, dir: String? = null) =
        Conversation(title, title, 0, 0, messages = messages.toList(), workingDirectory = dir)

    private fun found(query: String, vararg c: Conversation) = ConversationSearch.search(c.toList(), query).map { it.conversation.title }

    @Test fun findsTitlesFoldersAndWhatWasSaid() {
        val a = conversation("Recetas", msg(Role.USER, Part.Text("¿Cómo hago una tortilla?")), msg(Role.ASSISTANT, Part.Text("Con *huevos* y\npatatas.")))
        val b = conversation("Trabajo", dir = "/root/apps/agentr/")
        assertEquals(listOf("Recetas"), found("RECETAS", a, b))
        assertEquals(listOf("Recetas"), found("como hago", a, b))
        assertEquals("line breaks do not matter", listOf("Recetas"), found("y patatas", a, b))
        assertEquals(listOf("Trabajo"), found("agentr", a, b))
        assertEquals("only the folder's name", emptyList<String>(), found("apps", a, b))
        assertEquals(emptyList<String>(), found("  ", a, b))
    }

    @Test fun ignoresToolsReasoningSummariesAndNotices() {
        val c = conversation(
            "Otra",
            msg(Role.USER, Part.Text(ConversationSearch.AUTOMATIC + " Ha terminado secreto.txt")),
            msg(Role.ASSISTANT, Part.Reasoning("secreto.txt", "x"), Part.ToolCall("1", "read_file", """{"path":"secreto.txt"}""")),
            msg(Role.TOOL, Part.ToolResult("1", "read_file", "secreto.txt")),
            msg(Role.SUMMARY, Part.Summary("secreto.txt", 3)),
        )
        assertEquals(emptyList<String>(), found("secreto", c))
    }

    @Test fun showsTheLatestMatch() {
        val c = conversation("x", msg(Role.USER, Part.Text("barco uno")), msg(Role.ASSISTANT, Part.Text("a".repeat(100) + " BARCO dos")), msg(Role.USER, Part.Text("nada")))
        val hit = ConversationSearch.search(listOf(c), "barco").single()
        assertTrue(hit.snippet!!, hit.snippet!!.startsWith("…") && hit.snippet!!.endsWith("BARCO dos"))
        assertEquals(false, hit.fromUser)
        assertNull(hit.folder)
    }

    @Test fun foldingKeepsTheLength() {
        val text = "ÁÉ ñandú\t😀 İ"
        assertEquals(text.length, ConversationSearch.fold(text).length)
        assertEquals("ae nandu", ConversationSearch.fold("ÁÉ ñandú"))
        // Accents written as separate characters are found too.
        assertEquals("cafe", ConversationSearch.fold("cafe\u0301"))
    }
}
