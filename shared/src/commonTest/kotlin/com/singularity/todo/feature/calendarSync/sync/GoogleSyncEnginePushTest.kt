package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.feature.calendarSync.domain.logic.EventShadow
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowCodec
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The engine's **push** direction, against a real applier and a real task table.
 *
 * This is the half that was missing and nothing caught. The two tests in
 * [GoogleSyncEngineTest] that touch the patch list assert it stays *empty* — which is
 * exactly what a pass with no local side at all would also produce. So the engine could
 * compute a merge, never produce a `Push`, never call `patch`, and pass every test it had.
 *
 * The tell was the construction of the merge's `ours` argument from the shadow: an "ours" that
 * is always equal to the ancestor answers "did anything change locally?" with a permanent no.
 */
@Tag("fast")
class GoogleSyncEnginePushTest {
    private val h = GoogleSyncPushHarness()

    // ─── The regression this file exists for ────────────────────────────

    @Test
    fun `a renamed task reaches Google`() =
        runTest {
            // The remote event has a recorded ancestor and an unchanged task id; the local task
            // has moved on. Before the fix `ours` was built from the shadow, so `localChanged`
            // was always false and `patch` was unreachable.
            h.taskRepo.seed(
                com.singularity.todo.feature.tasks.domain.model.Task(
                    id =
                        com.singularity.todo.feature.tasks.domain.model
                            .TaskId("task-1"),
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                    createdAt = h.t0,
                    updatedAt = h.t0,
                    userId = h.userId,
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            val result = h.engineWith(h.remoteEvent(title = "Old title")).sync("primary")

            assertEquals(1, result.pushed, "a renamed task must be pushed to Google")
            assertEquals(
                "New title",
                h.source.patches
                    .single()
                    .title,
            )
        }

    @Test
    fun `a pushed patch preserves the location Google holds`() =
        runTest {
            // The task has no location field at all, so a task-derived payload always has
            // `location = null`. Sending that would erase the address on a real entry.
            h.taskRepo.seed(
                com.singularity.todo.feature.tasks.domain.model.Task(
                    id =
                        com.singularity.todo.feature.tasks.domain.model
                            .TaskId("task-1"),
                    title = "New title",
                    createdAt = h.t0,
                    updatedAt = h.t0,
                    userId = h.userId,
                ),
            )
            h.writeShadow(base = EventShadow(title = "Old title", location = "Clinic"))
            val event = h.remoteEvent(title = "Old title", location = "Clinic")
            val engine = h.engineWith(event)

            engine.sync("primary")

            assertEquals(
                "Clinic",
                h.source.patches
                    .single()
                    .location,
            )
        }

    @Test
    fun `an unchanged task produces no write at all`() =
        runTest {
            // Otherwise every pass bumps the event and then syncs that bump back out.
            h.taskRepo.seed(
                com.singularity.todo.feature.tasks.domain.model.Task(
                    id =
                        com.singularity.todo.feature.tasks.domain.model
                            .TaskId("task-1"),
                    title = "Same",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                    createdAt = h.t0,
                    updatedAt = h.t0,
                    userId = h.userId,
                ),
            )
            // `endsAt` is null on both sides because the task has no end date. The first version
            // of this test put `endsAt = noon` in the shadow while the task implied null — so the
            // push it complained about was correct, and the test was asserting that a real
            // disagreement was not a disagreement.
            h.writeShadow(base = EventShadow(title = "Same", startsAt = EventBoundary.Moment(h.noon), endsAt = null))

            val result = h.engineWith(h.remoteEvent(title = "Same", endsAt = null)).sync("primary")

            assertTrue(h.source.patches.isEmpty(), "an unchanged task must not be written")
            assertEquals(0, result.pushed)
        }

    // ─── The write is guarded ────────────────────────────────────────────

    /**
     * A patch is guarded by the revision Google last gave.
     *
     * The write carries the revision the app recorded, so a change made on another
     * device in the meantime is not overwritten silently: Google refuses the write
     * and the next pass sees the conflict. A write that presented no revision would
     * win by default, and the other device's edit would simply be gone.
     */
    @Test
    fun `a patch presents the revision Google last gave`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            h.engineWith(h.remoteEvent(title = "Old title", endsAt = EventBoundary.Moment(h.onePm))).sync("primary")

            val guard = h.source.patchGuards.single()
            assertEquals(
                GoogleEventId("evt-1"),
                guard.eventId,
                "the write must address the event Google holds",
            )
            assertEquals(
                "etag-1",
                guard.etag,
                "the write must be guarded by the revision Google last gave",
            )
        }

    /**
     * A patch does not rewrite the repeat rule Google holds.
     *
     * The app has no RFC 5545 parser, so the rule in the event is the only copy of
     * it. A write that carried a rewritten rule would change how many occurrences a
     * series has — silently, on the user's real calendar.
     */
    @Test
    fun `a patch does not rewrite the repeat rule Google holds`() =
        runTest {
            val rule = "RRULE:FREQ=WEEKLY;BYDAY=MO"
            h.taskRepo.seed(
                h.task(
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                        recurrenceRule = rule,
                    ),
            )

            h
                .engineWith(
                    h.remoteEvent(title = "Old title", endsAt = EventBoundary.Moment(h.onePm), recurrenceRule = rule),
                ).sync("primary")

            assertEquals(
                rule,
                h.source.patches
                    .single()
                    .recurrenceRule,
                "the rule must come through the write untouched",
            )
        }

    // ─── Insert: the case the pull walk structurally cannot see ──────────

    /**
     * An insert has to carry both a start and an end.
     *
     * Google rejects an event that has a start and no end, and it does not invent the
     * end. So an insert without one is a request that fails — the task never reaches the
     * user's calendar, and every pass reports the same failure again.
     */

    @Test
    fun `an inserted event carries a start and an end`() =
        runTest {
            h.taskRepo.seed(h.task(title = "Brand new", dueDate = LocalDate(2026, 3, 4), dueTime = LocalTime(12, 0)))

            h.engineWith().sync("primary")

            val inserted = h.source.inserts.single()
            assertEquals(
                EventBoundary.Moment(h.noon),
                inserted.startsAt,
                "the start comes from the task's due date",
            )
            assertEquals(
                EventBoundary.Moment(Instant.fromEpochMilliseconds(h.noon.toEpochMilliseconds() + 3_600_000)),
                inserted.endsAt,
                "the end comes from the app's own window rule, not from a guess",
            )
            assertNull(
                inserted.location,
                "a task has no address, so a created event must not invent one",
            )
            assertNull(
                inserted.recurrenceRule,
                "a task has no calendar rule, so a created event must not invent one",
            )
        }

    /**
     * A task with no date of its own still gets a valid event.
     *
     * It gets the device calendar's rule for such a task — all-day, today — so the two
     * paths cannot drift apart, and so the task is not silently dropped from one of the
     * two calendars the user has.
     *
     * «Today» is a concrete day, not a shape: the event starts on the day the clock
     * reads, and it ends when the next day begins — exclusively, as an all-day event's
     * end does.
     */
    @Test
    fun `an inserted event for a task with no date is all-day today`() =
        runTest {
            h.taskRepo.seed(h.task(title = "No date"))

            h.engineWith().sync("primary")

            val inserted = h.source.inserts.single()
            val start = inserted.startsAt
            val end = inserted.endsAt
            val startDay =
                assertNotNull(
                    start as? EventBoundary.Day,
                    "a task with no date of its own gets an all-day event: $start",
                )
            val endDay = assertNotNull(end as? EventBoundary.Day, "an all-day event ends on a day: $end")
            assertEquals(
                h.clock
                    .now()
                    .toLocalDateTime(h.utc)
                    .date,
                startDay.date,
                "the fallback day is the day the clock reads",
            )
            assertEquals(
                startDay.date.plus(1, DateTimeUnit.DAY),
                endDay.date,
                "an all-day event ends when the next day begins",
            )
        }

    @Test
    fun `a task with no Google event yet is inserted`() =
        runTest {
            h.taskRepo.seed(
                com.singularity.todo.feature.tasks.domain.model.Task(
                    id =
                        com.singularity.todo.feature.tasks.domain.model
                            .TaskId("task-1"),
                    title = "Brand new",
                    createdAt = h.t0,
                    updatedAt = h.t0,
                    userId = h.userId,
                ),
            )

            val result = h.engineWith().sync("primary")

            assertEquals(1, result.pushed)
            assertEquals(
                "Brand new",
                h.source.inserts
                    .single()
                    .title,
            )
        }

    @Test
    fun `a completed task is not put on the calendar`() =
        runTest {
            h.taskRepo.seed(
                com.singularity.todo.feature.tasks.domain.model.Task(
                    id =
                        com.singularity.todo.feature.tasks.domain.model
                            .TaskId("task-1"),
                    title = "Done already",
                    completedAt = h.t0,
                    createdAt = h.t0,
                    updatedAt = h.t0,
                    userId = h.userId,
                ),
            )

            h.engineWith().sync("primary")

            assertTrue(h.source.inserts.isEmpty(), "a completed task must not be created in Google")
        }

    @Test
    fun `a trashed task is not put on the calendar`() =
        runTest {
            h.taskRepo.seed(
                com.singularity.todo.feature.tasks.domain.model.Task(
                    id =
                        com.singularity.todo.feature.tasks.domain.model
                            .TaskId("task-1"),
                    title = "Bin",
                    archivedAt = h.t0,
                    createdAt = h.t0,
                    updatedAt = h.t0,
                    userId = h.userId,
                ),
            )

            h.engineWith().sync("primary")

            assertTrue(h.source.inserts.isEmpty(), "a trashed task must not be created in Google")
        }

    @Test
    fun `an inserted event gets a shadow so the next pass can update it`() =
        runTest {
            // Without one, the next pass sees an event with no recorded ancestor, every field
            // reads as a conflict, and the task is inserted once and never synced again.
            h.taskRepo.seed(
                com.singularity.todo.feature.tasks.domain.model.Task(
                    id =
                        com.singularity.todo.feature.tasks.domain.model
                            .TaskId("task-1"),
                    title = "Brand new",
                    createdAt = h.t0,
                    updatedAt = h.t0,
                    userId = h.userId,
                ),
            )

            h.engineWith().sync("primary")

            val shadow = h.db.googleEventShadowDao().get(h.userId.value, "primary", "generated-1")
            assertEquals("task-1", shadow?.taskId)
        }

    // ─── The end of the event, and the deadline of the task ──────────────

    /**
     * A patch carries the end the event has.
     *
     * The task has no field for the length of an event, so a payload built from the task
     * alone carries no end at all — and a write that says "this event has no end" would
     * shorten the meeting on the user's real calendar.
     */
    @Test
    fun `a patch keeps the end the event has`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            h.engineWith(h.remoteEvent(title = "Old title", endsAt = EventBoundary.Moment(h.onePm))).sync("primary")

            assertEquals(
                EventBoundary.Moment(h.onePm),
                h.source.patches
                    .single()
                    .endsAt,
                "the end must survive the write",
            )
        }

    /**
     * The end Google holds wins over the last agreed one.
     *
     * The user moved the meeting on their laptop; the app has no opinion about the end,
     * so a write about the title must not move the meeting back.
     */
    @Test
    fun `a patch keeps the end Google moved, not the one the shadow recorded`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            h.engineWith(h.remoteEvent(title = "Old title", endsAt = EventBoundary.Moment(h.twoPm))).sync("primary")

            assertEquals(
                EventBoundary.Moment(h.twoPm),
                h.source.patches
                    .single()
                    .endsAt,
            )
        }

    /**
     * An end that moved in Google does not become the task's deadline.
     *
     * The end of a meeting is a fact about the meeting. Reading it back as the deadline
     * would tell the user they promised to finish by a time they never chose.
     */
    @Test
    fun `an end that moved in Google does not touch the task's deadline`() =
        runTest {
            val deadline = LocalDate(2026, 3, 6)
            h.taskRepo.seed(
                h.task(
                    title = "Same",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                    endDate = deadline,
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Same",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            h.engineWith(h.remoteEvent(title = "Same", endsAt = EventBoundary.Moment(h.twoPm))).sync("primary")

            val stored =
                h.taskRepo.get(
                    com.singularity.todo.feature.tasks.domain.model
                        .TaskId("task-1"),
                )
            assertEquals(deadline, stored?.endDate, "the deadline is the user's, not the meeting's")
            assertEquals(null, stored?.endTime, "the meeting's end is not a deadline time")
            assertTrue(h.source.patches.isEmpty(), "the app has no opinion about the end")
        }

    /**
     * A deadline that moved in the app does not move the event's end.
     *
     * The deadline is a promise to oneself. Google Calendar has no field for one, and a
     * promise is not a duration: exporting it as the end of the meeting is what put a
     * user's deadline on their calendar in the first place.
     */
    @Test
    fun `a deadline that moved in the app does not move the event's end`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "Same",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                    endDate = LocalDate(2026, 3, 6),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Same",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )
            val engine = h.engineWith(h.remoteEvent(title = "Same", endsAt = EventBoundary.Moment(h.onePm)))

            engine.sync("primary")
            // The user moves the deadline. Nothing about the event changed.
            h.taskRepo.add(
                h.task(
                    title = "Same",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                    endDate = LocalDate(2026, 3, 9),
                ),
            )
            engine.sync("primary")

            assertTrue(h.source.patches.isEmpty(), "a deadline is not a calendar field")
            val shadow = h.db.googleEventShadowDao().get(h.userId.value, "primary", "evt-1")
            val base = EventShadowCodec.decodeOrEmpty(shadow?.baseJson.orEmpty())
            assertEquals(
                EventBoundary.Moment(h.onePm),
                base.endsAt,
                "the event's end is untouched",
            )
        }

    /**
     * The shadow records what Google stored, not what the app asked for.
     *
     * Google may normalise what it is sent. A shadow that recorded the request would make
     * the next pass compare against a state that is not there — and every pass after that
     * would see a difference that does not exist.
     */
    @Test
    fun `the shadow records what Google stored after a patch`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )
            h.source.patchResult = { it.copy(title = "New title (normalised)") }

            h.engineWith(h.remoteEvent(title = "Old title", endsAt = EventBoundary.Moment(h.onePm))).sync("primary")

            val shadow = h.db.googleEventShadowDao().get(h.userId.value, "primary", "evt-1")
            val base = EventShadowCodec.decodeOrEmpty(shadow?.baseJson.orEmpty())
            assertEquals("New title (normalised)", base.title, "the shadow records Google's state")
        }

    /**
     * A second pass with nothing changed writes nothing.
     *
     * Otherwise every pass bumps the event and then syncs that bump back out — a permanent
     * phantom edit on the user's calendar.
     */
    @Test
    fun `a second pass with nothing changed writes nothing`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "Same",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Same",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )
            val engine = h.engineWith(h.remoteEvent(title = "Same", endsAt = EventBoundary.Moment(h.onePm)))

            engine.sync("primary")
            engine.sync("primary")

            assertTrue(h.source.patches.isEmpty(), "a settled task must not be written again")
            assertTrue(h.source.inserts.isEmpty(), "a settled task must not be created again")
        }

    /** A changed description reaches Google, and the end comes along untouched. */
    @Test
    fun `a changed description reaches Google with the end intact`() =
        runTest {
            h.taskRepo.seed(
                h
                    .task(
                        title = "Same",
                        dueDate = LocalDate(2026, 3, 4),
                        dueTime = LocalTime(12, 0),
                    ).copy(description = "A new description"),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Same",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            h.engineWith(h.remoteEvent(title = "Same", endsAt = EventBoundary.Moment(h.onePm))).sync("primary")

            assertEquals(
                "A new description",
                h.source.patches
                    .single()
                    .description,
            )
            assertEquals(
                EventBoundary.Moment(h.onePm),
                h.source.patches
                    .single()
                    .endsAt,
            )
        }

    /**
     * A write about one field does not carry a stale copy of another.
     *
     * The task was renamed here, and its description was changed in Google — two sides, two
     * fields, one pass. The write is about the rename; the description belongs to Google
     * until it reaches the task. Sending the task's stale description would undo the edit
     * that is being applied to the task a moment later, and the two sides would disagree
     * about a field nobody had asked about.
     */
    @Test
    fun `a write about one field does not carry a stale value of another`() =
        runTest {
            h.taskRepo.seed(
                h
                    .task(
                        title = "New title",
                        dueDate = LocalDate(2026, 3, 4),
                        dueTime = LocalTime(12, 0),
                    ).copy(description = "Old description"),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        description = "Old description",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )
            val remote =
                h.remoteEvent(title = "Old title", endsAt = EventBoundary.Moment(h.onePm)).copy(
                    description = "New description",
                )

            h.engineWith(remote).sync("primary")

            val patch = h.source.patches.single()
            assertEquals("New title", patch.title, "the field that changed here is written")
            assertEquals(
                "New description",
                patch.description,
                "the field Google changed is not written with the task's stale copy",
            )
            assertEquals(
                "New description",
                h.taskRepo.get(TaskId("task-1"))?.description,
                "and the task receives Google's version of it",
            )
        }

    /** A moved start reaches Google, and the end comes along untouched. */
    @Test
    fun `a moved start reaches Google with the end intact`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "Same",
                    dueDate = LocalDate(2026, 3, 5),
                    dueTime = LocalTime(9, 0),
                ),
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Same",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            h.engineWith(h.remoteEvent(title = "Same", endsAt = EventBoundary.Moment(h.onePm))).sync("primary")

            val patch = h.source.patches.single()
            assertEquals(
                EventBoundary.Moment(h.localDateTime(2026, 3, 5, 9, 0).toInstant(h.utc)),
                patch.startsAt,
            )
            assertEquals(
                EventBoundary.Moment(h.onePm),
                patch.endsAt,
                "a moved start does not move the end",
            )
        }

    /**
     * An event with no shadow is adopted, not created a second time.
     *
     * The shadow is what makes an event two-way. Without one the next pass sees an event
     * with no recorded ancestor, every field reads as a conflict, and the event is stuck:
     * imported once, never synced again.
     */
    @Test
    fun `an event with no shadow is adopted rather than created again`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "Same",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = LocalTime(12, 0),
                ),
            )
            // The event carries the task's marker, but no shadow was ever written for it.
            val orphaned = h.remoteEvent(title = "Same", endsAt = EventBoundary.Moment(h.onePm)).copy(taskId = "task-1")

            h.engineWith(orphaned).sync("primary")

            assertTrue(h.source.inserts.isEmpty(), "an event that exists must not be created again")
            val shadow = h.db.googleEventShadowDao().get(h.userId.value, "primary", "evt-1")
            assertEquals("task-1", shadow?.taskId, "the orphan is adopted")
        }
}
