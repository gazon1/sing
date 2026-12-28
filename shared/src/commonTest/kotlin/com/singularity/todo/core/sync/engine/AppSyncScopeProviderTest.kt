package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.sync.SyncScopeProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import io.github.gazon1.syncengine.contract.SyncScope as EngineScope

/**
 * The scope the published engine may work on.
 *
 * ## What is at stake
 *
 * The engine asks the application which scope it may work on, and the answer decides
 * whose rows are read, whose rows are written and whose lease is minted. The
 * application has one answer to that question — the signed-in account and the active
 * profile — and it already speaks it through the scope provider its own sync path
 * uses.
 *
 * So the test below is about one thing: the two vocabularies say the same thing.
 * A scope that came out empty, or one that came out with the wrong profile, would
 * send one account's work to another account's server.
 */
@Tag("fast")
class AppSyncScopeProviderTest {
    @Test
    fun `the engine's scope is the app's scope`() =
        runTest {
            val provider = AppSyncScopeProvider(scopeProvider(SyncScope(OWNER, PROFILE)))

            val scope = provider.currentScope()

            assertEquals(EngineScope(ownerId = OWNER, profileId = PROFILE), scope)
        }

    @Test
    fun `the account scope is a scope too`() =
        runTest {
            val provider = AppSyncScopeProvider(scopeProvider(SyncScope(OWNER, "")))

            val scope = provider.currentScope()

            assertEquals(EngineScope(ownerId = OWNER, profileId = ""), scope)
        }

    @Test
    fun `no scope means no scope`() =
        runTest {
            val provider = AppSyncScopeProvider(scopeProvider(null))

            assertNull(provider.currentScope())
        }

    /**
     * The scope provider the app's own sync path uses, reduced to the one value the
     * engine asks for.
     */
    private fun scopeProvider(scope: SyncScope?): SyncScopeProvider =
        object : SyncScopeProvider {
            override val current: Flow<SyncScope?> = flowOf(scope)
        }

    private companion object {
        const val OWNER: String = "owner-1"
        const val PROFILE: String = "profile-1"
    }
}
