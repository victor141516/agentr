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
    /** Pieces read aloud recently (time, text): their echo can reach the microphone well after a new reading starts. */
    private val recent = java.util.concurrent.ConcurrentLinkedDeque<Pair<Long, String>>()

    /** Everything read aloud in the last [ECHO_WINDOW_MS] (as spoken), used to recognise its echo in the microphone. */
    val spokenText: String
        get() {
            val since = System.currentTimeMillis() - ECHO_WINDOW_MS
            while (recent.peekFirst()?.let { it.first < since && recent.size > 1 } == true) recent.pollFirst()
            return recent.filter { it.first >= since }.joinToString(" ") { it.second }
        }

    private fun remember(text: String) {
        recent.addLast(System.currentTimeMillis() to text)
        while (recent.size > 200) recent.pollFirst()
    }

    private const val ECHO_WINDOW_MS = 90_000L

    /** Conversation mode: play the voice as call audio, so the echo canceller can remove it from the microphone. */
    @Volatile var callAudio = false

    private fun applyAttributes(engine: TextToSpeech) {
        engine.setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(if (callAudio) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION else android.media.AudioAttributes.USAGE_ASSISTANT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
    }
    @Volatile private var lastUtterance: String? = null
    @Volatile private var lastDone: String? = null
    private val _voiceBusy = MutableStateFlow(false)
    /** True while the voice is actually sounding (a streamed reading can be open but silent, waiting for text). */
    val voiceBusy: StateFlow<Boolean> = _voiceBusy.asStateFlow()

    private suspend fun engine(context: Context): TextToSpeech? {
        ready?.let { return if (it.await()) tts else null }
        val deferred = CompletableDeferred<Boolean>()
        ready = deferred
        val engine = TextToSpeech(context.applicationContext) { status -> deferred.complete(status == TextToSpeech.SUCCESS) }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) { _voiceBusy.value = true; if (id.endsWith("#0")) VoiceTrace.mark("tts_playing") }
            // A streamed reading still being written does not end when the voice catches up with the text.
            override fun onDone(id: String) { lastDone = id; if (id == lastUtterance) _voiceBusy.value = false; if (id == lastUtterance && stream?.let { id.startsWith(it.key + "#") } != true) _speaking.value = null }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { lastDone = id; if (id == lastUtterance) _voiceBusy.value = false; if (id == lastUtterance && stream?.let { id.startsWith(it.key + "#") } != true) _speaking.value = null }
            override fun onStop(id: String, interrupted: Boolean) { if (id == lastUtterance) { _voiceBusy.value = false; _speaking.value = null } }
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
        remember(chunks.joinToString(" "))
        engine.stop()
        applyAttributes(engine)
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
        stream = null
        tts?.stop()
        _voiceBusy.value = false
        _speaking.value = null
    }

    // ---- Streaming: read a reply while it is still being written --------------------------------------------

    /** The open streamed reading: what of the text was already queued, and how many utterances so far. */
    private class Stream(val key: String) {
        var consumed = 0
        var utterances = 0
        val spoken = StringBuilder()
        var finished = false
    }

    @Volatile private var stream: Stream? = null

    /** Starts reading [key] in pieces: feed it with [feedStream] as the text grows and close it with [endStream]. */
    suspend fun beginStream(context: Context, key: String, voiceName: String, ratePercent: Int): Boolean {
        val engine = engine(context) ?: return false
        engine.stop()
        val voice = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
            .firstOrNull { it.name == voiceName && "notInstalled" !in it.features.orEmpty() }
        if (voice != null) engine.voice = voice else engine.language = Locale("es", "ES")
        engine.setSpeechRate(ratePercent.coerceIn(50, 250) / 100f)
        applyAttributes(engine)
        stream = Stream(key)
        lastUtterance = null
        _speaking.value = key
        return true
    }

    /**
     * The whole text written so far ([markdown]); the sentences completed since the last call are queued after
     * what is being read. An unfinished sentence waits for the next call (or [endStream]). The first [settled]
     * characters are final (e.g. messages already saved, like the sentence before tool calls) and are read whole.
     */
    fun feedStream(key: String, markdown: String, settled: Int = 0) {
        val s = stream?.takeIf { it.key == key } ?: return
        if (markdown.length < s.consumed) return
        val ready = maxOf(SpeechText.completedPrefix(markdown, s.consumed), settled.coerceAtMost(markdown.length))
        if (ready > s.consumed) {
            queue(s, markdown.substring(s.consumed, ready))
            s.consumed = ready
        }
    }

    /** No more text for [key]: reads what is left and marks the end, so [speaking] clears when the voice finishes. */
    fun endStream(key: String, markdown: String) {
        val s = stream?.takeIf { it.key == key } ?: return
        if (markdown.length > s.consumed) queue(s, markdown.substring(s.consumed))
        s.consumed = markdown.length
        s.finished = true
        stream = null
        // Nothing was ever queued (empty reply), or the voice already went through every piece.
        if (s.utterances == 0 || lastUtterance == null || lastDone == lastUtterance) _speaking.value = null
    }

    private fun queue(s: Stream, markdown: String) {
        val engine = tts ?: return
        for (chunk in SpeechText.chunks(SpeechText.clean(markdown))) {
            val id = "${s.key}#${s.utterances++}"
            lastUtterance = id
            s.spoken.append(chunk).append(' ')
            remember(chunk)
            engine.speak(chunk, TextToSpeech.QUEUE_ADD, Bundle(), id)
        }
    }
}

/** Turns Markdown into text that sounds right when read aloud. */
object SpeechText {
    private const val MAX_CHUNK = 3500

    /**
     * Where the text that can already be read ends, from [from]: after the last complete sentence (., !, ?, … or a
     * line break followed by more text), never inside an open code block or table row. Returns [from] when nothing
     * new is complete.
     */
    fun completedPrefix(md: String, from: Int): Int {
        if (md.length <= from) return from
        // An unclosed code block: wait until it closes.
        val fences = Regex("```").findAll(md).count()
        val limit = if (fences % 2 == 1) md.lastIndexOf("```") else md.length
        var end = from
        Regex("[.!?…](?=\\s)|\\n").findAll(md.substring(0, limit)).forEach { m ->
            if (m.range.last + 1 > end) end = m.range.last + 1
        }
        return end
    }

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
