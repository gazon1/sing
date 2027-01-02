package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.proposals.domain.logic.ProposalBuilder
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.ProposalItem
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalSource
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import kotlin.time.Clock

/**
 * The shared path of every write tool: the change becomes a proposal, and the
 * proposal waits for the user.
 *
 * ## Why the tools share it
 *
 * Six tools propose the same kind of thing — a change to the user's data that
 * nobody has agreed to yet. Each of them used to write on its own, and each of
 * them used to build its own proposal by hand. A hand-built proposal is a
 * proposal that can forget its summary or its fingerprint, and a proposal
 * without a fingerprint is a proposal the user can turn down and be asked
 * about again. So the building is here, once.
 *
 * @param items The changes the proposal holds. One item per change, so the user
 *   reads "Update title" and "Set priority" and decides about each.
 * @param targetId The thing the change is about. For a creation this is the id
 *   the thing *will* have: it does not exist yet, and the proposal says which
 *   one it will be.
 * @param proposalId The id of the proposal. It is generated when the caller does
 *   not name one; a caller that has to know whether the proposal is in the store
 *   after a write that failed to answer names it itself.
 */
internal suspend fun proposeChange(
    proposals: ProposalRepository,
    userId: UserId,
    clock: Clock,
    items: List<ProposalItem>,
    targetId: String,
    proposalId: ProposalId = ProposalId.generate(),
): Result<AiProposal> =
    runCatchingCancellable {
        val (proposal, _) =
            ProposalBuilder.multiForTarget(
                items = items,
                targetId = targetId,
                userId = userId,
                source = ProposalSource.Agent,
                clock = clock,
                proposalId = proposalId,
            )
        proposals.save(proposal).getOrThrow()
        proposal
    }

/**
 * One proposal item per change, with the summary the user reads and the
 * fingerprint the machinery compares.
 */
internal fun proposalItems(
    kinds: List<ProposalItemKind>,
    targetId: String,
): List<ProposalItem> = kinds.map { ProposalBuilder.item(it, targetId) }
