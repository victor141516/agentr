package com.agentr.voice

import com.agentr.tools.normalizeName

/**
 * Conversation mode: the user asked to talk with pauses. What they say is kept as one message until it ends in one of
 * [phrases], or [timeoutMs] pass without a new word. [everyMessage]: it applies to every message, not just the next one.
 */
data class TalkHold(val phrases: List<String>, val timeoutMs: Long, val everyMessage: Boolean) {
    private val endings = phrases.map(::words).filter { it.isNotEmpty() }

    /**
     * Whether [text], said before a pause, ends in one of the phrases. A phrase followed by more than [EXTRA_WORDS] words
     * was part of the message; a few are fine ("continúa, por favor"). Accents, case and punctuation do not matter.
     */
    fun releasedBy(text: String): Boolean {
        val said = words(text)
        return endings.any { ending ->
            (0..EXTRA_WORDS).any { extra ->
                val end = said.size - extra
                end >= ending.size && said.subList(end - ending.size, end) == ending
            }
        }
    }

    companion object {
        const val EXTRA_WORDS = 3
        const val MIN_TIMEOUT_S = 15
        const val MAX_TIMEOUT_S = 120

        private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

        fun words(text: String): List<String> = normalizeName(text).split(SEPARATORS).filter { it.isNotEmpty() }
    }
}
