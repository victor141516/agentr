package com.agentr.core.store

import android.content.Context
import com.agentr.core.AppJson
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * Conversations persisted as one JSON file each under filesDir/conversations.
 * All state lives in memory; writes are debounced per conversation.
 */
class ConversationRepository(context: Context, private val scope: CoroutineScope) {
    private val dir = File(context.filesDir, "conversations").apply { mkdirs() }
    private val state = MutableStateFlow(load())
    private val pendingWrites = HashMap<String, Job>()

    /** Pinned first, then most recently updated. */
    val conversations: StateFlow<List<Conversation>> = state.asStateFlow()

    private fun load(): List<Conversation> = dir.listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { f -> runCatching { AppJson.decodeFromString(Conversation.serializer(), f.readText()) }.getOrNull() }
        .let(::sorted)

    private fun sorted(list: List<Conversation>) =
        list.sortedWith(compareByDescending<Conversation> { it.pinned }.thenByDescending { it.updatedAt })

    fun get(id: String): Conversation? = state.value.firstOrNull { it.id == id }

    fun observe(id: String): Flow<Conversation?> = state.map { list -> list.firstOrNull { it.id == id } }.distinctUntilChanged()

    fun create(title: String = "Nueva conversación", routineId: String? = null): Conversation {
        val now = System.currentTimeMillis()
        val c = Conversation(UUID.randomUUID().toString(), title, now, now, routineId = routineId)
        state.update { sorted(it + c) }
        persist(c.id)
        return c
    }

    /** Applies [transform] atomically; returns the updated conversation, or null if it no longer exists. */
    fun update(id: String, touch: Boolean = true, transform: (Conversation) -> Conversation): Conversation? {
        var result: Conversation? = null
        state.update { list ->
            list.map { c ->
                if (c.id != id) c else transform(c).let { if (touch) it.copy(updatedAt = System.currentTimeMillis()) else it }
                    .also { result = it }
            }.let(::sorted)
        }
        if (result != null) persist(id)
        return result
    }

    fun appendMessage(id: String, message: ChatMessage) = update(id) { it.copy(messages = it.messages + message) }

    fun replaceMessage(id: String, message: ChatMessage) = update(id) { c ->
        c.copy(messages = c.messages.map { if (it.id == message.id) message else it })
    }

    fun rename(id: String, title: String) = update(id, touch = false) { it.copy(title = title) }

    fun setPinned(id: String, pinned: Boolean) = update(id, touch = false) { it.copy(pinned = pinned) }

    fun delete(id: String) {
        val removed = get(id)
        state.update { list -> list.filterNot { it.id == id } }
        synchronized(pendingWrites) { pendingWrites.remove(id)?.cancel() }
        scope.launch(Dispatchers.IO) {
            File(dir, "$id.json").delete()
            removed?.let(::deleteMedia)
        }
    }

    fun deleteAll() {
        val all = state.value
        state.value = emptyList()
        synchronized(pendingWrites) { pendingWrites.values.forEach { it.cancel() }; pendingWrites.clear() }
        scope.launch(Dispatchers.IO) {
            dir.listFiles()?.forEach { it.delete() }
            all.forEach(::deleteMedia)
        }
    }

    private fun deleteMedia(c: Conversation) {
        c.messages.flatMap { m ->
            m.parts.flatMap { p ->
                when (p) {
                    is com.agentr.core.model.Part.Image -> listOf(p.path)
                    is com.agentr.core.model.Part.ToolResult -> p.images
                    else -> emptyList()
                }
            }
        }.forEach { File(it).delete() }
    }

    private fun persist(id: String) {
        synchronized(pendingWrites) {
            pendingWrites[id]?.cancel()
            pendingWrites[id] = scope.launch(Dispatchers.IO) {
                delay(250)
                val c = get(id) ?: return@launch
                val tmp = File(dir, "$id.json.tmp")
                tmp.writeText(AppJson.encodeToString(Conversation.serializer(), c))
                tmp.renameTo(File(dir, "$id.json"))
            }
        }
    }
}
