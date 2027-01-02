package com.singularity.todo.feature.tasks.domain.model

import com.singularity.todo.core.attachments.AttachmentRepository
import com.singularity.todo.core.files.SharePort
import com.singularity.todo.core.linkpreview.LinkPreviewRepository
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.feature.ai.use_cases.DecomposeTaskUseCase
import com.singularity.todo.feature.ai.use_cases.FirstStepUseCase
import com.singularity.todo.feature.ai.use_cases.GenerateChecklistUseCase
import com.singularity.todo.feature.ai.use_cases.GenerateDescriptionUseCase
import com.singularity.todo.feature.ai.use_cases.PickTimeUseCase
import com.singularity.todo.feature.ai.use_cases.RefineTaskUseCase
import com.singularity.todo.feature.checklist.domain.port.ChecklistRepository
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.proposals.domain.usecase.ApplyProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.EditProposalItemUseCase
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.TaskReminderCleanup
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.CompleteRecurringTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.DetachTaskFromSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.StartRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.TaskReopenUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskUseCase
import com.singularity.todo.feature.timetracking.domain.port.TimeTrackingRepository
import kotlin.time.Clock

/**
 * Dependencies for [com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator],
 * grouped by what reads them.
 *
 * The grouping is **measured, not chosen.** Each slot was grepped for the fields it
 * actually reads, and every bundle below is exactly the set one slot or the coordinator
 * needs — no more. The old flat class listed 24 constructor parameters and every slot
 * held the whole bag, so `TaskAiSlot` could reach the reminder scheduler and
 * `TaskLifecycleSlot` could reach the AI use cases. Nothing stopped either, and nothing
 * would have failed if they had.
 *
 * The bundles are the reason this is a real restriction rather than a rename: a slot now
 * takes the two or three groups it uses, so a new dependency has to be threaded through
 * the type before it is reachable at all.
 *
 * **Size discipline.** Every bundle is at or under detekt's
 * `LongParameterList.allowedConstructorParameters` (8), and the aggregate is 6. The old
 * 24-parameter class was invisible to that rule only because
 * `ignoreDataClasses: true` — which is exactly why it survived unexamined.
 *
 * Nullable members are nullable per-bundle, so a caller that wants the screen without AI
 * supplies an empty [TaskAiDeps] rather than seven `= null` arguments.
 */
data class TaskDetailDeps(
    val core: TaskCoreDeps,
    val children: TaskChildrenDeps,
    val scheduling: TaskSchedulingDeps,
    val collaboration: TaskCollaborationDeps,
    val ai: TaskAiDeps,
    val context: TaskContextDeps,
    /**
     * The link preview under the title.
     *
     * Nullable because a test that has no business reading the network should not have
     * to build one: the slot is simply absent, and the screen shows no card. A preview
     * is decoration — the task is fully usable without it.
     */
    val linkPreview: LinkPreviewRepository? = null,
    /**
     * The platform's share, for the overflow menu's Share row.
     *
     * Required, and not defaulted: a screen whose share row cannot do anything is
     * a row that lies to the user, and a default that quietly swallowed the share
     * would hide that. The port is the platform's own — the same one the agenda
     * and the notes list use — and the text handed over is the task's own.
     */
    val sharePort: SharePort,
)

/**
 * Reading and writing the task row itself.
 *
 * Held by the coordinator, the draft, entity, completion, children, and lifecycle slots —
 * the six that mutate the task. [TaskDetailCoordinator][com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator]
 * subscribes through [taskRepo]; everything else writes through [updateTask].
 */
data class TaskCoreDeps(
    val taskRepo: TaskRepository,
    val updateTask: UpdateTaskUseCase,
    val createTask: CreateTaskUseCase,
    val completeRecurring: CompleteRecurringTaskUseCase,
    /**
     * The rule of closing a task: the write refuses while a prerequisite is
     * open, and a task that comes back to work brings its project with it.
     */
    val completion: TaskReopenUseCase,
    /**
     * Writes one change to every member of a series.
     *
     * Present because a series is several rows: a shared field has to reach all
     * of them, and doing that from the slots would put the rule in two places.
     */
    val updateSeries: UpdateTaskSeriesUseCase,
    /**
     * Takes one occurrence out of its series.
     *
     * The occasion for it is a date that turned out to be a different job. The
     * occurrence keeps its date and stops claiming to be one of several.
     */
    val detachFromSeries: DetachTaskFromSeriesUseCase,
    /**
     * Turns a task that stands alone into a recurring series.
     *
     * Setting a rule on a task is the one door besides the create screen through
     * which a rule reaches a row, and it has to materialise the series — otherwise
     * a "repeating" task would be a single row with a rule and no future.
     */
    val startRecurringSeries: StartRecurringSeriesUseCase,
)

/**
 * Repositories for collections that hang off the task: checklist, subtasks, attachments,
 * and the project and tag catalogue the picker reads.
 *
 * Split from [TaskCoreDeps] because only the children and entity slots touch it, and it is
 * the widest group of the collection repositories.
 */
data class TaskChildrenDeps(
    val checklistRepository: ChecklistRepository,
    val attachmentsRepo: AttachmentRepository,
    val projectsRepo: ProjectsRepository,
    val tagsRepo: com.singularity.todo.feature.tags.TagsRepository,
)

/**
 * Reminders and the platform alarm that fires them.
 *
 * Both the reminders slot and the lifecycle slot need the scheduler — the first to arm an
 * alarm, the second to cancel them so a deleted task's alarm does not fire at nothing. The
 * timezone provider is here because reminder fire times are resolved in it.
 */
data class TaskSchedulingDeps(
    val reminderRepo: ReminderRepository,
    val reminderScheduler: ReminderScheduler,
    /**
     * The lock every change to a reminder takes.
     *
     * The slot used to hold a mutex of its own, which serialized the slot against
     * itself and against nothing else: the calendar sync and the delivery changed the
     * same rows without knowing the slot existed. The lock is shared, so a reminder is
     * changed by one owner at a time whichever owner that is.
     */
    val reminderMutationCoordinator: ReminderMutationCoordinator,
    /**
     * Removes a task's reminders together with the task itself.
     *
     * The rule about what may fail during that cleanup is stated once, in one place,
     * because it is the same rule everywhere a task leaves the active lists — the task
     * detail screen, the project screen, the proposal dispatch, the seed writer.
     */
    val reminderCleanup: TaskReminderCleanup,
    val timeZoneProvider: TimeZoneProvider,
    /**
     * Whether a notification can be shown *right now*.
     *
     * A reminder is a promise of a notification: the alarm fires and something
     * appears. Where nothing can appear, the promise cannot be kept, and the
     * stored row would render as a live reminder forever while no notification
     * ever does.
     *
     * It is a port and not a flag because the answer changes while the app
     * runs — the user can revoke the notification permission in the system
     * settings and come back — and because only the platform can read it.
     */
    val notifier: Notifier,
)

/**
 * Cross-feature reads: notes that link to the task, time tracking, and the proposal flow.
 *
 * The coordinator owns these directly — the logbook collector, the time slot, and the
 * proposal intents are all assembled there rather than in a slot.
 */
data class TaskCollaborationDeps(
    val notesRepo: NotesRepository,
    val timeTrackingRepo: TimeTrackingRepository,
    val currentUser: ProfileAwareCurrentUser,
    val linkRepo: InternalLinkRepository? = null,
    val proposals: ProposalRepository? = null,
    val applyProposal: ApplyProposalItemUseCase? = null,
    val editProposal: EditProposalItemUseCase? = null,
)

/**
 * AI-assisted actions, all optional.
 *
 * Every use case is nullable so a build without the AI module still constructs the screen.
 * A missing use case takes the same failure path as a failed call — [com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskAiSlot.withUseCase]
 * turns "not configured" into an error rather than a silent no-op, so a misconfigured
 * production build reports instead of quietly doing nothing.
 */
data class TaskAiDeps(
    val refineTask: RefineTaskUseCase? = null,
    val generateDescription: GenerateDescriptionUseCase? = null,
    val generateChecklist: GenerateChecklistUseCase? = null,
    val decomposeTask: DecomposeTaskUseCase? = null,
    val pickTime: PickTimeUseCase? = null,
    val firstStep: FirstStepUseCase? = null,
)

/**
 * Ambient values rather than collaborators: the clock every slot stamps writes with, and
 * the draft slot's debounce.
 *
 * Grouped apart from the repositories so that "what time is it" and "how long do we wait"
 * are one substitution point in tests. `debounceMs` is exposed so slot tests can use a
 * short duration and stay on virtual time.
 */
data class TaskContextDeps(val clock: Clock, val debounceMs: Long = 300L)
