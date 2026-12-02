package com.singularity.todo.feature.projects.domain.usecase

import com.singularity.todo.feature.projects.domain.model.ProjectId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Serializes read-modify-write project mutations by [ProjectId] and drops stale writes.
 *
 * A project can be edited from more than one ViewModel at a time: the detail screen may
 * flush a draft after the user left it while a newly opened editor already wrote a newer
 * value. Serialization alone keeps two writes from interleaving, but arrival order at the
 * lock is not the same as write intent — a stale flush that arrives later would overwrite
 * a newer edit. Each writer takes a monotonic generation from [nextGeneration]; a write
 * whose generation is older than the last applied generation for that project is skipped.
 *
 * The coordinator is app-scoped and process-local. It protects writes that go through it;
 * callers that bypass it (direct repository writes, sync) are not coordinated here.
 */
@OptIn(ExperimentalAtomicApi::class)
class ProjectWriteCoordinator {
    private val mapMutex = Mutex()
    private val locks = mutableMapOf<String, Mutex>()
    private val lastApplied = mutableMapOf<String, Long>()
    private val counter = AtomicLong(0L)

    /** Returns a generation token for a write intent. Newer intents get larger values. */
    fun nextGeneration(): Long = counter.incrementAndFetch()

    /**
     * Runs [block] while holding the per-project lock.
     *
     * When [generation] is non-null, it is a stale-drop guard: if a newer generation has
     * already been applied for the project, the write is skipped and `null` is returned.
     * Use it for snapshot writes that can outlive their screen (draft flush/dispose), not
     * for immediate user-intent mutations that must not be dropped.
     *
     * When [generation] is null, the write is serialized and never stale-dropped, but it
     * still advances the project's write barrier so older snapshot generations cannot
     * overwrite it afterwards.
     */
    suspend fun <T> write(
        projectId: ProjectId,
        generation: Long? = null,
        block: suspend () -> T,
    ): T? {
        val lock = mapMutex.withLock { locks.getOrPut(projectId.value) { Mutex() } }
        return lock.withLock {
            val writeGeneration = generation ?: nextGeneration()
            if (generation != null) {
                val applied = lastApplied[projectId.value] ?: Long.MIN_VALUE
                if (generation < applied) return@withLock null
            }
            val result = block()
            lastApplied[projectId.value] =
                maxOf(lastApplied[projectId.value] ?: Long.MIN_VALUE, writeGeneration)
            result
        }
    }
}
