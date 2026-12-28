package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.sync.SyncScopeProvider
import io.github.gazon1.syncengine.contract.SyncScope
import kotlinx.coroutines.flow.first
import io.github.gazon1.syncengine.contract.SyncScopeProvider as EngineScopeProvider

/**
 * The scope the published engine may work on, in the engine's own words.
 *
 * ## What the adapter is for
 *
 * The engine has no account-selection policy of its own: it asks which scope it may
 * work on and acts on the answer. The answer is the application's — it is the signed-in
 * account and the profile this device is working in — and the application already knows
 * how to say it: the scope provider the app's own sync path uses.
 *
 * So this class is the seam between the two vocabularies. The app's scope says which
 * account and which profile; the engine's scope says the same two things in the types
 * the engine carries through the push, the pull, the applier and the cursor.
 *
 * ## Why the scope is asked for and not held
 *
 * The engine has no account-selection policy of its own: it asks which scope it may
 * work on, and a cycle without a scope is skipped rather than finished against
 * nothing. The answer is the application's — the signed-in account and the
 * profile this device works in — and the application only has to answer
 * honestly about the scope that is current *now*.
 *
 * The engine asks more than once per cycle, and the later answers are not read as
 * news: they are compared with the first one. The published engine (v1.0.0) asks
 * three times — before the cycle, at the start of the cycle's body, and after the
 * push — and a later answer that names a different scope ends the cycle,
 * because the active profile changed under it; a later answer that names no scope
 * says the scope is gone.
 *
 * So the application's own guarantee is not "never re-resolve" — the engine asks,
 * and an honest answer is the only thing there is to compare. The guarantee is
 * this: every write of the cycle carries the scope the cycle was started with and
 * the lease that was captured with the cursor, and the write path never resolves
 * the active profile for itself. A cycle that started against one profile therefore
 * cannot write another profile's work into it — not because the profile was
 * frozen, but because the write is bound to the scope and the lease the cycle
 * carries.
 *
 * The lease is the other half of the capture, and it is captured once: the cursor store
 * mints it together with the cursor at the start of the pull, and every write of the
 * cycle carries that one lease. The scope may be read again for the next cycle; the
 * lease of a cycle may not be re-minted.
 */
class AppSyncScopeProvider(private val scopes: SyncScopeProvider) : EngineScopeProvider {
    override suspend fun currentScope(): SyncScope? =
        scopes.current.first()?.let { scope ->
            SyncScope(ownerId = scope.ownerId, profileId = scope.profileId)
        }
}
