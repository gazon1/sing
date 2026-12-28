package com.singularity.todo.core.repository

import com.singularity.todo.core.ids.UserId

/**
 * A delete that names the namespace it happens in.
 *
 * ## Why the owner has to be named
 *
 * The ordinary delete of a user-scoped repository resolves the owner itself: it
 * reads the ambient identity at the moment of the call. That is right for a
 * delete the user asked for — the user is in one namespace, and the delete
 * belongs to it — and it is wrong for a delete that belongs to a **scope**: the
 * scope says which namespace the row is in, and the ambient identity says which
 * namespace the device happens to be in. The two are read at two moments, and
 * the profile can change between them.
 *
 * Then the delete lands in the namespace the device is in *now*: a row of
 * another profile goes away, and the event that named it is reported as
 * applied. The check that was supposed to prevent it has already passed — it
 * compared the scope with the identity as it was *then*.
 *
 * The transaction does not close that window. A transaction is about the
 * database; the identity that decides the namespace lives in the process, and a
 * profile switch does not wait for a transaction.
 *
 * So the delete of a scope names the owner it happens for, and the owner is the
 * scope's own — not a second reading of the ambient identity. The row is found
 * by that owner in the where clause, so the delete either takes the row of the
 * namespace it names or changes nothing.
 *
 * ## What the delete is: an arrival, not a command
 *
 * The namespace-bound delete is the apply of a delete that **arrived** — the
 * server's own event, and not the user's action. It changes the local state of the
 * namespace it names and stops there: **it queues nothing**.
 *
 * The reason is the echo. The server already holds the delete, so a patch queued
 * on the way in travels back as a new change with a new identity: the account sees
 * a deletion that nobody asked for, and every delivery of the event makes another
 * one. A delete that arrived is therefore not announced again.
 *
 * The user's own delete is a different operation, and it is not this one: the
 * ordinary `delete` / `softDelete` of a repository announces itself to the server,
 * atomically with the change of the row. That behaviour is the legacy runtime's
 * and it stays exactly as it was.
 *
 * ## The default refuses
 *
 * A repository that cannot name a namespace cannot delete in one, and the
 * default says so instead of falling back to the ambient delete. The fallback
 * is the defect this interface exists to close, and a default that
 * reintroduced it would let every implementation that forgot to override it be
 * wrong in the one way that matters: a delete that takes a row of another
 * profile while reporting the event as applied.
 */
interface NamespaceBoundDeletable<E, ID> {
    /**
     * Deletes the row of [id] in the namespace of [owner].
     *
     * @param owner the owner of the row: the scoped id of a profile for an
     *   ordinary row, the account id for an account-scoped one.
     */
    suspend fun deleteInNamespace(
        id: ID,
        owner: UserId,
    ): Result<Unit> =
        Result.failure(
            NamespaceBoundDeleteUnsupportedException(
                repository = this::class.simpleName ?: "repository",
                id = id.toString(),
                owner = owner,
            ),
        )
}

/**
 * A delete that names a namespace, asked of a repository that cannot do it.
 *
 * The refusal is the safe answer: a delete that cannot say which namespace it
 * happens in has no business deleting a row, and the caller — the sync path —
 * turns the refusal into a retryable failure, which holds the cursor where it
 * is and offers the event again.
 */
class NamespaceBoundDeleteUnsupportedException(repository: String, id: String, owner: UserId) :
    IllegalStateException(
        "$repository cannot delete the row $id in the namespace of ${owner.value}: " +
            "it does not implement a namespace-bound delete",
    )
