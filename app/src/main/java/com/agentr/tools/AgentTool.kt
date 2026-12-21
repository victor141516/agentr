package com.agentr.tools

import android.content.Context
import com.agentr.AppGraph
import com.agentr.core.settings.AppSettings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

enum class ToolCategory(val title: String, val description: String) {
    SCREEN("Control de pantalla", "Leer la pantalla, capturas, OCR, toques, gestos y escritura"),
    APPS("Aplicaciones", "Listar, abrir y lanzar actividades e intents"),
    COMMUNICATION("Comunicación", "Llamadas, SMS, contactos, correo y registro de llamadas"),
    FILES("Archivos", "Leer, escribir, buscar y organizar archivos"),
    SYSTEM("Sistema", "Información del dispositivo, ajustes, volumen, linterna, portapapeles"),
    SHELL("Shell (Shizuku/root)", "Ejecutar comandos con privilegios de ADB o root"),
    PRODUCTIVITY("Productividad", "Calendario, alarmas, temporizadores y rutinas"),
    NOTIFICATIONS("Notificaciones", "Leer y descartar notificaciones"),
    MEDIA("Multimedia", "Reproducción, voz y fotos"),
    WEB("Web", "Descargar páginas y buscar en internet"),
    MEMORY("Memoria", "Recordar datos del usuario entre conversaciones"),
    INTERACTION("Interacción", "Preguntar al usuario con opciones en botones"),
    CONVERSATIONS("Conversaciones", "Listar, buscar y leer las conversaciones de Agentr"),
}

enum class ToolRisk {
    /** Read-only or trivially reversible. */
    SAFE,
    /** Acts on the outside world or destroys data: asks for confirmation when enabled. */
    SENSITIVE,
}

/** Result returned to the model. [images] are files inside the app's storage (e.g. screenshots). */
data class ToolOutput(
    val text: String,
    val images: List<File> = emptyList(),
    val isError: Boolean = false,
    /** Files delivered to the user as cards in the chat (not sent to the model). */
    val files: List<File> = emptyList(),
    /** Safe mode: text shown to the user in the chat but never sent to the model (show_to_user). */
    val shown: com.agentr.safety.ShownBox? = null,
) {
    companion object {
        fun error(message: String) = ToolOutput(message, isError = true)
    }
}

class ToolContext(
    val context: Context,
    val graph: AppGraph,
    val conversationId: String,
    val settings: AppSettings,
    /** Id of the tool call being executed. */
    val callId: String,
)

interface AgentTool {
    /** snake_case identifier sent to the model. */
    val name: String
    /** Short Spanish label for the UI. */
    val title: String
    /** Instructions for the model (English). */
    val description: String
    val category: ToolCategory
    /** JSON schema of the arguments object. */
    val parameters: JsonObject
    val risk: ToolRisk get() = ToolRisk.SAFE
    /** Waits for the user (no time limit while it runs). */
    val waitsForUser: Boolean get() = false

    /** One-line Spanish description of what a call will do, shown in confirmations and the chat. */
    fun summarize(args: JsonObject): String = title

    suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput
}

/** Thrown by tools for user-facing failures; the message is sent to the model as an error result. */
class ToolException(message: String) : Exception(message)

// ---- JSON schema DSL -------------------------------------------------------------------------

class SchemaBuilder {
    private val props = LinkedHashMap<String, JsonObject>()
    private val required = mutableListOf<String>()

    fun add(name: String, required: Boolean, obj: JsonObject) {
        props[name] = obj
        if (required) this.required += name
    }

    fun string(name: String, description: String, required: Boolean = false, enum: List<String>? = null) =
        add(name, required, buildJsonObject {
            put("type", "string"); put("description", description)
            if (enum != null) put("enum", buildJsonArray { enum.forEach { add(JsonPrimitive(it)) } })
        })

    fun integer(name: String, description: String, required: Boolean = false) =
        add(name, required, buildJsonObject { put("type", "integer"); put("description", description) })

    fun number(name: String, description: String, required: Boolean = false) =
        add(name, required, buildJsonObject { put("type", "number"); put("description", description) })

    fun boolean(name: String, description: String, required: Boolean = false) =
        add(name, required, buildJsonObject { put("type", "boolean"); put("description", description) })

    fun stringArray(name: String, description: String, required: Boolean = false) =
        add(name, required, buildJsonObject {
            put("type", "array"); put("description", description)
            put("items", buildJsonObject { put("type", "string") })
        })

    /** Array of objects, each with the properties declared in [item]. */
    fun objectArray(name: String, description: String, required: Boolean = false, item: SchemaBuilder.() -> Unit) =
        add(name, required, buildJsonObject {
            put("type", "array"); put("description", description)
            put("items", SchemaBuilder().apply(item).build())
        })

    /** Free-form object (e.g. intent extras). */
    fun obj(name: String, description: String, required: Boolean = false) =
        add(name, required, buildJsonObject { put("type", "object"); put("description", description) })

    fun build(): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(props))
        put("required", JsonArray(required.map(::JsonPrimitive)))
    }
}

fun schema(block: SchemaBuilder.() -> Unit = {}): JsonObject = SchemaBuilder().apply(block).build()

// ---- Argument helpers ------------------------------------------------------------------------

private fun JsonObject.prim(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.contentOrNull == null }

fun JsonObject.str(key: String): String? = prim(key)?.contentOrNull
fun JsonObject.reqStr(key: String): String = str(key)?.takeIf { it.isNotEmpty() } ?: throw ToolException("Missing required argument '$key'")
fun JsonObject.int(key: String): Int? = prim(key)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
fun JsonObject.long(key: String): Long? = prim(key)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
fun JsonObject.double(key: String): Double? = prim(key)?.doubleOrNull
fun JsonObject.bool(key: String): Boolean? = prim(key)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }
fun JsonObject.strList(key: String): List<String>? = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
fun JsonElement.asString(): String? = (this as? JsonPrimitive)?.jsonPrimitive?.contentOrNull
