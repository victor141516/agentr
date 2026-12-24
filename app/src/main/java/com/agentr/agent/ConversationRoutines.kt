package com.agentr.agent

import com.agentr.core.model.Conversation
import com.agentr.core.model.Routine
import com.agentr.core.model.RoutineKind

/** Which scheduled tasks belong to a conversation. */
object ConversationRoutines {
    /** Tasks scheduled from [c], plus the one whose run opened it. */
    fun of(c: Conversation, routines: List<Routine>): List<Routine> =
        routines.filter { it.conversationId == c.id || it.id == c.routineId }

    /**
     * Ids of the conversations with a task still waiting to run: where it was scheduled and, for a repeating one, its
     * latest run (not every past run). [nextRun] is null for a task that will not run again.
     */
    fun waiting(routines: List<Routine>, nextRun: (Routine) -> Long?): Set<String> =
        routines.filter { nextRun(it) != null }.flatMap { listOfNotNull(it.conversationId, it.lastConversationId) }.toSet()

    /** A one-time task that already ran at its time (running it by hand before that does not count). */
    fun finished(r: Routine): Boolean {
        val at = r.at ?: return false
        return r.kind == RoutineKind.ONCE && (r.lastRunAt ?: 0) >= at
    }
}
