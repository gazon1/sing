package com.singularity.todo.core.platform

import com.singularity.todo.test.fakes.FakeClock
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * The clock reading the calendar hangs on.
 *
 * The calendar has one source for "what time is it": the injected clock, read
 * in the injected zone. The now-line, the current-hour scroll and the today
 * badge are all projections of that one reading, so a test can place them on an
 * exact minute — and can place them on either side of midnight.
 *
 * The zone is not a formality. A clock that reads 23:30 in UTC is already the
 * next day two hours east, and a calendar that took its date from one reading
 * and its hour from another would put the now-line on a day the header does
 * not call today.
 */
@Tag("fast")
class LocalTimeAtTest {
    @Test
    fun `the clock is read at midnight`() {
        assertEquals(
            LocalDateTime(2026, 9, 1, 0, 0),
            localTimeAt(FakeClock(Instant.parse("2026-09-01T00:00:00Z")), TimeZone.UTC),
        )
    }

    @Test
    fun `the clock is read at midday`() {
        assertEquals(
            LocalDateTime(2026, 9, 1, 12, 0),
            localTimeAt(FakeClock(Instant.parse("2026-09-01T12:00:00Z")), TimeZone.UTC),
        )
    }

    @Test
    fun `the clock is read in the late evening`() {
        assertEquals(
            LocalDateTime(2026, 9, 1, 23, 30),
            localTimeAt(FakeClock(Instant.parse("2026-09-01T23:30:00Z")), TimeZone.UTC),
        )
    }

    @Test
    fun `the zone decides which day the late evening belongs to`() {
        val clock = FakeClock(Instant.parse("2026-09-01T23:30:00Z"))

        // Two hours east it is already the next day; five hours west it is
        // still the evening of the day before.
        assertEquals(
            LocalDateTime(2026, 9, 2, 1, 30),
            localTimeAt(clock, TimeZone.of("UTC+02:00")),
            "the day did not roll over in the eastern zone",
        )
        assertEquals(
            LocalDateTime(2026, 9, 1, 18, 30),
            localTimeAt(clock, TimeZone.of("UTC-05:00")),
            "the day rolled over in the western zone",
        )
    }
}
