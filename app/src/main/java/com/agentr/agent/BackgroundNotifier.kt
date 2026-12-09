package com.agentr.agent

import com.agentr.AppGraph
import com.agentr.tools.BackgroundTasks
import com.agentr.tools.FinishedTask
import com.agentr.voice.ConversationMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * When background work finishes and the agent has not seen it yet, starts a turn so the agent checks the
 * result and tells the user. If the agent is busy in that conversation it waits for the run to end (and skips
 * the notice if the agent read the result meanwhile). Several tasks finishing together go in one notice.
 * The hands-free conversation mode reports finished jobs itself, so its conversation is skipped here.
 */
object BackgroundNotifier {
    private val pending = HashMap<String, MutableList<FinishedTask>>()
    private val lock = Mutex()

    fun install(graph: AppGraph) {
        graph.scope.launch {
            BackgroundTasks.finished.collect { done ->
                val id = done.task.conversationId ?: return@collect
                val first = lock.withLock {
                    val list = pending.getOrPut(id) { mutableListOf() }
                    list += done
                    list.size == 1
                }
                if (first) graph.scope.launch { deliver(graph, id) }
            }
        }
    }

    private suspend fun deliver(graph: AppGraph, conversationId: String) {
        delay(400) // a sync run_shell marks its job as seen right after it ends
        graph.agent.runs.first { it[conversationId] == null }
        val tasks = lock.withLock { pending.remove(conversationId).orEmpty() }
            .filter { !it.seen() }
        if (tasks.isEmpty() || graph.conversations.get(conversationId) == null) return
        if (ConversationMode.activeConversationId == conversationId) return
        tasks.forEach { it.markSeen() }
        val text = buildString {
            append("[Aviso automático de Agentr, no lo ha dicho el usuario] Ha terminado trabajo en segundo plano: ")
            append(tasks.joinToString("; ") { "${it.task.id} (${it.outcome}; ${it.task.title})" })
            append(". Revisa el resultado con ${tasks.map { it.tool }.distinct().joinToString(" / ")} ")
            append("(usa filter o tail_lines para que sea breve) y cuéntale al usuario cómo ha ido en una o dos frases.")
        }
        graph.agent.send(conversationId, text)
    }
}
