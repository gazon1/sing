package com.singularity.todo.feature.recap.domain.logic

import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.time.Instant

/**
 * The windows of the periods, in the user's own zone.
 *
 * A period is a calendar period, not a span of twenty-four hours: the day is
 * the day the user lives in, and it is twenty-three or twenty-five hours long
 * when the clocks change. The window is therefore read at the start of the day
 * in the user's zone, and not by adding twenty-four hours to a timestamp.
 */
object RecapWindows {
    /**
     * The window of the period [date] falls into.
     *
     * The week starts on Monday, the way the calendar the user reads starts it.
     */
    fun windowOf(
        period: RecapPeriod,
        date: LocalDate,
        zone: TimeZone,
    ): RecapWindow {
        val startDate =
            when (period) {
                RecapPeriod.Day -> date
                RecapPeriod.Week -> date.minus(date.dayOfWeek.ordinal, DateTimeUnit.DAY)
            }
        val lengthInDays =
            when (period) {
                RecapPeriod.Day -> 1
                RecapPeriod.Week -> 7
            }
        return RecapWindow(
            start = startDate.atStartOfDayIn(zone).toEpochInstant(),
            end = startDate.plus(lengthInDays, DateTimeUnit.DAY).atStartOfDayIn(zone).toEpochInstant(),
        )
    }

    /**
     * The windows of the periods that have closed, newest first.
     *
     * The window of the period the user is living in is not among them: that
     * period has not closed, and a recap of a period that is still running
     * would be a record of a day that has not happened yet.
     */
    fun closedWindows(
        period: RecapPeriod,
        today: LocalDate,
        zone: TimeZone,
        limit: Int,
    ): List<RecapWindow> {
        val stepInDays =
            when (period) {
                RecapPeriod.Day -> 1
                RecapPeriod.Week -> 7
            }
        return (1..limit).map { back ->
            val date = today.minus(back * stepInDays, DateTimeUnit.DAY)
            windowOf(period, date, zone)
        }
    }
}

/**
 * The instant of a kotlinx-datetime instant, as the domain speaks it.
 *
 * The domain models carry [kotlin.time.Instant]; the calendar carries
 * [kotlinx.datetime.Instant]. Both are instants, and the bridge is one line —
 * a day of the user's own calendar is read in the user's own zone.
 */
private fun kotlinx.datetime.Instant.toEpochInstant(): Instant = Instant.fromEpochMilliseconds(toEpochMilliseconds())
