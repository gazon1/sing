package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.tasks.domain.state.FirstRun
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.components.detail.FirstRunSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailProposalSection
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap

// ─── The offers ──────────────────────────────────────────────────────────────

/**
 * The slot the offers are drawn in: the first-run banner and the pending AI
 * proposals.
 *
 * Their own owner, because they are not the editor's business: the editor
 * draws the fields of a task, and an offer is something the screen makes to
 * the person who opened it. The screen builds the slot and the editor draws
 * it where it sits — above the attribute rows, for every task.
 *
 * Null when there is no offer — the editor draws the slot's group gap whenever
 * the lambda is not null, so an empty slot is a gap between the description and
 * the first attribute row on every task with nothing to offer.
 */
@Composable
internal fun taskDetailOffersSlot(
    firstRun: FirstRun,
    proposals: ImmutableList<AiProposal>,
    proposalFailures: ImmutableMap<ProposalItemId, String>,
    coordinator: TaskDetailCoordinator,
    onAskAi: () -> Unit,
): (@Composable () -> Unit)? =
    if (firstRun is FirstRun.Offer || proposals.isNotEmpty()) {
        {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (firstRun is FirstRun.Offer) {
                    FirstRunSection(
                        // Only Ask AI has a handler to give it. The
                        // other two chips are not rendered — see
                        // FirstRunSection's KDoc.
                        onAskAi = onAskAi,
                    )
                }
                if (proposals.isNotEmpty()) {
                    TaskDetailProposalSection(
                        proposals = proposals,
                        failures = proposalFailures,
                        onConfirm = { itemId ->
                            coordinator.onIntent(
                                TaskDetailIntent.Domain.ConfirmProposalItem(itemId),
                            )
                        },
                        onReject = { itemId, reason ->
                            coordinator.onIntent(
                                TaskDetailIntent.Domain.RejectProposalItem(
                                    itemId,
                                    reason,
                                ),
                            )
                        },
                        onConfirmAll = { proposalId ->
                            coordinator.onIntent(
                                TaskDetailIntent.Domain.ConfirmAllProposalItems(
                                    proposalId,
                                ),
                            )
                        },
                        onDismiss = { proposalId ->
                            coordinator.onIntent(
                                TaskDetailIntent.Domain.DismissProposal(proposalId),
                            )
                        },
                        onEdit = { itemId, text ->
                            coordinator.onIntent(
                                TaskDetailIntent.Domain.EditProposalItem(itemId, text),
                            )
                        },
                    )
                }
            }
        }
    } else {
        null
    }
