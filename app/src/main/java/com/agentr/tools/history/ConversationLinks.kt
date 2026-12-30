package com.agentr.tools.history

import com.agentr.core.AppJson
import com.agentr.core.model.Part
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A conversation to show as a card the user can tap; its title and date are looked up when it is drawn. */
data class ConversationLink(val id: String, val detail: String = "")

/** The conversations a tool call is about, read from what it stored, so it also works for old calls. */
object ConversationLinks {
    const val SHOW = "show_conversations"

    private const val UUID = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
    private val ID = Regex(UUID)
    /** A line of list_conversations / search_conversations (ToolContext.headline). */
    private val HEAD = Regex("^\\[($UUID)]")
    /** "#12 User: " before a snippet. */
    private val SPEAKER = Regex("^#\\d+ \\w+: ")
    private val CARDS_ONLY = setOf("list_conversations", "search_conversations", "read_conversation", "rename_conversation")

    /** Cards the agent put in the chat with show_conversations. */
    fun shown(call: Part.ToolCall, result: Part.ToolResult?): List<ConversationLink> =
        if (call.name != SHOW || result == null || result.isError) emptyList() else args(call)?.let(::parse).orEmpty()

    /** Conversations in the result of the other tools. */
    fun of(call: Part.ToolCall, result: Part.ToolResult): List<ConversationLink> = when {
        result.isError -> emptyList()
        call.name == "list_conversations" || call.name == "search_conversations" -> fromList(result.content)
        call.name == "read_conversation" || call.name == "rename_conversation" || call.name == "send_to_conversation" ->
            listOfNotNull(args(call)?.text("id")?.takeIf(ID::matches)?.let { ConversationLink(it) })
        call.name == "create_conversation" -> listOfNotNull(ID.find(result.content)?.let { ConversationLink(it.value) })
        else -> emptyList()
    }

    /** Whether the cards say all that matters to the user, so the result's text is not shown. */
    fun replaceText(tool: String) = tool in CARDS_ONLY

    /** The arguments of show_conversations. */
    fun parse(args: JsonObject): List<ConversationLink> = (args["conversations"] as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        o.text("id")?.let { ConversationLink(it, o.text("summary").orEmpty()) }
    }.distinctBy { it.id }

    private fun fromList(content: String): List<ConversationLink> {
        val links = LinkedHashMap<String, ConversationLink>()
        var last: String? = null
        for (line in content.lines()) {
            val head = HEAD.find(line)?.groupValues?.get(1)
            when {
                head != null -> { links.getOrPut(head) { ConversationLink(head) }; last = head }
                // The first snippet under a conversation.
                line.startsWith("  ") -> last?.let { id ->
                    val link = links.getValue(id)
                    if (link.detail.isEmpty() && !line.startsWith("  …")) links[id] = link.copy(detail = line.trim().replace(SPEAKER, ""))
                }
                // Safe mode names the ones that went into a box only by id.
                else -> ID.findAll(line).forEach { links.getOrPut(it.value) { ConversationLink(it.value) } }
            }
        }
        return links.values.toList()
    }

    private fun args(call: Part.ToolCall) = runCatching { AppJson.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull()

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
}
