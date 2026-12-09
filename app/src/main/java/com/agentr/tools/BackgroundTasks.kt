package com.agentr.tools

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Work a tool left running after its call returned (today: background shell jobs). */
data class BackgroundTask(
    val id: String,
    /** Conversation whose agent started it; null when started outside a conversation. */
    val conversationId: String?,
    /** Short Spanish label for the UI, e.g. "Comando: ./gradlew assembleDebug". */
    val title: String,
    val startedAt: Long = System.currentTimeMillis(),
)

/** A finished background task, with a one-line outcome for the agent ("exited with code 0"). */
class FinishedTask(
    val task: BackgroundTask,
    val outcome: String,
    /** Tool the agent uses to read the result, e.g. shell_output. */
    val tool: String,
    /** True once the agent has already seen the result (e.g. it polled it), so no notice is needed. */
    val seen: () -> Boolean,
    val markSeen: () -> Unit,
)

/**
 * Registry of background work, independent of the tool that runs it: the chat shows what is still running and
 * [BackgroundNotifier][com.agentr.agent.BackgroundNotifier] tells the agent when something finishes.
 */
object BackgroundTasks {
    private val _running = MutableStateFlow<List<BackgroundTask>>(emptyList())
    val running: StateFlow<List<BackgroundTask>> = _running.asStateFlow()

    private val _finished = MutableSharedFlow<FinishedTask>(extraBufferCapacity = 64)
    val finished: SharedFlow<FinishedTask> = _finished.asSharedFlow()

    fun started(task: BackgroundTask) = _running.update { it + task }

    fun finished(id: String, outcome: String, tool: String, seen: () -> Boolean, markSeen: () -> Unit) {
        val task = _running.value.firstOrNull { it.id == id } ?: return
        _running.update { list -> list.filterNot { it.id == id } }
        _finished.tryEmit(FinishedTask(task, outcome, tool, seen, markSeen))
    }
}
