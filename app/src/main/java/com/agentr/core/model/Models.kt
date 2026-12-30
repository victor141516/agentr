package com.agentr.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Conversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pinned: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    /** Totals of the tokens consumed by this conversation. */
    val usage: Usage = Usage(),
    /** Set when the conversation was started by a routine. */
    val routineId: String? = null,
    /** Input tokens of the last request (reported by the API, or estimated right after a compaction). */
    val contextTokens: Long = 0,
    /**
     * Cheap compaction: tool results in messages before this one are sent to the model as one-line
     * stubs. Null = nothing trimmed. The UI always shows the full content.
     */
    val trimBeforeId: String? = null,
    /** Project folder the user approved for this conversation: its AGENTS.md and skills are part of the context. */
    val workingDirectory: String? = null,
    /** Unsent text in the chat's message box, kept across leaving the chat and restarting the app. */
    val inputDraft: String = "",
    /** The agent's task list for the current work (todo_write); empty = no list. */
    val todo: List<TodoItem> = emptyList(),
    /**
     * Safe mode: the agent itself read untrusted content (accepted by the user). From then on every action of this
     * conversation is confirmed. Reading into boxes does not taint; only content that reaches the agent does.
     */
    val tainted: Boolean = false,
    /**
     * Safe mode, fixed when the conversation is created (from the setting then) and never changed: turning the switch
     * on or off only affects new conversations.
     */
    val safeMode: Boolean = false,
    /** Conversations the user had in parallel with a copy of the agent ("BTW"); its agent only reads the delivered ones. */
    val sideChats: List<SideChat> = emptyList(),
)

/** A side conversation: see com.agentr.agent.SideChats. */
@Serializable
data class SideChat(
    val id: String,
    /** Last message of the main conversation when it started: what comes later is unknown to it. */
    val afterMessageId: String,
    val createdAt: Long,
    val messages: List<ChatMessage> = emptyList(),
    /** Its last message the main agent has been given; null = never delivered. */
    val deliveredUpTo: String? = null,
)

@Serializable
enum class TodoStatus {
    @SerialName("pending") PENDING,
    @SerialName("in_progress") IN_PROGRESS,
    @SerialName("done") DONE,
}

@Serializable
data class TodoItem(val text: String, val status: TodoStatus = TodoStatus.PENDING)

/** SUMMARY messages mark a compaction point: requests replace everything before them with the summary. */
@Serializable
enum class Role { USER, ASSISTANT, TOOL, SUMMARY }

@Serializable
data class ChatMessage(
    val id: String,
    val role: Role,
    val parts: List<Part>,
    val createdAt: Long,
    /** Model that produced an assistant message. */
    val model: String? = null,
    /** Error shown under an assistant message when the turn failed. */
    val error: String? = null,
    val usage: Usage? = null,
    /** This user message hands a side conversation to the agent: the chat shows a reference to it, not its text. */
    val sideChatId: String? = null,
) {
    val text: String get() = parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
}

@Serializable
data class Usage(val inputTokens: Long = 0, val outputTokens: Long = 0, val cachedTokens: Long = 0) {
    operator fun plus(o: Usage) = Usage(inputTokens + o.inputTokens, outputTokens + o.outputTokens, cachedTokens + o.cachedTokens)
}

@Serializable
sealed interface Part {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : Part

    /** Image stored inside the app's files dir (absolute path). */
    @Serializable
    @SerialName("image")
    data class Image(val path: String, val mime: String = "image/jpeg") : Part

    /**
     * Model reasoning. [summary] is human readable; [data] is the raw provider item
     * (OpenAI reasoning item / Anthropic thinking block) replayed verbatim to the same provider.
     */
    @Serializable
    @SerialName("reasoning")
    data class Reasoning(val summary: String, val provider: String, val data: String? = null) : Part

    @Serializable
    @SerialName("tool_call")
    data class ToolCall(
        val id: String,
        val name: String,
        /** JSON object text. */
        val arguments: String,
    ) : Part

    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val callId: String,
        val name: String,
        val content: String,
        /** Absolute paths of images produced by the tool (screenshots). */
        val images: List<String> = emptyList(),
        val isError: Boolean = false,
        val status: ToolStatus = ToolStatus.DONE,
        val durationMs: Long = 0,
        /** Files delivered to the user (copies inside the app's files dir), shown as tappable cards in the chat. */
        val files: List<String> = emptyList(),
        /** Safe mode: text for the user only (never part of what the model sees). */
        val shown: com.agentr.safety.ShownBox? = null,
    ) : Part

    /**
     * Compacted context of every message before it. [text] is a readable summary; [native] is a
     * provider compaction item (Codex `compaction` with encrypted content) usable only by that API.
     */
    @Serializable
    @SerialName("summary")
    data class Summary(
        val text: String,
        /** Visible messages (user/assistant) covered by this summary. */
        val compactedMessages: Int,
        val native: String? = null,
    ) : Part
}

@Serializable
enum class ToolStatus { DONE, ERROR, DENIED, CANCELLED }

@Serializable
data class MemoryEntry(val id: String, val text: String, val createdAt: Long)

@Serializable
data class Routine(
    val id: String,
    val name: String,
    val prompt: String,
    /** Minutes after midnight (local time) for DAILY/WEEKLY schedules. */
    val minuteOfDay: Int = 9 * 60,
    /** ISO days 1=Monday..7=Sunday; empty = every day. */
    val days: Set<Int> = emptySet(),
    /** Epoch millis for ONCE schedules. */
    val at: Long? = null,
    /** Interval for INTERVAL schedules. */
    val intervalMinutes: Int? = null,
    val kind: RoutineKind = RoutineKind.DAILY,
    val enabled: Boolean = true,
    val lastRunAt: Long? = null,
    val lastConversationId: String? = null,
    /** Conversation whose agent scheduled it (schedule_task); null when the user created it in the settings. */
    val conversationId: String? = null,
    /** Post a notification with the final answer. */
    val notify: Boolean = true,
)

@Serializable
enum class RoutineKind { ONCE, DAILY, INTERVAL }
