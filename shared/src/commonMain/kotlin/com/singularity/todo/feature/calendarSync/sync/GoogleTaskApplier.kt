package com.singularity.todo.feature.calendarSync.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingResult
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventDao
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventEntity
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowDao
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowEntity
import com.singularity.todo.feature.calendarSync.domain.logic.DefaultEventWindow
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowCodec
import com.singularity.todo.feature.calendarSync.domain.logic.EventWindow
import com.singularity.todo.feature.calendarSync.domain.logic.GoogleEventTaskMapper
import com.singularity.todo.feature.calendarSync.domain.logic.MergeResult
import com.singularity.todo.feature.calendarSync.domain.logic.toShadow
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventStatus
import com.singularity.todo.feature.calendarSync.domain.model.isAllDay
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.coroutines.flow.first
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Applies what Google said to the tasks and reminders those events map onto.
 *
 * ## Why this is separate from [GoogleSyncEngine]
 *
 * The engine decides *what* should change; this decides how that reaches the app's own
 * models. Keeping them apart is what lets the engine be tested against a fake event source
 * and three in-memory DAOs with no task table in sight, and it puts the mapping — the part
 * with the interesting edge cases — in a pure object that needs no coroutine scope at all.
 *
 * ## What it deliberately does not do
 *
 * It creates no reminders. Importing someone's calendar must not decide, on their behalf,
 * that a dentist appointment now nags them — a reminder is a promise the app makes and the
 * user has to agree to. It does move existing ones when a task is rescheduled, because a
 * reminder that fires at the old time for a task that no longer happens then is simply
 * wrong.
 */
class GoogleTaskApplier(
    private val taskRepository: TaskRepository,
    private val reminderRepository: ReminderRepository,
    /**
     * Re-arms the OS alarm for a reminder whose time moved.
     *
     * Not optional, and the reason is the shape of the bug it prevents. Writing a new
     * `fireAt` to Room is *not* rescheduling: nothing observes that table, and the alarm is
     * armed once when the reminder is created. So a reminder moved by a remote change kept
     * firing at the old time — for a task that no longer happens then — while the new time
     * had no alarm at all. Correct data, no user-visible effect, which is the hardest kind to
     * notice. Both platforms implement the port, so there is no desktop path to stub out.
     */
    private val reminderScheduler: ReminderScheduler,
    private val shadowDao: GoogleEventShadowDao,
    private val importDao: CalendarImportEventDao,
    private val userId: UserId,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val timeZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
    private val logger: Logger = Logger.withTag("GoogleTaskApplier"),
) {
    /** What one applier pass did, so a caller can report it without re-deriving anything. */
    data class ApplyResult(
        /** Foreign events turned into tasks. */
        val imported: Int = 0,
        /** Tasks whose fields a remote change rewrote. */
        val updated: Int = 0,
        /** Reminders moved because their task moved. */
        val remindersMoved: Int = 0,
        /** Imports that could not become tasks. */
        val failed: Int = 0,
    )

    /**
     * Converts every staged foreign event into a real, editable task.
     *
     * Runs after the page walk rather than per event, so a partially-read page cannot leave
     * tasks behind for events the pass later decided to skip.
     *
     * Failures are counted, not thrown: one event whose title the task validator rejects
     * must not abandon the other four hundred in the same import.
     */
    suspend fun adoptPendingImports(): ApplyResult {
        val pending = importDao.getAll(userId.value).filter { it.taskId == null }
        var imported = 0
        var failed = 0

        for (row in pending) {
            // Counting here and deciding there keeps the loop free of branches: two
            // `continue`s in one body meant the reader had to hold both failure shapes at
            // once to tell whether an event was skipped or half-imported.
            if (importOne(row)) imported++ else failed++
        }
        return ApplyResult(imported = imported, failed = failed)
    }

    /**
     * Imports one staged row, returning whether it became a task.
     *
     * Split out so [adoptPendingImports] reads as a tally over a list rather than as a
     * sequence of guards, and so this one's two failure modes are described in one place.
     */
    private suspend fun importOne(row: CalendarImportEventEntity): Boolean {
        val event = row.toGoogleEvent()
        // A cancelled event, or one the mapper cannot describe, has no task to create — so
        // the null is checked *before* the write, not reported as a failed write.
        val task =
            GoogleEventTaskMapper.newTask(
                event,
                TaskId(idGenerator.next()),
                userId,
                clock.now(),
                timeZone(),
            )
        if (task == null) {
            logger.w { "Could not import Google event ${row.eventId}: it is not a task-shaped event" }
            return false
        }

        // `create` returns a `Result` of its own, so a successful call can still be a
        // business failure — a validator, a constraint. That is not an exception and is not
        // caught by the wrapper; both outcomes have to be inspected separately, and
        // conflating them would report a constraint violation as a crash.
        val created = runCatchingResult { taskRepository.create(task) }
        val saved = created.getOrNull()?.getOrNull()
        if (saved == null) {
            logger.w(created.exceptionOrNull() ?: created.getOrNull()?.exceptionOrNull()) {
                "Could not import Google event ${row.eventId} as a task"
            }
            return false
        }

        importDao.linkTask(userId.value, row.calendarId, row.eventId, saved.id.value)
        // The shadow is what makes this event two-way from now on. Without it the next pass
        // sees an event with no recorded ancestor, every field reads as a conflict, and the
        // event is stuck: imported once, never synced again.
        shadowDao.upsert(
            GoogleEventShadowEntity(
                userId = userId.value,
                eventId = row.eventId,
                taskId = saved.id.value,
                calendarId = row.calendarId,
                etag = row.etag,
                baseJson = EventShadowCodec.encode(event.toShadow()),
                remoteUpdatedAt = null,
                lastSyncedAt = clock.now().toEpochMilliseconds(),
            ),
        )
        return true
    }

    /**
     * What [existing] should become, or null when there is nothing to write.
     *
     * The three ways of getting null — a merge that decided nothing for the task, a task
     * that has since been deleted, and an event that is no longer live — are one way from
     * the caller's side, because each means "no row left to write". Keeping them here is
     * what lets [applyRemoteChange] read as one linear path rather than four early exits.
     *
     * [existing] is passed in rather than fetched, so the row that is tested is the row that
     * is written: reading it twice could compare against one version and update another.
     */
    private fun rewrittenTask(
        existing: Task,
        edits: GoogleEventTaskMapper.TaskEdits,
    ): Task? {
        if (edits.isEmpty) return null
        // `updated == existing` is the "the merge wanted what we already have" case. It is
        // normal — the other side of a two-way sync usually agrees — and writing anyway
        // would bump `updatedAt` on every pass and make a settled task look permanently
        // edited, which is the kind of phantom change that then syncs back out to Google.
        return existing.withEdits(edits).takeIf { it != existing }
    }

    /**
     * The Google event the task behind [taskId] wants to be, or null when there is no such task.
     *
     * The engine calls this to get the *local* side of its 3-way merge. That side has to come
     * from the task. Reading it from the shadow instead — which is what this used to do
     * indirectly — makes "did the task change?" identically false for every field, so
     * [FieldOutcome.Push] can never be produced and nothing is ever written to Google.
     *
     * [remote] is carried through so the result keeps Google's identity (id, etag) and the
     * two fields the app has no model for. Only the app-owned fields come from the task, so a
     * task with no location cannot blank a real one on the user's calendar.
     */
    suspend fun desiredEventFor(
        taskId: TaskId,
        remote: GoogleEvent,
    ): GoogleEvent? {
        val task = taskRepository.get(taskId) ?: return null
        val tz = timeZone()
        // The start of the event the task wants: the same window the device
        // calendar gives it, so the two paths cannot drift apart.
        val window = DefaultEventWindow.forTask(task.dueDate, task.dueTime, tz)
        val start = window?.start ?: remote.startsAt
        return remote.copy(
            title = task.title,
            description = task.description,
            // A task with no date of its own has no opinion about the start: the
            // event keeps the time Google has, rather than the write asking Google
            // to move a real appointment to a day the user never chose.
            startsAt = start,
            // The event's end is Google's, not the task's. The task has no field for it —
            // the one it used to borrow is the deadline, and a promise about the work is
            // not the length of a meeting — so the remote's own end is carried over
            // untouched. The merge then reads it as "nobody moved it", and the write that
            // follows cannot shorten the user's meeting.
            endsAt = desiredEnd(window, remote),
        )
    }

    /**
     * The end the app wants the event to have.
     *
     * The end of an event is Google's: the task has no field for it, and the one it used
     * to borrow — the deadline — is a promise about the work, not a length. So Google's end
     * is carried over, and the merge reads that as "nobody moved it".
     *
     * Two cases are not Google's to keep:
     *
     * - the event changed kind. An all-day event that became timed (or the other way
     *   round) cannot keep the old end: a moment is not an exclusive day, and a day is
     *   not a moment. The window rule is the only end the app knows how to make for the
     *   new shape.
     * An event with no end stays without one: the app does not invent an end for a
     * meeting whose end it was never told about.
     */
    private fun desiredEnd(
        window: EventWindow?,
        remote: GoogleEvent,
    ): EventBoundary? {
        if (window == null) return remote.endsAt
        val remoteIsAllDay = remote.startsAt?.isAllDay
        val startIsAllDay = window.start.isAllDay
        val kindChanged =
            remoteIsAllDay != null && startIsAllDay != null && remoteIsAllDay != startIsAllDay
        if (kindChanged) return window.end
        return remote.endsAt
    }

    /**
     * Every task that should have a Google event, as the event it wants.
     *
     * The selection rule is [Task.belongsOnACalendar], shared with the system-calendar
     * worker and the dirty-hash provider. It used to be spelled out here with a comment
     * saying it "deliberately matches" the other two, which is the arrangement that let
     * them drift.
     *
     * A task with no date of its own still gets an event: Google needs a start for an
     * event and rejects a request without one, so the window falls back to the device
     * calendar's rule for such a task — all-day, today. The rule is the app's own and it
     * lives in one place, so the two paths cannot drift apart.
     */
    suspend fun desiredEvents(calendarId: String): List<GoogleEvent> =
        taskRepository
            .observeAll()
            .first()
            .filter { it.belongsOnACalendar }
            .map { it.asDesiredEvent(calendarId) }

    /**
     * [remote] with this task's own fields applied over it.
     *
     * The inverse of what the pull path does, and the reason both exist rather than one
     * shared helper: walking *to* Google must not carry the task's absent location and null
     * recurrence over a real event, and walking *from* Google must not carry Google's values
     * onto the task.
     */
    private fun Task.asDesiredEvent(calendarId: String): GoogleEvent {
        val tz = timeZone()
        // The window of an event the app creates. Google's API wants a start and an
        // end, and it does not invent the end: an event with a start and no end is a
        // rejected request, not an event. The rule is the app's own — the same window
        // the device calendar gives a task — and it is in one place, so the two paths
        // cannot drift apart.
        val window =
            DefaultEventWindow.forTaskOrToday(
                dueDate,
                dueTime,
                clock.now().toLocalDateTime(tz).date,
                tz,
            )
        return GoogleEvent(
            // A placeholder. Nothing local knows a Google event id: the planner substitutes
            // the stored one for an existing event, and `insert` mints the first real one.
            id = GoogleEventId(PLACEHOLDER_EVENT_ID),
            calendarId = calendarId,
            title = title,
            description = description,
            startsAt = window.start,
            // The end of an event the app creates. It is not the task's deadline: a
            // promise about the work is not the length of a meeting. Once the event
            // exists, its end is Google's, and every later write carries it over.
            endsAt = window.end,
            // Never from the task. The app does not parse RFC 5545 and the rule has to
            // round-trip byte-identical, so it stays null and the planner keeps Google's copy.
            location = null,
            recurrenceRule = null,
            status = GoogleEventStatus.Confirmed,
            etag = null,
            updatedAt = null,
            taskId = id.value,
        )
    }

    /**
     * Applies the `ApplyToTask` half of [merge] to the task behind [taskId].
     *
     * Reports zero when nothing was written: a merge that decided nothing for the task, a
     * task that has since been deleted, and an event that is no longer live all land here,
     * because in each case there is nothing left to write to.
     *
     * The row is read and written in one repository transaction: the edit is made on the
     * task as the database holds it now, not on a snapshot that another writer has already
     * replaced. A stale whole-row [com.singularity.todo.feature.tasks.domain.port.TaskRepository.update]
     * would silently drop the other writer's fields and then move the reminders by the
     * delta of a write that never should have happened.
     */
    suspend fun applyRemoteChange(
        taskId: TaskId,
        merge: MergeResult,
        remote: GoogleEvent,
    ): ApplyResult {
        val edits = editsToApply(merge, remote) ?: return ApplyResult()
        return when (val outcome = writeEdits(taskId, edits)) {
            is WriteOutcome.Written -> {
                // Only a move drags the reminders. Rescheduling on a rename would shift a
                // notification by however many characters the new title happens to have.
                val moved = if (edits.movesTime) moveReminders(outcome.before, outcome.after) else 0
                ApplyResult(updated = 1, remindersMoved = moved)
            }

            is WriteOutcome.Failed -> {
                logger.w(outcome.error) {
                    "Could not apply Google change to task $taskId"
                }
                ApplyResult(failed = 1)
            }

            WriteOutcome.NotFound, WriteOutcome.Unchanged -> {
                ApplyResult()
            }
        }
    }

    /**
     * The edits the merge asks for, or null when there is nothing to write.
     *
     * An event that is no longer live and a merge that decided nothing for the task
     * are the same case: there is nothing left to write to.
     */
    private fun editsToApply(
        merge: MergeResult,
        remote: GoogleEvent,
    ): GoogleEventTaskMapper.TaskEdits? {
        if (!remote.isLive) return null
        val edits = GoogleEventTaskMapper.editsFor(merge, timeZone())
        return edits.takeIf { !it.isEmpty }
    }

    /**
     * The write of the edits to the task, and what it did.
     *
     * The transform runs inside the repository's write transaction, so it sees the
     * row the database holds at the moment of the write. The before/after pair is the
     * one that was actually written — and it is captured here, not read again, because
     * a second read could observe a later writer and move the reminders by the wrong
     * delta.
     */
    private suspend fun writeEdits(
        taskId: TaskId,
        edits: GoogleEventTaskMapper.TaskEdits,
    ): WriteOutcome {
        var before: Task? = null
        var after: Task? = null
        val written =
            taskRepository.updateWith(taskId) { current ->
                val updated = rewrittenTask(current, edits)
                if (updated == null) {
                    current
                } else {
                    before = current
                    after = updated
                    updated
                }
            }
        return written.fold(
            onSuccess = {
                val beforeTask = before
                val afterTask = after
                if (beforeTask == null || afterTask == null) {
                    WriteOutcome.Unchanged
                } else {
                    WriteOutcome.Written(beforeTask, afterTask)
                }
            },
            onFailure = { error ->
                // A task that disappeared between the merge and the write is the same
                // "nothing left to write to" case as a deleted task seen up front — the
                // engine will notice on the next pass, and counting it as a failed write
                // would make a normal deletion look like a sync error.
                if (error is AppError.NotFound) {
                    WriteOutcome.NotFound
                } else {
                    WriteOutcome.Failed(error)
                }
            },
        )
    }

    /**
     * What one write of the remote change to a task did.
     *
     * The four cases are the four answers the caller has to tell apart: the row
     * was rewritten, the row was not there any more, the write was refused, or
     * the merge did not change the row. They are a type rather than a set of
     * early exits, so the answer reaches the caller as one value.
     */
    private sealed interface WriteOutcome {
        /** The row was rewritten: [before] is what it was, [after] what it is. */
        data class Written(val before: Task, val after: Task) : WriteOutcome

        /** The task was not there any more — there was nothing left to write to. */
        data object NotFound : WriteOutcome

        /** The write was refused, and [error] is the cause it failed with. */
        data class Failed(val error: Throwable) : WriteOutcome

        /** The merge did not change the row, so nothing was written. */
        data object Unchanged : WriteOutcome
    }

    /**
     * Moves a task's one-shot reminders to follow its new due time.
     *
     * The offset is preserved rather than recomputed: the user chose "10 minutes before",
     * and a task that moved from Tuesday to Thursday should still be "10 minutes before".
     *
     * Recurring reminders are left alone. Their `fireAt` is the next occurrence of a
     * pattern the app recomputes, not a single point in time, and rewriting it from a new
     * due date would corrupt the series rather than move it.
     *
     * ## What a move is allowed to leave behind
     *
     * A move is not one write, it is three acts on two halves of one reminder: the row in
     * the database and the alarm in the OS. The two have to agree. A row that says a time
     * no alarm will fire is a reminder that never arrives; a live alarm over a row that
     * says something else delivers the reminder at the wrong moment — earlier than the
     * user asked for, because the delivery reads the row by id and never checks its
     * `fireAt` against the alarm that fired.
     *
     * So the move is done in the only order that cannot leave the two apart:
     *
     * 1. **Cancel the old alarm, and require the confirmation.** While the old alarm may
     *    still be armed, a replacement for the same reminder cannot be armed safely, and
     *    the row must keep the old time — the old alarm may still fire, and it fires at
     *    the old time.
     * 2. **Arm the replacement.** If the arm is refused — a past-due time, a manager that
     *    would not arm it — nothing is written: the row keeps the old time and the
     *    previous alarm is put back, so the reminder still exists as the user left it.
     * 3. **Write the new time.** The row is written last, once the alarm exists, so the
     *    database never holds a time that no alarm will fire. If the write fails, the new
     *    alarm is dropped and the previous one restored.
     *
     * A reminder that only got its row rewritten is **not** moved: the notification would
     * still fire at the old time, and counting it would tell the sync engine that the
     * reminders follow the task when they do not.
     *
     * ## A move that lands in the past
     *
     * Both schedulers refuse to arm a past-due alarm — a moment that has passed cannot
     * produce a notification. So a move that lands in the past is not a move: the arm is
     * refused, the row keeps the time it had, and the previous alarm is put back. The
     * reminder the user set up therefore survives the move instead of being rewritten to
     * a time that can never fire, and what happens to a reminder whose moment has passed
     * is the next re-arm's decision, not this method's.
     */
    private suspend fun moveReminders(
        before: Task,
        after: Task,
    ): Int {
        val tz = timeZone()
        val oldDue =
            before.dueDate
                ?.atTime(before.dueTime ?: MIDNIGHT)
                ?.toInstant(tz)
                ?.toEpochMilliseconds()
        val newDue =
            after.dueDate
                ?.atTime(after.dueTime ?: MIDNIGHT)
                ?.toInstant(tz)
                ?.toEpochMilliseconds()
        if (oldDue == null || newDue == null || oldDue == newDue) return 0

        val deltaMs = newDue - oldDue
        val taskId = before.id
        var moved = 0
        reminderRepository
            .watchByTask(taskId)
            .first()
            .filter { it.recurringPattern == null }
            .forEach { reminder ->
                if (moveReminder(reminder, deltaMs)) moved++
            }
        return moved
    }

    /**
     * Moves one reminder, and reports whether it moved.
     *
     * The order and the compensation are described on [moveReminders]; this is that
     * description as code. Every failure ends with the reminder in a state the user can
     * still understand: the row keeps the time it had, and the alarm that belongs to it
     * is either the one that was already there or the one that is put back.
     */
    private suspend fun moveReminder(
        reminder: Reminder,
        deltaMs: Long,
    ): Boolean {
        val shifted = reminder.copy(fireAt = reminder.fireAt + deltaMs)

        // 1. The old alarm has to be gone before a replacement can be armed, and its
        //    disappearance has to be confirmed. An unconfirmed cancellation means the old
        //    alarm may still be live: arming a replacement over it would leave two alarms
        //    for one reminder, and writing the new time would make the old alarm deliver
        //    the reminder before the time the user chose.
        val cancelled = runCatchingResult { reminderScheduler.cancel(reminder.id, userId) }
        val outcome = cancelled.getOrNull()
        if (outcome !is ReminderCancelOutcome.Cancelled) {
            // Two ways to get here: the cancellation itself failed, or it answered that
            // it could not confirm the alarm is gone. Both mean the same thing for the
            // move — the old alarm may still be live — and both say why in the log.
            val detail =
                (outcome as? ReminderCancelOutcome.Unconfirmed)?.reason
                    ?: cancelled.exceptionOrNull()?.message
                    ?: "the cancellation failed"
            logger.w(cancelled.exceptionOrNull()) {
                "The previous alarm of reminder ${reminder.id.value} could not be confirmed " +
                    "stopped ($detail); its time was left where it was"
            }
            return false
        }

        // 2. The replacement alarm, before the row. A row that says a time no alarm will
        //    fire is a reminder that never arrives, and the write is the cheap, reversible
        //    half — the arm is not.
        val armed = runCatchingResult { reminderScheduler.schedule(shifted) }
        if (armed.isFailure) {
            // The old alarm is gone and the new one was refused — a past-due time, or a
            // manager that would not arm it. The row still says the old time, so the old
            // alarm is the one that belongs to it: put it back.
            restorePreviousAlarm(reminder)
            logger.w(armed.exceptionOrNull()) {
                "Could not arm the new alarm of reminder ${reminder.id.value}; " +
                    "its time was left where it was"
            }
            return false
        }

        // 3. The row, last. `upsert` returns a `Result` of its own, so a successful call
        //    can still be a business failure — a constraint, a write the database
        //    refused. That is not an exception, so both outcomes are inspected separately:
        //    a row that was not written is a row that still says the old time.
        val persisted = runCatchingResult { reminderRepository.upsert(shifted) }
        val saved = persisted.getOrNull()?.isSuccess == true
        if (!saved) {
            // The alarm is armed but the row was not written. Drop the new alarm and put
            // the previous one back: the row never held the new time, so the previous
            // alarm is the one that belongs to it.
            val dropped = runCatchingResult { reminderScheduler.cancel(shifted.id, userId) }
            if (dropped.getOrNull() !is ReminderCancelOutcome.Cancelled) {
                // The new alarm may still be armed over a row that kept its old time.
                // The move cannot undo that — the platform did not confirm the stop — so
                // it is said out loud rather than left to be discovered at fire time.
                logger.w(dropped.exceptionOrNull()) {
                    "The new alarm of reminder ${reminder.id.value} could not be confirmed " +
                        "stopped; it may fire over the row that kept its old time"
                }
            }
            restorePreviousAlarm(reminder)
            logger.w(persisted.exceptionOrNull() ?: persisted.getOrNull()?.exceptionOrNull()) {
                "Could not move reminder ${reminder.id.value} with task ${reminder.taskId.value}"
            }
            return false
        }
        return true
    }

    /**
     * Puts the previous alarm back after a move that did not happen.
     *
     * Best effort, and deliberately not fatal: the previous moment may be in the past by
     * now — the task moved earlier — and both schedulers refuse a past-due arm. The
     * failure is logged rather than raised, because a row whose alarm is missing is
     * recoverable by the next re-arm, while an exception here would abandon the rest of
     * the import and the task edits already applied.
     */
    private suspend fun restorePreviousAlarm(reminder: Reminder) {
        runCatchingResult { reminderScheduler.schedule(reminder) }
            .onFailure { error ->
                logger.w(error) {
                    "Could not restore the previous alarm of reminder ${reminder.id.value}"
                }
            }
    }

    private fun Task.withEdits(edits: GoogleEventTaskMapper.TaskEdits): Task =
        copy(
            // A remotely-cleared title still has to leave the task with a name; `Task.title`
            // is not nullable, so the same placeholder the mapper uses applies here.
            title =
                if (GoogleEventTaskMapper.TaskField.Title in edits.changed) {
                    edits.title ?: GoogleEventTaskMapper.UNTITLED
                } else {
                    title
                },
            description =
                if (GoogleEventTaskMapper.TaskField.Description in edits.changed) {
                    edits.description
                } else {
                    description
                },
            dueDate = if (GoogleEventTaskMapper.TaskField.DueDate in edits.changed) edits.dueDate else dueDate,
            dueTime = if (GoogleEventTaskMapper.TaskField.DueTime in edits.changed) edits.dueTime else dueTime,
            updatedAt = clock.now(),
        )

    /**
     * Rebuilds the event a staged import row came from.
     *
     * The row is a projection of the event, so this is a lossy round trip — the fields the
     * table does not carry come back absent. That is sound precisely because the row was
     * written from an event the mapper can describe, and because the shadow written
     * alongside it records the same values: the merge's ancestor is this shape, not the
     * full original.
     */
    private fun CalendarImportEventEntity.toGoogleEvent() =
        GoogleEvent(
            id = GoogleEventId(eventId),
            calendarId = calendarId,
            title = title,
            description = description,
            startsAt = startsAt?.let { boundaryOf(it) },
            endsAt = endsAt?.let { boundaryOf(it) },
            location = location,
            recurrenceRule = recurrenceRule,
            status = GoogleEventStatus.Confirmed,
            etag = etag,
            updatedAt = null,
            taskId = null,
        )

    /**
     * The boundary a staged row carries.
     *
     * The row stores an all-day boundary as the UTC midnight of the day, which is the one
     * instant that names the day itself; reading it back gives the same calendar day in
     * every zone.
     */
    private fun CalendarImportEventEntity.boundaryOf(millis: Long): EventBoundary {
        val instant = Instant.fromEpochMilliseconds(millis)
        return if (allDay) {
            EventBoundary.Day(instant.toLocalDateTime(TimeZone.UTC).date)
        } else {
            EventBoundary.Moment(instant)
        }
    }

    private companion object {
        val MIDNIGHT = LocalTime(0, 0)

        /**
         * Stands in for "no Google event yet" in a desired-event built from a task.
         *
         * A constant rather than a fresh random id on every call: the planner matches tasks to
         * events by `taskId`, never by event id, so this value only has to be *stable and
         * obviously-not-real*. Making it random would suggest it means something.
         */
        const val PLACEHOLDER_EVENT_ID = "__none__"
    }
}
