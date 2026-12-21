package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.core.ids.UuidIdGenerator
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowEntity
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadow
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowCodec
import com.singularity.todo.feature.calendarSync.domain.model.ChangePage
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleCalendarSummary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventStatus
import com.singularity.todo.feature.calendarSync.domain.model.ImportWindow
import com.singularity.todo.feature.calendarSync.domain.port.CalendarEventSource
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeReminderScheduler
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.time.Instant

/**
 * The harness the push tests share: a Google that records what it is asked, a task table,
 * and the engine that joins them.
 *
 * It lives in its own file because the push tests grew past the size a class is allowed
 * to be, and splitting the *tests* into two files is only possible when both halves can
 * build the same world. One harness, two test classes — the alternative is two copies of
 * the same fixtures, which is how two suites start disagreeing about what a push is.
 */
internal class GoogleSyncPushHarness {
    val t0 = Instant.fromEpochMilliseconds(1_700_000_000_000)
    val clock = MutableClock(t0)
    val utc = TimeZone.UTC
    val userId = TestUsers.DEFAULT

    val db = FakeAppDatabase()
    val taskRepo = FakeTaskRepository()
    val reminders = FakeReminderRepository()
    val scheduler = FakeReminderScheduler()
    val source = RecordingSource(emptyList())

    val noon = localDateTime(2026, 3, 4, 12, 0).toInstant(utc)
    val onePm = localDateTime(2026, 3, 4, 13, 0).toInstant(utc)
    val twoPm = localDateTime(2026, 3, 4, 14, 0).toInstant(utc)

    fun localDateTime(
        y: Int,
        mo: Int,
        d: Int,
        h: Int,
        mi: Int,
    ) = LocalDateTime(LocalDate(y, mo, d), LocalTime(h, mi))

    fun applier() = applierIn(utc)

    /** The same applier in another zone — the zone is what all-day dates used to slide in. */
    fun applierIn(timeZone: TimeZone) =
        GoogleTaskApplier(
            taskRepository = taskRepo,
            reminderRepository = reminders,
            reminderMutationCoordinator = ReminderMutationCoordinator(),
            reminderScheduler = scheduler,
            shadowDao = db.googleEventShadowDao(),
            importDao = db.calendarImportEventDao(),
            userId = userId,
            clock = clock,
            idGenerator = UuidIdGenerator,
            timeZone = { timeZone },
        )

    fun engineWith(vararg events: GoogleEvent) = engineWithApplier(applier(), *events)

    /**
     * An engine whose Google behaves like the incremental API.
     *
     * Google's cursor says "everything up to here has been delivered", so a source that
     * hands the same events back whatever the cursor says cannot show what a cursor does:
     * a pass that moved the cursor past a change it failed to apply would look exactly like
     * a pass that did not. This source delivers the events while the cursor is behind the
     * token, and nothing once the cursor has reached it — which is what Google does, and
     * what makes a lost change lost for good.
     *
     * [withApplier] turns the applier off, which is the engine's documented record-only
     * mode: a change that only the applier could write into a task has then nowhere to go.
     */
    fun engineWithIncrementalSource(
        token: String = TOKEN,
        vararg events: GoogleEvent,
        withApplier: Boolean = true,
    ) = GoogleSyncEngine(
        eventSource =
            object : CalendarEventSource by source {
                override suspend fun fetchChanges(
                    calendarId: String,
                    syncToken: String?,
                ) = ChangePage(
                    events = if (syncToken == token) emptyList() else events.toList(),
                    nextSyncToken = token,
                )
            },
        importWindow = ImportWindow.DEFAULT,
        shadowDao = db.googleEventShadowDao(),
        stateDao = db.calendarSyncStateDao(),
        importDao = db.calendarImportEventDao(),
        userId = userId.value,
        clock = clock,
        applier = if (withApplier) applier() else null,
    )

    fun engineWithApplier(
        applier: GoogleTaskApplier,
        vararg events: GoogleEvent,
    ) = GoogleSyncEngine(
        eventSource =
            object : CalendarEventSource by source {
                override suspend fun fetchChanges(
                    calendarId: String,
                    syncToken: String?,
                ) = ChangePage(events = events.toList(), nextSyncToken = "t1")
            },
        importWindow = ImportWindow.DEFAULT,
        shadowDao = db.googleEventShadowDao(),
        stateDao = db.calendarSyncStateDao(),
        importDao = db.calendarImportEventDao(),
        userId = userId.value,
        clock = clock,
        applier = applier,
    )

    /**
     * An engine whose Google holds a different set of events per calendar.
     *
     * The engine under test is the same one; what differs is the calendar a pass reads
     * and writes. A test that only ever syncs one calendar cannot see whether a pass
     * stays inside it — and a pass that does not is how an event ends up on the wrong
     * calendar, or on the calendar twice.
     */
    fun engineWithPerCalendar(eventsByCalendar: Map<String, List<GoogleEvent>>) =
        GoogleSyncEngine(
            eventSource = source.apply { this.eventsByCalendar = eventsByCalendar },
            importWindow = ImportWindow.DEFAULT,
            shadowDao = db.googleEventShadowDao(),
            stateDao = db.calendarSyncStateDao(),
            importDao = db.calendarImportEventDao(),
            userId = userId.value,
            clock = clock,
            applier = applier(),
        )

    suspend fun writeShadow(
        base: EventShadow,
        taskId: String = "task-1",
        calendarId: String = "primary",
        eventId: String = "evt-1",
    ) {
        db.googleEventShadowDao().upsert(
            GoogleEventShadowEntity(
                userId = userId.value,
                eventId = eventId,
                taskId = taskId,
                calendarId = calendarId,
                etag = "etag-1",
                baseJson = EventShadowCodec.encode(base),
                remoteUpdatedAt = null,
                lastSyncedAt = t0.toEpochMilliseconds(),
            ),
        )
    }

    fun remoteEvent(
        eventId: String = "evt-1",
        calendarId: String = "primary",
        title: String? = "Old title",
        // An hour long, like a real meeting: a start and an end at the same instant would
        // be an event that ends before it begins, and a test that never meant to talk
        // about the end should not carry one.
        endsAt: EventBoundary? = EventBoundary.Moment(onePm),
        location: String? = "Clinic",
        recurrenceRule: String? = null,
    ) = GoogleEvent(
        id = GoogleEventId(eventId),
        calendarId = calendarId,
        title = title,
        description = null,
        startsAt = EventBoundary.Moment(noon),
        endsAt = endsAt,
        location = location,
        recurrenceRule = recurrenceRule,
        status = GoogleEventStatus.Confirmed,
        etag = "etag-1",
        updatedAt = null,
        taskId = null,
    )

    /** A task with the fields the sync reads. */
    fun task(
        title: String,
        dueDate: LocalDate? = null,
        dueTime: LocalTime? = null,
        endDate: LocalDate? = null,
    ) = Task(
        id = TaskId("task-1"),
        title = title,
        dueDate = dueDate,
        dueTime = dueTime,
        endDate = endDate,
        createdAt = t0,
        updatedAt = t0,
        userId = userId,
    )
}

/**
 * A Google that records what it was asked to do.
 *
 * The recorded inserts and patches are the evidence a test reads: what the app sent, not
 * what it meant.
 */
internal class RecordingSource(private val events: List<GoogleEvent>) : CalendarEventSource {
    val patches = mutableListOf<GoogleEvent>()
    val inserts = mutableListOf<GoogleEvent>()

    /** Which calendar each write was addressed to. */
    val patchCalendars = mutableListOf<String>()
    val insertCalendars = mutableListOf<String>()

    /**
     * What each calendar holds.
     *
     * A pass reads one calendar, so a test that syncs two of them needs Google to answer
     * differently for each. Without this, both passes would read the same events and the
     * test could not tell whether the pass stayed inside the calendar it was given.
     */
    var eventsByCalendar: Map<String, List<GoogleEvent>> = emptyMap()

    /**
     * What each patch was addressed to, and what it was guarded with.
     *
     * The guard is the revision Google last gave: a write that presents it cannot
     * overwrite a change made elsewhere in the meantime, and a write that presents
     * none overwrites whatever is there.
     */
    val patchGuards = mutableListOf<PatchGuard>()

    /**
     * What Google stores after a patch.
     *
     * A hook, because the stored form is not the form that was sent: Google may normalise
     * a title, and the shadow has to record what Google holds — not what the app hoped for.
     */
    var patchResult: ((GoogleEvent) -> GoogleEvent)? = null

    override suspend fun listCalendars(): List<GoogleCalendarSummary> = emptyList()

    override suspend fun fetchChanges(
        calendarId: String,
        syncToken: String?,
    ) = ChangePage(events = eventsByCalendar[calendarId] ?: events, nextSyncToken = "token-1")

    override suspend fun insert(
        calendarId: String,
        event: GoogleEvent,
    ): GoogleEvent {
        inserts += event
        insertCalendars += calendarId
        return event.copy(id = GoogleEventId("generated-" + inserts.size))
    }

    override suspend fun patch(
        calendarId: String,
        eventId: GoogleEventId,
        etag: String?,
        event: GoogleEvent,
    ): GoogleEvent {
        patches += event
        patchCalendars += calendarId
        patchGuards += PatchGuard(eventId = eventId, etag = etag)
        return patchResult?.invoke(event) ?: event
    }

    override suspend fun get(
        calendarId: String,
        eventId: GoogleEventId,
    ) = GoogleEvent(id = eventId, calendarId = calendarId)

    override suspend fun cancel(
        calendarId: String,
        eventId: GoogleEventId,
        etag: String?,
    ) = Unit
}

/** One write to Google: which event, and which revision of it the write was guarded by. */
internal data class PatchGuard(val eventId: GoogleEventId, val etag: String?)

/** The cursor Google's incremental window ends at. */
internal const val TOKEN = "token-1"
