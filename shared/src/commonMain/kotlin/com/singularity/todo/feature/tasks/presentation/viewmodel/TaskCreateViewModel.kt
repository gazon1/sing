package com.singularity.todo.feature.tasks.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.Either
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.text.TaskDescriptionHtml
import com.singularity.todo.core.ui.DraftMviViewModel
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.TaskDraftKeys
import com.singularity.todo.feature.tasks.domain.state.DraftAttachment
import com.singularity.todo.feature.tasks.domain.state.DraftChecklistItem
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskCreateDiscardState
import com.singularity.todo.feature.tasks.domain.state.TaskCreateError
import com.singularity.todo.feature.tasks.domain.state.TaskCreateIntent
import com.singularity.todo.feature.tasks.domain.state.TaskCreateUiEvent
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.domain.state.TaskTitleValidation
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskFromDraft
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

data class TaskCreateDeps(
    val createFromDraft: CreateTaskFromDraft,
    val logger: Logger,
    val draftStore: DraftStore,
    val writer: TaskDraftWriter,
) {
    companion object {
        val DRAFT_KEY = TaskDraftKeys.TASK_CREATE
    }
}

/**
 * The ViewModel behind the task create editor.
 *
 * It owns the draft the person is editing: the title, the date, the checklist and
 * the attachments. The draft is autosaved under a key derived from the scope the
 * editor was opened from, so a draft started in a project's agenda is restored
 * into that project rather than into the generic one.
 *
 * The scope arrives as four named seed values rather than as four positional
 * arguments, because Koin matches parameters by position and type and not by
 * name — see [TaskCreateSeed] for the seam this closes.
 */
class TaskCreateViewModel(
    private val deps: TaskCreateDeps,
    initialDueDate: LocalDate?,
    private val draftKey: String?,
    initialProjectId: ProjectId? = null,
    initialTagIds: Set<TagId> = emptySet(),
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    /**
     * The draft store this editing session writes into.
     *
     * The session owns the namespace it was opened in: it restored its draft from
     * that namespace, and every write it makes — the autosave, the discard cleanup —
     * belongs to it. The store the editor holds is therefore bound to the identity
     * that was active when the editor opened, and a profile switch that happens while
     * the editor is alive does not move the draft into the new profile's namespace
     * (#3615).
     *
     * The default binds the store the dependencies carry; it is a parameter because the
     * autosave and the restore below capture it, and a captured property would be read
     * before the class body is initialised.
     */
    private val sessionStore: DraftStore = deps.draftStore.bindToSession(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : DraftMviViewModel<TaskDraft, TaskCreateIntent, TaskCreateUiEvent>(
        initialDraft = taskDraftSeed(initialDueDate, initialProjectId, initialTagIds),
        autosave = { draft ->
            sessionStore.save(
                taskDraftStorageKey(draftKey, initialProjectId, initialTagIds),
                draft,
                TaskDraft.serializer(),
            )
        },
        crashReporter = crashReporter,
        restore = {
            sessionStore.load(
                taskDraftStorageKey(draftKey, initialProjectId, initialTagIds),
                TaskDraft.serializer(),
            )
        },
        logger = deps.logger,
        scope = scope,
    ) {
    private val storageKey = taskDraftStorageKey(draftKey, initialProjectId, initialTagIds)

    /**
     * Whether the person threw this draft away.
     *
     * A discarded draft takes no more edits. The editor that delivered them has left,
     * and an edit that arrives after the discard is a delivery that was already on its
     * way: the field's push of the text the person threw away. The write that follows
     * would put the thrown-away text back into the store, and the next editor would
     * open it.
     */
    private var isDiscarded = false

    /**
     * The state of the discard cleanup.
     *
     * A flow of its own, beside the MVI state: the cleanup is not a property of
     * the draft — it is a write in flight that the screen has to know about, and
     * the editor's state type is the base class's to decide. The screen reads it
     * the way it reads the ViewModel's other side channels (the tags screen reads
     * its pending delete the same way).
     */
    private val discardStateFlow = MutableStateFlow<TaskCreateDiscardState>(TaskCreateDiscardState.Idle)

    /** The state of the discard cleanup — read-only, for the screen. */
    val discardState: StateFlow<TaskCreateDiscardState> = discardStateFlow.asStateFlow()

    /**
     * What the screen has to say about the draft, as a value it can localize.
     *
     * A channel of its own, beside the MVI state: the base class's error slot carries
     * the sentences the persistence layer produces, and the editor's own failures are
     * not sentences — they are facts, and the screen turns a fact into words (#2330).
     */
    private val createErrorFlow = MutableStateFlow<TaskCreateError?>(null)

    /** What the screen has to say about the draft — read-only, for the screen. */
    val createError: StateFlow<TaskCreateError?> = createErrorFlow.asStateFlow()

    override fun validate(draft: TaskDraft): String? = TaskTitleValidation.error(draft.title.text)

    override suspend fun persist(draft: TaskDraft): Either<AppError, Unit> =
        when (val result = deps.createFromDraft(draft)) {
            is Either.Left -> Either.Left(result.error)
            is Either.Right -> Either.Right(Unit)
        }

    override suspend fun onSaved(saved: TaskDraft): TaskDraft? {
        deps.logger.i(tag = "TaskCreateViewModel") { "task created, clearing draft" }
        clearDrafts().forEach { failure ->
            deps.logger.e(failure, tag = "TaskCreate") { "draft clear failed after the save" }
        }
        emit(TaskCreateUiEvent.Saved)
        // The create editor does not adjust the draft: the stored task is what was
        // submitted, and the screen navigates away.
        return null
    }

    override fun onAutosaveError(e: Throwable) {
        deps.logger.e(e, tag = "TaskCreate") { "autosave failed" }
    }

    override fun onIntent(intent: TaskCreateIntent) {
        // A discarded draft takes no more edits — and that is the whole editor, not
        // two of its fields. The guard is here, at the door, rather than in every
        // branch: a branch that forgot it would write the thrown-away draft back
        // into the store through the autosave, and the next editor would open it
        // (#3380). The save is refused for the same reason — a task that was just
        // thrown away is not a task the person wants.
        //
        // The retry is the one exception: it runs the cleanup again, and it is
        // offered only after a cleanup that failed.
        if (isDiscarded && intent !is TaskCreateIntent.RetryDiscard) return

        // Whether this intent dropped the recurrence rule. The screen is told once,
        // at the end of the intent, so the newest fact is the one it shows.
        var recurrenceDropped = false

        when (intent) {
            is TaskCreateIntent.TitleChanged -> {
                updateDraft { it.copy(title = it.title.echoed(intent.title)) }
            }

            is TaskCreateIntent.DescriptionChanged -> {
                updateDraft {
                    it.copy(
                        descriptionHtml = it.descriptionHtml.echoed(intent.description),
                        description = it.description.echoed(TaskDescriptionHtml.plainText(intent.description)),
                    )
                }
            }

            is TaskCreateIntent.SetPriority -> {
                updateDraft { it.copy(priority = intent.priority) }
            }

            is TaskCreateIntent.SetDueDate -> {
                updateDraft {
                    val option = intent.date?.let { DueDateOption.Custom(it, it.toString()) } ?: DueDateOption.None
                    it.copy(dueDate = option, extraDueDates = emptyList())
                }
            }

            is TaskCreateIntent.SetDueDates -> {
                recurrenceDropped = setDueDates(intent.dates)
            }

            is TaskCreateIntent.SetDueTime -> {
                updateDraft { it.copy(dueTime = intent.time) }
            }

            TaskCreateIntent.DueDateCleared -> {
                updateDraft { it.copy(dueDate = DueDateOption.None, dueTime = null, extraDueDates = emptyList()) }
            }

            is TaskCreateIntent.SetStartDate -> {
                updateDraft {
                    val option = intent.date?.let { DueDateOption.Custom(it, it.toString()) } ?: DueDateOption.None
                    it.copy(startDate = option)
                }
            }

            is TaskCreateIntent.SetStartTime -> {
                updateDraft { it.copy(startTime = intent.time) }
            }

            is TaskCreateIntent.SetEndDate -> {
                updateDraft {
                    val option = intent.date?.let { DueDateOption.Custom(it, it.toString()) } ?: DueDateOption.None
                    // The deadline's time belongs to the deadline: clearing the date clears
                    // the time with it, so a draft never carries a time that belongs to
                    // nothing.
                    it.copy(
                        endDate = option,
                        endTime = if (intent.date == null) null else it.endTime,
                    )
                }
            }

            is TaskCreateIntent.SetEndTime -> {
                updateDraft { it.copy(endTime = intent.time) }
            }

            is TaskCreateIntent.SetProject -> {
                updateDraft { it.copy(projectId = intent.projectId?.value) }
            }

            is TaskCreateIntent.SetTags -> {
                updateDraft { it.copy(tagIds = intent.tagIds.map { it.value }) }
            }

            is TaskCreateIntent.SetRecurrence -> {
                updateDraft { it.copy(recurrence = intent.spec) }
            }

            is TaskCreateIntent.SetReminder -> {
                // `AT_DUE` is the sheet's "no reminder" choice, not an offset:
                // a reminder at the due moment is not a reminder the app keeps,
                // and the draft says so by carrying none.
                updateDraft {
                    it.copy(
                        reminderOffset =
                            intent.offset.takeIf { offset -> offset != ReminderOffset.AT_DUE },
                    )
                }
            }

            TaskCreateIntent.ClearReminder -> {
                updateDraft { it.copy(reminderOffset = null) }
            }

            TaskCreateIntent.PinToggled -> {
                updateDraft { it.copy(isPinned = !it.isPinned) }
            }

            is TaskCreateIntent.SetEstimate -> {
                updateDraft { it.copy(estimateMinutes = intent.minutes) }
            }

            is TaskCreateIntent.AddChecklistItem -> {
                val newItem =
                    DraftChecklistItem(
                        id =
                            com.singularity.todo.core.ids
                                .nextId(),
                        text = intent.text,
                    )
                updateDraft { it.copy(checklist = it.checklist + newItem) }
            }

            is TaskCreateIntent.ToggleChecklistItem -> {
                updateDraft { draft ->
                    draft.copy(
                        checklist =
                            draft.checklist.map { item ->
                                if (item.id == intent.id) item.copy(isChecked = !item.isChecked) else item
                            },
                    )
                }
            }

            is TaskCreateIntent.RemoveChecklistItem -> {
                updateDraft { draft ->
                    draft.copy(
                        checklist =
                            draft.checklist.filter {
                                it.id !=
                                    intent.id
                            },
                    )
                }
            }

            is TaskCreateIntent.AddAttachmentUrl -> {
                val newAttachment = DraftAttachment(url = intent.url, title = intent.title)
                updateDraft { it.copy(attachments = it.attachments + newAttachment) }
            }

            is TaskCreateIntent.RemoveAttachmentUrl -> {
                updateDraft { draft ->
                    draft.copy(
                        attachments =
                            draft.attachments.filter {
                                it.url !=
                                    intent.url
                            },
                    )
                }
            }

            TaskCreateIntent.SaveClicked -> {
                save()
            }

            TaskCreateIntent.DismissError -> {
                dismissError()
                // The error the screen was told about is dismissed with it.
                createErrorFlow.value = null
                return
            }

            TaskCreateIntent.Discard -> {
                startDiscard()
            }

            TaskCreateIntent.RetryDiscard -> {
                // Only a failed cleanup is worth running again: a cleanup that is
                // still running would be started a second time, and one that
                // finished has nothing left to do.
                if (discardStateFlow.value is TaskCreateDiscardState.Failed) {
                    startDiscard()
                }
            }
        }

        publishCreateError(recurrenceDropped)
    }

    /**
     * Runs the discard cleanup, or runs it again after a failure.
     *
     * The cleanup lives on the writer, so it outlives this editor (#3380): the
     * entry's teardown cannot cancel a clear that is already running. But the
     * screen does not leave on the request either: it leaves on the event that
     * says the cleanup finished. A cleanup that failed leaves the discarded draft
     * in the store, and an editor that closed over it would let the next editor
     * restore the text the person threw away.
     */
    private fun startDiscard() {
        if (discardStateFlow.value is TaskCreateDiscardState.Discarding) return
        // The draft is closed from here: an edit that arrives after the discard
        // is a delivery that was already on its way — the field's push of the
        // text the person threw away — and accepting it would write that text
        // back into the store, so the next editor would open it.
        isDiscarded = true
        // Captured before the launch: the value the pending autosave carries is the
        // one the person threw away, not whatever the editor holds by the time the
        // coroutine runs.
        val discarded = draft
        val key = storageKey
        discardStateFlow.value = TaskCreateDiscardState.Discarding
        val cleanup =
            deps.writer.async(key) {
                var failures = emptyList<Throwable>()
                // Under the same lock as the autosave: the write the debounce still
                // holds for this draft would otherwise land after the clear and bring
                // the thrown-away task back (#3256).
                forgetPendingAutosave(discarded) {
                    failures = clearDrafts()
                }
                failures
            }
        vmScope.launch {
            val failures =
                try {
                    cleanup.await()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (
                    @Suppress("TooGenericExceptionCaught") failure: Exception,
                ) {
                    // The cleanup reports its own failures; this arm is the
                    // unexpected one — the writer's own machinery gave up. It is
                    // still a failed discard: the editor stays open and the
                    // person is told.
                    listOf(failure)
                }
            if (failures.isEmpty()) {
                discardStateFlow.value = TaskCreateDiscardState.Idle
                emit(TaskCreateUiEvent.DiscardCompleted)
            } else {
                deps.logger.e(failures.first(), tag = "TaskCreate") { "discard cleanup failed" }
                discardStateFlow.value = TaskCreateDiscardState.Failed(DISCARD_FAILED_MESSAGE)
            }
        }
    }

    /**
     * Clears every key the discarded draft could be stored under.
     *
     * All of them are tried, even when one of them fails: the keys are the scoped
     * one, the explicit draft key and the generic one, and a failure of one of
     * them says nothing about the others. The failures are returned, not
     * swallowed: the caller has to know that the discard did not happen, because
     * a swallowed failure is a discarded draft that comes back (#3380).
     */
    private suspend fun clearDrafts(): List<Throwable> {
        val failures = mutableListOf<Throwable>()
        listOfNotNull(storageKey, draftKey, TaskCreateDeps.DRAFT_KEY).distinct().forEach { key ->
            runCatchingCancellable { sessionStore.clear(key) }
                .onFailure { failure ->
                    failures += failure
                    deps.logger.e(failure, tag = "TaskCreate") { "draft clear failed for $key" }
                }
        }
        return failures
    }

    /**
     * Sets the draft's dates, and says whether the recurrence rule was dropped.
     *
     * A task with several dates is not a series: the rule goes, and the screen is told
     * that it went.
     */
    private fun setDueDates(dates: Set<LocalDate>): Boolean {
        if (dates.isEmpty()) {
            updateDraft { it.copy(dueDate = DueDateOption.None, extraDueDates = emptyList()) }
            return false
        }
        val sorted = dates.sorted()
        val primary = sorted.first()
        val extras = sorted.drop(1)
        val dropsRecurrence = extras.isNotEmpty() && draft.recurrence != null
        updateDraft {
            it.copy(
                dueDate = DueDateOption.Custom(primary, primary.toString()),
                extraDueDates = extras,
                recurrence = if (extras.isNotEmpty()) null else it.recurrence,
            )
        }
        return dropsRecurrence
    }

    /**
     * Publishes what the screen has to say about the draft.
     *
     * The title is the editor's own rule, and the screen shows it under the field; the
     * dropped recurrence is a fact about the draft, and the screen shows it in a
     * snackbar. One value at a time: the drop is the newer fact, and it wins.
     */
    private fun publishCreateError(recurrenceDropped: Boolean) {
        createErrorFlow.value =
            when {
                recurrenceDropped -> TaskCreateError.RecurrenceDropped
                TaskTitleValidation.isInvalid(draft.title.text) -> TaskCreateError.TitleRequired
                else -> null
            }
    }

    private companion object {
        const val DISCARD_FAILED_MESSAGE = "Could not delete the draft"
    }
}

/**
 * The draft a fresh create editor starts from.
 *
 * The due date is the prefill the tab that opened the screen asked for; the
 * project and tags are the scope of the list it was opened from. All three are
 * seeds: a restored draft wins over this one, because it carries what the person
 * was already writing.
 */
private fun taskDraftSeed(
    initialDueDate: LocalDate?,
    initialProjectId: ProjectId?,
    initialTagIds: Set<TagId>,
): TaskDraft =
    TaskDraft(
        dueDate = initialDueDate?.let { DueDateOption.Custom(it, it.toString()) } ?: DueDateOption.None,
        projectId = initialProjectId?.value,
        tagIds = initialTagIds.map { it.value },
    )

internal fun taskDraftStorageKey(
    draftKey: String?,
    initialProjectId: ProjectId?,
    initialTagIds: Set<TagId>,
): String =
    buildString {
        append(draftKey ?: TaskCreateDeps.DRAFT_KEY)
        initialProjectId?.let { append(":project:").append(it.value) }
        if (initialTagIds.isNotEmpty()) {
            append(":tags:").append(initialTagIds.map { it.value }.sorted().joinToString(","))
        }
    }
