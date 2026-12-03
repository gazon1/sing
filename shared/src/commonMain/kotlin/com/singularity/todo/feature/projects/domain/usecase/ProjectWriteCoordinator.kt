package com.singularity.todo.feature.projects.domain.usecase

import com.singularity.todo.feature.projects.domain.model.ProjectId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Serializes project mutations per [ProjectId].
 *
 * A project can be edited from more than one ViewModel at a time: the detail screen may
 * flush a draft after the user left it while a newly opened editor already wrote a newer
 * value. The lock is the coordination — one write of the same project at a time, so a
 * read-modify-write cannot interleave with another one. Which write wins is not a
 * question the coordinator answers by dropping a write: field-safe partial updates make
 * a global stale-drop lose an independent edit. The lock, not a generation barrier, is
 * the guarantee.
 *
 * The coordinator is app-scoped and process-local. It protects writes that go through it;
 * callers that bypass it (direct repository writes, sync) are not coordinated here.
 */
@OptIn(ExperimentalAtomicApi::class)
class ProjectWriteCoordinator {
    private val mapMutex = Mutex()
    private val states = mutableMapOf<String, ProjectWriteState>()
    private val counter = AtomicLong(0L)

    private class ProjectWriteState(val mutex: Mutex = Mutex())

    /** Returns a generation token for a write intent. Newer intents get larger values. */
    fun nextGeneration(): Long = counter.incrementAndFetch()

    /**
     * Runs [block] while holding the per-project lock.
     *
     * The lock is the coordination: one write per project at a time. When [generation]
     * is present it is accepted for compatibility with older call sites and is ignored —
     * writes are ordered by the lock, and field-safe partial updates make a global
     * stale-drop the wrong tool. When [generation] is null the write is serialized the
     * same way.
     */
    suspend fun <T> write(
        projectId: ProjectId,
        @Suppress("UNUSED_PARAMETER") generation: Long? = null,
        block: suspend () -> T,
    ): T {
        val state = mapMutex.withLock { states.getOrPut(projectId.value) { ProjectWriteState() } }
        return state.mutex.withLock { block() }
    }
}
