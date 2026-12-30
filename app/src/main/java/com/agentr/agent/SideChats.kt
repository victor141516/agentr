package com.agentr.agent

import com.agentr.AppGraph
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.model.SideChat
import com.agentr.core.model.ToolStatus
import com.agentr.core.model.Usage
import com.agentr.core.settings.AuthMethod
import com.agentr.llm.ContextView
import com.agentr.llm.LlmException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Side conversations ("BTW"): the user asks something in parallel, to a copy of the agent that knows the conversation up to
 * that point, without interrupting it. They are stored in the conversation ([Conversation.sideChats]) but are not part of
 * what its agent reads, until the user hands one over ([AgentManager.deliverSideChat]).
 *
 * No tool ever runs here. The request still carries the conversation's instructions and tools: the history has tool calls,
 * which some APIs refuse without their definitions, and an identical beginning reuses the main agent's cached context.
 */
class SideChats(private val graph: AppGraph) {
    private val _runs = MutableStateFlow<Map<String, LiveRun>>(emptyMap())

    /** Answers being written, by side conversation id. */
    val runs: StateFlow<Map<String, LiveRun>> = _runs.asStateFlow()
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Sends [text] in the side conversation [sideId], which starts with its first message. */
    fun send(conversationId: String, sideId: String, text: String) {
        val clean = graph.secrets.hide(text.trim())
        if (clean.isEmpty()) return
        start(conversationId, sideId) {
            val message = ChatMessage(UUID.randomUUID().toString(), Role.USER, listOf(Part.Text(clean)), System.currentTimeMillis())
            graph.conversations.update(conversationId) { c ->
                if (c.sideChats.any { it.id == sideId }) c.edit(sideId) { it.copy(messages = it.messages + message) }
                else c.copy(sideChats = c.sideChats + SideChat(sideId, c.messages.lastOrNull()?.id.orEmpty(), message.createdAt, listOf(message)))
            }
        }
    }

    /** Answers the last message again, after an error. */
    fun retry(conversationId: String, sideId: String) = start(conversationId, sideId) {
        graph.conversations.update(conversationId) { c ->
            c.edit(sideId) { s -> s.copy(messages = s.messages.dropLastWhile { it.role != Role.USER }) }
        }
    }

    fun stop(sideId: String) {
        jobs[sideId]?.cancel()
    }

    fun stopAll() {
        jobs.values.forEach { it.cancel() }
    }

    private fun start(conversationId: String, sideId: String, prepare: () -> Unit) {
        synchronized(jobs) {
            if (jobs[sideId]?.isActive == true) return
            prepare()
            _runs.update { it + (sideId to LiveRun(conversationId)) }
            val job = graph.scope.launch(start = CoroutineStart.LAZY) {
                try {
                    answer(conversationId, sideId)
                } catch (e: CancellationException) {
                    val draft = _runs.value[sideId]?.draftText.orEmpty()
                    if (draft.isNotBlank()) append(conversationId, sideId, Role.ASSISTANT, listOf(Part.Text(draft)), error = "Detenido")
                    throw e
                } catch (e: Exception) {
                    append(conversationId, sideId, Role.ASSISTANT, emptyList(), error = e.message ?: e.javaClass.simpleName)
                } finally {
                    _runs.update { it - sideId }
                    jobs.remove(sideId)
                }
            }
            jobs[sideId] = job
            job.start()
        }
        // Keeps the answer coming with the panel closed and Agentr in the background.
        AgentService.start(graph.app)
    }

    private suspend fun answer(conversationId: String, sideId: String) {
        repeat(MAX_STEPS) {
            val c = graph.conversations.get(conversationId) ?: return
            val side = c.sideChats.firstOrNull { it.id == sideId } ?: return
            val settings = graph.settings.current.copy(safeMode = c.safeMode)
            val method = settings.authMethod?.takeIf { graph.auth.state.value.isConfigured(it) }
                ?: throw LlmException("No hay ninguna cuenta configurada. Ve a Ajustes › Cuenta para iniciar sesión.")
            val model = settings.modelFor(method)
            val messages = withNotice(context(c, side, method), PromptTemplates.render(graph.app, "side_chat", emptyMap()))
            val done = graph.agent.callModel(method, graph.agent.buildRequest(conversationId, method, model, settings, messages)) { change ->
                _runs.update { m -> m[sideId]?.let { m + (sideId to change(it)) } ?: m }
            }
            append(conversationId, sideId, Role.ASSISTANT, done.parts, model, done.usage)
            _runs.update { m -> m[sideId]?.let { m + (sideId to it.copy(draftText = "", draftReasoning = "")) } ?: m }
            val calls = done.parts.filterIsInstance<Part.ToolCall>()
            if (calls.isEmpty()) return
            append(conversationId, sideId, Role.TOOL, calls.map { Part.ToolResult(it.id, it.name, REFUSED, isError = true, status = ToolStatus.DENIED) })
        }
        throw LlmException("El agente ha intentado usar herramientas, y en una conversación paralela no puede.")
    }

    private fun append(
        conversationId: String, sideId: String, role: Role, parts: List<Part>, model: String? = null, usage: Usage? = null, error: String? = null,
    ) {
        val message = ChatMessage(UUID.randomUUID().toString(), role, parts, System.currentTimeMillis(), model, error, usage)
        graph.conversations.update(conversationId) { c ->
            c.edit(sideId) { it.copy(messages = it.messages + message) }.copy(usage = c.usage + (usage ?: Usage()))
        }
    }

    /** Pure rules, unit-tested. */
    companion object {
        private const val MAX_STEPS = 4
        private const val REFUSED = "Tools cannot be used in this side conversation. Answer with text, from what you already know."
        /** What the user sees instead of the text of the message that hands one over. */
        const val DELIVERED = "Conversación paralela entregada al agente principal"

        private fun Conversation.edit(sideId: String, change: (SideChat) -> SideChat) =
            copy(sideChats = sideChats.map { if (it.id == sideId) change(it) else it })

        /** Index of the message of the main conversation [side] started after, or -1. That message may have been dropped since. */
        fun anchor(messages: List<ChatMessage>, side: SideChat): Int {
            val at = messages.indexOfFirst { it.id == side.afterMessageId }
            return if (at >= 0) at else messages.indexOfLast { it.createdAt <= side.createdAt }
        }

        /** What the copy of the agent reads: the conversation up to where [side] started, and [side] itself. */
        fun context(c: Conversation, side: SideChat, method: AuthMethod): List<ChatMessage> {
            val end = anchor(c.messages, side)
            // Tool results the main conversation has trimmed since then are trimmed here too.
            val trimmedLater = c.trimBeforeId != null && c.messages.indexOfFirst { it.id == c.trimBeforeId } > end
            val trimBefore = if (trimmedLater) side.messages.firstOrNull()?.id else c.trimBeforeId
            return ContextView.build(c.messages.subList(0, end + 1) + side.messages, trimBefore, method)
        }

        /** [notice] at the end of the user's last message: in the request only, where the model weighs it most. */
        fun withNotice(messages: List<ChatMessage>, notice: String): List<ChatMessage> {
            val last = messages.indexOfLast { it.role == Role.USER }
            return messages.mapIndexed { i, m -> if (i == last) m.copy(parts = m.parts + Part.Text("\n\n" + notice)) else m }
        }

        /** The messages the main agent has not been given yet. */
        fun undelivered(side: SideChat): List<ChatMessage> =
            side.messages.drop(side.messages.indexOfFirst { it.id == side.deliveredUpTo } + 1)

        fun canDeliver(side: SideChat) = undelivered(side).any { it.role == Role.ASSISTANT && it.text.isNotBlank() }

        /** What was said, for the main agent. */
        fun transcript(messages: List<ChatMessage>): String =
            messages.filter { (it.role == Role.USER || it.role == Role.ASSISTANT) && it.text.isNotBlank() }
                .joinToString("\n\n") { (if (it.role == Role.USER) "USER: " else "ASSISTANT: ") + it.text.trim() }

        /** The text of [m] as the user should see it. */
        fun visibleText(m: ChatMessage): String = if (m.sideChatId != null) DELIVERED else m.text
    }
}
