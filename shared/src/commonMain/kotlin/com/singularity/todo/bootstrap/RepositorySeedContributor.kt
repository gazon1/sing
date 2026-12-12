package com.singularity.todo.bootstrap

import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.SeedContributor
import com.singularity.todo.core.sync.SyncableEntity

/**
 * A seed contributor that reads the documents of one feature from its repository.
 *
 * The read is `firstOrNull` rather than `first`: these are Flows scoped to a
 * profile, and a profile that has just been signed into may not have produced a
 * value yet. A missing list is an empty list, and an empty list seeds nothing
 * rather than throwing — the next sync finds any data that appears later through
 * the ordinary edit path.
 */
internal class RepositorySeedContributor(
    override val docType: DocType,
    private val read: suspend () -> List<SyncableEntity>,
) : SeedContributor {
    override suspend fun collect(): List<SyncableEntity> = read()
}
