package com.singularity.todo.feature.attachments

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentRepository
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * The state of the attachments sheet: the attachments of the task.
 *
 * One state, one surface. The list used to live in a flow of its own beside a
 * state that said nothing — `Idle` — so a screen could read two answers and only
 * one of them was the truth. The state is the list now, and the state is derived
 * from the repository by a transform with no side effect in it: the same
 * attachments always produce the same state.
 */
sealed interface AttachmentsUiState {
    /** The attachments of the task, as the repository holds them. */
    val attachments: List<Attachment>

    /** The task's attachments. */
    data class Content(override val attachments: List<Attachment>) : AttachmentsUiState
}

sealed interface AttachmentsIntent : MviIntent {
    data class AddUrl(val taskId: TaskId, val url: String, val title: String?) : AttachmentsIntent

    data class SaveFile(val taskId: TaskId, val sourcePath: String, val mimeType: String?) : AttachmentsIntent

    data class Delete(val attachmentId: AttachmentId) : AttachmentsIntent

    data class RestoreAttachment(val attachmentId: AttachmentId) : AttachmentsIntent
}

/**
 * Attachments sheet ViewModel (per task).
 *
 * Owns: attachment list for the given task.
 * Triggers: add file attachment, add URL attachment, delete attachment.
 * One-shot events: [AttachmentsUiEvent.ShowError].
 *
 * @see AttachmentsUiState
 * @see AttachmentsIntent
 * @see AttachmentsUiEvent
 */
class AttachmentsViewModel(
    private val repository: AttachmentRepository,
    val taskId: TaskId,
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    private val scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<AttachmentsUiState, AttachmentsIntent, AttachmentsUiEvent>(
        initialState = AttachmentsUiState.Content(emptyList()),
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    private companion object {
        /**
         * The observation of the attachments stopped.
         *
         * A fixed label: the key leaves the device, and the file names in it are
         * the user's.
         */
        const val OBSERVE_FAILED = "attachments.observe_failed"
    }

    init {
        // The list is read through, not held: the repository is the truth about
        // what the task has attached, and the state is what that truth looks
        // like at this moment.
        //
        // `vmScope` is the base class's own alias for the scope this ViewModel
        // was given — the same object the constructor parameter names.
        vmScope.launch {
            repository
                .watchByTask(taskId)
                .catch { failure ->
                    // The collection stopped: a defect, not a user-actionable
                    // error. The failure crossed a channel hop, and a channel
                    // carries a *copy* of the throwable — the original is its
                    // cause, so the copy is unwrapped before it is reported.
                    crashReporter.report(failure.cause ?: failure, OBSERVE_FAILED)
                }.collect { attachments ->
                    // The transform has no side effect in it, so it may run
                    // again without changing anything.
                    updateState { AttachmentsUiState.Content(attachments) }
                }
        }
    }

    override fun onIntent(intent: AttachmentsIntent) {
        when (intent) {
            is AttachmentsIntent.AddUrl -> addUrl(intent)
            is AttachmentsIntent.SaveFile -> saveFile(intent)
            is AttachmentsIntent.Delete -> delete(intent)
            is AttachmentsIntent.RestoreAttachment -> restore(intent.attachmentId)
        }
    }

    private fun addUrl(intent: AttachmentsIntent.AddUrl) {
        emitError("Failed to add link", AttachmentsUiEvent::ShowError) {
            repository.addUrlAttachment(intent.taskId, intent.url, intent.title)
        }
    }

    private fun saveFile(intent: AttachmentsIntent.SaveFile) {
        emitError("Failed to save file", AttachmentsUiEvent::ShowError) {
            repository.saveFileAttachment(intent.taskId, intent.sourcePath, intent.mimeType)
        }
    }

    private fun delete(intent: AttachmentsIntent.Delete) {
        vmScope.launch {
            repository.delete(intent.attachmentId).fold(
                onSuccess = {
                    tryEmit(AttachmentsUiEvent.UndoDelete(intent.attachmentId))
                },
                onFailure = {
                    tryEmit(AttachmentsUiEvent.ShowError("Delete failed"))
                },
            )
        }
    }

    private fun restore(attachmentId: AttachmentId) {
        emitError("Restore failed", AttachmentsUiEvent::ShowError) {
            repository.restore(attachmentId)
        }
    }
}
