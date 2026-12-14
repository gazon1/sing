package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.feature.calendarSync.domain.logic.EventShadow
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowCodec
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * One calendar's pass must stay inside that calendar.
 *
 * A Google account has as many calendars as the user wants, and the app syncs them one at a
 * time. What a pass knows is therefore the truth about *one* calendar: the events it read,
 * the mappings it holds, the cursor it moves. A pass that reaches outside that — reading
 * another calendar's mapping, or sweeping it away as if its events had disappeared — makes
 * the user's other calendar lose events, or get them twice.
 *
 * The event id is the sharp end of this: a Google event id is unique inside a calendar and
 * says nothing about the calendar next to it, so a lookup by id alone reads across the
 * boundary without ever noticing it crossed one.
 */
@Tag("fast")
class GoogleSyncCalendarIsolationTest {
    private val h = GoogleSyncPushHarness()

    private suspend fun givenATaskWithAnEventOnTheWorkCalendar() {
        h.taskRepo.seed(
            h.task(
                title = "Dentist",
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
            taskId = "task-1",
            calendarId = "work",
            eventId = "evt-work",
        )
    }

    @Test
    fun `a task with an event on one calendar gets its event on the other too`() =
        runTest {
            givenATaskWithAnEventOnTheWorkCalendar()
            val engine = h.engineWithPerCalendar(mapOf("personal" to emptyList()))

            engine.sync("personal")

            assertEquals(
                listOf("personal"),
                h.source.insertCalendars,
                "the event must be created in the calendar being synced",
            )
            assertTrue(
                h.source.patchCalendars.isEmpty(),
                "the other calendar's event must not be written to",
            )
        }

    @Test
    fun `a pass over one calendar leaves the other calendar's mapping alone`() =
        runTest {
            givenATaskWithAnEventOnTheWorkCalendar()
            val engine =
                h.engineWithPerCalendar(
                    mapOf(
                        "personal" to
                            listOf(
                                h.remoteEvent(
                                    eventId = "evt-personal",
                                    calendarId = "personal",
                                    title = "Personal",
                                    endsAt = EventBoundary.Moment(h.onePm),
                                ),
                            ),
                    ),
                )

            engine.sync("personal")

            assertNotNull(
                h.db.googleEventShadowDao().get(h.userId.value, "work", "evt-work"),
                "the other calendar's mapping must survive a pass that did not read it",
            )
        }

    @Test
    fun `an event is not the event another calendar's mapping names`() =
        runTest {
            // The same id in two calendars is two different events. The mapping of the work
            // event says nothing about the personal one, and reading it as if it did would
            // write the work event's ancestor over the personal event.
            givenATaskWithAnEventOnTheWorkCalendar()
            val engine =
                h.engineWithPerCalendar(
                    mapOf(
                        "personal" to
                            listOf(
                                h
                                    .remoteEvent(
                                        eventId = "evt-work",
                                        calendarId = "personal",
                                        title = "Personal",
                                        endsAt = EventBoundary.Moment(h.onePm),
                                    ).copy(taskId = "task-1"),
                            ),
                    ),
                )

            val result = engine.sync("personal")

            assertEquals(1, result.adopted, "the personal event is an orphan of its own calendar")
            assertTrue(
                h.source.patches.isEmpty(),
                "the personal event must not be written with the work event's ancestor",
            )
        }

    @Test
    fun `a second pass over each calendar creates no duplicates`() =
        runTest {
            givenATaskWithAnEventOnTheWorkCalendar()
            val engine = h.engineWithPerCalendar(mapOf("personal" to emptyList()))

            engine.sync("personal")
            engine.sync("personal")

            assertEquals(
                1,
                h.source.inserts.size,
                "a task that is already on the calendar must not be created again",
            )
            assertNotNull(
                h.db.googleEventShadowDao().get(h.userId.value, "personal", "generated-1"),
                "and the one event that exists is the one that was created",
            )
        }

    @Test
    fun `a calendar's own event is patched when that calendar is synced`() =
        runTest {
            // The counterpart of the isolation rules: staying inside the calendar must not
            // turn into doing nothing at all.
            givenATaskWithAnEventOnTheWorkCalendar()
            val engine =
                h.engineWithPerCalendar(
                    mapOf(
                        "work" to
                            listOf(
                                h.remoteEvent(
                                    eventId = "evt-work",
                                    calendarId = "work",
                                    title = "Old title",
                                    endsAt = EventBoundary.Moment(h.onePm),
                                ),
                            ),
                    ),
                )

            engine.sync("work")

            assertEquals(listOf("work"), h.source.patchCalendars, "the work event is written to")
            assertEquals(
                "Dentist",
                h.source.patches
                    .single()
                    .title,
                "with the task's own title",
            )
            assertTrue(
                h.source.insertCalendars.isEmpty(),
                "the task is already on this calendar, so nothing is created",
            )
        }

    @Test
    fun `the same event id in two calendars keeps two mappings`() =
        runTest {
            // A Google event id is unique inside a calendar and says nothing about the
            // calendar next to it, so the same id can name one event in the work calendar
            // and a different one in the personal calendar. Two mappings, then — and the
            // second must not take the first's place on the way in or on the way out.
            h.taskRepo.seed(
                h.task(
                    title = "Dentist",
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
                        location = "Clinic",
                    ),
                taskId = "task-1",
                calendarId = "work",
                eventId = "evt-shared",
            )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Old title",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                        location = "Home",
                    ),
                taskId = "task-1",
                calendarId = "personal",
                eventId = "evt-shared",
            )
            val engine =
                h.engineWithPerCalendar(
                    mapOf(
                        "work" to
                            listOf(
                                h.remoteEvent(
                                    eventId = "evt-shared",
                                    calendarId = "work",
                                    title = "Old title",
                                    location = "Clinic",
                                ),
                            ),
                        "personal" to
                            listOf(
                                h.remoteEvent(
                                    eventId = "evt-shared",
                                    calendarId = "personal",
                                    title = "Old title",
                                    location = "Home",
                                ),
                            ),
                    ),
                )

            engine.sync("work")
            engine.sync("personal")

            val work = h.db.googleEventShadowDao().get(h.userId.value, "work", "evt-shared")
            val personal = h.db.googleEventShadowDao().get(h.userId.value, "personal", "evt-shared")
            assertNotNull(work, "the work calendar keeps its own mapping")
            assertNotNull(personal, "and so does the personal calendar")
            assertEquals(
                "Clinic",
                EventShadowCodec.decodeOrEmpty(work.baseJson).location,
                "each mapping keeps its own event",
            )
            assertEquals(
                "Home",
                EventShadowCodec.decodeOrEmpty(personal.baseJson).location,
                "each mapping keeps its own event",
            )
            assertTrue(
                h.source.inserts.isEmpty(),
                "the task is already on both calendars, so nothing is created again",
            )
        }
}
