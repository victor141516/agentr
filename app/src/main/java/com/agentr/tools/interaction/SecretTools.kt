package com.agentr.tools.interaction

import com.agentr.secrets.SecretText
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolOutput
import com.agentr.tools.bool
import com.agentr.tools.ok
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import kotlinx.serialization.json.JsonObject

fun secretTools(): List<AgentTool> = listOf(RequestSecretTool, listSecrets)

/** Asks the user for a key or password in a field of its own: the value is stored encrypted and never reaches the model. */
object RequestSecretTool : AgentTool {
    override val name = "request_secret"
    override val title = "Pedir una clave"
    override val category = ToolCategory.INTERACTION
    override val description =
        "Ask the user for a secret (API key, password, token) in a private field: you never see the value, it is stored encrypted " +
            "and you get only its name. Then write {{secret:NAME}} where the value goes, and the app puts it in when the tool runs: in " +
            "run_shell commands, in the text of type_text and screen_act, in file contents, URLs and messages. In tool results the value " +
            "is replaced by {{secret:NAME}}, so you may print it or use it in any command. Always use this instead of asking for a secret " +
            "in the chat. A name that already exists is replaced by the new value: to use a saved one, just write its reference (see " +
            "list_secrets). If the user saves the field empty, the saved secret is deleted; with delete=true you delete it yourself, " +
            "without asking. The run pauses until they answer."
    override val parameters: JsonObject = schema {
        string("name", "Name for it: capital letters, digits and _, e.g. OPENAI_API_KEY", required = true)
        string("purpose", "What it is for and where to find it, short and in the user's language (not needed with delete)")
        boolean("delete", "Delete the saved secret instead of asking for it (default false)")
    }
    override val waitsForUser = true

    override fun summarize(args: JsonObject): String =
        (if (args.bool("delete") == true) "Borrar " else "Pedir ") + args.str("name").orEmpty().take(40)

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val name = args.str("name")?.trim().orEmpty()
        if (!SecretText.validName(name)) return ToolOutput.error("Invalid name '${name.take(60)}': 2-40 capital letters, digits and _, starting with a letter.")
        val secrets = ctx.graph.secrets
        if (secrets.isReserved(name)) return ToolOutput.error("$name is provided by Agentr itself: it cannot be asked for, replaced or deleted. See list_secrets.")
        if (args.bool("delete") == true) return delete(ctx, name)
        val existed = secrets.has(name)
        val purpose = args.str("purpose")?.trim().orEmpty()
        val value = ctx.graph.agent.askSecret(ctx.conversationId, ctx.callId, name, purpose, existed)
            ?: return ToolOutput.error(
                "The user did not give $name." + (if (existed) " The one saved before is still there." else "") + " Do not ask for it in the chat.",
            )
        if (value.isEmpty()) return delete(ctx, name)
        secrets.put(name, value, purpose)
        val short = if (value.length < SecretText.MIN_HIDDEN) {
            " It has fewer than ${SecretText.MIN_HIDDEN} characters, so it is NOT replaced in results: printing it would show it."
        } else ""
        return ok("$name ${if (existed) "replaced" else "saved"}. Use it as ${SecretText.ref(name)}.$short")
    }

    private fun delete(ctx: ToolContext, name: String): ToolOutput {
        if (!ctx.graph.secrets.has(name)) return ok("There is no secret named $name.")
        ctx.graph.secrets.remove(name)
        return ok("$name deleted. Its value is no longer known, so it is not replaced in results any more.")
    }
}

private val listSecrets = tool(
    name = "list_secrets",
    title = "Claves guardadas",
    category = ToolCategory.INTERACTION,
    description = "List the names of the secrets the user has saved (never their values), and those Agentr provides, to use as {{secret:NAME}}.",
) {
    val items = graph.secrets.items.value.map { it.name to it.purpose } +
        graph.secrets.provided.map { it.name to "(provided by Agentr) ${it.purpose}" }
    ok(if (items.isEmpty()) "No secrets saved." else items.joinToString("\n") { (name, purpose) ->
        "- $name" + if (purpose.isEmpty()) "" else ": $purpose"
    })
}
