package com.singularity.todo.feature.projects.presentation.viewmodel

import com.singularity.todo.core.coroutines.LatestWrite
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.ui.debounce.Debouncer
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * The persistence of a project's draft: the debounced edit, the explicit flush
 * and the disposal write of the name and the description.
 *
 * ## Why it is not the ViewModel
 *
 * The draft's write path is three mechanisms and one decision — the debounce, the
 * awaited flush, the disposal write — and it is the part of the ViewModel that has
 * to outlive it. Keeping it in the ViewModel made the class long enough to need a
 * `LargeClass` suppression, and the suppression hid the fact that two unrelated
 * things lived in one class: what the screen shows, and how the draft is written.
 *
 * The boundaries stay where they were. The bridge owns the field's push, the write
 * coordinator owns the order of the writes, the draft state owns the text. This
 * class is the feature-specific draft logic in between — it does not generalize the
 * others and does not become a framework for them.
 *
 * ## What it owns
 *
 * - the debounced write of a silent inline edit,
 * - the awaited flush the navigation asks for,
 * - the disposal write the screen cannot wait for,
 * - the record of the write that is running, so one flush is one write.
 *
 * @param draftState the draft the writes carry. The text is owned there; this
 *   class writes it.
 * @param onWritten called after a write landed. The ViewModel keeps the
 *   "saved X ago" timestamp, so the timestamp stays where the screen reads it.
 * @param onFailure called with the message a refused write is shown with. The
 *   screen is still there when the write fails, so the failure is told to the
 *   user; the crash reporter gets it as well, because the disposal write fails
 *   after the screen is gone.
 */
internal class ProjectDetailDraftPersistence(
    private val projectId: ProjectId,
    private val projectRepo: ProjectsRepository,
    private val draftState: ProjectDetailDraftState,
    private val writeCoordinator: ProjectWriteCoordinator,
    private val clock: Clock,
    private val crashReporter: CrashReportingPort,
    private val scope: CoroutineScope,
    private val onWritten: () -> Unit,
    private val onFailure: suspend (String) -> Unit,
) {
    /** Debouncer for silent inline edits (name, description). */
    private val debouncer = Debouncer(scope, 300.milliseconds)

    /** The pending debounced write for the draft, cancelled by a flush. */
    private var draftDebounceJob: Job? = null

    /**
     * The draft write that was started last, if any.
     *
     * It is how a flush knows that the draft is already on its way to the repository:
     * one flush is one write, and a write that is already running carries the draft as
     * of the moment it took the lock — so the flush waits for it instead of writing the
     * same draft a second time.
     *
     * The record is the shared one ([LatestWrite]): the task detail's draft keeps a
     * record of the same kind, so both screens answer "what is being written right
     * now" the same way.
     */
    private var draftWrite: LatestWrite<DraftValues>? = null

    /** At most one dispose follow-up waiting for an in-flight write. */
    private var disposeFollowUpScheduled: Boolean = false

    init {
        startDebounceJobs()
    }

    /**
     * (Re)starts the silent debounce collector for the draft.
     *
     * The collector lives as long as the ViewModel, not as long as a screen composition:
     * an explicit flush cancels the pending work and writes the draft straight through, and
     * this restarts the collector so later edits debounce again instead of being lost.
     *
     * One collector for both fields: the name and the description are one row, and the
     * write that carries them is the same write the flush makes.
     *
     * The collected value carries the count of the edits as well as the text. The
     * collector drops a value it has already seen, and the same text typed again is
     * a new edit: without the count, the new edit would be folded into the one that
     * was already written, and it would be lost.
     */
    private fun startDebounceJobs() {
        draftDebounceJob?.cancel()
        draftDebounceJob =
            debouncer.debounce(draftState.state.map { draftValues(it) }) {
                onDraftEdited()
            }
    }

    /**
     * Writes the draft after a silent edit.
     *
     * The write is the same one the flush makes — the draft is written by one mechanism,
     * so the debounced edit and the explicit save have the same guarantee — and the
     * failure is told to the user, because the screen is still there to be told.
     *
     * A draft that was already tried is not tried again. The flush takes the pending
     * debounced work over and restarts the collector afterwards, so without this the
     * collector would fire on the draft the flush had just written and write it a
     * second time. One flush is one write — and the flush is one write even when the
     * debounce that follows it wakes up.
     *
     * A write that was *refused* is not tried again either: the user was told, and a
     * retry behind their back would only tell them twice. The retry is theirs to
     * trigger — another edit, or the save button.
     *
     * "The same draft" means the same *edit*, not the same text. The draft counts the
     * edits the person made, and the count travels with the values: words typed again
     * after a refusal are a new edit, and that edit is written.
     */
    private fun onDraftEdited() {
        val values = draftValues(draftState.current)
        val last = draftWrite
        if (last != null && last.write.isCompleted && !last.write.isCancelled) {
            if (last.values == values) return
        }
        // The write belongs to the writer, not to this ViewModel: the disposal that asks
        // for the flush is the same disposal that clears the ViewModel, and a write on the
        // ViewModel's scope would be cancelled by its own ask.
        val write = startWrite(values)
        scope.launch {
            val written = write.await()
            if (written.isFailure) {
                onFailure(written.failureMessage())
            }
        }
    }

    /**
     * Starts the write of [values] and remembers it as the last write of the draft.
     *
     * The record is the shared one ([LatestWrite]): it holds the values the write was
     * asked for and the edit it was made for, so a later ask can tell whether it asks
     * for the same write or for a new one.
     */
    private fun startWrite(values: DraftValues): Deferred<Result<Unit>> {
        val write = writeCoordinator.start(projectId) { writeCurrentDraft() }
        draftWrite = LatestWrite(values = values, edit = values.edits, write = write)
        return write
    }

    /**
     * Writes the draft as it is right now.
     *
     * The caller must already hold this project's [writeCoordinator] queue position.
     * Reserving the queue again from inside a reserved write deadlocks: the inner
     * reservation waits for the outer write to release the queue, and the outer write
     * waits for the inner reservation. Every public entry point that reaches this
     * method goes through [writeCoordinator.start]/[launch] exactly once.
     *
     * The write is a narrow update of the two fields the draft owns. A full row rewrite
     * would carry every other field with it and write them back as the draft read them —
     * a close, a colour, or a parent change that landed in the meantime would be lost.
     * The narrow update leaves every field the draft does not own exactly as it is.
     */
    private suspend fun writeCurrentDraft(): Result<Unit> {
        val draft = draftState.current
        val values = draftValues(draft)
        if (!draft.isDirty) {
            return Result.success(Unit)
        }
        val result =
            projectRepo.updateNameAndDescription(
                id = projectId,
                name = values.name,
                description = values.description,
                updatedAt = clock.now().toEpochMilliseconds(),
            )
        if (result.isSuccess) onWritten()
        result.onFailure { failure -> reportDraftWriteFailure(failure) }
        return result
    }

    /**
     * The values a write of the draft carries.
     *
     * The description is written as the draft holds it: an empty description is an empty
     * description, and the draft owns the field. The narrow update writes only these two
     * fields, so it cannot accidentally put an old colour or a cleared close back.
     */
    private fun draftValues(draft: ProjectDetailDraft): DraftValues =
        DraftValues(
            name = draft.name.value,
            description = draft.description.value,
            edits = draft.edits,
        )

    /**
     * Writes the pending draft and suspends until the write has landed.
     *
     * The screen awaits this before it navigates back: the write outlives the screen, but
     * a navigation that does not wait for it leaves the user with an edit that may or may
     * not have been saved. Awaiting it makes the outcome known — the caller gets the
     * result and can stay on the screen when the write failed.
     *
     * The write that is already running is waited for rather than repeated: one flush is
     * one write. A write that carried the draft as of an earlier moment is written again
     * — the loop — so an edit that landed while the write was running is not lost.
     *
     * @return the outcome of the write: success when the draft is persisted, failure when
     *   the repository refused it.
     */
    suspend fun flushDraft(): Result<Unit> {
        // The flush takes the pending debounced write over: the draft is written here,
        // and a debounce that fires afterwards would write the same draft again.
        draftDebounceJob?.cancel()
        draftDebounceJob = null
        try {
            var outcome: Result<Unit>? = null
            while (outcome == null) {
                outcome = flushStep()
            }
            return outcome
        } finally {
            // Later edits debounce again rather than being lost when the flush took the
            // pending work over.
            startDebounceJobs()
        }
    }

    /**
     * One turn of the flush.
     *
     * @return the outcome of the flush, or `null` when the draft has to be written again —
     *   an edit landed while the write was running, so the write does not carry it.
     */
    private suspend fun flushStep(): Result<Unit>? {
        val draft = draftState.current
        val values = draftValues(draft)
        val running = draftWrite
        return when {
            !draft.isDirty -> {
                Result.success(Unit)
            }

            running != null && !running.write.isCompleted -> {
                // A write is running. It carries the draft as of the moment it took the
                // lock, so it is waited for rather than repeated.
                val written = running.write.await()
                when {
                    written.isFailure -> written

                    draftValues(draftState.current) == running.values -> written

                    // An edit landed while the write was running: it is not in the write,
                    // so the draft is written again.
                    else -> writeNewDraft()
                }
            }

            running != null && running.write.isCompleted && !running.write.isCancelled -> {
                // A write already landed. It carries the draft only if it carried
                // *these* values — an edit since then is not in it. A write that was
                // refused is not a landing: the user asked to save, so the save is
                // tried again.
                val landed = running.write.getCompleted()
                if (landed.isSuccess && running.values == values) {
                    landed
                } else {
                    writeNewDraft()
                }
            }

            else -> {
                writeNewDraft()
            }
        }
    }

    /**
     * Writes the draft once and waits for the write to land.
     *
     * The failure of *this* write is reported here: the user is still on the screen, and
     * the failure is the reason they stay there. A write that the debounce started has
     * already reported its own failure.
     *
     * @return the outcome of the write, or `null` when it landed but did not carry the
     *   draft as it is now, so the draft has to be written again.
     */
    private suspend fun writeNewDraft(): Result<Unit>? {
        val values = draftValues(draftState.current)
        val write = startWrite(values)
        val written = write.await()
        if (written.isFailure) {
            onFailure(written.failureMessage())
            return written
        }
        // The write that landed is *this* write, and it carries the values it was
        // started with. The record of the last write is a mutable field: a newer
        // write may have replaced it while this one was running, and comparing the
        // draft against it would report a success for a write that is still in
        // flight.
        return if (draftValues(draftState.current) == values) written else null
    }

    /**
     * Starts the draft write without waiting for it.
     *
     * The disposal cannot wait: it is not a suspending context, and the screen it tears
     * down is the thing that asked for the write. The write belongs to the writer, so it
     * lands whether or not the screen is still there.
     *
     * A draft that the awaited flush already wrote is not written again: the flush and
     * the disposal are one ask, not two. A draft whose write was *refused* is written
     * again: the disposal is the last chance the edit has.
     *
     * The disposal path is one branch per state of the draft write — in flight,
     * finished, refused. Splitting it would spread one decision over three functions
     * and hide the order the branches run in.
     */
    @Suppress("CyclomaticComplexMethod", "ComplexCondition")
    fun flushDraftOnDispose() {
        val draft = draftState.current
        if (!draft.isDirty) return
        val values = draftValues(draft)
        val last = draftWrite
        if (last != null && last.write.isCompleted && !last.write.isCancelled) {
            if (last.write.getCompleted().isSuccess && last.values == values) return
        }
        if (last != null && !last.write.isCompleted) {
            // A write is already in flight. Keep at most one follow-up that waits for
            // it and writes only if a newer revision is still dirty afterwards.
            if (disposeFollowUpScheduled) return
            disposeFollowUpScheduled = true
            val writerScope = this
            writeCoordinator.launch(projectId) {
                try {
                    last.write.await()
                    var latest = writerScope.draftWrite
                    if (latest != null && latest !== last && !latest.write.isCompleted) {
                        latest.write.await()
                        latest = writerScope.draftWrite
                    }
                    val current = writerScope.draftState.current
                    if (!current.isDirty) return@launch
                    val currentValues = writerScope.draftValues(current)
                    if (
                        latest != null &&
                        latest.write.isCompleted &&
                        !latest.write.isCancelled &&
                        latest.write.getCompleted().let { it.isSuccess && latest.values == currentValues }
                    ) {
                        return@launch
                    }
                    // Already inside this project's reserved queue position: run the
                    // write directly. Starting another queued write here would wait for
                    // this queue position to release - deadlock.
                    val written = writerScope.writeCurrentDraft()
                    writerScope.draftWrite =
                        LatestWrite(
                            values = currentValues,
                            edit = currentValues.edits,
                            write = CompletableDeferred<Result<Unit>>().apply { complete(written) },
                        )
                } finally {
                    writerScope.disposeFollowUpScheduled = false
                }
            }
            return
        }
        draftDebounceJob?.cancel()
        draftDebounceJob = null
        startWrite(values)
    }

    /**
     * Reports a draft write that failed.
     *
     * The write outlives the screen that asked for it, so by the time it fails the user
     * may be gone and there is nobody left to tell. The report is the only trace that the
     * edit was lost, and an edit that is lost silently is the defect this whole path
     * exists to prevent.
     */
    private fun reportDraftWriteFailure(failure: Throwable) {
        crashReporter.report(failure, DRAFT_WRITE_FAILURE_ISSUE_KEY)
    }

    /**
     * The message a failed draft write is shown with.
     */
    private fun Result<Unit>.failureMessage(): String =
        exceptionOrNull()?.toMessage("Update project failed") ?: "Update project failed"

    private companion object {
        /**
         * The issue key a failed draft write is grouped under.
         *
         * Machine-shaped, like every key that goes off-device: a fixed literal, never
         * derived from the failure's message or type. The write it names is the one the
         * draft makes — the last edit of a project that was left behind.
         */
        const val DRAFT_WRITE_FAILURE_ISSUE_KEY: String = "project.draft_write_failed"
    }
}

/**
 * The values one write of the draft carries.
 *
 * Two values are the same write when their text and their count of the edits agree.
 * The count is part of the identity: the same text typed again is a new edit, and a
 * new edit is a new write — the write that was refused is not retried behind the
 * person's back, while the edit that followed it is written.
 *
 * The values are the ones the write was *asked* for; the write itself writes the draft
 * as it stands when it runs. See [LatestWrite] for what the record keeps.
 *
 * @property name the name to write.
 * @property description the description to write. The narrow update owns this field, so
 *   the value is written as the draft holds it.
 * @property edits how many edits the person had made when the values were taken.
 */
private data class DraftValues(val name: String, val description: String, val edits: Long)
