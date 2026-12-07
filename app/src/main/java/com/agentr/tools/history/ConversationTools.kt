package com.agentr.tools.history

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolRisk
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatTime
import com.agentr.tools.int
import com.agentr.tools.io
import com.agentr.tools.normalizeName
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool

fun conversationTools(): List<AgentTool> =
    listOf(listConversations, searchConversations, readConversation, renameConversation, deleteConversation)

private val HISTORY = ToolCategory.CONVERSATIONS
private const val READ_CHAR_BUDGET = 24_000
private const val TOOL_TEXT_CHARS = 300

private fun ToolContext.conversation(id: String): Conversation =
    graph.conversations.get(id) ?: fail("No conversation with id '$id'. Use list_conversations or search_conversations.")

/** One line describing a conversation, for lists and search results. */
private fun ToolContext.headline(c: Conversation): String = buildString {
    append("[").append(c.id).append("] ").append(c.title)
    append(" — updated ").append(formatTime(c.updatedAt))
    append(" — ").append(c.messages.size).append(" messages (#0-#${c.messages.size - 1})")
    if (c.pinned) append(" — pinned")
    c.routineId?.let { id -> append(" — routine ").append(graph.routines.get(id)?.name ?: id) }
    if (c.id == conversationId) append(" — (this conversation)")
}

private val listConversations = tool(
    name = "list_conversations",
    title = "Listar conversaciones",
    category = HISTORY,
    description = "List the user's Agentr conversations (chats with you, including routine runs), most recent first, with ids, titles, dates and message counts. Use read_conversation to read one.",
    parameters = schema {
        integer("limit", "Maximum number of conversations (default 20, max 100)")
        integer("offset", "Skip this many (for paging, default 0)")
    },
    summary = { "Ver conversaciones" },
) { args ->
    val all = graph.conversations.conversations.value
    val offset = (args.int("offset") ?: 0).coerceAtLeast(0)
    val limit = (args.int("limit") ?: 20).coerceIn(1, 100)
    val page = all.drop(offset).take(limit)
    if (page.isEmpty()) return@tool ok(if (all.isEmpty()) "There are no conversations." else "No conversations at offset $offset (total ${all.size}).")
    val more = all.size - offset - page.size
    ok(buildString {
        append("${all.size} conversations").append(if (offset > 0) ", from #${offset + 1}" else "").append(":\n")
        page.forEach { append(headline(it)).append('\n') }
        if (more > 0) append("… $more more (use offset=${offset + page.size}).")
    }.trimEnd())
}

private val searchConversations = tool(
    name = "search_conversations",
    title = "Buscar en conversaciones",
    category = HISTORY,
    description = "Search all Agentr conversations for a word or phrase (case and accent insensitive) in titles and messages. Returns matching conversations with short snippets and message numbers; read more with read_conversation.",
    parameters = schema {
        string("query", "Text to look for", required = true)
        boolean("include_tools", "Also search tool calls and their results (default false)")
        integer("limit", "Maximum number of conversations (default 10, max 50)")
    },
    summary = { a -> "Buscar «${a.str("query").orEmpty().ellipsize(60)}» en las conversaciones" },
) { args ->
    val query = normalizeName(args.reqStr("query"))
    if (query.isEmpty()) fail("The query is empty.")
    val includeTools = args.bool("include_tools") == true
    val limit = (args.int("limit") ?: 10).coerceIn(1, 50)
    val results = io {
        graph.conversations.conversations.value.asSequence().mapNotNull { c ->
            val titleHit = normalizeName(c.title).contains(query)
            val snippets = c.messages.withIndex().mapNotNull { (index, m) ->
                snippet(searchableText(m, includeTools), query)?.let { "#$index ${speaker(m)}: $it" }
            }
            if (!titleHit && snippets.isEmpty()) null else Triple(c, titleHit, snippets)
        }.take(limit).toList()
    }
    if (results.isEmpty()) return@tool ok("No conversation mentions \"${args.str("query")}\".")
    ok(buildString {
        results.forEach { (c, titleHit, snippets) ->
            append(headline(c))
            if (titleHit) append(" — title matches")
            append('\n')
            snippets.take(3).forEach { append("  ").append(it).append('\n') }
            if (snippets.size > 3) append("  … ${snippets.size - 3} more matches\n")
        }
    }.trimEnd())
}

private val readConversation = tool(
    name = "read_conversation",
    title = "Leer conversación",
    category = HISTORY,
    description = "Read the messages of an Agentr conversation by id (see list_conversations / search_conversations), as a numbered transcript. Long conversations come in pages: use offset to continue. Tool calls are listed by name unless include_tools is true.",
    parameters = schema {
        string("id", "Conversation id", required = true)
        integer("offset", "First message number to show (default 0)")
        integer("limit", "Maximum number of messages (default 40)")
        boolean("include_tools", "Include tool arguments and results (truncated); default false")
    },
    summary = { a -> "Leer la conversación ${a.str("id")}" },
) { args ->
    val c = conversation(args.reqStr("id"))
    val offset = (args.int("offset") ?: 0).coerceAtLeast(0)
    val limit = (args.int("limit") ?: 40).coerceIn(1, 200)
    val includeTools = args.bool("include_tools") == true
    if (offset >= c.messages.size) return@tool ok("${headline(c)}\nNo messages from #$offset (it has ${c.messages.size}).")
    var next = offset
    val text = buildString {
        append(headline(c)).append('\n')
        append("Created ").append(formatTime(c.createdAt)).append('\n')
        for (index in offset until minOf(c.messages.size, offset + limit)) {
            val line = transcriptLine(index, c.messages[index], includeTools)
            if (line == null) {
                next = index + 1
                continue
            }
            if (length + line.length > READ_CHAR_BUDGET && next > offset) break
            append(line).append('\n')
            next = index + 1
        }
        if (next < c.messages.size) append("… messages #$next-#${c.messages.size - 1} not shown (use offset=$next).")
    }
    ok(text.trimEnd())
}

private val renameConversation = tool(
    name = "rename_conversation",
    title = "Renombrar conversación",
    category = HISTORY,
    description = "Change the title of an Agentr conversation.",
    parameters = schema {
        string("id", "Conversation id", required = true)
        string("title", "New title", required = true)
    },
    summary = { a -> "Renombrar conversación a «${a.str("title").orEmpty().ellipsize(60)}»" },
) { args ->
    val c = conversation(args.reqStr("id"))
    val title = args.reqStr("title").trim().ellipsize(120)
    graph.conversations.rename(c.id, title)
    ok("Renamed [${c.id}] from \"${c.title}\" to \"$title\".")
}

private val deleteConversation = tool(
    name = "delete_conversation",
    title = "Borrar conversación",
    category = HISTORY,
    description = "Permanently delete an Agentr conversation and its images. Cannot delete the conversation you are running in.",
    parameters = schema { string("id", "Conversation id", required = true) },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Borrar la conversación ${a.str("id")}" },
) { args ->
    val c = conversation(args.reqStr("id"))
    if (c.id == conversationId) fail("This is the current conversation; it cannot delete itself.")
    if (graph.agent.isRunning(c.id)) fail("That conversation is running right now; stop it first.")
    io { graph.conversations.delete(c.id) }
    ok("Deleted [${c.id}] \"${c.title}\".")
}

private fun speaker(m: ChatMessage) = when (m.role) {
    Role.USER -> "User"
    Role.ASSISTANT -> "Agentr"
    Role.TOOL -> "Tool"
    Role.SUMMARY -> "Summary"
}

private fun searchableText(m: ChatMessage, includeTools: Boolean): String = m.parts.joinToString("\n") { part ->
    when (part) {
        is Part.Text -> part.text
        is Part.Summary -> part.text
        is Part.ToolCall -> if (includeTools) "${part.name} ${part.arguments}" else ""
        is Part.ToolResult -> if (includeTools) part.content else ""
        is Part.Image, is Part.Reasoning -> ""
    }
}

/** A short excerpt around the first match of [query] (already normalized), or null. */
private fun snippet(text: String, query: String): String? {
    if (text.isBlank()) return null
    val normalized = normalizeName(text)
    val at = normalized.indexOf(query)
    if (at < 0) return null
    // Normalizing keeps the length for precomposed text; otherwise quote the normalized form.
    val source = if (normalized.length == text.trim().length) text.trim() else normalized
    val start = (at - 80).coerceAtLeast(0)
    val end = (at + query.length + 80).coerceAtMost(source.length)
    val prefix = if (start > 0) "…" else ""
    val suffix = if (end < source.length) "…" else ""
    return prefix + source.substring(start, end).replace('\n', ' ') + suffix
}

private fun transcriptLine(index: Int, m: ChatMessage, includeTools: Boolean): String? {
    val time = formatTime(m.createdAt)
    val pieces = m.parts.mapNotNull { part ->
        when (part) {
            is Part.Text -> part.text.takeIf { it.isNotBlank() }
            is Part.Image -> "[image]"
            is Part.Reasoning -> null
            is Part.Summary -> "[summary of the ${part.compactedMessages} earlier messages] ${part.text}"
            is Part.ToolCall -> if (includeTools) "→ ${part.name}(${part.arguments.ellipsize(TOOL_TEXT_CHARS)})" else "→ ${part.name}"
            is Part.ToolResult -> if (includeTools) "← ${part.name}: ${part.content.ellipsize(TOOL_TEXT_CHARS)}" else null
        }
    }
    val error = m.error?.let { "[error: $it]" }
    val body = (pieces + listOfNotNull(error)).joinToString("\n")
    if (body.isBlank()) return null
    return "#$index [$time] ${speaker(m)}: $body"
}
