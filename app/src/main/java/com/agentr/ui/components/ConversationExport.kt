package com.agentr.ui.components

import android.content.Context
import android.content.Intent
import com.agentr.AppGraph
import com.agentr.core.model.Conversation
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.model.ToolStatus
import com.agentr.graph

/** Renders a conversation as Markdown: user/assistant text, reasoning omitted, tool calls as one-line quotes. */
fun conversationToMarkdown(graph: AppGraph, conversation: Conversation): String = buildString {
    append("# ").append(conversation.title).append("\n\n")
    append("_Exportado de Agentr · ").append(formatDateTime(System.currentTimeMillis())).append("_\n")
    val results = conversation.messages.asSequence()
        .filter { it.role == Role.TOOL }
        .flatMap { it.parts.asSequence() }
        .filterIsInstance<Part.ToolResult>()
        .associateBy { it.callId }
    var lastRole: Role? = null
    for (message in conversation.messages) {
        if (message.role == Role.TOOL || message.role == Role.SUMMARY) continue
        if (message.role != lastRole) {
            append("\n## ").append(if (message.role == Role.USER) "Tú" else "Agentr").append("\n\n")
            lastRole = message.role
        }
        for (part in message.parts) {
            when (part) {
                is Part.Text -> if (part.text.isNotBlank()) append(part.text.trim()).append("\n\n")
                is Part.Image -> append("_[imagen adjunta]_\n\n")
                is Part.ToolCall -> {
                    val display = toolDisplay(graph, part.name, part.arguments)
                    val status = when (results[part.id]?.status) {
                        ToolStatus.DONE -> if (results[part.id]?.isError == true) "error" else "hecho"
                        ToolStatus.ERROR -> "error"
                        ToolStatus.DENIED -> "denegada"
                        ToolStatus.CANCELLED, null -> "cancelada"
                    }
                    append("> **").append(display.title).append("**")
                    if (display.summary.isNotEmpty()) append(" — ").append(display.summary)
                    append(" _(").append(status).append(")_\n\n")
                }
                is Part.Reasoning, is Part.ToolResult, is Part.Summary -> Unit
            }
        }
        message.error?.let { append("> **Error:** ").append(it).append("\n\n") }
    }
}.trimEnd() + "\n"

/** Opens the share sheet with the conversation as Markdown text. */
fun shareConversation(context: Context, conversation: Conversation) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, conversation.title)
        putExtra(Intent.EXTRA_TEXT, conversationToMarkdown(context.graph, conversation))
    }
    context.startActivity(Intent.createChooser(send, "Exportar conversación"))
}
