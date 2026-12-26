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
import kotlinx.coroutines.launch
import java.util.Locale

/** A voice offered in the settings. */
data class TtsVoiceInfo(val name: String, val label: String, val network: Boolean, val language: String = "es", val languageLabel: String = "Español")

/**
 * Reads assistant answers aloud with the system text-to-speech engine. One engine for the whole app;
 * [speaking] holds the key of what is being read (e.g. a turn id) so its button can show "stop".
 */
object ReadAloud {
    private var tts: TextToSpeech? = null
    private var ready: CompletableDeferred<Boolean>? = null
    private val _speaking = MutableStateFlow<String?>(null)
    val speaking: StateFlow<String?> = _speaking.asStateFlow()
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

    /**
     * Voices installed in the engine, in every language: Spanish first, then by language name; within a language,
     * Spain's voices first and offline before online. [language] is the ISO code, to group them in the settings.
     */
    suspend fun voices(context: Context): List<TtsVoiceInfo> {
        val engine = engine(context) ?: return emptyList()
        val es = Locale("es")
        val all = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
            .filter { "notInstalled" !in it.features.orEmpty() && it.locale.language.isNotEmpty() }
        return all.sortedWith(
            compareBy<Voice>(
                { it.locale.language != "es" },
                { it.locale.getDisplayLanguage(es).lowercase() },
                { it.locale.country != "ES" },
                { it.locale.getDisplayCountry(es) },
                { it.isNetworkConnectionRequired },
                { it.name },
            ),
        ).map { v ->
            val region = if (v.locale.country == "ES") "España" else v.locale.getDisplayCountry(es).ifEmpty { v.locale.getDisplayLanguage(es) }
            val id = v.name.substringAfter("-x-").substringBefore('-')
            TtsVoiceInfo(
                v.name,
                "$region · voz ${id.uppercase()}${if (v.isNetworkConnectionRequired) " (en línea)" else ""}",
                v.isNetworkConnectionRequired,
                v.locale.language,
                v.locale.getDisplayLanguage(es).replaceFirstChar { it.titlecase(es) },
            )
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
        // Claude's voice when chosen and signed in; Android otherwise or on failure.
        claude(context)?.let { (graph, voice) ->
            val text = if (preview) markdown else SpeechText.clean(markdown)
            if (text.isBlank()) return true
            stopAll()
            if (claudeSpeak(graph, key, voice, ratePercent, language?.language) { it.say(text); it.finish() }) return true
        }
        val engine = engine(context) ?: return false
        val chunks = SpeechText.chunks(if (preview) markdown else SpeechText.clean(markdown))
        if (chunks.isEmpty()) return true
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
        stopAll()
        _voiceBusy.value = false
        _speaking.value = null
    }

    private fun stopAll() {
        stream = null
        tts?.stop()
        claudeSession?.stop()
        claudeSession = null
    }

    // ---- Claude's voice ----------------------------------------------------------------------------------------

    @Volatile private var claudeSession: ClaudeTts.Session? = null

    /** The graph and Claude voice when the Claude provider is chosen and usable; null to use Android. */
    private fun claude(context: Context): Pair<com.agentr.AppGraph, String>? {
        val graph = (context.applicationContext as? com.agentr.AgentrApp)?.graph ?: return null
        val s = graph.settings.current
        if (s.ttsProvider != com.agentr.core.settings.TtsProvider.CLAUDE || !ClaudeTts.available(graph)) return null
        return graph to s.claudeVoice
    }

    /** Opens a Claude reading for [key], runs [feed] on it and keeps [speaking]/[voiceBusy] in step; false if it cannot open. */
    private suspend fun claudeSpeak(
        graph: com.agentr.AppGraph, key: String, voice: String, ratePercent: Int, language: String? = null, feed: (ClaudeTts.Session) -> Unit,
    ): Boolean {
        val session = ClaudeTts.Session(graph, voice, ratePercent, callAudio, language)
        session.onSound = { sounding ->
            if (claudeSession === session) {
                _voiceBusy.value = sounding
                VoiceTrace.mark(if (sounding) "tts_playing" else "tts_silent", "Claude")
            }
        }
        _speaking.value = key
        claudeSession = session
        if (!session.open()) {
            if (claudeSession === session) claudeSession = null
            _speaking.value = null
            VoiceTrace.mark("tts_fallback", "Claude no disponible: voz de Android")
            return false
        }
        feed(session)
        graph.scope.launch {
            session.done.await()
            if (claudeSession === session) {
                claudeSession = null
                _voiceBusy.value = false
                if (_speaking.value == key) _speaking.value = null
            }
        }
        return true
    }

    // ---- Streaming: read a reply while it is still being written --------------------------------------------

    /** The open streamed reading and how many pieces it queued so far. */
    private class Stream(val key: String) {
        var utterances = 0
    }

    @Volatile private var stream: Stream? = null

    /** Starts reading [key] in pieces: queue each with [say] as it is written and close it with [endStream]. */
    suspend fun beginStream(context: Context, key: String, voiceName: String, ratePercent: Int): Boolean {
        claude(context)?.let { (graph, voice) ->
            stopAll()
            if (claudeSpeak(graph, key, voice, ratePercent) {}) { stream = Stream(key); return true }
        }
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

    /** Queues [markdown] (cleaned for speech) after whatever [key] is already reading. */
    fun say(key: String, markdown: String) {
        val s = stream?.takeIf { it.key == key } ?: return
        claudeSession?.let { session ->
            val text = SpeechText.clean(markdown)
            if (text.isNotBlank()) { s.utterances++; VoiceTrace.mark("tts_queue", "Claude: ${text.take(60)}"); session.say(text + " ") }
            return
        }
        val engine = tts ?: return
        for (chunk in SpeechText.chunks(SpeechText.clean(markdown))) {
            val id = "${s.key}#${s.utterances++}"
            lastUtterance = id
            VoiceTrace.mark("tts_queue", "$id: ${chunk.take(60)}")
            engine.speak(chunk, TextToSpeech.QUEUE_ADD, Bundle(), id)
        }
    }

    /** A new message of [key] is being written: gets the voice ready for it. */
    fun prepare(key: String) {
        if (stream?.key == key) claudeSession?.warm()
    }

    /**
     * The message queued so far with [say] is complete, though more can follow: read it to its end now. Claude's voice
     * holds back a short text until it knows that nothing else comes; Android's reads each piece at once.
     */
    fun flush(key: String) {
        if (stream?.key == key) claudeSession?.flush()
    }

    /** Nothing more for [key]: [speaking] clears when the voice finishes what is queued. */
    fun endStream(key: String) {
        val s = stream?.takeIf { it.key == key } ?: return
        stream = null
        claudeSession?.let { session ->
            // Nothing was said: end now; otherwise [speaking] clears when the last audio has played.
            if (s.utterances == 0) { session.stop(); claudeSession = null; _speaking.value = null } else session.finish()
            return
        }
        // Nothing was ever queued, or the voice already went through every piece.
        if (s.utterances == 0 || lastUtterance == null || lastDone == lastUtterance) _speaking.value = null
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
