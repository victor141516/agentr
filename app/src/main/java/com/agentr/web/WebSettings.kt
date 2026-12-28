package com.agentr.web

import android.content.Context
import com.agentr.AppGraph
import com.agentr.core.model.Routine
import com.agentr.core.model.RoutineKind
import com.agentr.core.settings.AppSettings
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.ControlMode
import com.agentr.core.settings.ReasoningLevel
import com.agentr.core.settings.VoiceEngine
import com.agentr.voice.ReadAloud
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.UUID

/**
 * Settings for the web remote: the same choices as the app's Ajustes, described as data (sections of typed fields)
 * so the page draws them without knowing each one. Accounts stay on the phone: the page shows which are signed in
 * and picks among them, but never sees or sets tokens or keys.
 *
 *  GET  /api/settings            → {sections:[{title, fields:[{key,label,help,type,value,options?,min?,max?}]}]}
 *  POST /api/settings {key,value} → the same, after the change
 *  GET/POST /api/memory, /api/routines, /api/tools (lists with their own actions)
 */
class WebSettings(private val context: Context, private val graph: AppGraph) {

    private class Field(
        val key: String,
        val label: String,
        val help: String?,
        val type: String,
        val get: (AppSettings) -> JsonElement,
        val set: (AppSettings, JsonElement) -> AppSettings,
        val options: (() -> List<Pair<String, String>>)? = null,
        val min: Int? = null,
        val max: Int? = null,
    )

    private fun JsonElement.str() = (this as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonElement.bool() = (this as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonElement.int() = (this as? JsonPrimitive)?.intOrNull ?: (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0

    private fun bool(key: String, label: String, help: String?, get: (AppSettings) -> Boolean, set: AppSettings.(Boolean) -> AppSettings) =
        Field(key, label, help, "bool", { JsonPrimitive(get(it)) }, { s, v -> s.set(v.bool()) })

    private fun int(key: String, label: String, help: String?, min: Int, max: Int, get: (AppSettings) -> Int, set: AppSettings.(Int) -> AppSettings) =
        Field(key, label, help, "int", { JsonPrimitive(get(it)) }, { s, v -> s.set(v.int().coerceIn(min, max)) }, min = min, max = max)

    private fun text(key: String, label: String, help: String?, multiline: Boolean, get: (AppSettings) -> String, set: AppSettings.(String) -> AppSettings) =
        Field(key, label, help, if (multiline) "textarea" else "text", { JsonPrimitive(get(it)) }, { s, v -> s.set(v.str()) })

    private inline fun <reified E : Enum<E>> choice(key: String, label: String, help: String?, crossinline name: (E) -> String, crossinline get: (AppSettings) -> E, crossinline set: AppSettings.(E) -> AppSettings) =
        Field(key, label, help, "select", { JsonPrimitive(get(it).name) }, { s, v -> enumValues<E>().firstOrNull { it.name == v.str() }?.let { s.set(it) } ?: s },
            options = { enumValues<E>().map { it.name to name(it) } })

    private val sections: List<Pair<String, List<Field>>> by lazy {
        listOf(
            "Modelo" to listOf(
                Field("authMethod", "Cuenta", "Con qué cuenta o clave habla el agente. Las cuentas se conectan desde el móvil.", "select",
                    { JsonPrimitive(it.authMethod?.name ?: "") },
                    { s, v -> AuthMethod.entries.firstOrNull { it.name == v.str() }?.let { s.copy(authMethod = it) } ?: s },
                    options = { AuthMethod.entries.filter { graph.auth.state.value.isConfigured(it) }.map { it.name to it.label } }),
                Field("model", "Modelo", null, "select",
                    { s -> JsonPrimitive(s.model) },
                    { s, v -> s.authMethod?.let { m -> s.copy(models = s.models + (m to v.str())) } ?: s },
                    options = {
                        val s = graph.settings.current
                        val m = s.authMethod ?: return@Field emptyList()
                        val list = graph.models.models(m).map { it.id to it.name }
                        if (list.none { it.first == s.model }) list + (s.model to s.model) else list
                    }),
                choice<ReasoningLevel>("reasoning", "Razonamiento", "Se ajusta a lo que admita el modelo.", { it.label }, { it.reasoning }, { copy(reasoning = it) }),
                int("maxSteps", "Pasos máximos por mensaje", null, 1, 500, { it.maxSteps }, { copy(maxSteps = it) }),
                int("maxOutputTokens", "Tokens de salida", null, 1000, 128_000, { it.maxOutputTokens }, { copy(maxOutputTokens = it) }),
                bool("autoCompact", "Compactar el contexto automáticamente", null, { it.autoCompact }, { copy(autoCompact = it) }),
                int("compactThresholdPercent", "Umbral de compactación (%)", null, 30, 95, { it.compactThresholdPercent }, { copy(compactThresholdPercent = it) }),
            ),
            "Comportamiento" to listOf(
                bool("yoloMode", "Modo YOLO", "El agente nunca pide permiso.", { it.yoloMode }, { copy(yoloMode = it) }),
                bool("confirmSensitive", "Pedir confirmación en acciones sensibles", null, { it.confirmSensitive }, { copy(confirmSensitive = it) }),
                bool("memoryEnabled", "Memoria", "Recordar datos tuyos entre conversaciones.", { it.memoryEnabled }, { copy(memoryEnabled = it) }),
                bool("autoTitle", "Título automático", null, { it.autoTitle }, { copy(autoTitle = it) }),
                text("userName", "Tu nombre", null, false, { it.userName }, { copy(userName = it) }),
                text("customInstructions", "Instrucciones personalizadas", "Se añaden al prompt del sistema.", true, { it.customInstructions }, { copy(customInstructions = it) }),
            ),
            "Control del teléfono" to listOf(
                choice<ControlMode>("controlMode", "Modo de control", null, { it.label }, { it.controlMode }, { copy(controlMode = it) }),
                bool("visionEnabled", "Visión", "Enviar capturas al modelo.", { it.visionEnabled }, { copy(visionEnabled = it) }),
                bool("annotateScreenshots", "Marcar elementos en las capturas", null, { it.annotateScreenshots }, { copy(annotateScreenshots = it) }),
                bool("overlayEnabled", "Burbuja flotante", null, { it.overlayEnabled }, { copy(overlayEnabled = it) }),
                bool("overlayMessages", "Mostrar mensajes en la burbuja", null, { it.overlayMessages }, { copy(overlayMessages = it) }),
            ),
            "Voz" to listOf(
                choice<VoiceEngine>("voiceEngine", "Motor de dictado", "En la web se usa Claude, ChatGPT o Gemini (el de Android no puede recibir audio de fuera).", { it.label }, { it.voiceEngine }, { copy(voiceEngine = it) }),
                choice<com.agentr.core.settings.TtsProvider>("ttsProvider", "Proveedor de voz", "La voz de Claude necesita la cuenta de Claude y conexión; si falla, se usa la de Android.", { it.label }, { it.ttsProvider }, { copy(ttsProvider = it) }),
                Field("claudeVoice", "Voz de Claude", null, "select", { JsonPrimitive(it.claudeVoice) }, { s, v -> s.copy(claudeVoice = v.str()) },
                    options = { com.agentr.voice.ClaudeTts.VOICES.map { it.id to it.label } }),
                Field("claudeVoiceLanguage", "Idioma de la voz de Claude", null, "select", { JsonPrimitive(it.claudeVoiceLanguage) }, { s, v -> s.copy(claudeVoiceLanguage = v.str()) },
                    options = { com.agentr.voice.ClaudeTts.LANGUAGES }),
                Field("ttsVoice", "Voz de Android", null, "select", { JsonPrimitive(it.ttsVoice) }, { s, v -> s.copy(ttsVoice = v.str()) },
                    options = { listOf("" to "Predeterminada") + runBlocking { ReadAloud.voices(context) }.map { it.name to "${it.languageLabel} · ${it.label}" } }),
                int("ttsRatePercent", "Velocidad de lectura (%)", null, 50, 250, { it.ttsRatePercent }, { copy(ttsRatePercent = it) }),
                bool("ttsAutoRead", "Leer las respuestas en voz alta", null, { it.ttsAutoRead }, { copy(ttsAutoRead = it) }),
            ),
            "Chat" to listOf(
                bool("showReasoning", "Mostrar el razonamiento", null, { it.showReasoning }, { copy(showReasoning = it) }),
                bool("expandToolCalls", "Herramientas desplegadas", null, { it.expandToolCalls }, { copy(expandToolCalls = it) }),
                bool("sendWithEnter", "Enviar con Enter (en el móvil)", null, { it.sendWithEnter }, { copy(sendWithEnter = it) }),
            ),
        )
    }

    fun settingsJson(): JsonObject {
        val s = graph.settings.current
        return buildJsonObject {
            putJsonArray("sections") {
                sections.forEach { (title, fields) ->
                    add(buildJsonObject {
                        put("title", title)
                        putJsonArray("fields") {
                            fields.forEach { f ->
                                add(buildJsonObject {
                                    put("key", f.key); put("label", f.label); f.help?.let { put("help", it) }
                                    put("type", f.type); put("value", f.get(s))
                                    f.min?.let { put("min", it) }; f.max?.let { put("max", it) }
                                    f.options?.let { opts ->
                                        putJsonArray("options") {
                                            runCatching { opts() }.getOrDefault(emptyList()).forEach { (v, l) ->
                                                add(buildJsonObject { put("value", v); put("label", l) })
                                            }
                                        }
                                    }
                                })
                            }
                        }
                    })
                }
            }
            putJsonArray("accounts") {
                AuthMethod.entries.forEach { m ->
                    add(buildJsonObject { put("id", m.name); put("label", m.label); put("connected", graph.auth.state.value.isConfigured(m)) })
                }
            }
        }
    }

    fun set(key: String, value: JsonElement): Boolean {
        val f = sections.flatMap { it.second }.firstOrNull { it.key == key } ?: return false
        runBlocking { graph.settings.update { f.set(it, value) } }
        if (key == "authMethod") runCatching { runBlocking { graph.settings.current.authMethod?.let { graph.models.refresh(it) } } }
        if (key == "yoloMode" && value.bool()) graph.agent.approveAllPending()
        return true
    }

    // ---- Lists -------------------------------------------------------------------------------------------------

    fun memoryJson(): JsonArray = buildJsonArray {
        graph.memory.items.value.forEach { add(buildJsonObject { put("id", it.id); put("text", it.text); put("createdAt", it.createdAt) }) }
    }

    fun memoryAction(action: String, body: JsonObject): Boolean {
        val id = (body["id"] as? JsonPrimitive)?.contentOrNull
        val text = (body["text"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        when (action) {
            "add" -> if (text.isNotEmpty()) graph.memory.add(text) else return false
            "edit" -> if (id != null && text.isNotEmpty()) graph.memory.edit(id, text) else return false
            "delete" -> id?.let { graph.memory.remove(it) } ?: return false
            else -> return false
        }
        return true
    }

    fun routinesJson(): JsonArray = buildJsonArray {
        graph.routines.items.value.forEach { r ->
            add(buildJsonObject {
                put("id", r.id); put("name", r.name); put("prompt", r.prompt); put("kind", r.kind.name.lowercase())
                put("minuteOfDay", r.minuteOfDay); putJsonArray("days") { r.days.sorted().forEach { add(JsonPrimitive(it)) } }
                r.at?.let { put("at", it) }; r.intervalMinutes?.let { put("intervalMinutes", it) }
                put("enabled", r.enabled); put("notify", r.notify)
                r.lastRunAt?.let { put("lastRunAt", it) }; r.lastConversationId?.let { put("lastConversationId", it) }
                graph.routineScheduler.nextRun(r)?.let { put("nextRun", it) }
            })
        }
    }

    /** Returns the conversation id for "run", "" otherwise; null when the request is invalid. */
    fun routineAction(action: String, body: JsonObject): String? {
        fun s(k: String) = (body[k] as? JsonPrimitive)?.contentOrNull
        fun i(k: String) = (body[k] as? JsonPrimitive)?.intOrNull
        val id = s("id")
        return when (action) {
            "save" -> {
                val old = id?.let { graph.routines.get(it) }
                val name = s("name")?.trim().orEmpty()
                val prompt = s("prompt")?.trim().orEmpty()
                if (name.isEmpty() || prompt.isEmpty()) return null
                val kind = RoutineKind.entries.firstOrNull { it.name.equals(s("kind"), ignoreCase = true) } ?: RoutineKind.DAILY
                val days = (body["days"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }.filter { it in 1..7 }.toSet()
                val r = (old ?: Routine(UUID.randomUUID().toString(), name, prompt)).copy(
                    name = name, prompt = prompt, kind = kind,
                    minuteOfDay = (i("minuteOfDay") ?: old?.minuteOfDay ?: 540).coerceIn(0, 1439),
                    days = days,
                    at = (body["at"] as? JsonPrimitive)?.longOrNull,
                    intervalMinutes = i("intervalMinutes")?.coerceAtLeast(15),
                    enabled = (body["enabled"] as? JsonPrimitive)?.booleanOrNull ?: old?.enabled ?: true,
                    notify = (body["notify"] as? JsonPrimitive)?.booleanOrNull ?: old?.notify ?: true,
                )
                graph.routineScheduler.save(r)
                ""
            }
            "toggle" -> {
                val r = id?.let { graph.routines.get(it) } ?: return null
                graph.routineScheduler.save(r.copy(enabled = !r.enabled)); ""
            }
            "delete" -> { graph.routineScheduler.delete(id ?: return null); "" }
            "run" -> graph.routineScheduler.runNow(id ?: return null)
            else -> null
        }
    }

    fun toolsJson(): JsonArray {
        val s = graph.settings.current
        return buildJsonArray {
            graph.tools.all.groupBy { it.category }.forEach { (category, tools) ->
                add(buildJsonObject {
                    put("category", category.title)
                    put("description", category.description)
                    putJsonArray("tools") {
                        tools.forEach { t ->
                            add(buildJsonObject {
                                put("name", t.name); put("title", t.title)
                                put("enabled", s.isToolEnabled(t.name))
                                put("sensitive", t.risk == com.agentr.tools.ToolRisk.SENSITIVE)
                                put("alwaysAllowed", t.name in s.alwaysAllowedTools)
                            })
                        }
                    }
                })
            }
        }
    }

    fun toolAction(body: JsonObject): Boolean {
        val name = (body["name"] as? JsonPrimitive)?.contentOrNull ?: return false
        graph.tools.byName(name) ?: return false
        val enabled = (body["enabled"] as? JsonPrimitive)?.booleanOrNull
        val always = (body["alwaysAllowed"] as? JsonPrimitive)?.booleanOrNull
        runBlocking {
            graph.settings.update { s ->
                var n = s
                if (enabled != null) n = n.copy(disabledTools = if (enabled) n.disabledTools - name else n.disabledTools + name)
                if (always != null) n = n.copy(alwaysAllowedTools = if (always) n.alwaysAllowedTools + name else n.alwaysAllowedTools - name)
                n
            }
        }
        return true
    }
}
