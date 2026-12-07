package com.agentr.llm

import com.agentr.core.AppJson
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.model.Usage
import com.agentr.core.settings.ReasoningLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import com.agentr.auth.ClaudeCodeVersion
import java.security.MessageDigest

/**
 * Anthropic Messages API. With [oauth] the request mimics Claude Code (identity system block,
 * billing header, beta flags, MCP-style tool names) as required for subscription tokens.
 */
class AnthropicProvider(
    private val http: OkHttpClient,
    private val baseUrl: String,
    private val oauth: Boolean,
    private val headers: suspend (LlmRequest) -> Map<String, String>,
    /** Version identity for subscription requests; null for API keys. */
    private val claudeCode: ClaudeCodeVersion? = null,
) : LlmProvider {
    override val tag = TAG

    private enum class ThinkingMode { NONE, BUDGET, ADAPTIVE }

    override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
        claudeCode?.refreshIfStale()
        try {
            streamWithFallback(request)
        } catch (e: LlmException) {
            // "Use Claude Code X.Y.Z or later": raise the version we identify as and retry once.
            if (claudeCode == null || e.status != 400 || !claudeCode.learnFromError(e.message.orEmpty())) throw e
            streamWithFallback(request)
        }
    }

    private suspend fun FlowCollector<LlmEvent>.streamWithFallback(request: LlmRequest) {
        val wanted = thinkingMode(request)
        try {
            run(request, wanted)
        } catch (e: LlmException) {
            // Models disagree on thinking parameters; fall back once to the other shape.
            val thinkingError = e.status == 400 && THINKING_ERROR.containsMatchIn(e.message.orEmpty())
            if (!thinkingError || wanted == ThinkingMode.NONE) throw e
            run(request, if (wanted == ThinkingMode.ADAPTIVE) ThinkingMode.BUDGET else ThinkingMode.NONE)
        }
    }

    private suspend fun FlowCollector<LlmEvent>.run(r: LlmRequest, mode: ThinkingMode) {
        val url = "$baseUrl/v1/messages" + if (oauth) "?beta=true" else ""
        val betas = buildList {
            if (oauth) { add("claude-code-20250219"); add("oauth-2025-04-20") }
            when (mode) {
                ThinkingMode.BUDGET -> add("interleaved-thinking-2025-05-14")
                ThinkingMode.ADAPTIVE -> { add("adaptive-thinking-2026-01-28"); add("effort-2025-11-24") }
                ThinkingMode.NONE -> Unit
            }
        }
        val builder = Request.Builder().url(url).post(buildBody(r, mode).toBody())
            .header("anthropic-version", "2023-06-01")
            .header("Accept", "text/event-stream")
        if (betas.isNotEmpty()) builder.header("anthropic-beta", betas.joinToString(","))
        headers(r).forEach { (k, v) -> builder.header(k, v) }

        val blocks = sortedMapOf<Int, Block>()
        var usage = Usage()
        var stopReason: String? = null

        http.sse(builder.build()).collect { ev ->
            val obj = runCatching { AppJson.parseToJsonElement(ev.data).jsonObject }.getOrNull() ?: return@collect
            when (obj.str("type")) {
                "message_start" -> (obj["message"] as? JsonObject)?.get("usage")?.let { u ->
                    val o = u.jsonObject
                    usage = usage.copy(
                        inputTokens = o.long("input_tokens") + o.long("cache_read_input_tokens") + o.long("cache_creation_input_tokens"),
                        cachedTokens = o.long("cache_read_input_tokens"),
                        outputTokens = o.long("output_tokens"),
                    )
                }
                "content_block_start" -> {
                    val idx = obj["index"]?.jsonPrimitive?.intOrNull ?: return@collect
                    val cb = obj["content_block"]?.jsonObject ?: return@collect
                    blocks[idx] = Block(cb.str("type").orEmpty(), cb).also { b ->
                        cb.str("text")?.let { if (it.isNotEmpty()) { b.text.append(it); emit(LlmEvent.TextDelta(it)) } }
                    }
                }
                "content_block_delta" -> {
                    val b = blocks[obj["index"]?.jsonPrimitive?.intOrNull ?: return@collect] ?: return@collect
                    val d = obj["delta"]?.jsonObject ?: return@collect
                    when (d.str("type")) {
                        "text_delta" -> d.str("text")?.let { b.text.append(it); emit(LlmEvent.TextDelta(it)) }
                        "thinking_delta" -> d.str("thinking")?.let { b.text.append(it); emit(LlmEvent.ReasoningDelta(it)) }
                        "signature_delta" -> d.str("signature")?.let { b.signature.append(it) }
                        "input_json_delta" -> d.str("partial_json")?.let { b.json.append(it) }
                    }
                }
                "message_delta" -> {
                    (obj["delta"] as? JsonObject)?.str("stop_reason")?.let { stopReason = it }
                    (obj["usage"] as? JsonObject)?.let { u -> usage = usage.copy(outputTokens = u.long("output_tokens")) }
                }
                "error" -> {
                    val err = obj["error"]?.jsonObject
                    val type = err?.str("type")
                    throw LlmException(
                        err?.str("message") ?: "Error del modelo",
                        retryable = type in setOf("overloaded_error", "api_error", "rate_limit_error"),
                    )
                }
            }
        }

        val parts = blocks.values.mapNotNull { it.toPart() }.toMutableList()
        if (stopReason == "max_tokens" && parts.none { it is Part.ToolCall }) {
            parts += Part.Text("\n\n_(Respuesta cortada: se alcanzó el máximo de tokens de salida)_")
        }
        emit(LlmEvent.Completed(parts, usage))
    }

    private inner class Block(val type: String, val start: JsonObject) {
        val text = StringBuilder()
        val signature = StringBuilder()
        val json = StringBuilder()

        fun toPart(): Part? = when (type) {
            "text" -> text.toString().takeIf { it.isNotEmpty() }?.let { Part.Text(it) }
            "thinking" -> Part.Reasoning(text.toString(), TAG, buildJsonObject {
                put("type", "thinking"); put("thinking", text.toString()); put("signature", signature.toString())
            }.toString())
            "redacted_thinking" -> Part.Reasoning("", TAG, start.toString())
            "tool_use" -> Part.ToolCall(
                start.str("id").orEmpty(),
                unprefix(start.str("name").orEmpty()),
                json.toString().ifBlank { "{}" },
            )
            else -> null
        }
    }

    private fun thinkingMode(r: LlmRequest): ThinkingMode = when {
        r.reasoning == null || r.reasoning == ReasoningLevel.OFF -> ThinkingMode.NONE
        supportsAdaptive(r.model) -> ThinkingMode.ADAPTIVE
        else -> ThinkingMode.BUDGET
    }

    private fun buildBody(r: LlmRequest, mode: ThinkingMode): JsonObject = buildJsonObject {
        put("model", r.model)
        val budget = budgetTokens(r.reasoning)
        put("max_tokens", if (mode == ThinkingMode.BUDGET) maxOf(r.maxOutputTokens, budget + 4096) else r.maxOutputTokens)
        put("stream", true)
        val messages = buildMessages(r.messages, r.maxImages)
        putJsonArray("system") {
            if (oauth) {
                addJsonObject { put("type", "text"); put("text", billingHeader(firstUserText(messages))) }
                addJsonObject { put("type", "text"); put("text", CLAUDE_CODE_IDENTITY) }
            }
            addJsonObject {
                put("type", "text"); put("text", r.system)
                putJsonObject("cache_control") { put("type", "ephemeral") }
            }
        }
        put("messages", messages)
        if (r.tools.isNotEmpty()) putJsonArray("tools") {
            r.tools.forEach { t ->
                addJsonObject {
                    put("name", prefix(t.name)); put("description", t.description); put("input_schema", t.parameters)
                }
            }
        }
        when (mode) {
            ThinkingMode.BUDGET -> putJsonObject("thinking") { put("type", "enabled"); put("budget_tokens", budget) }
            ThinkingMode.ADAPTIVE -> {
                putJsonObject("thinking") { put("type", "adaptive") }
                putJsonObject("output_config") { put("effort", adaptiveEffort(r.model, r.reasoning!!)) }
            }
            ThinkingMode.NONE -> Unit
        }
        if (oauth) putJsonObject("metadata") { put("user_id", "user_${sha256(r.sessionId).take(64)}_account__session_${r.sessionId}") }
    }

    private fun buildMessages(history: List<ChatMessage>, maxImages: Int): JsonArray {
        val messages = sanitizeHistory(history)
        val budget = ImageBudget(messages, maxImages)
        // Build (role, blocks) then merge consecutive turns of the same role.
        val turns = mutableListOf<Pair<String, MutableList<JsonElement>>>()
        fun push(role: String, blocks: List<JsonElement>) {
            if (blocks.isEmpty()) return
            val last = turns.lastOrNull()
            if (last != null && last.first == role) last.second += blocks else turns += role to blocks.toMutableList()
        }
        for (m in messages) when (m.role) {
            Role.SUMMARY -> push("user", m.parts.filterIsInstance<Part.Summary>().filter { it.text.isNotBlank() }
                .map { textBlock("$SUMMARY_PREFIX\n\n${it.text}") })
            Role.USER -> push("user", m.parts.mapNotNull { p ->
                when (p) {
                    is Part.Text -> textBlock(p.text)
                    is Part.Image -> imageBlock(budget, p.path)
                    else -> null
                }
            })
            Role.ASSISTANT -> push("assistant", m.parts.mapNotNull { p ->
                when (p) {
                    is Part.Reasoning -> if (p.provider == TAG && p.data != null) runCatching { AppJson.parseToJsonElement(p.data) }.getOrNull() else null
                    is Part.Text -> p.text.takeIf { it.isNotBlank() }?.let(::textBlock)
                    is Part.ToolCall -> buildJsonObject {
                        put("type", "tool_use"); put("id", p.id); put("name", prefix(p.name))
                        put("input", runCatching { AppJson.parseToJsonElement(p.arguments).jsonObject }.getOrDefault(JsonObject(emptyMap())))
                    }
                    else -> null
                }
            }.ifEmpty { listOf(textBlock("…")) })
            Role.TOOL -> push("user", m.parts.filterIsInstance<Part.ToolResult>().map { p ->
                buildJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", p.callId)
                    putJsonArray("content") {
                        add(textBlock(toolOutputText(p).ifBlank { "(empty)" }))
                        p.images.forEach { add(imageBlock(budget, it)) }
                    }
                    if (p.isError) put("is_error", true)
                }
            })
        }
        // Cache the conversation prefix up to the newest block.
        val lastTurn = turns.lastOrNull()
        if (lastTurn != null) {
            val i = lastTurn.second.lastIndex
            val blk = lastTurn.second[i] as? JsonObject
            if (blk != null && blk.str("type") in setOf("text", "tool_result", "image")) {
                lastTurn.second[i] = JsonObject(blk + ("cache_control" to buildJsonObject { put("type", "ephemeral") }))
            }
        }
        return buildJsonArray {
            turns.forEach { (role, blocks) -> addJsonObject { put("role", role); put("content", JsonArray(blocks)) } }
        }
    }

    private fun textBlock(text: String) = buildJsonObject { put("type", "text"); put("text", text) }

    private fun imageBlock(budget: ImageBudget, path: String): JsonObject {
        val data = budget.load(path) ?: return textBlock(ImageBudget.OMITTED)
        return buildJsonObject {
            put("type", "image")
            putJsonObject("source") { put("type", "base64"); put("media_type", ImageBudget.mime(path)); put("data", data) }
        }
    }

    private fun prefix(name: String) = if (oauth) "$OAUTH_TOOL_PREFIX$name" else name
    private fun unprefix(name: String) = name.removePrefix(OAUTH_TOOL_PREFIX)

    /** Text of the first text block of the first user message, as sent. */
    private fun firstUserText(messages: JsonArray): String {
        val first = messages.firstOrNull { (it as? JsonObject)?.str("role") == "user" } as? JsonObject ?: return ""
        return (first["content"] as? JsonArray)?.firstNotNullOfOrNull { b -> (b as? JsonObject)?.takeIf { it.str("type") == "text" }?.str("text") }
            ?: first.str("content").orEmpty()
    }

    /**
     * Claude Code's attribution block: `cc_version` is the version plus a 3-char hash of chars 4, 7
     * and 20 of the first user message; `cch` is a 5-char hash of that whole message.
     */
    private fun billingHeader(firstUserText: String): String {
        val version = claudeCode?.current ?: ClaudeCodeVersion.BUNDLED
        val chars = listOf(4, 7, 20).joinToString("") { i -> firstUserText.getOrNull(i)?.toString() ?: "0" }
        val hash = sha256(BILLING_SALT + chars + version).take(3)
        return "x-anthropic-billing-header: cc_version=$version.$hash; cc_entrypoint=cli; cch=${sha256(firstUserText).take(5)};"
    }

    companion object {
        const val TAG = "anthropic"
        const val CLAUDE_CODE_IDENTITY = "You are Claude Code, Anthropic's official CLI for Claude."
        private const val BILLING_SALT = "59cf53e54c78"
        private const val OAUTH_TOOL_PREFIX = "mcp__phone__"
        private val THINKING_ERROR = Regex("thinking|budget_tokens|adaptive|output_config|effort", RegexOption.IGNORE_CASE)
        private val VERSION = Regex("claude-(?:opus|sonnet|haiku)-(\\d+)(?:-(\\d{1,2}))?(?:-|$)")

        /** Claude 4.6+ uses adaptive thinking with an effort level; older models take a token budget. */
        fun supportsAdaptive(model: String): Boolean {
            val m = VERSION.find(model) ?: return false
            val major = m.groupValues[1].toInt()
            val minor = m.groupValues[2].toIntOrNull() ?: 0
            return major > 4 || (major == 4 && minor >= 6)
        }

        fun budgetTokens(level: ReasoningLevel?) = when (level) {
            ReasoningLevel.MINIMAL -> 1024
            ReasoningLevel.LOW -> 2048
            ReasoningLevel.MEDIUM -> 8192
            ReasoningLevel.HIGH -> 16384
            ReasoningLevel.XHIGH -> 32000
            else -> 0
        }

        fun adaptiveEffort(model: String, level: ReasoningLevel) = when (level) {
            ReasoningLevel.MINIMAL, ReasoningLevel.LOW -> "low"
            ReasoningLevel.MEDIUM -> "medium"
            ReasoningLevel.HIGH -> "high"
            ReasoningLevel.XHIGH -> if ("opus" in model) "max" else "high"
            ReasoningLevel.OFF -> "low"
        }

        private fun sha256(s: String) =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0
