package com.singularity.todo.feature.projects.domain.usecase

import com.singularity.todo.core.coroutines.KeyedWriteQueue
import com.singularity.todo.feature.projects.domain.model.ProjectId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job

/**
 * Serializes project mutations per [ProjectId].
 *
 * A project can be edited from more than one ViewModel at a time: the detail screen may
 * flush a draft after the user left it while a newly opened editor already wrote a newer
 * value. The queue is the coordination — one write of the same project at a time, taken
 * in request order, so an older flush cannot land after a newer edit. Writes of different
 * projects do not block each other.
 *
 * The coordinator is app-scoped and process-local. It protects writes that go through it;
 * callers that bypass it (direct repository writes, sync) are not coordinated here.
 *
 * Boundary: the queue orders local writes only. It does not order a write against a
 * concurrent sync apply, and it is not a conflict-resolution mechanism. Conflicts between a
 * local write and a remote change are resolved per field by the server, which applies the
 * newer HLC clock (see ADR `2026-12-03-the-sync-conflict-policy-is-per-field-and-the-server-arbitrates`).
 */
class ProjectWriteCoordinator(scope: CoroutineScope) {
    private val queue = KeyedWriteQueue(scope)

    private fun target(projectId: ProjectId): String = "project:${projectId.value}"

    /**
     * Runs [block] in request order for [projectId] on the coordinator's own scope.
     *
     * The write outlives the caller. Awaiting the result does not make the caller an owner
     * of the write: cancelling the awaiter does not cancel the write.
     */
    fun <T> start(
        projectId: ProjectId,
        block: suspend () -> T,
    ): Deferred<T> = queue.async(target(projectId), block)

    /**
     * Runs [block] in request order for [projectId] and returns its result.
     */
    suspend fun <T> write(
        projectId: ProjectId,
        block: suspend () -> T,
    ): T = start(projectId, block).await()

    /**
     * Starts [block] in request order for [projectId] on the coordinator's own scope.
     */
    fun launch(
        projectId: ProjectId,
        block: suspend () -> Unit,
    ): Job = queue.launch(target(projectId), block)
}
