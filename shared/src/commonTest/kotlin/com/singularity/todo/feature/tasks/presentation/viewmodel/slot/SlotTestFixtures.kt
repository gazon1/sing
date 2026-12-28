package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.TaskReminderCleanup
import com.singularity.todo.feature.tasks.domain.logic.Blocking
import com.singularity.todo.feature.tasks.domain.logic.RecurrenceCalculator
import com.singularity.todo.feature.tasks.domain.model.BlockedCloseRequest
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskAiDeps
import com.singularity.todo.feature.tasks.domain.model.TaskChildrenDeps
import com.singularity.todo.feature.tasks.domain.model.TaskCollaborationDeps
import com.singularity.todo.feature.tasks.domain.model.TaskContextDeps
import com.singularity.todo.feature.tasks.domain.model.TaskCoreDeps
import com.singularity.todo.feature.tasks.domain.model.TaskDetailDeps
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSchedulingDeps
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.usecase.BlockedTasksException
import com.singularity.todo.feature.tasks.domain.usecase.CompleteRecurringTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.DetachTaskFromSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.MaterializeRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.StartRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.TaskReopenUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskUseCase
import com.singularity.todo.test.fakes.FakeAttachmentRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeSharePort
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeTimeTrackingRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import com.singularity.todo.test.fakes.TEST_TZ
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Instant

/** Fixed instant: slot VMs resolve due dates against "today". */
private val SLOT_NOW: Instant = Instant.parse("2026-01-15T12:00:00Z")

// `TEST_TZ` moved to `com.singularity.todo.test.fakes` (CommonFakes.kt) when the
// clock became injectable in a second place; a zone declared per test file is a
// second thing to keep in sync with the clock it belongs to.

internal val TEST_USER = UserId("test-user")

// ─── Reminder slot fixtures ──────────────────────────────────────────────────
//
// Shared by the thematic TaskRemindersSlot*Test classes. The fixed clock is
// [SLOT_NOW] (2026-01-15T12:00:00Z, UTC); `TEST_TZ` is UTC.

internal val DUE = kotlinx.datetime.LocalDate(2026, 10, 1)
internal val AT_NINE = kotlinx.datetime.LocalTime(9, 0)

// Fixed near-now values relative to SLOT_NOW (2026-01-15T12:00:00Z, UTC).
internal val PAST_DUE_DATE = kotlinx.datetime.LocalDate(2020, 1, 1)
internal val NEAR_DUE_DATE = kotlinx.datetime.LocalDate(2026, 1, 15)
internal val NOON_THIRTY = kotlinx.datetime.LocalTime(12, 30)
internal val TWELVE_FIFTEEN = kotlinx.datetime.LocalTime(12, 15)
internal val TWELVE_SIXTEEN = kotlinx.datetime.LocalTime(12, 16)

/** Must match the private `PAST_DUE_MESSAGE` in `TaskRemindersSlot`. */
internal const val PAST_DUE_ERROR = "That reminder time is already in the past"

/** Must match the private `UNSUPPORTED_MESSAGE` in `TaskRemindersSlot`. */
internal const val UNSUPPORTED_ERROR =
    "Reminders are not available on this desktop (requires a systemd user session and notification support)."

/** Must match the private `NOTIFICATIONS_OFF_MESSAGE` in `TaskRemindersSlot`. */
internal const val NOTIFICATIONS_OFF_ERROR = "A reminder needs notifications to be on"

/**
 * Builds the reminders slot under test.
 *
 * Distinct name (`reminderSlot`, not `slot`) because [slot] below already builds the
 * children slot with the same first three parameters and all-defaulted remaining ones;
 * a top-level `slot` overload here would make three-argument calls ambiguous.
 */
internal fun reminderSlot(
    fakes: SlotFakes,
    source: TaskSource,
    scope: CoroutineScope,
    sourceViewId: SavedAgendaViewId? = null,
) = reminderSlotCapturingErrors(fakes, source, scope, sourceViewId) {}

/** The reminders slot with the user-facing error callback wired to a recorder. */
internal fun reminderSlotCapturingErrors(
    fakes: SlotFakes,
    source: TaskSource,
    scope: CoroutineScope,
    sourceViewId: SavedAgendaViewId? = null,
    onError: (String) -> Unit,
) = TaskRemindersSlot(
    taskId = TaskId("t1"),
    sourceViewId = sourceViewId,
    core = fakes.core(),
    scheduling = fakes.scheduling(),
    context = fakes.context(),
    scope = testSlotScope(scope),
    onError = onError,
).also {
    // The slot reads the task from the repository, inside the reminder lock: a
    // snapshot taken before the wait can describe a due moment that is already gone
    // (a calendar sync moves the task while the slot waits for the lock). So the
    // repository is seeded with the task the screen shows — the fixture puts the two
    // in the same state a live screen keeps them in.
    source.state.value?.let { task -> fakes.taskRepo.seed(task) }
}

/**
 * Records reminder scheduling so a test can assert that an alarm was (or was not) set.
 *
 * The platform scheduler is a real side effect, so the fake tracks the calls instead of
 * performing them — which is also what makes the reminders slot's "row then alarm" order
 * assertable.
 *
 * [isSupported] is a constructor parameter, not a constant, because a test for the
 * capability gate needs a scheduler that says no. Asserting the gate against a fake that
 * always says yes would pass whether or not the gate exists.
 */
internal class RecordingReminderScheduler(isSupported: Boolean = true) : ReminderScheduler {
    /**
     * Whether the platform claims it can arm alarms.
     *
     * A `var` because the host can change its mind while the app runs: a Desktop whose
     * systemd user manager goes away stops being able to arm a reminder. A test that has
     * to reproduce that refusal has to be able to say so *after* the capability gate has
     * already let the write through.
     */
    override var isSupported: Boolean = isSupported

    val scheduled = mutableListOf<Reminder>()
    val cancelledIds = mutableListOf<ReminderId>()
    val cancelledTasks = mutableListOf<TaskId>()
    var scheduleError: Throwable? = null
    var scheduleErrors: List<Throwable?> = emptyList()
    var onSchedule: (suspend (Reminder) -> Unit)? = null
    var cancelError: Throwable? = null

    /**
     * What a cancellation reports.
     *
     * [ReminderCancelOutcome.Unconfirmed] reproduces a host whose scheduler could not
     * confirm the alarm was stopped — the case where the row is still the user's to
     * delete, and the alarm may still fire.
     */
    var cancelOutcome: ReminderCancelOutcome = ReminderCancelOutcome.Cancelled

    override suspend fun schedule(reminder: Reminder) {
        val configured = scheduleErrors.firstOrNull()
        if (scheduleErrors.isNotEmpty()) scheduleErrors = scheduleErrors.drop(1)
        scheduled += reminder
        onSchedule?.invoke(reminder)
        val error = configured ?: scheduleError
        if (error != null) throw error
    }

    override suspend fun cancel(
        id: ReminderId,
        userId: UserId,
    ): ReminderCancelOutcome {
        cancelledIds += id
        // Production cancels after the commit, by reminder id: the cleanup read the rows
        // before deleting them and no longer calls the task-scoped `cancelByTask`. Recover
        // the task id the slot assertions record from the armed reminder, or from the slot
        // tests' deterministic `r-<taskId>` id for a reminder seeded straight into the repo.
        val taskId =
            scheduled.firstOrNull { it.id == id }?.taskId
                ?: id.value
                    .removePrefix("r-")
                    .takeIf { it != id.value }
                    ?.let { TaskId(it) }
        if (taskId != null) cancelledTasks += taskId
        cancelError?.let { throw it }
        return cancelOutcome
    }

    override suspend fun cancelByTask(
        taskId: TaskId,
        userId: UserId,
    ): ReminderCancelOutcome {
        cancelledTasks += taskId
        return cancelOutcome
    }
}

/**
 * Fakes shared by every slot test.
 *
 * The fakes take their default `FakeProfileAwareCurrentUser`, which runs on
 * `Dispatchers.Unconfined` — an eager dispatcher that drains inline, so the
 * `scopedUserId` emission lands before the slot subscribes. Slot tests therefore
 * settle with `runCurrent()` / `advanceTimeBy(...)` and use no real time.
 *
 * This supersedes R1 in `docs/decisions/2026-09-27-mr1-retro-findings.md` and R6 in
 * `2026-09-28-mr2-retro-findings.md`, which both recorded that slot tests had to pump with
 * real `delay()`. That was true while the default was `Dispatchers.Default`; commit
 * `560f3bf8` changed it to `Unconfined`, and the constraint was never re-tested. Verified:
 * all 45 slot tests run on virtual time.
 */
internal class SlotFakes(
    /** Whether the platform scheduler claims it can arm alarms; false reproduces desktop. */
    remindersSupported: Boolean = true,
    /**
     * Whether a notification can be shown right now.
     *
     * False reproduces the device whose owner denied `POST_NOTIFICATIONS`: the alarm
     * can be armed, and nothing can appear.
     */
    notificationsSupported: Boolean = true,
    /**
     * The task repository the fakes read and write through.
     *
     * A factory, so a test can supply a repository that behaves differently — one
     * that holds a write open, say — and still share the fakes' current user with
     * it. The user has to be the fakes' own: a row seeded for one user is invisible
     * to another, so a repository with a different one would read an empty store.
     */
    taskRepository: (ProfileAwareCurrentUser) -> FakeTaskRepository = { FakeTaskRepository(explicitCurrentUser = it) },
    /**
     * The reminder repository the fakes read and write through.
     *
     * A factory for the same reason as [taskRepository]: a test that needs a reminder
     * store that fails for one task and not for the next supplies its own. The user
     * has to be the fakes' own, or a row seeded for one user is invisible to it.
     */
    reminderRepository: (
        ProfileAwareCurrentUser,
    ) -> FakeReminderRepository = { FakeReminderRepository(currentUser = it) },
    /**
     * The logger the shared reminder cleanup writes its diagnostics to.
     *
     * The cleanup is where the rule about an unconfirmed cancellation lives, and one of
     * the facts it records is that the platform and the database disagree. A test that
     * wants to see that fact needs the logger it is written to.
     */
    reminderCleanupLogger: Logger? = null,
    /**
     * The coordinator the slot and the cleanup share.
     *
     * One coordinator for the whole fixture, so the slot and everything else that
     * changes a reminder in the same test serialize against each other.
     *
     * A test that has to observe the lock itself — a platform test that checks the
     * cross-process lock is really held while the platform alarm is armed — needs the
     * coordinator that production uses, not a fresh one: a second coordinator is a
     * second lock, and the observation would be about the wrong lock.
     */
    val reminderMutationCoordinator: ReminderMutationCoordinator = ReminderMutationCoordinator(),
) {
    private val cleanupLogger: Logger = reminderCleanupLogger ?: Logger.withTag("TaskReminderCleanup")
    val scheduler = RecordingReminderScheduler(isSupported = remindersSupported)
    val notifier = FakeNotifier(supported = notificationsSupported)

    val currentUser: ProfileAwareCurrentUser =
        FakeProfileAwareCurrentUser(
            authRepository = FakeAuthRepository(Session.Anonymous(TEST_USER)),
        )
    val taskRepo: FakeTaskRepository = taskRepository(currentUser)
    val projectsRepo = FakeProjectsRepository(currentUser = currentUser)
    val tagsRepo = FakeTagsRepository(currentUser = currentUser)
    val checklistRepo = FakeChecklistRepository()
    val reminderRepo = reminderRepository(currentUser)

    val attachmentsRepo = FakeAttachmentRepository(currentUser = currentUser)
    val notesRepo = FakeNotesRepository(currentUser = currentUser)
    val timeTrackingRepo = FakeTimeTrackingRepository(FakeClock(SLOT_NOW))

    fun deps(): TaskDetailDeps =
        TaskDetailDeps(
            core = core(),
            children = children(),
            scheduling = scheduling(),
            collaboration = collaboration(),
            ai = ai(),
            context = context(),
            sharePort = FakeSharePort(),
        )

    /**
     * The bundle accessors exist so a slot test can build exactly the group under test
     * instead of the whole aggregate — the same narrowing production gets from the
     * grouped constructor.
     */

    fun core() =
        TaskCoreDeps(
            taskRepo = taskRepo,
            updateTask = UpdateTaskUseCase(taskRepo, FakeClock(SLOT_NOW)),
            createTask = CreateTaskUseCase(taskRepo, FakeClock(SLOT_NOW), currentUser),
            completeRecurring = stubCompleteRecurring,
            completion = TaskReopenUseCase(taskRepo, projectsRepo, FakeClock(SLOT_NOW)),
            updateSeries = UpdateTaskSeriesUseCase(taskRepo, clock = FakeClock(SLOT_NOW)),
            detachFromSeries = DetachTaskFromSeriesUseCase(taskRepo),
            startRecurringSeries =
                StartRecurringSeriesUseCase(
                    repo = taskRepo,
                    clock = FakeClock(SLOT_NOW),
                    timeZone = TEST_TZ,
                    materialize = materialize(),
                ),
        )

    /** The write that fills a recurring series' window. */
    fun materialize() =
        MaterializeRecurringSeriesUseCase(
            repo = taskRepo,
            unitOfWork = FakeUnitOfWork(),
            clock = FakeClock(SLOT_NOW),
        )

    fun children() =
        TaskChildrenDeps(
            checklistRepository = checklistRepo,
            attachmentsRepo = attachmentsRepo,
            projectsRepo = projectsRepo,
            tagsRepo = tagsRepo,
        )

    fun scheduling() =
        TaskSchedulingDeps(
            reminderRepo = reminderRepo,
            reminderScheduler = scheduler,
            reminderMutationCoordinator = reminderMutationCoordinator,
            reminderCleanup =
                TaskReminderCleanup(
                    scheduler = scheduler,
                    reminderRepo = reminderRepo,
                    unitOfWork = FakeUnitOfWork(),
                    coordinator = reminderMutationCoordinator,
                    logger = cleanupLogger,
                ),
            timeZoneProvider = TEST_TZ,
            notifier = notifier,
        )

    fun collaboration() =
        TaskCollaborationDeps(
            notesRepo = notesRepo,
            timeTrackingRepo = timeTrackingRepo,
            currentUser = currentUser,
        )

    fun ai() = TaskAiDeps()

    fun context() = TaskContextDeps(clock = FakeClock(SLOT_NOW), debounceMs = 300L)

    /**
     * The screen shows [task]: the flow and the repository move together.
     *
     * The reminders slot reads the task from the repository, inside the reminder lock, so
     * a test that changes what the screen shows has to change what the repository holds.
     * A flow that moves alone is a state the production app never has: the repository is
     * where the task comes from, and the flow is only what the screen last loaded.
     */
    fun showTask(
        source: TaskSource,
        task: Task?,
    ) {
        source.emit(task)
        task?.let { taskRepo.seed(it) }
    }

    /**
     * The recurring completion the slot asked for — the call, not the write.
     *
     * A recurring close goes through the use case rather than through a write of
     * `completedAt`, and this is where that is asserted.
     */
    var recurringCalled: TaskId? = null

    /**
     * The recurring completion that was actually written.
     *
     * The call and the write are two things: a refusal is a call that wrote
     * nothing, and a test that cannot tell them apart cannot assert that
     * nothing was written before the user's answer.
     */
    var recurringCompleted: TaskId? = null

    /**
     * A stand-in for the real use case that mirrors its refusal.
     *
     * The real use case refuses in its write while a prerequisite is open, and
     * the slot asks the user when the write says no. A stub that only recorded
     * the call would answer "no" to nothing, and the slot would have nothing
     * to ask about — so the stub refuses the same way the real use case does,
     * and records the write only when it is allowed to happen.
     */
    private val stubCompleteRecurring =
        object : CompleteRecurringTaskUseCase(
            repo = taskRepo,
            unitOfWork = FakeUnitOfWork(),
            clock = FakeClock(SLOT_NOW),
            timeZoneProvider = TEST_TZ,
            calculator = RecurrenceCalculator,
            materialize = materialize(),
        ) {
            override suspend fun invoke(
                taskId: TaskId,
                force: Boolean,
            ): Result<Task> {
                recurringCalled = taskId
                val task =
                    taskRepo.get(taskId)
                        ?: return Result.failure(IllegalStateException("Stub — no such task: $taskId"))
                if (!force &&
                    Blocking
                        .activeBlockers(
                            task,
                            taskRepo.tasks.value.values
                                .toList(),
                        ).isNotEmpty()
                ) {
                    return Result.failure(BlockedTasksException(setOf(taskId)))
                }
                recurringCompleted = taskId
                return Result.success(task)
            }
        }
}

/**
 * The children slot under test, with the callbacks the slot reports through.
 *
 * Shared by the child-slot test classes: the slot is the same in every one of
 * them, and only the intents and the assertions differ.
 */
internal fun slot(
    fakes: SlotFakes,
    source: TaskSource,
    scope: CoroutineScope,
    onBlockedClose: (BlockedCloseRequest) -> Unit = {},
    onSaved: (String) -> Unit = {},
    onError: (String) -> Unit = {},
    onUndoDeleteChecklistItem: (ChecklistItem) -> Unit = {},
    onUndoDeleteSubtask: (Task) -> Unit = {},
) = TaskChildrenSlot(
    taskId = TaskId("t1"),
    core = fakes.core(),
    children = fakes.children(),
    scheduling = fakes.scheduling(),
    context = fakes.context(),
    scope = testSlotScope(scope),
    taskFlow = source.state,
    onError = onError,
    onSaved = onSaved,
    onBlockedClose = onBlockedClose,
    onUndoDeleteChecklistItem = onUndoDeleteChecklistItem,
    onUndoDeleteSubtask = onUndoDeleteSubtask,
)

/** A checklist item as the slot's repository hands it over. */
internal fun checklistItem(
    id: String,
    title: String,
    order: Int,
) = ChecklistItem(
    id = ChecklistItemId.fromString(id),
    taskId = "t1",
    title = title,
    sortOrder = order,
)

/** A task flow a slot can be driven from, standing in for the coordinator's subscription. */
internal class TaskSource(initial: Task? = null) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<Task?> = _state.asStateFlow()

    fun emit(task: Task?) {
        _state.value = task
    }
}

/**
 * The reminders slot, driven with a caller-supplied coordinator and a schedule probe.
 *
 * Public on purpose: the platform tests live in the platform source sets, and they have
 * to observe the *platform* lock — the Desktop one is a file the kernel holds — while the
 * production slot arms an alarm. The fixture that builds the slot is shared, so the
 * platform test does not have to rebuild the whole dependency bundle, and does not have to
 * reach into the internals of the fixture either.
 *
 * [onSchedule] runs inside the platform call, which is inside the coordinator's critical
 * section: whatever it observes about the lock is observed *while the lock is held*.
 */
fun reminderSlotWithScheduleProbe(
    coordinator: ReminderMutationCoordinator,
    onSchedule: suspend (Reminder) -> Unit,
    scope: CoroutineScope,
    onError: (String) -> Unit = {},
): TaskRemindersSlot {
    val fakes = SlotFakes(reminderMutationCoordinator = coordinator)
    fakes.scheduler.onSchedule = onSchedule
    val source = TaskSource(task("t1").copy(dueDate = DUE, dueTime = AT_NINE))
    return reminderSlotCapturingErrors(fakes, source, scope, onError = onError)
}

internal fun task(
    id: String = "t1",
    title: String = "Test task",
    seriesId: TaskSeriesId? = null,
): Task =
    Task(
        id = TaskId(id),
        title = title,
        userId = TEST_USER,
        createdAt = SLOT_NOW,
        updatedAt = SLOT_NOW,
        seriesId = seriesId,
    )

/** Slot scopes run on the test dispatcher; collectors still need a real-time pump. */
internal fun testSlotScope(scope: CoroutineScope): AutoCloseableCoroutineScope =
    AutoCloseableCoroutineScope(scope.coroutineContext)

/** A tag for the catalogue the entity slot filters against. */
internal fun tag(
    id: com.singularity.todo.feature.tags.TagId,
    name: String,
) = com.singularity.todo.feature.tags.Tag(
    id = id,
    name = name,
    color = 0xFF00FF00.toInt(),
    createdAt = SLOT_NOW,
    updatedAt = SLOT_NOW,
    userId = TEST_USER,
)
