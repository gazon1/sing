package com.singularity.todo.feature.recap.domain.port

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.CurrentUserContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * The profile one recap operation belongs to.
 *
 * A recap operation is several reads: the stored recap of a period, the facts
 * of the window, the write of the record. Each of them needs a profile, and a
 * profile can change between them — the user switches to the other profile
 * while the facts are being read. An operation that read the facts of one
 * profile and wrote them into the other would put one person's week into
 * another person's record, and the unique index on the recaps would not even
 * notice: the row it wrote was a legal row of the wrong profile.
 *
 * The scope is therefore pinned once, at the boundary of the operation, and
 * carried in the coroutine context. Everything the operation does happens
 * under the same profile: the read of the stored recap, the read of the facts,
 * the write of the record.
 *
 * An operation that is already inside a scope keeps it. The catch-up writes
 * several periods, and they all belong to the profile the catch-up started for.
 */
class RecapProfileScope(
    /** The profile the operation is about. */
    val scopedUserId: UserId,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RecapProfileScope>
}

/**
 * Runs the operation under one profile.
 *
 * The profile is taken from the *live* identity, not from the cached one: the
 * cached identity is corrected by a collector that runs a dispatch later, so a
 * write that starts right after a profile switch would pin the profile the user
 * just left. The live identity is derived from the session and the active
 * profile, so it is true at the moment it is read.
 *
 * A scope that is already in the context is the scope the operation runs
 * under: the operation that is already inside one does not pin a second
 * profile, because one operation is about one profile.
 */
suspend fun <T> CurrentUserContext.inRecapProfileScope(block: suspend () -> T): T {
    val scope = coroutineContext[RecapProfileScope] ?: RecapProfileScope(liveScopedUserId.first())
    return withContext(scope) { block() }
}
