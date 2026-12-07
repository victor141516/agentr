package com.agentr.llm

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Usage
import com.agentr.core.settings.ReasoningLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

data class ToolSpec(val name: String, val description: String, val parameters: JsonObject)

data class LlmRequest(
    val model: String,
    val system: String,
    val messages: List<ChatMessage>,
    val tools: List<ToolSpec>,
    /** Null = do not send any reasoning control (model does not support it). */
    val reasoning: ReasoningLevel?,
    val maxOutputTokens: Int,
    /** Stable per conversation; used for prompt caching. */
    val sessionId: String,
    /** Only the most recent N images are sent; older ones become a text placeholder. */
    val maxImages: Int = 4,
)

sealed interface LlmEvent {
    data class TextDelta(val text: String) : LlmEvent
    data class ReasoningDelta(val text: String) : LlmEvent
    /** Final content of the assistant turn, in order. */
    data class Completed(val parts: List<Part>, val usage: Usage?) : LlmEvent
}

interface LlmProvider {
    /** Provider tag stored in Part.Reasoning so reasoning items are only replayed to the same API. */
    val tag: String
    fun stream(request: LlmRequest): Flow<LlmEvent>
}

class LlmException(
    message: String,
    val status: Int? = null,
    /** Worth retrying after a delay (rate limits, overload, network). */
    val retryable: Boolean = false,
    /** Credentials rejected: refresh/re-login needed. */
    val unauthorized: Boolean = false,
    val retryAfterMs: Long? = null,
) : Exception(message)
