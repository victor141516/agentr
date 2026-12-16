package com.agentr.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.agentr.AppGraph
import com.agentr.core.settings.AuthMethod
import com.agentr.llm.Endpoints
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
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
 * the conversation mode so the echo canceller removes it. It reads any language: the text decides.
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

    /** The whole of [text] as 16 kHz mono PCM16 (no playback), for the web remote; null on failure. */
    suspend fun synthesize(graph: AppGraph, text: String, voice: String, ratePercent: Int): ByteArray? {
        val auth = runCatching { graph.auth.headers(AuthMethod.CLAUDE_OAUTH) }.getOrElse { return null }
        val req = Request.Builder().url(Endpoints(graph.settings.current).claudeTextToSpeech + "?voice=" + voice)
            .apply { auth.forEach { (k, v) -> if (k in HEADERS) header(k, v) } }.build()
        val out = java.io.ByteArrayOutputStream()
        val done = CompletableDeferred<Boolean>()
        val ws = graph.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build().newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val speed = ratePercent.coerceIn(50, 250) / 100.0
                if (speed != 1.0) webSocket.send("""{"type":"set_playback_speed","speed":$speed}""")
                webSocket.send(buildJsonObject { put("type", JsonPrimitive("text_chunk")); put("text", JsonPrimitive(text)) }.toString())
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
     * One reading: open it with [open], feed text with [say], close with [finish]; [stop] cuts it. [done] completes
     * when the last audio has played (true) or the reading failed or was stopped (false).
     */
    class Session(private val graph: AppGraph, private val voice: String, private val ratePercent: Int, private val callAudio: Boolean) {
        val done = CompletableDeferred<Boolean>()
        /** Called once, when the first audio starts playing. */
        var onFirstAudio: (() -> Unit)? = null
        private var ws: WebSocket? = null
        private var track: AudioTrack? = null
        private val audio = Channel<ByteArray>(Channel.UNLIMITED)
        @Volatile private var stopped = false
        @Volatile private var opened = CompletableDeferred<Boolean>()
        private var player: Thread? = null

        suspend fun open(): Boolean {
            val auth = runCatching { graph.auth.headers(AuthMethod.CLAUDE_OAUTH) }.getOrElse { return false }
            val url = Endpoints(graph.settings.current).claudeTextToSpeech + "?voice=" + voice
            val req = Request.Builder().url(url).apply { auth.forEach { (k, v) -> if (k in HEADERS) header(k, v) } }.build()
            val client = graph.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
            ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val speed = ratePercent.coerceIn(50, 250) / 100.0
                    if (speed != 1.0) webSocket.send("""{"type":"set_playback_speed","speed":$speed}""")
                    opened.complete(true)
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { audio.trySend(bytes.toByteArray()) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val type = runCatching { com.agentr.core.AppJson.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content }.getOrNull()
                    when (type) {
                        "SpeechComplete" -> audio.close()
                        "SpeechError", "error" -> { VoiceTrace.raw("CLAUDE TTS $text"); audio.close(IllegalStateException(text)) }
                    }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { audio.close() }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    VoiceTrace.raw("CLAUDE TTS FAIL ${t.message} ${response?.code}")
                    opened.complete(false)
                    audio.close(t)
                }
            })
            if (!kotlinx.coroutines.withTimeoutOrNull(10_000) { opened.await() }.let { it == true }) { stop(); return false }
            startPlayer()
            return true
        }

        fun say(text: String) {
            if (stopped || text.isBlank()) return
            ws?.send(buildJsonObject { put("type", JsonPrimitive("text_chunk")); put("text", JsonPrimitive(text)) }.toString())
        }

        fun finish() { ws?.send("""{ "type": "close_stream" }""") }

        fun stop() {
            stopped = true
            runCatching { ws?.cancel() }
            audio.close()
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
            track = t
            player = Thread {
                var written = 0L
                var ok = true
                try {
                    kotlinx.coroutines.runBlocking {
                        for (chunk in audio) {
                            if (stopped) break
                            if (written == 0L) { t.play(); onFirstAudio?.invoke() }
                            t.write(chunk, 0, chunk.size)
                            written += chunk.size
                        }
                    }
                } catch (_: Exception) {
                    ok = false
                }
                // Let the buffer drain: wait until the head reaches what was written.
                if (!stopped && written > 0) {
                    val frames = written / 2
                    val end = System.currentTimeMillis() + 3_000
                    while (!stopped && t.playbackHeadPosition < frames && System.currentTimeMillis() < end) Thread.sleep(20)
                }
                runCatching { t.stop() }
                t.release()
                runCatching { ws?.close(1000, null) }
                done.complete(ok && !stopped && written > 0)
            }.apply { name = "claude-tts"; start() }
        }
    }
}
