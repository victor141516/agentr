package com.agentr.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.agentr.AppGraph
import com.agentr.core.settings.VoiceEngine
import com.agentr.voice.VoiceInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Live dictation with a cloud engine (Claude / Codex) into a message box: the text streams into it. The dictation itself
 * lives in VoiceInput (it outlives the screen); this only attaches to the one for [target] and mirrors it into the box.
 */
class ComposerDictation(
    private val graph: AppGraph,
    private val scope: CoroutineScope,
    /** What the box belongs to: a conversation or a side conversation. */
    private val target: String,
    private val read: () -> TextFieldValue,
    private val write: (TextFieldValue) -> Unit,
    /** Sends the box; called when "Enviar" was pressed while dictating, once the transcript is final. */
    private val send: () -> Unit,
) {
    /** The capture in progress, or null. */
    var session by mutableStateOf<VoiceInput.Session?>(null)
        private set

    /** Message for the user when a dictation fails; the screen shows it. */
    var error by mutableStateOf<String?>(null)

    /** "Enviar" was pressed while dictating (mirrors the session's flag). */
    var sending by mutableStateOf(false)
        private set

    private var job: Job? = null
    private var attached: VoiceInput.Session? = null

    init {
        // Posted, not run right here: a dictation that ended meanwhile sends at once, and its box is still being created.
        scope.launch(Dispatchers.Main) {
            VoiceInput.dictations.map { it[target] }.distinctUntilChanged().collect { capture ->
                if (capture != null && capture !== attached) attach(capture)
            }
        }
    }

    fun start(engine: VoiceEngine) {
        if (session != null) return
        // The conversation mode owns the microphone: dictation would take it away.
        if (VoiceInput.active.value?.owner == VoiceInput.Owner.CONVERSATION) {
            error = "El modo conversación está usando el micrófono."
            return
        }
        error = null
        attach(VoiceInput.startDictation(graph, engine, target, read().text))
    }

    /** Follows [capture] (new, or one that kept going while the screen was recreated) until its final text. */
    private fun attach(capture: VoiceInput.Session) {
        if (attached === capture) return
        attached = capture
        session = capture
        sending = capture.sendAfter.value
        job = scope.launch {
            val live = launch { capture.text.collect { show(capture, it) } }
            try {
                val text = capture.await()
                live.cancel()
                show(capture, text)
                if (text.isBlank()) error = "No he oído nada."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep whatever was already transcribed.
                error = e.message ?: "No se pudo transcribir el audio."
            } finally {
                live.cancel()
                if (session === capture) session = null
                // Taken only once finished: if this goes away mid-dictation, the next one attaches.
                if (capture.result.isCompleted) VoiceInput.consume(capture)
            }
            if (capture.sendAfter.value) {
                sending = false
                send()
            }
        }
    }

    private fun show(capture: VoiceInput.Session, text: String) = put(join(capture.base, text))

    private fun put(text: String) = write(TextFieldValue(text, TextRange(text.length)))

    /** Adds text dictated outside the app (Android's own engine). */
    fun append(text: String) = put(join(read().text, text))

    private fun join(current: String, text: String) = when {
        current.isBlank() -> text
        text.isBlank() || current.endsWith(' ') || current.endsWith('\n') -> current + text
        else -> "$current $text"
    }

    /** Stops listening; what was said is transcribed and stays in the box. */
    fun finish() {
        session?.stop()
    }

    /** Stops listening and sends as soon as the last words are transcribed. */
    fun finishAndSend() {
        val capture = session ?: return
        sending = true
        capture.sendAfter.value = true
        capture.stop()
    }

    /** Discards the dictation and restores the box. */
    fun cancel() {
        val capture = session ?: return
        VoiceInput.cancel(capture)
        job?.cancel()
        session = null
        put(capture.base)
    }
}

/** The message box of a side conversation; it keeps its text while the panel is closed. */
class SideComposer(private val graph: AppGraph, scope: CoroutineScope, private val conversationId: String, private val sideId: String) {
    var input by mutableStateOf(TextFieldValue(""))
    val dictation = ComposerDictation(graph, scope, sideId, read = { input }, write = { input = it }, send = { send() })

    fun send() {
        if (dictation.session != null) { dictation.finishAndSend(); return }
        if (input.text.isBlank() || sideId in graph.sideChats.runs.value) return
        graph.sideChats.send(conversationId, sideId, input.text)
        input = TextFieldValue("")
    }
}
