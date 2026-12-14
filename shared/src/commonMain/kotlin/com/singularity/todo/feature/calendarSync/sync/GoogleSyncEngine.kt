package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventDao
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventEntity
import com.singularity.todo.feature.calendarSync.data.CalendarSyncStateDao
import com.singularity.todo.feature.calendarSync.data.CalendarSyncStateEntity
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowDao
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowEntity
import com.singularity.todo.feature.calendarSync.domain.logic.BidirectionalMerge
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadow
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowCodec
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowRef
import com.singularity.todo.feature.calendarSync.domain.logic.FieldOutcome
import com.singularity.todo.feature.calendarSync.domain.logic.GooglePushAction
import com.singularity.todo.feature.calendarSync.domain.logic.GooglePushPlanner
import com.singularity.todo.feature.calendarSync.domain.logic.MergeResult
import com.singularity.todo.feature.calendarSync.domain.logic.toShadow
import com.singularity.todo.feature.calendarSync.domain.model.ChangePage
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.ImportWindow
import com.singularity.todo.feature.calendarSync.domain.model.isAllDay
import com.singularity.todo.feature.calendarSync.domain.port.CalendarEventSource
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlin.time.Clock

/**
 * Reconciles one Google calendar with the local tasks.
 *
 * ## Pull before push
 *
 * Pushing first would write our idea of an event to Google before we had heard about the
 * other device's edit to it, and that edit would be lost. Pulling first means every write
 * is made against a state we have just read.
 *
 * ## The cursor moves last
 *
 * An incremental token summarises a window of changes. If the process dies part-way through
 * the pages, the cursor must not have moved: re-running is cheap, advancing past an unread
 * page skips those changes permanently. So the token is stored once, after the entire walk.
 *
 * ## One mutex, because the pull writes what a later pass reads
 *
 * Two passes sharing the shadow rows would interleave: one reading a row the other is
 * rewriting, and both concluding the event changed when it had not.
 *
 * ## What this class does *not* do
 *
 * It does not touch tasks. Turning a remote title into a task title, or rescheduling a
 * reminder, is the task layer's business. This one records what Google said and what it was
 * told, which is what keeps it testable with a fake event source and in-memory DAOs — and
 * why the task applier is separate work rather than more of this.
 */
class GoogleSyncEngine(
    private val eventSource: CalendarEventSource,
    private val shadowDao: GoogleEventShadowDao,
    private val stateDao: CalendarSyncStateDao,
    private val importDao: CalendarImportEventDao,
    private val userId: String,
    private val clock: Clock,
    private val provider: String = PROVIDER_GOOGLE,
    /**
     * No default, so there is one place the window is chosen.
     *
     * It used to be `= ImportWindow.DEFAULT`, and the event source had the same default,
     * and the settings screen read the constant a third time. Three sites, no compiler
     * error if one changed. Bound in `calendarSyncModule()` and injected everywhere.
     */
    private val importWindow: ImportWindow,
    /**
     * Whether events this app did not create are pulled in as tasks.
     *
     * Separate from the engine's existence because the two directions are separable: a user
     * may want their own tasks on their Google calendar — the projection they had before
     * this feature existed — without wanting the rest of their life imported alongside. The
     * flag gates only the import branch; the push of the app's own events is untouched, so
     * turning it off never silently stops a sync the user was relying on.
     *
     * Read at pass time rather than captured, so flipping the switch takes effect on the
     * next run without the engine being rebuilt. Suspending because the setting lives in a
     * flow-backed store: capturing the value at construction would freeze the toggle at
     * whatever it was when the engine was built, which for a per-profile factory is very
     * likely to be the wrong profile's answer.
     */
    private val importForeignEvents: suspend () -> Boolean = { true },
    /**
     * Applies the merge's task-side decisions to tasks and reminders.
     *
     * Injected rather than constructed so this class stays testable with no task table in
     * sight, and so the split is explicit: this engine decides *what* changed, the applier
     * decides how that reaches the app's own models. A null applier is legal and means
     * "record only" — the engine then computes every merge decision and applies none of it,
     * which is useful in tests and honest about the fact that nothing else is doing it.
     * A change that only the applier could write into a task stays *pending* in that mode:
     * the shadow does not record it as applied and the cursor does not move past it, so the
     * change is delivered again — and applied — once an applier is wired in.
     */
    private val applier: GoogleTaskApplier? = null,
) : GoogleSyncPass {
    private val mutex = Mutex()

    /** What one pass did, so a caller can report it without re-deriving anything. */
    data class PassResult(
        /** Events read from Google, excluding cancellations. */
        val seen: Int = 0,
        /** Events this app wrote to Google. */
        val pushed: Int = 0,
        /** Foreign events offered to the user. */
        val imported: Int = 0,
        /** Events adopted after an interrupted write left no shadow. */
        val adopted: Int = 0,
        /** Fields where both sides changed the same value and the write was held back. */
        val heldBack: Int = 0,
        /** A dead cursor forced a full re-listing. A normal outcome, not a failure. */
        val neededFullResync: Boolean = false,
        /** Tasks the applier created from foreign events. */
        val tasksCreated: Int = 0,
        /** Tasks the applier rewrote because Google moved a field. */
        val tasksUpdated: Int = 0,
        /** Reminders moved because their task moved. */
        val remindersMoved: Int = 0,
        /** Writes that failed, whether to Google or into the app. */
        val failed: Int = 0,
        /**
         * Whether the incremental cursor moved.
         *
         * False when a remote change could not be written — to the task or to Google — and
         * the cursor therefore stayed where it was, so that the next pass reads the same
         * window again and the change is delivered once more. A caller that reports sync
         * health can say "the calendar is up to date" only when this is true.
         */
        val cursorAdvanced: Boolean = true,
    )

    /** Tally for one pass. Private because it never escapes. */
    private class Counts {
        var pushed = 0
        var imported = 0
        var adopted = 0
        var heldBack = 0
        var failed = 0
        var tasksUpdated = 0
        var remindersMoved = 0
    }

    /**
     * Runs one pass against [calendarId].
     *
     * One pass, both directions: Google is read first, and any write is made against what
     * was just read. There is deliberately no separate push pass — it would have to
     * re-derive which fields the task layer changed, duplicating the merge, and it would
     * write before it knew about the other device's edit.
     *
     * Every pass is serialised, so a second caller waits rather than interleaving.
     *
     * The mutex is what makes overlapping callers safe, not a re-check.
     */
    override suspend fun sync(calendarId: String): PassResult = mutex.withLock { pull(calendarId) }

    private suspend fun pull(calendarId: String): PassResult {
        val state = stateDao.get(userId, provider, calendarId)
        var firstPage = eventSource.fetchChanges(calendarId, state?.nextSyncToken)
        var neededFullResync = false

        if (firstPage.requiresFullResync) {
            // A dead token is a normal outcome, not a failure. Drop it and read everything.
            stateDao.invalidateToken(userId, provider, calendarId)
            firstPage = eventSource.fetchChanges(calendarId, null)
            neededFullResync = true
        }

        val counts = Counts()
        val liveEventIds = mutableListOf<String>()

        // Event ids whose shadow must survive this pass even though they are not live.
        // A tombstone written by `applyEvent` in this same pass would otherwise be removed
        // moments later by the sweep below, and the tombstone's entire purpose is to outlive
        // the pass that created it.
        val tombstoneIds = mutableListOf<String>()
        var finalSyncToken: String? = null

        // Walk every page, and take the token only from the last one. Google sends
        // `nextSyncToken` with the final page alone; a token from any other page describes a
        // window this pass has not read, and those changes would then be skipped forever.
        var page: ChangePage? = firstPage
        while (page != null) {
            page.events.forEach { event ->
                applyEvent(event, calendarId, liveEventIds, tombstoneIds, counts)
            }
            finalSyncToken = if (page.hasMorePages) null else page.nextSyncToken
            page =
                if (page.hasMorePages) {
                    eventSource.fetchChanges(calendarId, page.nextPageToken)
                } else {
                    null
                }
        }

        val now = clock.now().toEpochMilliseconds()
        // The cursor says "everything up to here has been delivered". That is only true
        // when every change in this window was *applied*, not merely read: a remote change
        // whose write into the task was refused is still waiting, and a cursor that moved
        // past it would take it out of the next incremental window for good. The change
        // would never be delivered again, and nothing would report that it was lost.
        //
        // So the cursor only moves when the pass had no failed write of its own. A failure
        // on the *local* side — an insert Google refused, an offer that could not become a
        // task — does not hold it back: those are retried from the local state (the planner
        // still sees the task, the staged row is still staged), and the remote window they
        // belong to has been read and reconciled.
        val appliedCleanly = counts.failed == 0
        // What the cursor was before this pass. A full resync invalidated it, and a pass
        // that failed after that must leave it invalid: the next pass has to read the whole
        // calendar again, not continue from a token that describes a window this pass
        // never finished.
        val previousToken = if (neededFullResync) null else state?.nextSyncToken
        stateDao.upsert(
            (state ?: newState(calendarId)).copy(
                nextSyncToken = if (appliedCleanly) finalSyncToken else previousToken,
                lastFullSyncAt = if (neededFullResync) now else state?.lastFullSyncAt,
                lastPullAt = now,
            ),
        )

        val retainedEventIds = liveEventIds + tombstoneIds
        // Scoped to this calendar: a pass knows the events of the calendar it read, and the
        // events of another calendar are simply not in that set. Sweeping them would
        // delete the other calendar's mappings, and the next pass over that calendar
        // would create its events a second time.
        if (retainedEventIds.isNotEmpty()) shadowDao.deleteNotIn(userId, calendarId, retainedEventIds)
        // Rows age out rather than accumulating: an import the user did not ask for, kept
        // forever, is a list that gets steadily harder to trust.
        importDao.deleteOlderThan(userId, importWindow.startInclusive(clock.now()).toEpochMilliseconds())

        // After the walk, never during it: an event staged on page 1 is only converted once
        // the pass knows it read every page, so a pass that dies half-way does not leave
        // tasks behind for events it never finished reconciling.
        val applied = applier?.adoptPendingImports() ?: GoogleTaskApplier.ApplyResult()

        // The other direction, over the local side.
        //
        // The pull walk above is structurally incapable of noticing a task that has no Google
        // event *at all* — such a task never appears in Google's listing, so nothing in the
        // pages above can mention it. Without this walk, creating a task would never put it on
        // the calendar, which is the one thing the system-calendar path has always done.
        val pushedNew = pushLocalTasks(calendarId)

        return PassResult(
            seen = liveEventIds.size,
            pushed = counts.pushed + pushedNew.written,
            imported = counts.imported + applied.imported,
            adopted = counts.adopted,
            heldBack = counts.heldBack,
            neededFullResync = neededFullResync,
            tasksCreated = applied.imported,
            tasksUpdated = counts.tasksUpdated,
            remindersMoved = counts.remindersMoved + applied.remindersMoved,
            failed = counts.failed + applied.failed + pushedNew.failed,
            cursorAdvanced = appliedCleanly,
        )
    }

    /** What a local-side push pass managed. */
    private data class PushOutcome(val written: Int = 0, val failed: Int = 0)

    /**
     * Writes Google events for tasks that do not have one yet.
     *
     * Existing events are *not* handled here — those were reconciled field-by-field during the
     * pull walk, where the live `etag` and the merge are both already in hand. This is
     * strictly the create case, which is the one the pull walk cannot see.
     */
    private suspend fun pushLocalTasks(calendarId: String): PushOutcome {
        val applier = applier ?: return PushOutcome()
        val desired = applier.desiredEvents(calendarId)
        if (desired.isEmpty()) return PushOutcome()

        // Mapped to the domain read model here, at the boundary: the planner is domain logic
        // and must not know what a Room row is. `ArchitectureTest` enforces the direction.
        val plan =
            GooglePushPlanner.plan(
                desired,
                shadowDao.getAll(userId).map {
                    EventShadowRef(
                        eventId = it.eventId,
                        calendarId = it.calendarId,
                        taskId = it.taskId,
                        etag = it.etag,
                        lastSyncedAt = it.lastSyncedAt,
                        base = EventShadowCodec.decodeOrEmpty(it.baseJson),
                    )
                },
                calendarId = calendarId,
            )
        var written = 0
        var failed = 0

        // A patch belongs to the pull walk, which already settled it against a live etag.
        // Re-issuing it here would race the merge it just resolved, so it is filtered out
        // rather than skipped inside the loop — one exit per loop, not two.
        for (action in plan.filterIsInstance<GooglePushAction.Insert>()) {
            // Google wants a start *and* an end on an insert, and it does not
            // invent the end: an event with a start and no end is a rejected
            // request, not an event. The window comes from the task's own due
            // date, so this is a guard on the invariant and not a policy of its
            // own — and it keeps a bug in the window rule from becoming a
            // rejected request on the user's calendar.
            if (action.event.startsAt == null || action.event.endsAt == null) {
                failed++
                continue
            }
            // The stored form is authoritative, not what we asked for: Google may normalise a
            // title or a time zone, and writing back what we *sent* would make every later
            // merge see a difference that does not exist.
            val stored =
                runCatchingCancellable { eventSource.insert(calendarId, action.event) }
                    .getOrNull()
            if (stored == null) {
                failed++
            } else {
                writeShadow(calendarId, stored, taskId = action.taskId.value)
                written++
            }
        }
        return PushOutcome(written, failed)
    }

    private suspend fun applyEvent(
        event: GoogleEvent,
        calendarId: String,
        liveEventIds: MutableList<String>,
        tombstoneIds: MutableList<String>,
        counts: Counts,
    ) {
        if (!event.isLive) {
            // Cancelled, not deleted. The task survives, and the mapping is kept as a
            // tombstone rather than deleted: the push planner reads the shadow set to decide
            // what still needs creating, so "cancelled" and "never synced" must not look the
            // same. Deleting the row here made the user's cancellation re-create the event on
            // the next pass — the comment below used to say so, and the code did the opposite.
            tombstone(calendarId, event, tombstoneIds)
            return
        }
        liveEventIds += event.id.value

        val existing = shadowDao.get(userId, calendarId, event.id.value)
        if (existing == null) {
            if (event.taskId != null) {
                // Ours, but the shadow is missing: an insert was interrupted before its row
                // was written. Adopting the orphan is what stops a second identical event
                // appearing on the next pass.
                writeShadow(calendarId, event, taskId = event.taskId)
                counts.adopted++
            } else if (importForeignEvents()) {
                importDao.upsert(event.toImportRow())
                counts.imported++
            }
            return
        }

        val base = EventShadowCodec.decodeOrEmpty(existing.baseJson)
        // The local side of the merge has to come from the *task*, not from the shadow.
        //
        // An earlier version passed `event.withFieldsFrom(base)` here, which makes `ours`
        // identical to `base` field for field — so `localChanged` in BidirectionalMerge is
        // permanently false, `FieldOutcome.Push` can never be produced, and the branch below
        // that calls `patch` was unreachable. The result was a feature that was called
        // two-way and could only pull: renaming a task never reached the calendar, and no
        // test caught it because the two tests that touch the patch list assert it stays
        // empty. The applier owns tasks, so the engine asks it rather than reading them.
        val desired =
            existing.taskId
                ?.let { applier?.desiredEventFor(TaskId(it), event) }
                ?: event.withFieldsFrom(base)
        val merge =
            BidirectionalMerge.merge(
                ours = desired,
                theirs = event,
                base = base,
            )

        // What Google holds after this pass. It starts as the event we read and
        // becomes the event Google stored after our write — the shadow must
        // record the second, not the first, or the next pass compares against
        // a state that is no longer there.
        var googleState = event
        // Whether the half of the merge that belongs to the task was written. It is the
        // answer to "did the local side catch up", and it decides what the shadow may
        // record: a change that was not applied cannot be recorded as applied.
        var appliedToTask = true

        if (merge.requiresAttention) {
            // Both sides changed the repeat rule. The write is held: a local series
            // regeneration changes how many occurrences exist, and that is not ours to
            // decide silently. The disagreement persists until a human resolves it.
            counts.heldBack++
        } else {
            if (merge.pushes.isNotEmpty()) {
                // Only the app-owned fields come from the task. Location and the RRULE stay
                // Google's, because the app has no model for the first and deliberately does
                // not parse the second — sending either would blank a real location and
                // rewrite a series on the user's calendar.
                // A write that fails must not be recorded as a write that happened: the
                // shadow would then hold a state Google never accepted, and the next pass
                // would compare against it and see no difference — a change that was
                // never applied would be invisible from then on.
                val written =
                    runCatchingCancellable {
                        eventSource.patch(
                            calendarId,
                            event.id,
                            existing.etag,
                            desiredOverRemote(desired, event, base, merge),
                        )
                    }.getOrNull()
                if (written == null) {
                    counts.failed++
                } else {
                    googleState = written
                    counts.pushed++
                }
            }
            // The other half of the same merge: fields only Google moved are written *down*
            // to the task. Skipping this is why a title typed on a phone would never reach
            // the app — the engine would record the change and no one would apply it.
            val taskId = existing.taskId
            if (taskId != null && merge.applies.isNotEmpty()) {
                // The result is not decoration. A write that was refused leaves the task
                // as it was, and a shadow that recorded the remote change anyway would
                // make the next pass believe the change had been applied: the remote edit
                // would be lost for good, with nothing left to retry it.
                appliedToTask = applyToTask(taskId, merge, event, counts)
            }
        }

        // The shadow becomes what Google now holds, so the next pass compares against the
        // truth rather than re-deciding the same fields against a stale ancestor — with one
        // exception: a field the merge wanted to apply to the task, and did not, keeps the
        // ancestor it had. That is what lets the next pass see the remote change again and
        // apply it, instead of finding a task and an event that look reconciled when they
        // are not.
        val newBase =
            if (appliedToTask) {
                googleState.toShadow()
            } else {
                googleState.toShadow().keepingUnappliedFrom(base, merge)
            }
        shadowDao.upsert(
            existing.copy(
                etag = googleState.etag,
                baseJson = EventShadowCodec.encode(newBase),
                remoteUpdatedAt = googleState.updatedAt?.toEpochMilliseconds(),
                lastSyncedAt = clock.now().toEpochMilliseconds(),
            ),
        )
    }

    /**
     * Writes the merge's task-side decisions into the task, and says whether they landed.
     *
     * Three answers, and only the first one is a success:
     *
     * - there is no applier, so nothing wrote the change into the task — not "the write
     *   happened", and not even "the write was refused". Treating it as applied would
     *   record the remote change in the shadow and move the cursor past it: the next pass
     *   would find nothing to do, the edit would never reach the task, and nothing would
     *   report that it was lost. So the change stays pending — the ancestor keeps the
     *   value it had, the cursor stays where it was, and the next pass that has an applier
     *   applies the change, once.
     * - the write was refused. The same thing happens, for the same reason: the task is
     *   as it was, and the change is still waiting.
     * - the write landed. The change is applied, and the shadow may record it.
     */
    private suspend fun applyToTask(
        taskId: String,
        merge: MergeResult,
        event: GoogleEvent,
        counts: Counts,
    ): Boolean {
        val applied = applier?.applyRemoteChange(TaskId(taskId), merge, event)
        if (applied == null) {
            counts.failed++
            return false
        }
        if (applied.failed > 0) {
            counts.failed++
            return false
        }
        counts.tasksUpdated += applied.updated
        counts.remindersMoved += applied.remindersMoved
        return true
    }

    /**
     * The event as the app wants it, when no task could be read for it.
     *
     * Only reached when there is no task to ask — a shadow with a null `task_id`, or no
     * applier wired in. Falling back to the last-agreed shadow means "we have no opinion",
     * which the merge then reads as "nothing changed locally" and reports as `NoOp`. That is
     * the right default for a pull-only pass, and it is why this must never be used as the
     * `ours` side when a task *does* exist: doing so silently disables pushing, which is
     * exactly the bug this function's callers used to have.
     */
    private fun GoogleEvent.withFieldsFrom(base: EventShadow): GoogleEvent =
        copy(
            title = base.title,
            description = base.description,
            startsAt = base.startsAt,
            endsAt = base.endsAt,
            location = base.location,
            recurrenceRule = base.recurrenceRule,
        )

    /**
     * The patch payload: Google's event with the app-owned fields replaced by the task's.
     *
     * The inverse of [withFieldsFrom]. Google's `patch` overwrites what it is sent and
     * leaves the rest alone, so carrying `remote` as the base and overwriting only the
     * fields the app models is what keeps `location` and `recurrenceRule` intact on the
     * user's real calendar entry.
     *
     * Only the fields the merge decided to *push* are taken from the task. A field the
     * merge decided to apply to the task is Google's to keep — the task's copy of it is
     * stale by definition, and sending the stale value would undo the remote edit that is
     * being applied to the task a moment later. A field the merge held back as a conflict
     * is not ours to write either: the merge kept the app's value on the task side and
     * said nothing about the calendar's.
     *
     * The end of the event is not one of the app-owned fields — the task has no field for
     * it — so the payload carries the end Google holds, and the last agreed end when
     * Google has none. It never carries an absent end where one was agreed: a write
     * that says "this event has no end" would shorten a meeting on the user's calendar.
     * It never carries the app's own idea of a length either: the deadline is a promise,
     * not a duration.
     */
    private fun desiredOverRemote(
        desired: GoogleEvent,
        remote: GoogleEvent,
        base: EventShadow,
        merge: MergeResult,
    ): GoogleEvent =
        remote.copy(
            title = valueToWrite(merge.title, desired.title, remote.title),
            description = valueToWrite(merge.description, desired.description, remote.description),
            startsAt = valueToWrite(merge.startsAt, desired.startsAt, remote.startsAt),
            endsAt = endForPatch(writtenStart(desired, remote, merge), desired, remote, base),
        )

    /** The start the payload carries, which is also the start the end has to match. */
    private fun writtenStart(
        desired: GoogleEvent,
        remote: GoogleEvent,
        merge: MergeResult,
    ): EventBoundary? = valueToWrite(merge.startsAt, desired.startsAt, remote.startsAt)

    /**
     * What a payload carries for one field: the task's value when the merge pushed it,
     * Google's own value otherwise.
     */
    private fun <T> valueToWrite(
        outcome: FieldOutcome,
        ours: T,
        theirs: T,
    ): T = if (outcome is FieldOutcome.Push) ours else theirs

    /**
     * The end the patch carries.
     *
     * The end of an event is Google's, and the task has no field for it, so a write keeps
     * the end the event has. Three cases, in order:
     *
     * - the event changed kind — an all-day event became timed, or the other way round.
     *   The old end cannot be carried over: an instant is not an exclusive day, and a
     *   day is not a moment. The end comes from the window rule instead, which is the
     *   only end the app knows how to make for the new shape.
     * - the remote event has an end: it is kept, unchanged. The app has no opinion about
     *   how long a meeting lasts, and a write that carried a different one would shorten
     *   or extend a real appointment. A start that moved is not a licence to give the
     *   event a new length.
     * - the remote event has no end, but the last agreed one is known: that end is kept.
     *   A patch that said "this event has no end" would delete the end of a meeting the
     *   user can see.
     *
     * An absent end stays absent: the app does not invent an end for a meeting whose end
     * it was never told about.
     */
    private fun endForPatch(
        writtenStart: EventBoundary?,
        desired: GoogleEvent,
        remote: GoogleEvent,
        base: EventShadow,
    ): EventBoundary? {
        // The kind is read off the start the payload actually carries, not off the task's:
        // a write that keeps Google's start has to keep Google's end too, or an all-day
        // event would be given the end of a timed one.
        val writtenIsAllDay = writtenStart?.isAllDay
        val remoteIsAllDay = remote.startsAt?.isAllDay
        val kindChanged =
            writtenIsAllDay != null && remoteIsAllDay != null && writtenIsAllDay != remoteIsAllDay
        if (kindChanged) return desired.endsAt
        val kept = remote.endsAt ?: base.endsAt
        return kept
    }

    /**
     * The ancestor that keeps the fields a failed write did not apply.
     *
     * When the write of a remote change into the task was refused, the task still holds
     * the old value. The shadow has to keep saying so: an ancestor that already recorded
     * the new value would make the next merge believe both sides had agreed, and the
     * remote change would be lost — the task would never receive it and nothing would
     * report why.
     */
    private fun EventShadow.keepingUnappliedFrom(
        previous: EventShadow,
        merge: MergeResult,
    ): EventShadow =
        copy(
            title = if (merge.title is FieldOutcome.ApplyToTask) previous.title else title,
            description =
                if (merge.description is FieldOutcome.ApplyToTask) previous.description else description,
            startsAt = if (merge.startsAt is FieldOutcome.ApplyToTask) previous.startsAt else startsAt,
        )

    private suspend fun writeShadow(
        calendarId: String,
        event: GoogleEvent,
        taskId: String?,
    ) {
        shadowDao.upsert(
            GoogleEventShadowEntity(
                userId = userId,
                eventId = event.id.value,
                taskId = taskId,
                calendarId = calendarId,
                etag = event.etag,
                baseJson = EventShadowCodec.encode(event.toShadow()),
                remoteUpdatedAt = event.updatedAt?.toEpochMilliseconds(),
                lastSyncedAt = clock.now().toEpochMilliseconds(),
            ),
        )
    }

    /**
     * Records [event] as cancelled, keeping whatever the row already knew.
     *
     * The task survives a cancellation — the user cancelled an *event*, and silently deleting
     * their task would be a far more surprising outcome than the one they asked for — so the
     * row's `taskId` and `baseJson` are preserved rather than reset. That matters for a
     * second reason: if the user later un-cancels, or re-creates the event themselves, the
     * ancestor is still the one both sides last agreed on, and the merge has a baseline to
     * reason from instead of treating it as a first meeting.
     *
     * [tombstoneIds] records that this event id must survive the sweep at the end of the
     * pass. Without it the tombstone is created and deleted within the same pass, which is
     * the bug this method exists to remove.
     */
    private suspend fun tombstone(
        calendarId: String,
        event: GoogleEvent,
        tombstoneIds: MutableList<String>,
    ) {
        tombstoneIds += event.id.value
        val previous = shadowDao.get(userId, calendarId, event.id.value)
        shadowDao.upsert(
            GoogleEventShadowEntity(
                userId = userId,
                eventId = event.id.value,
                taskId = previous?.taskId,
                calendarId = previous?.calendarId ?: calendarId,
                etag = previous?.etag,
                baseJson =
                    previous?.baseJson
                        ?: EventShadowCodec.encode(event.toShadow()),
                remoteUpdatedAt = clock.now().toEpochMilliseconds(),
                cancelledAt = clock.now().toEpochMilliseconds(),
                lastSyncedAt = clock.now().toEpochMilliseconds(),
            ),
        )
    }

    private fun GoogleEvent.toImportRow() =
        CalendarImportEventEntity(
            userId = userId,
            eventId = id.value,
            calendarId = calendarId,
            title = title,
            description = description,
            location = location,
            // The row has no room for a calendar day, so an all-day boundary is stored as
            // the UTC midnight of that day — which is the one instant that names the day
            // itself, and which reads back as the same day in every zone.
            startsAt = startsAt?.toStoredMillis(),
            endsAt = endsAt?.toStoredMillis(),
            allDay = startsAt is EventBoundary.Day,
            recurrenceRule = recurrenceRule,
            etag = etag,
            lastSyncedAt = clock.now().toEpochMilliseconds(),
            importedAt = clock.now().toEpochMilliseconds(),
        )

    /** The millis a boundary is stored as in the import row. */
    private fun EventBoundary.toStoredMillis(): Long =
        when (this) {
            is EventBoundary.Day -> date.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds()
            is EventBoundary.Moment -> instant.toEpochMilliseconds()
        }

    private fun newState(calendarId: String) =
        CalendarSyncStateEntity(userId = userId, provider = provider, calendarId = calendarId)

    companion object {
        const val PROVIDER_GOOGLE = "google"
    }
}
