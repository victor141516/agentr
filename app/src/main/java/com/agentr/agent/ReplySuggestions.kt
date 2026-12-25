package com.agentr.agent

import com.agentr.AppGraph
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.ReasoningLevel
import com.agentr.llm.LlmEvent
import com.agentr.llm.LlmRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

/**
 * A suggested next message for the user, written by the conversation's own model (with the lowest reasoning it
 * allows) when a run ends with an answer. The chat shows it as the composer's placeholder; a swipe to the right or a
 * double tap on the empty box writes it in, and the user sends it as usual. A suggestion belongs to the answer it was made for: any newer
 * message in the conversation makes it stale.
 */
class ReplySuggestions(private val graph: AppGraph) {
    data class Suggestion(val afterMessageId: String, val text: String)

    private val _byConversation = MutableStateFlow<Map<String, Suggestion>>(emptyMap())
    val byConversation: StateFlow<Map<String, Suggestion>> = _byConversation.asStateFlow()
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Forgets [conversationId]'s suggestion (the user sent something, or a new run started). */
    fun clear(conversationId: String) {
        jobs.remove(conversationId)?.cancel()
        _byConversation.update { it - conversationId }
    }

    /** The agent finished a run in [conversationId]: suggest what the user might say next. */
    fun generate(conversationId: String) {
        val conversation = graph.conversations.get(conversationId) ?: return
        if (conversation.routineId != null) return
        val last = conversation.messages.lastOrNull() ?: return
        if (last.role != Role.ASSISTANT || last.error != null || last.text.isBlank()) return
        val settings = graph.settings.current
        val method = settings.authMethod ?: return
        val model = settings.modelFor(method)
        jobs.remove(conversationId)?.cancel()
        jobs[conversationId] = graph.scope.launch {
            try {
                val text = withTimeout(30_000) { ask(conversationId, method, model, conversation.messages) }
                    ?.let(::tidy)?.takeIf { it.isNotEmpty() } ?: return@launch
                // Only if nothing happened in the conversation meanwhile.
                if (graph.conversations.get(conversationId)?.messages?.lastOrNull()?.id != last.id) return@launch
                _byConversation.update { it + (conversationId to Suggestion(last.id, text)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A suggestion is a nicety: failures are silent.
            } finally {
                jobs.remove(conversationId, kotlinx.coroutines.currentCoroutineContext()[Job])
            }
        }
    }

    private suspend fun ask(conversationId: String, method: AuthMethod, model: String, messages: List<ChatMessage>): String? {
        val request = LlmRequest(
            model = model,
            system = SYSTEM,
            messages = listOf(
                ChatMessage("suggest", Role.USER, listOf(Part.Text(transcript(messages))), System.currentTimeMillis()),
            ),
            tools = emptyList(),
            reasoning = graph.models.effectiveReasoning(method, model, ReasoningLevel.OFF),
            maxOutputTokens = 2_000,
            sessionId = "$conversationId-suggest",
        )
        var result: LlmEvent.Completed? = null
        graph.providers.create(method).stream(request).collect { if (it is LlmEvent.Completed) result = it }
        return result?.parts?.filterIsInstance<Part.Text>()?.joinToString("") { it.text }
    }

    /** The recent conversation as plain text (no tool calls), newest last, capped in length. */
    private fun transcript(messages: List<ChatMessage>): String {
        val lines = messages.filter { (it.role == Role.USER || it.role == Role.ASSISTANT) && it.text.isNotBlank() }
            .takeLast(MAX_MESSAGES)
            .map { m -> (if (m.role == Role.USER) "USER: " else "ASSISTANT: ") + m.text.trim().take(MAX_MESSAGE_CHARS) }
        var text = lines.joinToString("\n\n")
        if (text.length > MAX_CHARS) text = "…" + text.takeLast(MAX_CHARS)
        return "Conversation so far:\n\n$text\n\nWrite the user's most likely next message."
    }

    private fun tidy(raw: String): String {
        val t = raw.trim().removePrefix("USER:").trim().trim('"', '«', '»', '“', '”').trim()
        return if (t.equals("NONE", ignoreCase = true) || t.length > 300) "" else t
    }

    private companion object {
        const val MAX_MESSAGES = 12
        const val MAX_MESSAGE_CHARS = 2_000
        const val MAX_CHARS = 8_000
        const val SYSTEM =
            "You predict what the user will reply next in a chat with their phone assistant. Answer with only that " +
                "message, as the user would type it: short (usually under 12 words), in the user's language and tone, no " +
                "quotes, no explanation. If the assistant proposed something or asked a question, the reply usually " +
                "accepts or answers it (e.g. \"Sí, hazlo\"). If there is no obvious next message, answer exactly NONE."
    }
}
