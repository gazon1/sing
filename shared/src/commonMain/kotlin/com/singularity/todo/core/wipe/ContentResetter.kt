package com.singularity.todo.core.wipe

import com.singularity.todo.core.ids.UserId

/**
 * Port for emptying the active profile's content.
 *
 * ## Why this is a port
 *
 * The reset is reached from a debug deep link, but the behaviour it has is
 * production behaviour: the E2E suite depends on it, and so does any future
 * "start this profile from scratch" action. A debug entry point is not a place
 * to keep a list of twenty-three tables, so the list lives in the application
 * layer, next to the code that empties them, and the entry point only says
 * *reset*.
 *
 * What stays here is the contract and nothing else: a neutral port that names
 * no feature and no table. The participant list is the application's, because
 * the participants are the application's features.
 *
 * ## The contract
 *
 * - **It deletes the profile's rows, not the live rows.** Archived, trashed and
 *   soft-deleted rows go too. A sweep is defined by the query that feeds it, and
 *   the query that lists "the tasks" is not the query that lists "the tasks that
 *   exist" — a bulk delete has no such filter.
 * - **It is scoped to the active profile.** A table that no profile owns is not
 *   deleted by this reset; see the inventory for the ones and the reasons.
 * - **It leaves the profile itself alone**, together with the sync engine's own
 *   bookkeeping, the remote config cache and the LLM usage log. Those are not
 *   content, and the reasons are in `docs/architecture/wipe-inventory.md`.
 * - **It fails loudly.** A reset that stops half way leaves the next run looking
 *   at rows it should not see, so a partial reset is worse than a failure.
 */
interface ContentResetter {
    /**
     * Empties the active profile's content.
     *
     * @param afterCommit the registrar of the transaction that is open around this
     *   call, or null when no transaction is open. The reset has work that may only
     *   happen after the commit — the deletion of the files the rows pointed at —
     *   and a file is not a row: a rollback brings the row back and cannot bring the
     *   file back. When the caller owns the transaction, it owns the registrar, and
     *   the reset registers its work with it. When nobody owns one, the reset opens a
     *   transaction of its own and registers the work with that one.
     *
     * @return the tables the reset reached.
     * @throws Exception when a table could not be emptied. The reset does not
     *   continue past the first failure — a half-done reset is not a clean state.
     */
    suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)? = null): ContentResetResult

    /**
     * Empties the content of one captured profile identity.
     *
     * Remote lifecycle application cannot rely on the ambient active profile: a profile
     * switch during a suspended cleanup must not redirect the delete. Callers that mean
     * "the active profile" keep using [resetContent].
     *
     * @param afterCommit the registrar of the transaction that is open around this
     *   call, or null when no transaction is open — the same contract as
     *   [resetContent].
     */
    suspend fun resetContentFor(
        user: UserId,
        afterCommit: ((suspend () -> Unit) -> Unit)? = null,
    ): ContentResetResult
}

/**
 * The outcome of a profile reset.
 *
 * @param wipedTables the tables the reset reached — the ones it deleted, and the
 *   ones it emptied because the table they index was deleted. The list comes from
 *   the application's wipe plan, and `scripts/ci/check-profile-reset-inventory.py`
 *   is what keeps that list and the calls the reset actually makes in step.
 */
data class ContentResetResult(val wipedTables: List<String>)
