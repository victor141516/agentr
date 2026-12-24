package com.agentr.secrets

import android.content.Context
import com.agentr.core.AppJson
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.store.KeystoreFile
import com.agentr.llm.LlmRequest
import com.agentr.tools.ToolException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * The user's secrets (API keys, passwords): encrypted at rest, outside the backups, and never shown to the agent or sent
 * to the AI provider. See [SecretText] for how they are used and hidden, and docs/secrets.md.
 */
class SecretStore(context: Context, private val live: List<Live> = emptyList()) {
    /**
     * A secret the app itself provides, with its value of the moment: never stored here, only usable in run_shell.
     * [available] is false when there is nothing to give (not signed in).
     */
    class Live(val name: String, val purpose: String, val available: () -> Boolean, val fetch: suspend () -> String)

    @Serializable
    private data class Entry(val name: String, val value: String, val purpose: String = "", val createdAt: Long = 0)

    /** What may be shown of a secret: everything but its value. */
    data class Info(val name: String, val purpose: String, val createdAt: Long, val hidden: Boolean)

    private val file = KeystoreFile(File(context.noBackupFilesDir, "secrets.bin"), "agentr_secrets")

    @Volatile private var entries: List<Entry> =
        file.read()?.let { runCatching { AppJson.decodeFromString(ListSerializer(Entry.serializer()), it) }.getOrNull() }.orEmpty()

    /** Last value given of each [live] secret, hidden like the user's. */
    @Volatile private var lent: Map<String, String> = emptyMap()

    @Volatile private var hider = newHider()
    private val state = MutableStateFlow(infos())

    val items: StateFlow<List<Info>> = state.asStateFlow()

    private fun newHider() = SecretText.Hider(lent + entries.associate { it.name to it.value })
    private fun infos() = entries.map { Info(it.name, it.purpose, it.createdAt, it.value.length >= SecretText.MIN_HIDDEN) }

    @Synchronized
    private fun save(next: List<Entry>) {
        file.write(AppJson.encodeToString(ListSerializer(Entry.serializer()), next))
        entries = next
        hider = newHider()
        state.value = infos()
    }

    @Synchronized
    fun put(name: String, value: String, purpose: String) {
        require(SecretText.validName(name)) { "Invalid secret name" }
        save(entries.filter { it.name != name } + Entry(name, value, purpose.trim().take(200), System.currentTimeMillis()))
    }

    @Synchronized
    fun remove(name: String) = save(entries.filter { it.name != name })

    /** The app's own secrets that can be used now. */
    val provided: List<Live> get() = live.filter { it.available() }

    /** Names the user cannot take. */
    fun isReserved(name: String) = live.any { it.name == name }

    /** The current value of a [live] secret, hidden from now on in results and requests. */
    private suspend fun lend(secret: Live): String {
        val value = try { secret.fetch() } catch (e: com.agentr.llm.LlmException) { throw ToolException("${secret.name}: ${e.message}") }
        synchronized(this) {
            if (lent[secret.name] != value) {
                lent = lent + (secret.name to value)
                hider = newHider()
            }
        }
        return value
    }

    fun has(name: String) = entries.any { it.name == name }

    private fun value(name: String) = entries.firstOrNull { it.name == name }?.value

    private fun requireKnown(text: String) {
        val unknown = SecretText.refs(text).filterNot(::has)
        unknown.firstOrNull(::isReserved)?.let { throw ToolException("$it can only be used in run_shell.") }
        if (unknown.isNotEmpty()) throw ToolException("No secret named ${unknown.joinToString()}. Ask the user for it with request_secret, or see list_secrets.")
    }

    // ---- Using -------------------------------------------------------------------------------------------------

    /** [text] with the values in; fails when it names a secret that does not exist. */
    fun resolve(text: String): String {
        requireKnown(text)
        return SecretText.resolve(text, ::value)
    }

    /** The arguments a tool runs with: values instead of references, only for the tools that may take them. */
    fun resolveArgs(tool: String, args: JsonObject): JsonObject {
        if (tool !in TAKES_SECRETS || SecretText.refs(args.toString()).isEmpty()) return args
        // Files may be about references themselves (documentation): unknown names stay as written.
        val lenient = tool in FILE_TOOLS
        fun walk(e: JsonElement): JsonElement = when (e) {
            is JsonNull -> e
            is JsonPrimitive -> if (e.isString) JsonPrimitive(if (lenient) SecretText.resolve(e.content, ::value) else resolve(e.content)) else e
            is JsonArray -> JsonArray(e.map(::walk))
            is JsonObject -> JsonObject(e.mapValues { walk(it.value) })
        }
        return walk(args) as JsonObject
    }

    /** A shell command with its secrets as environment variables; [exports] goes to the shell's standard input. */
    class ShellCommand(val command: String, val exports: String?)

    suspend fun forShell(command: String): ShellCommand {
        val names = SecretText.refs(command)
        if (names.isEmpty()) return ShellCommand(command, null)
        requireKnown(names.filterNot(::isReserved).joinToString("") { SecretText.ref(it) })
        val ready = SecretText.shellCommand(command) ?: throw ToolException(
            "A secret cannot be used inside or after a here-document (<<). Use printf, or write_file with the reference in its content.",
        )
        val values = names.associateWith { n -> live.firstOrNull { it.name == n }?.let { lend(it) } ?: value(n).orEmpty() }
        return ShellCommand(ready, SecretText.shellExports(values))
    }

    // ---- Hiding ------------------------------------------------------------------------------------------------

    fun hide(text: String): String = hider.hide(text)

    fun streamHider() = SecretText.StreamHider(hider)

    /** Last filter before the AI provider: no saved value leaves in the instructions or in any message. */
    fun hide(request: LlmRequest): LlmRequest {
        val h = hider
        if (h.isEmpty) return request
        return request.copy(system = h.hide(request.system), messages = request.messages.map { m -> hide(m, h) })
    }

    private fun hide(m: ChatMessage, h: SecretText.Hider): ChatMessage = m.copy(
        parts = m.parts.map { p ->
            when (p) {
                is Part.Text -> p.copy(text = h.hide(p.text))
                is Part.ToolCall -> p.copy(arguments = h.hide(p.arguments))
                is Part.ToolResult -> p.copy(content = h.hide(p.content))
                is Part.Summary -> p.copy(text = h.hide(p.text))
                // The provider signs its own reasoning: it cannot be changed, and it only ever saw hidden text.
                is Part.Reasoning, is Part.Image -> p
            }
        },
    )

    companion object {
        private val FILE_TOOLS = setOf("write_file", "edit_file")

        /** Tools whose arguments may hold a secret. run_shell and screen_act put it in themselves. */
        val TAKES_SECRETS = FILE_TOOLS + setOf(
            "type_text", "clipboard_set", "fetch_url", "open_url", "download_file", "start_intent",
            "send_sms", "whatsapp_message", "compose_email", "share_text",
        )
    }
}
