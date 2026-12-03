package com.singularity.todo.feature.projects.domain.usecase

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingResult
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import kotlin.time.Clock

// Keep: has domain timestamp update
class UpdateProjectUseCase(
    private val repo: ProjectsRepository,
    private val clock: Clock,
    private val coordinator: ProjectWriteCoordinator? = null,
) {
    /** Full-entity update. */
    suspend operator fun invoke(project: Project): Result<Unit> =
        runCatchingResult {
            repo.update(project.copy(updatedAt = clock.now())).getOrThrow()
        }

    /**
     * Read-modify-write update.
     * Enables atomic partial updates without a prior read in the caller.
     *
     * The write is serialized per project when a [ProjectWriteCoordinator] is configured.
     * [generation] is accepted for compatibility with older call sites; serialization is
     * the guarantee, not stale-drop — dropping a full-row write can discard an independent
     * field change that landed in the meantime.
     */
    suspend operator fun invoke(
        id: ProjectId,
        generation: Long? = null,
        transform: (Project) -> Project,
    ): Result<Unit> =
        runCatchingResult {
            val write: suspend () -> Unit = {
                val current =
                    repo.get(id)
                        ?: throw AppError.NotFound("Project $id not found", code = "project.not_found")
                val updated = transform(current).copy(updatedAt = clock.now())
                repo.update(updated).getOrThrow()
            }
            val c = coordinator
            if (c != null) {
                c.write(id, generation) { write() }
            } else {
                write()
            }
        }
}
