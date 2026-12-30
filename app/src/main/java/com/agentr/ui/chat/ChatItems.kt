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
    /** Files delivered by share_file, shown as tappable cards. */
    data class Files(override val key: String, val paths: List<String>) : ChatItem
    /** Safe mode: content shown to the user by show_to_user (the model never saw it). */
    data class Shown(override val key: String, val box: com.agentr.safety.ShownBox) : ChatItem
    /** Conversations the agent shows with show_conversations, as cards that open them. */
    data class Conversations(override val key: String, val links: List<com.agentr.tools.history.ConversationLink>) : ChatItem
    data class Tools(override val key: String, val calls: List<ToolCallUi>) : ChatItem
    /** A side conversation ("BTW"), after the turn it started in. */
    data class Side(override val key: String, val side: com.agentr.core.model.SideChat) : ChatItem
    /** The message that handed a side conversation to the agent. */
    data class SideDelivered(override val key: String, val side: com.agentr.core.model.SideChat?) : ChatItem
    data class Error(override val key: String, val message: String) : ChatItem

    /** End of an assistant turn: copy/regenerate actions and token usage. */
    data class TurnFooter(
        override val key: String,
        val text: String,
        val usage: Usage,
        val isLast: Boolean,
        /** Last message of the turn (assistant or tool result): a fork keeps everything up to it. */
        val lastMessageId: String,
    ) : ChatItem

    /** Compaction point: older messages are replaced by [text] in requests (still shown above). */
    data class Summary(override val key: String, val text: String, val compactedMessages: Int, val encrypted: Boolean) : ChatItem
}

/** Builds list rows in chronological order. Tool results from TOOL messages are attached to their calls by id. */
/**
 * [slots]: safe mode puts the boxes' values in the agent's text for the user's eyes ({{box:ID}} → value; marked = with the
 * untrusted markers for display, unmarked for copying). Identity by default.
 */
fun buildChatItems(
    messages: List<ChatMessage>,
    slots: (text: String, marked: Boolean) -> String = { t, _ -> t },
    sideChats: List<com.agentr.core.model.SideChat> = emptyList(),
): List<ChatItem> {
    val sidesAt = sideChats.groupBy { com.agentr.agent.SideChats.anchor(messages, it) }
    val results = HashMap<String, Part.ToolResult>()
    messages.forEach { m -> if (m.role == Role.TOOL) m.parts.forEach { if (it is Part.ToolResult) results[it.callId] = it } }

    val out = ArrayList<ChatItem>()
    val pendingCalls = ArrayList<ToolCallUi>()
    var turnOpen = false
    var turnStartId = ""
    var turnLastId = ""
    val turnText = StringBuilder()
    var turnUsage = Usage()

    fun flushCalls() {
        if (pendingCalls.isNotEmpty()) {
            out += ChatItem.Tools("t-${pendingCalls.first().call.id}", pendingCalls.toList())
            val files = pendingCalls.flatMap { it.result?.files.orEmpty() }
            if (files.isNotEmpty()) out += ChatItem.Files("d-${pendingCalls.first().call.id}", files)
            pendingCalls.mapNotNull { c -> c.result?.shown?.let { c.call.id to it } }
                .forEach { (id, box) -> out += ChatItem.Shown("s-$id", box) }
            pendingCalls.forEach { c ->
                val links = com.agentr.tools.history.ConversationLinks.shown(c.call, c.result)
                if (links.isNotEmpty()) out += ChatItem.Conversations("c-${c.call.id}", links)
            }
            pendingCalls.clear()
        }
    }

    val sidesOfTurn = ArrayList<com.agentr.core.model.SideChat>()
    fun flushSides() {
        sidesOfTurn.forEach { out += ChatItem.Side("b-${it.id}", it) }
        sidesOfTurn.clear()
    }

    fun closeTurn(isLast: Boolean) {
        if (!turnOpen) return
        flushCalls()
        out += ChatItem.TurnFooter("f-$turnStartId", turnText.toString().trim(), turnUsage, isLast, turnLastId)
        turnOpen = false
        turnText.clear()
        turnUsage = Usage()
    }

    for ((index, message) in messages.withIndex()) {
        when (message.role) {
            Role.USER -> {
                closeTurn(isLast = false)
                flushSides()
                out += if (message.sideChatId == null) ChatItem.User(message)
                else ChatItem.SideDelivered("v-${message.id}", sideChats.firstOrNull { it.id == message.sideChatId })
            }

            Role.TOOL -> if (turnOpen) turnLastId = message.id

            Role.SUMMARY -> {
                closeTurn(isLast = false)
                flushSides()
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
                turnLastId = message.id
                message.usage?.let { turnUsage += it }
                message.parts.forEachIndexed { partIndex, part ->
                    val key = "${message.id}-$partIndex"
                    when (part) {
                        is Part.ToolCall -> pendingCalls += ToolCallUi(part, results[part.id])
                        is Part.Reasoning -> if (part.summary.isNotBlank()) {
                            flushCalls(); out += ChatItem.Reasoning("r-$key", part.summary.trim())
                        }
                        is Part.Text -> if (part.text.isNotBlank()) {
                            flushCalls(); out += ChatItem.Text("x-$key", slots(part.text.trim(), true))
                            if (turnText.isNotEmpty()) turnText.append("\n\n")
                            turnText.append(slots(part.text.trim(), false))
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
        sidesAt[index]?.let { sidesOfTurn += it }
    }
    closeTurn(isLast = true)
    flushSides()
    return out
}
