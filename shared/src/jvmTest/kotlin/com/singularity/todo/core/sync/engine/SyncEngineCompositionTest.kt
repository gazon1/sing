package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.sync.DeviceIdProvider
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.SyncScopeProvider
import io.github.gazon1.syncengine.contract.SyncScopeLease
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import com.singularity.todo.core.sync.SyncScope as AppSyncScope

/**
 * The composition root, put together and put to work.
 *
 * ## What is at stake
 *
 * The composition is the one place where the published engine and this application
 * meet. Every adapter it builds is correct on its own - there are tests for the
 * transport, for the session source, for the applier - and a composition that wires
 * them wrongly is still a composition that compiles.
 *
 * So the proof below is a whole cycle: the app's own scope is published, the engine
 * asks for it, the cursor store mints a lease from the real database, the session
 * source is asked for the credentials of that lease, and the request leaves with the
 * app's own RPC name and the app's own token. Every step of that chain is the
 * application's, and the chain is only as good as the wiring.
 *
 * The test is made against the real database, because the lease is a fact about the
 * database's rows: a fake cursor store would only prove that the fake agrees with
 * itself.
 */
@Tag("slow")
@Tag("slow:data")
class SyncEngineCompositionTest {
    private lateinit var fixture: DatabaseTestFixture
    private lateinit var db: AppDatabase
    private lateinit var issuer: SyncScopeLeaseIssuer
    private lateinit var sink: FakeSink
    private lateinit var rpc: FakeRpc

    @BeforeTest
    fun setUp() {
        fixture = DatabaseTestFixture.inMemory()
        db = fixture.database()
        issuer = SyncScopeLeaseIssuer(db.syncStateDao())
        sink = FakeSink()
        rpc = FakeRpc()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `a cycle of the composed engine speaks the app's own wire`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))

            val outcome = composition().facade().syncOnce()

            val ran = assertIs<SingSyncOutcome.Ran>(outcome)
            assertEquals(0, ran.pull?.received)
            assertTrue(sink.upserts.isEmpty())

            // The request that left is the app's own: the app's RPC name, the app's
            // payload keys and the token the session source handed over.
            val pull = rpc.calls.single()
            assertEquals("sync_events_since", pull.function)
            assertEquals(TOKEN, pull.accessToken)
            assertEquals("0", pull.params["p_since_lsn"]!!.toString().trim('"'))
        }

    @Test
    fun `a cycle without a scope does nothing at all`() =
        runTest {
            val outcome = composition(scope = null).facade().syncOnce()

            assertEquals(SingSyncOutcome.NoScope, outcome)
            assertTrue(rpc.calls.isEmpty())
        }

    @Test
    fun `the composition builds one engine and one facade`() {
        val composed = composition()

        // Two engines over one outbox are two runtimes, and the engine's cycle ids
        // are unique within one engine - so a second engine would mint the same ids
        // and the diagnostics of two cycles would look like one.
        assertSame(composed.engine(), composed.engine())
        assertSame(composed.facade(), composed.facade())
    }

    // ── the fixtures ──────────────────────────────────────────────────────────

    private fun composition(scope: AppSyncScope? = AppSyncScope(OWNER, PROFILE)): SyncEngineComposition =
        SyncEngineComposition(
            database = db,
            leases = issuer,
            scopes = FixedScopeProvider(scope),
            documents = sink,
            sessions = FakeSessionSource(),
            rpc = rpc,
            deviceIdProvider = FakeDeviceId(),
            clock = Clock.System,
        )

    /** The app's scope provider, publishing one scope. */
    private class FixedScopeProvider(scope: AppSyncScope?) : SyncScopeProvider {
        override val current: Flow<AppSyncScope?> = flowOf(scope)
    }

    /** The session of every lease: this account, this token. */
    private class FakeSessionSource : SyncSessionSource {
        override suspend fun capture(lease: SyncScopeLease): SyncSession = SyncSession(OWNER, TOKEN)
    }

    /** The identity this install pushes under. */
    private class FakeDeviceId : DeviceIdProvider {
        override suspend fun getOrInitDeviceId(): String = "device-1"
    }

    /**
     * The server, which has nothing to say.
     *
     * The pull answers with an empty page, and the push is never called: there is
     * nothing in the outbox to push.
     */
    private class FakeRpc : SyncSessionRpc {
        data class Call(val function: String, val params: JsonObject, val accessToken: String)

        val calls = mutableListOf<Call>()

        override suspend fun call(
            function: String,
            params: JsonObject,
            accessToken: String,
        ): String {
            calls += Call(function, params, accessToken)
            return when (function) {
                "sync_events_since" -> """{"events":[],"nextLsn":0,"hasMore":false}"""
                "sync_batch_apply" -> """{"results":[]}"""
                else -> error("the fake has no answer for $function")
            }
        }
    }

    /**
     * The write path, reduced to what an applier asks of it.
     */
    private class FakeSink : PulledDocumentSink {
        val upserts = mutableListOf<String>()

        override suspend fun upsert(
            type: DocType,
            documentId: String,
            row: JsonObject,
            scope: AppSyncScope,
        ): Result<Unit> {
            upserts += documentId
            return Result.success(Unit)
        }

        override suspend fun delete(
            type: DocType,
            documentId: String,
        ): Result<Unit> = Result.success(Unit)
    }

    private companion object {
        /** The token the session source hands over. */
        const val TOKEN: String = "token-1"
    }
}
