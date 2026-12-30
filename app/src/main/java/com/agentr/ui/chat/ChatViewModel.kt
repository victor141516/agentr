package com.agentr.ui.chat

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.agentr.AppGraph
import com.agentr.agent.LiveRun
import com.agentr.core.model.Conversation
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.ReasoningLevel
import com.agentr.llm.ModelInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import com.agentr.core.settings.VoiceEngine
import com.agentr.voice.VoiceInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest

/** Text and images to prefill in a chat's composer (share intents, example prompts). */
data class ChatDraft(val text: String, val images: List<Uri> = emptyList())

/** Hand-off of drafts from navigation to the chat screen, consumed once by its ViewModel. */
object ChatDrafts {
    private val drafts = ConcurrentHashMap<String, ChatDraft>()

    fun put(conversationId: String, draft: ChatDraft) {
        drafts[conversationId] = draft
    }

    fun take(conversationId: String): ChatDraft? = drafts.remove(conversationId)
}

class ChatViewModel(private val graph: AppGraph, val conversationId: String) : ViewModel() {

    val conversation: StateFlow<Conversation?> = graph.conversations.observe(conversationId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, graph.conversations.get(conversationId))

    /** Safe mode: the boxes' values the agent's text points to, shown to the user only (never sent to the model). */
    private val slots: (String, Boolean) -> String = { text, marked ->
        com.agentr.safety.SafePolicy.renderSlots(text, marked) { id -> graph.safety.boxes.content(conversationId, id) }
    }

    val items: StateFlow<List<ChatItem>> = conversation
        .map { it?.messages.orEmpty() to it?.sideChats.orEmpty() }
        .distinctUntilChanged()
        .map { (messages, sides) -> buildChatItems(messages, slots, sides) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, buildChatItems(conversation.value?.messages.orEmpty(), slots, conversation.value?.sideChats.orEmpty()))

    val run: StateFlow<LiveRun?> = graph.agent.runs
        .map { it[conversationId] }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, graph.agent.runs.value[conversationId])

    var input by mutableStateOf(TextFieldValue(""))
    val attachments = mutableStateListOf<Uri>()

    init {
        val shared = ChatDrafts.take(conversationId)
        if (shared != null) {
            input = TextFieldValue(shared.text, TextRange(shared.text.length))
            attachments += shared.images
        } else {
            // What was left written in this chat's box (also after the app was closed).
            val saved = conversation.value?.inputDraft.orEmpty()
            if (saved.isNotEmpty()) input = TextFieldValue(saved, TextRange(saved.length))
        }
        // Keep the box's text saved with the conversation, a moment after typing stops.
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { input.text }
                .distinctUntilChanged()
                .collectLatest { text ->
                    kotlinx.coroutines.delay(400)
                    graph.conversations.setInputDraft(conversationId, text)
                }
        }
    }


    val canSend: Boolean
        get() = if (dictation != null) !sendAfterDictation else input.text.isNotBlank() || attachments.isNotEmpty()

    /**
     * Sends the composer contents. Returns false when there is nothing to send or a turn is already running.
     * During a dictation it stops listening and sends as soon as the last words are transcribed.
     */
    fun sendComposer(): Boolean {
        dictation?.let { capture ->
            sendAfterDictation = true
            capture.sendAfter.value = true
            capture.stop()
            return false
        }
        if (!canSend || run.value != null) return false
        graph.agent.send(conversationId, input.text.trim(), attachments.toList())
        input = TextFieldValue("")
        attachments.clear()
        return true
    }

    fun sendText(text: String): Boolean {
        if (text.isBlank() || run.value != null) return false
        graph.agent.send(conversationId, text.trim())
        return true
    }

    fun appendDictation(text: String) {
        val joined = joinDictation(input.text, text)
        input = TextFieldValue(joined, TextRange(joined.length))
    }

    private fun joinDictation(current: String, text: String) = when {
        current.isBlank() -> text
        text.isBlank() || current.endsWith(' ') || current.endsWith('\n') -> current + text
        else -> "$current $text"
    }

    // ---- Live dictation with a cloud engine (Claude / Codex): the text streams into the composer ----
    // The dictation itself lives in VoiceInput (it outlives this screen); this ViewModel only attaches to the one
    // for its conversation and mirrors it into the composer.

    /** The capture in progress, or null. */
    var dictation by mutableStateOf<VoiceInput.Session?>(null)
        private set

    /** Message for the user when a dictation fails; the screen shows it once and clears it. */
    var dictationError by mutableStateOf<String?>(null)

    private var dictationJob: Job? = null
    private var attached: VoiceInput.Session? = null
    /** "Enviar" was pressed while dictating: send once the transcript is final (mirrors the session's flag). */
    private var sendAfterDictation by mutableStateOf(false)

    init {
        viewModelScope.launch {
            VoiceInput.dictations.map { it[conversationId] }.distinctUntilChanged().collect { capture ->
                if (capture != null && capture !== attached) attach(capture)
            }
        }
    }

    fun startDictation(engine: VoiceEngine) {
        if (dictation != null) return
        // The conversation mode owns the microphone: dictation would take it away.
        if (VoiceInput.active.value?.owner == VoiceInput.Owner.CONVERSATION) {
            dictationError = "El modo conversación está usando el micrófono."
            return
        }
        attach(VoiceInput.startDictation(graph, engine, conversationId, input.text))
    }

    /** Follows [capture] (new, or one that kept going while this screen was recreated) until its final text. */
    private fun attach(capture: VoiceInput.Session) {
        if (attached === capture) return
        attached = capture
        dictation = capture
        sendAfterDictation = capture.sendAfter.value
        dictationJob = viewModelScope.launch {
            val live = launch { capture.text.collect { showDictation(capture, it) } }
            try {
                val text = capture.await()
                live.cancel()
                showDictation(capture, text)
                if (text.isBlank()) dictationError = "No he oído nada."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep whatever was already transcribed.
                dictationError = e.message ?: "No se pudo transcribir el audio."
            } finally {
                live.cancel()
                if (dictation === capture) dictation = null
                // Taken only once finished: if this ViewModel goes away mid-dictation, the next one attaches.
                if (capture.result.isCompleted) VoiceInput.consume(capture)
            }
            if (capture.sendAfter.value) {
                sendAfterDictation = false
                sendComposer()
            }
        }
    }

    private fun showDictation(capture: VoiceInput.Session, text: String) {
        val joined = joinDictation(capture.base, text)
        input = TextFieldValue(joined, TextRange(joined.length))
    }

    /** Stops listening; what was said is transcribed and stays in the composer. */
    fun finishDictation() {
        dictation?.stop()
    }

    /** Discards the dictation and restores the composer. */
    fun cancelDictation() {
        val capture = dictation ?: return
        VoiceInput.cancel(capture)
        dictationJob?.cancel()
        dictation = null
        input = TextFieldValue(capture.base, TextRange(capture.base.length))
    }

    fun addAttachments(uris: List<Uri>) {
        uris.filterNot { it in attachments }.let { attachments += it }
    }

    fun removeAttachment(uri: Uri) {
        attachments.remove(uri)
    }

    /** Message queued while the agent works (shown above the composer), or null. */
    val queued: StateFlow<String?> = graph.agent.pending.map { it[conversationId] }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, graph.agent.pending.value[conversationId])

    /** Queues the composer text for when the agent finishes its current step (only one; replaces it). */
    fun queueComposer(): Boolean {
        val text = input.text.trim()
        if (text.isEmpty() || queued.value != null) return false
        graph.agent.queue(conversationId, text)
        input = TextFieldValue("")
        return true
    }

    /** Takes the queued message back into the composer to edit it (kept after what is already written). */
    fun editQueued() {
        val text = graph.agent.unqueue(conversationId) ?: return
        val joined = if (input.text.isBlank()) text else text + "\n" + input.text
        input = TextFieldValue(joined, TextRange(joined.length))
    }

    /** Stop button: with a queued message, interrupts the current work and sends it; otherwise stops. */
    fun stop() = graph.agent.stopOrSendQueued(conversationId)

    fun regenerate() {
        if (run.value == null) graph.agent.regenerate(conversationId)
    }

    /** Clones the conversation up to [upToMessageId] (media copied off the main thread) and reports the new id. */
    fun fork(upToMessageId: String, onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val fork = kotlinx.coroutines.withContext(Dispatchers.IO) { graph.conversations.fork(conversationId, upToMessageId) }
            if (fork != null) onCreated(fork.id)
        }
    }

    fun editAndResend(messageId: String, text: String) {
        if (run.value == null) graph.agent.editAndResend(conversationId, messageId, text)
    }

    fun respondApproval(approved: Boolean, alwaysAllow: Boolean = false) =
        graph.agent.respondApproval(conversationId, approved, alwaysAllow)

    fun answerQuestion(answer: String) {
        graph.agent.answerQuestion(conversationId, answer)
    }

    fun rename(title: String) {
        graph.conversations.rename(conversationId, title)
    }

    fun delete() {
        if (run.value != null) graph.agent.stop(conversationId)
        graph.conversations.delete(conversationId)
    }

    fun selectModel(method: AuthMethod, model: ModelInfo) {
        viewModelScope.launch {
            graph.settings.update { s ->
                val reasoning = when {
                    model.reasoningLevels.isEmpty() || s.reasoning in model.reasoningLevels -> s.reasoning
                    else -> model.defaultReasoning ?: s.reasoning
                }
                s.copy(models = s.models + (method to model.id), reasoning = reasoning)
            }
        }
    }

    fun selectReasoning(level: ReasoningLevel) {
        viewModelScope.launch { graph.settings.update { it.copy(reasoning = level) } }
    }

    suspend fun refreshModels(method: AuthMethod): Result<List<ModelInfo>> = graph.models.refresh(method)

    /** Conversations opened and left without a single message (nor anything written in the box) are discarded. */
    override fun onCleared() {
        // Leaving the chat right after typing: save without waiting for the delay.
        graph.conversations.setInputDraft(conversationId, input.text)
        val c = graph.conversations.get(conversationId)
        if (c != null && c.messages.isEmpty() && input.text.isBlank() && graph.agent.runs.value[conversationId] == null) {
            graph.conversations.delete(conversationId)
        }
    }
}
