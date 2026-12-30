package com.agentr.web

import android.content.Context
import android.net.Uri
import com.agentr.AppGraph
import com.agentr.agent.AgentManager
import com.agentr.agent.LiveRun
import com.agentr.core.AppJson
import com.agentr.core.model.ChatMessage
import com.agentr.core.model.Conversation
import com.agentr.tools.history.ConversationLinks
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.ui.components.toolDisplay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File

/**
 * The web remote's endpoints. Everything except the page itself and the connection handshake needs an approved
 * session. The page reads data with REST and gets every change pushed over one WebSocket per tab.
 *
 *  GET  /                      the web app
 *  POST /api/hello             asks to connect (creates a pending session + phone prompt) or reports the status
 *  GET  /api/conversations     list
 *  GET  /api/search?q=…        conversations that contain a text → [{id, snippet}]
 *  POST /api/conversations     new conversation → {id}
 *  GET  /api/conversations/ID  full conversation (messages, todo, run, suggestion)
 *  POST /api/conversations/ID/{send,stop,queue,unqueue,approve,answer,rename,pin,delete,draft}
 *  GET  /api/media?path=…      an image or delivered file of a conversation
 *  WS   /ws                    live events: {type:"conversations"} {type:"conversation",id} {type:"run",id,run} {type:"delta",id,text}
 */
class WebApi(private val context: Context, private val graph: AppGraph) {
    private var jobs = mutableListOf<Job>()
    private val settings = WebSettings(context, graph)
    val voice = WebVoice(context, graph)

    // ---- HTTP ----------------------------------------------------------------------------------------------

    fun handle(r: HttpRequest): HttpResponse {
        if (r.path == "/" || r.path == "/index.html") return asset("web/index.html", "text/html; charset=utf-8")
        if (r.path.startsWith("/static/")) {
            val name = r.path.removePrefix("/static/")
            if (name.contains("..")) return HttpResponse.text(404, "Not found")
            return asset("web/$name", mime(name))
        }
        if (r.path == "/api/hello" && r.method == "POST") return hello(r)
        WebRemote.approved(r) ?: return HttpResponse.json("""{"error":"not_approved"}""", 401)
        val parts = r.path.removePrefix("/api/").split('/').filter { it.isNotEmpty() }
        return when {
            parts == listOf("conversations") && r.method == "GET" -> HttpResponse.json(conversationList().toString())
            parts == listOf("search") -> HttpResponse.json(searchJson(r.query["q"].orEmpty()).toString())
            parts == listOf("conversations") && r.method == "POST" -> {
                val c = graph.conversations.create()
                HttpResponse.json(buildJsonObject { put("id", c.id) }.toString())
            }
            parts.size == 2 && parts[0] == "conversations" && r.method == "GET" -> {
                val c = graph.conversations.get(parts[1]) ?: return HttpResponse.json("""{"error":"not_found"}""", 404)
                HttpResponse.json(conversationJson(c).toString())
            }
            parts.size == 3 && parts[0] == "conversations" && r.method == "POST" -> action(parts[1], parts[2], body(r))
            parts == listOf("media") -> media(r.query["path"].orEmpty())
            parts == listOf("settings") && r.method == "GET" -> HttpResponse.json(settings.settingsJson().toString())
            parts == listOf("settings") && r.method == "POST" -> {
                val b = body(r)
                val key = b.s("key") ?: return HttpResponse.json("""{"error":"key"}""", 400)
                if (!settings.set(key, b["value"] ?: JsonNull)) return HttpResponse.json("""{"error":"unknown_setting"}""", 400)
                HttpResponse.json(settings.settingsJson().toString())
            }
            parts == listOf("memory") -> HttpResponse.json(settings.memoryJson().toString())
            parts.size == 2 && parts[0] == "memory" ->
                if (settings.memoryAction(parts[1], body(r))) HttpResponse.json(settings.memoryJson().toString()) else HttpResponse.json("""{"error":"invalid"}""", 400)
            parts == listOf("routines") -> HttpResponse.json(settings.routinesJson().toString())
            parts.size == 2 && parts[0] == "routines" -> {
                val conv = settings.routineAction(parts[1], body(r)) ?: return HttpResponse.json("""{"error":"invalid"}""", 400)
                HttpResponse.json(buildJsonObject { put("routines", settings.routinesJson()); if (conv.isNotEmpty()) put("conversationId", conv) }.toString())
            }
            parts == listOf("tools") && r.method == "GET" -> HttpResponse.json(settings.toolsJson().toString())
            parts == listOf("tools") && r.method == "POST" ->
                if (settings.toolAction(body(r))) HttpResponse.json(settings.toolsJson().toString()) else HttpResponse.json("""{"error":"invalid"}""", 400)
            parts == listOf("voice") -> HttpResponse.json(buildJsonObject {
                put("engine", voice.engine()?.label)
                put("secure", r.secure)
            }.toString())
            parts == listOf("tts") && r.method == "POST" -> {
                val text = body(r).s("text").orEmpty()
                val wav = kotlinx.coroutines.runBlocking { voice.synthesize(text) }
                    ?: return HttpResponse.json("""{"error":"tts"}""", 500)
                HttpResponse(200, "audio/wav", wav)
            }
            parts == listOf("logout") -> {
                WebRemote.sessionOf(r)?.let { WebRemote.kick(context, it.token) }
                HttpResponse.json("{}")
            }
            else -> HttpResponse.json("""{"error":"not_found"}""", 404)
        }
    }

    private fun hello(r: HttpRequest): HttpResponse {
        val existing = WebRemote.sessionOf(r)
        if (existing != null) {
            return HttpResponse.json(buildJsonObject {
                put("status", existing.status.name.lowercase())
                put("secure", r.secure)
                put("httpsPort", WebRemote.HTTPS_PORT)
            }.toString())
        }
        val s = WebRemote.newSession(context, r) ?: return HttpResponse.json("""{"status":"blocked"}""", 403)
        return HttpResponse.json(
            buildJsonObject {
                put("status", s.status.name.lowercase())
                put("secure", r.secure)
                put("httpsPort", WebRemote.HTTPS_PORT)
            }.toString(),
            headers = mapOf("Set-Cookie" to WebRemote.cookieFor(s, r.secure)),
        )
    }

    private fun body(r: HttpRequest): JsonObject =
        runCatching { AppJson.parseToJsonElement(r.text()).jsonObject }.getOrDefault(JsonObject(emptyMap()))

    private fun JsonObject.s(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.b(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun action(id: String, action: String, body: JsonObject): HttpResponse {
        graph.conversations.get(id) ?: return HttpResponse.json("""{"error":"not_found"}""", 404)
        val agent = graph.agent
        when (action) {
            "send" -> {
                val text = body.s("text").orEmpty()
                val images = (body["images"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .mapNotNull { saveUpload(it) }
                if (text.isBlank() && images.isEmpty()) return HttpResponse.json("""{"error":"empty"}""", 400)
                // A question is waiting: the text is its answer.
                if (images.isEmpty() && agent.answerQuestion(id, text)) return ok()
                if (agent.isRunning(id)) {
                    agent.queue(id, text)
                    return HttpResponse.json("""{"queued":true}""")
                }
                graph.conversations.setInputDraft(id, "")
                agent.send(id, text, images)
            }
            "stop" -> agent.stopOrSendQueued(id)
            "queue" -> agent.queue(id, body.s("text").orEmpty())
            "unqueue" -> return HttpResponse.json(buildJsonObject { put("text", agent.unqueue(id)) }.toString())
            "approve" -> agent.respondApproval(id, body.b("approved") == true, body.b("always") == true)
            "answer" -> agent.answerQuestion(id, body.s("answer").orEmpty())
            // The value goes to the encrypted store; no value = the user declines, empty = delete the saved one.
            "secret" -> agent.answerSecret(id, body.s("value"))
            "rename" -> body.s("title")?.takeIf { it.isNotBlank() }?.let { graph.conversations.rename(id, it.trim()) }
            "pin" -> graph.conversations.setPinned(id, body.b("pinned") == true)
            "delete" -> {
                agent.stop(id)
                graph.conversations.delete(id)
            }
            "draft" -> graph.conversations.setInputDraft(id, body.s("text").orEmpty())
            "regenerate" -> agent.regenerate(id)
            else -> return HttpResponse.json("""{"error":"unknown_action"}""", 404)
        }
        return ok()
    }

    private fun ok() = HttpResponse.json("""{"ok":true}""")

    /** A data: URL image from the browser, saved like an attached image. */
    private fun saveUpload(dataUrl: String): Uri? = runCatching {
        val comma = dataUrl.indexOf(',')
        val bytes = android.util.Base64.decode(dataUrl.substring(comma + 1), android.util.Base64.DEFAULT)
        val dir = File(context.cacheDir, "web-uploads").apply { mkdirs() }
        val f = File(dir, "${System.currentTimeMillis()}-${(Math.random() * 1e6).toInt()}.img")
        f.writeBytes(bytes)
        Uri.fromFile(f)
    }.getOrNull()

    /** Only files inside the app's own storage that a conversation references. */
    private fun media(path: String): HttpResponse {
        val f = File(path)
        val inside = f.canonicalPath.startsWith(context.filesDir.canonicalPath) || f.canonicalPath.startsWith(context.cacheDir.canonicalPath)
        if (!inside || !f.isFile) return HttpResponse.text(404, "Not found")
        val referenced = graph.conversations.conversations.value.any { c ->
            c.messages.any { m ->
                m.parts.any { p ->
                    (p is Part.Image && p.path == path) || (p is Part.ToolResult && (path in p.images || path in p.files))
                }
            }
        }
        if (!referenced) return HttpResponse.text(404, "Not found")
        return HttpResponse(200, mime(f.name), f.readBytes(), mapOf("Content-Disposition" to "inline; filename=\"${f.name.replace("\"", "")}\""))
    }

    private fun asset(name: String, type: String): HttpResponse = runCatching {
        HttpResponse(200, type, context.assets.open(name).use { it.readBytes() })
    }.getOrElse { HttpResponse.text(404, "Not found") }

    private fun mime(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html; charset=utf-8"
        "js" -> "application/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "pdf" -> "application/pdf"
        "txt", "md", "log" -> "text/plain; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        else -> "application/octet-stream"
    }

    // ---- JSON views --------------------------------------------------------------------------------------------

    private fun conversationList(): JsonArray {
        val runs = graph.agent.runs.value
        return buildJsonArray {
            graph.conversations.conversations.value.forEach { c ->
                add(buildJsonObject {
                    put("id", c.id)
                    put("title", c.title)
                    put("pinned", c.pinned)
                    put("safeMode", c.safeMode)
                    put("tainted", c.tainted && c.safeMode)
                    put("updatedAt", c.updatedAt)
                    put("running", runs.containsKey(c.id))
                    put("preview", preview(c))
                    put("routine", c.routineId != null)
                })
            }
        }
    }

    private fun searchJson(query: String): JsonArray = buildJsonArray {
        com.agentr.core.ConversationSearch.search(graph.conversations.conversations.value, query).forEach { h ->
            add(buildJsonObject {
                put("id", h.conversation.id)
                put("snippet", h.snippet?.let { (if (h.fromUser) "Tú: " else "") + it } ?: h.folder?.let { "Carpeta: $it" }.orEmpty())
            })
        }
    }

    private fun preview(c: Conversation): String {
        val last = c.messages.lastOrNull { (it.role == Role.USER || it.role == Role.ASSISTANT) && it.text.isNotBlank() } ?: return ""
        return (if (last.role == Role.USER) "Tú: " else "") + com.agentr.agent.SideChats.visibleText(last).replace(Regex("\\s+"), " ").take(160)
    }

    fun conversationJson(c: Conversation): JsonObject = buildJsonObject {
        put("id", c.id)
        put("title", c.title)
        put("pinned", c.pinned)
        put("draft", c.inputDraft)
        put("tainted", c.tainted && c.safeMode)
        put("safeMode", c.safeMode)
        put("workingDirectory", c.workingDirectory)
        putJsonArray("todo") {
            c.todo.forEach { t -> add(buildJsonObject { put("text", t.text); put("status", t.status.name.lowercase()) }) }
        }
        put("messages", messagesJson(c.messages) { text ->
            // Safe mode: the boxes' values for the user's eyes, between the untrusted markers (the page colours them).
            com.agentr.safety.SafePolicy.renderSlots(text, marked = true, escapeMarkdown = false) { id -> graph.safety.boxes.content(c.id, id) }
        })
        put("run", graph.agent.runs.value[c.id]?.let(::runJson) ?: JsonNull)
        put("queued", graph.agent.pending.value[c.id])
        val suggestion = graph.suggestions.byConversation.value[c.id]
        put("suggestion", suggestion?.takeIf { it.afterMessageId == c.messages.lastOrNull()?.id }?.text)
    }

    /** Messages with tool calls paired with their results, ready to show. */
    private fun messagesJson(messages: List<ChatMessage>, slots: (String) -> String = { it }): JsonArray {
        val results = messages.flatMap { m -> m.parts.filterIsInstance<Part.ToolResult>() }.associateBy { it.callId }
        return buildJsonArray {
            messages.forEach { m ->
                if (m.role == Role.TOOL) return@forEach
                add(buildJsonObject {
                    put("id", m.id)
                    put("role", m.role.name.lowercase())
                    put("createdAt", m.createdAt)
                    m.model?.let { put("model", it) }
                    m.error?.let { put("error", it) }
                    putJsonArray("parts") {
                        m.parts.forEach { p ->
                            when (p) {
                                is Part.Text -> add(buildJsonObject {
                                    put("type", "text"); put("text", if (m.role == Role.ASSISTANT) slots(p.text) else if (m.sideChatId != null) "↪ " + com.agentr.agent.SideChats.DELIVERED else p.text)
                                })
                                is Part.Image -> add(buildJsonObject { put("type", "image"); put("path", p.path) })
                                is Part.Reasoning -> if (p.summary.isNotBlank()) add(buildJsonObject { put("type", "reasoning"); put("text", p.summary) })
                                is Part.ToolCall -> add(toolJson(p, results[p.id]))
                                is Part.Summary -> add(buildJsonObject { put("type", "summary"); put("text", p.text); put("count", p.compactedMessages) })
                                is Part.ToolResult -> Unit
                            }
                        }
                    }
                })
            }
        }
    }

    private fun toolJson(call: Part.ToolCall, result: Part.ToolResult?): JsonObject = buildJsonObject {
        val display = toolDisplay(graph, call.name, call.arguments)
        put("type", "tool")
        put("id", call.id)
        put("name", call.name)
        put("title", display.title)
        put("summary", display.summary)
        put("category", display.category?.title)
        put("arguments", call.arguments.take(20_000))
        if (result != null) {
            putJsonObject("result") {
                put("content", result.content.take(50_000))
                put("status", result.status.name.lowercase())
                put("isError", result.isError)
                put("durationMs", result.durationMs)
                putJsonArray("images") { result.images.forEach { add(JsonPrimitive(it)) } }
                putJsonArray("files") { result.files.forEach { add(JsonPrimitive(it)) } }
                result.shown?.let { s -> putJsonObject("shown") { put("title", s.title); put("text", s.text) } }
                if (call.name == "read_box" && !result.isError) put("dirty", true)
                val links = ConversationLinks.shown(call, result).ifEmpty { ConversationLinks.of(call, result) }
                if (links.isNotEmpty()) {
                    put("cardsOnly", ConversationLinks.replaceText(call.name))
                    putJsonArray("conversations") {
                        links.forEach { l ->
                            val c = graph.conversations.get(l.id) ?: return@forEach
                            add(buildJsonObject { put("id", c.id); put("title", c.title); put("updatedAt", c.updatedAt); put("detail", l.detail) })
                        }
                    }
                }
            }
        }
    }

    private fun runJson(r: LiveRun): JsonObject = buildJsonObject {
        put("phase", r.phase.name.lowercase())
        put("status", r.status)
        put("step", r.step)
        put("draftText", r.draftText)
        put("draftReasoning", r.draftReasoning)
        put("activeTool", r.activeTool)
        put("startedAt", r.startedAt)
        r.pendingApproval?.let { a ->
            putJsonObject("approval") {
                put("tool", a.toolTitle)
                put("summary", a.summary)
                // Safe mode: the real content and where it comes from, not the arguments (which may hold box ids).
                put("arguments", a.safe?.let { s ->
                    listOfNotNull(s.destination.takeIf { it.isNotBlank() }?.let { "Destino: $it" }, s.content, "Origen: ${s.provenance}", s.warnings.joinToString("\n").ifBlank { null })
                        .joinToString("\n\n")
                } ?: a.argumentsJson.take(5_000))
                put("safe", a.safe != null)
                put("dirty", a.safe?.dirtyContent == true)
            }
        }
        r.pendingSecret?.let { s ->
            putJsonObject("secret") { put("id", s.id); put("name", s.name); put("purpose", s.purpose); put("exists", s.exists) }
        }
        r.pendingQuestion?.let { q ->
            putJsonObject("question") {
                put("question", q.question)
                putJsonArray("options") { q.options.forEach { add(JsonPrimitive(it)) } }
                put("allowOther", q.allowOther)
            }
        }
    }

    // ---- Live events -------------------------------------------------------------------------------------------

    fun upgrade(r: HttpRequest): WebSocketHandler? {
        if (r.path == "/ws/voice") {
            val s = WebRemote.approved(r) ?: return null
            val inner = voice.listener(continuous = r.query["continuous"] == "1")
            // A voice socket also counts as "connected" for the auto shut-off.
            return object : WebSocketHandler by inner {
                override fun onOpen(ws: WebSocketConnection) { s.voiceSockets += ws; inner.onOpen(ws) }
                override fun onClose(ws: WebSocketConnection) { s.voiceSockets -= ws; inner.onClose(ws) }
            }
        }
        if (r.path != "/ws") return null
        val session = WebRemote.approved(r) ?: return null
        return object : WebSocketHandler {
            override fun onOpen(ws: WebSocketConnection) { session.sockets += ws }
            override fun onText(ws: WebSocketConnection, text: String) {
                if (text == "ping") ws.send("""{"type":"pong"}""")
            }
            override fun onClose(ws: WebSocketConnection) { session.sockets -= ws }
        }
    }

    private fun broadcast(json: JsonElement) {
        val text = json.toString()
        WebRemote.sockets().forEach { it.send(text) }
    }

    fun startEvents() {
        val scope = graph.scope
        // The list and each conversation: a light "changed" notice; the page fetches what it shows.
        jobs += scope.launch {
            graph.conversations.conversations
                .map { list -> list.associate { it.id to it.hashCode() } }
                .distinctUntilChanged()
                .debounce(150)
                .collect { now -> broadcast(buildJsonObject { put("type", "conversations") }); last.keys.retainAll(now.keys); now.forEach { (id, h) -> if (last.put(id, h) != h) broadcast(buildJsonObject { put("type", "conversation"); put("id", id) }) } }
        }
        // Live runs: status, phase, approvals and questions (the draft text goes as deltas below).
        jobs += scope.launch {
            graph.agent.runs
                .map { runs -> runs.mapValues { (_, r) -> r.copy(draftText = "", draftReasoning = "") } }
                .distinctUntilChanged()
                .collect { runs ->
                    val ids = runs.keys + lastRuns
                    ids.forEach { id ->
                        val r = graph.agent.runs.value[id]
                        broadcast(buildJsonObject { put("type", "run"); put("id", id); put("run", r?.let(::runJson) ?: JsonNull) })
                    }
                    lastRuns.clear(); lastRuns.addAll(runs.keys)
                    broadcast(buildJsonObject { put("type", "conversations") })
                }
        }
        // The model's text as it arrives.
        jobs += scope.launch {
            graph.agent.replyEvents.collect { ev ->
                if (ev is AgentManager.ReplyEvent.Text) {
                    broadcast(buildJsonObject { put("type", "delta"); put("id", ev.conversationId); put("text", ev.text) })
                }
            }
        }
        // Suggested replies.
        jobs += scope.launch {
            graph.suggestions.byConversation.collect { map ->
                map.forEach { (id, s) -> broadcast(buildJsonObject { put("type", "suggestion"); put("id", id); put("text", s.text) }) }
            }
        }
        // Queued messages.
        jobs += scope.launch {
            graph.agent.pending.collect { map ->
                broadcast(buildJsonObject {
                    put("type", "queued")
                    putJsonObject("queued") { map.forEach { (id, t) -> put(id, t) } }
                })
            }
        }
    }

    private val last = HashMap<String, Int>()
    private val lastRuns = HashSet<String>()

    fun stopEvents() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        voice.shutdown()
    }
}
