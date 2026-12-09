package com.agentr.voice

import java.text.Normalizer

/**
 * Echo rejection at the transcript level, for external speakers (Android Auto, Bluetooth) where the phone's
 * acoustic echo canceller cannot see the audio: the car adds a variable delay and its own processing, so a signal
 * filter would not lock on. Instead, since we know exactly what the agent is saying, words of the transcription that
 * match the spoken text (allowing small recognition errors) are the agent's own voice; new words are the user.
 */
object EchoFilter {
    /** One of these alone is enough to interrupt, if the agent is not saying it. */
    private val INTERRUPT = setOf("para", "espera", "oye", "calla", "stop", "basta", "alto", "callate")

    private fun normalize(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    fun words(s: String): List<String> = normalize(s).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

    private fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }

    /** The word could be the recogniser's version of something the agent said. */
    private fun isEcho(word: String, spoken: Set<String>): Boolean {
        if (word in spoken) return true
        if (word.length < 4) return false
        val tolerance = 1 + word.length / 6
        return spoken.any { kotlin.math.abs(it.length - word.length) <= tolerance && editDistance(it, word) <= tolerance }
    }

    /** Words of [heard] not explained by the agent's [spokenText]. */
    fun novelWords(heard: String, spokenText: String): List<String> {
        val spoken = words(spokenText).toSet()
        return words(heard).filterNot { isEcho(it, spoken) }
    }

    /** True when [heard] contains the user's own words, not just the agent's voice coming back. */
    fun isUserSpeech(heard: String, spokenText: String): Boolean {
        if (spokenText.isBlank()) return heard.isNotBlank()
        val novel = novelWords(heard, spokenText)
        return novel.size >= 2 || (novel.size == 1 && novel[0] in INTERRUPT)
    }

    /** Drops the leading words that are the agent's echo, keeping the user's phrase with its punctuation. */
    fun stripEcho(heard: String, spokenText: String): String {
        if (spokenText.isBlank()) return heard
        val spoken = words(spokenText).toSet()
        val tokens = heard.trim().split(Regex("\\s+"))
        val firstUser = tokens.indexOfFirst { token -> words(token).any { !isEcho(it, spoken) } }
        return if (firstUser < 0) "" else tokens.drop(firstUser).joinToString(" ")
    }
}
