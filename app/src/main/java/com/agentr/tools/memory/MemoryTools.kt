package com.agentr.tools.memory

import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatTime
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool

fun memoryTools(): List<AgentTool> = listOf(remember, forget, listMemories)

private val MEMORY = ToolCategory.MEMORY

private val remember = tool(
    name = "remember",
    title = "Recordar",
    category = MEMORY,
    description = "Save a durable fact about the user (preferences, people, routines, important details) so you know it in future conversations. Store one concise, self-contained fact per call. Do not store secrets such as passwords.",
    parameters = schema { string("text", "The fact to remember", required = true) },
    summary = { a -> "Recordar: ${a.str("text").orEmpty().ellipsize(80)}" },
) { args ->
    val text = args.reqStr("text").trim()
    graph.memory.items.value.firstOrNull { it.text.equals(text, ignoreCase = true) }?.let {
        return@tool ok("Already remembered as [${it.id}].")
    }
    val entry = io { graph.memory.add(text) }
    ok("Remembered [${entry.id}]: ${entry.text}")
}

private val forget = tool(
    name = "forget",
    title = "Olvidar",
    category = MEMORY,
    description = "Delete a remembered fact by its id (see list_memories), e.g. when it is outdated or the user asks you to forget it.",
    parameters = schema { string("id", "Memory id", required = true) },
    summary = { a -> "Olvidar recuerdo ${a.str("id")}" },
) { args ->
    val id = args.reqStr("id")
    if (!io { graph.memory.remove(id) }) fail("No memory with id '$id'. Use list_memories.")
    ok("Forgot [$id].")
}

private val listMemories = tool(
    name = "list_memories",
    title = "Ver recuerdos",
    category = MEMORY,
    description = "List everything remembered about the user, with ids and dates.",
    summary = { "Ver recuerdos" },
) {
    val items = graph.memory.items.value
    ok(if (items.isEmpty()) "Nothing remembered yet." else items.joinToString("\n") { "[${it.id}] ${formatTime(it.createdAt)}: ${it.text}" })
}
