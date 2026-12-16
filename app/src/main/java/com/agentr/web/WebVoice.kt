package com.agentr.web

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.agentr.AppGraph
import com.agentr.core.settings.VoiceEngine
import com.agentr.voice.CloudDictation
import com.agentr.voice.SpeechText
import com.agentr.voice.VoiceInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Voice for the web remote, processed entirely on the phone (docs/web-remote.md, "Voz"):
 * - Listening: the browser streams 16 kHz mono PCM16 over `/ws/voice`; the phone transcribes it with the same cloud
 *   engine as its own dictation. `?continuous=1` splits it into phrases like the conversation mode (each one sent as
 *   `{type:"phrase"}`); otherwise one dictation that ends with the text message `stop` (`{type:"final"}`).
 * - Speaking: `POST /api/tts {text}` returns WAV made by the phone's speech engine; the browser only plays it.
 */
class WebVoice(private val context: Context, private val graph: AppGraph) {

    /** The cloud engine to use: the preferred one when signed in, else any signed-in one; null when none. */
    fun engine(): VoiceEngine? {
        val auth = graph.auth.state.value
        val preferred = graph.settings.current.voiceEngine
        fun ok(e: VoiceEngine) = when (e) {
            VoiceEngine.CLAUDE -> auth.claude != null
            VoiceEngine.CODEX -> auth.codex != null
            VoiceEngine.GEMINI -> auth.google != null || auth.geminiKeyHint != null
            VoiceEngine.SYSTEM -> false
        }
        return listOf(preferred, VoiceEngine.CLAUDE, VoiceEngine.CODEX, VoiceEngine.GEMINI).firstOrNull(::ok)
    }

    fun listener(continuous: Boolean): WebSocketHandler = object : WebSocketHandler {
        private val audio = Channel<ByteArray>(Channel.UNLIMITED)
        private var job: Job? = null
        @Volatile private var segment: CloudDictation? = null

        override fun onOpen(ws: WebSocketConnection) {
            val engine = engine()
            if (engine == null) {
                ws.send(event("error", "Para usar la voz en la web inicia sesión en el móvil con Claude, ChatGPT o Gemini."))
                ws.close()
                return
            }
            ws.send(buildJsonObject { put("type", "ready"); put("engine", engine.label) }.toString())
            job = graph.scope.launch {
                try {
                    if (continuous) phrases(ws, engine) else dictation(ws, engine)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ws.send(event("error", e.message ?: "No se pudo transcribir."))
                } finally {
                    ws.close()
                }
            }
        }

        private suspend fun dictation(ws: WebSocketConnection, engine: VoiceEngine) = kotlinx.coroutines.coroutineScope {
            val s = CloudDictation(graph, engine, external = audio)
            segment = s
            val mirror = launch { s.partial.collect { ws.send(event("partial", it)) } }
            val text = s.run()
            mirror.cancel()
            ws.send(event("final", text))
        }

        private suspend fun phrases(ws: WebSocketConnection, engine: VoiceEngine) = kotlinx.coroutines.coroutineScope {
            var failures = 0
            while (!audio.isClosedForReceive) {
                val s = CloudDictation(graph, engine, external = audio)
                segment = s
                val mirror = launch { s.partial.collect { if (it.isNotBlank()) ws.send(event("partial", it)) } }
                val watcher = launch { VoiceInput.endOfPhrase(s, engine == VoiceEngine.CLAUDE) }
                val said = try {
                    s.run().also { failures = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (++failures >= 3) throw e
                    ""
                } finally {
                    watcher.cancel(); mirror.cancel()
                }
                if (said.isNotBlank()) ws.send(event("phrase", said.trim()))
            }
        }

        override fun onBinary(ws: WebSocketConnection, data: ByteArray) {
            audio.trySend(data)
        }

        override fun onText(ws: WebSocketConnection, text: String) {
            when (text) {
                "stop" -> { segment?.stop(); audio.close() }
                "ping" -> ws.send("""{"type":"pong"}""")
            }
        }

        override fun onClose(ws: WebSocketConnection) {
            audio.close()
            job?.cancel()
        }
    }

    private fun event(type: String, text: String) = buildJsonObject { put("type", type); put("text", text) }.toString()

    // ---- Speech ------------------------------------------------------------------------------------------------

    private var tts: TextToSpeech? = null
    private var ready: CompletableDeferred<Boolean>? = null
    private val pending = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val mutex = Mutex()

    /** A separate engine from the phone's own read-aloud, so both never cut each other. */
    private suspend fun engineTts(): TextToSpeech? {
        ready?.let { return if (it.await()) tts else null }
        val d = CompletableDeferred<Boolean>()
        ready = d
        val engine = TextToSpeech(context) { d.complete(it == TextToSpeech.SUCCESS) }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { pending.remove(id)?.complete(true) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { pending.remove(id)?.complete(false) }
        })
        tts = engine
        return if (d.await()) engine else { ready = null; tts = null; null }
    }

    /** WAV audio of [markdown] read with the user's voice settings; null when the engine fails. */
    suspend fun synthesize(markdown: String): ByteArray? = mutex.withLock {
        val text = SpeechText.clean(markdown).take(3_500)
        if (text.isBlank()) return null
        // Claude's voice when chosen; Android's engine if not, or if it fails.
        val st = graph.settings.current
        if (st.ttsProvider == com.agentr.core.settings.TtsProvider.CLAUDE && com.agentr.voice.ClaudeTts.available(graph)) {
            com.agentr.voice.ClaudeTts.synthesize(graph, text, st.claudeVoice, st.ttsRatePercent)?.let { return com.agentr.voice.ClaudeTts.wav(it) }
        }
        val engine = engineTts() ?: return null
        val s = graph.settings.current
        val voice = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet<Voice>())
            .firstOrNull { it.name == s.ttsVoice && "notInstalled" !in it.features.orEmpty() }
        if (voice != null) engine.voice = voice else engine.language = Locale("es", "ES")
        engine.setSpeechRate(s.ttsRatePercent.coerceIn(50, 250) / 100f)
        val id = UUID.randomUUID().toString()
        val dir = File(context.cacheDir, "web-tts").apply { mkdirs() }
        val file = File(dir, "$id.wav")
        val done = CompletableDeferred<Boolean>()
        pending[id] = done
        try {
            if (engine.synthesizeToFile(text, Bundle(), file, id) != TextToSpeech.SUCCESS) return null
            val ok = withTimeout(30_000) { done.await() }
            if (ok && file.isFile) file.readBytes() else null
        } finally {
            pending.remove(id)
            file.delete()
        }
    }

    fun shutdown() {
        tts?.shutdown()
        tts = null
        ready = null
    }
}
