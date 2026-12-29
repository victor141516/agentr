package com.agentr.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.agentr.AppGraph
import com.agentr.core.settings.VoiceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * The app's one microphone: recording + transcription, used by the chat's dictation and by the conversation mode.
 * Only one [Session] exists at a time; starting one cancels the previous.
 *
 * - Dictation ([startDictation]): one transcript that grows until [Session.stop]; pauses do not end it.
 * - Continuous ([startContinuous]): never stops by itself. Each phrase the user says, once over, is sent to
 *   [Session.phrases] and the next one starts; [Session.text] always shows the phrase being said. What to do with a
 *   phrase (send, queue…) is the caller's business.
 */
object VoiceInput {
    enum class Owner { DICTATION, CONVERSATION }

    class Session internal constructor(
        val owner: Owner,
        val engine: VoiceEngine,
        /** Dictation: conversation whose composer receives the text. */
        val target: String = "",
        /** Dictation: composer text before it started; the transcript goes after it. */
        val base: String = "",
    ) {
        /** Dictation: "Enviar" was pressed while recording, so the chat sends once the transcript is final. */
        val sendAfter = MutableStateFlow(false)

        internal val _text = MutableStateFlow("")
        internal val _level = MutableStateFlow(0f)
        internal val _phase = MutableStateFlow(CloudDictation.Phase.CONNECTING)

        /** The phrase being said, live (word by word with Claude, phrase by phrase with Codex/Gemini). */
        val text: StateFlow<String> = _text.asStateFlow()
        /** Microphone level, 0..1. */
        val level: StateFlow<Float> = _level.asStateFlow()
        val phase: StateFlow<CloudDictation.Phase> = _phase.asStateFlow()

        /** Continuous sessions: every finished phrase. Closed with the error when the microphone keeps failing. */
        val phrases = Channel<String>(Channel.UNLIMITED)

        internal val result = CompletableDeferred<String>()
        internal var job: Job? = null
        @Volatile internal var segment: CloudDictation? = null

        /** Dictation: the final transcript once [stop] was called (cancelled if the session was cancelled). */
        suspend fun await(): String = result.await()

        /** Dictation: end and keep what was said. Continuous: end the session. */
        fun stop() {
            if (owner == Owner.DICTATION) segment?.stop() else cancel(this)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _active = MutableStateFlow<Session?>(null)
    /** The session holding the microphone, or null. */
    val active: StateFlow<Session?> = _active.asStateFlow()

    private val _dictations = MutableStateFlow<Map<String, Session>>(emptyMap())
    /**
     * Chat dictations by conversation id, from their start until the chat takes the final text ([consume]). They live
     * here, not in the screen, so recreating the screen (rotation) or leaving the chat does not lose them: the chat
     * attaches to the one for its conversation and reflects it.
     */
    val dictations: StateFlow<Map<String, Session>> = _dictations.asStateFlow()

    /** The chat took the final text of [session]. */
    fun consume(session: Session) {
        _dictations.update { if (it[session.target] === session) it - session.target else it }
    }

    /** Cancels [session] (nothing is kept). */
    fun cancel(session: Session) {
        session.segment?.stop()
        session.job?.cancel()
        session.phrases.close()
        session.result.cancel()
        _active.compareAndSet(session, null)
        if (session.owner == Owner.DICTATION) consume(session)
    }

    private fun take(session: Session) {
        _active.value?.let(::cancel)
        _active.value = session
    }

    /** Chat dictation with a cloud engine into [target]'s composer (after [base]): the transcript grows until [Session.stop]. */
    fun startDictation(graph: AppGraph, engine: VoiceEngine, target: String, base: String): Session {
        val session = Session(Owner.DICTATION, engine, target, base)
        take(session)
        _dictations.update { it + (target to session) }
        session.job = scope.launch {
            val segment = CloudDictation(graph, engine)
            session.segment = segment
            val mirror = launch { mirror(segment, session) }
            try {
                session.result.complete(segment.run())
            } catch (e: CancellationException) {
                session.result.cancel()
                throw e
            } catch (e: Exception) {
                session.result.completeExceptionally(e)
            } finally {
                mirror.cancel()
                _active.compareAndSet(session, null)
            }
        }
        return session
    }

    /**
     * Always-on listening for the conversation mode. Records with echo cancellation, since the phone may be speaking.
     * The microphone is opened once and stays open until the session ends; only the transcription connection is renewed
     * with each phrase. Reopening it interrupts what is sounding and makes a Bluetooth headset switch its link.
     * The phrase ends when Claude's punctuation closes it and the text stays still (other engines: a pause after speech).
     */
    fun startContinuous(context: Context, graph: AppGraph, engine: VoiceEngine): Session {
        val session = Session(Owner.CONVERSATION, engine)
        take(session)
        session.job = scope.launch {
            var failures = 0
            // What is said while a connection is being renewed waits here for the next one.
            val audio = Channel<ByteArray>(MIC_BUFFER_CHUNKS, BufferOverflow.DROP_OLDEST)
            if (engine != VoiceEngine.SYSTEM) launch {
                try {
                    keepMicOpen(context, graph, audio)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    session.phrases.close(e)
                    session.job?.cancel()
                }
            }
            try {
                while (isActive) {
                    val said = try {
                        if (engine == VoiceEngine.SYSTEM) systemPhrase(context, session) else cloudPhrase(graph, engine, session, audio)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (++failures >= MAX_FAILURES) {
                            session.phrases.close(e)
                            return@launch
                        }
                        delay(1_000)
                        ""
                    }
                    session._text.value = ""
                    if (said.isNotBlank()) {
                        failures = 0
                        session.phrases.send(said.trim())
                    }
                }
            } finally {
                _active.compareAndSet(session, null)
            }
        }
        return session
    }

    /** Records into [audio] until cancelled. It only reopens when the device changes (chosen by the user, or a headset comes or goes) or fails. */
    private suspend fun keepMicOpen(context: Context, graph: AppGraph, audio: Channel<ByteArray>) {
        var failures = 0
        while (true) {
            val opened = MicRecorder.device(graph)?.id
            AudioRoute.routeCall(context)
            var asked = 0
            var changed = 0
            try {
                MicRecorder.record(
                    graph, echoCancel = true,
                    keepGoing = {
                        // Every 2 s, and twice in a row: devices come and go for a moment when a link starts.
                        if (++asked % 20 == 0) changed = if (MicRecorder.device(graph)?.id != opened) changed + 1 else 0
                        changed < 2
                    },
                ) { chunk, _ ->
                    failures = 0
                    audio.trySend(chunk)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VoiceTrace.mark("mic_error", e.message.orEmpty())
                if (++failures >= MAX_FAILURES) throw e
                delay(1_000)
            }
        }
    }

    private suspend fun mirror(segment: CloudDictation, session: Session) = kotlinx.coroutines.coroutineScope {
        launch { segment.partial.collect { session._text.value = it } }
        launch { segment.level.collect { session._level.value = it } }
        launch { segment.phase.collect { session._phase.value = it } }
    }

    /** One phrase with a cloud engine, ended by [endOfPhrase]. */
    private suspend fun cloudPhrase(graph: AppGraph, engine: VoiceEngine, session: Session, audio: Channel<ByteArray>): String =
        kotlinx.coroutines.coroutineScope {
            val segment = CloudDictation(graph, engine, external = audio)
            session.segment = segment
            val mirror = launch { mirror(segment, session) }
            val watcher = launch { endOfPhrase(segment, engine == VoiceEngine.CLAUDE) }
            try {
                segment.run()
            } finally {
                watcher.cancel()
                mirror.cancel()
                session.segment = null
            }
        }

    /**
     * Ends [segment] when the phrase is over. Claude punctuates each phrase when it ends: the text ends a sentence and
     * stays still (and the microphone is quiet); noise without words never counts as a phrase. Other engines: a pause
     * after something loud enough to be speech. A long silence also restarts the segment, to keep the connection fresh.
     */
    internal suspend fun endOfPhrase(segment: CloudDictation, claude: Boolean) {
        val started = System.currentTimeMillis()
        var heardSpeech = false
        var lastText = ""
        var lastTextChange = started
        var lastVoice = 0L
        var lastActivity = started
        while (true) {
            delay(50)
            val now = System.currentTimeMillis()
            val text = segment.partial.value
            if (text != lastText) {
                lastText = text
                lastTextChange = now
                lastActivity = now
                if (text.isNotBlank()) heardSpeech = true
            }
            if (segment.level.value > SPEECH_LEVEL) { lastVoice = now; lastActivity = now; if (!claude) heardSpeech = true }
            val quiet = now - lastVoice >= MIC_QUIET_MS
            if (claude && text.isNotBlank() && quiet) {
                val still = now - lastTextChange
                val ended = SENTENCE_END.containsMatchIn(text.trimEnd())
                if ((ended && still >= PUNCTUATED_STABLE_MS) || still >= UNPUNCTUATED_STABLE_MS) {
                    VoiceTrace.mark("stop", if (ended) "puntuación + $still ms sin cambios" else "sin puntuación, $still ms sin cambios")
                    segment.finishNow()
                    return
                }
            }
            val silence = if (claude) CLAUDE_FALLBACK_SILENCE_MS else SILENCE_END_MS
            if (heardSpeech && now - lastActivity > silence) {
                VoiceTrace.mark("stop", "silencio por volumen")
                segment.stop()
                return
            }
            if (!heardSpeech && quiet && now - started > IDLE_RESTART_MS) {
                segment.stop()
                return
            }
        }
    }

    /** One phrase with Android's recognizer (it ends by itself at the end of the phrase). */
    private suspend fun systemPhrase(context: Context, session: Session): String = withContext(Dispatchers.Main) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) throw IllegalStateException("No hay reconocimiento de voz disponible")
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        session._phase.value = CloudDictation.Phase.LISTENING
        try {
            suspendCancellableCoroutine { cont ->
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (cont.isActive) cont.resume(text)
                    }
                    override fun onPartialResults(partial: Bundle?) {
                        session._text.value = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    }
                    override fun onError(error: Int) { if (cont.isActive) cont.resume("") }
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) { session._level.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                recognizer.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
                        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
                )
                cont.invokeOnCancellation { recognizer.cancel() }
            }
        } finally {
            recognizer.destroy()
        }
    }

    private const val MAX_FAILURES = 3
    /** 15 s of audio, in chunks of 100 ms. */
    private const val MIC_BUFFER_CHUNKS = 150
    private const val SILENCE_END_MS = 1_500L
    /** With Claude the punctuation ends the phrase; volume only acts as a fallback after this much quiet. */
    private const val CLAUDE_FALLBACK_SILENCE_MS = 6_000L
    /** Claude's text ends in . ? ! and has not changed for this long: the phrase is over. */
    private const val PUNCTUATED_STABLE_MS = 1_500L
    /** Text without final punctuation that has not changed for this long (a pause mid-sentence). */
    private const val UNPUNCTUATED_STABLE_MS = 2_000L
    /** The microphone must also be quiet this long, so speaking on right after a period is not cut. */
    private const val MIC_QUIET_MS = 400L
    /** Restart an idle segment after this long without speech. */
    private const val IDLE_RESTART_MS = 60_000L
    private const val SPEECH_LEVEL = 0.25f
    private val SENTENCE_END = Regex("[.?!…][\"'»”)\\]]*$")
}
