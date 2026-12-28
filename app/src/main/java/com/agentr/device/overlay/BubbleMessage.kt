package com.agentr.device.overlay

import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Role
import com.agentr.safety.SafePolicy

/** The agent's message shown next to the bubble. Only stored messages count, so a text still being written never shows. */
internal data class BubbleMessage(val id: String, val text: String) {

    /** The text in pieces, each with whether it is untrusted (safe mode's box values, between markers). */
    fun pieces(): List<Pair<String, Boolean>> = buildList {
        var rest = text
        while (rest.isNotEmpty()) {
            val start = rest.indexOf(SafePolicy.DIRTY_START)
            if (start < 0) { add(rest to false); break }
            if (start > 0) add(rest.substring(0, start) to false)
            val end = rest.indexOf(SafePolicy.DIRTY_END, start).let { if (it < 0) rest.length else it }
            if (end > start + 1) add(rest.substring(start + 1, end) to true)
            rest = rest.substring(minOf(end + 1, rest.length))
        }
    }

    companion object {
        const val MAX_CHARS = 600

        /** The agent's latest message since the user last spoke; null when it had no text (it only used tools). */
        fun latest(messages: List<ChatMessage>): ChatMessage? =
            messages.asReversed().asSequence().takeWhile { it.role != Role.USER }
                .firstOrNull { it.role == Role.ASSISTANT }?.takeIf { it.text.isNotBlank() }
    }
}
