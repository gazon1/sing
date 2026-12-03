package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.text.TaskDescriptionHtml
import com.singularity.todo.core.ui.featureSlot.FeatureSlot
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskContextDeps
import com.singularity.todo.feature.tasks.domain.model.TaskCoreDeps
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDraftIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailDraft
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailDraftState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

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
 * with [taskFlow] via `combine` — because `combine` replays its latest value on every
 * emission from either side. That would re-fire the previous edit whenever the task row
 * changes (priority, tags, completion), producing a redundant write and a false "saved"
 * signal.
 *
 * ## Why [seed] is public
 *
 * Seeding is a projection of the loaded task onto the draft, not a projection of the
 * flows, so it cannot live in the `combine` chain. The coordinator calls [seed] from its
 * task collector — once per task change rather than once per unrelated child update.
 * [TaskDetailDraftState.seed] decides what the incoming task means: the echo of our own
 * save changes nothing, an in-progress edit is never clobbered, and a rewrite from
 * outside is taken and counted in the draft's revision.
 */
@OptIn(FlowPreview::class)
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
     * that the text they typed is on disk — and it fires once per debounced write, not
     * once per keystroke.
     */
    private val onSaved: () -> Unit = {},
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

    init {
        val debounceMs = context.debounceMs.milliseconds

        scope.launch {
            titleEdits.debounce(debounceMs).collect { edit ->
                if (edit.title.isBlank()) {
                    draftState.revertTitle()
                    return@collect
                }
                val task = taskFlow.value ?: return@collect
                write(task, edit) { copy(title = edit.title) }
            }
        }

        scope.launch {
            descriptionEdits.debounce(debounceMs).collect { edit ->
                val task = taskFlow.value ?: return@collect
                write(task, edit) { withDescriptionHtml(edit.description) }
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
    ) {
        val seriesId = task.seriesId
        if (seriesId != null && sharedFieldOf(intent) != null) {
            core.updateSeries
                .updateTaskOrSeries(task.id, spreadToSeries = true) { it.transform() }
                .onFailure { reportError("Save failed") }
                .onSuccess { reportSaved() }
        } else {
            core
                .updateTask(task.id) { it.transform() }
                .onFailure { reportError("Save failed") }
                .onSuccess { reportSaved() }
        }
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
            "task:${task.id}"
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

    private fun reportError(message: String) = reportToScreen { onError(message) }

    private fun reportSaved() = reportToScreen { onSaved() }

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
     * Forces a write of the current draft if it differs from the original, bypassing
     * the debounce. Used when the entry leaves the screen, so a pending keystroke is
     * not lost.
     *
     * The write goes to the [writer], so it does not wait for the screen: the disposal
     * that flushes the draft destroys the screen it belonged to, and a write that was
     * a child of that screen's scope would be cancelled by the disposal that asked
     * for it. The write is *started* here and *lands* wherever the writer's scope
     * takes it — the flush does not block, and the navigation does not wait for it.
     *
     * The two fields go out as one write under one queue: they are two writes of the
     * same row, and a write that landed between them would revert the other.
     */
    fun flush() {
        val task = taskFlow.value ?: return
        val draft = draftState.state.value
        val title = draft.title.value
        val description = draft.description.value
        val writeTitle = title.isNotBlank() && title != task.title
        val writeDescription = description != task.descriptionRichHtml
        if (!writeTitle && !writeDescription) return
        // Both fields are shared fields, so both writes belong to the same target.
        writer.launch(writeTarget(task, TaskDetailIntent.Domain.TitleChanged(title))) {
            if (writeTitle) {
                writeNow(task, TaskDetailIntent.Domain.TitleChanged(title)) { copy(title = title) }
            }
            if (writeDescription) {
                writeNow(task, TaskDetailIntent.Domain.DescriptionChanged(description)) {
                    withDescriptionHtml(description)
                }
            }
        }
    }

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
