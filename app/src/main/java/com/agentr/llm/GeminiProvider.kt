package com.agentr.llm

import com.agentr.core.AppJson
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID

/**
 * Where Gemini requests go: Gemini Code Assist (the Google-account login of the Gemini CLI, Google One AI Pro/Ultra
 * plans) or the Gemini Developer API (API key). They share the request body; Code Assist wraps it with the project.
 */
class GeminiEndpoint(val codeAssist: Boolean, private val baseUrl: String) {
    fun url(model: String, stream: Boolean): String {
        val method = if (stream) "streamGenerateContent?alt=sse" else "generateContent"
        return if (codeAssist) "$baseUrl/v1internal:$method"
        else "$baseUrl/v1beta/models/${model.removePrefix("models/")}:$method"
    }

    /** The request body for [inner] (what the Developer API takes as is). */
    fun body(model: String, project: String?, sessionId: String?, inner: JsonObject): JsonObject {
        if (!codeAssist) return inner
        return buildJsonObject {
            put("model", model)
            project?.let { put("project", it) }
            put("user_prompt_id", UUID.randomUUID().toString())
            put("request", if (sessionId != null) JsonObject(inner + ("session_id" to JsonPrimitive(sessionId))) else inner)
        }
    }

    /** A response chunk as the Developer API would send it. */
    fun unwrap(chunk: JsonObject): JsonObject =
        if (codeAssist) (chunk["response"] as? JsonObject) ?: JsonObject(emptyMap()) else chunk
}

/**
 * Gemini `generateContent` streaming. Reasoning arrives as `thought` parts; function calls carry a
 * `thoughtSignature` that Gemini 3 requires back in the next request, kept in a [Part.Reasoning] next to the call.
 */
class GeminiProvider(
    private val http: OkHttpClient,
    private val endpoint: GeminiEndpoint,
    private val headers: suspend (LlmRequest) -> Map<String, String>,
    /** Code Assist project of the account (unused with an API key). */
    private val project: suspend () -> String? = { null },
) : LlmProvider {
    override val tag = TAG

    override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
        try {
            run(request, thinking = true)
        } catch (e: LlmException) {
            // A model that rejects the thinking settings: retry once without them.
            val thinkingError = e.status == 400 && THINKING_ERROR.containsMatchIn(e.message.orEmpty())
            if (!thinkingError || request.reasoning == null) throw e
            run(request, thinking = false)
        }
    }

    private suspend fun FlowCollector<LlmEvent>.run(r: LlmRequest, thinking: Boolean) {
        val body = endpoint.body(r.model, if (endpoint.codeAssist) project() else null, r.sessionId, buildRequest(r, thinking))
        val builder = Request.Builder().url(endpoint.url(r.model, stream = true)).post(body.toBody())
            .header("Accept", "text/event-stream")
        headers(r).forEach { (k, v) -> builder.header(k, v) }

        val parts = mutableListOf<Part>()
        val text = StringBuilder()
        val thought = StringBuilder()
        fun flushText() { if (text.isNotEmpty()) { parts += Part.Text(text.toString()); text.setLength(0) } }
        fun flushThought() { if (thought.isNotEmpty()) { parts += Part.Reasoning(thought.toString(), TAG, null); thought.setLength(0) } }
        var usage = Usage()
        var finish: String? = null
        var calls = 0

        http.sse(builder.build()).collect { ev ->
            val raw = runCatching { AppJson.parseToJsonElement(ev.data).jsonObject }.getOrNull() ?: return@collect
            val obj = endpoint.unwrap(raw)
            (obj["promptFeedback"] as? JsonObject)?.str("blockReason")?.let {
                throw LlmException("Google bloqueó la petición ($it).")
            }
            (obj["usageMetadata"] as? JsonObject)?.let { u ->
                usage = Usage(
                    inputTokens = u.long("promptTokenCount") + u.long("toolUsePromptTokenCount"),
                    outputTokens = u.long("candidatesTokenCount") + u.long("thoughtsTokenCount"),
                    cachedTokens = u.long("cachedContentTokenCount"),
                )
            }
            val candidate = (obj["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return@collect
            candidate.str("finishReason")?.let { finish = it }
            val chunkParts = ((candidate["content"] as? JsonObject)?.get("parts") as? JsonArray).orEmpty()
            for (p in chunkParts) {
                val o = p as? JsonObject ?: continue
                val call = o["functionCall"] as? JsonObject
                when {
                    call != null -> {
                        flushThought(); flushText()
                        val id = call.str("id") ?: "call_${System.nanoTime().toString(36)}_${calls++}"
                        val args = (call["args"] as? JsonObject) ?: JsonObject(emptyMap())
                        parts += Part.ToolCall(id, call.str("name").orEmpty(), args.toString())
                        o.str("thoughtSignature")?.let { sig ->
                            parts += Part.Reasoning("", TAG, buildJsonObject { put("call", id); put("sig", sig) }.toString())
                        }
                    }
                    (o["thought"] as? JsonPrimitive)?.booleanOrNull == true -> o.str("text")?.let {
                        flushText(); thought.append(it); emit(LlmEvent.ReasoningDelta(it))
                    }
                    else -> o.str("text")?.takeIf { it.isNotEmpty() }?.let {
                        flushThought(); text.append(it); emit(LlmEvent.TextDelta(it))
                    }
                }
            }
        }
        flushThought(); flushText()

        if (parts.none { it is Part.Text || it is Part.ToolCall }) {
            when (finish) {
                null, "STOP" -> Unit
                "MALFORMED_FUNCTION_CALL" -> throw LlmException("El modelo generó una llamada a una herramienta inválida.", retryable = true)
                "MAX_TOKENS" -> Unit
                else -> throw LlmException("Google no dio respuesta ($finish).")
            }
        }
        if (finish == "MAX_TOKENS" && parts.none { it is Part.ToolCall }) {
            parts += Part.Text("\n\n_(Respuesta cortada: se alcanzó el máximo de tokens de salida)_")
        }
        emit(LlmEvent.Completed(parts, usage))
    }

    // ---- Request ------------------------------------------------------------------------------------

    private fun buildRequest(r: LlmRequest, thinking: Boolean): JsonObject = buildJsonObject {
        put("contents", buildContents(r))
        putJsonObject("systemInstruction") {
            putJsonArray("parts") { addJsonObject { put("text", r.system) } }
        }
        if (r.tools.isNotEmpty()) putJsonArray("tools") {
            addJsonObject {
                putJsonArray("functionDeclarations") {
                    r.tools.forEach { t ->
                        addJsonObject {
                            put("name", t.name)
                            put("description", t.description)
                            cleanSchema(t.parameters)?.let { put("parameters", it) }
                        }
                    }
                }
            }
        }
        putJsonObject("generationConfig") {
            put("maxOutputTokens", r.maxOutputTokens.coerceIn(1, MAX_OUTPUT_TOKENS))
            if (thinking && r.reasoning != null) put("thinkingConfig", thinkingConfig(r.model, r.reasoning))
        }
    }

    private fun buildContents(r: LlmRequest): JsonArray {
        val messages = sanitizeHistory(r.messages)
        val budget = ImageBudget(messages, r.maxImages)
        val gemini3 = isGemini3(r.model)
        val turns = mutableListOf<Pair<String, MutableList<JsonElement>>>()
        fun push(role: String, parts: List<JsonElement>) {
            if (parts.isEmpty()) return
            val last = turns.lastOrNull()
            if (last != null && last.first == role) last.second += parts else turns += role to parts.toMutableList()
        }
        fun textPart(t: String) = buildJsonObject { put("text", t) }
        fun imagePart(path: String): JsonObject {
            val data = budget.load(path) ?: return textPart(ImageBudget.OMITTED)
            return buildJsonObject { putJsonObject("inlineData") { put("mimeType", ImageBudget.mime(path)); put("data", data) } }
        }

        for (m in messages) when (m.role) {
            Role.SUMMARY -> push("user", m.parts.filterIsInstance<Part.Summary>().filter { it.text.isNotBlank() }
                .map { textPart("$SUMMARY_PREFIX\n\n${it.text}") })
            Role.USER -> push("user", m.parts.mapNotNull { p ->
                when (p) {
                    is Part.Text -> p.text.takeIf { it.isNotBlank() }?.let(::textPart)
                    is Part.Image -> imagePart(p.path)
                    else -> null
                }
            })
            Role.ASSISTANT -> {
                // Signatures of this turn's calls, kept as hidden reasoning parts when the response was read.
                val signatures = m.parts.filterIsInstance<Part.Reasoning>().filter { it.provider == TAG && it.data != null }
                    .mapNotNull { p ->
                        val o = runCatching { AppJson.parseToJsonElement(p.data!!).jsonObject }.getOrNull() ?: return@mapNotNull null
                        val call = o.str("call") ?: return@mapNotNull null
                        val sig = o.str("sig") ?: return@mapNotNull null
                        call to sig
                    }.toMap()
                var firstCall = true
                push("model", m.parts.mapNotNull { p ->
                    when (p) {
                        is Part.Text -> p.text.takeIf { it.isNotBlank() }?.let(::textPart)
                        is Part.ToolCall -> buildJsonObject {
                            putJsonObject("functionCall") {
                                put("name", p.name)
                                put("args", runCatching { AppJson.parseToJsonElement(p.arguments).jsonObject }.getOrDefault(JsonObject(emptyMap())))
                            }
                            // Gemini 3 rejects the first call of a step without its signature; history from another
                            // model has none, and the documented placeholder skips the check.
                            (signatures[p.id] ?: if (gemini3 && firstCall) SKIP_SIGNATURE else null)?.let { put("thoughtSignature", it) }
                            firstCall = false
                        }
                        else -> null
                    }
                }.ifEmpty { listOf(textPart("…")) })
            }
            Role.TOOL -> {
                val results = m.parts.filterIsInstance<Part.ToolResult>()
                push("user", results.map { p ->
                    buildJsonObject {
                        putJsonObject("functionResponse") {
                            put("name", p.name)
                            putJsonObject("response") { put(if (p.isError) "error" else "output", toolOutputText(p).ifBlank { "(empty)" }) }
                        }
                    }
                } + results.flatMap { p -> p.images.map(::imagePart) })
            }
        }
        return buildJsonArray {
            turns.forEach { (role, parts) -> addJsonObject { put("role", role); put("parts", JsonArray(parts)) } }
        }
    }

    companion object {
        const val TAG = "google"
        private const val MAX_OUTPUT_TOKENS = 65_536
        private const val SKIP_SIGNATURE = "skip_thought_signature_validator"
        private val THINKING_ERROR = Regex("thinking|thought", RegexOption.IGNORE_CASE)

        /** Gemini 3 and later take a thinking level; 2.5 takes a token budget. */
        fun isGemini3(model: String) = Regex("^(models/)?gemini-([3-9])").containsMatchIn(model)

        private fun thinkingConfig(model: String, level: ReasoningLevel): JsonObject = buildJsonObject {
            put("includeThoughts", true)
            val id = model.removePrefix("models/")
            if (isGemini3(id)) {
                put(
                    "thinkingLevel",
                    when (level) {
                        ReasoningLevel.MINIMAL -> "minimal"
                        ReasoningLevel.OFF, ReasoningLevel.LOW -> "low"
                        ReasoningLevel.MEDIUM -> "medium"
                        ReasoningLevel.HIGH, ReasoningLevel.XHIGH -> "high"
                    },
                )
            } else {
                val flash = "flash" in id
                put(
                    "thinkingBudget",
                    when (level) {
                        ReasoningLevel.OFF -> if (flash) 0 else 128 // 2.5 Pro cannot switch thinking off
                        ReasoningLevel.MINIMAL -> 512
                        ReasoningLevel.LOW -> 1024
                        ReasoningLevel.MEDIUM -> 8192
                        ReasoningLevel.HIGH -> 16384
                        ReasoningLevel.XHIGH -> if (flash) 24576 else 32768
                    },
                )
            }
        }

        /** Keywords of the JSON-schema subset Gemini accepts; anything else (additionalProperties, format, $schema…) is dropped. */
        private val PLAIN_KEYWORDS = setOf("description", "required", "enum", "nullable", "minimum", "maximum", "minItems", "maxItems")

        /** A tool's parameter schema in Gemini's dialect (upper-case types); null for an empty object schema. */
        internal fun cleanSchema(schema: JsonObject): JsonObject? {
            val cleaned = cleanElement(schema) as? JsonObject ?: return null
            val props = cleaned["properties"] as? JsonObject
            return if (cleaned["type"]?.let { (it as? JsonPrimitive)?.contentOrNull } == "OBJECT" && props.isNullOrEmpty()) null else cleaned
        }

        private fun cleanElement(el: JsonElement): JsonElement = when (el) {
            is JsonObject -> buildJsonObject {
                for ((key, value) in el) {
                    when (key) {
                        "type" -> put("type", typeName(value))
                        "properties" -> putJsonObject("properties") {
                            (value as? JsonObject)?.forEach { (name, sub) -> put(name, cleanElement(sub)) }
                        }
                        "items" -> put("items", cleanElement(value))
                        in PLAIN_KEYWORDS -> put(key, value)
                    }
                }
            }
            else -> el
        }

        private fun typeName(v: JsonElement): String {
            val raw = when (v) {
                is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.firstOrNull { it != "null" }
                else -> (v as? JsonPrimitive)?.contentOrNull
            } ?: "string"
            return raw.uppercase()
        }
    }
}

private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0

