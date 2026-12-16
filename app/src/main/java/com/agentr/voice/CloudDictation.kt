package com.agentr.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.agentr.AppGraph
import com.agentr.core.AppJson
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.VoiceEngine
import com.agentr.llm.Endpoints
import com.agentr.llm.GeminiEndpoint
import com.agentr.llm.toBody
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import com.agentr.llm.LlmException
import com.agentr.llm.await
import com.agentr.llm.httpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.sqrt

/** A dictation failure with a message ready for the user. */
class DictationException(message: String) : Exception(message)

/**
 * Dictation through the signed-in subscription: Claude Code's live `voice_stream` WebSocket, or the
 * ChatGPT transcription endpoint Codex uses (each phrase uploaded as soon as the user pauses).
 *
 * Records 16 kHz mono PCM until [stop] (pauses do not end it) or a safety time limit. One instance per capture.
 */
class CloudDictation(
    private val graph: AppGraph,
    private val engine: VoiceEngine,
    /** Record with echo cancellation (VOICE_COMMUNICATION), to listen while the phone itself is speaking. */
    private val echoCancel: Boolean = false,
    /**
     * Audio from elsewhere instead of the phone's microphone (the web remote's browser): 16 kHz mono PCM16 chunks.
     * Closing the channel ends the capture like [stop].
     */
    private val external: kotlinx.coroutines.channels.ReceiveChannel<ByteArray>? = null,
) {

    enum class Phase { CONNECTING, LISTENING, TRANSCRIBING }

    private val _phase = MutableStateFlow(Phase.CONNECTING)
    private val _partial = MutableStateFlow("")
    private val _level = MutableStateFlow(0f)
    val phase: StateFlow<Phase> = _phase
    /** Transcript so far: word by word with Claude, phrase by phrase with Codex. */
    val partial: StateFlow<String> = _partial
    /** Microphone level, 0..1. */
    val level: StateFlow<Float> = _level

    private val _phraseEnds = MutableStateFlow(0)
    /**
     * Phrases the server has confirmed as finished (Claude's TranscriptEndpoint, sent after a pause), counted only
     * while recording and when some text was heard. Codex never increments it.
     */
    val phraseEnds: StateFlow<Int> = _phraseEnds

    @Volatile private var stopRequested = false

    /** Ends the recording now and transcribes what was said. Pauses never end it on their own. */
    /**
     * Ends now and returns the text already confirmed, without waiting for the server to flush (used when Claude
     * has just confirmed the end of the phrase, so there is nothing left to wait for).
     */
    fun finishNow() {
        skipFinalize = true
        stopRequested = true
    }

    @Volatile private var skipFinalize = false

    fun stop() {
        stopRequested = true
    }

    /** Records and transcribes; returns the text (blank when nothing was understood). Cancel to abort. */
    suspend fun run(): String = when (engine) {
        VoiceEngine.CLAUDE -> runClaude()
        VoiceEngine.CODEX -> runCodex()
        VoiceEngine.GEMINI -> runGemini()
        VoiceEngine.SYSTEM -> error("The system recognizer is not a cloud engine")
    }

    private val endpoints get() = Endpoints(graph.settings.current)
    private val language: String get() = Locale.getDefault().language.ifBlank { "es" }

    // ---- Microphone ----------------------------------------------------------------------------

    /**
     * Captures audio until [stop] (or [MAX_RECORDING_MS]), calling [onChunk] for every ~100 ms of PCM with
     * whether it sounds like speech. Pauses do not end the capture.
     */
    @SuppressLint("MissingPermission") // Callers check RECORD_AUDIO before starting.
    private suspend fun capture(onChunk: suspend (ByteArray, Boolean) -> Unit) {
        if (external != null) captureExternal(external, onChunk) else captureMic(onChunk)
    }

    /** Same as the microphone capture, reading the chunks a remote client sends. */
    private suspend fun captureExternal(source: kotlinx.coroutines.channels.ReceiveChannel<ByteArray>, onChunk: suspend (ByteArray, Boolean) -> Unit) {
        _phase.value = Phase.LISTENING
        var elapsedMs = 0L
        try {
            while (kotlinx.coroutines.currentCoroutineContext().isActive && !stopRequested && elapsedMs < MAX_RECORDING_MS) {
                // Wake up now and then to notice stop() even when no audio arrives.
                val next = kotlinx.coroutines.withTimeoutOrNull(200) { source.receiveCatching() } ?: continue
                val chunk = next.getOrNull() ?: break
                if (chunk.isEmpty()) continue
                val db = dbfs(chunk)
                _level.value = ((db + 50f) / 40f).coerceIn(0f, 1f)
                elapsedMs += chunk.size * 1000L / BYTES_PER_SECOND
                onChunk(chunk, db > SPEECH_DBFS)
            }
        } finally {
            _level.value = 0f
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun captureMic(onChunk: suspend (ByteArray, Boolean) -> Unit) =
        withContext(Dispatchers.IO) {
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val record = AudioRecord(
                if (echoCancel) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, CHUNK_BYTES * 4),
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw DictationException("No se pudo abrir el micrófono.")
            }
            // The microphone the user chose (long press on the mic button), when connected. Without a choice, in the
            // car prefer the car's own microphone (Bluetooth hands-free): it sits by the driver and the car cancels its
            // own speakers' echo; the phone's mic in a holder or pocket hears the speakers loudly.
            val am = graph.app.getSystemService(android.media.AudioManager::class.java)
            val chosen = Microphones.resolve(graph.app, graph.settings.current.microphone)
            val carMic = chosen.device ?: if (graph.settings.current.microphone.isEmpty() && AudioRoute.external(graph.app)) {
                am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == android.media.AudioDeviceInfo.TYPE_BUS }
            } else null
            if (carMic != null) runCatching { record.preferredDevice = carMic }
            // A Bluetooth microphone only records in communication mode (hands-free profile). The conversation mode is
            // already in it; a plain dictation enters it just while recording.
            val btCall = carMic != null && carMic.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO && am.mode != android.media.AudioManager.MODE_IN_COMMUNICATION
            if (btCall) {
                am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                am.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.productName == carMic.productName }
                    ?.let { am.setCommunicationDevice(it) }
            } else if (carMic != null && am.mode == android.media.AudioManager.MODE_IN_COMMUNICATION && carMic.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                am.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.productName == carMic.productName }
                    ?.let { am.setCommunicationDevice(it) }
            }
            val aec = if (echoCancel && android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                runCatching { android.media.audiofx.AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true } }.getOrNull()
            } else null
            try {
                record.startRecording()
                VoiceTrace.mark(
                    "mic_recording",
                    listOfNotNull(
                        if (echoCancel) "con cancelación de eco (${aec != null})" else null,
                        carMic?.let { "micrófono: ${it.productName} (tipo ${it.type})" } ?: "micrófono del móvil",
                        if (AudioRoute.external(graph.app)) "altavoces externos" else null,
                    ).joinToString(", "),
                )
                _phase.value = Phase.LISTENING
                val buffer = ByteArray(CHUNK_BYTES)
                var elapsedMs = 0L
                while (isActive && !stopRequested && elapsedMs < MAX_RECORDING_MS) {
                    val n = record.read(buffer, 0, buffer.size)
                    if (n < 0) throw DictationException("Error del micrófono ($n).")
                    if (n == 0) continue
                    val chunk = buffer.copyOf(n)
                    val db = dbfs(chunk)
                    _level.value = ((db + 50f) / 40f).coerceIn(0f, 1f)
                    elapsedMs += n * 1000L / BYTES_PER_SECOND
                    if (db > SPEECH_DBFS) VoiceTrace.markSpeech()
                    VoiceTrace.voiceActivity(db > SPEECH_DBFS)
                    onChunk(chunk, db > SPEECH_DBFS)
                }
            } finally {
                runCatching { aec?.release() }
                runCatching { record.stop() }
                record.release()
                _level.value = 0f
                if (btCall) runCatching { am.clearCommunicationDevice(); am.mode = android.media.AudioManager.MODE_NORMAL }
            }
        }

    private fun dbfs(pcm: ByteArray): Float {
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0
        val count = samples.remaining()
        if (count == 0) return -90f
        while (samples.hasRemaining()) {
            val s = samples.get() / 32768.0
            sum += s * s
        }
        val rms = sqrt(sum / count)
        return if (rms <= 1e-6) -90f else (20 * log10(rms)).toFloat()
    }

    // ---- Codex: upload each phrase as soon as the speaker pauses ---------------------------------------

    /**
     * The endpoint only transcribes whole files, so the recording is cut at short pauses and every phrase is
     * uploaded while the user keeps talking; the text grows phrase by phrase.
     */
    private suspend fun runCodex(): String {
        graph.auth.headers(AuthMethod.CODEX_OAUTH) // Fails fast when not signed in.
        return runPhrased { wav -> transcribeCodex(wav, forceRefresh = false) }
    }

    private suspend fun runGemini(): String {
        geminiMethod() // Fails fast when not signed in.
        return runPhrased { wav -> transcribeGemini(wav) }
    }

    /** Cuts the recording at short pauses and transcribes each phrase with [transcribe] while the user keeps talking. */
    private suspend fun runPhrased(transcribe: suspend (ByteArray) -> String): String = coroutineScope {
        val phrases = Channel<ByteArray>(Channel.UNLIMITED)
        val texts = mutableListOf<String>()
        val uploader = launch {
            for (pcm in phrases) {
                val text = transcribe(wav(pcm))
                if (text.isNotBlank()) {
                    texts += text
                    _partial.value = texts.joinToString(" ")
                }
            }
        }
        val phrase = ByteArrayOutputStream()
        var phraseHasSpeech = false
        var sentAny = false
        var quietMs = 0L
        capture { chunk, speech ->
            phrase.write(chunk)
            if (speech) {
                phraseHasSpeech = true
                quietMs = 0
            } else {
                quietMs += chunk.size * 1000L / BYTES_PER_SECOND
            }
            val phraseMs = phrase.size() * 1000L / BYTES_PER_SECOND
            when {
                phraseHasSpeech && quietMs >= PHRASE_PAUSE_MS && phraseMs >= MIN_PHRASE_MS -> {
                    phrases.send(phrase.toByteArray())
                    phrase.reset()
                    phraseHasSpeech = false
                    sentAny = true
                }
                // Drop leading silence, keeping a little in case speech is just starting.
                !phraseHasSpeech && phraseMs >= MAX_LEADING_SILENCE_MS -> {
                    val bytes = phrase.toByteArray()
                    val keep = bytes.copyOfRange(bytes.size - LEAD_IN_BYTES, bytes.size)
                    phrase.reset()
                    phrase.write(keep)
                }
            }
        }
        // The tail cut by "stop"; quiet audio too when nothing was sent yet (in case the level check missed it).
        if (phrase.size() > 0 && (phraseHasSpeech || !sentAny)) phrases.send(phrase.toByteArray())
        phrases.close()
        _phase.value = Phase.TRANSCRIBING
        uploader.join()
        texts.joinToString(" ")
    }

    private suspend fun transcribeCodex(wav: ByteArray, forceRefresh: Boolean): String {
        val auth = graph.auth.headers(AuthMethod.CODEX_OAUTH, forceRefresh = forceRefresh)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "dictation.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .build()
        val request = Request.Builder().url(endpoints.codexTranscribe).post(body).apply {
            auth.forEach { (k, v) -> if (k in CODEX_HEADERS) header(k, v) }
        }.build()
        val (code, text, response) = graph.http.await(request).use { Triple(it.code, it.body.string(), it) }
        if (code == 401 && !forceRefresh) return transcribeCodex(wav, forceRefresh = true)
        if (code !in 200..299) throw failure("ChatGPT", httpError(response, text))
        val json = runCatching { AppJson.parseToJsonElement(text).jsonObject }.getOrNull()
        return (json?.get("text") as? JsonPrimitive)?.contentOrNull?.trim()
            ?: throw DictationException("Respuesta inesperada del servicio de transcripción de ChatGPT.")
    }

    // ---- Gemini: audio understanding ------------------------------------------------------------------

    /** The Google account (Code Assist) when signed in, else the Gemini API key. */
    private fun geminiMethod(): AuthMethod {
        val auth = graph.auth.state.value
        return when {
            auth.google != null -> AuthMethod.GOOGLE_OAUTH
            auth.geminiKeyHint != null -> AuthMethod.GEMINI_API_KEY
            else -> throw DictationException("Inicia sesión con Google o añade una clave de API de Gemini en Ajustes › Cuenta.")
        }
    }

    /**
     * Gemini has no dictation endpoint: each phrase goes as audio to a fast model that returns just the words
     * (no thinking, temperature 0). Blank when there was no speech.
     */
    private suspend fun transcribeGemini(wav: ByteArray, forceRefresh: Boolean = false): String {
        val method = geminiMethod()
        val oauth = method == AuthMethod.GOOGLE_OAUTH
        val endpoint = GeminiEndpoint(codeAssist = oauth, if (oauth) endpoints.codeAssistApi else endpoints.geminiApi)
        val inner = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        addJsonObject {
                            putJsonObject("inlineData") {
                                put("mimeType", "audio/wav")
                                put("data", android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP))
                            }
                        }
                        addJsonObject { put("text", GEMINI_PROMPT.format(language)) }
                    }
                }
            }
            putJsonObject("generationConfig") {
                put("temperature", 0)
                putJsonObject("thinkingConfig") { put("thinkingBudget", 0) }
            }
        }
        val project = if (oauth) graph.auth.googleProjectId() else null
        val body = endpoint.body(GEMINI_DICTATION_MODEL, project, null, inner)
        val auth = graph.auth.headers(method, forceRefresh = forceRefresh)
        val request = Request.Builder().url(endpoint.url(GEMINI_DICTATION_MODEL, stream = false)).post(body.toBody())
            .apply { auth.forEach { (k, v) -> header(k, v) } }.build()
        val (code, text, response) = graph.http.await(request).use { Triple(it.code, it.body.string(), it) }
        if (code == 401 && oauth && !forceRefresh) return transcribeGemini(wav, forceRefresh = true)
        if (code !in 200..299) throw failure("Gemini", httpError(response, text))
        val json = runCatching { endpoint.unwrap(AppJson.parseToJsonElement(text).jsonObject) }.getOrNull()
        val first = (json?.get("candidates") as? JsonArray)?.firstOrNull() as? JsonObject
        val said = (((first?.get("content") as? JsonObject)?.get("parts") as? JsonArray).orEmpty())
            .mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
            .joinToString("").trim()
        return if (said.isEmpty() || said.equals("[silence]", ignoreCase = true)) "" else said
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
            putInt(SAMPLE_RATE); putInt(SAMPLE_RATE * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(pcm.size)
        }
        return header.array() + pcm
    }

    // ---- Claude: live WebSocket ---------------------------------------------------------------------

    private sealed interface WsEvent {
        data object Open : WsEvent
        data class Message(val text: String) : WsEvent
        data class Failed(val error: Throwable, val response: Response?) : WsEvent
        data object Closed : WsEvent
    }

    private class Socket(val ws: WebSocket, val events: Channel<WsEvent>)

    private suspend fun openClaude(forceRefresh: Boolean): Socket {
        val auth = graph.auth.headers(AuthMethod.CLAUDE_OAUTH, forceRefresh = forceRefresh)
        // Conversation engine (Deepgram Nova 3, as Claude Code uses): streams the cumulative, punctuated text
        // while the user speaks. The end of the stream is the only endpoint it sends.
        val url = endpoints.claudeVoiceStream + "?encoding=linear16&sample_rate=$SAMPLE_RATE&channels=1" +
            "&endpointing_ms=300&utterance_end_ms=1000&language=$language" +
            "&use_conversation_engine=true&stt_provider=deepgram-nova3"
        val request = Request.Builder().url(url).apply {
            auth.forEach { (k, v) -> if (k in CLAUDE_HEADERS) header(k, v) }
        }.build()
        val events = Channel<WsEvent>(Channel.UNLIMITED)
        val client = graph.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                VoiceTrace.raw("OPEN ${response.code} ${response.headers.joinToString("; ") { "${it.first}=${it.second}" }.take(400)}")
                events.trySend(WsEvent.Open)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                VoiceTrace.raw("TEXT $text")
                events.trySend(WsEvent.Message(text))
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                VoiceTrace.raw("BINARY ${bytes.size} bytes: ${bytes.hex().take(200)}")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                VoiceTrace.raw("CLOSING $code $reason")
                webSocket.close(1000, null)
                events.trySend(WsEvent.Closed)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { events.trySend(WsEvent.Closed) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                events.trySend(WsEvent.Failed(t, response))
            }
        })
        val first = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { events.receive() }
        when (first) {
            WsEvent.Open -> { VoiceTrace.mark("ws_open"); return Socket(ws, events) }
            is WsEvent.Failed -> {
                val status = first.response?.code
                val body = runCatching { first.response?.body?.string() }.getOrNull().orEmpty()
                first.response?.close()
                if (status == 401 && !forceRefresh) return openClaude(forceRefresh = true)
                throw if (first.response != null) failure("Claude", httpError(first.response, body))
                else DictationException("No se pudo conectar con el dictado de Claude: ${first.error.message ?: first.error.javaClass.simpleName}")
            }
            else -> {
                ws.cancel()
                throw DictationException("El dictado de Claude no respondió a tiempo.")
            }
        }
    }

    /**
     * Joins the server's transcript messages: every TranscriptText is the whole (revisable) text of the open
     * segment, so the newest one replaces the previous; an endpoint closes the segment.
     */
    private class Transcript {
        private val done = mutableListOf<String>()
        private var current = ""

        fun interim(text: String) {
            if (text.isBlank()) return
            current = text
        }

        fun endpoint() {
            if (current.isNotBlank()) done += current.trim()
            current = ""
        }

        val text: String get() = (done + current.trim()).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private suspend fun runClaude(): String = coroutineScope {
        val socket = openClaude(forceRefresh = false)
        val transcript = Transcript()
        val finished = CompletableDeferred<Unit>()
        var closeSent = false
        var serverError: String? = null
        var noData: kotlinx.coroutines.Job? = null

        val reader = launch {
            for (event in socket.events) {
                when (event) {
                    is WsEvent.Message -> {
                        val msg = runCatching { AppJson.parseToJsonElement(event.text).jsonObject }.getOrNull() ?: continue
                        fun str(key: String) = (msg[key] as? JsonPrimitive)?.contentOrNull
                        when (str("type")) {
                            "TranscriptText" -> {
                                VoiceTrace.mark("interim", str("data").orEmpty())
                                if (closeSent) noData?.cancel()
                                transcript.interim(str("data").orEmpty())
                                _partial.value = transcript.text
                            }
                            "TranscriptEndpoint" -> {
                                transcript.endpoint()
                                _partial.value = transcript.text
                                VoiceTrace.mark("endpoint", transcript.text)
                                if (!closeSent && transcript.text.isNotBlank()) _phraseEnds.value += 1
                                if (closeSent) finished.complete(Unit)
                            }
                            "TranscriptError", "error" -> if (!closeSent) {
                                serverError = str("description") ?: str("message") ?: str("error_code") ?: "error desconocido"
                                stopRequested = true
                            }
                        }
                    }
                    is WsEvent.Failed -> {
                        if (!closeSent) {
                            serverError = event.error.message ?: "conexión perdida"
                            stopRequested = true
                        }
                        finished.complete(Unit)
                    }
                    WsEvent.Closed -> finished.complete(Unit)
                    WsEvent.Open -> Unit
                }
            }
        }
        val keepAlive = launch {
            while (true) {
                socket.ws.send(KEEP_ALIVE)
                delay(KEEP_ALIVE_MS)
            }
        }
        try {
            capture { chunk, _ -> socket.ws.send(chunk.toByteString()) }
            keepAlive.cancel()
            if (skipFinalize) {
                transcript.endpoint()
                VoiceTrace.mark("transcript_final", "sin esperar al servidor")
                return@coroutineScope transcript.text
            }
            _phase.value = Phase.TRANSCRIBING
            closeSent = true
            socket.ws.send(CLOSE_STREAM)
            // The server flushes the last words and an endpoint; give up quickly when nothing comes.
            noData = launch {
                delay(FINALIZE_NO_DATA_MS)
                finished.complete(Unit)
            }
            withTimeoutOrNull(FINALIZE_SAFETY_MS) { finished.await() }
            transcript.endpoint()
            val text = transcript.text
            VoiceTrace.mark("transcript_final", "tras cerrar el stream")
            serverError?.let { if (text.isBlank()) throw DictationException("El dictado de Claude falló: $it") }
            text
        } finally {
            keepAlive.cancel()
            noData?.cancel()
            reader.cancel()
            socket.ws.close(1000, null)
        }
    }

    private fun failure(service: String, e: LlmException) = DictationException(
        when (e.status) {
            401 -> "$service rechazó la sesión; vuelve a iniciar sesión en Ajustes › Cuenta."
            403 -> "$service no permite el dictado con esta cuenta (403). ${e.message}"
            429 -> "Demasiadas transcripciones seguidas en $service; espera un poco."
            else -> "Error del dictado de $service: ${e.message}"
        }
    )

    companion object {
        private const val SAMPLE_RATE = 16_000
        /** 100 ms of 16-bit mono audio. */
        private const val CHUNK_BYTES = SAMPLE_RATE * 2 / 10
        private const val BYTES_PER_SECOND = SAMPLE_RATE * 2
        /** A pause this long ends a Codex phrase, which is then transcribed while the user keeps talking. */
        private const val PHRASE_PAUSE_MS = 600L
        private const val MIN_PHRASE_MS = 1_000L
        private const val MAX_LEADING_SILENCE_MS = 1_500L
        private const val LEAD_IN_BYTES = BYTES_PER_SECOND * 3 / 10
        /** Louder than this (dBFS) counts as speech. */
        private const val SPEECH_DBFS = -42f
        /** Safety cap: a capture nobody stops ends after this long. */
        private const val MAX_RECORDING_MS = 600_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val KEEP_ALIVE_MS = 8_000L
        private const val FINALIZE_NO_DATA_MS = 1_500L
        private const val FINALIZE_SAFETY_MS = 5_000L
        private const val KEEP_ALIVE = """{"type":"KeepAlive"}"""
        private const val CLOSE_STREAM = """{"type":"CloseStream"}"""
        private const val GEMINI_DICTATION_MODEL = "gemini-2.5-flash"
        private const val GEMINI_PROMPT = "Transcribe this audio verbatim. The speaker most likely speaks %s. " +
            "Output only the spoken words, with natural punctuation and capitalization: no quotes, labels, timestamps or " +
            "comments. If there is no intelligible speech, output exactly [silence]."
        private val CODEX_HEADERS = setOf("Authorization", "ChatGPT-Account-Id", "originator", "User-Agent")
        private val CLAUDE_HEADERS = setOf("Authorization", "User-Agent", "x-app")
    }
}
