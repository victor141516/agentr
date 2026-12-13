package com.agentr.llm

import com.agentr.AppGraph
import com.agentr.core.AppJson
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.DefaultModels
import com.agentr.core.settings.Provider
import com.agentr.core.settings.ReasoningLevel
import com.agentr.core.settings.ReasoningLevel.HIGH
import com.agentr.core.settings.ReasoningLevel.LOW
import com.agentr.core.settings.ReasoningLevel.MEDIUM
import com.agentr.core.settings.ReasoningLevel.MINIMAL
import com.agentr.core.settings.ReasoningLevel.OFF
import com.agentr.core.settings.ReasoningLevel.XHIGH
import com.agentr.auth.AuthManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File

@Serializable
data class ModelInfo(
    val id: String,
    val name: String,
    val description: String? = null,
    /** Reasoning levels the model accepts; empty = no reasoning control. */
    val reasoningLevels: List<ReasoningLevel> = emptyList(),
    val defaultReasoning: ReasoningLevel? = null,
    /** Context window in tokens when the provider reports it; see [ModelCatalog.contextWindow]. */
    val contextWindow: Int? = null,
)

class ModelCatalog(private val graph: AppGraph) {
    private val file = File(graph.app.filesDir, "models.json")
    private val serializer = MapSerializer(AuthMethod.serializer(), ListSerializer(ModelInfo.serializer()))
    private val fetched = MutableStateFlow(
        runCatching { AppJson.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyMap())
    )
    private val merged = MutableStateFlow(AuthMethod.entries.associateWith { merge(it) })

    /** Known models per auth method: the last fetched list, or built-in presets before the first fetch. */
    val catalogs: StateFlow<Map<AuthMethod, List<ModelInfo>>> = merged.asStateFlow()

    private fun merge(method: AuthMethod): List<ModelInfo> =
        fetched.value[method]?.takeIf { it.isNotEmpty() } ?: presets(method)

    fun models(method: AuthMethod): List<ModelInfo> = merged.value[method].orEmpty()

    /** Fetches the model list from the provider. */
    suspend fun refresh(method: AuthMethod): Result<List<ModelInfo>> = runCatching {
        val list = withContext(Dispatchers.IO) { fetch(method) }
        if (list.isEmpty()) error("El proveedor no devolvió modelos")
        fetched.update { it + (method to list) }
        merged.update { it + (method to list) }
        withContext(Dispatchers.IO) { file.writeText(AppJson.encodeToString(serializer, fetched.value)) }
        val current = graph.settings.current.models[method]
        if (current == null || list.none { it.id == current }) {
            val preferred = list.firstOrNull { it.id == DefaultModels.default(method) } ?: list.first()
            graph.settings.update { it.copy(models = it.models + (method to preferred.id)) }
        }
        list
    }

    fun reasoningLevels(method: AuthMethod, modelId: String): List<ReasoningLevel> =
        models(method).firstOrNull { it.id == modelId }?.reasoningLevels
            ?: presets(method).firstOrNull { it.id == modelId }?.reasoningLevels
            ?: inferLevels(method.provider, modelId)

    /** Context window of [modelId]: catalog value, else a family default, else 128k. */
    fun contextWindow(method: AuthMethod, modelId: String): Int =
        models(method).firstOrNull { it.id == modelId }?.contextWindow ?: defaultContextWindow(modelId)

    /** The level to send for [requested], snapped to what the model supports; null = send none. */
    fun effectiveReasoning(method: AuthMethod, modelId: String, requested: ReasoningLevel): ReasoningLevel? {
        val levels = reasoningLevels(method, modelId)
        if (levels.isEmpty()) return null
        if (requested in levels) return requested
        return levels.minBy { kotlin.math.abs(it.ordinal - requested.ordinal) }
    }

    private suspend fun fetch(method: AuthMethod): List<ModelInfo> {
        // Gemini Code Assist (Google account) exposes no model list: the presets are the models the Gemini CLI offers.
        if (method == AuthMethod.GOOGLE_OAUTH) return presets(method)
        val ep = Endpoints(graph.settings.current)
        val headers = graph.auth.headers(method)
        val url = when (method) {
            AuthMethod.CODEX_OAUTH -> "${ep.codexApi}/models?client_version=${AuthManager.CODEX_VERSION}"
            AuthMethod.OPENAI_API_KEY -> "${ep.openAiApi}/models"
            AuthMethod.CLAUDE_OAUTH, AuthMethod.ANTHROPIC_API_KEY -> "${ep.anthropicApi}/v1/models?limit=100"
            AuthMethod.GOOGLE_OAUTH, AuthMethod.GEMINI_API_KEY -> "${ep.geminiApi}/v1beta/models?pageSize=200"
        }
        val req = Request.Builder().url(url).get().apply {
            headers.forEach { (k, v) -> header(k, v) }
            if (method.provider == Provider.ANTHROPIC) {
                header("anthropic-version", "2023-06-01")
                if (method == AuthMethod.CLAUDE_OAUTH) header("anthropic-beta", "oauth-2025-04-20")
            }
        }.build()
        val (ok, text, resp) = graph.http.await(req).use { Triple(it.isSuccessful, it.body.string(), it) }
        if (!ok) throw httpError(resp, text)
        val root = AppJson.parseToJsonElement(text).jsonObject
        return when (method) {
            AuthMethod.CODEX_OAUTH -> parseCodex(root)
            AuthMethod.OPENAI_API_KEY -> parseOpenAi(root)
            AuthMethod.GOOGLE_OAUTH, AuthMethod.GEMINI_API_KEY -> parseGemini(root)
            else -> parseAnthropic(root)
        }
    }

    private fun parseCodex(root: JsonObject): List<ModelInfo> {
        val arr = (root["models"] ?: root["data"]) as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it as? JsonObject }
            .filter { it.s("visibility") != "hide" }
            .sortedBy { it["priority"]?.jsonPrimitive?.intOrNull ?: Int.MAX_VALUE }
            .mapNotNull { m ->
                val id = m.s("slug") ?: m.s("id") ?: return@mapNotNull null
                val levels = ((m["supported_reasoning_levels"] ?: m["supported_reasoning_efforts"]) as? JsonArray).orEmpty().mapNotNull { e ->
                    val effort = (e as? JsonPrimitive)?.contentOrNull
                        ?: (e as? JsonObject)?.let { it.s("effort") ?: it.s("reasoning_effort") ?: it.s("reasoningEffort") }
                    effort?.let(::parseEffort)
                }.distinct().sortedBy { it.ordinal }
                ModelInfo(
                    id = id,
                    name = m.s("display_name") ?: m.s("name") ?: id,
                    description = m.s("description"),
                    reasoningLevels = levels,
                    defaultReasoning = (m.s("default_reasoning_level") ?: m.s("default_reasoning_effort"))?.let(::parseEffort),
                    contextWindow = (m.s("context_window") ?: m.s("max_context_window"))?.toDoubleOrNull()?.toInt(),
                )
            }
    }

    private fun parseOpenAi(root: JsonObject): List<ModelInfo> {
        val ids = (root["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.s("id") }
        val chatLike = Regex("^(gpt-|o\\d|chatgpt|codex)")
        val excluded = Regex("audio|realtime|tts|transcribe|image|search|embedding|moderation|instruct|dall-e|whisper")
        val presets = presets(AuthMethod.OPENAI_API_KEY).associateBy { it.id }
        val listed = ids.filter { chatLike.containsMatchIn(it) && !excluded.containsMatchIn(it) }
            .sortedDescending()
            .map { id -> presets[id] ?: ModelInfo(id, id, reasoningLevels = inferLevels(Provider.OPENAI, id)) }
        // Keep custom endpoints (OpenRouter, local servers) usable even if ids do not look like OpenAI's.
        return listed.ifEmpty { ids.map { ModelInfo(it, it) } }
    }

    private fun parseAnthropic(root: JsonObject): List<ModelInfo> =
        (root["data"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { m ->
            val id = m.s("id") ?: return@mapNotNull null
            ModelInfo(
                id, m.s("display_name") ?: id,
                reasoningLevels = inferLevels(Provider.ANTHROPIC, id),
                contextWindow = m.s("max_input_tokens")?.toDoubleOrNull()?.toInt(),
            )
        }

    /** Developer API list: Gemini text models that can generate content (no embeddings, TTS, image or live variants). */
    private fun parseGemini(root: JsonObject): List<ModelInfo> {
        val excluded = Regex("embedding|tts|image|live|native-audio|aqa|robotics|computer-use|learnlm|gemma")
        val presets = presets(AuthMethod.GEMINI_API_KEY).associateBy { it.id }
        return (root["models"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { m ->
            val id = m.s("name")?.removePrefix("models/") ?: return@mapNotNull null
            val methods = (m["supportedGenerationMethods"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (!id.startsWith("gemini-") || excluded.containsMatchIn(id) || "generateContent" !in methods) return@mapNotNull null
            presets[id] ?: ModelInfo(
                id, m.s("displayName") ?: id, m.s("description")?.take(120),
                reasoningLevels = inferLevels(Provider.GOOGLE, id),
                contextWindow = m.s("inputTokenLimit")?.toDoubleOrNull()?.toInt(),
            )
        }.sortedWith(compareByDescending<ModelInfo> { presets.containsKey(it.id) }.thenByDescending { it.id })
    }

    private fun parseEffort(s: String): ReasoningLevel? = when (s.lowercase()) {
        "none" -> OFF
        "minimal" -> MINIMAL
        "low" -> LOW
        "medium" -> MEDIUM
        "high" -> HIGH
        "xhigh", "max" -> XHIGH
        else -> null
    }

    private fun inferLevels(provider: Provider, id: String): List<ReasoningLevel> = when (provider) {
        Provider.OPENAI -> when {
            id.startsWith("gpt-5") || Regex("^o\\d").containsMatchIn(id) -> listOf(LOW, MEDIUM, HIGH)
            else -> emptyList()
        }
        Provider.ANTHROPIC -> when {
            Regex("claude-3-(5|opus|sonnet|haiku)|claude-3-haiku|claude-2|claude-instant").containsMatchIn(id) -> emptyList()
            else -> listOf(OFF, LOW, MEDIUM, HIGH, XHIGH)
        }
        Provider.GOOGLE -> when {
            // Gemini 3: thinking levels (Pro only low/high).
            GeminiProvider.isGemini3(id) -> if ("flash" in id) listOf(MINIMAL, LOW, MEDIUM, HIGH) else listOf(LOW, HIGH)
            // Gemini 2.5: token budget; Pro cannot turn thinking off.
            "gemini-2.5-pro" in id -> listOf(LOW, MEDIUM, HIGH, XHIGH)
            "gemini-2.5" in id -> listOf(OFF, LOW, MEDIUM, HIGH, XHIGH)
            else -> emptyList()
        }
    }

    private fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    companion object {
        const val FALLBACK_CONTEXT_WINDOW = 128_000

        /** Defaults by model family when the catalog does not say. */
        fun defaultContextWindow(modelId: String): Int {
            val id = modelId.lowercase()
            return when {
                "claude" in id -> 200_000
                id.startsWith("gemini") -> 1_000_000
                id.startsWith("gpt-5") || "codex" in id -> 400_000
                id.startsWith("gpt-4.1") -> 1_000_000
                Regex("^o\\d").containsMatchIn(id) -> 200_000
                else -> FALLBACK_CONTEXT_WINDOW
            }
        }

        fun presets(method: AuthMethod): List<ModelInfo> = when (method.provider) {
            Provider.OPENAI -> listOf(
                ModelInfo("gpt-5.2", "GPT-5.2", "Modelo insignia de uso general", listOf(OFF, LOW, MEDIUM, HIGH, XHIGH), MEDIUM),
                ModelInfo("gpt-5.2-codex", "GPT-5.2 Codex", "Optimizado para tareas agénticas", listOf(LOW, MEDIUM, HIGH, XHIGH), MEDIUM),
                ModelInfo("gpt-5.1-codex-mini", "GPT-5.1 Codex Mini", "Rápido y económico", listOf(MEDIUM, HIGH), MEDIUM),
                ModelInfo("gpt-5-mini", "GPT-5 mini", "Ligero", listOf(MINIMAL, LOW, MEDIUM, HIGH), LOW),
            )
            Provider.ANTHROPIC -> listOf(
                ModelInfo("claude-opus-4-6", "Claude Opus 4.6", "El más capaz", listOf(OFF, LOW, MEDIUM, HIGH, XHIGH), MEDIUM),
                ModelInfo("claude-sonnet-4-5", "Claude Sonnet 4.5", "Equilibrio entre velocidad e inteligencia", listOf(OFF, LOW, MEDIUM, HIGH, XHIGH), MEDIUM),
                ModelInfo("claude-haiku-4-5", "Claude Haiku 4.5", "Rápido y económico", listOf(OFF, LOW, MEDIUM, HIGH), OFF),
            )
            // The models the Gemini CLI offers (Code Assist has no model list). The newest ones may need preview access.
            Provider.GOOGLE -> listOf(
                ModelInfo("gemini-2.5-pro", "Gemini 2.5 Pro", "Estable y muy capaz", listOf(LOW, MEDIUM, HIGH, XHIGH), MEDIUM, 1_048_576),
                ModelInfo("gemini-2.5-flash", "Gemini 2.5 Flash", "Rápido y equilibrado", listOf(OFF, LOW, MEDIUM, HIGH, XHIGH), MEDIUM, 1_048_576),
                ModelInfo("gemini-3-pro-preview", "Gemini 3 Pro (vista previa)", "El más capaz; puede requerir acceso", listOf(LOW, HIGH), HIGH, 1_048_576),
                ModelInfo("gemini-3-flash-preview", "Gemini 3 Flash (vista previa)", "Rápido con razonamiento de nueva generación", listOf(MINIMAL, LOW, MEDIUM, HIGH), MEDIUM, 1_048_576),
                ModelInfo("gemini-3.1-pro-preview", "Gemini 3.1 Pro (vista previa)", "Última versión Pro; puede requerir acceso", listOf(LOW, HIGH), HIGH, 1_048_576),
                ModelInfo("gemini-3.5-flash", "Gemini 3.5 Flash", "Último Flash estable", listOf(MINIMAL, LOW, MEDIUM, HIGH), MEDIUM, 1_048_576),
            )
        }
    }
}
