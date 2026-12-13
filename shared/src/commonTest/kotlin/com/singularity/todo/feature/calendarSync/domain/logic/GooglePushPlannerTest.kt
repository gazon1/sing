package com.singularity.todo.feature.calendarSync.domain.logic

import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventStatus
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The push planner: which local tasks Google does not yet agree with.
 *
 * This file is about the planner's **decisions** — insert, patch, or leave it alone,
 * and which task a shadow belongs to. The *contents* of a write are not checked here:
 * the payload the app really sends is built where the write happens, and
 * `GoogleSyncEnginePushTest` reads the recorded request and says what it carried.
 * Asserting the payload here as well would pin the same fact twice — and pin it to the
 * planner's own copy of it, which is not the copy that reaches Google.
 *
 * Every case here is a way the feature can *look* two-way and not be. A planner that
 * only ever emits inserts never updates; one that matches a shadow by anything but the
 * task id claims an event that belongs to somebody else. Both are silent — no exception,
 * no failed request, just a user's calendar quietly out of step with the app.
 */
@Tag("fast")
class GooglePushPlannerTest {
    private val noon = Instant.fromEpochMilliseconds(1_700_003_600_000)
    private val onePm = Instant.fromEpochMilliseconds(1_700_007_200_000)

    private fun desired(
        taskId: String? = "task-1",
        title: String? = "Buy milk",
        startsAt: EventBoundary? = EventBoundary.Moment(noon),
        endsAt: EventBoundary? = EventBoundary.Moment(onePm),
    ) = GoogleEvent(
        id = GoogleEventId("__none__"),
        calendarId = "primary",
        title = title,
        description = null,
        startsAt = startsAt,
        endsAt = endsAt,
        location = null,
        recurrenceRule = null,
        status = GoogleEventStatus.Confirmed,
        etag = null,
        updatedAt = null,
        taskId = taskId,
    )

    private fun shadow(
        eventId: String = "evt-1",
        taskId: String? = "task-1",
        calendarId: String = "primary",
        base: EventShadow =
            EventShadow(
                title = "Buy milk",
                startsAt = EventBoundary.Moment(noon),
                endsAt = EventBoundary.Moment(onePm),
            ),
        etag: String? = "etag-1",
        lastSyncedAt: Long? = 1_700_000_000_000,
    ) = EventShadowRef(
        eventId = eventId,
        taskId = taskId,
        calendarId = calendarId,
        etag = etag,
        lastSyncedAt = lastSyncedAt,
        base = base,
    )

    // ─── Insert ─────────────────────────────────────────────────────────

    @Test
    fun `a task with no Google event becomes an insert`() {
        val plan = GooglePushPlanner.plan(listOf(desired()), shadows = emptyList(), calendarId = "primary")

        val action = plan.single() as GooglePushAction.Insert
        assertEquals(TaskId("task-1"), action.taskId)
    }

    @Test
    fun `an existing event that already agrees produces nothing`() {
        // Writing anyway would bump `updatedAt` on every pass and then sync that bump
        // straight back out — a permanent phantom edit.
        val plan = GooglePushPlanner.plan(listOf(desired()), listOf(shadow()), calendarId = "primary")

        assertTrue(plan.isEmpty(), "an unchanged task must not be written")
    }

    // ─── Patch ──────────────────────────────────────────────────────────

    @Test
    fun `a task that no longer agrees with its event produces a patch`() {
        val plan =
            GooglePushPlanner.plan(
                listOf(desired(title = "Buy oat milk")),
                listOf(shadow()),
                calendarId = "primary",
            )

        val action = plan.single() as GooglePushAction.Patch
        assertEquals(TaskId("task-1"), action.taskId)
    }

    // ─── Matching ───────────────────────────────────────────────────────

    @Test
    fun `a shadow with no task is not matched to anything`() {
        // A foreign event the user has not adopted. Treating its null `taskId` as a match
        // would let an unrelated task claim it and overwrite someone else's event.
        val plan = GooglePushPlanner.plan(listOf(desired()), listOf(shadow(taskId = null)), calendarId = "primary")

        assertEquals(1, plan.size)
        assertTrue(plan.single() is GooglePushAction.Insert)
    }

    @Test
    fun `a desired event with no task id is skipped rather than matched`() {
        // Nothing local owns it, so there is nothing to insert and nothing to patch. Matching
        // it anyway would claim an event on the user's calendar that no task corresponds to.
        val plan = GooglePushPlanner.plan(listOf(desired(taskId = null)), listOf(shadow()), calendarId = "primary")

        assertTrue(plan.isEmpty(), "an unowned event must not be written")
    }

    @Test
    fun `tasks are matched by task id, not by the placeholder event id`() {
        // Every desired event carries the same placeholder id. Matching on it would collapse
        // a whole list of tasks onto one event.
        val plan =
            GooglePushPlanner.plan(
                listOf(desired(taskId = "task-1"), desired(taskId = "task-2")),
                listOf(shadow(eventId = "evt-1", taskId = "task-1")),
                calendarId = "primary",
            )

        assertEquals(1, plan.size)
        assertEquals(TaskId("task-2"), plan.single().let { (it as GooglePushAction.Insert).taskId })
    }

    // ─── The calendar the pass is about ──────────────────────────────────

    @Test
    fun `a shadow in another calendar does not stand in for this one`() {
        // The task is already on the user's work calendar. Syncing their personal calendar
        // says nothing about that event: reading the other calendar's shadow would make the
        // task look synced here, and the event would never be created in the calendar the
        // user actually picked.
        val plan =
            GooglePushPlanner.plan(
                listOf(desired()),
                listOf(shadow(calendarId = "work")),
                calendarId = "primary",
            )

        assertTrue(
            plan.single() is GooglePushAction.Insert,
            "a task with no event in this calendar must be created in it",
        )
    }

    @Test
    fun `an event that agrees with another calendar is not written here`() {
        // The shadow of another calendar must not be patched either: the event it names
        // lives in a calendar this pass is not writing to.
        val plan =
            GooglePushPlanner.plan(
                listOf(desired(title = "Buy oat milk")),
                listOf(shadow(calendarId = "work")),
                calendarId = "primary",
            )

        assertTrue(
            plan.single() is GooglePushAction.Insert,
            "the plan must not act on another calendar's event",
        )
    }

    @Test
    fun `two shadows of one task are decided by when they were written`() {
        // Not by the order the rows came back in: the table has no promise about that, and a
        // plan that changed between two identical passes would write for no reason.
        val older = shadow(eventId = "evt-old", etag = "etag-old", lastSyncedAt = 1_700_000_000_000)
        val newer = shadow(eventId = "evt-new", etag = "etag-new", lastSyncedAt = 1_700_000_900_000)
        val plan =
            GooglePushPlanner.plan(
                listOf(desired(title = "Buy oat milk")),
                listOf(older, newer),
                calendarId = "primary",
            )
        val reversed =
            GooglePushPlanner.plan(
                listOf(desired(title = "Buy oat milk")),
                listOf(newer, older),
                calendarId = "primary",
            )

        val action = plan.single() as GooglePushAction.Patch
        assertEquals("etag-new", action.etag, "the most recently written shadow speaks for the task")
        assertEquals(
            (reversed.single() as GooglePushAction.Patch).etag,
            action.etag,
            "the order the rows arrive in must not change the plan",
        )
    }

    @Test
    fun `a cancelled event stops the task from being created again`() {
        // The user removed the event on purpose. Creating it again would be the single most
        // confusing thing this feature could do.
        val plan =
            GooglePushPlanner.plan(
                listOf(desired()),
                listOf(shadow().copy(cancelledAt = 1_700_000_500_000)),
                calendarId = "primary",
            )

        assertTrue(plan.isEmpty(), "a cancelled event must not come back")
    }
}
