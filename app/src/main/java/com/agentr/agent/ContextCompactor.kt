package com.agentr.agent

import android.util.Log
import com.agentr.AppGraph
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.settings.AppSettings
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.ReasoningLevel
import com.agentr.llm.ContextView
import com.agentr.llm.LlmEvent
import com.agentr.llm.LlmException
import com.agentr.llm.LlmRequest
import com.agentr.llm.OpenAiProvider
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * Keeps conversations inside the model's context window.
 *
 * 1. Cheap trim: tool results older than the last [KEEP_TOOL_STEPS] tool steps are sent as one-line stubs.
 * 2. Summary: if still too big, everything before the last user message is summarized (Codex native
 *    compaction when available, otherwise a structured summary written by the same model) and stored
 *    as a [Role.SUMMARY] message. The UI keeps showing the full history; requests start at the summary.
 */
class ContextCompactor(private val graph: AppGraph) {

    enum class Mode {
        /** Over the threshold before a model call. */
        AUTO,
        /** "Compactar ahora": summarize even when under the threshold. */
        MANUAL,
        /** The API rejected the request as too long: trim harder and summarize. */
        EMERGENCY,
    }

    fun thresholdTokens(settings: AppSettings, method: AuthMethod, model: String): Long =
        graph.models.contextWindow(method, model).toLong() * settings.compactThresholdPercent.coerceIn(10, 100) / 100

    fun shouldCompact(conversationId: String, settings: AppSettings, method: AuthMethod, model: String): Boolean {
        if (!settings.autoCompact) return false
        val conv = graph.conversations.get(conversationId) ?: return false
        return conv.contextTokens > thresholdTokens(settings, method, model)
    }

    /** Returns true when what the model will receive changed. */
    suspend fun compact(id: String, method: AuthMethod, model: String, settings: AppSettings, mode: Mode): Boolean {
        val conv = graph.conversations.get(id) ?: return false
        val window = graph.models.contextWindow(method, model).toLong()
        val target = if (mode == Mode.EMERGENCY) window / 2 else thresholdTokens(settings, method, model)
        var tokens = conv.contextTokens.takeIf { it > 0 } ?: (estimateTokens(ContextView.build(conv, method)) + REQUEST_OVERHEAD)
        var changed = false

        // 1. Cheap trim of old tool results.
        val msgs = conv.messages
        val keep = if (mode == Mode.EMERGENCY) 1 else KEEP_TOOL_STEPS
        val toolIndices = msgs.indices.filter { msgs[it].role == Role.TOOL }
        if (toolIndices.size > keep) {
            val boundary = toolIndices[toolIndices.size - keep]
            val oldBoundary = conv.trimBeforeId?.let { tid -> msgs.indexOfFirst { it.id == tid } } ?: -1
            if (boundary > oldBoundary) {
                val from = maxOf(oldBoundary, ContextView.summaryIndex(msgs, method) + 1, 0)
                var chars = 0L
                var images = 0
                for (i in from until boundary) {
                    if (msgs[i].role != Role.TOOL) continue
                    msgs[i].parts.forEach { p -> ContextView.savings(p).let { (c, n) -> chars += c; images += n } }
                }
                if (chars > 0 || images > 0) {
                    tokens = (tokens - chars / CHARS_PER_TOKEN - minOf(images, IMAGE_BUDGET) * IMAGE_TOKENS).coerceAtLeast(0)
                    val trimId = msgs[boundary].id
                    val estimate = tokens
                    graph.conversations.update(id, touch = false) { it.copy(trimBeforeId = trimId, contextTokens = estimate) }
                    changed = true
                }
            }
        }
        if (mode == Mode.AUTO && tokens <= target) return changed

        // 2. Summarize everything before the last user message (never splits a tool call from its result).
        val current = graph.conversations.get(id) ?: return changed
        val lastUser = current.messages.indexOfLast { it.role == Role.USER }
        if (lastUser <= 0) return changed
        val head = current.messages.subList(0, lastUser)
        val view = ContextView.build(head, current.trimBeforeId, method)
        if (view.none { it.role == Role.USER || it.role == Role.ASSISTANT }) return changed

        val compacted = head.count { it.role == Role.USER || it.role == Role.ASSISTANT }
        val summary = try {
            nativeSummary(id, method, model, view, compacted) ?: modelSummary(id, method, model, head, current.trimBeforeId, compacted)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Summary failed: ${e.message}")
            if (mode == Mode.AUTO) return changed else throw e
        }

        val summaryTokens = if (summary.text.isNotBlank()) summary.text.length.toLong() / CHARS_PER_TOKEN else NATIVE_SUMMARY_TOKENS
        val estimate = (tokens - estimateTokens(view) + summaryTokens).coerceAtLeast(summaryTokens)
        val anchorId = current.messages[lastUser].id
        val message = ChatMessage(UUID.randomUUID().toString(), Role.SUMMARY, listOf(summary), current.messages[lastUser].createdAt - 1)
        graph.conversations.update(id, touch = false) { c ->
            val idx = c.messages.indexOfFirst { it.id == anchorId }
            if (idx < 0) c else c.copy(messages = c.messages.subList(0, idx) + message + c.messages.subList(idx, c.messages.size), contextTokens = estimate)
        }
        return true
    }

    /** Codex remote compaction; null when not applicable or the backend returned no item. */
    private suspend fun nativeSummary(id: String, method: AuthMethod, model: String, view: List<ChatMessage>, compacted: Int): Part.Summary? {
        if (method != AuthMethod.CODEX_OAUTH) return null
        val provider = graph.providers.direct(method) as? OpenAiProvider ?: return null
        val request = LlmRequest(
            model = model,
            system = COMPACTOR_PROMPT,
            messages = view,
            tools = emptyList(),
            reasoning = null,
            maxOutputTokens = SUMMARY_MAX_TOKENS,
            sessionId = id,
            maxImages = 0,
        )
        return try {
            provider.compact(graph.secrets.hide(request))?.let { Part.Summary(text = "", compactedMessages = compacted, native = it) }
        } catch (e: LlmException) {
            Log.w(TAG, "Codex native compaction failed, using a generic summary: ${e.message}")
            null
        }
    }

    /** Structured summary written by the same model, without tools and with low reasoning. */
    private suspend fun modelSummary(
        id: String, method: AuthMethod, model: String, head: List<ChatMessage>, trimBeforeId: String?, compacted: Int,
    ): Part.Summary {
        val window = graph.models.contextWindow(method, model)
        val transcript = transcript(ContextView.build(head, trimBeforeId, method, readableOnly = true), maxChars = minOf(window * 2L, 600_000L).toInt())
        val request = LlmRequest(
            model = model,
            system = COMPACTOR_PROMPT,
            messages = listOf(ChatMessage("compaction-input", Role.USER, listOf(Part.Text(transcript)), System.currentTimeMillis())),
            tools = emptyList(),
            reasoning = graph.models.effectiveReasoning(method, model, ReasoningLevel.LOW),
            maxOutputTokens = SUMMARY_MAX_TOKENS,
            sessionId = "$id-compaction",
            maxImages = 0,
        )
        var result: LlmEvent.Completed? = null
        graph.providers.create(method).stream(request).collect { if (it is LlmEvent.Completed) result = it }
        val text = result?.parts?.filterIsInstance<Part.Text>()?.joinToString("") { it.text }?.trim().orEmpty()
        if (text.isEmpty()) throw LlmException("El modelo no devolvió ningún resumen")
        return Part.Summary(text = text, compactedMessages = compacted)
    }

    companion object {
        private const val TAG = "ContextCompactor"
        const val KEEP_TOOL_STEPS = 3
        private const val CHARS_PER_TOKEN = 4
        private const val IMAGE_TOKENS = 1_000L
        private const val IMAGE_BUDGET = 4
        private const val REQUEST_OVERHEAD = 8_000L
        private const val NATIVE_SUMMARY_TOKENS = 2_000L
        private const val SUMMARY_MAX_TOKENS = 4_096
        private const val TOOL_RESULT_CHARS = 1_500
        private const val MESSAGE_CHARS = 6_000

        /** The mock server recognizes summary requests by the phrase "conversation compactor". */
        const val COMPACTOR_PROMPT = """You are the conversation compactor of Agentr, an AI agent that operates the user's Android phone.
The user message contains the transcript of the earlier part of a conversation. Write a summary that lets the agent continue the conversation without the transcript.
Write it in the same language the user writes in, as Markdown with these sections (translate the headings):
- User goals
- Decisions and preferences
- Relevant data (names, numbers, dates, file paths, URLs, contacts, IDs — copy them exactly)
- Task status (done, in progress, failed)
- Apps opened and the last known screen state
- Pending items and next steps
Be concise but keep every detail needed to continue. Do not invent anything. Output only the summary."""

        fun estimateTokens(messages: List<ChatMessage>): Long {
            var chars = 0L
            var images = 0
            for (m in messages) for (p in m.parts) when (p) {
                is Part.Text -> chars += p.text.length
                is Part.Image -> images++
                is Part.Reasoning -> chars += p.summary.length
                is Part.ToolCall -> chars += p.name.length + p.arguments.length
                is Part.ToolResult -> { chars += p.content.length; images += p.images.size }
                is Part.Summary -> chars += if (p.text.isNotBlank()) p.text.length.toLong() else NATIVE_SUMMARY_TOKENS * CHARS_PER_TOKEN
            }
            return chars / CHARS_PER_TOKEN + minOf(images, IMAGE_BUDGET) * IMAGE_TOKENS
        }

        /** Plain-text transcript for the summarizer; keeps the start and (mostly) the end when too long. */
        fun transcript(messages: List<ChatMessage>, maxChars: Int): String {
            val sb = StringBuilder()
            for (m in messages) for (p in m.parts) {
                val line = when (p) {
                    is Part.Summary -> p.text.takeIf { it.isNotBlank() }?.let { "[Previous summary]\n$it" }
                    is Part.Text -> when (m.role) {
                        Role.USER -> "[User] ${p.text.clip(MESSAGE_CHARS)}"
                        else -> "[Assistant] ${p.text.clip(MESSAGE_CHARS)}"
                    }
                    is Part.Image -> "[User attached an image]"
                    is Part.ToolCall -> "[Assistant called ${p.name}] ${p.arguments.clip(500)}"
                    is Part.ToolResult -> "[Result of ${p.name}${if (p.isError) ", error" else ""}] ${p.content.clip(TOOL_RESULT_CHARS)}"
                    is Part.Reasoning -> null
                }
                if (line != null) sb.append(line).append("\n\n")
            }
            if (sb.length <= maxChars) return sb.toString()
            val headChars = maxChars / 4
            val tailChars = maxChars - headChars
            return sb.substring(0, headChars) + "\n\n[… ${sb.length - maxChars} characters omitted …]\n\n" + sb.substring(sb.length - tailChars)
        }

        private fun String.clip(max: Int) = if (length <= max) this else take(max) + "… [${length - max} more characters]"
    }
}
