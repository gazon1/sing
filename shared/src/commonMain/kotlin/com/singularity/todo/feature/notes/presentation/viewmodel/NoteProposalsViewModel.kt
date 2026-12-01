package com.singularity.todo.feature.notes.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviEvent
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.proposals.domain.usecase.ApplyProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.EditProposalItemUseCase
import com.singularity.todo.feature.proposals.presentation.ProposalDecisionStyles
import com.singularity.todo.feature.proposals.presentation.ProposalDecisions
import com.singularity.todo.feature.proposals.presentation.ProposalErrorSink
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The changes waiting for a decision on this note.
 *
 * @property failures Why the last attempt to apply or to change a change failed, by
 *   the change it belongs to. The reason sits next to the change rather than in one
 *   message about a batch: a user who cannot see *which* change failed cannot act on
 *   it.
 */
data class NoteProposalsUiState(
    val proposals: ImmutableList<AiProposal> = persistentListOf(),
    val failures: ImmutableMap<ProposalItemId, String> = persistentMapOf(),
    /**
     * The card is closed: the editor is on its way out.
     *
     * A card that applies a change writes the same note row the editor's closing
     * write writes. The editor's write is the last one, so a change applied after it
     * would put the note back to what the card said — and the text the user just
     * wrote would be gone. The card closes with the editor, the way the title field
     * and the formatting bar close.
     */
    val isFrozen: Boolean = false,
)

/** What the user did about a proposed change. */
sealed interface NoteProposalsIntent : MviIntent {
    /** Apply one change. */
    data class Confirm(val itemId: ProposalItemId) : NoteProposalsIntent

    /** Turn one change down. */
    data class Reject(val itemId: ProposalItemId, val reason: String?) : NoteProposalsIntent

    /** Apply every change of one proposal. */
    data class ConfirmAll(val proposalId: ProposalId) : NoteProposalsIntent

    /** Turn every change of one proposal down. */
    data class Dismiss(val proposalId: ProposalId) : NoteProposalsIntent

    /** Change the value of one change, before it is applied. */
    data class Edit(val itemId: ProposalItemId, val text: String) : NoteProposalsIntent
}

/** What the note editor tells the user, once. */
sealed interface NoteProposalsUiEvent : MviEvent {
    data class ShowError(val message: String) : NoteProposalsUiEvent
}

/**
 * The AI's proposed changes to one note, and the user's answer to them.
 *
 * ## Why this exists
 *
 * The note editor's AI actions do not change the note. They save a proposal — a
 * proposed change, with a summary the user can read — and wait. That was the whole
 * design, and it worked for one half: the proposal was saved.
 *
 * The other half was missing. Nothing watched for those proposals, so the user was
 * asked for a rewrite, the rewrite was written, and nothing appeared. The comment in
 * the editor said "the UI watches proposals"; no UI did. A proposal nobody can reach
 * is a proposal the user can only answer by telling the assistant to stop.
 *
 * So this watches the note's proposals and offers the answer, which is a word about
 * one specific change: yes or no.
 */
class NoteProposalsViewModel(
    private val noteId: NoteId,
    private val proposals: ProposalRepository,
    private val applyProposalItem: ApplyProposalItemUseCase,
    private val editProposalItem: EditProposalItemUseCase,
    private val currentUser: ProfileAwareCurrentUser,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<NoteProposalsUiState, NoteProposalsIntent, NoteProposalsUiEvent>(
        initialState = NoteProposalsUiState(),
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /**
     * The five operations, in one place.
     *
     * The note editor, the review screen and the task detail all answer a
     * proposal, and they answer it the same way — so the operations live in
     * [ProposalDecisions] and this editor brings its own wording, its own
     * failure store and its own error sink.
     */
    private val decisions =
        ProposalDecisions(
            applyProposalItem = applyProposalItem,
            editProposalItem = editProposalItem,
            style = ProposalDecisionStyles.noteEditor,
            errors =
                ProposalErrorSink { label, _, error ->
                    // The ViewModel's own error path: it reports the failure to the crash
                    // reporter and shows it as a one-shot event. The failure is rethrown
                    // into that path because the path is what reports it.
                    emitError(label, NoteProposalsUiEvent::ShowError) { throw error }
                },
            userId = { currentUser.scopedUserId.value },
        )

    /**
     * The writes that are running.
     *
     * The card writes the note row the editor's closing write writes, and the two
     * must not overlap: the editor's write is the last one. This is the count the
     * editor's close waits for — a write that was already running finishes first.
     */
    private val running = MutableStateFlow(0)

    /**
     * Whether the card is closed.
     *
     * A plain flag rather than a state of its own: the card's closing is the
     * editor's closing, and the editor's closing is not something this card decides.
     */
    private val frozen = MutableStateFlow(false)

    /**
     * The reasons, mirrored into the state the editor draws from.
     *
     * The decisions keep the reasons — one store, whatever the surface — and this
     * editor shows them. A reason kept inside the editor's own state alone was
     * lost on every rebuild.
     */
    private val failureWatch =
        vmScope.launch {
            decisions.failures.collect { reasons ->
                updateState { state -> state.copy(failures = reasons.toImmutableMap()) }
            }
        }

    /**
     * The collector of what is waiting.
     *
     * A property initializer rather than a `launch` in an `init` block: the
     * initializer runs after the constructor's fields are assigned, so the collector
     * can never observe a half-built ViewModel.
     */
    private val pendingWatch =
        vmScope.launch {
            proposals
                .watchProposalsForNote(noteId)
                .collect { list ->
                    // The failures are kept: a reason the user has not read yet is still a
                    // reason, and a new list of proposals must not wipe it.
                    updateState { state ->
                        state.copy(proposals = list.filter { it.isWaiting }.toImmutableList())
                    }
                }
        }

    /** The collector stops with the ViewModel. */
    override fun onCleared() {
        pendingWatch.cancel()
        failureWatch.cancel()
        super.onCleared()
    }

    /**
     * The card stops acting: the editor is on its way out.
     *
     * A closed card writes nothing. The editor's closing write is the last write on
     * the note, and a change applied after it would put the note back to what the
     * card said — the text the user just wrote would be gone (#2724 review,
     * round 18).
     *
     * The freeze is one step with the start of a write, so a write cannot slip in
     * between the two: both happen on the thread the intents arrive on.
     */
    fun freeze() {
        if (frozen.value) return
        frozen.value = true
        updateState { state -> state.copy(isFrozen = true) }
    }

    /**
     * The card opens again: the editor's close failed.
     *
     * The card closes with the editor, and a close that failed leaves the editor
     * open — so the card opens with it. A card that stayed closed would make the
     * editor look broken: the user could type and retry the save, but could not
     * answer a proposal any more.
     *
     * The freeze is lifted only while no write is running: the close waited for
     * the running writes before it asked the editor to close, and a write that
     * started after the freeze was refused.
     */
    private fun unfreeze() {
        if (!frozen.value) return
        frozen.value = false
        updateState { state -> state.copy(isFrozen = false) }
    }

    /**
     * What the editor reported, as the card sees it.
     *
     * The editor and the card are two surfaces of one screen, and only the editor
     * knows how its close went. A close that failed leaves the editor open, so the
     * card opens with it — otherwise the user would sit in an editor that cannot
     * answer a proposal any more.
     *
     * Only [NotesUiEvent.CloseFailed] opens the card. A failed *autosave* does
     * not: the close is still running then, and a change applied in that window
     * would race the closing write — the text the user just wrote would be gone
     * (#2724 review, round 18).
     */
    fun onEditorEvent(event: NotesUiEvent) {
        if (event is NotesUiEvent.CloseFailed) unfreeze()
    }

    /**
     * Waits for the writes that were already running.
     *
     * A write that started before the freeze is not thrown away: the user asked for
     * it, and it has already claimed its change. It finishes first, and the editor's
     * closing write lands after it — so the two writes have an order, and the
     * editor's is the last one.
     */
    suspend fun settle() {
        freeze()
        running.first { it == 0 }
    }

    /**
     * Runs one mutation, and counts it while it runs.
     *
     * The count is what [settle] waits for. The check and the count are one step, so
     * a freeze that lands in between cannot be missed: a write either starts before
     * the freeze — and is counted — or it is refused.
     */
    private fun mutate(block: suspend () -> Unit) {
        if (frozen.value) return
        running.update { it + 1 }
        vmScope.launch {
            try {
                block()
            } finally {
                running.update { it - 1 }
            }
        }
    }

    override fun onIntent(intent: NoteProposalsIntent) {
        when (intent) {
            is NoteProposalsIntent.Confirm -> {
                mutate { decisions.applyChange(intent.itemId) }
            }

            is NoteProposalsIntent.Reject -> {
                mutate { decisions.turnDownChange(intent.itemId, intent.reason) }
            }

            is NoteProposalsIntent.ConfirmAll -> {
                mutate { decisions.applyAll(intent.proposalId) }
            }

            is NoteProposalsIntent.Dismiss -> {
                // The waiting changes are read when the intent arrives, the way they
                // always were: the note editor already holds them.
                val waiting =
                    stateFlow.value.proposals
                        .firstOrNull { it.id == intent.proposalId }
                        ?.pendingItems
                        .orEmpty()
                mutate { decisions.dismiss { waiting } }
            }

            is NoteProposalsIntent.Edit -> {
                mutate { decisions.changeValue(intent.itemId, intent.text) }
            }
        }
    }
}
