package com.singularity.todo.bootstrap

import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.SeedContributor
import com.singularity.todo.core.sync.SyncableEntity

/**
 * A seed contributor that reads the documents of one feature from its repository.
 *
 * The read uses `firstOrNull()` on the repository's `observeAll()` Flow. That call
 * suspends until the Flow emits its first value and returns `null` only when the
 * Flow completes without emitting anything; it does not treat a delayed first
 * emission as an empty result, and an explicitly emitted empty list stays an
 * empty list. The repositories' `observeAll()` is expected to emit a complete
 * snapshot of the active profile's documents as its first value, so `orEmpty()`
 * here only covers the degenerate "no emission at all" case.
 */
internal class RepositorySeedContributor(
    override val docType: DocType,
    private val read: suspend () -> List<SyncableEntity>,
) : SeedContributor {
    override suspend fun collect(): List<SyncableEntity> = read()
}
