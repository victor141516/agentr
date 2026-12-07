package com.agentr.core.store

import android.content.Context
import com.agentr.core.AppJson
import com.agentr.core.model.MemoryEntry
import com.agentr.core.model.Routine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.UUID

/** Small list persisted as a single JSON file; writes are synchronous (lists are tiny). */
open class JsonListStore<T>(file: File, private val serializer: KSerializer<T>) {
    private val file = file.apply { parentFile?.mkdirs() }
    private val listSerializer = ListSerializer(serializer)
    protected val state = MutableStateFlow(
        runCatching { AppJson.decodeFromString(listSerializer, file.readText()) }.getOrDefault(emptyList())
    )
    val items: StateFlow<List<T>> = state.asStateFlow()

    @Synchronized
    fun mutate(transform: (List<T>) -> List<T>) {
        state.update(transform)
        val tmp = File(file.path + ".tmp")
        tmp.writeText(AppJson.encodeToString(listSerializer, state.value))
        tmp.renameTo(file)
    }
}

class MemoryRepository(context: Context) :
    JsonListStore<MemoryEntry>(File(context.filesDir, "memory.json"), MemoryEntry.serializer()) {

    fun add(text: String): MemoryEntry {
        val e = MemoryEntry(UUID.randomUUID().toString().take(8), text.trim(), System.currentTimeMillis())
        mutate { it + e }
        return e
    }

    fun edit(id: String, text: String) = mutate { l -> l.map { if (it.id == id) it.copy(text = text.trim()) else it } }

    /** Returns true when an entry was removed. */
    fun remove(id: String): Boolean {
        val had = state.value.any { it.id == id }
        mutate { l -> l.filterNot { it.id == id } }
        return had
    }

    fun clear() = mutate { emptyList() }
}

class RoutineRepository(context: Context) :
    JsonListStore<Routine>(File(context.filesDir, "routines.json"), Routine.serializer()) {

    fun get(id: String) = state.value.firstOrNull { it.id == id }

    fun upsert(routine: Routine) = mutate { l ->
        if (l.any { it.id == routine.id }) l.map { if (it.id == routine.id) routine else it } else l + routine
    }

    fun remove(id: String) = mutate { l -> l.filterNot { it.id == id } }
}
