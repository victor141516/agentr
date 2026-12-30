package com.agentr.safety

import android.content.Context
import com.agentr.core.AppJson
import kotlinx.serialization.Serializable
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Boxes: untrusted content kept by the runtime, which the agent with the tools only knows by an opaque id. Stored per
 * conversation in the app's private storage (filesDir/boxes/<conversation>/), removed with the conversation, and after
 * [TTL_MS] at the latest.
 */
class BoxStore(private val context: Context) {

    @Serializable
    enum class Trust { DIRTY, INTERNAL, USER }

    @Serializable
    data class Box(
        val id: String,
        val conversationId: String,
        /** texto | correo | pagina | archivo | pantalla | informe | respuesta | captura */
        val type: String,
        /** Tool and a short description of its arguments (never box content). */
        val origin: String,
        val trust: Trust,
        /** Ids of every box this one was made from (transitively). */
        val taint: Set<String> = emptySet(),
        val size: Int,
        val createdAt: Long,
        /** Screenshots that go with the content (for the quarantined model; never sent to the main agent). */
        val images: List<String> = emptyList(),
    ) {
        /** What the main agent is told about a box: never its content. */
        fun describe(): String = "box:$id (type=$type, ${size} chars${if (images.isNotEmpty()) ", ${images.size} image(s)" else ""}, " +
            "trust=${trust.name.lowercase()}, from=$origin${if (taint.isNotEmpty()) ", derived from ${taint.size} box(es)" else ""})"
    }

    private val random = SecureRandom()
    /** By conversation and id: a copied conversation has boxes with the same ids. */
    private val index = ConcurrentHashMap<String, Box>()

    private fun key(conversationId: String, id: String) = "$conversationId/$id"

    private fun dir(conversationId: String) = File(context.filesDir, "boxes/${conversationId.filter { it.isLetterOrDigit() || it == '-' }}")

    fun put(
        conversationId: String, type: String, origin: String, content: String, trust: Trust = Trust.DIRTY,
        taint: Set<String> = emptySet(), images: List<String> = emptyList(),
    ): Box {
        purgeExpired()
        val id = "box_" + ByteArray(10).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val box = Box(id, conversationId, type, origin.take(200), trust, taint, content.length, System.currentTimeMillis(), images)
        val d = dir(conversationId).apply { mkdirs() }
        File(d, "$id.txt").writeText(content)
        File(d, "$id.json").writeText(AppJson.encodeToString(Box.serializer(), box))
        index[key(conversationId, id)] = box
        return box
    }

    fun get(conversationId: String, id: String): Box? {
        if (!SafePolicy.BOX_ID.matches(id)) return null
        index[key(conversationId, id)]?.let { return it }
        val f = File(dir(conversationId), "$id.json")
        if (!f.isFile) return null
        return runCatching { AppJson.decodeFromString(Box.serializer(), f.readText()) }.getOrNull()
            ?.takeIf { it.conversationId == conversationId }?.also { index[key(conversationId, id)] = it }
    }

    /** The content, for the runtime only (substitution at execution time, the quarantined model, the user). */
    fun content(conversationId: String, id: String): String? =
        get(conversationId, id)?.let { File(dir(conversationId), "$id.txt").takeIf(File::isFile)?.readText() }

    fun list(conversationId: String): List<Box> =
        dir(conversationId).listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { f -> runCatching { AppJson.decodeFromString(Box.serializer(), f.readText()) }.getOrNull() }
            .sortedBy { it.createdAt }

    /** Union of the boxes and everything they came from (P: taint propagation). */
    fun taintOf(conversationId: String, ids: Collection<String>): Set<String> =
        ids.flatMap { id -> listOf(id) + (get(conversationId, id)?.taint.orEmpty()) }.toSet()

    /** Gives [to], a copy of the conversation [from], the same boxes: its messages name them by id. */
    fun copyAll(from: String, to: String) {
        val boxes = list(from)
        if (boxes.isEmpty()) return
        val target = dir(to).apply { mkdirs() }
        boxes.forEach { b ->
            val content = File(dir(from), "${b.id}.txt").takeIf(File::isFile) ?: return@forEach
            content.copyTo(File(target, content.name), overwrite = true)
            File(target, "${b.id}.json").writeText(AppJson.encodeToString(Box.serializer(), b.copy(conversationId = to)))
        }
    }

    fun deleteConversation(conversationId: String) {
        index.values.removeIf { it.conversationId == conversationId }
        dir(conversationId).deleteRecursively()
    }

    private var lastPurge = 0L

    private fun purgeExpired() {
        val now = System.currentTimeMillis()
        if (now - lastPurge < 3_600_000L) return
        lastPurge = now
        File(context.filesDir, "boxes").listFiles().orEmpty().forEach { conv ->
            conv.listFiles().orEmpty().forEach { f -> if (now - f.lastModified() > TTL_MS) f.delete() }
            if (conv.listFiles().isNullOrEmpty()) conv.delete()
        }
        index.values.removeIf { now - it.createdAt > TTL_MS }
    }

    companion object {
        /** Boxes outlive a single task so the user can still open them from the chat, but not forever. */
        const val TTL_MS = 7L * 24 * 3_600_000
    }
}
