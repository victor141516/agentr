package com.agentr.voice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.util.Locale

/** A voice offered in the settings. */
data class TtsVoiceInfo(val name: String, val label: String, val network: Boolean)

/**
 * Reads assistant answers aloud with the system text-to-speech engine. One engine for the whole app;
 * [speaking] holds the key of what is being read (e.g. a turn id) so its button can show "stop".
 */
object ReadAloud {
    private var tts: TextToSpeech? = null
    private var ready: CompletableDeferred<Boolean>? = null
    private val _speaking = MutableStateFlow<String?>(null)
    val speaking: StateFlow<String?> = _speaking.asStateFlow()
    /** Text of the last thing read aloud (as spoken), used to recognise its echo in the microphone. */
    @Volatile var spokenText: String = ""
        private set
    @Volatile private var lastUtterance: String? = null

    private suspend fun engine(context: Context): TextToSpeech? {
        ready?.let { return if (it.await()) tts else null }
        val deferred = CompletableDeferred<Boolean>()
        ready = deferred
        val engine = TextToSpeech(context.applicationContext) { status -> deferred.complete(status == TextToSpeech.SUCCESS) }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) { if (id.endsWith("#0")) VoiceTrace.mark("tts_playing") }
            override fun onDone(id: String) { if (id == lastUtterance) _speaking.value = null }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { if (id == lastUtterance) _speaking.value = null }
            override fun onStop(id: String, interrupted: Boolean) { if (id == lastUtterance) _speaking.value = null }
        })
        tts = engine
        return if (deferred.await()) engine else { ready = null; tts = null; null }
    }

    /** Spanish (then any) voices installed in the engine, best first. */
    suspend fun voices(context: Context): List<TtsVoiceInfo> {
        val engine = engine(context) ?: return emptyList()
        val all = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
            .filter { "notInstalled" !in it.features.orEmpty() && it.locale.language == "es" }
        return all.sortedWith(compareBy<Voice>({ it.locale.country != "ES" }, { it.isNetworkConnectionRequired }, { it.name }))
            .map { v ->
                val region = if (v.locale.country == "ES") "España" else v.locale.getDisplayCountry(Locale("es"))
                val id = v.name.substringAfter("-x-").substringBefore('-')
                TtsVoiceInfo(v.name, "$region · voz ${id.uppercase()}${if (v.isNetworkConnectionRequired) " (en línea)" else ""}", v.isNetworkConnectionRequired)
            }
    }

    /**
     * Reads [markdown] (cleaned for speech) and marks [key] as speaking; replaces whatever was being read.
     * Single entry point for every spoken output (read-aloud button, conversation mode, the agent's speak tool), so
     * a future voice provider only has to be plugged in here. [language] overrides the configured voice.
     * Returns false when the engine is not available.
     */
    suspend fun speak(
        context: Context, key: String, markdown: String, voiceName: String, ratePercent: Int,
        preview: Boolean = false, language: Locale? = null,
    ): Boolean {
        val engine = engine(context) ?: return false
        val chunks = SpeechText.chunks(if (preview) markdown else SpeechText.clean(markdown))
        if (chunks.isEmpty()) return true
        spokenText = chunks.joinToString(" ")
        engine.stop()
        val voice = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
            .firstOrNull { it.name == voiceName && "notInstalled" !in it.features.orEmpty() }
        when {
            language != null -> engine.language = language
            voice != null -> engine.voice = voice
            else -> engine.language = Locale("es", "ES")
        }
        engine.setSpeechRate(ratePercent.coerceIn(50, 250) / 100f)
        _speaking.value = key
        chunks.forEachIndexed { i, chunk ->
            val id = "$key#$i"
            if (i == chunks.lastIndex) lastUtterance = id
            engine.speak(chunk, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle(), id)
        }
        return true
    }

    /** Like [speak] with the user's voice settings, and waits until it finishes (or is interrupted). */
    suspend fun speakAndWait(context: Context, graph: com.agentr.AppGraph, key: String, text: String, language: Locale? = null): Boolean {
        val s = graph.settings.current
        if (!speak(context, key, text, s.ttsVoice, s.ttsRatePercent, language = language)) return false
        speaking.first { it != key }
        return true
    }

    fun stop() {
        tts?.stop()
        _speaking.value = null
    }
}

/** Turns Markdown into text that sounds right when read aloud. */
object SpeechText {
    private const val MAX_CHUNK = 3500

    fun clean(md: String): String {
        var t = md.replace("\r", "")
        // Code blocks are not read; say that there is one.
        t = t.replace(Regex("```[\\s\\S]*?(```|$)"), "\n(bloque de código)\n")
        // Tables: keep the cell text of each row, separated by commas; drop separator rows.
        t = t.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                Regex("^\\|?\\s*:?-{2,}.*").matches(trimmed) && trimmed.all { it in "|:- " } -> ""
                trimmed.startsWith("|") && trimmed.endsWith("|") ->
                    trimmed.trim('|').split('|').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ") + "."
                else -> line
            }
        }
        // Links and images: keep the visible text.
        t = t.replace(Regex("!\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        t = t.replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        // Bare URLs: "enlace a dominio".
        t = t.replace(Regex("https?://(www\\.)?([^/\\s)]+)[^\\s)]*")) { "enlace a ${it.groupValues[2]}" }
        // Inline code: keep the text without backticks.
        t = t.replace(Regex("`([^`]*)`"), "$1")
        // Headings, quotes, list markers, rules.
        t = t.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        t = t.replace(Regex("(?m)^\\s*>\\s?"), "")
        t = t.replace(Regex("(?m)^\\s*([-*+]|\\d+[.)])\\s+"), "")
        t = t.replace(Regex("(?m)^\\s*([-*_]\\s*){3,}$"), "")
        // Emphasis and leftover symbols.
        t = t.replace(Regex("(\\*\\*|__|~~)"), "").replace(Regex("(?<![\\w*])[*_](?=\\S)|(?<=\\S)[*_](?![\\w*])"), "")
        t = t.replace("→", " a ").replace("…", "...")
        // A line ending without punctuation gets a pause.
        t = t.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("\n") { if (it.last() in ".,;:!?…)") it else "$it." }
        return t.trim()
    }

    /** Splits at sentence boundaries into pieces the engine accepts (max ~3500 chars). */
    fun chunks(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (sentence in text.split(Regex("(?<=[.!?:;\\n])\\s+"))) {
            if (current.length + sentence.length + 1 > MAX_CHUNK && current.isNotEmpty()) {
                out += current.toString(); current.clear()
            }
            if (sentence.length > MAX_CHUNK) sentence.chunked(MAX_CHUNK).forEach { out += it }
            else current.append(sentence).append(' ')
        }
        if (current.isNotBlank()) out += current.toString().trim()
        return out
    }
}
