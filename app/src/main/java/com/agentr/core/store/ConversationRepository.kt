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
    /** Where new conversations take their safe mode from (set by AppGraph: the settings' switch). */
    var safeModeDefault: () -> Boolean = { false }
    /** Copies what is kept outside a conversation's file (safe mode's boxes) to its copy (set by AppGraph). */
    var copyExtras: (from: String, to: String) -> Unit = { _, _ -> }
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

    /** [safeMode]: the setting at creation time; it stays with the conversation for good. */
    fun create(title: String = "Nueva conversación", routineId: String? = null, safeMode: Boolean = safeModeDefault()): Conversation {
        val now = System.currentTimeMillis()
        val c = Conversation(UUID.randomUUID().toString(), title, now, now, routineId = routineId, safeMode = safeMode)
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

    /** Saves the unsent text of the chat's message box (does not move the conversation in the list). */
    fun setInputDraft(id: String, text: String) {
        if (get(id)?.inputDraft == text) return
        update(id, touch = false) { it.copy(inputDraft = text) }
    }

    /**
     * New conversation with the messages of [id] up to and including [upToMessageId]. Images and delivered
     * files are copied, so deleting either conversation never breaks the other. Returns null if not found.
     */
    fun fork(id: String, upToMessageId: String): Conversation? {
        val source = get(id) ?: return null
        val end = source.messages.indexOfFirst { it.id == upToMessageId }
        if (end < 0) return null
        val kept = source.messages.subList(0, end + 1).map { m -> m.copy(parts = m.parts.map(::copyMedia)) }
        val now = System.currentTimeMillis()
        val baseTitle = source.title.replace(Regex(" \\(bifurcación( \\d+)?\\)$"), "")
        val n = state.value.count { it.title == "$baseTitle (bifurcación)" || it.title.startsWith("$baseTitle (bifurcación ") }
        val fork = Conversation(
            id = UUID.randomUUID().toString(),
            title = if (n == 0) "$baseTitle (bifurcación)" else "$baseTitle (bifurcación ${n + 1})",
            createdAt = now,
            updatedAt = now,
            messages = kept,
            usage = kept.mapNotNull { it.usage }.fold(com.agentr.core.model.Usage()) { a, b -> a + b },
            contextTokens = if (end == source.messages.lastIndex) source.contextTokens else 0,
            trimBeforeId = source.trimBeforeId?.takeIf { t -> kept.any { it.id == t } },
            // Safe mode is for good, also in a copy.
            safeMode = source.safeMode,
            tainted = source.tainted,
            sideChats = source.sideChats.filter { s -> kept.any { it.id == s.afterMessageId } },
        )
        copyExtras(id, fork.id)
        state.update { sorted(it + fork) }
        persist(fork.id)
        return fork
    }

    /** An exact copy of [id] with its own images, files and boxes, titled "Title (1)", "Title (2)"… Null if not found. */
    fun duplicate(id: String): Conversation? {
        val source = get(id) ?: return null
        val copy = source.copy(
            id = UUID.randomUUID().toString(),
            title = cloneTitle(source.title, state.value.map { it.title }),
            updatedAt = System.currentTimeMillis(),
            messages = source.messages.map { m -> m.copy(parts = m.parts.map(::copyMedia)) },
        )
        copyExtras(id, copy.id)
        state.update { sorted(it + copy) }
        persist(copy.id)
        return copy
    }

    private fun copyMedia(p: com.agentr.core.model.Part): com.agentr.core.model.Part = when (p) {
        is com.agentr.core.model.Part.Image -> p.copy(path = copyFile(p.path))
        is com.agentr.core.model.Part.ToolResult -> p.copy(images = p.images.map(::copyFile), files = p.files.map(::copyFile))
        else -> p
    }

    /** Copy next to the original (delivered files get their own folder to keep their name); the original path on failure. */
    private fun copyFile(path: String): String = runCatching {
        val src = File(path)
        if (!src.isFile) return path
        val dst = if (src.parentFile?.parentFile?.name == "shared") {
            File(File(src.parentFile!!.parentFile, "${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(6)}"), src.name)
        } else {
            File(src.parentFile, "${src.nameWithoutExtension}_f${UUID.randomUUID().toString().take(6)}.${src.extension}")
        }
        dst.parentFile?.mkdirs()
        src.copyTo(dst).absolutePath
    }.getOrDefault(path)

    fun setPinned(id: String, pinned: Boolean) = update(id, touch = false) { it.copy(pinned = pinned) }

    fun delete(id: String) {
        val removed = get(id)
        state.update { list -> list.filterNot { it.id == id } }
        synchronized(pendingWrites) { pendingWrites.remove(id)?.cancel() }
        scope.launch(Dispatchers.IO) {
            File(dir, "$id.json").delete()
            // Safe mode's boxes live with the conversation.
            File(dir.parentFile, "boxes/${id.filter { it.isLetterOrDigit() || it == '-' }}").deleteRecursively()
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
                    is com.agentr.core.model.Part.ToolResult -> p.images + p.files
                    else -> emptyList()
                }
            }
        }.forEach { path ->
            val f = File(path)
            f.delete()
            // Delivered files live alone in a timestamped folder under filesDir/shared: remove it too.
            f.parentFile?.takeIf { it.parentFile?.name == "shared" && it.list().isNullOrEmpty() }?.delete()
        }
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

/** Title for a copy: the next number in parentheses. Up to three digits, so "Plan (2026)" keeps its year. */
internal fun cloneTitle(title: String, existing: List<String>): String {
    val base = title.replace(Regex(" \\(\\d{1,3}\\)$"), "")
    val numbered = Regex(Regex.escape(base) + " \\((\\d{1,3})\\)")
    val last = existing.maxOfOrNull { numbered.matchEntire(it)?.groupValues?.get(1)?.toInt() ?: 0 } ?: 0
    return "$base (${last + 1})"
}
