package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.text.TaskDescriptionHtml
import com.singularity.todo.core.ui.featureSlot.FeatureSlot
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskContextDeps
import com.singularity.todo.feature.tasks.domain.model.TaskCoreDeps
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDraftIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailDraft
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailDraftState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * The issue key every failed write of the task detail's draft is grouped under.
 *
 * Machine-shaped per the [CrashReportingPort] contract: a fixed literal, never the
 * exception's message. One key for the whole write path — the debounced edit and the
 * flush write the same row, and the stack trace in the report is what tells one
 * failure from another.
 */
private const val DRAFT_WRITE_FAILURE_ISSUE_KEY: String = "task.draft_write_failed"

/** The message a failed write is shown with. */
private const val SAVE_FAILED_MESSAGE: String = "Save failed"

/**
 * Inline editing of the task title and description.
 *
 * Keystrokes update the draft immediately so the text field stays responsive, while the
 * write to the repository is debounced. The two pipelines are separate on purpose:
 * [TaskDetailIntent.Domain.TitleChanged] pushes into the draft and into the edit flow,
 * the flow drives persistence, and the draft is what the screen renders.
 *
 * ## Why the task comes from a collector, not from the transform
 *
 * The persistence pipeline reads the *current* task when a debounced edit lands so a write
 * carries every field the user did not touch. Edits are collected independently — not paired
 * with [taskFlow] via combine — because combine replays its latest value on every
 * emission from either side. That would re-fire the previous edit whenever the task row
 * changes (priority, tags, completion), producing a redundant write and a false "saved"
 * signal.
 *
 * ## Why [seed] is public
 *
 * Seeding is a projection of the loaded task onto the draft, not a projection of the
 * flows, so it cannot live in the combine chain. The coordinator calls [seed] from its
 * task collector — once per task change rather than once per unrelated child update.
 * [TaskDetailDraftState.seed] decides what the incoming task means: the echo of our own
 * save changes nothing, an in-progress edit is never clobbered, and a rewrite from
 * outside is taken and counted in the draft's revision.
 *
 * ## One write, one signal
 *
 * A write of this draft says one thing: it landed, or it did not. A flush that wrote the
 * title and the description as two writes would say it twice, and a failure would be
 * reported once per field. So the flush writes both fields as one update of the row, and
 * the failure of that update is the failure of the flush.
 */
class TaskDraftSlot(
    private val core: TaskCoreDeps,
    private val context: TaskContextDeps,
    /**
     * The screen's own scope.
     *
     * The debounce and the ordinary writes live here: a write that belongs to the
     * screen is cancelled with the screen, and that is the truth about it — the
     * screen is there while the write runs, and gone when it does not.
     */
    private val scope: CoroutineScope,
    /**
     * The writer that owns the writes a navigation owes.
     *
     * Only the flush that an entry's disposal asks for goes through it. That write is
     * different: the disposal destroys the screen that typed it, so a write that
     * belonged to that screen would be cancelled by the very disposal that asked for
     * it (#3292). The writer's scope is the application's, and a write on it finishes
     * whether or not the screen is still there.
     *
     * The writer also orders the writes: a flush that is delayed must not land after
     * the newer edit of a detail that was opened in the meantime.
     */
    private val writer: TaskDetailDraftWriter,
    private val taskFlow: StateFlow<Task?>,
    private val onError: (String) -> Unit,
    /**
     * Reports a write that landed.
     *
     * The detail stores these edits silently, so this is the only sign the user gets
     * that the text they typed is on disk — and it fires once per write, not once per
     * keystroke.
     */
    private val onSaved: () -> Unit = {},
    /**
     * Where a failed write is reported.
     *
     * The write a pop asks for outlives the screen that typed it: it lands after the
     * entry is gone, and there is nobody left to tell. The report is the only trace
     * that the edit was lost, so it happens whether or not a screen is there to be told.
     */
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
) : FeatureSlot<TaskDetailDraft, TaskDraftIntent> {
    private val draftState = TaskDetailDraftState()
    override val state: StateFlow<TaskDetailDraft> = draftState.state

    // replay = 0: a keystroke is only worth persisting once the user pauses.
    // buffer = 4: absorbs a burst across frames without dropping the latest value.
    //
    // The flow carries the intent, not the bare text, because the intent is what
    // says whether the write belongs to the whole series or to this occurrence —
    // and that question has exactly one answer in the codebase.
    private val titleEdits =
        MutableSharedFlow<TaskDetailIntent.Domain.TitleChanged>(replay = 0, extraBufferCapacity = 4)
    private val descriptionEdits =
        MutableSharedFlow<TaskDetailIntent.Domain.DescriptionChanged>(replay = 0, extraBufferCapacity = 4)

    /**
     * The pending debounced write of the title, if one is waiting.
     *
     * A job rather than a flow operator, because a flush has to be able to take the
     * pending write over: the flush writes the draft, and a debounce that wakes up
     * afterwards would write the same text a second time.
     */
    private var titleDebounceJob: Job? = null

    /** The pending debounced write of the description. See [titleDebounceJob]. */
    private var descriptionDebounceJob: Job? = null

    /**
     * The last flush this slot started, and whether it landed.
     *
     * A flush that navigates is followed by the disposal's flush: the same draft, asked
     * for twice. The record is what makes the second ask the first write instead of a
     * second one — and a write that was refused is asked for again, because the
     * disposal is the last chance the edit has.
     */
    private var lastFlush: FlushRecord? = null

    init {
        val debounceMs = context.debounceMs.milliseconds

        scope.launch {
            titleEdits.collect { edit ->
                titleDebounceJob?.cancel()
                titleDebounceJob =
                    scope.launch {
                        delay(debounceMs)
                        if (edit.title.isBlank()) {
                            draftState.revertTitle()
                            return@launch
                        }
                        val task = taskFlow.value ?: return@launch
                        write(task, edit) { copy(title = edit.title) }
                    }
            }
        }

        scope.launch {
            descriptionEdits.collect { edit ->
                descriptionDebounceJob?.cancel()
                descriptionDebounceJob =
                    scope.launch {
                        delay(debounceMs)
                        val task = taskFlow.value ?: return@launch
                        write(task, edit) { withDescriptionHtml(edit.description) }
                    }
            }
        }
    }

    /**
     * Writes the edit to the whole series when the field is shared, and to this
     * occurrence alone when it is not.
     *
     * Title and description describe the *work*, so in a series they belong to
     * every member: a series whose three rows carry three titles says three
     * different things about the same job, and no rule says which is right.
     *
     * The write belongs to the screen: it is cancelled with it. The flush that an
     * entry's disposal asks for does not come through here — it rides the writer's
     * scope, because the disposal destroys the screen it belongs to.
     */
    private fun write(
        task: Task,
        intent: TaskDetailIntent.Domain,
        transform: Task.() -> Task,
    ) = writer.launchOn(writeTarget(task, intent), scope) {
        writeNow(task, intent, transform)
    }

    /**
     * The write itself, under the writer's queue for its target.
     *
     * Two writes of the same row must not race: both of them read the row and write
     * it back, so the one that lands last reverts the other's change.
     */
    private suspend fun writeNow(
        task: Task,
        intent: TaskDetailIntent.Domain,
        transform: Task.() -> Task,
    ): Result<Unit> {
        val seriesId = task.seriesId
        val result: Result<Unit> =
            if (seriesId != null && sharedFieldOf(intent) != null) {
                core.updateSeries.updateSeries(seriesId) { it.transform() }.map { }
            } else {
                core.updateTask(task.id) { it.transform() }.map { }
            }
        result
            .onFailure { failure -> reportWriteFailure(failure) }
            .onSuccess { reportSaved() }
        return result
    }

    /**
     * The queue a write of this edit belongs to.
     *
     * A series write and an occurrence write are different rows, so they queue
     * separately: a write of another task must not wait for this one, and this one
     * must not wait for another task.
     */
    private fun writeTarget(
        task: Task,
        intent: TaskDetailIntent.Domain,
    ): String {
        val seriesId = task.seriesId
        return if (seriesId != null && sharedFieldOf(intent) != null) {
            "series:$seriesId"
        } else {
            "task:" + task.id
        }
    }

    /**
     * Delivers a write's outcome to the screen — while there is a screen.
     *
     * The write a pop asks for outlives the screen that typed it: it lands after the
     * entry is gone, and the screen it belonged to no longer exists. Its callbacks
     * belong to that screen, so they are dropped rather than delivered to a
     * ViewModel that has been torn down.
     */
    private fun reportToScreen(callback: () -> Unit) {
        if (scope.isActive) callback()
    }

    /**
     * Reports a write that landed — to the screen, while there is one.
     *
     * The pulse is the screen's own sign, so it follows the screen's fate: a write
     * that lands after the entry is gone has nobody left to show it to.
     */
    private fun reportSaved() {
        reportToScreen { onSaved() }
    }

    /**
     * Reports a write that failed.
     *
     * The report is unconditional and the screen is told only while it is there: the
     * write a pop asks for lands after the entry is gone, and a failure nobody is told
     * about is a failure nobody knows about. So the failure goes to the reporter
     * always, and to the screen while there is one — and it goes there once, because
     * one failed write is one failure.
     */
    private fun reportWriteFailure(failure: Throwable) {
        crashReporter.report(failure, DRAFT_WRITE_FAILURE_ISSUE_KEY)
        reportToScreen { onError(SAVE_FAILED_MESSAGE) }
    }

    /**
     * Seeds the draft from the loaded task.
     *
     * The seed decides what the incoming task means — see
     * [TaskDetailDraftState.seed]. A task arriving again is not a reason to
     * reset the text field: only a rewrite from outside, on a draft that holds
     * no unsaved edits, replaces the text.
     */
    fun seed(
        title: String,
        descriptionHtml: String,
    ) = draftState.seed(title, descriptionHtml)

    /**
     * Writes the current draft if it differs from the stored one, and hands back the
     * write.
     *
     * The write goes to the [writer], so it does not wait for the screen: the disposal
     * that flushes the draft destroys the screen it belonged to, and a write that was
     * a child of that screen's scope would be cancelled by the disposal that asked
     * for it. The write is *started* here and *lands* wherever the writer's scope
     * takes it — the caller that wants to know may await the returned write, and the
     * caller that cannot (the disposal) may ignore it.
     *
     * The two fields go out as one write under one queue: they are two fields of the
     * same row, and two writes of the same row would let the one that lands last
     * revert the other. One write is one signal — the user is told once that the edit
     * landed, and a failure is reported once.
     *
     * The pending debounced write is taken over: the flush writes the draft, and a
     * debounce that woke up afterwards would write the same text a second time.
     */
    fun flush(): Deferred<Result<Unit>> {
        cancelPendingDebounces()
        val values = currentDraftValues()
        val pending = pendingWriteOf(values)
        if (pending != null) return pending
        return startWrite(values) ?: completedSuccess()
    }

    /**
     * The values the draft holds right now.
     *
     * The values are what makes two flushes the same flush: the one the navigation
     * asked for and the one the disposal asked for carry the same text.
     */
    private fun currentDraftValues(): DraftValues {
        val draft = draftState.state.value
        return DraftValues(title = draft.title.value, description = draft.description.value)
    }

    /**
     * The write that already carries these values, if there is one.
     *
     * A write of this draft that is still on its way is the same write, not a second
     * one. A write that landed carries the draft already. A write that was refused
     * does not, and this ask tries again — the disposal is the last chance the edit
     * has.
     */
    private fun pendingWriteOf(values: DraftValues): Deferred<Result<Unit>>? {
        val previous = lastFlush
        if (previous == null || previous.values != values) return null
        if (!previous.write.isCompleted) return previous.write
        if (previous.landed.value) return completedSuccess()
        return null
    }

    /**
     * Starts the write of these values, if they differ from the stored ones.
     *
     * One write carries both fields: they are two fields of the same row, and two
     * writes of the same row would let the one that lands last revert the other.
     * One write is one signal — the user is told once that the edit landed, and a
     * failure is reported once.
     */
    private fun startWrite(values: DraftValues): Deferred<Result<Unit>>? {
        val task = taskFlow.value ?: return null
        val title = values.title
        val description = values.description
        val writeTitle = title.isNotBlank() && title != task.title
        val writeDescription = description != task.descriptionRichHtml
        if (!writeTitle && !writeDescription) return null

        val landed = MutableStateFlow(false)
        // Both fields are shared fields, so the write belongs to the same target as
        // either of them alone.
        val write =
            writer.async(writeTarget(task, TaskDetailIntent.Domain.TitleChanged(title))) {
                val result =
                    writeNow(task, TaskDetailIntent.Domain.TitleChanged(title)) {
                        var updated = this
                        if (writeTitle) updated = updated.copy(title = title)
                        if (writeDescription) updated = updated.withDescriptionHtml(description)
                        updated
                    }
                landed.value = result.isSuccess
                result
            }
        lastFlush = FlushRecord(values = values, write = write, landed = landed)
        return write
    }

    /**
     * Stops the debounced writes that have not started yet.
     *
     * The flush writes the draft as it is, so a debounce that wakes up afterwards
     * would write the same text again — a second write of a row that is already
     * written, and a second "saved" for one edit.
     */
    private fun cancelPendingDebounces() {
        titleDebounceJob?.cancel()
        titleDebounceJob = null
        descriptionDebounceJob?.cancel()
        descriptionDebounceJob = null
    }

    /** A write that had nothing to write. */
    private fun completedSuccess(): Deferred<Result<Unit>> = CompletableDeferred(Result.success(Unit))

    override fun onIntent(intent: TaskDraftIntent) {
        when (intent) {
            is TaskDetailIntent.Domain.TitleChanged -> {
                draftState.setTitle(intent.title)
                titleEdits.tryEmit(intent)
            }

            is TaskDetailIntent.Domain.DescriptionChanged -> {
                draftState.setDescription(intent.description)
                descriptionEdits.tryEmit(intent)
            }
        }
    }

    /**
     * The values one flush carries.
     *
     * Two flushes of the same values are the same write: the one the navigation asked
     * for and the one the disposal asked for.
     */
    private data class DraftValues(val title: String, val description: String)

    /**
     * One flush: the values it carried, the write, and whether it landed.
     *
     * [landed] is a flow rather than a flag because the write runs on the writer's
     * scope and the flush is asked for on the screen's — two different threads, and
     * the answer has to be visible across them.
     */
    private class FlushRecord(
        val values: DraftValues,
        val write: Deferred<Result<Unit>>,
        val landed: StateFlow<Boolean>,
    )
}

/**
 * Sets the description from the editor's HTML.
 *
 * The rich field carries the markup and the plain field carries its projection:
 * one write, so the full-text index and every plain-text reader keep seeing the
 * text a person wrote.
 */
private fun Task.withDescriptionHtml(html: String): Task =
    copy(
        descriptionHtml = html.ifBlank { null },
        description = TaskDescriptionHtml.plainText(html).ifBlank { null },
    )
