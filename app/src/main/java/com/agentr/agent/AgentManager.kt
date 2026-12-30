package com.agentr.agent

import android.net.Uri
import android.os.SystemClock
import com.agentr.AppGraph
import com.agentr.core.AppJson
import com.agentr.core.MediaFiles
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.model.Routine
import com.agentr.core.model.ToolStatus
import com.agentr.core.model.Usage
import com.agentr.core.settings.AppSettings
import com.agentr.core.settings.AuthMethod
import com.agentr.llm.LlmEvent
import com.agentr.llm.LlmException
import com.agentr.llm.LlmRequest
import com.agentr.llm.ContextView
import com.agentr.llm.ToolSpec
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolException
import com.agentr.tools.ToolRisk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class RunPhase { THINKING, WRITING, TOOL, WAITING_APPROVAL, WAITING_ANSWER, COMPACTING }

data class ApprovalRequest(
    val id: String,
    val toolName: String,
    val toolTitle: String,
    /** Spanish one-liner from AgentTool.summarize. */
    val summary: String,
    val argumentsJson: String,
    /** Safe mode's confirmation (real content and provenance); "always allow" is not offered for it. */
    val safe: com.agentr.safety.SafeRuntime.Confirmation? = null,
)

/** A question from `ask_user` waiting for the user to pick one of [options]. */
data class QuestionRequest(
    /** Id of the tool call asking. */
    val id: String,
    val question: String,
    val options: List<String>,
    /** The user may also type or dictate an answer of their own. */
    val allowOther: Boolean,
)

/**
 * A key or password from `request_secret` the user has to type in its own field (it is not a chat message). [exists]: one
 * is saved with that name, so a new value replaces it and an empty one deletes it.
 */
data class SecretRequest(val id: String, val name: String, val purpose: String, val exists: Boolean = false)

/** Live state of a running turn; persisted messages live in the ConversationRepository. */
data class LiveRun(
    val conversationId: String,
    val phase: RunPhase = RunPhase.THINKING,
    val step: Int = 0,
    /** Spanish status line, e.g. "Tocando «Enviar»". */
    val status: String = "Pensando…",
    /** Assistant text streamed so far in the current step (not yet persisted). */
    val draftText: String = "",
    /** Reasoning summary streamed so far in the current step. */
    val draftReasoning: String = "",
    /** Name of the tool executing right now. */
    val activeTool: String? = null,
    val pendingApproval: ApprovalRequest? = null,
    val pendingQuestion: QuestionRequest? = null,
    val pendingSecret: SecretRequest? = null,
    val startedAt: Long = System.currentTimeMillis(),
)

class AgentManager(private val graph: AppGraph) {
    private val _runs = MutableStateFlow<Map<String, LiveRun>>(emptyMap())

    /** Running turns keyed by conversation id. */
    val runs: StateFlow<Map<String, LiveRun>> = _runs.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val approvals = ConcurrentHashMap<String, Pair<String, CompletableDeferred<Boolean>>>()
    private val questions = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val secretRequests = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val compactor = ContextCompactor(graph)

    fun isRunning(conversationId: String) = jobs[conversationId]?.isActive == true

    /** What the agent writes, as it is written: for consumers that need the raw stream (reading aloud). */
    sealed interface ReplyEvent {
        val conversationId: String
        /** New text from the model, in order; never repeated. */
        data class Text(override val conversationId: String, val text: String) : ReplyEvent
        /** The model finished a response (its text is final; tools may run now). */
        data class StepEnd(override val conversationId: String) : ReplyEvent
        /** A queued user message entered the run: what follows answers it. */
        data class UserMessage(override val conversationId: String) : ReplyEvent
        /** The run is over (finished, failed or stopped). */
        data class RunEnd(override val conversationId: String) : ReplyEvent
    }

    private val _replyEvents = kotlinx.coroutines.flow.MutableSharedFlow<ReplyEvent>(extraBufferCapacity = 4096)
    val replyEvents: kotlinx.coroutines.flow.SharedFlow<ReplyEvent> = _replyEvents

    private val _queued = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    /** Messages waiting for the current run of each conversation to finish. */
    val queued: StateFlow<Map<String, List<String>>> = _queued.asStateFlow()

    enum class Delivery { SENT, QUEUED }

    private val _pending = MutableStateFlow<Map<String, String>>(emptyMap())

    /**
     * The message the user queued in the chat while the agent works (one per conversation). It goes into the
     * conversation as soon as the current step ends (after the model's response and its tool calls), so the agent
     * reads it in its next request; stopping the agent sends it at once instead.
     */
    val pending: StateFlow<Map<String, String>> = _pending.asStateFlow()

    /** Queues [text] (replacing any queued one). Sent right away when the agent is not working. */
    fun queue(conversationId: String, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        synchronized(jobs) {
            if (isRunning(conversationId)) {
                _pending.update { it + (conversationId to t) }
                return
            }
        }
        send(conversationId, t)
    }

    /** Takes the queued message back (to edit it in the composer); null when there was none. */
    fun unqueue(conversationId: String): String? = synchronized(jobs) {
        _pending.value[conversationId]?.also { _pending.update { it - conversationId } }
    }

    /**
     * Stop button: with a message queued, cancels only what the agent is doing and sends that message right away;
     * otherwise stops the agent.
     */
    fun stopOrSendQueued(conversationId: String) {
        val job = jobs[conversationId]
        if (_pending.value[conversationId] == null || job == null) {
            stop(conversationId)
            return
        }
        stopForQueued.add(conversationId)
        job.cancel()
    }

    /** Conversations whose run was stopped to deliver the queued message (sent when the run unwinds). */
    private val stopForQueued = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** Inserts the queued message into the conversation as a user message (between steps of the agent). */
    private fun deliverPending(conversationId: String): Boolean {
        val sides = takeSideDeliveries(conversationId)
        if (sides.isNotEmpty()) {
            sides.forEach { appendSideChat(conversationId, it) }
            _replyEvents.tryEmit(ReplyEvent.UserMessage(conversationId))
            graph.safety.newTask(conversationId)
        }
        val text = synchronized(jobs) {
            _pending.value[conversationId]?.also { _pending.update { it - conversationId } }
        } ?: return sides.isNotEmpty()
        val message = ChatMessage(UUID.randomUUID().toString(), Role.USER, listOf(Part.Text(graph.secrets.hide(text))), System.currentTimeMillis())
        graph.conversations.update(conversationId) { c -> c.copy(messages = c.messages + message) }
        _replyEvents.tryEmit(ReplyEvent.UserMessage(conversationId))
        graph.safety.newTask(conversationId)
        return true
    }

    private val _sideDeliveries = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    /** Side conversations waiting for the agent to finish its current step, by conversation. */
    val sideDeliveries: StateFlow<Map<String, List<String>>> = _sideDeliveries.asStateFlow()

    /** Gives the agent a side conversation, as a message of the user: now, or after the current step if it is working. */
    fun deliverSideChat(conversationId: String, sideId: String) {
        synchronized(jobs) {
            if (isRunning(conversationId)) {
                _sideDeliveries.update { m -> m + (conversationId to (m[conversationId].orEmpty() - sideId + sideId)) }
            } else {
                graph.safety.newTask(conversationId)
                launchRun(conversationId) { appendSideChat(conversationId, sideId) }
            }
        }
    }

    private fun takeSideDeliveries(conversationId: String): List<String> = synchronized(jobs) {
        _sideDeliveries.value[conversationId].orEmpty().also { _sideDeliveries.update { it - conversationId } }
    }

    private fun appendSideChat(conversationId: String, sideId: String) {
        graph.conversations.update(conversationId) { c ->
            val side = c.sideChats.firstOrNull { it.id == sideId }?.takeIf(SideChats::canDeliver) ?: return@update c
            val text = PromptTemplates.render(
                graph.app, "side_delivery",
                mapOf("continued" to (side.deliveredUpTo != null), "transcript" to SideChats.transcript(SideChats.undelivered(side))),
            )
            c.copy(
                messages = c.messages + ChatMessage(UUID.randomUUID().toString(), Role.USER, listOf(Part.Text(text)), System.currentTimeMillis(), sideChatId = sideId),
                sideChats = c.sideChats.map { if (it.id == sideId) it.copy(deliveredUpTo = it.messages.last().id) else it },
            )
        }
    }

    /** Sends [text] now, or queues it to be sent as soon as the conversation's current run finishes. */
    fun sendOrQueue(conversationId: String, text: String): Delivery {
        if (text.isBlank()) return Delivery.SENT
        // A question is waiting: what the user says is the answer.
        if (answerQuestion(conversationId, text)) return Delivery.SENT
        synchronized(jobs) {
            if (isRunning(conversationId)) {
                _queued.update { it + (conversationId to (it[conversationId].orEmpty() + text.trim())) }
                return Delivery.QUEUED
            }
        }
        send(conversationId, text)
        return Delivery.SENT
    }

    /** Appends a user message (with optional image attachments) and starts the agent loop. */
    fun send(conversationId: String, text: String, attachments: List<Uri> = emptyList()) {
        if (text.isBlank() && attachments.isEmpty()) return
        // Safe mode: a new request is a new task (counters, untrusted reads and the approved plan reset).
        graph.safety.newTask(conversationId)
        launchRun(conversationId) {
            val images = withContext(Dispatchers.IO) {
                attachments.mapNotNull { uri -> runCatching { MediaFiles.importImage(graph.app, uri) }.getOrNull() }
            }
            val parts = buildList<Part> {
                images.forEach { add(Part.Image(it.absolutePath)) }
                // A saved secret pasted in the chat is kept by its name.
                if (text.isNotBlank()) add(Part.Text(graph.secrets.hide(text.trim())))
            }
            val message = ChatMessage(UUID.randomUUID().toString(), Role.USER, parts, System.currentTimeMillis())
            graph.conversations.update(conversationId) { c ->
                val title = if (c.messages.none { it.role == Role.USER } && graph.settings.current.autoTitle && c.title == DEFAULT_TITLE) {
                    autoTitle(graph.secrets.hide(text), images.isNotEmpty())
                } else c.title
                // A finished task list closes by itself when the user writes again.
                val todo = if (c.todo.isNotEmpty() && c.todo.all { it.status == com.agentr.core.model.TodoStatus.DONE }) emptyList() else c.todo
                c.copy(messages = c.messages + message, title = title, todo = todo)
            }
        }
    }

    /** Creates a conversation for [routine], starts it and returns the conversation id. */
    fun startRoutine(routine: Routine): String {
        val conv = graph.conversations.create(title = routine.name, routineId = routine.id)
        send(conv.id, routine.prompt)
        return conv.id
    }

    /** Suspends until the run of [conversationId] finishes. */
    suspend fun awaitIdle(conversationId: String) {
        runs.first { conversationId !in it }
        jobs[conversationId]?.join()
    }

    fun stop(conversationId: String) {
        jobs[conversationId]?.cancel()
    }

    fun stopAll() {
        jobs.values.forEach { it.cancel() }
    }

    fun respondApproval(conversationId: String, approved: Boolean, alwaysAllow: Boolean = false) {
        val (toolName, deferred) = approvals[conversationId] ?: return
        if (approved && alwaysAllow && toolName.isNotEmpty()) {
            graph.scope.launch { graph.settings.update { it.copy(alwaysAllowedTools = it.alwaysAllowedTools + toolName) } }
        }
        deferred.complete(approved)
        Notifications.cancelPrompt(graph.app, conversationId)
    }

    /** Allows every action currently waiting for approval (YOLO mode was just switched on); never safe mode's. */
    fun approveAllPending() {
        approvals.filterValues { it.first.isNotEmpty() }.keys.toList().forEach { respondApproval(it, approved = true) }
    }

    /**
     * Shows [question] with [options] as buttons (chat, floating bubble and notification) and suspends until
     * the user answers. Returns the chosen option, or the user's own words.
     */
    suspend fun askUser(conversationId: String, callId: String, question: String, options: List<String>, allowOther: Boolean): String {
        val deferred = CompletableDeferred<String>()
        questions[conversationId] = deferred
        val request = QuestionRequest(callId, question, options, allowOther)
        updateRun(conversationId) { it.copy(phase = RunPhase.WAITING_ANSWER, status = "Esperando tu respuesta", pendingQuestion = request) }
        Notifications.question(graph, conversationId, request)
        return try {
            deferred.await()
        } finally {
            questions.remove(conversationId, deferred)
            Notifications.cancelPrompt(graph.app, conversationId)
            updateRun(conversationId) { it.copy(phase = RunPhase.TOOL, pendingQuestion = null) }
        }
    }

    /** Answers the pending question of the conversation; false when none is waiting. */
    fun answerQuestion(conversationId: String, answer: String): Boolean {
        if (answer.isBlank()) return false
        return questions[conversationId]?.complete(answer.trim()) == true
    }

    /**
     * Asks the user for the secret [name] in its own field: the value, empty to delete the saved one, or null when they
     * decline. The value never enters the conversation.
     */
    suspend fun askSecret(conversationId: String, callId: String, name: String, purpose: String, exists: Boolean): String? {
        val deferred = CompletableDeferred<String?>()
        secretRequests[conversationId] = deferred
        val request = SecretRequest(callId, name, purpose, exists)
        updateRun(conversationId) { it.copy(phase = RunPhase.WAITING_ANSWER, status = "Esperando la clave", pendingSecret = request) }
        Notifications.secret(graph, conversationId, request)
        return try {
            deferred.await()
        } finally {
            secretRequests.remove(conversationId, deferred)
            Notifications.cancelPrompt(graph.app, conversationId)
            updateRun(conversationId) { it.copy(phase = RunPhase.TOOL, pendingSecret = null) }
        }
    }

    /** The user's answer to a pending [askSecret]: the value, empty to delete, or null to decline. False when none is waiting. */
    fun answerSecret(conversationId: String, value: String?): Boolean =
        secretRequests[conversationId]?.complete(value?.trim()) == true

    /** Drops everything after the last user message and runs again. */
    fun regenerate(conversationId: String) {
        if (isRunning(conversationId)) return
        launchRun(conversationId) {
            graph.conversations.update(conversationId) { c ->
                val lastUser = c.messages.indexOfLast { it.role == Role.USER }
                if (lastUser < 0) c else c.copy(messages = c.messages.subList(0, lastUser + 1))
            }
        }
    }

    /** Replaces the text of a user message, drops everything after it and runs again. */
    fun editAndResend(conversationId: String, messageId: String, newText: String) {
        if (isRunning(conversationId) || newText.isBlank()) return
        launchRun(conversationId) {
            graph.conversations.update(conversationId) { c ->
                val idx = c.messages.indexOfFirst { it.id == messageId }
                if (idx < 0) return@update c
                val old = c.messages[idx]
                val edited = old.copy(parts = old.parts.filterNot { it is Part.Text } + Part.Text(graph.secrets.hide(newText.trim())))
                c.copy(messages = c.messages.subList(0, idx) + edited, contextTokens = 0)
            }
        }
    }

    // ---- Run lifecycle --------------------------------------------------------------------------

    /** Runs [prepare] and then (when [loop]) the agent loop, tracked as a live run of the conversation. */
    private fun launchRun(conversationId: String, loop: Boolean = true, prepare: suspend () -> Unit) {
        synchronized(jobs) {
            if (isRunning(conversationId)) return
            graph.suggestions.clear(conversationId)
            _runs.update { it + (conversationId to LiveRun(conversationId)) }
            val job = graph.scope.launch(start = CoroutineStart.LAZY) {
                try {
                    prepare()
                    if (loop) runLoop(conversationId)
                } finally {
                    _replyEvents.tryEmit(ReplyEvent.RunEnd(conversationId))
                    // A screen the agent unlocked with the saved PIN is locked again (unless another run still works).
                    if (jobs.keys.none { it != conversationId && isRunning(it) }) {
                        graph.scope.launch { com.agentr.device.ScreenGuard.afterRun(graph.app) }
                    }
                    _runs.update { it - conversationId }
                    approvals.remove(conversationId)
                    questions.remove(conversationId)
                    Notifications.cancelPrompt(graph.app, conversationId)
                    // Voice/follow-up messages sent while this run was busy go out now, as one message.
                    val (pending, queuedNow) = synchronized(jobs) {
                        jobs.remove(conversationId)
                        val voice = _queued.value[conversationId]?.also { _queued.update { it - conversationId } }
                        val chat = _pending.value[conversationId]?.also { _pending.update { it - conversationId } }
                        voice to chat
                    }
                    stopForQueued.remove(conversationId)
                    val next = listOfNotNull(queuedNow, pending?.joinToString("\n\n")).joinToString("\n\n")
                    val sides = takeSideDeliveries(conversationId)
                    sides.forEach { appendSideChat(conversationId, it) }
                    if (next.isNotBlank()) sendOrQueue(conversationId, next)
                    else if (sides.isNotEmpty()) launchRun(conversationId) {}
                    // Suggest the user's next message (not while the conversation mode talks, nor if more is coming).
                    else if (loop && !com.agentr.voice.ConversationMode.isActive(conversationId)) graph.suggestions.generate(conversationId)
                }
            }
            jobs[conversationId] = job
            job.start()
        }
        AgentService.start(graph.app)
    }

    private fun updateRun(id: String, transform: (LiveRun) -> LiveRun) =
        _runs.update { m -> m[id]?.let { m + (id to transform(it)) } ?: m }

    private suspend fun runLoop(id: String) {
        val method = graph.settings.current.authMethod
        if (method == null || !graph.auth.state.value.isConfigured(method)) {
            appendAssistant(id, emptyList(), error = "No hay ninguna cuenta configurada. Ve a Ajustes › Cuenta para iniciar sesión o añadir una clave de API.")
            return
        }
        var step = 0
        try {
            while (true) {
                // Safe mode is the conversation's own (fixed at creation), not the current switch.
                val settings = graph.settings.current.copy(safeMode = graph.conversations.get(id)?.safeMode == true)
                if (step >= settings.maxSteps) {
                    appendAssistant(id, listOf(Part.Text("He alcanzado el límite de ${settings.maxSteps} pasos para este mensaje. Dime si quieres que continúe.")))
                    break
                }
                step++
                updateRun(id) { it.copy(step = step, phase = RunPhase.THINKING, status = "Pensando…", draftText = "", draftReasoning = "", activeTool = null) }
                graph.conversations.get(id) ?: return
                val activeMethod = settings.authMethod ?: method
                val model = settings.modelFor(activeMethod)
                if (compactor.shouldCompact(id, settings, activeMethod, model)) {
                    compactWithStatus(id, activeMethod, model, settings, ContextCompactor.Mode.AUTO)
                }
                suspend fun request() = buildRequest(
                    id, activeMethod, model, settings,
                    todoReminder(
                        id,
                        voiceReminder(
                            id,
                            ContextView.build(graph.conversations.get(id) ?: throw CancellationException("Conversación eliminada"), activeMethod),
                        ),
                    ),
                )
                val completed = try {
                    callModel(id, activeMethod, request())
                } catch (e: LlmException) {
                    // Emergency compaction, then one retry.
                    if (!isContextOverflow(e)) throw e
                    val changed = runCatching { compactWithStatus(id, activeMethod, model, settings, ContextCompactor.Mode.EMERGENCY) }
                        .getOrElse { if (it is CancellationException) throw it else false }
                    if (!changed) throw e
                    updateRun(id) { it.copy(phase = RunPhase.THINKING, status = "Pensando…") }
                    callModel(id, activeMethod, request())
                }
                appendAssistant(id, completed.parts, model = model, usage = completed.usage)
                _replyEvents.tryEmit(ReplyEvent.StepEnd(id))
                updateRun(id) { it.copy(draftText = "", draftReasoning = "") }

                val calls = completed.parts.filterIsInstance<Part.ToolCall>()
                if (calls.isEmpty()) {
                    // The user queued a message meanwhile: keep going with it instead of ending the run.
                    if (deliverPending(id)) continue
                    break
                }
                val toolMessageId = UUID.randomUUID().toString()
                val results = mutableListOf<Part.ToolResult>()
                for (call in calls) {
                    // On the agent's virtual screen nothing touches the phone's own screen: no wake/unlock, no overlay.
                    val onVirtual = Regex("\"screen\"\\s*:\\s*\"virtual\"").containsMatchIn(call.arguments)
                    if (!onVirtual) com.agentr.voice.ConversationMode.awaitScreenFree(call.name)
                    com.agentr.voice.VoiceTrace.mark("tool_start", call.name)
                    val screenProblem = if (onVirtual) null else com.agentr.device.ScreenGuard.prepare(graph.app, call.name)
                    results += if (screenProblem != null) {
                        Part.ToolResult(call.id, call.name, screenProblem, isError = true, status = ToolStatus.ERROR)
                    } else executeTool(id, call, settings)
                    com.agentr.voice.VoiceTrace.mark("tool_end", call.name)
                    // Safe mode: what show_to_user gave the user is also spoken in the conversation mode (never sent to the model).
                    results.lastOrNull()?.shown?.let { s ->
                        _replyEvents.tryEmit(ReplyEvent.Text(id, "\n\n${s.text}\n\n"))
                        _replyEvents.tryEmit(ReplyEvent.StepEnd(id))
                    }
                    val msg = ChatMessage(toolMessageId, Role.TOOL, results.toList(), System.currentTimeMillis())
                    graph.conversations.update(id) { c ->
                        if (c.messages.any { it.id == toolMessageId }) c.copy(messages = c.messages.map { if (it.id == toolMessageId) msg else it })
                        else c.copy(messages = c.messages + msg)
                    }
                }
                deliverPending(id)
            }
            Notifications.finished(graph, id)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { savePartial(id, "Detenido") }
            throw e
        } catch (e: Exception) {
            savePartial(id, e.message ?: e.javaClass.simpleName, always = true)
            Notifications.finished(graph, id, failed = true)
        }
    }

    /** A request for the conversation [id]: the side conversations use the same instructions and tools as its agent. */
    internal suspend fun buildRequest(id: String, method: AuthMethod, model: String, settings: AppSettings, messages: List<ChatMessage>): LlmRequest {
        val tools = graph.tools.enabled(settings, talking = com.agentr.voice.ConversationMode.isActive(id))
        // Project (working directory) and global skills.
        val workDir = graph.conversations.get(id)?.workingDirectory
        val project = workDir?.let { runCatching { com.agentr.skills.Skills.project(graph.app, it) }.getOrNull() }
        val globalSkills = runCatching { com.agentr.skills.Skills.global(graph.app) }.getOrDefault(emptyList())
        return LlmRequest(
            model = model,
            system = SystemPrompt.build(graph, settings, tools, workDir, project, globalSkills),
            messages = messages,
            tools = tools.map { ToolSpec(it.name, it.description, it.parameters) },
            reasoning = graph.models.effectiveReasoning(method, model, settings.reasoning),
            maxOutputTokens = settings.maxOutputTokens,
            sessionId = id,
        )
    }

    /** Persists streamed-but-unfinished text (and the error) so nothing visible is lost. */
    private fun savePartial(id: String, error: String, always: Boolean = false) {
        val draft = _runs.value[id]?.draftText.orEmpty()
        if (draft.isBlank() && !always) return
        appendAssistant(id, if (draft.isBlank()) emptyList() else listOf(Part.Text(draft)), error = error)
    }

    /**
     * In voice conversation mode, the first step of a turn (the history ends with the user's message) gets a short
     * reminder appended to that message, in the request only: the system prompt is long and the rule to open with a
     * spoken sentence gets lost there, while the end of the last message is what the model weighs most.
     */
    /**
     * The conversation's task list, if any, appended to the last message of the request (not stored): the model sees
     * its current state at the end of every request, where it weighs most, without touching the cached prefix.
     */
    private fun todoReminder(conversationId: String, messages: List<ChatMessage>): List<ChatMessage> {
        val items = graph.conversations.get(conversationId)?.todo.orEmpty()
        if (items.isEmpty()) return messages
        val last = messages.lastOrNull() ?: return messages
        val text = SystemPrompt.todoReminder(graph, items)
        return if (last.role == Role.TOOL) {
            // Tool results go to the APIs as tool outputs: add it to the last one.
            val lastResult = last.parts.filterIsInstance<Part.ToolResult>().lastOrNull() ?: return messages
            messages.dropLast(1) + last.copy(parts = last.parts.map { if (it === lastResult) lastResult.copy(content = lastResult.content + "\n\n" + text) else it })
        } else messages.dropLast(1) + last.copy(parts = last.parts + Part.Text("\n\n" + text))
    }

    /**
     * Safety net for every tool result: past [MAX_TOOL_OUTPUT] characters keep the start and, mostly, the end (where
     * errors and conclusions usually are). Each result stays in the context for the rest of the conversation, so a
     * stray huge dump costs on every later request. Tools with their own tighter limits are unaffected.
     */
    private fun capOutput(text: String): String {
        if (text.length <= MAX_TOOL_OUTPUT) return text
        val head = MAX_TOOL_OUTPUT / 3
        val tail = MAX_TOOL_OUTPUT - head
        return text.take(head) + "\n\n… [${text.length - head - tail} characters omitted: narrow the request (filter, offset, limit) to see them] …\n\n" + text.takeLast(tail)
    }

    private fun voiceReminder(conversationId: String, messages: List<ChatMessage>): List<ChatMessage> {
        if (com.agentr.voice.ConversationMode.activeConversationId != conversationId) return messages
        val last = messages.lastOrNull()?.takeIf { it.role == Role.USER } ?: return messages
        return messages.dropLast(1) + last.copy(parts = last.parts + Part.Text("\n\n" + SystemPrompt.voiceReminder(graph)))
    }

    private fun appendAssistant(id: String, parts: List<Part>, model: String? = null, usage: Usage? = null, error: String? = null) {
        val msg = ChatMessage(UUID.randomUUID().toString(), Role.ASSISTANT, parts, System.currentTimeMillis(), model, error, usage)
        graph.conversations.update(id) { c ->
            c.copy(
                messages = c.messages + msg,
                usage = c.usage + (usage ?: Usage()),
                contextTokens = usage?.inputTokens?.takeIf { it > 0 } ?: c.contextTokens,
            )
        }
    }

    private suspend fun compactWithStatus(id: String, method: AuthMethod, model: String, settings: AppSettings, mode: ContextCompactor.Mode): Boolean {
        updateRun(id) { it.copy(phase = RunPhase.COMPACTING, status = "Resumiendo la conversación…", draftText = "", draftReasoning = "") }
        return compactor.compact(id, method, model, settings, mode)
    }

    /** Compacts the conversation on demand ("Compactar ahora"). */
    fun compactNow(conversationId: String) {
        launchRun(conversationId, loop = false) {
            val settings = graph.settings.current
            val method = settings.authMethod ?: return@launchRun
            try {
                compactWithStatus(conversationId, method, settings.modelFor(method), settings, ContextCompactor.Mode.MANUAL)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appendAssistant(conversationId, emptyList(), error = "No se pudo resumir la conversación: ${e.message}")
            }
        }
    }

    private suspend fun callModel(id: String, method: AuthMethod, request: LlmRequest): LlmEvent.Completed =
        callModel(method, request, onText = { _replyEvents.emit(ReplyEvent.Text(id, it)) }) { change -> updateRun(id, change) }

    /** One response of the model, with retries. Its progress goes to a [LiveRun] through [update], and the new text to [onText]. */
    internal suspend fun callModel(
        method: AuthMethod, request: LlmRequest, onText: suspend (String) -> Unit = {}, update: ((LiveRun) -> LiveRun) -> Unit,
    ): LlmEvent.Completed {
        var attempt = 0
        var forceRefresh = false
        while (true) {
            val provider = graph.providers.create(method, forceRefresh)
            val draft = StringBuilder()
            val reasoning = StringBuilder()
            var lastPush = 0L
            fun push(force: Boolean = false) {
                val now = SystemClock.uptimeMillis()
                if (!force && now - lastPush < 60) return
                lastPush = now
                val text = draft.toString()
                val thoughts = reasoning.toString()
                update {
                    it.copy(
                        draftText = text,
                        draftReasoning = thoughts,
                        phase = if (text.isEmpty()) RunPhase.THINKING else RunPhase.WRITING,
                        status = if (text.isEmpty()) "Razonando…" else "Escribiendo…",
                    )
                }
            }
            try {
                var result: LlmEvent.Completed? = null
                var firstToken = true
                com.agentr.voice.VoiceTrace.mark("llm_request")
                provider.stream(request).collect { ev ->
                    if (firstToken) { firstToken = false; com.agentr.voice.VoiceTrace.mark("llm_first_token") }
                    when (ev) {
                        is LlmEvent.TextDelta -> { draft.append(ev.text); onText(ev.text); push() }
                        is LlmEvent.ReasoningDelta -> { reasoning.append(ev.text); push() }
                        is LlmEvent.Completed -> result = ev
                    }
                }
                com.agentr.voice.VoiceTrace.mark("llm_done")
                push(force = true)
                return result ?: throw LlmException("La respuesta terminó antes de completarse", retryable = true)
            } catch (e: LlmException) {
                if (e.unauthorized && !forceRefresh && method.subscription) {
                    forceRefresh = true
                    continue
                }
                if (e.retryable && attempt < MAX_RETRIES && draft.isEmpty()) {
                    attempt++
                    val wait = (e.retryAfterMs ?: (2000L shl attempt)).coerceAtMost(30_000)
                    update { it.copy(status = "Reintentando ($attempt/$MAX_RETRIES)… ${e.message?.take(60).orEmpty()}") }
                    delay(wait)
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun executeTool(id: String, call: Part.ToolCall, settings: AppSettings): Part.ToolResult {
        val tool: AgentTool? = graph.tools.byName(call.name)
        if (tool == null || !settings.isToolEnabled(call.name)) {
            return Part.ToolResult(call.id, call.name, "Tool '${call.name}' is not available (unknown or disabled by the user).", isError = true, status = ToolStatus.ERROR)
        }
        val args: JsonObject = runCatching { AppJson.parseToJsonElement(call.arguments.ifBlank { "{}" }).jsonObject }.getOrElse {
            return Part.ToolResult(call.id, call.name, "Arguments are not a valid JSON object: ${call.arguments.take(200)}", isError = true, status = ToolStatus.ERROR)
        }
        val summary = runCatching { tool.summarize(args) }.getOrDefault(tool.title)

        // Safe mode: the runtime substitutes box references, applies its rules and may ask the user (even in YOLO mode).
        var runArgs = args
        var safeConfirmed = false
        if (settings.safeMode) {
            when (val d = graph.safety.before(id, tool.name, args, settings)) {
                is com.agentr.safety.SafeRuntime.Decision.Refuse ->
                    return Part.ToolResult(call.id, call.name, d.reason, isError = true, status = ToolStatus.DENIED)
                is com.agentr.safety.SafeRuntime.Decision.Run -> runArgs = d.args
                is com.agentr.safety.SafeRuntime.Decision.Confirm -> {
                    if (!requestSafeConfirmation(id, call.id, d.confirmation)) {
                        graph.safety.audit.log(id, "denied", tool.name)
                        return Part.ToolResult(call.id, call.name, "The user did not allow this action.", status = ToolStatus.DENIED)
                    }
                    graph.safety.audit.log(id, "confirmed", tool.name)
                    if (d.confirmation.taints) graph.safety.taint(id, tool.name)
                    runArgs = d.args
                    safeConfirmed = true
                }
            }
        }

        if (!safeConfirmed && tool.risk == ToolRisk.SENSITIVE && !settings.yoloMode && settings.confirmSensitive && tool.name !in graph.settings.current.alwaysAllowedTools) {
            val approved = requestApproval(id, call, tool, summary)
            if (!approved) {
                return Part.ToolResult(call.id, call.name, "The user did not allow this action.", status = ToolStatus.DENIED)
            }
        }

        updateRun(id) { it.copy(phase = RunPhase.TOOL, status = summary, activeTool = tool.name) }
        val started = SystemClock.uptimeMillis()
        fun elapsed() = SystemClock.uptimeMillis() - started
        // Safe mode: an error may quote untrusted content, so it goes through the same boxing as a result.
        fun failed(message: String): Part.ToolResult {
            val error = com.agentr.tools.ToolOutput.error(graph.secrets.hide(message))
            val out = if (settings.safeMode) graph.safety.after(id, tool.name, args, error, settings) else error
            return Part.ToolResult(call.id, call.name, out.text, isError = true, status = ToolStatus.ERROR, durationMs = elapsed())
        }
        return try {
            // Questions wait for the user as long as needed; other tools get a time limit.
            val context = ToolContext(graph.app, graph, id, settings, call.id)
            // Secrets go in here, after every check and confirmation (which show their names), and come out of the result.
            val finalArgs = graph.secrets.resolveArgs(tool.name, runArgs)
            val result = if (tool.waitsForUser || settings.safeMode) tool.run(finalArgs, context) else withTimeout(TOOL_TIMEOUT_MS) { tool.run(finalArgs, context) }
            val raw = result.copy(
                text = graph.secrets.hide(result.text),
                shown = result.shown?.let { it.copy(title = graph.secrets.hide(it.title), text = graph.secrets.hide(it.text)) },
            )
            // Safe mode: untrusted results go into a box; the agent gets the reference.
            val out = if (settings.safeMode) graph.safety.after(id, tool.name, args, raw, settings) else raw
            Part.ToolResult(
                call.id, call.name, capOutput(out.text), out.images.map { it.absolutePath }, out.isError,
                if (out.isError) ToolStatus.ERROR else ToolStatus.DONE, elapsed(),
                files = out.files.map { it.absolutePath },
                shown = out.shown,
            )
        } catch (e: TimeoutCancellationException) {
            Part.ToolResult(call.id, call.name, "Timed out after ${TOOL_TIMEOUT_MS / 1000} s.", isError = true, status = ToolStatus.ERROR, durationMs = elapsed())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolException) {
            failed(e.message.orEmpty())
        } catch (e: SecurityException) {
            failed("Permission denied: ${e.message}. The user can grant it in Agentr › Ajustes › Permisos.")
        } catch (e: Exception) {
            failed("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            updateRun(id) { it.copy(activeTool = null) }
        }
    }

    /**
     * Safe mode's out-of-band confirmation: shows what code built (destination, the real content, where it comes from),
     * never a model's summary. YOLO mode and "always allow" do not skip it.
     */
    suspend fun requestSafeConfirmation(id: String, callId: String, c: com.agentr.safety.SafeRuntime.Confirmation): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        approvals[id] = "" to deferred
        val request = ApprovalRequest(callId, c.title, "Modo seguro · ${c.title}", c.destination.ifBlank { c.title }, "", safe = c)
        updateRun(id) { it.copy(phase = RunPhase.WAITING_APPROVAL, status = "Esperando tu confirmación", pendingApproval = request) }
        Notifications.approval(graph, id, request)
        return try {
            deferred.await()
        } finally {
            approvals.remove(id)
            updateRun(id) { it.copy(pendingApproval = null) }
        }
    }

    private suspend fun requestApproval(id: String, call: Part.ToolCall, tool: AgentTool, summary: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        approvals[id] = tool.name to deferred
        val request = ApprovalRequest(call.id, tool.name, tool.title, summary, call.arguments)
        updateRun(id) { it.copy(phase = RunPhase.WAITING_APPROVAL, status = "Esperando tu confirmación", pendingApproval = request) }
        Notifications.approval(graph, id, request)
        return try {
            deferred.await()
        } finally {
            approvals.remove(id)
            updateRun(id) { it.copy(pendingApproval = null) }
        }
    }

    companion object {
        private val CONTEXT_ERROR = Regex(
            "context[ _-]?(length|window)|maximum context|too long|token limit|too many tokens|context_length_exceeded|exceeds? the context|input is too large",
            RegexOption.IGNORE_CASE,
        )

        /** The API rejected the request because the prompt does not fit the model's context. */
        fun isContextOverflow(e: LlmException): Boolean =
            (e.status == null || e.status == 400 || e.status == 413) && CONTEXT_ERROR.containsMatchIn(e.message.orEmpty())

        const val DEFAULT_TITLE = "Nueva conversación"
        private const val MAX_RETRIES = 3
        private const val TOOL_TIMEOUT_MS = 180_000L
        /** Characters of a tool result kept in the conversation (see [capOutput]). */
        private const val MAX_TOOL_OUTPUT = 16_000

        fun autoTitle(text: String, hasImages: Boolean): String {
            val line = text.trim().lineSequence().firstOrNull()?.trim().orEmpty()
            if (line.isEmpty()) return if (hasImages) "Imagen" else DEFAULT_TITLE
            if (line.length <= 48) return line.replaceFirstChar { it.uppercase() }
            val cut = line.take(48).substringBeforeLast(' ').ifBlank { line.take(48) }
            return cut.replaceFirstChar { it.uppercase() } + "…"
        }
    }
}
