package com.agentr.agent

import com.agentr.core.model.Conversation
import com.agentr.core.model.Routine
import com.agentr.core.model.RoutineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRoutinesTest {
    private fun conversation(id: String, routineId: String? = null) = Conversation(id, id, 0, 0, routineId = routineId)
    private fun routine(id: String, from: String? = null, last: String? = null) =
        Routine(id, id, "do it", conversationId = from, lastConversationId = last)

    @Test fun tasksOfAConversation() {
        val all = listOf(routine("a", from = "c1"), routine("b", from = "c2"), routine("c"))
        assertEquals(listOf("a"), ConversationRoutines.of(conversation("c1"), all).map { it.id })
        // The conversation a run opened shows the task it came from.
        assertEquals(listOf("c"), ConversationRoutines.of(conversation("run", routineId = "c"), all).map { it.id })
        assertTrue(ConversationRoutines.of(conversation("other"), all).isEmpty())
    }

    @Test fun onlyConversationsWithSomethingWaiting() {
        val done = routine("done", from = "c1", last = "run1")
        val daily = routine("daily", from = "c2", last = "run2")
        assertEquals(setOf("c2", "run2"), ConversationRoutines.waiting(listOf(done, daily)) { if (it.id == "daily") 1L else null })
        // One finished and one waiting in the same conversation: it still has something waiting.
        val another = routine("another", from = "c1")
        assertEquals(setOf("c1"), ConversationRoutines.waiting(listOf(done, another)) { if (it.id == "another") 1L else null })
    }

    @Test fun finishedOnce() {
        val once = routine("x").copy(kind = RoutineKind.ONCE, at = 100)
        assertFalse(ConversationRoutines.finished(once))
        assertFalse(ConversationRoutines.finished(once.copy(lastRunAt = 50)))
        assertTrue(ConversationRoutines.finished(once.copy(lastRunAt = 101)))
        assertFalse(ConversationRoutines.finished(routine("d").copy(lastRunAt = 101)))
    }
}
