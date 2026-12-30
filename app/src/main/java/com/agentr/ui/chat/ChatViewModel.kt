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
        get() = if (dictation.session != null) !dictation.sending else input.text.isNotBlank() || attachments.isNotEmpty()

    /**
     * Sends the composer contents. Returns false when there is nothing to send or a turn is already running.
     * During a dictation it stops listening and sends as soon as the last words are transcribed.
     */
    fun sendComposer(): Boolean {
        if (dictation.session != null) {
            dictation.finishAndSend()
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

    /** Dictation into this chat's box. */
    val dictation = ComposerDictation(graph, viewModelScope, conversationId, read = { input }, write = { input = it }, send = { sendComposer() })

    // ---- Side conversations ("BTW") ----

    private val sideComposers = HashMap<String, SideComposer>()
    private var newSide: String? = null

    /** The message box of the side conversation [id]. */
    fun sideComposer(id: String): SideComposer = sideComposers.getOrPut(id) { SideComposer(graph, viewModelScope, conversationId, id) }

    /** Id for a new side conversation: the same one, with what was written in it, until something is sent. */
    fun newSideId(): String =
        newSide?.takeIf { id -> conversation.value?.sideChats.orEmpty().none { it.id == id } }
            ?: java.util.UUID.randomUUID().toString().also { newSide = it }

    /** Stops listening in every box; what was said stays in it. */
    fun finishDictation() {
        dictation.finish()
        sideComposers.values.forEach { it.dictation.finish() }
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
