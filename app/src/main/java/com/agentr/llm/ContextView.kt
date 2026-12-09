package com.agentr.llm

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.settings.AuthMethod

/** Lead-in of the text a summary is sent with; the model and the mock server recognize it. */
const val SUMMARY_PREFIX = "Summary of the earlier part of this conversation (older messages were compacted to save context):"

/**
 * What the model sees of a conversation: the latest usable summary replaces every message before
 * it, and tool results before [Conversation.trimBeforeId] become one-line stubs.
 */
object ContextView {

    fun build(conversation: Conversation, method: AuthMethod): List<ChatMessage> =
        build(conversation.messages, conversation.trimBeforeId, method)

    /** [readableOnly] ignores encrypted summaries (for building a text transcript). */
    fun build(messages: List<ChatMessage>, trimBeforeId: String?, method: AuthMethod, readableOnly: Boolean = false): List<ChatMessage> {
        val s = messages.indexOfLast { it.role == Role.SUMMARY && usable(it, method, readableOnly) }
        val base = if (s < 0) {
            messages.filter { it.role != Role.SUMMARY }
        } else {
            listOf(messages[s]) + messages.subList(s + 1, messages.size).filter { it.role != Role.SUMMARY }
        }
        val trimIndex = trimBeforeId?.let { id -> base.indexOfFirst { it.id == id } } ?: -1
        if (trimIndex <= 0) return base
        return base.mapIndexed { i, m -> if (i < trimIndex && m.role == Role.TOOL) m.copy(parts = m.parts.map(::stub)) else m }
    }

    /** A Codex-native (encrypted) summary only works with the Codex backend; readable ones work anywhere. */
    fun usable(message: ChatMessage, method: AuthMethod, readableOnly: Boolean = false): Boolean {
        val summary = message.parts.filterIsInstance<Part.Summary>().firstOrNull() ?: return false
        return summary.text.isNotBlank() || (!readableOnly && summary.native != null && method == AuthMethod.CODEX_OAUTH)
    }

    /** Index of the summary the request for [method] starts from, or -1. */
    fun summaryIndex(messages: List<ChatMessage>, method: AuthMethod) =
        messages.indexOfLast { it.role == Role.SUMMARY && usable(it, method) }

    fun stub(part: Part): Part {
        if (part !is Part.ToolResult || part.content.length <= STUB_MIN_CHARS && part.images.isEmpty()) return part
        // Loaded skill instructions are durable guidance: never trimmed (Agent Skills client guide, step 5).
        if (part.content.startsWith(com.agentr.tools.skills.SKILL_CONTENT_TAG)) return part
        val size = if (part.content.length >= 1000) "%.1fk".format(java.util.Locale.ROOT, part.content.length / 1000.0) else part.content.length.toString()
        val images = if (part.images.isEmpty()) "" else ", ${part.images.size} imagen(es)"
        return part.copy(content = "[resultado de ${part.name} omitido: $size caracteres$images]", images = emptyList())
    }

    /** Characters a stub saves, and images it drops, for token estimates. */
    fun savings(part: Part): Pair<Int, Int> {
        val stubbed = stub(part)
        if (stubbed === part || part !is Part.ToolResult) return 0 to 0
        return (part.content.length - (stubbed as Part.ToolResult).content.length).coerceAtLeast(0) to part.images.size
    }

    private const val STUB_MIN_CHARS = 200
}
