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
 * The engine asks twice per cycle — once before the cycle and once inside it — and
 * compares the two answers itself. A cycle whose scope changed under it is skipped
 * rather than finished against the wrong profile, and that comparison is the engine's
 * own: the application only has to answer honestly about the scope that is current
 * *now*.
 *
 * The lease is the other half of the capture, and it is captured once: the cursor store
 * mints it together with the cursor at the start of the pull, and every write of the
 * cycle carries that one lease. The scope may be re-read; the lease may not be re-minted.
 */
class AppSyncScopeProvider(private val scopes: SyncScopeProvider) : EngineScopeProvider {
    override suspend fun currentScope(): SyncScope? =
        scopes.current.first()?.let { scope ->
            SyncScope(ownerId = scope.ownerId, profileId = scope.profileId)
        }
}
