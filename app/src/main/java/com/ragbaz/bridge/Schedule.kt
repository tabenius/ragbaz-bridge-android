package com.ragbaz.bridge

import java.util.Calendar
import java.util.TimeZone

/** Minute-resolution wall clock schedules, evaluated in an explicit IANA timezone. */
object Schedule {
    // A restart must resolve to the same destination for this cron occurrence.
    fun occurrence(id: String, due: Long): String =
        java.util.UUID.nameUUIDFromBytes("$id:$due".toByteArray()).toString()

    private fun field(text: String, min: Int, max: Int): Set<Int> {
        val values = mutableSetOf<Int>()
        text.split(',').forEach { part ->
            val stepParts = part.split('/')
            require(stepParts.size <= 2) { "invalid cron step" }
            val step = if (stepParts.size == 2) stepParts[1].toInt() else 1
            require(step in 1..(max - min + 1)) { "invalid cron step" }
            val range = stepParts[0]
            val bounds = when {
                range == "*" -> listOf(min, max)
                '-' in range -> range.split('-').map { it.toInt() }
                else -> listOf(range.toInt(), range.toInt())
            }
            require(bounds.size == 2 && bounds[0] in min..max && bounds[1] in bounds[0]..max)
            values.addAll(bounds[0]..bounds[1] step step)
        }
        return values
    }

    fun next(expression: String, zone: String, after: Long): Long {
        require(zone in TimeZone.getAvailableIDs()) { "unknown timezone" }
        if (expression == "now") return after
        val c = Calendar.getInstance(TimeZone.getTimeZone(zone))
        c.timeInMillis = after
        if (Regex("\\d{2}:\\d{2}").matches(expression)) {
            val (h, m) = expression.split(':').map { it.toInt() }
            require(h in 0..23 && m in 0..59)
            c.set(Calendar.HOUR_OF_DAY, h); c.set(Calendar.MINUTE, m)
            c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            if (c.timeInMillis <= after) c.add(Calendar.DATE, 1)
            return c.timeInMillis
        }
        val parts = expression.trim().split(Regex("\\s+"))
        require(parts.size == 5) { "use now, HH:mm or five cron fields" }
        val mins = field(parts[0], 0, 59); val hours = field(parts[1], 0, 23)
        val days = field(parts[2], 1, 31); val months = field(parts[3], 1, 12)
        val weekdays = field(parts[4], 0, 7).map { it % 7 }.toSet()
        c.timeInMillis = (after / 60000 + 1) * 60000
        // Bounded search, including leap-day schedules. DOM/DOW use standard cron OR.
        repeat(8 * 366 * 24 * 60) {
            val dom = c.get(Calendar.DAY_OF_MONTH) in days
            val dow = c.get(Calendar.DAY_OF_WEEK) - 1 in weekdays
            val day = when {
                parts[2] == "*" -> dow
                parts[4] == "*" -> dom
                else -> dom || dow
            }
            if (c.get(Calendar.MINUTE) in mins && c.get(Calendar.HOUR_OF_DAY) in hours &&
                c.get(Calendar.MONTH) + 1 in months && day) return c.timeInMillis
            c.timeInMillis += 60000
        }
        throw IllegalArgumentException("no matching time in eight years")
    }
}
