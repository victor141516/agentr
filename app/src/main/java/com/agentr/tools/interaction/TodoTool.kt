package com.agentr.tools.interaction

import com.agentr.core.model.TodoItem
import com.agentr.core.model.TodoStatus
import com.agentr.tools.ToolCategory
import com.agentr.tools.fail
import com.agentr.tools.ok
import com.agentr.tools.schema
import com.agentr.tools.tool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

const val TODO_TOOL = "todo_write"

/** The task list as one line per item, the way the model and the chat read it. */
fun renderTodo(items: List<TodoItem>): String = items.joinToString("\n") { item ->
    val mark = when (item.status) {
        TodoStatus.DONE -> "[x]"
        TodoStatus.IN_PROGRESS -> "[>]"
        TodoStatus.PENDING -> "[ ]"
    }
    "$mark ${item.text}"
}

internal val todoWrite = tool(
    name = TODO_TOOL,
    title = "Lista de tareas",
    category = ToolCategory.INTERACTION,
    description = "Write this conversation's task list, replacing the previous one entirely; the user sees it in the chat " +
        "and you get it back at the end of every request. Pass the whole list each time with each item's status: change " +
        "statuses as you work, add or remove items, or pass an empty list to close it. Exactly one item 'in_progress' " +
        "while working. Returns the list as stored.",
    parameters = schema {
        objectArray("items", "The full list, in order (empty closes it)", required = true) {
            string("text", "What to do, short and in the user's language", required = true)
            string("status", "Item state", required = true, enum = listOf("pending", "in_progress", "done"))
        }
    },
    summary = { a ->
        val items = (a["items"] as? JsonArray).orEmpty()
        if (items.isEmpty()) "Cerrar la lista de tareas"
        else "Lista de tareas: ${items.count { (it as? JsonObject)?.get("status")?.let { s -> (s as? JsonPrimitive)?.contentOrNull } == "done" }}/${items.size}"
    },
) { args ->
    val raw = args["items"] as? JsonArray ?: fail("Missing required argument 'items' (an array; empty closes the list).")
    val items = raw.mapIndexed { i, el ->
        val o = el as? JsonObject ?: fail("Item ${i + 1} is not an object with 'text' and 'status'.")
        val text = (o["text"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (text.isEmpty()) fail("Item ${i + 1} has no text.")
        val status = when ((o["status"] as? JsonPrimitive)?.contentOrNull) {
            "pending", null -> TodoStatus.PENDING
            "in_progress" -> TodoStatus.IN_PROGRESS
            "done" -> TodoStatus.DONE
            else -> fail("Item ${i + 1}: status must be pending, in_progress or done.")
        }
        TodoItem(text, status)
    }
    if (items.count { it.status == TodoStatus.IN_PROGRESS } > 1) fail("Only one item can be in_progress at a time.")
    graph.conversations.update(conversationId, touch = false) { it.copy(todo = items) }
    if (items.isEmpty()) ok("Task list closed.") else ok("Task list (${items.count { it.status == TodoStatus.DONE }}/${items.size} done):\n${renderTodo(items)}")
}
