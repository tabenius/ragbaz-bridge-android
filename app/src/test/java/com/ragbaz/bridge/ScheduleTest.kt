package com.ragbaz.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.Instant

class ScheduleTest {
    private fun time(text: String) = Instant.parse(text).toEpochMilli()
    @Test fun nowIsImmediate() { assertEquals(123L, Schedule.next("now", "UTC", 123)) }
    @Test fun wallClockUsesPhoneZone() {
        assertEquals(time("2026-10-20T17:50:00Z"), Schedule.next("19:50", "Europe/Stockholm", time("2026-10-20T10:00:00Z")))
    }
    @Test fun passedWallClockMovesToTomorrow() {
        assertEquals(time("2026-10-21T17:50:00Z"), Schedule.next("19:50", "Europe/Stockholm", time("2026-10-20T18:00:00Z")))
    }
    @Test fun cronRangesListsAndSteps() {
        assertEquals(time("2026-10-20T12:15:00Z"), Schedule.next("*/15 9-17 * * 1-5", "UTC", time("2026-10-20T12:01:00Z")))
        assertEquals(time("2026-10-20T13:05:00Z"), Schedule.next("5,35 13 * * *", "UTC", time("2026-10-20T12:01:00Z")))
    }
    @Test fun cronDayOfMonthAndWeekAreOr() {
        assertEquals(time("2026-10-21T00:00:00Z"), Schedule.next("0 0 1 * 3", "UTC", time("2026-10-20T12:01:00Z")))
    }
    @Test fun occurrenceIsStableAcrossRetriesAndDistinctAcrossSchedulesAndMinutes() {
        val id = Schedule.occurrence("daily", 60000L)
        assertEquals(id, Schedule.occurrence("daily", 60000L))
        assertNotEquals(id, Schedule.occurrence("daily", 120000L))
        assertNotEquals(id, Schedule.occurrence("another", 60000L))
    }
    @Test fun cronSkipsSpringGapAndRepeatsFallHour() {
        val zone = "Europe/Stockholm"
        assertEquals(time("2026-03-30T00:30:00Z"),
            Schedule.next("30 2 * * *", zone, time("2026-03-28T02:00:00Z")))
        assertEquals(time("2026-10-25T01:30:00Z"),
            Schedule.next("30 2 * * *", zone, time("2026-10-25T00:30:00Z")))
    }
    @Test fun leapDay() {
        assertEquals(time("2028-02-29T00:00:00Z"), Schedule.next("0 0 29 2 *", "UTC", time("2026-10-20T12:01:00Z")))
    }
    @Test(expected = IllegalArgumentException::class) fun invalidZone() { Schedule.next("now", "invalid", 0) }
    @Test(expected = IllegalArgumentException::class) fun invalidClock() { Schedule.next("24:50", "UTC", 0) }
    @Test(expected = IllegalArgumentException::class) fun invalidCron() { Schedule.next("*/0 * * * *", "UTC", 0) }
    @Test(expected = IllegalArgumentException::class) fun invalidField() { Schedule.next("60 * * * *", "UTC", 0) }
}
