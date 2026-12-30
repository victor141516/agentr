package com.agentr.tools.history

import com.agentr.core.ConversationSearch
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
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import kotlinx.coroutines.flow.first

fun conversationTools(): List<AgentTool> =
    listOf(
        listConversations, searchConversations, readConversation, createConversation, sendToConversation,
        renameConversation, deleteConversation, showConversations,
    )

private val HISTORY = ToolCategory.CONVERSATIONS
private const val READ_CHAR_BUDGET = 24_000
private const val TOOL_TEXT_CHARS = 300

private fun ToolContext.conversation(id: String): Conversation =
    graph.conversations.get(id) ?: fail("No conversation with id '$id'. Use list_conversations or search_conversations.")

/**
 * Safe mode: a conversation is clean when it was created in safe mode and its agent never read untrusted content.
 * From a safe conversation, the others' titles and text are untrusted (they may hold anything): their titles are
 * hidden and what is read from them goes into a box. The current conversation is what the agent already knows.
 */
private fun Conversation.clean() = safeMode && !tainted

private fun ToolContext.guarded(c: Conversation) = settings.safeMode && c.id != conversationId && !c.clean()

/** Safe mode: [text] read from not-clean conversations goes into a box; the agent gets its reference. */
private fun ToolContext.boxed(text: String, origin: String): String {
    val box = graph.safety.boxes.put(conversationId, "conversacion", origin, text)
    graph.safety.markDirtyRead(conversationId)
    graph.safety.audit.log(conversationId, "boxed", "${box.id} from $origin (${box.size} chars)")
    return box.describe()
}

/** One line describing a conversation, for lists and search results. */
private fun ToolContext.headline(c: Conversation, reveal: Boolean = false): String = buildString {
    append("[").append(c.id).append("] ")
    if (guarded(c) && !reveal) append("(title hidden: not clean)") else append(c.title)
    if (settings.safeMode && c.id != conversationId) append(if (c.clean()) " — clean" else " — NOT clean (untrusted content)")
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
    description = "List the user's Agentr conversations (chats with you, including routine runs), most recent first, with ids, titles, dates and message counts. Use read_conversation to read one. " +
        "In safe mode each one is marked clean or NOT clean, and the titles of the not-clean ones are hidden.",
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
    description = "Search all Agentr conversations for a word or phrase (case and accent insensitive) in titles, working folder names and messages. Returns matching conversations with short snippets and message numbers; read more with read_conversation, and give the user the one they wanted with show_conversations. " +
        "In safe mode, matches in not-clean conversations go into a box (ask the quarantined agent about it, e.g. which conversation id is the one you need).",
    parameters = schema {
        string("query", "Text to look for", required = true)
        boolean("include_tools", "Also search tool calls and their results (default false)")
        integer("limit", "Maximum number of conversations (default 10, max 50)")
    },
    summary = { a -> "Buscar «${a.str("query").orEmpty().ellipsize(60)}» en las conversaciones" },
) { args ->
    val query = ConversationSearch.fold(args.reqStr("query")).trim()
    if (query.isEmpty()) fail("The query is empty.")
    val includeTools = args.bool("include_tools") == true
    val limit = (args.int("limit") ?: 10).coerceIn(1, 50)
    val results = io {
        graph.conversations.conversations.value.asSequence().mapNotNull { c ->
            val titleHit = query in ConversationSearch.fold(c.title) || ConversationSearch.folderOf(c)?.let { query in ConversationSearch.fold(it) } == true
            val snippets = c.messages.withIndex().mapNotNull { (index, m) ->
                ConversationSearch.snippet(searchableText(m, includeTools), query)?.let { "#$index ${speaker(m)}: $it" }
            }
            if (!titleHit && snippets.isEmpty()) null else Triple(c, titleHit, snippets)
        }.take(limit).toList()
    }
    if (results.isEmpty()) return@tool ok("No conversation mentions \"${args.str("query")}\".")
    fun render(list: List<Triple<Conversation, Boolean, List<String>>>) = buildString {
        list.forEach { (c, titleHit, snippets) ->
            append(headline(c, reveal = true))
            if (titleHit) append(" — title or folder matches")
            append('\n')
            snippets.take(3).forEach { append("  ").append(it).append('\n') }
            if (snippets.size > 3) append("  … ${snippets.size - 3} more matches\n")
        }
    }.trimEnd()
    val (hidden, open) = results.partition { guarded(it.first) }
    if (hidden.isEmpty()) return@tool ok(render(open))
    ok(buildString {
        if (open.isNotEmpty()) append(render(open)).append("\n\n")
        append("${hidden.size} not-clean conversation(s) also match; their ids, titles and snippets went into a box: ")
        append(boxed(render(hidden), "search_conversations(query=${args.str("query").orEmpty().take(60)})"))
        append(". Use quarantine_ask on it (e.g. a choice among these ids: ${hidden.joinToString { it.first.id }}) to find the one you need.")
    })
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
    if (guarded(c)) {
        return@tool ok("Conversation [${c.id}] is not clean: its transcript went into a box: " +
            boxed(headline(c, reveal = true) + "\n" + text.substringAfter('\n').trimEnd(), "read_conversation(id=${c.id})") + ".")
    }
    ok(text.trimEnd())
}

private const val MAX_CARDS = 10

private val showConversations = tool(
    name = ConversationLinks.SHOW,
    title = "Mostrar conversación",
    category = HISTORY,
    description = "Show the user a card for one or more Agentr conversations in the chat, with the title, the date and your summary; " +
        "tapping it opens that conversation. Use it when the user wants to find or go to a conversation, instead of writing its id. " +
        "Only the ones that fit, best first (max $MAX_CARDS).",
    parameters = schema {
        objectArray("conversations", "One per card", required = true) {
            string("id", "Conversation id (from list_conversations or search_conversations)", required = true)
            string("summary", "What it is about, in one short sentence in the user's language", required = true)
        }
    },
    summary = { a -> ConversationLinks.parse(a).size.let { if (it == 1) "1 conversación" else "$it conversaciones" } },
) { args ->
    val links = ConversationLinks.parse(args)
    if (links.isEmpty()) fail("Give at least one conversation, with its id and a summary.")
    if (links.size > MAX_CARDS) fail("At most $MAX_CARDS conversations.")
    links.forEach { if (conversation(it.id).id == conversationId) fail("[${it.id}] is this conversation: the user is already in it.") }
    ok("The user sees ${links.size} card(s) that open the conversation(s). Do not repeat their titles or ids.")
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
    ok(if (guarded(c)) "Renamed [${c.id}] to \"$title\"." else "Renamed [${c.id}] from \"${c.title}\" to \"$title\".")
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
    ok(if (guarded(c)) "Deleted [${c.id}]." else "Deleted [${c.id}] \"${c.title}\".")
}

/** Longest wait for another conversation's agent in one call; the tool call itself is cut at 180 s. */
private const val MAX_WAIT_S = 150

/** Assistant text after the last user message: the reply to what was just sent. */
private fun lastReply(c: Conversation): String {
    val lastUser = c.messages.indexOfLast { it.role == Role.USER }
    return c.messages.drop(lastUser + 1).filter { it.role == Role.ASSISTANT }
        .flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text } }
        .joinToString("\n\n").trim()
}

/** Sends [text] to [c] as the user and optionally waits for the reply. */
private suspend fun ToolContext.deliver(c: Conversation, text: String, waitS: Int): String {
    val delivery = graph.agent.sendOrQueue(c.id, text)
    if (waitS <= 0) {
        return if (delivery == com.agentr.agent.AgentManager.Delivery.QUEUED) {
            "Queued in [${c.id}]: its agent is busy and will get it when it finishes. Read the result later with read_conversation."
        } else {
            "Sent to [${c.id}]; its agent is working on it. Read the result later with read_conversation."
        }
    }
    val done = kotlinx.coroutines.withTimeoutOrNull(waitS * 1000L) {
        // Wait for that conversation's run to start (or the queued message to be taken) and then to end.
        kotlinx.coroutines.withTimeoutOrNull(5_000) { graph.agent.runs.first { it[c.id] != null } }
        graph.agent.runs.first { it[c.id] == null && graph.agent.queued.value[c.id].isNullOrEmpty() }
    } != null
    val now = graph.conversations.get(c.id) ?: return "Conversation [${c.id}] was deleted meanwhile."
    val reply = lastReply(now)
    // Safe mode: a reply from a conversation that is (or became) not clean is untrusted.
    if (guarded(now) && reply.isNotBlank()) {
        val ref = boxed(reply, "reply of conversation ${c.id}")
        return (if (!done) "Still working after $waitS s in [${c.id}]; partial reply" else "Reply in [${c.id}]") +
            " (not clean) went into a box: $ref."
    }
    return when {
        !done -> "Still working after $waitS s in [${c.id}]. Partial reply so far:\n${reply.ifBlank { "(nothing yet)" }}\nCheck again later with read_conversation."
        reply.isBlank() -> "Its agent finished in [${c.id}] without a text reply; read_conversation shows what it did."
        else -> "Reply in [${c.id}]:\n${reply.ellipsize(6_000)}"
    }
}

private val createConversation = tool(
    name = "create_conversation",
    title = "Crear conversación",
    category = HISTORY,
    description = "Create a new Agentr conversation, optionally with a first message sent as the user, so another agent works on " +
        "it separately (its own context, history and working directory). Use it to delegate a self-contained task or to " +
        "run things in parallel. Write the message as a complete request: the other agent does not see this " +
        "conversation. With wait_seconds it waits for the reply and returns it; otherwise it returns the new id at once " +
        "(read it later with read_conversation, or continue it with send_to_conversation).",
    parameters = schema {
        string("title", "Title shown in the conversation list", required = true)
        string("message", "First message, sent as if the user wrote it")
        string("working_directory", "Absolute project folder for that conversation (only if the user already approved it here)")
        integer("wait_seconds", "Wait up to this long for the reply (default 0 = do not wait, max 150)")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Crear la conversación «${a.str("title")}»" },
) { args ->
    val title = args.reqStr("title").trim().take(120).ifBlank { "Nueva conversación" }
    val dir = args.str("working_directory")?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
    // A working directory loads that project's instructions: only one already approved in this conversation.
    if (dir != null && dir != graph.conversations.get(conversationId)?.workingDirectory) {
        fail("working_directory must be this conversation's approved working directory; the other agent can ask the user with set_working_directory.")
    }
    // A safe conversation only creates safe ones: otherwise its agent could do through the other what it may not.
    val c = graph.conversations.create(title, safeMode = settings.safeMode || graph.conversations.safeModeDefault())
    if (dir != null) graph.conversations.update(c.id, touch = false) { it.copy(workingDirectory = dir) }
    val message = args.str("message")?.trim().orEmpty()
    if (message.isEmpty()) return@tool ok("Created [${c.id}] \"$title\". Send it work with send_to_conversation.")
    val waitS = (args.int("wait_seconds") ?: 0).coerceIn(0, MAX_WAIT_S)
    ok("Created [${c.id}] \"$title\". " + deliver(graph.conversations.get(c.id)!!, message, waitS))
}

private val sendToConversation = tool(
    name = "send_to_conversation",
    title = "Escribir en otra conversación",
    category = HISTORY,
    description = "Send a message to another Agentr conversation as if the user wrote it; that conversation's agent answers " +
        "with its own context. If it is busy, the message is queued and delivered when it finishes. With wait_seconds it " +
        "waits for the reply and returns it; otherwise read it later with read_conversation. Not for the current conversation.",
    parameters = schema {
        string("id", "Conversation id (from list_conversations, search_conversations or create_conversation)", required = true)
        string("message", "Message text, sent as the user", required = true)
        integer("wait_seconds", "Wait up to this long for the reply (default 0 = do not wait, max 150)")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Escribir en la conversación ${a.str("id")}" },
) { args ->
    val c = conversation(args.reqStr("id"))
    if (c.id == conversationId) fail("That is this conversation; just answer here.")
    val message = args.reqStr("message").trim()
    if (message.isEmpty()) fail("The message is empty.")
    ok(deliver(c, message, (args.int("wait_seconds") ?: 0).coerceIn(0, MAX_WAIT_S)))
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
