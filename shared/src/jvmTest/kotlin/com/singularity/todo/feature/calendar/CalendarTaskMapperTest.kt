package com.singularity.todo.feature.calendar

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.calendar.domain.logic.CalendarTaskMapper
import com.singularity.todo.feature.calendar.domain.model.CalendarTaskStatus
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.Month
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.NullAndEmptySource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [CalendarTaskMapper.toCalendarTaskUi].
 */
@Tag("fast")
class CalendarTaskMapperTest {
    private val testUserId = UserId("test-user")
    private val today = LocalDate(2026, Month.SEPTEMBER, 16)

    private fun makeTask(
        id: String = "t1",
        title: String = "Test Task",
        dueDate: LocalDate? = LocalDate(2026, Month.SEPTEMBER, 16),
        dueTime: LocalTime? = null,
        completedAt: kotlin.time.Instant? = null,
        emoji: String? = null,
        accentColor: Long? = null,
        seriesId: com.singularity.todo.feature.tasks.domain.model.TaskSeriesId? = null,
    ): Task =
        Task(
            id = TaskId.fromString(id),
            title = title,
            description = null,
            priority = com.singularity.todo.feature.tasks.domain.model.TaskPriority.None,
            kind = com.singularity.todo.feature.tasks.domain.model.TaskKind.Task,
            projectId = null,
            parentTaskId = null,
            tags = emptyList(),
            dueDate = dueDate,
            dueTime = dueTime,
            startDate = null,
            startTime = null,
            endDate = null,
            endTime = null,
            estimateMinutes = null,
            accentColor = accentColor,
            emoji = emoji,
            completedAt = completedAt,
            someday = false,
            archivedAt = null,
            isPinned = false,
            blockedBy = emptySet(),
            createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            userId = testUserId,
            seriesId = seriesId,
        )

    // ─── series ─────────────────────────────────────────────────────────────

    @Test
    fun `a task of a series maps to a chip of a series`() {
        val task =
            makeTask(
                seriesId =
                    com.singularity.todo.feature.tasks.domain.model
                        .TaskSeriesId("s1"),
            )

        val ui = CalendarTaskMapper.toCalendarTaskUi(task, today)

        assertTrue(ui.isSeries, "the chip has to say that the row is one date of a work")
    }

    @Test
    fun `a task that stands alone maps to a chip without the mark`() {
        val task = makeTask()

        val ui = CalendarTaskMapper.toCalendarTaskUi(task, today)

        assertFalse(ui.isSeries)
    }

    // ─── status mapping ─────────────────────────────────────────────────────

    @ParameterizedTest(name = "completedAt={0}, dueDate={1} → {2}")
    @MethodSource
    fun `status mapping`(
        completedAt: kotlin.time.Instant?,
        dueDate: LocalDate,
        expectedStatus: CalendarTaskStatus,
    ) {
        val task = makeTask(completedAt = completedAt, dueDate = dueDate)
        assertEquals(expectedStatus, CalendarTaskMapper.toCalendarTaskUi(task, today).status)
    }

    // ─── field mapping ─────────────────────────────────────────────────────

    @Test
    fun `maps id and title correctly`() {
        val task = makeTask(id = "t42", title = "My Calendar Task")
        val result = CalendarTaskMapper.toCalendarTaskUi(task, today)
        assertEquals(TaskId.fromString("t42"), result.id)
        assertEquals("My Calendar Task", result.title)
    }

    @Test
    fun `maps dueDate to date field`() {
        val dueDate = LocalDate(2026, Month.OCTOBER, 5)
        val task = makeTask(dueDate = dueDate)
        assertEquals(dueDate, CalendarTaskMapper.toCalendarTaskUi(task, today).date)
    }

    @Test
    fun `null dueDate falls back to today for date field`() {
        val task = makeTask(dueDate = null)
        assertEquals(today, CalendarTaskMapper.toCalendarTaskUi(task, today).date)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `isAllDay reflects presence of dueTime`(hasDueTime: Boolean) {
        val dueTime = if (hasDueTime) LocalTime(9, 0) else null
        val result = CalendarTaskMapper.toCalendarTaskUi(makeTask(dueTime = dueTime), today)
        assertEquals(!hasDueTime, result.isAllDay)
    }

    @Test
    fun `startTime is mapped from dueTime`() {
        val task = makeTask(dueTime = LocalTime(10, 30))
        assertEquals(LocalTime(10, 30), CalendarTaskMapper.toCalendarTaskUi(task, today).startTime)
    }

    // ─── placement ──────────────────────────────────────────────────────────

    @Test
    fun `the deadline does not move the task in the calendar`() {
        val plain = makeTask(dueDate = LocalDate(2026, Month.OCTOBER, 5), dueTime = LocalTime(9, 0))
        val withDeadline =
            plain.copy(
                endDate = LocalDate(2026, Month.DECEMBER, 31),
                endTime = LocalTime(23, 59),
            )

        assertEquals(
            CalendarTaskMapper.toCalendarTaskUi(plain, today),
            CalendarTaskMapper.toCalendarTaskUi(withDeadline, today),
            "the deadline is a deadline, not the end of a calendar event",
        )
    }

    @Test
    fun `the estimate does not move the task in the calendar`() {
        val plain = makeTask(dueDate = LocalDate(2026, Month.OCTOBER, 5))
        val estimated = plain.copy(estimateMinutes = 90)

        assertEquals(
            CalendarTaskMapper.toCalendarTaskUi(plain, today),
            CalendarTaskMapper.toCalendarTaskUi(estimated, today),
            "an estimate is an effort, not a duration of a calendar item",
        )
    }

    // ─── isRecurring ───────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `isRecurring reflects parameter`(isRecurring: Boolean) {
        val result = CalendarTaskMapper.toCalendarTaskUi(makeTask(), today, isRecurring = isRecurring)
        assertEquals(isRecurring, result.isRecurring)
    }

    // ─── isLink ────────────────────────────────────────────────────────────

    @Test
    fun `isLink is false for Task kind`() {
        // Task kind defaults to Task — isLink reflects TaskKind.Note which we can't
        // create without importing TaskKind directly; verify current behaviour.
        val result = CalendarTaskMapper.toCalendarTaskUi(makeTask(), today)
        assertFalse(result.isLink)
    }

    // ─── emoji and accentColor ───────────────────────────────────────────────

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = ["🌟", "🔥", "📌"])
    fun `emoji passes through when present`(emoji: String?) {
        val result = CalendarTaskMapper.toCalendarTaskUi(makeTask(emoji = emoji), today)
        assertEquals(emoji, result.emoji)
    }

    @Test
    fun `accentColor is null when task has no accentColor`() {
        val task = makeTask(accentColor = null)
        assertNull(CalendarTaskMapper.toCalendarTaskUi(task, today).accentColor)
    }

    @ParameterizedTest
    @ValueSource(longs = [0xFF5500L, 0x000000L, 0xFFFFFFFFL])
    fun `accentColor passes through when present`(accentColor: Long) {
        val result = CalendarTaskMapper.toCalendarTaskUi(makeTask(accentColor = accentColor), today)
        assertEquals(accentColor, result.accentColor)
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // companion object — all @MethodSource providers in one place
    // ═══════════════════════════════════════════════════════════════════════════
    companion object {
        @JvmStatic
        fun `status mapping`(): List<Arguments> =
            listOf(
                // today = Sept 16, 2026
                Arguments.of(
                    kotlin.time.Instant.fromEpochMilliseconds(1),
                    LocalDate(2026, Month.SEPTEMBER, 10),
                    CalendarTaskStatus.DONE,
                ),
                Arguments.of(null, LocalDate(2026, Month.SEPTEMBER, 10), CalendarTaskStatus.OVERDUE),
                Arguments.of(null, LocalDate(2026, Month.SEPTEMBER, 16), CalendarTaskStatus.PENDING),
                Arguments.of(null, LocalDate(2026, Month.SEPTEMBER, 20), CalendarTaskStatus.PENDING),
            )
    }
}
