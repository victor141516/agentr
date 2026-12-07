package com.agentr.agent

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.agentr.AppGraph
import com.agentr.core.model.Role
import com.agentr.core.model.Routine
import com.agentr.core.model.RoutineKind
import com.agentr.graph
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

class RoutineScheduler(private val graph: AppGraph) {
    private val work get() = WorkManager.getInstance(graph.app)

    /** Saves the routine and (re)schedules it. */
    fun save(routine: Routine) {
        graph.routines.upsert(routine)
        schedule(routine)
    }

    fun delete(id: String) {
        graph.routines.remove(id)
        work.cancelUniqueWork(workName(id))
    }

    /** Runs the routine immediately in a new conversation; returns its id. */
    fun runNow(id: String): String {
        val routine = graph.routines.get(id) ?: error("Rutina no encontrada")
        val conversationId = graph.agent.startRoutine(routine)
        graph.routines.upsert(routine.copy(lastRunAt = System.currentTimeMillis(), lastConversationId = conversationId))
        return conversationId
    }

    /** Next trigger time in epoch millis, or null when disabled/finished. */
    fun nextRun(routine: Routine): Long? {
        if (!routine.enabled) return null
        val now = System.currentTimeMillis()
        return when (routine.kind) {
            RoutineKind.ONCE -> routine.at?.takeIf { it > now }
            RoutineKind.INTERVAL -> {
                val interval = (routine.intervalMinutes ?: return null).coerceAtLeast(15) * 60_000L
                maxOf((routine.lastRunAt ?: now) + interval, now + 60_000)
            }
            RoutineKind.DAILY -> {
                val zone = ZoneId.systemDefault()
                val time = LocalTime.of(routine.minuteOfDay / 60 % 24, routine.minuteOfDay % 60)
                val today = LocalDate.now(zone)
                (0..7).asSequence()
                    .map { ZonedDateTime.of(today.plusDays(it.toLong()), time, zone) }
                    .firstOrNull { it.toInstant().toEpochMilli() > now && (routine.days.isEmpty() || it.dayOfWeek.value in routine.days) }
                    ?.toInstant()?.toEpochMilli()
            }
        }
    }

    fun schedule(routine: Routine) {
        val next = nextRun(routine)
        if (next == null) {
            work.cancelUniqueWork(workName(routine.id))
            return
        }
        val request = OneTimeWorkRequestBuilder<RoutineWorker>()
            .setInitialDelay((next - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_ID to routine.id))
            .addTag(TAG)
            .build()
        work.enqueueUniqueWork(workName(routine.id), ExistingWorkPolicy.REPLACE, request)
    }

    /** Re-applies every schedule (app start), so edits to the scheduling logic take effect. */
    fun rescheduleAll() = graph.routines.items.value.forEach(::schedule)

    companion object {
        const val KEY_ID = "routine_id"
        private const val TAG = "routine"
        fun workName(id: String) = "routine-$id"
    }
}

class RoutineWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        val id = inputData.getString(RoutineScheduler.KEY_ID) ?: return Result.success()
        val routine = graph.routines.get(id) ?: return Result.success()
        if (!routine.enabled) return Result.success()

        val conversationId = graph.routineScheduler.runNow(id)
        val finished = withTimeoutOrNull(9 * 60_000L) { graph.agent.awaitIdle(conversationId) } != null
        if (!finished) graph.agent.stop(conversationId)

        val updated = graph.routines.get(id)?.let { r -> if (r.kind == RoutineKind.ONCE) r.copy(enabled = false) else r }
        if (updated != null) {
            graph.routines.upsert(updated)
            graph.routineScheduler.schedule(updated)
        }
        if (routine.notify) {
            val last = graph.conversations.get(conversationId)?.messages?.lastOrNull { it.role == Role.ASSISTANT }
            val text = last?.text?.ifBlank { null } ?: last?.error?.let { "Error: $it" } ?: "Rutina completada"
            Notifications.result(applicationContext, conversationId, routine.name, text)
        }
        return Result.success()
    }
}
