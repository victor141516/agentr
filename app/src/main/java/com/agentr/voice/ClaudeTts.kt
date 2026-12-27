package com.agentr.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.agentr.AppGraph
import com.agentr.core.settings.AuthMethod
import com.agentr.llm.Endpoints
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit

/**
 * Claude's voice: the Claude app's read-aloud WebSocket (docs/tts-providers.md), with the Claude Code sign-in.
 * Text goes in as it is written (`text_chunk`), 16 kHz PCM16 comes back and plays on an AudioTrack, as call audio in
 * the conversation mode so the echo canceller removes it. It reads any language: the one in the
 * settings, or the one it guesses from the text when there is none.
 */
object ClaudeTts {
    data class VoiceOption(val id: String, val label: String)

    val VOICES = listOf(
        VoiceOption("buttery", "Buttery · hombre"),
        VoiceOption("mellow", "Mellow · hombre"),
        VoiceOption("airy", "Airy · mujer"),
        VoiceOption("glassy", "Glassy · mujer"),
        VoiceOption("rounded", "Rounded · mujer"),
    )

    private const val SAMPLE_RATE = 16_000
    private val HEADERS = setOf("Authorization", "User-Agent", "x-app")

    /** True when the Claude account is signed in (the voice needs it). */
    fun available(graph: AppGraph) = graph.auth.state.value.claude != null

    /** Languages offered in the settings: code to label. */
    val LANGUAGES = listOf("es" to "Español", "" to "Automático")

    /**
     * Start of an imaginary reply, sent with every text and never read: it tells the service that what follows is Spanish.
     * The URL's language=es would do it too, but it swaps the male voices for a female one. It has to be long: with a
     * short sentence the accent still comes out wrong.
     */
    private const val SPANISH_OPENING =
        "Hola, buenas. Vale, ahora mismo te cuento con calma lo que he encontrado sobre lo que me preguntabas."

    /** The language to read in: [override], else the one in the settings; empty = the service guesses it. */
    private fun language(graph: AppGraph, override: String?) = override ?: graph.settings.current.claudeVoiceLanguage

    private fun url(graph: AppGraph, voice: String, language: String) =
        Endpoints(graph.settings.current).claudeTextToSpeech + "?voice=" + voice +
            if (language.isEmpty() || language == "es") "" else "&language=$language"

    private fun textChunk(text: String, language: String) = buildJsonObject {
        put("type", JsonPrimitive("text_chunk"))
        put("text", JsonPrimitive(text))
        if (language == "es") put("reply_opening", JsonPrimitive(SPANISH_OPENING))
    }.toString()

    /** The whole of [text] as 16 kHz mono PCM16 (no playback), for the web remote; null on failure. */
    suspend fun synthesize(graph: AppGraph, text: String, voice: String, ratePercent: Int): ByteArray? {
        val auth = runCatching { graph.auth.headers(AuthMethod.CLAUDE_OAUTH) }.getOrElse { return null }
        val lang = language(graph, null)
        val req = Request.Builder().url(url(graph, voice, lang))
            .apply { auth.forEach { (k, v) -> if (k in HEADERS) header(k, v) } }.build()
        val out = java.io.ByteArrayOutputStream()
        val done = CompletableDeferred<Boolean>()
        val ws = graph.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build().newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val speed = ratePercent.coerceIn(50, 250) / 100.0
                if (speed != 1.0) webSocket.send("""{"type":"set_playback_speed","speed":$speed}""")
                webSocket.send(textChunk(text, lang))
                webSocket.send("""{ "type": "close_stream" }""")
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { synchronized(out) { out.write(bytes.toByteArray()) } }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if ("SpeechComplete" in text) done.complete(true)
                if ("SpeechError" in text || "\"error\"" in text) done.complete(false)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { done.complete(out.size() > 0) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { done.complete(false) }
        })
        val ok = kotlinx.coroutines.withTimeoutOrNull(60_000) { done.await() } == true
        ws.close(1000, null)
        return if (ok) synchronized(out) { out.toByteArray() } else null
    }

    /** A WAV file around 16 kHz mono PCM16. */
    fun wav(pcm: ByteArray): ByteArray {
        val b = java.nio.ByteBuffer.allocate(44 + pcm.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return b.array()
    }

    /**
     * One reading, made of one or more messages: open it with [open], feed text with [say], mark the end of each message
     * with [flush] and the end of the reading with [finish]; [stop] cuts it. [done] completes when the last audio has
     * played (true) or it was cut or failed (false).
     *
     * The service keeps a short text to itself until more text comes or the connection is closed. So each message has its
     * own connection ([Part]), closed as soon as the message is complete, and the player goes through them in order.
     */
    class Session(
        private val graph: AppGraph, private val voice: String, private val ratePercent: Int, private val callAudio: Boolean,
        language: String? = null,
    ) {
        private val language = language(graph, language)
        val done = CompletableDeferred<Boolean>()
        /** The voice started (true) or went silent with the reading still open (false). */
        @Volatile var onSound: ((Boolean) -> Unit)? = null

        /** One connection and the audio it returns. */
        private class Part {
            val opened = CompletableDeferred<Boolean>()
            val audio = Channel<ByteArray>(Channel.UNLIMITED)
            @Volatile var ws: WebSocket? = null
            @Volatile var ended = false
            fun end(cause: Throwable? = null) { ended = true; audio.close(cause) }
        }

        private sealed interface Command {
            data class Say(val text: String) : Command
            data object Warm : Command
            data object Flush : Command
        }

        private val commands = Channel<Command>(Channel.UNLIMITED)
        private val parts = Channel<Part>(Channel.UNLIMITED)
        /** The part that takes the text; only the sender touches it once the session is open. */
        @Volatile private var current: Part? = null
        private val live = java.util.concurrent.CopyOnWriteArrayList<Part>()
        @Volatile private var stopped = false
        private var track: AudioTrack? = null
        private var player: Thread? = null
        private var sender: Job? = null

        suspend fun open(): Boolean {
            val first = connect() ?: return false
            if (withTimeoutOrNull(10_000) { first.opened.await() } != true || stopped) { stop(); return false }
            startPlayer()
            sender = graph.scope.launch(Dispatchers.IO) { send() }
            return true
        }

        /** Opens the connection of a new message, whose audio plays after the previous ones; null without a session. */
        private suspend fun connect(): Part? {
            val auth = runCatching { graph.auth.headers(AuthMethod.CLAUDE_OAUTH) }.getOrElse { return null }
            if (stopped) return null
            val req = Request.Builder().url(url(graph, voice, language)).apply { auth.forEach { (k, v) -> if (k in HEADERS) header(k, v) } }.build()
            val client = graph.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
            val part = Part()
            live += part
            part.ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { part.opened.complete(true) }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { part.audio.trySend(bytes.toByteArray()) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val type = runCatching { com.agentr.core.AppJson.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content }.getOrNull()
                    when (type) {
                        "SpeechComplete" -> { part.end(); webSocket.close(1000, null) }
                        "SpeechError", "error" -> { VoiceTrace.raw("CLAUDE TTS $text"); part.end(IllegalStateException(text)); webSocket.close(1000, null) }
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { part.end(); webSocket.close(1000, null) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { part.end(); live -= part }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!stopped) VoiceTrace.raw("CLAUDE TTS FAIL ${t.message} ${response?.code}")
                    part.opened.complete(false)
                    part.end(t)
                    live -= part
                }
            })
            // OkHttp keeps what is sent before the connection opens, in order.
            val speed = ratePercent.coerceIn(50, 250) / 100.0
            if (speed != 1.0) part.ws?.send("""{"type":"set_playback_speed","speed":$speed}""")
            current = part
            parts.trySend(part)
            if (stopped) part.ws?.cancel()
            return part
        }

        /** Carries out the commands in order; it ends when [finish] closes them. */
        private suspend fun send() {
            for (c in commands) {
                if (stopped) return
                when (c) {
                    is Command.Say -> usable()?.ws?.send(textChunk(c.text, language))
                    Command.Warm -> usable()
                    Command.Flush -> closePart()
                }
            }
            closePart()
            parts.close()
        }

        private suspend fun usable(): Part? = current?.takeIf { !it.ended } ?: connect()

        private fun closePart() {
            current?.ws?.send(CLOSE_STREAM)
            current = null
        }

        fun say(text: String) {
            if (!stopped && text.isNotBlank()) commands.trySend(Command.Say(text))
        }

        /** A new message is being written: get its connection ready. */
        fun warm() { commands.trySend(Command.Warm) }

        /** The message is complete: read all of it now. More can follow. */
        fun flush() { commands.trySend(Command.Flush) }

        fun finish() { commands.close() }

        fun stop() {
            stopped = true
            commands.close()
            sender?.cancel()
            live.forEach { p -> runCatching { p.ws?.cancel() }; p.end() }
            parts.close()
            runCatching { track?.pause(); track?.flush() }
            player?.interrupt()
            done.complete(false)
        }

        private fun startPlayer() {
            val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(if (callAudio) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, SAMPLE_RATE)) // ~0.5 s
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            // By default it waits for a full buffer: a very short message would never sound while the reading is open.
            runCatching { t.setStartThresholdInFrames(SAMPLE_RATE / 8) }
            track = t
            player = Thread {
                var ok = true
                val out = Output(t)
                try {
                    kotlinx.coroutines.runBlocking {
                        while (!stopped) {
                            val part = out.next(parts) ?: break
                            while (!stopped) out.write(out.next(part.audio) ?: break)
                        }
                    }
                } catch (_: Exception) {
                    ok = false
                }
                // Let the buffer drain: wait until the head reaches what was written.
                val end = System.currentTimeMillis() + 3_000
                runCatching { while (!stopped && !out.drained() && System.currentTimeMillis() < end) Thread.sleep(20) }
                runCatching { t.stop() }
                t.release()
                live.forEach { p -> runCatching { p.ws?.close(1000, null) } }
                done.complete(ok && !stopped && out.written > 0)
            }.apply { name = "claude-tts"; start() }
        }

        /** Plays what arrives and tells when the voice starts and when it goes silent (used by the player thread only). */
        private inner class Output(private val t: AudioTrack) {
            var written = 0L
                private set
            private var sounding = false

            fun drained() = t.playbackHeadPosition >= written / 2

            fun write(chunk: ByteArray) {
                if (written == 0L) t.play()
                if (!sounding) { sounding = true; if (!stopped) onSound?.invoke(true) }
                t.write(chunk, 0, chunk.size)
                written += chunk.size
            }

            /** The next item of [from], or null when it is closed. Meanwhile, notices the voice running out of audio. */
            suspend fun <T : Any> next(from: Channel<T>): T? {
                var silentSince = 0L
                while (sounding) {
                    val r = select<ChannelResult<T>?> {
                        from.onReceiveCatching { it }
                        onTimeout(20) { null }
                    }
                    if (r != null) return r.getOrNull()
                    val now = System.currentTimeMillis()
                    if (!drained()) silentSince = 0L
                    else if (silentSince == 0L) silentSince = now
                    // Not at once: a late chunk is not a silence, and the headphones play with some delay.
                    else if (now - silentSince >= SILENCE_MS) { sounding = false; if (!stopped) onSound?.invoke(false) }
                }
                return from.receiveCatching().getOrNull()
            }
        }
    }

    private const val CLOSE_STREAM = """{ "type": "close_stream" }"""
    private const val SILENCE_MS = 400L
}
