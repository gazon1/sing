package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.core.attachments.AttachmentRepository
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.Either
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.checklist.domain.port.ChecklistRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.TaskDomain
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesPlanner
import com.singularity.todo.feature.tasks.domain.model.CreateTaskInput
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskSchedulingDeps
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.domain.util.ReminderRefusals
import com.singularity.todo.feature.tasks.domain.util.dueInstant
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.time.Clock

/**
 * The create-a-task entry point the editor's ViewModel depends on.
 *
 * An interface rather than the concrete use case, so a test can hand the ViewModel
 * an implementation that fails for a reason that is not validation. The editor's
 * dependency bundle is the seam a save-failure test goes through, and a final class
 * gives that seam nothing to replace.
 */
fun interface CreateTaskFromDraft {
    suspend operator fun invoke(draft: TaskDraft): Either<AppError, TaskId>
}

/**
 * Creates a task from a [TaskDraft] (editor UI state) — the entry point used by
 * `TaskCreateViewModel` when the user taps Save.
 *
 * Real domain logic, not pass-through:
 *  - translates the editor's [DueDateOption] into a concrete [LocalDate] (or null);
 *  - collects the whole set of dates the draft carries — the primary one and the
 *    extra ones — and hands them to [TaskSeriesPlanner];
 *  - runs [TaskDomain.createInput] for validation (the single source of truth);
 *  - converts an [AppError.Validation] into the [Either.Left] side so callers can
 *    surface it as a UI message without inspecting an exception;
 *  - converts any persistence failure from [TaskRepository.createSeries] into
 *    [AppError.Persistence] so the caller doesn't have to inspect exceptions either.
 *
 * ## One date and several dates are the same path
 *
 * There is no branch here that says "if there are several dates, do something
 * else". A draft with one date produces one ordinary task with no series id — the
 * task it produced before this feature existed — and a draft with several produces
 * a series. The distinction is made once, in the planner.
 *
 * The ambient user ID is resolved internally via [ProfileAwareCurrentUser].
 *
 * Use this when you have a draft (e.g. from `TaskCreateViewModel.save`). For an
 * already-validated [CreateTaskInput] coming from detail view, use
 * [CreateTaskUseCase] directly.
 */
class CreateTaskFromDraftUseCase(
    private val repo: TaskRepository,
    private val clock: Clock,
    /**
     * The owners of the task's schedule: the zone its dates are read in, and the
     * four owners a reminder is written through.
     *
     * The same bundle the task detail writes its reminders through, so a reminder
     * created from a draft is written by the same owners as a reminder set on a
     * task that already exists.
     */
    private val scheduling: TaskSchedulingDeps,
    private val currentUser: ProfileAwareCurrentUser,
    private val checklistRepository: ChecklistRepository,
    private val attachmentRepository: AttachmentRepository,
    private val unitOfWork: UnitOfWork,
    private val materialize: MaterializeRecurringSeriesUseCase,
) : CreateTaskFromDraft {
    override suspend operator fun invoke(draft: TaskDraft): Either<AppError, TaskId> {
        // `today` once, then used by both resolutions below. The class already
        // took a `Clock` and still called the global `todayInSystemZone()` in four
        // places, so a test could inject a clock and get the host's date anyway --
        // the injection was decorative for exactly the values that matter (#91).
        //
        // The zone is required, not defaulted: "Today" has to mean the user's
        // today, and a default here would be the host's, which is what made this
        // non-deterministic between machines even with a fixed clock.
        val today: LocalDate = todayAt(clock, scheduling.timeZoneProvider.current())

        // The primary date keeps its relative form until this moment: a draft
        // restored the next morning still says "today", not "yesterday". The extra
        // dates are concrete, because there is no relative form for a day the user
        // picked in a grid.
        val primaryDate = resolveDate(draft.dueDate, today)
        val dates =
            when (val resolved = resolveSeriesDates(primaryDate, draft.extraDueDates)) {
                is Either.Left -> return Either.Left(resolved.error)
                is Either.Right -> resolved.value
            }

        val validated: Either<AppError.Validation, CreateTaskInput> =
            TaskDomain.createInput(
                title = draft.title.text,
                description = draft.description.text.ifBlank { null },
                descriptionHtml = draft.descriptionHtml.text.ifBlank { null },
                priority = draft.priority,
                kind = TaskKind.Task,
                projectId = draft.projectId?.let { ProjectId.fromString(it) },
                parentTaskId = null,
                tagIds = draft.tagIds.map { TagId.fromString(it) },
                dueDate = primaryDate,
                dueTime = draft.dueTime,
                startDate = resolveDate(draft.startDate, today),
                startTime = draft.startTime,
                endDate = resolveDate(draft.endDate, today),
                endTime = draft.endTime,
                accentColor = draft.accentColor,
                emoji = draft.emoji,
                estimateMinutes = draft.estimateMinutes,
                isPinned = draft.isPinned,
                someday = false,
                recurrence = draft.recurrence,
            )
        return when (validated) {
            is Either.Left -> {
                Either.Left(validated.error)
            }

            is Either.Right -> {
                val userId = currentUser.scopedUserId.value
                val now = clock.now()
                val rule = validated.value.recurrence
                // A single date with a rule is a recurring series: the row becomes
                // the current occurrence and the rule's future dates become further
                // members. This is the door the create screen goes through, and it
                // used to drop the rule — the planner clears it on every row — so a
                // task created with "repeat every week" came out with no rule at all.
                //
                // A rule together with picked dates drops the rule instead (FR-048),
                // which is what the create screen already tells the user.
                if (dates.size == 1 && rule != null) {
                    return createRecurringSeries(
                        input = validated.value,
                        date = dates.single(),
                        rule = rule,
                        draft = draft,
                        userId = userId,
                        now = now,
                        materializer = materialize,
                    )
                }
                // One id for the whole series — but only when there is a series.
                // A single date produces an ordinary task that carries no id, so
                // nothing downstream has to special-case it.
                val seriesId = if (dates.size > 1) TaskSeriesId.generate() else null
                val tasks =
                    TaskSeriesPlanner.plan(
                        base = validated.value,
                        dates = dates,
                        seriesId = seriesId,
                        now = now,
                        userId = userId,
                    )
                if (tasks.isEmpty()) {
                    // The planner never returns an empty list: a draft without
                    // dates is one undated task. Kept as a guard so a future
                    // planner change cannot turn "no dates" into "no task".
                    Either.Left(
                        AppError.Validation(
                            message = "A task needs at least one row",
                            code = "task.draft.no_rows",
                        ),
                    )
                } else {
                    createTasksWithReminders(
                        draft = draft,
                        tasks = tasks,
                        userId = userId,
                        now = now,
                    )
                }
            }
        }
    }

    /**
     * Creates the current occurrence of a recurring series and fills its window.
     *
     * The row and its window land together: the create is one [UnitOfWork.write],
     * and the materialisation nests into it. A failure of the window fill
     * therefore leaves no row behind — without the transaction it left a series
     * of one carrying a rule, the shape the launch repair then had to adopt.
     */
    private suspend fun createRecurringSeries(
        input: CreateTaskInput,
        date: LocalDate,
        rule: com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec,
        draft: TaskDraft,
        userId: UserId,
        now: kotlin.time.Instant,
        materializer: MaterializeRecurringSeriesUseCase,
    ): Either<AppError, TaskId> {
        val seriesId = TaskSeriesId.generate()
        val current =
            TaskDomain
                .buildTask(
                    input = input.copy(dueDate = date, someday = false),
                    id = TaskId.generate(),
                    createdAt = now,
                    updatedAt = now,
                    userId = userId,
                ).copy(seriesId = seriesId)

        // The reminder the draft asked for, planned before anything is written:
        // a draft that asks for a reminder the host cannot honour is refused
        // before the task exists, not after.
        //
        // The reminder is planned for the occurrence this save creates. The
        // occurrences the rule materialises later are rows of their own, and a
        // row carries a reminder only when one is set on it — the same rule the
        // task detail follows.
        val planned = planReminders(listOf(current), draft.reminderOffset, userId, now)
        val reminders =
            when (planned) {
                is Either.Left -> return Either.Left(planned.error)
                is Either.Right -> planned.value
            }
        // The alarm is armed before the rows are written — see
        // [createTasksWithReminders] for why the order is this one.
        val armed = armReminders(reminders)
        if (armed.isFailure) {
            return Either.Left(
                persistenceFailure(armed.exceptionOrNull() ?: IllegalStateException("the reminder could not be armed")),
            )
        }

        // The failure has to leave the block rather than be turned into a value
        // inside it: catching it here would return normally and let the
        // transaction commit the row the window fill was supposed to join.
        return runCatchingCancellable {
            unitOfWork.write {
                repo.createSeries(listOf(current)).getOrThrow()
                persistAttachmentsAndChecklist(draft, current.id, keepDraftIds = true)
                reminders.forEach { scheduling.reminderRepo.upsert(it).getOrThrow() }
                materializer(template = current, rule = rule, anchor = date).getOrThrow()
                current.id
            }
        }.fold(
            onSuccess = { Either.Right(it) },
            onFailure = {
                // The rows did not land, so the alarms that were armed for them
                // have to go: an alarm for a task that does not exist fires into
                // nothing.
                disarmReminders(reminders)
                Either.Left(persistenceFailure(it))
            },
        )
    }

    /**
     * Writes the tasks the draft produced, together with the reminder it asked for.
     *
     * ## The alarm is armed before the rows are written
     *
     * The task detail writes the row first and arms the alarm second, because
     * there the task is already there and only the reminder is at stake. Here the
     * task is *not* there yet: the whole save is one write, and it is the write
     * that can fail. So the order is reversed, and the alarm goes first:
     *
     * - an alarm that cannot be armed leaves nothing behind — no task, no row, no
     *   alarm — and the save is refused;
     * - a write that fails leaves the alarm behind, and it is dropped right away,
     *   so the failure leaves nothing either.
     *
     * Either way the save is all-or-nothing: a failed save does not leave a task
     * without the reminder the person asked for, and it does not leave a task that
     * a second save would duplicate.
     *
     * The alarm is armed for a row that does not exist yet for the few milliseconds
     * the write takes. A delivery that fires in that window finds no row and shows
     * nothing — the same thing an alarm for a deleted task does.
     */
    private suspend fun createTasksWithReminders(
        draft: TaskDraft,
        tasks: List<Task>,
        userId: UserId,
        now: kotlin.time.Instant,
    ): Either<AppError, TaskId> {
        val planned = planReminders(tasks, draft.reminderOffset, userId, now)
        val reminders =
            when (planned) {
                is Either.Left -> return Either.Left(planned.error)
                is Either.Right -> planned.value
            }
        val armed = armReminders(reminders)
        if (armed.isFailure) {
            return Either.Left(
                persistenceFailure(
                    armed.exceptionOrNull() ?: IllegalStateException("the reminder could not be armed"),
                ),
            )
        }

        val written =
            runCatchingCancellable {
                unitOfWork.write {
                    val created = repo.createSeries(tasks).getOrThrow()
                    // The checklist and the attachments belong to the work,
                    // not to one of its occurrences: every occurrence gets
                    // its own copy, and the copies are independent from then on.
                    created.forEachIndexed { index, task ->
                        persistAttachmentsAndChecklist(draft, task.id, keepDraftIds = index == 0)
                    }
                    // The reminder rows land with the tasks: a task without its
                    // reminder is not what the person asked for, and a reminder
                    // without its task is a row nobody can explain.
                    reminders.forEach { scheduling.reminderRepo.upsert(it).getOrThrow() }
                    created
                }
            }
        return written.fold(
            onSuccess = { Either.Right(it.first().id) },
            onFailure = {
                disarmReminders(reminders)
                Either.Left(persistenceFailure(it))
            },
        )
    }

    /**
     * The reminders the draft asked for — planned, but neither written nor armed.
     *
     * A plan is refused rather than quietly reduced: a draft that asks for a
     * reminder the host cannot arm, or one that counts back from a moment that
     * has already passed, is refused with the reason, and the save says so.
     *
     * The gates are the same ones the task detail applies, and they are read in
     * the same order: the delivery half first, because the scheduler's capability
     * is the conjunction of the two, and a host whose notifications are off must
     * not be told that it cannot schedule reminders.
     */
    private fun planReminders(
        tasks: List<Task>,
        offset: ReminderOffset?,
        userId: UserId,
        now: kotlin.time.Instant,
    ): Either<AppError, List<Reminder>> {
        // `AT_DUE` is the sheet's "no reminder" choice, not an offset: a draft
        // that carries it carries no reminder.
        if (offset == null || offset == ReminderOffset.AT_DUE) {
            return Either.Right(emptyList())
        }
        val refusal = reminderRefusal(tasks)
        if (refusal != null) {
            return Either.Left(refusal)
        }
        return remindersFor(tasks, offset, userId, now)
    }

    /**
     * The reason the plan cannot be made, or null when it can.
     *
     * The gates are the ones the task detail applies, and they are read in the
     * same order: the delivery half first, because the scheduler's capability is
     * the conjunction of the two, and a host whose notifications are off must not
     * be told that it cannot schedule reminders.
     *
     * A reminder counts back from the due moment, and a task without a date has
     * no such moment: created anyway, it would fire at once. A task without a
     * date simply carries no reminder — but a draft that asked for one and got a
     * task that cannot carry it is refused.
     */
    private fun reminderRefusal(tasks: List<Task>): AppError.Validation? {
        if (!scheduling.notifier.isSupported) {
            return AppError.Validation(
                message = ReminderRefusals.NOTIFICATIONS_OFF,
                code = NOTIFICATIONS_OFF_CODE,
            )
        }
        if (!scheduling.reminderScheduler.isSupported) {
            return AppError.Validation(
                message = ReminderRefusals.UNSUPPORTED,
                code = UNSUPPORTED_CODE,
            )
        }
        val dated = tasks.filter { it.dueDate != null }
        if (dated.isEmpty()) {
            return AppError.Validation(
                message = ReminderRefusals.MISSING_DUE_DATE,
                code = MISSING_DUE_DATE_CODE,
            )
        }
        return null
    }

    /**
     * The rows the plan writes — one per task that has a moment to count back
     * from.
     *
     * A stored row whose fire moment has already passed is never armed by either
     * platform scheduler, so persisting it would render a live reminder that
     * cannot notify. The refusal happens before any write, the way the task
     * detail refuses it.
     */
    private fun remindersFor(
        tasks: List<Task>,
        offset: ReminderOffset,
        userId: UserId,
        now: kotlin.time.Instant,
    ): Either<AppError, List<Reminder>> {
        val zone = scheduling.timeZoneProvider.current()
        val nowMs = now.toEpochMilliseconds()
        val reminders =
            tasks.filter { it.dueDate != null }.map { task ->
                val fireAt =
                    dueInstant(
                        dueDate = task.dueDate,
                        dueTime = task.dueTime,
                        offset = offset,
                        zone = zone,
                        nowEpochMs = nowMs,
                    )
                if (fireAt <= nowMs) {
                    return Either.Left(
                        AppError.Validation(
                            message = ReminderRefusals.PAST_DUE,
                            code = PAST_DUE_CODE,
                        ),
                    )
                }
                Reminder(
                    id = ReminderId.generate(),
                    taskId = task.id,
                    userId = userId,
                    type = ReminderType.Gentle,
                    offsetMinutes = -offset.minutes,
                    fireAt = fireAt,
                    recurringPattern = null,
                    viewId = null,
                )
            }
        return Either.Right(reminders)
    }

    /**
     * Arms the alarms for [reminders], and drops the ones already armed when one
     * of them cannot be armed.
     *
     * The lock is the reminder lock every other owner takes: a reminder written
     * here is a reminder changed like any other, and it must not race the task
     * detail's own reminder writes.
     */
    private suspend fun armReminders(reminders: List<Reminder>): Result<Unit> =
        scheduling.reminderMutationCoordinator.mutate {
            val armed = mutableListOf<Reminder>()
            runCatchingCancellable {
                reminders.forEach { reminder ->
                    scheduling.reminderScheduler.schedule(reminder)
                    armed += reminder
                }
            }.fold(
                onSuccess = { Result.success(Unit) },
                onFailure = { failure ->
                    // The alarms that were armed before the refusal are dropped:
                    // half a reminder is not a reminder.
                    armed.forEach { reminder ->
                        scheduling.reminderScheduler.cancel(reminder.id, reminder.userId)
                    }
                    Result.failure(failure)
                },
            )
        }

    /**
     * Drops the alarms of [reminders].
     *
     * A cancellation that cannot be confirmed is not a failure here: the row is
     * gone with the failed write, and an alarm that fires finds no row and shows
     * nothing. The port's own outcome says whether the alarm may still be armed,
     * and the delivery is the one that has to cope with it.
     */
    private suspend fun disarmReminders(reminders: List<Reminder>) {
        reminders.forEach { reminder ->
            runCatchingCancellable {
                scheduling.reminderScheduler.cancel(reminder.id, reminder.userId)
            }
        }
    }

    /**
     * Copies the draft's checklist and URL attachments onto one occurrence.
     *
     * @param keepDraftIds `true` for the first occurrence, which keeps the ids the
     *   draft already carried — a single-date save then produces exactly the rows
     *   it produced before. The other occurrences need fresh ids, because a
     *   checklist item's id is its primary key: the same id on two tasks would be
     *   one item, and ticking one would tick the other.
     */
    private suspend fun persistAttachmentsAndChecklist(
        draft: TaskDraft,
        taskId: TaskId,
        keepDraftIds: Boolean,
    ) {
        if (draft.checklist.isNotEmpty()) {
            val items =
                draft.checklist.map { draftItem ->
                    ChecklistItem(
                        id =
                            if (keepDraftIds) {
                                ChecklistItemId.fromString(draftItem.id)
                            } else {
                                ChecklistItemId.fromString(
                                    com.singularity.todo.core.ids
                                        .nextId(),
                                )
                            },
                        taskId = taskId.value,
                        title = draftItem.text,
                        isCompleted = draftItem.isChecked,
                    )
                }
            checklistRepository.createBatch(taskId.value, items)
        }
        for (draftAtt in draft.attachments) {
            attachmentRepository.addUrlAttachment(taskId, draftAtt.url, draftAtt.title)
        }
    }

    /**
     * The dates a series is planned from: the primary date and the extra ones,
     * deduplicated and ordered.
     *
     * The cap is checked here, because a draft that carries more dates than a
     * series may hold is a validation failure — and it is the one failure that
     * can be known before the domain validates the rest of the draft.
     */
    private fun resolveSeriesDates(
        primaryDate: LocalDate?,
        extraDueDates: List<LocalDate>,
    ): Either<AppError.Validation, List<LocalDate>> {
        val dates = (listOfNotNull(primaryDate) + extraDueDates).distinct().sorted()
        if (dates.size > TaskSeriesPlanner.MAX_DATES) {
            return Either.Left(
                AppError.Validation(
                    message = "A series may hold at most ${TaskSeriesPlanner.MAX_DATES} dates",
                    code = "task.series.too_many_dates",
                ),
            )
        }
        return Either.Right(dates)
    }

    /**
     * The editor's relative due-date options become concrete dates here.
     *
     * `today` is passed in rather than resolved inside, because the caller
     * resolves it once for the whole draft: the primary date and the extra dates
     * must agree on what "today" is.
     */
    private fun resolveDate(
        option: DueDateOption,
        today: LocalDate,
    ): LocalDate? =
        when (option) {
            is DueDateOption.Custom -> option.date
            DueDateOption.Today -> today
            DueDateOption.Tomorrow -> today.plus(1, DateTimeUnit.DAY)
            DueDateOption.None -> null
        }

    /**
     * The cause travels with the error. `AppError.Unknown`'s own KDoc says every
     * producer attaches one, and dropping it here is what made CreateTaskFlowTest's
     * save failure undiagnosable: the screen showed a generic message, the failure
     * bundle had no stack, and the cause was a lateinit that naming alone did not locate.
     */
    private fun persistenceFailure(e: Throwable): AppError.Persistence =
        AppError.Persistence(
            message = e.toMessage(),
            code = "task.draft.persist_failed",
            cause = e,
        )

    private companion object {
        /**
         * The codes the refusals are named by.
         *
         * The words are shared with the task detail — [ReminderRefusals] — because
         * it refuses the same four ways and the person should read the same
         * sentences in both. The codes are the create path's own: they say which
         * door refused, and they are what a caller reads to tell the four apart.
         */
        const val NOTIFICATIONS_OFF_CODE = "task.reminder.notifications_off"

        const val UNSUPPORTED_CODE = "task.reminder.unsupported"

        const val MISSING_DUE_DATE_CODE = "task.reminder.no_due_date"

        const val PAST_DUE_CODE = "task.reminder.past_due"
    }
}
