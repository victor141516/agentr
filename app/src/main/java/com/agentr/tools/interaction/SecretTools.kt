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
            "is replaced by {{secret:NAME}}. Always use this instead of asking for a secret in the chat. If it is already saved you are " +
            "told so and the user is not asked, unless replace=true (the saved one is wrong or expired). The run pauses until they answer."
    override val parameters: JsonObject = schema {
        string("name", "Name for it: capital letters, digits and _, e.g. OPENAI_API_KEY", required = true)
        string("purpose", "What it is for and where to find it, short and in the user's language", required = true)
        boolean("replace", "Ask again even if it is already saved (default false)")
    }
    override val waitsForUser = true

    override fun summarize(args: JsonObject): String = "Pedir ${args.str("name").orEmpty().take(40)}"

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val name = args.str("name")?.trim().orEmpty()
        if (!SecretText.validName(name)) return ToolOutput.error("Invalid name '${name.take(60)}': 2-40 capital letters, digits and _, starting with a letter.")
        val secrets = ctx.graph.secrets
        val usage = "Use it as ${SecretText.ref(name)}."
        if (secrets.has(name) && args.bool("replace") != true) return ok("$name is already saved. $usage")
        val purpose = args.str("purpose")?.trim().orEmpty()
        val value = ctx.graph.agent.askSecret(ctx.conversationId, ctx.callId, name, purpose)
            ?: return ToolOutput.error("The user did not give $name. Do not ask for it in the chat.")
        secrets.put(name, value, purpose)
        val short = if (value.length < SecretText.MIN_HIDDEN) " It is too short to be hidden in results: do not print it." else ""
        return ok("$name saved. $usage$short")
    }
}

private val listSecrets = tool(
    name = "list_secrets",
    title = "Claves guardadas",
    category = ToolCategory.INTERACTION,
    description = "List the names of the secrets the user has saved (never their values), to use as {{secret:NAME}}.",
) {
    val items = graph.secrets.items.value
    ok(if (items.isEmpty()) "No secrets saved." else items.joinToString("\n") { s ->
        "- ${s.name}" + if (s.purpose.isEmpty()) "" else ": ${s.purpose}"
    })
}
