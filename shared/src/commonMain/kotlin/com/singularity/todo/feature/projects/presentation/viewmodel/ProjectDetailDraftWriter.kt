package com.singularity.todo.feature.projects.presentation.viewmodel

import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job

/**
 * Project-detail draft writes, ordered per project and outliving the screen that asked for them.
 *
 * Backed by [ProjectWriteCoordinator], so draft writes share request-order FIFO with other
 * coordinated project mutations (close, full-row update, etc.) for the same project.
 */
class ProjectDetailDraftWriter(
    private val coordinator: ProjectWriteCoordinator,
) {
    /**
     * Starts [block] for [projectId] on the coordinator's own scope.
     *
     * The write is started here and lands whether or not the caller is still there.
     */
    fun write(
        projectId: ProjectId,
        block: suspend () -> Unit,
    ): Job = coordinator.launch(projectId, block)

    /**
     * Starts [block] for [projectId] on the coordinator's own scope and returns its result.
     *
     * Awaiting the returned [Deferred] does not make the caller an owner of the write:
     * cancelling the awaiter does not cancel the write.
     */
    fun <T> start(
        projectId: ProjectId,
        block: suspend () -> T,
    ): Deferred<T> = coordinator.start(projectId, block)
}
