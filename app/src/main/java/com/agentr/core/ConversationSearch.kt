package com.agentr.core

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import com.agentr.core.model.Role
import java.text.Normalizer

/**
 * Text search in the conversations, for the user's search boxes: titles, the working folder's name and what the user and
 * the agent said to each other. Never tool calls, their results or reasoning. Pure rules, unit-tested.
 */
object ConversationSearch {
    /** Starts the messages the app sends in the user's place: they are not the user's words. */
    const val AUTOMATIC = "[Aviso automático de Agentr, no lo ha dicho el usuario]"

    data class Hit(
        val conversation: Conversation,
        /** Name of the working folder, when it matches. */
        val folder: String? = null,
        /** Excerpt around the latest matching message, when there is one. */
        val snippet: String? = null,
        val fromUser: Boolean = false,
    )

    /** The conversations that contain [query], in the order given. Case, accents and line breaks do not matter. */
    fun search(conversations: List<Conversation>, query: String): List<Hit> {
        val q = fold(query).trim()
        if (q.isEmpty()) return emptyList()
        return conversations.mapNotNull { c ->
            val folder = folderOf(c)?.takeIf { q in fold(it) }
            var snippet: String? = null
            // The side conversations were said too; their delivery only repeats them.
            val message = (c.sideChats.flatMap { it.messages } + c.messages).asReversed().firstOrNull { m ->
                snippet = snippet(visibleText(m), q, before = 30, after = 120)
                snippet != null
            }
            if (message == null && folder == null && q !in fold(c.title)) null
            else Hit(c, folder, snippet, message?.role == Role.USER)
        }
    }

    fun folderOf(c: Conversation): String? = c.workingDirectory?.trimEnd('/')?.substringAfterLast('/')?.ifEmpty { null }

    private fun visibleText(m: ChatMessage): String = when (m.role) {
        Role.USER -> m.text.takeUnless { it.startsWith(AUTOMATIC) || m.sideChatId != null }.orEmpty()
        Role.ASSISTANT -> m.text
        Role.TOOL, Role.SUMMARY -> ""
    }

    /** A one-line excerpt of [text] around the first match of [query] (already folded), or null. */
    fun snippet(text: String, query: String, before: Int = 80, after: Int = 80): String? {
        if (text.isBlank()) return null
        val source = composed(text)
        val at = fold(source).indexOf(query)
        if (at < 0) return null
        val start = (at - before).coerceAtLeast(0)
        val end = (at + query.length + after).coerceAtMost(source.length)
        return (if (start > 0) "…" else "") + source.substring(start, end).replace(SPACES, " ").trim() + if (end < source.length) "…" else ""
    }

    /** Lower case, without accents and with plain spaces: one character for each one of [composed] text. */
    fun fold(text: String): String {
        val s = composed(text)
        return String(CharArray(s.length) { i -> s[i].let { if (it.code < TABLE.size) TABLE[it.code] else foldChar(it) } })
    }

    private fun composed(text: String) =
        if (Normalizer.isNormalized(text, Normalizer.Form.NFC)) text else Normalizer.normalize(text, Normalizer.Form.NFC)

    private fun foldChar(c: Char): Char = when {
        c.isWhitespace() -> ' '
        c.isSurrogate() -> c
        else -> Normalizer.normalize(c.toString(), Normalizer.Form.NFD).first().lowercaseChar()
    }

    private val SPACES = Regex("\\s+")
    private val TABLE = CharArray(0x250) { foldChar(it.toChar()) }
}
