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
 * write to the repository is debounced. The draft is what the screen renders; the
 * repository holds the copy that survives it.
 *
 * ## One write path, two triggers
 *
 * The debounced edit and the explicit flush write through the same path, and the path
 * keeps one record of the write it started. A flush that meets a running write waits
 * for that write instead of writing the same draft a second time, and a debounce that
 * wakes up after a flush finds the draft already written and writes nothing. The record
 * is what makes "one write, one signal" true of the whole pipeline and not only of a
 * flush.
 *
 * ## A refused write is not tried again behind the user's back
 *
 * The debounce writes what changed, and a value it already tried is not tried again: the
 * user was told the write failed, and a second attempt would only tell them twice. An
 * explicit flush is different — the person asked, or the disposal is the last chance the
 * edit has, so it tries again.
 *
 * "The same value" means the same *edit*, not the same text: a person who types the same
 * words again after a refusal has made a new edit, and the new edit is written. The count
 * of edits tells the two apart.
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
 * ## What a write carries
 *
 * A write carries the fields the person changed and that the row does not hold yet. The
 * draft's baseline — the value the repository last accepted — says what the person
 * changed; the row says what is already stored. A field that differs from the row alone
 * may be a rewrite from another screen, and the person's edit of another field must not
 * undo it.
 */
class TaskDraftSlot(
    private val core: TaskCoreDeps,
    private val context: TaskContextDeps,
    /**
     * The screen's own scope.
     *
     * Only the debounce *timers* live here: a timer belongs to the screen — it is
     * cancelled with it — while the write the timer starts does not, because the write
     * belongs to the [writer].
     */
    private val scope: CoroutineScope,
    /**
     * The writer that owns the writes of this draft.
     *
     * Every write of the draft rides the writer's scope — the one the debounce starts
     * as well as the one a navigation asks for. A write that belonged to the screen
     * would be cancelled by the very disposal that asks for it (#3292), and the
     * disposal is one of the callers of the write.
     *
     * The writer also orders the writes: a write that is delayed must not land after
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
     * The one record of this draft's persistence: the write that was started last.
     *
     * Both callers of a write — the debounce that follows a keystroke and the flush
     * that a navigation or a disposal asks for — go through it, so there is one
     * answer to "what is being written right now" and one outcome per write. A write
     * that is already running is taken over rather than repeated: the flush waits for
     * it, and the debounce that wakes up afterwards writes nothing.
     *
     * The record is touched on the screen's own thread — the debounce runs there and
     * the flush is asked for there — while the write itself runs on the writer's scope.
     */
    private var activeWrite: WriteRecord? = null

    /**
     * How many edits the person has made.
     *
     * It tells two writes of the same text apart: the one that was tried and refused, and
     * the one that follows a *new* edit of the same text. Without it, a person who types
     * the same words again after a refusal would be taken for the person who already tried
     * them, and the new edit would be lost.
     */
    private var editGeneration: Long = 0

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
                        writeCurrentDraft()
                    }
            }
        }

        scope.launch {
            descriptionEdits.collect {
                descriptionDebounceJob?.cancel()
                descriptionDebounceJob =
                    scope.launch {
                        delay(debounceMs)
                        writeCurrentDraft()
                    }
            }
        }
    }

    /**
     * Writes the draft as it is now.
     *
     * The debounce calls it when the person pauses, and it writes the whole draft —
     * the title and the description together — so that the write that follows an edit
     * is the same write the flush would make. The write rides the writer's scope, so
     * it outlives the screen that asked for it.
     *
     * The debounce does not try a refused value again: the user was told the write
     * failed, and a second attempt would only tell them twice. Only an explicit flush
     * tries again.
     *
     * A title that is only the stored title with its end cut off is not written — see
     * [isTrimmedTitle]. The person who erases the title to type a new one passes
     * through every shortened title on the way, and none of them is a name they chose.
     */
    private fun writeCurrentDraft() {
        val values = currentDraftValues()
        if (isTrimmedTitle(values.title)) return
        writeOf(values, editGeneration, mayRetry = false)
    }

    /**
     * Whether [candidate] is the stored title with characters cut off its end.
     *
     * The person who empties the title to type a new one deletes it character by
     * character, and every step of the way is a shorter title than the one they
     * started with. A write of one of those steps stores a name nobody chose: the task
     * would be called "R" because the person deleted "enameMe" on the way to
     * something else — and the blank title that ends the run is refused, so the task
     * keeps the mangled name instead of the one it had.
     *
     * The stored title is the yardstick, not the length: a title the person wrote from
     * scratch that happens to be shorter is a new name and is written like any other.
     * Only the *end* being cut off tells a trimming from a name.
     */
    private fun isTrimmedTitle(candidate: String): Boolean {
        val stored = taskFlow.value?.title ?: return false
        return candidate.isNotEmpty() &&
            candidate.length < stored.length &&
            stored.startsWith(candidate)
    }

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
     * debounce that woke up afterwards would write the same text a second time. A write
     * that is already running is taken over as well — the flush waits for it instead of
     * writing the same draft twice.
     *
     * A write that was refused is tried again here: the person asked, or the disposal
     * is the last chance the edit has.
     */
    fun flush(): Deferred<Result<Unit>> {
        cancelPendingDebounces()
        return writeOf(currentDraftValues(), editGeneration, mayRetry = true) ?: completedSuccess()
    }

    /**
     * The write of these values: the one that is already running, or a new one.
     *
     * The record decides which of the two it is. A write of these values that is still
     * on its way is the same write, not a second one, and a write that landed carries
     * the draft already. A write that was refused does not — and who is asking decides
     * what happens then: an explicit flush tries again, because the disposal is the
     * last chance the edit has, while the debounce does not, because the user has
     * already been told.
     */
    private fun writeOf(
        values: DraftValues,
        generation: Long,
        mayRetry: Boolean,
    ): Deferred<Result<Unit>>? =
        when (val decision = pendingWriteOf(values, generation)) {
            is WriteDecision.Running -> decision.write
            WriteDecision.Landed -> completedSuccess()
            WriteDecision.Refused -> if (mayRetry) startWrite(values, generation) else null
            WriteDecision.None -> startWrite(values, generation)
        }

    /**
     * The values the draft holds right now.
     *
     * The values are what makes two writes the same write: the one the navigation asked
     * for and the one the disposal asked for carry the same text.
     */
    private fun currentDraftValues(): DraftValues {
        val draft = draftState.state.value
        return DraftValues(title = draft.title.value, description = draft.description.value)
    }

    /**
     * What the record of the last write says about these values.
     *
     * The four cases are the four answers to "what does the write of these values look
     * like right now", and each of them leads somewhere different: the running write is
     * waited for, the landed one is the answer, the refused one is tried again by an
     * explicit flush and left alone by the debounce, and the absent one is written.
     *
     * The generation is part of the question: a write of the same text that follows a
     * *new* edit is not the write that was refused — the person typed the words again,
     * and that edit has to be written.
     */
    private fun pendingWriteOf(
        values: DraftValues,
        generation: Long,
    ): WriteDecision {
        val previous = activeWrite
        return when {
            previous == null -> WriteDecision.None
            previous.values != values || previous.generation != generation -> WriteDecision.None
            !previous.write.isCompleted -> WriteDecision.Running(previous.write)
            previous.landed.value -> WriteDecision.Landed
            else -> WriteDecision.Refused
        }
    }

    /**
     * Starts the write of these values, if they differ from the stored ones.
     *
     * One write carries both fields: they are two fields of the same row, and two
     * writes of the same row would let the one that lands last revert the other.
     * One write is one signal — the user is told once that the edit landed, and a
     * failure is reported once.
     */
    private fun startWrite(
        values: DraftValues,
        generation: Long,
    ): Deferred<Result<Unit>>? {
        val task = taskFlow.value ?: return null
        val draft = draftState.state.value
        val title = values.title
        val description = values.description
        // A field is written when the person changed it and the row does not hold it
        // yet. The baseline says what the person changed; the row says what is
        // already stored. A field that differs from the row alone is a rewrite from
        // somewhere else, and the person's edit of another field must not undo it.
        val writeTitle = title.isNotBlank() && title != task.title && title != draft.originalTitle
        val writeDescription =
            description != task.descriptionRichHtml && description != draft.originalDescription
        if (!writeTitle && !writeDescription) return null

        val landed = MutableStateFlow(false)
        val write =
            writer.async(writeTarget(task)) {
                val result =
                    writeNow(task) { updated ->
                        var next = updated
                        if (writeTitle) next = next.copy(title = title)
                        if (writeDescription) next = next.withDescriptionHtml(description)
                        next
                    }
                landed.value = result.isSuccess
                result
            }
        activeWrite =
            WriteRecord(
                values = values,
                generation = generation,
                write = write,
                landed = landed,
            )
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

    /**
     * The queue a write of this draft belongs to.
     *
     * The title and the description describe the *work*, so in a series they belong to
     * every member: a series whose three rows carry three titles says three different
     * things about the same job, and no rule says which is right. A series write and an
     * occurrence write are different rows, so they queue separately: a write of another
     * task must not wait for this one, and this one must not wait for another task.
     */
    private fun writeTarget(task: Task): String {
        val seriesId = task.seriesId
        return if (seriesId != null) {
            "series:$seriesId"
        } else {
            "task:" + task.id
        }
    }

    /**
     * The write itself, under the writer's queue for its target.
     *
     * Two writes of the same row must not race: both of them read the row and write
     * it back, so the one that lands last reverts the other's change.
     */
    private suspend fun writeNow(
        task: Task,
        transform: (Task) -> Task,
    ): Result<Unit> {
        val seriesId = task.seriesId
        val result: Result<Unit> =
            if (seriesId != null) {
                core.updateSeries
                    .updateTaskOrSeries(task.id, spreadToSeries = true) { updated -> transform(updated) }
                    .map { }
            } else {
                core.updateTask(task.id) { updated -> transform(updated) }.map { }
            }
        result
            .onFailure { failure -> reportWriteFailure(failure) }
            .onSuccess { reportSaved() }
        return result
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

    /** A write that had nothing to write. */
    private fun completedSuccess(): Deferred<Result<Unit>> = CompletableDeferred(Result.success(Unit))

    override fun onIntent(intent: TaskDraftIntent) {
        when (intent) {
            is TaskDetailIntent.Domain.TitleChanged -> {
                editGeneration++
                draftState.setTitle(intent.title)
                titleEdits.tryEmit(intent)
            }

            is TaskDetailIntent.Domain.DescriptionChanged -> {
                editGeneration++
                draftState.setDescription(intent.description)
                descriptionEdits.tryEmit(intent)
            }
        }
    }

    /**
     * The values one write carries.
     *
     * The values alone do not tell a write from another one: the write also carries
     * the edit it was made for (see [WriteRecord.generation]). Two writes of the same
     * values *for the same edit* are the same write: the one the navigation asked for
     * and the one the disposal asked for. The same values for a *new* edit are a new
     * write, and that write is made.
     */
    private data class DraftValues(val title: String, val description: String)

    /**
     * One write: the values it carried, the edit it carried them for, the write, and
     * whether it landed.
     *
     * The edit is the count of the edits the person had made when the write was
     * started. It tells a write that was refused from the write that follows a *new*
     * edit of the same text: the second one is not a retry of the first one, and the
     * edit it carries has to be written.
     *
     * [landed] is a flow rather than a flag because the write runs on the writer's
     * scope and the flush is asked for on the screen's — two different threads, and
     * the answer has to be visible across them.
     */
    private class WriteRecord(
        val values: DraftValues,
        val generation: Long,
        val write: Deferred<Result<Unit>>,
        val landed: StateFlow<Boolean>,
    )

    /**
     * What the record of the last write says about the values of a new ask.
     *
     * The four answers lead somewhere different, and each of the callers of a write
     * needs its own: the running write is waited for, the landed one is the answer,
     * the refused one is tried again by an explicit flush and left alone by the
     * debounce, and the absent one is written.
     */
    private sealed interface WriteDecision {
        /** The write of these values is on its way. */
        class Running(val write: Deferred<Result<Unit>>) : WriteDecision

        /** The write of these values landed. */
        data object Landed : WriteDecision

        /** The write of these values was refused. */
        data object Refused : WriteDecision

        /** There is no write of these values. */
        data object None : WriteDecision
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
