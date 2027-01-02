package com.singularity.todo.feature.proposals.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.text.LinkifiedText
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.ProposalItem
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentMapOf
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_cancel
import singularity_todo.shared.generated.resources.action_save
import singularity_todo.shared.generated.resources.proposal_accept_all
import singularity_todo.shared.generated.resources.proposal_accept_label
import singularity_todo.shared.generated.resources.proposal_cannot_be_applied
import singularity_todo.shared.generated.resources.proposal_dismiss
import singularity_todo.shared.generated.resources.proposal_edit_label
import singularity_todo.shared.generated.resources.proposal_outcome_with_reason
import singularity_todo.shared.generated.resources.proposal_reason_placeholder
import singularity_todo.shared.generated.resources.proposal_send
import singularity_todo.shared.generated.resources.proposal_suggestions_title
import singularity_todo.shared.generated.resources.proposal_turn_down_label
import singularity_todo.shared.generated.resources.proposal_value_label

/**
 * The changes waiting for a decision, as a stack of cards.
 *
 * ## Why the card lives here and not in a feature
 *
 * A proposal is not a task's property and not a note's property — it is a change to
 * something, and the same card shows it for either. So the card lives with the
 * proposals, and the task detail and the note editor both show it.
 *
 * ## Why the card asks before it applies
 *
 * The whole point of a proposal is that the change has not happened yet. So the card
 * offers "apply" and "no", and it never applies anything on its own.
 *
 * ## Why the card can change the value
 *
 * A proposal the user cannot change is a proposal the user can only accept or
 * refuse. The model named a value; the model may have named it wrong, and the user
 * is the one who knows what they meant. So a change whose value a person would type
 * carries a field, and what the user types is read by the same reader that read the
 * model's value — and refused with the same reason when it does not read.
 *
 * ## Why the decided changes are still on the card
 *
 * A refusal the user cannot see is a refusal they cannot learn from. The card keeps
 * the changes that were already decided — muted, with the reason — so the user reads
 * what happened to the change they just turned down, and so a proposal that is half
 * decided still tells the whole story.
 *
 * ## Why the card can be closed
 *
 * A card that applies a change writes the very row its editor writes. An editor that
 * is on its way out writes its draft last, and a change applied after that write
 * would put the note back to what the card said — the text the user just wrote would
 * be gone. So the card closes with its editor: [enabled] takes the editor's closing
 * state, and a closed card does nothing.
 */
@Composable
fun ProposalCardsSection(
    proposals: ImmutableList<AiProposal>,
    onConfirm: (ProposalItemId) -> Unit,
    onReject: (ProposalItemId, String?) -> Unit,
    onConfirmAll: (ProposalId) -> Unit,
    onDismiss: (ProposalId) -> Unit,
    onEdit: ((ProposalItemId, String) -> Unit)? = null,
    failures: ImmutableMap<ProposalItemId, String> = persistentMapOf(),
    enabled: Boolean = true,
) {
    proposals.forEach { proposal ->
        ProposalCard(
            proposal = proposal,
            onConfirm = onConfirm,
            onReject = onReject,
            onConfirmAll = { onConfirmAll(proposal.id) },
            onDismiss = { onDismiss(proposal.id) },
            onEdit = onEdit,
            failures = failures,
            enabled = enabled,
        )
    }
}

/** One proposal, with the changes it holds. */
@Composable
fun ProposalCard(
    proposal: AiProposal,
    onConfirm: (ProposalItemId) -> Unit,
    onReject: (ProposalItemId, String?) -> Unit,
    onConfirmAll: () -> Unit,
    onDismiss: () -> Unit,
    onEdit: ((ProposalItemId, String) -> Unit)? = null,
    failures: ImmutableMap<ProposalItemId, String> = persistentMapOf(),
    enabled: Boolean = true,
) {
    var rejectingItemId by mutableStateOf<ProposalItemId?>(null)
    var editingItemId by mutableStateOf<ProposalItemId?>(null)
    // The state lives here, not in the row: the row is only composed while the user is
    // rejecting, so a state created there would be thrown away on the first keystroke.
    val rejectionState = rememberTextFieldState()
    // The same, for the value the user is changing. The key is the item being edited,
    // so editing another item starts from that item's value rather than the last one.
    val editState: TextFieldState =
        key(editingItemId) {
            rememberTextFieldState(initialText = editingItemId?.let { id -> proposal.editableTextOf(id) }.orEmpty())
        }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.4f),
            ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(Res.string.proposal_suggestions_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Row {
                    TextButton(onClick = onConfirmAll, enabled = enabled) {
                        Text(stringResource(Res.string.proposal_accept_all))
                    }
                    TextButton(onClick = onDismiss, enabled = enabled) {
                        Text(stringResource(Res.string.proposal_dismiss))
                    }
                }
            }

            proposal.pendingItems.forEach { item ->
                ProposalItemRow(
                    item = item,
                    isRejecting = rejectingItemId == item.id,
                    rejectionState = rejectionState,
                    isEditing = editingItemId == item.id,
                    editState = editState,
                    canEdit = onEdit != null,
                    enabled = enabled,
                    failure = failures[item.id],
                    onConfirm = { onConfirm(item.id) },
                    onStartReject = { rejectingItemId = item.id },
                    onSendReject = {
                        onReject(item.id, rejectionState.text.toString().takeIf { it.isNotBlank() })
                        rejectingItemId = null
                        rejectionState.clearText()
                    },
                    onCancelReject = {
                        rejectingItemId = null
                        rejectionState.clearText()
                    },
                    onStartEdit = { editingItemId = item.id },
                    onSendEdit = {
                        onEdit?.invoke(item.id, editState.text.toString())
                        editingItemId = null
                    },
                    onCancelEdit = { editingItemId = null },
                )
            }

            proposal.decidedItems.forEach { item ->
                DecidedProposalItemRow(item = item)
            }
        }
    }
}

/**
 * The value of the item being edited — the text the field is filled with.
 *
 * The card asks the kind, not the item: the kind knows whether it carries a value a
 * person would type, and the item only knows which kind it is.
 */
private fun AiProposal.editableTextOf(itemId: ProposalItemId): String =
    items
        .firstOrNull { it.id == itemId }
        ?.kind
        ?.editableProposal()
        ?.text
        .orEmpty()

@Composable
private fun ProposalItemRow(
    item: ProposalItem,
    isRejecting: Boolean,
    rejectionState: TextFieldState,
    isEditing: Boolean,
    editState: TextFieldState,
    canEdit: Boolean,
    enabled: Boolean,
    failure: String?,
    onConfirm: () -> Unit,
    onStartReject: () -> Unit,
    onSendReject: () -> Unit,
    onCancelReject: () -> Unit,
    onStartEdit: () -> Unit,
    onSendEdit: () -> Unit,
    onCancelEdit: () -> Unit,
) {
    val editable = item.kind.editableProposal()
    // The three marks on the row are affordances — a person reads them, a
    // screen reader cannot. So each mark carries a spoken name of its own.
    val acceptLabel = stringResource(Res.string.proposal_accept_label)
    val turnDownLabel = stringResource(Res.string.proposal_turn_down_label)
    val editLabel = stringResource(Res.string.proposal_edit_label)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The summary is prose the model wrote, and prose is where links turn up.
            // The row also holds buttons, so the text is linkified rather than wrapped in
            // a selection group of its own.
            LinkifiedText(
                text = item.humanSummary,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            if (isRejecting) {
                TextButton(onClick = onSendReject, enabled = enabled) { Text(stringResource(Res.string.proposal_send)) }
                TextButton(
                    onClick = onCancelReject,
                    enabled = enabled,
                ) { Text(stringResource(Res.string.action_cancel)) }
            } else if (isEditing) {
                TextButton(onClick = onSendEdit, enabled = enabled) { Text(stringResource(Res.string.action_save)) }
                TextButton(onClick = onCancelEdit, enabled = enabled) { Text(stringResource(Res.string.action_cancel)) }
            } else {
                TextButton(onClick = onConfirm, enabled = enabled) {
                    Text("✓", modifier = Modifier.semantics { contentDescription = acceptLabel })
                }
                TextButton(onClick = onStartReject, enabled = enabled) {
                    Text("✗", modifier = Modifier.semantics { contentDescription = turnDownLabel })
                }
                if (editable != null && canEdit) {
                    TextButton(onClick = onStartEdit, enabled = enabled) {
                        Text("✎", modifier = Modifier.semantics { contentDescription = editLabel })
                    }
                }
            }
        }
        if (isRejecting) {
            ProposalRejectionField(rejectionState)
        }
        if (isEditing) {
            ProposalEditField(editState)
        }
        if (failure != null) {
            LinkifiedText(
                text = failure,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        // The reason the stored value does not read. It is not a failed attempt:
        // the change itself cannot be applied, and the user has to know that
        // before they press "apply" — and be able to turn it down.
        val readFailure = item.readFailure
        if (readFailure != null) {
            LinkifiedText(
                text = stringResource(Res.string.proposal_cannot_be_applied, readFailure),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** The field the row shows while the item is being turned down. */
@Composable
private fun ProposalRejectionField(state: TextFieldState) {
    OutlinedTextField(
        state = state,
        modifier =
            Modifier
                .fillMaxWidth()
                // A field being typed into owns the keyboard: the
                // app-wide shortcuts stand down while the caret is in it.
                .keyboardOwnedByTextEntry(),
        placeholder = { Text(stringResource(Res.string.proposal_reason_placeholder)) },
        lineLimits = TextFieldLineLimits.SingleLine,
    )
}

/** The field the row shows while the item's own value is being edited. */
@Composable
private fun ProposalEditField(state: TextFieldState) {
    OutlinedTextField(
        state = state,
        modifier =
            Modifier
                .fillMaxWidth()
                // A field being typed into owns the keyboard: the
                // app-wide shortcuts stand down while the caret is in it.
                .keyboardOwnedByTextEntry(),
        label = { Text(stringResource(Res.string.proposal_value_label)) },
        lineLimits = TextFieldLineLimits.SingleLine,
    )
}

/**
 * A change that has already been decided.
 *
 * Muted, and with the reason: the reason is what the user wrote, or what the app
 * could not do, and either way it is the answer to "what happened to this?".
 */
@Composable
private fun DecidedProposalItemRow(item: ProposalItem) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        LinkifiedText(
            text = item.humanSummary,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val reason = item.rejectionReason?.takeIf { it.isNotBlank() }
        val outcome = item.outcomeLabel
        LinkifiedText(
            text =
                if (reason == null) {
                    outcome
                } else {
                    stringResource(Res.string.proposal_outcome_with_reason, outcome, reason)
                },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
