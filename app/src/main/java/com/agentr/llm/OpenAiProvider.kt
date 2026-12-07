package com.agentr.llm

import com.agentr.core.AppJson
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.model.ToolStatus
import com.agentr.core.model.Usage
import com.agentr.core.settings.ReasoningLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * OpenAI Responses API, used both for API keys (api.openai.com/v1/responses) and for ChatGPT
 * subscriptions through the Codex backend (chatgpt.com/backend-api/codex/responses).
 * Stateless: store=false and the full history is replayed each turn, including encrypted reasoning.
 */
class OpenAiProvider(
    private val http: OkHttpClient,
    private val url: String,
    private val codex: Boolean,
    private val headers: suspend (LlmRequest) -> Map<String, String>,
    private val onResponse: (Response) -> Unit = {},
) : LlmProvider {
    override val tag = TAG

    override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
        val builder = Request.Builder().url(url).post(buildBody(request).toBody())
            .header("Accept", "text/event-stream")
        headers(request).forEach { (k, v) -> builder.header(k, v) }

        val parts = mutableListOf<Part>()
        var usage: Usage? = null
        var summaryIndex = -1
        var incomplete: String? = null

        http.sse(builder.build(), onResponse).collect { ev ->
            if (ev.data == "[DONE]") return@collect
            val obj = runCatching { AppJson.parseToJsonElement(ev.data).jsonObject }.getOrNull() ?: return@collect
            when (obj.str("type") ?: ev.event) {
                "response.output_text.delta" -> obj.str("delta")?.let { emit(LlmEvent.TextDelta(it)) }
                "response.reasoning_summary_text.delta" -> {
                    val idx = obj["summary_index"]?.jsonPrimitive?.intOrNull ?: 0
                    if (summaryIndex >= 0 && idx != summaryIndex) emit(LlmEvent.ReasoningDelta("\n\n"))
                    summaryIndex = idx
                    obj.str("delta")?.let { emit(LlmEvent.ReasoningDelta(it)) }
                }
                "response.output_item.added" -> summaryIndex = -1
                "response.output_item.done" -> obj["item"]?.jsonObject?.let { parts += itemToParts(it) }
                "response.completed", "response.done", "response.incomplete" -> {
                    val resp = obj["response"]?.jsonObject
                    usage = resp?.get("usage")?.jsonObject?.let(::parseUsage)
                    incomplete = resp?.get("incomplete_details")?.let { (it as? JsonObject)?.str("reason") }
                }
                "response.failed" -> {
                    val err = obj["response"]?.jsonObject?.get("error") as? JsonObject
                    throw LlmException(err?.str("message") ?: "La respuesta del modelo falló", retryable = err?.str("code") == "server_error")
                }
                "error" -> {
                    val err = (obj["error"] as? JsonObject) ?: obj
                    val code = err.str("code") ?: err.str("type")
                    throw LlmException(
                        err.str("message") ?: "Error del modelo",
                        retryable = code in setOf("rate_limit_exceeded", "server_error", "overloaded", "server_is_overloaded"),
                    )
                }
            }
        }
        if (incomplete == "max_output_tokens" && parts.none { it is Part.ToolCall }) {
            parts += Part.Text("\n\n_(Respuesta cortada: se alcanzó el máximo de tokens de salida)_")
        }
        emit(LlmEvent.Completed(parts, usage))
    }

    private fun itemToParts(item: JsonObject): List<Part> = when (item.str("type")) {
        "message" -> {
            val text = item["content"]?.jsonArray.orEmpty().joinToString("") { c ->
                val o = c.jsonObject
                when (o.str("type")) {
                    "output_text" -> o.str("text").orEmpty()
                    "refusal" -> o.str("refusal").orEmpty()
                    else -> ""
                }
            }
            if (text.isEmpty()) emptyList() else listOf(Part.Text(text))
        }
        "reasoning" -> {
            val summary = item["summary"]?.jsonArray.orEmpty().joinToString("\n\n") { it.jsonObject.str("text").orEmpty() }
            listOf(Part.Reasoning(summary, TAG, item.toString()))
        }
        "function_call" -> listOf(
            Part.ToolCall(item.str("call_id") ?: item.str("id").orEmpty(), item.str("name").orEmpty(), item.str("arguments") ?: "{}")
        )
        else -> emptyList()
    }

    private fun parseUsage(u: JsonObject) = Usage(
        inputTokens = u["input_tokens"]?.jsonPrimitive?.longOrNull ?: 0,
        outputTokens = u["output_tokens"]?.jsonPrimitive?.longOrNull ?: 0,
        cachedTokens = (u["input_tokens_details"] as? JsonObject)?.get("cached_tokens")?.jsonPrimitive?.longOrNull ?: 0,
    )

    internal fun buildBody(r: LlmRequest): JsonObject = buildJsonObject {
        put("model", r.model)
        put("instructions", r.system)
        put("input", buildInput(r.messages, r.maxImages, compactionTrigger = false))
        if (r.tools.isNotEmpty()) {
            putJsonArray("tools") {
                r.tools.forEach { t ->
                    addJsonObject {
                        put("type", "function")
                        put("name", t.name)
                        put("description", t.description)
                        put("parameters", t.parameters)
                        put("strict", false)
                    }
                }
            }
            put("tool_choice", "auto")
            put("parallel_tool_calls", true)
        }
        put("store", false)
        put("stream", true)
        if (r.reasoning != null) {
            putJsonObject("reasoning") {
                put("effort", effort(r.reasoning))
                if (r.reasoning != ReasoningLevel.OFF) put("summary", "auto")
            }
            putJsonArray("include") { add("reasoning.encrypted_content") }
        }
        put("prompt_cache_key", r.sessionId)
        if (!codex) put("max_output_tokens", r.maxOutputTokens)
    }

    /**
     * Codex remote compaction: the history plus a terminal `compaction_trigger` item; the stream
     * returns a `compaction` item (encrypted) that replaces that history in later requests.
     * Returns the item JSON, or null when the backend produced none.
     */
    suspend fun compact(request: LlmRequest): String? {
        val body = buildJsonObject {
            put("model", request.model)
            put("instructions", request.system)
            put("input", buildInput(request.messages, request.maxImages, compactionTrigger = true))
            put("store", false)
            put("stream", true)
            put("prompt_cache_key", request.sessionId)
        }
        val builder = Request.Builder().url(url).post(body.toBody()).header("Accept", "text/event-stream")
        headers(request).forEach { (k, v) -> builder.header(k, v) }
        var item: JsonObject? = null
        http.sse(builder.build(), onResponse).collect { ev ->
            val obj = runCatching { AppJson.parseToJsonElement(ev.data).jsonObject }.getOrNull() ?: return@collect
            when (obj.str("type") ?: ev.event) {
                "response.output_item.done" -> (obj["item"] as? JsonObject)
                    ?.takeIf { it.str("type") == "compaction" && it["encrypted_content"] != null }
                    ?.let { item = it }
                "response.failed", "error" -> {
                    val err = (obj["response"] as? JsonObject)?.get("error") as? JsonObject ?: (obj["error"] as? JsonObject) ?: obj
                    throw LlmException(err.str("message") ?: "La compactación falló")
                }
            }
        }
        return item?.let { JsonObject(it - "id" - "status").toString() }
    }

    private fun buildInput(history: List<ChatMessage>, maxImages: Int, compactionTrigger: Boolean): JsonArray {
        val messages = sanitizeHistory(history)
        val budget = ImageBudget(messages, maxImages)
        return buildJsonArray {
            for (m in messages) when (m.role) {
                Role.SUMMARY -> m.parts.filterIsInstance<Part.Summary>().firstOrNull()?.let { s ->
                    val native = s.native?.takeIf { codex }?.let { runCatching { AppJson.parseToJsonElement(it).jsonObject }.getOrNull() }
                    when {
                        native != null -> add(native)
                        s.text.isNotBlank() -> addJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                addJsonObject { put("type", "input_text"); put("text", "$SUMMARY_PREFIX\n\n${s.text}") }
                            }
                        }
                    }
                }
                Role.USER -> addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        for (p in m.parts) when (p) {
                            is Part.Text -> addJsonObject { put("type", "input_text"); put("text", p.text) }
                            is Part.Image -> addImage(budget, p.path)
                            else -> Unit
                        }
                    }
                }
                Role.ASSISTANT -> for (p in m.parts) when (p) {
                    is Part.Reasoning -> if (p.provider == TAG && p.data != null) {
                        runCatching { AppJson.parseToJsonElement(p.data).jsonObject }.getOrNull()
                            ?.takeIf { it["encrypted_content"] != null }
                            ?.let { add(JsonObject(it - "id" - "status")) }
                    }
                    is Part.Text -> if (p.text.isNotBlank()) addJsonObject {
                        put("type", "message")
                        put("role", "assistant")
                        putJsonArray("content") { addJsonObject { put("type", "output_text"); put("text", p.text) } }
                    }
                    is Part.ToolCall -> addJsonObject {
                        put("type", "function_call")
                        put("call_id", p.id)
                        put("name", p.name)
                        put("arguments", p.arguments)
                    }
                    else -> Unit
                }
                Role.TOOL -> {
                    val results = m.parts.filterIsInstance<Part.ToolResult>()
                    for (p in results) addJsonObject {
                        put("type", "function_call_output")
                        put("call_id", p.callId)
                        put("output", toolOutputText(p))
                    }
                    val withImages = results.filter { it.images.isNotEmpty() }
                    if (withImages.isNotEmpty()) addJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            for (p in withImages) {
                                addJsonObject { put("type", "input_text"); put("text", "Image(s) returned by tool ${p.name} (call ${p.callId}):") }
                                p.images.forEach { addImage(budget, it) }
                            }
                        }
                    }
                }
            }
            if (compactionTrigger) addJsonObject { put("type", "compaction_trigger") }
        }
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addImage(budget: ImageBudget, path: String) {
        val data = budget.load(path)
        if (data == null) {
            addJsonObject { put("type", "input_text"); put("text", ImageBudget.OMITTED) }
        } else {
            addJsonObject {
                put("type", "input_image")
                put("image_url", "data:${ImageBudget.mime(path)};base64,$data")
            }
        }
    }

    companion object {
        const val TAG = "openai"

        fun effort(level: ReasoningLevel) = when (level) {
            ReasoningLevel.OFF -> "none"
            ReasoningLevel.MINIMAL -> "minimal"
            ReasoningLevel.LOW -> "low"
            ReasoningLevel.MEDIUM -> "medium"
            ReasoningLevel.HIGH -> "high"
            ReasoningLevel.XHIGH -> "xhigh"
        }
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun toolOutputText(p: Part.ToolResult): String = when (p.status) {
    ToolStatus.DENIED -> "The user denied this action. ${p.content}".trim()
    ToolStatus.CANCELLED -> p.content.ifBlank { "Cancelled." }
    else -> if (p.isError) "ERROR: ${p.content}" else p.content
}
