package com.agentr.ui.chat

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.model.Usage

/** A tool call paired with its result (null while it runs or when the turn was interrupted). */
data class ToolCallUi(val call: Part.ToolCall, val result: Part.ToolResult?)

/** Flattened rows of the message list; assistant turns are split into segments so the list stays lazy. */
sealed interface ChatItem {
    val key: String

    data class User(val message: ChatMessage) : ChatItem {
        override val key get() = "u-${message.id}"
    }

    data class AssistantHeader(override val key: String, val model: String?) : ChatItem
    data class Reasoning(override val key: String, val text: String) : ChatItem
    data class Text(override val key: String, val text: String) : ChatItem
    data class Images(override val key: String, val paths: List<String>) : ChatItem
    data class Tools(override val key: String, val calls: List<ToolCallUi>) : ChatItem
    data class Error(override val key: String, val message: String) : ChatItem

    /** End of an assistant turn: copy/regenerate actions and token usage. */
    data class TurnFooter(override val key: String, val text: String, val usage: Usage, val isLast: Boolean) : ChatItem

    /** Compaction point: older messages are replaced by [text] in requests (still shown above). */
    data class Summary(override val key: String, val text: String, val compactedMessages: Int, val encrypted: Boolean) : ChatItem
}

/** Builds list rows in chronological order. Tool results from TOOL messages are attached to their calls by id. */
fun buildChatItems(messages: List<ChatMessage>): List<ChatItem> {
    val results = HashMap<String, Part.ToolResult>()
    messages.forEach { m -> if (m.role == Role.TOOL) m.parts.forEach { if (it is Part.ToolResult) results[it.callId] = it } }

    val out = ArrayList<ChatItem>()
    val pendingCalls = ArrayList<ToolCallUi>()
    var turnOpen = false
    var turnStartId = ""
    val turnText = StringBuilder()
    var turnUsage = Usage()

    fun flushCalls() {
        if (pendingCalls.isNotEmpty()) {
            out += ChatItem.Tools("t-${pendingCalls.first().call.id}", pendingCalls.toList())
            pendingCalls.clear()
        }
    }

    fun closeTurn(isLast: Boolean) {
        if (!turnOpen) return
        flushCalls()
        out += ChatItem.TurnFooter("f-$turnStartId", turnText.toString().trim(), turnUsage, isLast)
        turnOpen = false
        turnText.clear()
        turnUsage = Usage()
    }

    for (message in messages) {
        when (message.role) {
            Role.USER -> {
                closeTurn(isLast = false)
                out += ChatItem.User(message)
            }

            Role.TOOL -> Unit

            Role.SUMMARY -> {
                closeTurn(isLast = false)
                message.parts.filterIsInstance<Part.Summary>().firstOrNull()?.let {
                    out += ChatItem.Summary("s-${message.id}", it.text, it.compactedMessages, it.native != null && it.text.isBlank())
                }
            }

            Role.ASSISTANT -> {
                if (!turnOpen) {
                    turnOpen = true
                    turnStartId = message.id
                    out += ChatItem.AssistantHeader("h-${message.id}", message.model)
                }
                message.usage?.let { turnUsage += it }
                message.parts.forEachIndexed { index, part ->
                    val key = "${message.id}-$index"
                    when (part) {
                        is Part.ToolCall -> pendingCalls += ToolCallUi(part, results[part.id])
                        is Part.Reasoning -> if (part.summary.isNotBlank()) {
                            flushCalls(); out += ChatItem.Reasoning("r-$key", part.summary.trim())
                        }
                        is Part.Text -> if (part.text.isNotBlank()) {
                            flushCalls(); out += ChatItem.Text("x-$key", part.text.trim())
                            if (turnText.isNotEmpty()) turnText.append("\n\n")
                            turnText.append(part.text.trim())
                        }
                        is Part.Image -> {
                            flushCalls(); out += ChatItem.Images("i-$key", listOf(part.path))
                        }
                        is Part.ToolResult, is Part.Summary -> Unit
                    }
                }
                message.error?.let {
                    flushCalls(); out += ChatItem.Error("e-${message.id}", it)
                }
            }
        }
    }
    closeTurn(isLast = true)
    return out
}
