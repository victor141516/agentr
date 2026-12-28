package com.agentr.tools.interaction

import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolOutput
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.strList
import kotlinx.serialization.json.JsonObject

fun interactionTools(): List<AgentTool> = listOf(AskUserTool, todoWrite, letUserTalk, hangUp)

/** Asks the user to pick one of several options, shown as buttons in the chat, the floating bubble and the notification. */
object AskUserTool : AgentTool {
    const val NAME = "ask_user"
    /** Start of the result text; the chat shows what follows as the user's answer. */
    const val ANSWER_PREFIX = "The user answered: "
    private const val MIN_OPTIONS = 2
    private const val MAX_OPTIONS = 8

    override val name = NAME
    override val title = "Preguntar al usuario"
    override val category = ToolCategory.INTERACTION
    override val description =
        "Ask the user to choose between options, shown as buttons in the chat; over other apps, a notification and the floating bubble tell them. " +
            "Use it whenever you need a decision or a missing detail and the plausible answers are known " +
            "(which contact or file among several matches, which time, whether to do A or B) instead of asking in plain text. " +
            "The run pauses until the user taps an option; the result is the chosen option's text, or the user's own words " +
            "when allow_other is true. Give $MIN_OPTIONS-$MAX_OPTIONS short, distinct options (a few words each), " +
            "in the user's language; do not add an \"other\" option yourself, use allow_other."
    override val parameters: JsonObject = schema {
        string("question", "The question, short and in the user's language", required = true)
        stringArray("options", "$MIN_OPTIONS to $MAX_OPTIONS short options, each shown as a button", required = true)
        boolean("allow_other", "Also let the user type or dictate a different answer (default false)")
    }
    override val waitsForUser = true

    override fun summarize(args: JsonObject): String = args.str("question")?.ellipsize(100) ?: title

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val question = args.str("question")?.trim().orEmpty()
        if (question.isEmpty()) return ToolOutput.error("Missing required argument 'question'.")
        val options = args.strList("options").orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (options.size !in MIN_OPTIONS..MAX_OPTIONS) {
            return ToolOutput.error("Give between $MIN_OPTIONS and $MAX_OPTIONS distinct options as a JSON array of strings (got ${options.size}).")
        }
        val answer = ctx.graph.agent.askUser(ctx.conversationId, ctx.callId, question, options, args.bool("allow_other") == true)
        return ToolOutput(ANSWER_PREFIX + answer)
    }

    /** The user's answer from a finished call's result text, or null. */
    fun answerOf(resultText: String): String? = resultText.takeIf { it.startsWith(ANSWER_PREFIX) }?.removePrefix(ANSWER_PREFIX)
}
