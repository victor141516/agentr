package com.agentr.safety

import com.agentr.AppGraph
import com.agentr.core.AppJson
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.settings.AppSettings
import com.agentr.tools.ToolOutput
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Safe mode's runtime: every tool call of a conversation in safe mode goes through [before] and [after]. All of it is
 * code; nothing here asks a model whether something is allowed (docs/safe-mode.md, rules P1-P8).
 */
class SafeRuntime(private val graph: AppGraph) {

    val boxes by lazy { BoxStore(graph.app) }
    val audit by lazy { SafeAudit(graph.app) }
    val quarantine by lazy { Quarantine(graph) }

    fun dirtyRead(conversationId: String): Boolean = tasks[conversationId]?.dirtyRead == true

    /** DLP for text typed on screen: the user's own secrets. */
    fun knownSecretsForScreen(): List<String> = knownSecrets()

    /** Per conversation and task: untrusted content was read (P7), steps and quarantine calls so far (P8). */
    private class Task {
        @Volatile var dirtyRead = false
        @Volatile var quarantineCalls = 0
        @Volatile var plan: SafePlan.Plan? = null
    }

    private val tasks = ConcurrentHashMap<String, Task>()
    private fun task(id: String) = tasks.getOrPut(id) { Task() }

    /** A new message from the user starts a new task: the counters and the approved plan reset. */
    fun newTask(conversationId: String) {
        tasks.remove(conversationId)
    }

    fun plan(conversationId: String): SafePlan.Plan? = tasks[conversationId]?.plan
    fun setPlan(conversationId: String, plan: SafePlan.Plan) { task(conversationId).plan = plan }
    fun markDirtyRead(conversationId: String) { task(conversationId).dirtyRead = true }

    /** P8: at most [MAX_QUARANTINE] quarantined calls per task. */
    fun countQuarantine(conversationId: String): Boolean {
        val t = task(conversationId)
        if (t.quarantineCalls >= MAX_QUARANTINE) return false
        t.quarantineCalls++
        return true
    }

    // ---- Before a call -----------------------------------------------------------------------------------------

    /** What to do with a call: run it (with these arguments), ask the user first, or refuse it. */
    sealed interface Decision {
        data class Run(val args: JsonObject) : Decision
        /** Ask the user, showing [confirmation] (the real content, from code); then run with [args]. */
        data class Confirm(val args: JsonObject, val confirmation: Confirmation) : Decision
        data class Refuse(val reason: String) : Decision
    }

    /** What the out-of-band confirmation shows: built by code from the boxes, never written by a model. */
    data class Confirmation(
        val title: String,
        /** Where it goes (empty when it does not go anywhere). */
        val destination: String,
        /** The text that will actually be used, sanitized, in plain text. */
        val content: String,
        /** Where that text comes from (box ids, types and origins). */
        val provenance: String,
        val warnings: List<String> = emptyList(),
        /** Accepting it taints the conversation (the agent will read untrusted content). */
        val taints: Boolean = false,
        /** [content] holds untrusted text (from boxes): shown in the untrusted colour. */
        val dirtyContent: Boolean = false,
    )

    /**
     * Checks a call before running it. Box references in [args] are replaced by their content here, so the agent
     * never sees it; destinations may not come from boxes (P1); outputs from dirty content are sanitized (P6),
     * scanned for secrets (DLP) and confirmed (P2, P7); calls outside an approved plan are refused.
     */
    fun before(conversationId: String, tool: String, args: JsonObject, settings: AppSettings): Decision {
        val safety = SafePolicy.safety(tool)
        if (!SafePolicy.visible(tool, true)) {
            return Decision.Refuse("Tool '$tool' is not available in safe mode: use screen_act for the screen.")
        }
        val raw = args.toString()
        val referenced = SafePolicy.BOX_ID.findAll(raw).map { it.value }.toSet()
        if (referenced.isNotEmpty() && !safety.acceptsBoxes) {
            return Decision.Refuse("'$tool' does not accept box references in safe mode: its arguments persist or reach another agent with tools.")
        }
        // Every box must exist in this conversation.
        referenced.forEach { id -> boxes.get(conversationId, id) ?: return Decision.Refuse("Unknown box '$id' in this conversation.") }
        // P1: a destination never comes from a box.
        for (arg in safety.destinationArgs) {
            val v = args[arg] ?: continue
            if (SafePolicy.mentionsBox(v.toString())) {
                audit.log(conversationId, "blocked", "$tool: destination '$arg' came from a box")
                return Decision.Refuse("Blocked by safe mode: the destination '$arg' cannot come from a box (untrusted content). Use a destination the user gave.")
            }
        }
        // The plan (when required and approved) fixes the outputs and their destinations.
        val t = task(conversationId)
        if (settings.safeModePlan && safety.kind == SafePolicy.Kind.OUTPUT && tool != "propose_plan") {
            val plan = t.plan ?: return Decision.Refuse("Safe mode requires an approved plan before any output: call propose_plan first.")
            val dest = destinationOf(safety, args)
            if (!plan.allows(tool, dest)) {
                audit.log(conversationId, "blocked", "$tool to '$dest' is not in the approved plan")
                return Decision.Refuse("Blocked by safe mode: '$tool' to '$dest' is not in the approved plan. Propose a new plan if it is needed.")
            }
        }
        // Substitute box references by their content.
        val usedBoxes = referenced.toList()
        val substituted = if (usedBoxes.isEmpty() || !SafePolicy.substitutes(tool)) args else substitute(conversationId, args, sanitize = safety.kind == SafePolicy.Kind.OUTPUT,
            keepLinks = trustedDestination(safety, args, settings))

        // DLP on anything that leaves, always: secrets are blocked, not confirmed.
        val dest = destinationOf(safety, args)
        if (safety.kind == SafePolicy.Kind.OUTPUT) {
            val leaks = SafePolicy.leaks(substituted.toString(), knownSecrets())
            if (leaks.isNotEmpty()) {
                audit.log(conversationId, "blocked", "$tool: DLP ${leaks.joinToString { it.kind }}")
                return Decision.Refuse("Blocked by safe mode: the content would send sensitive data (${leaks.joinToString { it.kind }}). It was not sent.")
            }
        }

        // Confirmation, in one rule: nothing is confirmed while the agent itself has not read untrusted content. The
        // read that would bring it in is confirmed (warning that the conversation becomes tainted), and from then on
        // every action is. Boxes do not count: the agent never reads them.
        val tainted = isTainted(conversationId)
        val readsDirty = deliversDirty(tool, args, settings)
        val confirmReason = when {
            readsDirty && !tainted -> TAINT_WARNING
            tainted && safety.kind != SafePolicy.Kind.READ -> "La conversación está contaminada: el agente ya ha leído contenido no fiable, así que todas sus acciones se confirman."
            else -> null
        } ?: return Decision.Run(substituted)

        val content = if (readsDirty && !tainted) readBoxPreview(conversationId, args)
        else contentFor(conversationId, args, usedBoxes, substituted)
        val provenance = if (usedBoxes.isEmpty()) "Escrito por el agente." else usedBoxes.joinToString("\n") { id ->
            val b = boxes.get(conversationId, id)!!
            "Caja: ${b.type} de ${b.origin}" + if (b.taint.isNotEmpty()) " (a partir de ${b.taint.size} caja(s))" else ""
        }
        val warnings = buildList {
            add(confirmReason)
            if (dest.isNotEmpty() && !SafePolicy.fromUser(dest, userTexts(conversationId)) &&
                !SafePolicy.trusted(dest, settings.safeTrustedDestinations)) add("El destino no aparece en lo que has escrito.")
        }
        return Decision.Confirm(substituted, Confirmation(tool, dest, content, provenance, warnings, taints = readsDirty && !tainted,
            dirtyContent = usedBoxes.isNotEmpty() || (readsDirty && !tainted)))
    }

    /**
     * Whether running [tool] would put untrusted content in front of the agent itself: read_box. Quarantine answers
     * are all closed forms; a tool marked to deliver free content would go here.
     */
    fun deliversDirty(tool: String, args: JsonObject, settings: AppSettings): Boolean {
        if (tool == "quarantine_ask") return QuarantineAnswer.from(args).dirty
        // read_box hands a box's content to the agent itself.
        return tool == "read_box"
    }

    /** What the user sees before allowing read_box: where the box comes from and the content the agent will read. */
    private fun readBoxPreview(conversationId: String, args: JsonObject): String {
        val id = (args["box"] as? JsonPrimitive)?.content?.removePrefix("box:").orEmpty()
        val box = boxes.get(conversationId, id) ?: return "Caja desconocida."
        val text = boxes.content(conversationId, id).orEmpty()
        return "El agente leerá esta caja tal cual (${box.type} de ${box.origin}, ${box.size} caracteres):\n\n" +
            text.take(4_000) + if (text.length > 4_000) "\n\n… (${text.length - 4_000} caracteres más)" else ""
    }

    // ---- Taint of the conversation (persisted) -----------------------------------------------------------------

    fun isTainted(conversationId: String): Boolean = graph.conversations.get(conversationId)?.tainted == true

    /** The user accepted a read that brings untrusted content to the agent: the conversation is tainted for good. */
    fun taint(conversationId: String, why: String) {
        if (isTainted(conversationId)) return
        graph.conversations.update(conversationId, touch = false) { it.copy(tainted = true) }
        audit.log(conversationId, "tainted", why)
    }

    private fun destinationOf(safety: SafePolicy.Safety, args: JsonObject): String =
        safety.destinationArgs.mapNotNull { a -> args[a]?.let { (it as? JsonPrimitive)?.content ?: it.toString() } }
            .filter { it.isNotBlank() && it != "null" }.joinToString(", ")

    private fun trustedDestination(safety: SafePolicy.Safety, args: JsonObject, settings: AppSettings): Boolean {
        val dest = destinationOf(safety, args)
        return dest.isNotEmpty() && SafePolicy.trusted(dest, settings.safeTrustedDestinations)
    }

    /** The arguments with every box reference replaced by its (sanitized, for outputs) content. */
    private fun substitute(conversationId: String, args: JsonObject, sanitize: Boolean, keepLinks: Boolean): JsonObject {
        fun content(id: String): String? = boxes.content(conversationId, id)?.let { c ->
            // Untrusted text never brings a secret in: only the agent's own words may name one.
            com.agentr.secrets.SecretText.defuse(if (sanitize) SafePolicy.sanitize(c, keepLinks).text else c)
        }
        fun walk(e: JsonElement): JsonElement = when (e) {
            is JsonPrimitive -> if (e.isString) JsonPrimitive(SafePolicy.substitute(e.content, ::content)) else e
            is JsonArray -> JsonArray(e.map(::walk))
            is JsonObject -> JsonObject(e.mapValues { walk(it.value) })
            JsonNull -> e
        }
        return walk(args) as JsonObject
    }

    /** The content shown in a confirmation: the substituted text arguments (plain text). */
    private fun contentFor(conversationId: String, original: JsonObject, used: List<String>, substituted: JsonObject): String {
        val textArgs = substituted.entries.filter { (_, v) -> v is JsonPrimitive && v.isString }
            .joinToString("\n\n") { (k, v) -> "$k:\n${(v as JsonPrimitive).content}" }
        return textArgs.ifBlank { substituted.toString() }.take(20_000)
    }

    /** What the user wrote in this conversation (destinations must come from it). */
    private fun userTexts(conversationId: String): List<String> =
        graph.conversations.get(conversationId)?.messages.orEmpty().filter { it.role == Role.USER && it.sideChatId == null }
            .flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text } }

    /** The user's own secrets, to make sure none of them leaves (DLP). */
    private fun knownSecrets(): List<String> {
        val c = graph.credentials.current
        return listOfNotNull(
            c.codex?.accessToken, c.codex?.refreshToken, c.claude?.accessToken, c.claude?.refreshToken,
            c.google?.accessToken, c.google?.refreshToken, c.openAiApiKey, c.anthropicApiKey, c.geminiApiKey, c.screenPin,
        ).filter { it.isNotBlank() }
    }

    // ---- After a call ------------------------------------------------------------------------------------------

    /**
     * P: automatic interception. A tool that returns untrusted content has its result boxed; the agent gets only the
     * reference and metadata. Errors too (they may quote what was read), and anything said by a tool that ran with box
     * content in its arguments. [args] are the agent's own, with the references. Internal sources (configured) pass
     * through.
     */
    fun after(conversationId: String, tool: String, args: JsonObject, out: ToolOutput, settings: AppSettings): ToolOutput {
        val raw = args.toString()
        if (!SafePolicy.answerIsDirty(tool, raw, out.isError)) return out
        if (!SafePolicy.mentionsBox(raw)) {
            if (internalSource(tool, args, settings)) return out
            // Waiting a fixed time reads nothing.
            if (tool == "wait" && args["until_text"] == null) return out
        }
        task(conversationId).dirtyRead = true
        val box = boxes.put(
            conversationId, typeOf(tool), originOf(tool, args), out.text,
            images = out.images.map(File::getAbsolutePath),
        )
        audit.log(conversationId, "boxed", "${box.id} from $tool (${box.size} chars, ${out.images.size} images)")
        return ToolOutput(
            (if (out.isError) "The tool FAILED. Its error message" else "The tool ran. The result") +
                " went into a box (untrusted content; you cannot read it): ${box.describe()}.\n" +
                "To use it: quarantine_transform (make a text from it), quarantine_ask (a yes/no question), " +
                "show_to_user (the user reads it), or pass \"box:${box.id}\" as a text argument of a tool. " +
                "Only if none of that can work: read_box (needs the user's permission and taints the conversation).",
            isError = out.isError,
            files = out.files,
        )
    }

    private fun internalSource(tool: String, args: JsonObject, settings: AppSettings): Boolean {
        if (settings.safeTrustedSources.isEmpty()) return false
        val target = listOf("path", "url").firstNotNullOfOrNull { (args[it] as? JsonPrimitive)?.content } ?: return false
        return settings.safeTrustedSources.any { src ->
            target.startsWith(src) || SafePolicy.trusted(target, listOf(src))
        }
    }

    private fun typeOf(tool: String) = when (tool) {
        "fetch_url" -> "pagina"
        "web_search" -> "busqueda"
        "read_sms", "read_notifications" -> "mensaje"
        "read_file", "search_files", "list_files", "file_info" -> "archivo"
        "read_screen", "ocr_screen", "wait" -> "pantalla"
        "take_screenshot", "view_image" -> "captura"
        "read_conversation", "search_conversations" -> "conversacion"
        else -> "texto"
    }

    private fun originOf(tool: String, args: JsonObject): String {
        val key = listOf("url", "query", "path", "contact", "id", "package").firstOrNull { args[it] is JsonPrimitive }
        return if (key == null) tool else "$tool($key=${(args[key] as JsonPrimitive).content.take(80)})"
    }

    companion object {
        const val MAX_QUARANTINE = 80
        const val TAINT_WARNING = "El agente quiere leer él mismo el contenido no fiable de una caja. Si lo permites, la conversación " +
            "quedará contaminada y desde ese momento todas las acciones del agente te pedirán confirmación."
    }
}

/** Text the user sees in the chat but the model never gets (show_to_user). */
@kotlinx.serialization.Serializable
data class ShownBox(val title: String, val text: String)

/** Audit log of safe mode: references and decisions only, never box content or secrets. */
class SafeAudit(private val context: android.content.Context) {
    private val file get() = File(context.filesDir, "safe-audit.log")

    @Synchronized
    fun log(conversationId: String, event: String, detail: String) {
        val f = file
        if (f.length() > 1_000_000) f.writeText(f.readLines().takeLast(2_000).joinToString("\n", postfix = "\n"))
        f.appendText("${System.currentTimeMillis()} ${conversationId.take(8)} $event $detail\n")
    }

    fun read(): String = file.takeIf { it.isFile }?.readText().orEmpty()
}
