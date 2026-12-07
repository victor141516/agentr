package com.agentr.ui.components

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val Spanish: Locale = Locale.forLanguageTag("es")
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Spanish)
private val weekdayFormat = DateTimeFormatter.ofPattern("EEEE", Spanish)
private val dayMonthFormat = DateTimeFormatter.ofPattern("d MMM", Spanish)
private val fullDateFormat = DateTimeFormatter.ofPattern("d MMM yyyy", Spanish)
private val dateTimeFormat = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Spanish)

/** Compact Spanish relative time: "ahora", "hace 5 min", "14:32", "ayer", "lunes", "3 mar", "3 mar 2025". */
fun relativeTime(epochMillis: Long, now: Long = System.currentTimeMillis()): String {
    val diff = now - epochMillis
    if (diff in 0 until 60_000) return "ahora"
    if (diff in 60_000 until 3_600_000) return "hace ${diff / 60_000} min"
    val zone = ZoneId.systemDefault()
    val time = Instant.ofEpochMilli(epochMillis).atZone(zone)
    val today = LocalDate.now(zone)
    val days = ChronoUnit.DAYS.between(time.toLocalDate(), today)
    return when {
        days == 0L -> time.format(timeFormat)
        days == 1L -> "ayer"
        days in 2..6 -> time.format(weekdayFormat)
        time.year == today.year -> time.format(dayMonthFormat)
        else -> time.format(fullDateFormat)
    }
}

fun formatDateTime(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(dateTimeFormat)

/** "12 s", "3:05", "1:02:09". */
fun formatElapsed(millis: Long): String {
    val total = (millis / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return when {
        h > 0 -> "%d:%02d:%02d".format(h, m, s)
        m > 0 -> "%d:%02d".format(m, s)
        else -> "$s s"
    }
}

/** Token counts in a compact Spanish format: 950, 12,3 k, 1,2 M. */
fun formatTokens(count: Long): String = when {
    count < 1_000 -> "$count"
    count < 1_000_000 -> String.format(Spanish, "%.1f k", count / 1_000.0)
    else -> String.format(Spanish, "%.1f M", count / 1_000_000.0)
}
