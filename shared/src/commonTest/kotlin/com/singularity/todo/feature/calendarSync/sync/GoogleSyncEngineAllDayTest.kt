package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.feature.calendarSync.domain.logic.EventShadow
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowCodec
import com.singularity.todo.feature.calendarSync.domain.model.ChangePage
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import com.singularity.todo.feature.calendarSync.domain.model.ImportWindow
import com.singularity.todo.feature.calendarSync.domain.port.CalendarEventSource
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The calendar day of an all-day event, and the end that goes with it.
 *
 * A calendar day is the same day in every time zone, and an all-day event's end is the
 * *exclusive* next day. Both were wrong before: the start was a local midnight that was
 * then written out as its UTC truncation (so the event landed on the previous day east of
 * Greenwich), and the end was a moment that a day cannot be.
 *
 * The tests live apart from the rest of the push suite because they are about the shape of
 * the boundary rather than about the push itself; they share the harness, not the class.
 */
@Tag("fast")
class GoogleSyncEngineAllDayTest {
    private val h = GoogleSyncPushHarness()

    /**
     * An all-day event is created on the day the task names.
     *
     * The start used to be the local midnight of the device's zone, and the request wrote
     * it as the UTC rendering of that instant truncated to a date. In UTC+4 the event
     * landed on the previous day — the user's day off was the day before.
     */
    @Test
    fun `an all-day event keeps its day east of UTC`() =
        runTest {
            h.taskRepo.seed(h.task(title = "Day off", dueDate = LocalDate(2026, 3, 4)))

            h.engineWithApplier(h.applierIn(TimeZone.of("Europe/Moscow"))).sync("primary")

            val inserted = h.source.inserts.single()
            assertEquals(
                EventBoundary.Day(LocalDate(2026, 3, 4)),
                inserted.startsAt,
                "the day must be the day the task names, in every zone",
            )
            assertEquals(
                EventBoundary.Day(LocalDate(2026, 3, 5)),
                inserted.endsAt,
                "an all-day event ends when the next day begins",
            )
        }

    /** The same, west of UTC, where the old conversion lost a day in the other direction. */
    @Test
    fun `an all-day event keeps its day west of UTC`() =
        runTest {
            h.taskRepo.seed(h.task(title = "Day off", dueDate = LocalDate(2026, 3, 4)))

            h.engineWithApplier(h.applierIn(TimeZone.of("America/Los_Angeles"))).sync("primary")

            val inserted = h.source.inserts.single()
            assertEquals(
                EventBoundary.Day(LocalDate(2026, 3, 4)),
                inserted.startsAt,
                "the day must be the day the task names, in every zone",
            )
            assertEquals(EventBoundary.Day(LocalDate(2026, 3, 5)), inserted.endsAt)
        }

    /**
     * An unchanged all-day event is not written again.
     *
     * The day is compared as a day, so a settled all-day event does not look different on
     * every pass — which would bump the event on the user's calendar forever.
     */
    @Test
    fun `an unchanged all-day event is not written again`() =
        runTest {
            h.taskRepo.seed(h.task(title = "Day off", dueDate = LocalDate(2026, 3, 4)))
            val allDay =
                h.remoteEvent(title = "Day off").copy(
                    startsAt = EventBoundary.Day(LocalDate(2026, 3, 4)),
                    endsAt = EventBoundary.Day(LocalDate(2026, 3, 5)),
                )
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Day off",
                        startsAt = EventBoundary.Day(LocalDate(2026, 3, 4)),
                        endsAt = EventBoundary.Day(LocalDate(2026, 3, 5)),
                    ),
            )
            val engine = h.engineWith(allDay)

            engine.sync("primary")
            engine.sync("primary")

            assertTrue(h.source.patches.isEmpty(), "a settled all-day event must not be written")
            assertTrue(
                h.source.inserts.isEmpty(),
                "a settled all-day event must not be created again",
            )
        }

    /**
     * A task that becomes all-day gets an all-day event, and the old moment does not
     * survive as its end.
     *
     * The end of an all-day event is the next day, exclusively. Carrying the old instant
     * over would produce an event that ends before it starts — or one that ends on the
     * wrong day.
     */
    @Test
    fun `a task that becomes all-day gets an all-day event with an exclusive end`() =
        runTest {
            h.taskRepo.seed(h.task(title = "Same", dueDate = LocalDate(2026, 3, 4)))
            h.writeShadow(
                base =
                    EventShadow(
                        title = "Same",
                        startsAt = EventBoundary.Moment(h.noon),
                        endsAt = EventBoundary.Moment(h.onePm),
                    ),
            )

            h.engineWith(h.remoteEvent(title = "Same")).sync("primary")

            val patch = h.source.patches.single()
            assertEquals(EventBoundary.Day(LocalDate(2026, 3, 4)), patch.startsAt)
            assertEquals(
                EventBoundary.Day(LocalDate(2026, 3, 5)),
                patch.endsAt,
                "the end of an all-day event is the next day, exclusively",
            )
        }

    /**
     * A remote end that is absent stays absent, and the agreed one is not lost.
     *
     * `"end": null` is a command to clear the end of a meeting; an absent end in the
     * request is not. And an end the two sides agreed on must not disappear because
     * Google's copy of the event has none.
     */
    @Test
    fun `an absent remote end does not become a command to clear it`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = kotlinx.datetime.LocalTime(12, 0),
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

            h.engineWith(h.remoteEvent(title = "Old title", endsAt = null)).sync("primary")

            val patch = h.source.patches.single()
            assertEquals(
                EventBoundary.Moment(h.onePm),
                patch.endsAt,
                "the agreed end must survive a write that knows nothing about the end",
            )
        }

    /**
     * A failed write leaves the shadow alone.
     *
     * A shadow that records a write that never happened makes the next pass compare
     * against a state Google never accepted — and the change that was never applied
     * becomes invisible from then on.
     */
    @Test
    fun `a failed write leaves the shadow as it was`() =
        runTest {
            h.taskRepo.seed(
                h.task(
                    title = "New title",
                    dueDate = LocalDate(2026, 3, 4),
                    dueTime = kotlinx.datetime.LocalTime(12, 0),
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
            val failing =
                object : CalendarEventSource by h.source {
                    override suspend fun fetchChanges(
                        calendarId: String,
                        syncToken: String?,
                    ) = ChangePage(events = listOf(h.remoteEvent(title = "Old title")), nextSyncToken = "t1")

                    override suspend fun patch(
                        calendarId: String,
                        eventId: GoogleEventId,
                        etag: String?,
                        event: GoogleEvent,
                    ): GoogleEvent = error("Google said no")
                }
            val engine =
                GoogleSyncEngine(
                    eventSource = failing,
                    importWindow = ImportWindow.DEFAULT,
                    shadowDao = h.db.googleEventShadowDao(),
                    stateDao = h.db.calendarSyncStateDao(),
                    importDao = h.db.calendarImportEventDao(),
                    userId = h.userId.value,
                    clock = h.clock,
                    applier = h.applier(),
                )

            val result = engine.sync("primary")

            assertEquals(1, result.failed, "a failed write is counted, not swallowed")
            val shadow = h.db.googleEventShadowDao().get(h.userId.value, "primary", "evt-1")
            val base = EventShadowCodec.decodeOrEmpty(shadow?.baseJson.orEmpty())
            assertEquals(
                "Old title",
                base.title,
                "a write that failed must not be recorded as a write that happened",
            )
        }
}
