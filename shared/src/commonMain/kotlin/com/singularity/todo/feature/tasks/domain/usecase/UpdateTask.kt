package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlin.time.Clock

/**
 * Updates a task with automatic updatedAt timestamp injection.
 *
 * ## Where the read-modify-write happens
 *
 * [invoke] reads the row, applies a caller's transform and writes the row back.
 * Two of those running at once both read the row as it was, and whichever writes
 * second silently reverts the other's field: a lost update, reported to the
 * caller as a success.
 *
 * The read and the write therefore happen in **one repository transaction** — the
 * repository reads the row, applies the transform and writes the result inside
 * the same transaction, and the database serialises write transactions. The
 * second writer reads what the first one wrote.
 *
 * The boundary is the repository, not this class, and that is the point: the
 * writers that never come near a use case — the task detail's slot and the
 * project detail's screen, an AI proposal, a second instance of this screen —
 * are ordered against each other by the same rule. A lock here would order the
 * writes of one instance only, and DI binds this class as a `factory`, so two
 * ViewModels hold two locks and protect nothing against one another.
 *
 * See ADR `2026-12-02-the-repository-transaction-owns-the-task-write`.
 *
 * ## What the transaction does not cover
 *
 * A row edited on another device between the read and the write is still
 * overwritten whole, which is the version-column problem
 * `2026-09-27-write-layer-soundness.md` records as deferred.
 */
class UpdateTaskUseCase(private val repo: TaskRepository, private val clock: Clock) {
    /**
     * Read-modify-write update for atomic partial updates.
     *
     * The repository reads the task, applies [transform] to what it read and
     * writes the result, all in one transaction — so a concurrent writer of the
     * same row reads what this one wrote rather than the row it read before it.
     *
     * @return the written task, or a failure. A task that is not there is a
     *   failure: the caller asked to change something that no longer exists.
     */
    suspend operator fun invoke(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> = repo.updateWith(id) { current -> transform(current).copy(updatedAt = clock.now()) }
}
