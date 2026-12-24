package com.agentr.tools.productivity

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import com.agentr.core.model.Routine
import com.agentr.core.model.RoutineKind
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolRisk
import com.agentr.tools.bool
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatTime
import com.agentr.tools.has
import com.agentr.tools.int
import com.agentr.tools.intList
import com.agentr.tools.io
import com.agentr.tools.launchActivity
import com.agentr.tools.ok
import com.agentr.tools.permissionHint
import com.agentr.tools.reqStr
import com.agentr.tools.requirePermission
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.format.TextStyle
import java.util.Calendar
import java.util.Locale
import java.util.UUID

fun productivityTools(): List<AgentTool> = listOf(
    setAlarm, setTimer, showAlarms, listCalendarEvents, createCalendarEvent,
    scheduleTask, listScheduledTasks, cancelScheduledTask,
)

private val PRODUCTIVITY = ToolCategory.PRODUCTIVITY

// ---- Date helpers -----------------------------------------------------------------------------

/** A parsed date/time; [dateOnly] when the input had no time part. */
private data class When(val dateTime: LocalDateTime, val dateOnly: Boolean)

private fun parseWhen(text: String, field: String): When {
    val s = text.trim().replace(' ', 'T')
    return try {
        when {
            s.length == 10 -> When(LocalDate.parse(s).atStartOfDay(), true)
            Regex("(Z|[+-]\\d{2}:?\\d{2})$").containsMatchIn(s) ->
                When(OffsetDateTime.parse(s).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime(), false)
            else -> When(LocalDateTime.parse(s), false)
        }
    } catch (e: DateTimeParseException) {
        fail("'$field' must be an ISO date (YYYY-MM-DD) or local date-time (YYYY-MM-DDTHH:mm), got '$text'.")
    }
}

private fun LocalDateTime.millis() = atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun parseTime(text: String): LocalTime = try {
    LocalTime.parse(text.trim().let { if (it.length == 4) "0$it" else it })
} catch (e: DateTimeParseException) {
    fail("'time' must be HH:mm (24h), got '$text'.")
}

private fun validDays(args: kotlinx.serialization.json.JsonObject): List<Int> {
    val days = args.intList("days").orEmpty()
    days.firstOrNull { it !in 1..7 }?.let { fail("Days must be ISO weekdays 1 (Monday) to 7 (Sunday), got $it.") }
    return days.distinct().sorted()
}

private fun dayNames(days: Collection<Int>) =
    days.joinToString { DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, Locale.ENGLISH) }

// ---- Alarms -----------------------------------------------------------------------------------

private val setAlarm = tool(
    name = "set_alarm",
    title = "Poner alarma",
    category = PRODUCTIVITY,
    description = "Create an alarm in the clock app at a given hour and minute, optionally repeating on weekdays (ISO 1=Monday..7=Sunday) and with a label.",
    parameters = schema {
        integer("hour", "Hour 0-23", required = true)
        integer("minute", "Minute 0-59", required = true)
        string("label", "Alarm label")
        string("days", "Repeat days as comma-separated ISO weekdays, e.g. '1,2,3,4,5'")
        boolean("vibrate", "Vibrate when ringing (default true)")
        boolean("skip_ui", "Create it without showing the clock app (default true)")
    },
    summary = { a -> "Alarma a las %02d:%02d${a.str("label")?.let { " ($it)" }.orEmpty()}".format(a.int("hour") ?: 0, a.int("minute") ?: 0) },
) { args ->
    val hour = args.int("hour")?.takeIf { it in 0..23 } ?: fail("'hour' must be 0-23.")
    val minute = args.int("minute")?.takeIf { it in 0..59 } ?: fail("'minute' must be 0-59.")
    val days = validDays(args)
    val intent = Intent(AlarmClock.ACTION_SET_ALARM)
        .putExtra(AlarmClock.EXTRA_HOUR, hour)
        .putExtra(AlarmClock.EXTRA_MINUTES, minute)
        .putExtra(AlarmClock.EXTRA_VIBRATE, args.bool("vibrate") ?: true)
        .putExtra(AlarmClock.EXTRA_SKIP_UI, args.bool("skip_ui") ?: true)
    args.str("label")?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
    // AlarmClock uses java.util.Calendar weekdays (Sunday = 1).
    if (days.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.map { it % 7 + Calendar.SUNDAY }))
    context.launchActivity(intent)
    ok("Alarm set for %02d:%02d%s.".format(hour, minute, if (days.isEmpty()) "" else " repeating on ${dayNames(days)}"))
}

private val setTimer = tool(
    name = "set_timer",
    title = "Poner temporizador",
    category = PRODUCTIVITY,
    description = "Start a countdown timer in the clock app.",
    parameters = schema {
        integer("seconds", "Duration in seconds (1-86400)", required = true)
        string("label", "Timer label")
        boolean("skip_ui", "Start it without showing the clock app (default true)")
    },
    summary = { a -> "Temporizador de ${a.int("seconds")} s" },
) { args ->
    val seconds = args.int("seconds")?.takeIf { it in 1..86_400 } ?: fail("'seconds' must be 1-86400.")
    val intent = Intent(AlarmClock.ACTION_SET_TIMER)
        .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
        .putExtra(AlarmClock.EXTRA_SKIP_UI, args.bool("skip_ui") ?: true)
    args.str("label")?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
    context.launchActivity(intent)
    ok("Timer started for ${seconds / 3600}h ${seconds % 3600 / 60}m ${seconds % 60}s.")
}

private val showAlarms = tool(
    name = "show_alarms",
    title = "Ver alarmas",
    category = PRODUCTIVITY,
    description = "Open the clock app's alarm list. Read it with the screen tools.",
    summary = { "Mostrar las alarmas" },
) {
    context.launchActivity(Intent(AlarmClock.ACTION_SHOW_ALARMS))
    ok("Opened the alarm list.")
}

// ---- Calendar ---------------------------------------------------------------------------------

private val listCalendarEvents = tool(
    name = "list_calendar_events",
    title = "Ver calendario",
    category = PRODUCTIVITY,
    description = "List calendar events in a time range (default: from now for the next 7 days), including recurring instances.",
    parameters = schema {
        string("from", "Start, ISO date or local date-time (default now)")
        string("to", "End, ISO date or local date-time (a date includes the whole day)")
        integer("days", "Days ahead from 'from' when 'to' is not given (default 7)")
        string("query", "Only events whose title contains this text")
        integer("limit", "Maximum events (default 50, max 300)")
    },
    summary = { a -> "Ver eventos${a.str("from")?.let { " desde $it" }.orEmpty()}" },
) { args ->
    requirePermission(Manifest.permission.READ_CALENDAR, "Calendar")
    val from = args.str("from")?.let { parseWhen(it, "from").dateTime } ?: LocalDateTime.now()
    val to = args.str("to")?.let { parseWhen(it, "to") }?.let { if (it.dateOnly) it.dateTime.plusDays(1) else it.dateTime }
        ?: from.plusDays((args.int("days") ?: 7).coerceIn(1, 366).toLong())
    if (!to.isAfter(from)) fail("'to' must be after 'from'.")
    val query = args.str("query")?.takeIf { it.isNotBlank() }
    val limit = (args.int("limit") ?: 50).coerceIn(1, 300)
    io {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from.millis())
            ContentUris.appendId(it, to.millis())
        }.build()
        val lines = mutableListOf<String>()
        context.contentResolver.query(
            uri,
            arrayOf(
                CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.CALENDAR_DISPLAY_NAME, CalendarContract.Instances.DESCRIPTION,
            ),
            query?.let { "${CalendarContract.Instances.TITLE} LIKE ?" }, query?.let { arrayOf("%$it%") },
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { c ->
            while (lines.size < limit && c.moveToNext()) {
                val allDay = c.getInt(4) != 0
                val time = if (allDay) {
                    // All-day instances are stored at UTC midnight.
                    java.time.Instant.ofEpochMilli(c.getLong(2)).atZone(ZoneOffset.UTC).toLocalDate().toString() + " (all day)"
                } else "${formatTime(c.getLong(2))} – ${formatTime(c.getLong(3)).substringAfter(' ')}"
                lines += buildString {
                    append("[${c.getLong(0)}] $time: ${c.getString(1).orEmpty().ifBlank { "(no title)" }}")
                    c.getString(5)?.takeIf { it.isNotBlank() }?.let { append(" @ $it") }
                    append(" — ${c.getString(6).orEmpty()}")
                    c.getString(7)?.takeIf { it.isNotBlank() }?.let { append("\n    ${it.replace('\n', ' ').ellipsize(200)}") }
                }
            }
        }
        ok(if (lines.isEmpty()) "No events between ${formatTime(from.millis())} and ${formatTime(to.millis())}." else lines.joinToString("\n"))
    }
}

/** Primary (or first) visible calendar the user can write to. */
private fun ToolContext.writableCalendar(): Pair<Long, String>? = context.contentResolver.query(
    CalendarContract.Calendars.CONTENT_URI,
    arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
    "${CalendarContract.Calendars.VISIBLE} = 1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}",
    null,
    "${CalendarContract.Calendars.IS_PRIMARY} DESC, ${CalendarContract.Calendars._ID} ASC",
)?.use { c -> if (c.moveToFirst()) c.getLong(0) to c.getString(1).orEmpty() else null }

private val createCalendarEvent = tool(
    name = "create_calendar_event",
    title = "Crear evento",
    category = PRODUCTIVITY,
    description = "Create a calendar event in the user's primary calendar. Times are local (YYYY-MM-DDTHH:mm). Without calendar permission the calendar app opens prefilled and the user must save it.",
    parameters = schema {
        string("title", "Event title", required = true)
        string("start", "Start local date-time (or date for all-day events)", required = true)
        string("end", "End local date-time (default: 1 hour after start, or the same day for all-day)")
        boolean("all_day", "All-day event")
        string("location", "Location")
        string("description", "Description / notes")
        integer("reminder_minutes", "Reminder this many minutes before the start")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Crear evento «${a.str("title")}» el ${a.str("start")}" },
) { args ->
    val title = args.reqStr("title")
    val start = parseWhen(args.reqStr("start"), "start")
    val allDay = args.bool("all_day") ?: start.dateOnly
    val end = args.str("end")?.let { parseWhen(it, "end") }
    val startTime: Long
    val endTime: Long
    if (allDay) {
        val firstDay = start.dateTime.toLocalDate()
        val lastDay = end?.dateTime?.toLocalDate() ?: firstDay
        startTime = firstDay.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        endTime = lastDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    } else {
        startTime = start.dateTime.millis()
        endTime = end?.dateTime?.millis() ?: start.dateTime.plusHours(1).millis()
    }
    if (endTime <= startTime) fail("'end' must be after 'start'.")
    val location = args.str("location")?.takeIf { it.isNotBlank() }
    val notes = args.str("description")?.takeIf { it.isNotBlank() }
    val reminder = args.int("reminder_minutes")?.coerceIn(0, 40_320)

    if (!has(Manifest.permission.WRITE_CALENDAR) || !has(Manifest.permission.READ_CALENDAR)) {
        val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startTime)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endTime)
            .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, allDay)
        location?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        notes?.let { intent.putExtra(CalendarContract.Events.DESCRIPTION, it) }
        context.launchActivity(intent)
        return@tool ok("Opened the calendar app with the event prefilled; it still has to be saved. " + permissionHint("Calendar access (READ/WRITE_CALENDAR)"))
    }
    io {
        val (calendarId, calendarName) = writableCalendar()
            ?: fail("There is no writable calendar on the phone. Ask the user to add a calendar account.")
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, startTime)
            put(CalendarContract.Events.DTEND, endTime)
            put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) "UTC" else ZoneId.systemDefault().id)
            location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            notes?.let { put(CalendarContract.Events.DESCRIPTION, it) }
            if (reminder != null) put(CalendarContract.Events.HAS_ALARM, 1)
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: fail("The calendar provider rejected the event.")
        val eventId = ContentUris.parseId(uri)
        if (reminder != null) {
            context.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, reminder)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            })
        }
        val whenText = if (allDay) "${start.dateTime.toLocalDate()} (all day)" else formatTime(startTime)
        ok("Created event [$eventId] '$title' on $whenText in calendar '$calendarName'${reminder?.let { " with a reminder $it min before" }.orEmpty()}.")
    }
}

// ---- Agent routines ---------------------------------------------------------------------------

private fun describeSchedule(r: Routine): String = when (r.kind) {
    RoutineKind.ONCE -> "once at ${r.at?.let(::formatTime) ?: "?"}"
    RoutineKind.DAILY -> "at %02d:%02d %s".format(r.minuteOfDay / 60, r.minuteOfDay % 60, if (r.days.isEmpty()) "every day" else "on ${dayNames(r.days.sorted())}")
    RoutineKind.INTERVAL -> "every ${r.intervalMinutes} min"
}

private val scheduleTask = tool(
    name = "schedule_task",
    title = "Programar tarea",
    category = PRODUCTIVITY,
    description = "Schedule a task for yourself (the agent): at the chosen time a new conversation runs 'prompt' autonomously and the user is notified of the result. Use it for reminders that need work (e.g. 'every morning summarize my unread messages'). kind=once needs time (and optional date), daily needs time (and optional days), interval needs interval_minutes ≥ 15. For a plain alarm use set_alarm instead.",
    parameters = schema {
        string("name", "Short name for the task", required = true)
        string("prompt", "Instructions you will execute when it runs, written as a user request", required = true)
        string("kind", "Schedule type", required = true, enum = listOf("once", "daily", "interval"))
        string("time", "Local time HH:mm (once, daily)")
        string("date", "Date YYYY-MM-DD for 'once' (default: the next occurrence of 'time')")
        string("days", "For daily: comma-separated ISO weekdays 1=Monday..7=Sunday; empty = every day")
        integer("interval_minutes", "For interval: minutes between runs (minimum 15)")
        boolean("notify", "Notify the user with the result (default true)")
    },
    summary = { a -> "Programar «${a.str("name")}» (${a.str("kind")})" },
) { args ->
    val id = UUID.randomUUID().toString().take(8)
    val base = Routine(
        id = id,
        name = args.reqStr("name"),
        prompt = args.reqStr("prompt"),
        notify = args.bool("notify") ?: true,
        conversationId = conversationId,
    )
    val routine = when (val kind = args.reqStr("kind")) {
        "once" -> {
            val time = parseTime(args.str("time") ?: fail("'time' is required for kind=once."))
            val date = args.str("date")?.let {
                try { LocalDate.parse(it.trim()) } catch (e: DateTimeParseException) { fail("'date' must be YYYY-MM-DD, got '$it'.") }
            }
            val now = LocalDateTime.now()
            val at = date?.atTime(time) ?: LocalDate.now().atTime(time).let { if (it.isAfter(now)) it else it.plusDays(1) }
            if (!at.isAfter(now)) fail("${at.toLocalDate()} ${time} is in the past.")
            base.copy(kind = RoutineKind.ONCE, at = at.millis(), minuteOfDay = time.hour * 60 + time.minute)
        }
        "daily" -> {
            val time = parseTime(args.str("time") ?: fail("'time' is required for kind=daily."))
            base.copy(kind = RoutineKind.DAILY, minuteOfDay = time.hour * 60 + time.minute, days = validDays(args).toSet())
        }
        "interval" -> {
            val minutes = args.int("interval_minutes") ?: fail("'interval_minutes' is required for kind=interval.")
            if (minutes < 15) fail("'interval_minutes' must be at least 15 (Android's minimum for background work).")
            base.copy(kind = RoutineKind.INTERVAL, intervalMinutes = minutes)
        }
        else -> fail("Unknown kind '$kind'; use once, daily or interval.")
    }
    graph.routineScheduler.save(routine)
    val next = graph.routineScheduler.nextRun(routine)
    ok("Scheduled task [$id] '${routine.name}' ${describeSchedule(routine)}${next?.let { "; next run ${formatTime(it)}" }.orEmpty()}.")
}

private val listScheduledTasks = tool(
    name = "list_scheduled_tasks",
    title = "Tareas programadas",
    category = PRODUCTIVITY,
    description = "List the agent's scheduled tasks (routines) with their ids, schedules, next and last runs.",
    summary = { "Ver tareas programadas" },
) {
    val routines = graph.routines.items.value
    if (routines.isEmpty()) return@tool ok("There are no scheduled tasks.")
    ok(routines.joinToString("\n") { r ->
        buildString {
            append("[${r.id}] ${r.name}: ${describeSchedule(r)}")
            if (!r.enabled) append(" (disabled)")
            graph.routineScheduler.nextRun(r)?.let { append("; next ${formatTime(it)}") }
            r.lastRunAt?.let { append("; last ${formatTime(it)}") }
            append("\n    ${r.prompt.replace('\n', ' ').ellipsize(160)}")
        }
    })
}

private val cancelScheduledTask = tool(
    name = "cancel_scheduled_task",
    title = "Cancelar tarea programada",
    category = PRODUCTIVITY,
    description = "Delete a scheduled task by its id (see list_scheduled_tasks).",
    parameters = schema { string("id", "Task id", required = true) },
    summary = { a -> "Cancelar tarea ${a.str("id")}" },
) { args ->
    val id = args.reqStr("id")
    val routine = graph.routines.get(id) ?: fail("No scheduled task with id '$id'. Use list_scheduled_tasks.")
    graph.routineScheduler.delete(id)
    ok("Cancelled scheduled task [$id] '${routine.name}'.")
}
