package com.agentr.tools.interaction

import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.int
import com.agentr.tools.ok
import com.agentr.tools.schema
import com.agentr.tools.strList
import com.agentr.tools.tool
import com.agentr.voice.ConversationMode
import com.agentr.voice.TalkHold

const val LET_USER_TALK = "let_user_talk"
const val HANG_UP = "hang_up"

/** Offered to the model only during the conversation mode (ToolRegistry.enabled). */
val VOICE_ONLY_TOOLS = setOf(LET_USER_TALK, HANG_UP)

private const val MAX_PHRASES = 20
private const val DEFAULT_TIMEOUT_S = 60

val hangUp: AgentTool = tool(
    name = HANG_UP,
    title = "Colgar",
    category = ToolCategory.INTERACTION,
    description = "End the voice conversation, like hanging up a call. Use it only when the user asks for it. It hangs up when your turn " +
        "ends and your answer has been read aloud, so finish everything else first.",
    summary = { "Terminar la conversación por voz" },
) {
    if (!ConversationMode.endAfterTurn(conversationId)) fail("The voice conversation mode is not on in this conversation.")
    ok("The conversation will end when this turn does, unless the user says something else first. Close with one short sentence.")
}

val letUserTalk: AgentTool = tool(
    name = LET_USER_TALK,
    title = "Dejar hablar",
    category = ToolCategory.INTERACTION,
    description = "Voice conversation only: let the user talk with pauses. Normally a pause of a second or two sends what they said; " +
        "after this call everything they say is kept as ONE message until it ends in one of 'phrases' and they stop talking, or until " +
        "'timeout_seconds' pass without a new word. A phrase in the middle of the message does not count. Use it when the user asks for it " +
        "(\"deja que hable y te aviso cuando termine\", \"no me contestes hasta que te diga que continúes\"). It applies to their next message " +
        "only; with every_message=true (they asked for it always, or until they say otherwise) it stays on for all of them, so do not call it " +
        "again each turn. off=true goes back to normal. After calling it, just confirm in one short sentence and end your turn.",
    parameters = schema {
        stringArray(
            "phrases",
            "What the user will say to finish: the words they told you plus the natural variations they may use, in their language " +
                "(e.g. \"continúa\", \"puedes continuar\", \"ya puedes seguir\", \"ya he terminado\"). Avoid single words that often end a sentence. Not needed with off",
        )
        integer("timeout_seconds", "Silence after which the message is sent anyway, ${TalkHold.MIN_TIMEOUT_S}-${TalkHold.MAX_TIMEOUT_S} (default $DEFAULT_TIMEOUT_S)")
        boolean("every_message", "Keep it on for every message, not just the next one (default false)")
        boolean("off", "Turn it off (default false)")
    },
    summary = { a ->
        if (a.bool("off") == true) "Volver a las pausas normales"
        else "Esperar a «${a.strList("phrases")?.firstOrNull().orEmpty().ellipsize(40)}»" + if (a.bool("every_message") == true) " en cada mensaje" else ""
    },
) { args ->
    val off = args.bool("off") == true
    val hold = if (off) null else {
        val phrases = args.strList("phrases").orEmpty().map { it.trim() }.filter { TalkHold.words(it).isNotEmpty() }.distinct()
        if (phrases.isEmpty()) fail("Give in 'phrases' at least one thing the user will say to finish.")
        if (phrases.size > MAX_PHRASES) fail("At most $MAX_PHRASES phrases.")
        val timeout = (args.int("timeout_seconds") ?: DEFAULT_TIMEOUT_S).coerceIn(TalkHold.MIN_TIMEOUT_S, TalkHold.MAX_TIMEOUT_S)
        TalkHold(phrases, timeout * 1_000L, args.bool("every_message") == true)
    }
    if (!ConversationMode.setHold(conversationId, hold)) fail("The voice conversation mode is not on in this conversation.")
    ok(
        if (hold == null) "Off: a pause sends the user's message again."
        else "On for ${if (hold.everyMessage) "every message, until you turn it off or the voice conversation ends" else "the user's next message"}: " +
            "it is sent when it ends in one of the phrases, or after ${hold.timeoutMs / 1_000} s without a new word.",
    )
}
