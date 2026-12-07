package com.agentr.llm

import android.util.Base64
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Role
import com.agentr.core.model.ToolStatus
import java.io.File
import com.agentr.core.model.Part

/** Decides which images are attached in full: only the most recent [max] across the history. */
class ImageBudget(messages: List<ChatMessage>, max: Int) {
    private val allowed: Set<String> = buildSet {
        for (m in messages.asReversed()) {
            for (p in m.parts.asReversed()) {
                val paths = when (p) {
                    is Part.Image -> listOf(p.path)
                    is Part.ToolResult -> p.images.asReversed()
                    else -> emptyList()
                }
                for (path in paths) if (size < max) add(path)
            }
        }
    }

    /** Base64 JPEG/PNG data, or null when the image is over budget or missing. */
    fun load(path: String): String? {
        if (path !in allowed) return null
        val f = File(path)
        if (!f.isFile) return null
        return Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
    }

    companion object {
        const val OMITTED = "[Imagen antigua omitida para ahorrar contexto]"

        fun mime(path: String) = when (File(path).extension.lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }
    }
}

/** Guarantees API-valid history: every tool call gets a result and empty messages are dropped. */
fun sanitizeHistory(messages: List<ChatMessage>): List<ChatMessage> {
    val answered = messages.flatMap { m -> m.parts.filterIsInstance<Part.ToolResult>().map { it.callId } }.toSet()
    val out = ArrayList<ChatMessage>(messages.size + 2)
    var carry: List<Part.ToolResult> = emptyList()
    for (m in messages) {
        if (m.role == Role.TOOL && carry.isNotEmpty()) {
            out += m.copy(parts = m.parts + carry)
            carry = emptyList()
            continue
        }
        if (carry.isNotEmpty()) {
            out += ChatMessage("synthetic-${out.last().id}", Role.TOOL, carry, out.last().createdAt)
            carry = emptyList()
        }
        if (m.parts.isEmpty()) continue
        out += m
        carry = m.parts.filterIsInstance<Part.ToolCall>().filter { it.id !in answered }.map {
            Part.ToolResult(it.id, it.name, "Tool call was interrupted before it finished.", isError = true, status = ToolStatus.CANCELLED)
        }
    }
    if (carry.isNotEmpty()) out += ChatMessage("synthetic-${out.last().id}", Role.TOOL, carry, out.last().createdAt)
    return out
}
