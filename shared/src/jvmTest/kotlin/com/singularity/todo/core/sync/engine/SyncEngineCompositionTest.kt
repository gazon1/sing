package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.sync.DeviceIdProvider
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.SyncScopeProvider
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncScopeLease
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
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
 *
 * ## What the concurrency proof is, and what it is not
 *
 * The engine and the facade are built lazily, and the guarantee that a parallel first
 * call does not build two of them is Kotlin's: the default `lazy` is synchronized by
 * the language. A test that re-proved that with a barrier would only re-prove the
 * standard library - a barrier releases the callers together, but nothing can force
 * them into the critical section of the lazy at the same instant, so such a test is a
 * stress check and not a proof. What the tests below carry is the observable part:
 * one composition hands every caller the same facade, and the engine behind that
 * facade numbers its cycles the way one engine numbers them.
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
            val sessions = FakeSessionSource()

            val outcome = composition(sessions = sessions).facade().syncOnce()

            val ran = assertIs<SingSyncOutcome.Ran>(outcome)
            assertEquals(0, ran.pull?.received)
            assertTrue(sink.upserts.isEmpty())

            // The request that left is the app's own: the app's RPC name, the app's
            // payload keys and the token the session source handed over.
            val pull = rpc.calls.single()
            assertEquals("sync_events_since", pull.function)
            assertEquals(TOKEN, pull.accessToken)
            assertEquals("0", pull.params["p_since_lsn"]!!.toString().trim('"'))

            // The credentials belong to the lease of the cycle's own scope: the
            // session was captured for that lease and for nothing else.
            val lease = assertIs<RoomSyncScopeLease>(sessions.leases.single())
            assertEquals(engineScope(), lease.scope)
            assertTrue(lease.ownerToken.isNotBlank())
        }

    @Test
    fun `a cycle without a scope does nothing at all`() =
        runTest {
            val outcome = composition(scope = null).facade().syncOnce()

            assertEquals(SingSyncOutcome.NoScope, outcome)
            assertTrue(rpc.calls.isEmpty())
        }

    @Test
    fun `the composition builds one engine and one facade`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val diagnostics = RecordingDiagnostics()
            val composed = composition(diagnostics = diagnostics)

            // One facade: two callers of the composition ask the same engine for a
            // cycle, and the engine's own coalescing is what answers them.
            assertSame(composed.facade(), composed.facade())

            // One engine: the cycle ids come from a counter the engine owns, so a
            // second engine over one outbox would start at cycle-1 again and the
            // diagnostics of two cycles would look like one.
            composed.facade().syncOnce()
            composed.facade().syncOnce()

            assertEquals(listOf("cycle-1", "cycle-2"), diagnostics.cycleIds)
        }

    @Test
    fun `two requests at once are coalesced into the running cycle`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            // The request of the first cycle is held inside the server call, so the
            // second request is guaranteed to arrive while that cycle runs.
            val gate = CompletableDeferred<Unit>()
            rpc.gate = gate
            val composed = composition()

            val first = async { composed.facade().syncOnce() }
            rpc.arrived.await()
            val second = async { composed.facade().syncOnce() }
            testScheduler.advanceUntilIdle()
            gate.complete(Unit)

            val outcomes = listOf(first.await(), second.await())

            // The library's own rule: a request that arrives while a cycle runs is
            // conflated into it, not queued as a second runtime. One of the two
            // callers is told that its request was absorbed.
            assertEquals(1, outcomes.count { it is SingSyncOutcome.Coalesced })
            assertEquals(1, outcomes.count { it is SingSyncOutcome.Ran })
        }

    @Test
    fun `a profile that changes under the cycle ends it before anything is sent`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))

            val outcome =
                composition(
                    scopes =
                        switchingScopeProvider(
                            listOf(
                                AppSyncScope(OWNER, PROFILE),
                                AppSyncScope(OWNER, OTHER_PROFILE),
                            ),
                        ),
                ).facade().syncOnce()

            // The engine asked which scope it may work on, was told one, and asked
            // again: the answer had changed, so the cycle ended before it sent
            // anything. The profile the user moved to was never worked on, and the
            // profile the cycle started with was not written to either.
            assertTrue(rpc.calls.isEmpty())
            assertTrue(sink.upserts.isEmpty())

            // The library reports a cycle that did not run as "coalesced" - it has
            // one word for "not completed", and the reason it did not complete is
            // in the diagnostics, not in the outcome.
            assertEquals(SingSyncOutcome.Coalesced, outcome)
        }

    /**
     * Two compositions, and nothing shared between them.
     *
     * The composition owns its engine and its facade, and the ownership is per
     * composition: a composition that reached for an engine that somebody else built
     * would be running on a runtime it does not own, and a global engine would make
     * every composition of the app one runtime again - the thing this stack exists to
     * undo. The cycle ids say it plainly: the ids come from a counter the engine owns,
     * so an engine shared between the two compositions would number the second cycle
     * "cycle-2", and an engine shared with the whole app would carry on counting
     * where another composition left off.
     */
    @Test
    fun `two compositions keep their own facade and their own engine`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val firstDiagnostics = RecordingDiagnostics()
            val secondDiagnostics = RecordingDiagnostics()
            val first = composition(diagnostics = firstDiagnostics)
            val second = composition(diagnostics = secondDiagnostics)

            assertNotSame(first.facade(), second.facade())

            first.facade().syncOnce()
            second.facade().syncOnce()

            assertEquals(listOf("cycle-1"), firstDiagnostics.cycleIds)
            assertEquals(listOf("cycle-1"), secondDiagnostics.cycleIds)
        }

    // ── the fixtures ──────────────────────────────────────────────────────────

    private fun composition(
        scope: AppSyncScope? = AppSyncScope(OWNER, PROFILE),
        scopes: SyncScopeProvider = FixedScopeProvider(scope),
        sessions: SyncSessionSource = FakeSessionSource(),
        diagnostics: SyncDiagnostics = RecordingDiagnostics(),
    ): SyncEngineComposition =
        SyncEngineComposition(
            database = db,
            leases = issuer,
            scopes = scopes,
            documents = sink,
            sessions = sessions,
            rpc = rpc,
            deviceIdProvider = FakeDeviceId(),
            clock = Clock.System,
            diagnostics = diagnostics,
        )

    /** The app's scope provider, publishing one scope. */
    private class FixedScopeProvider(scope: AppSyncScope?) : SyncScopeProvider {
        override val current: Flow<AppSyncScope?> = flowOf(scope)
    }

    /**
     * The scope provider of an app whose active profile changes under a cycle.
     *
     * Every collection of the flow answers with the next scope of the list, so the
     * engine's second question about the scope is answered with a different profile
     * than the first one.
     */
    private fun switchingScopeProvider(scopes: List<AppSyncScope>): SyncScopeProvider {
        var asked = 0

        return object : SyncScopeProvider {
            override val current: Flow<AppSyncScope?> =
                flow {
                    val scope = scopes[minOf(asked, scopes.lastIndex)]
                    asked += 1
                    emit(scope)
                }
        }
    }

    /** The session of every lease: this account, this token. */
    private class FakeSessionSource : SyncSessionSource {
        /** The leases the transport asked the session of. */
        val leases: MutableList<SyncScopeLease> = Collections.synchronizedList(mutableListOf<SyncScopeLease>())

        override suspend fun capture(lease: SyncScopeLease): SyncSession {
            leases += lease
            return SyncSession(OWNER, TOKEN)
        }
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

        /** The calls, safe to add to from several threads at once. */
        val calls: MutableList<Call> = Collections.synchronizedList(mutableListOf<Call>())

        /** The gate a request waits for, when the test wants to hold a cycle. */
        var gate: CompletableDeferred<Unit>? = null

        /** The signal that a request has arrived. */
        val arrived = CompletableDeferred<Unit>()

        override suspend fun call(
            function: String,
            params: JsonObject,
            accessToken: String,
        ): String {
            calls += Call(function, params, accessToken)
            arrived.complete(Unit)
            gate?.await()
            return when (function) {
                "sync_events_since" -> """{"events":[],"nextLsn":0,"hasMore":false}"""
                "sync_batch_apply" -> """{"results":[]}"""
                else -> error("the fake has no answer for $function")
            }
        }
    }

    /**
     * The diagnostics of the composition, recorded.
     *
     * The cycle id is the engine's own, and it is unique within one engine: it is
     * the evidence that the composition holds one engine and not two.
     */
    private class RecordingDiagnostics : SyncDiagnostics {
        /** The events, safe to add to from several threads at once. */
        val events: MutableList<SyncDiagnosticEvent> =
            Collections.synchronizedList(mutableListOf<SyncDiagnosticEvent>())

        override fun record(event: SyncDiagnosticEvent) {
            events += event
        }

        /** The ids of the cycles that started, in order. */
        val cycleIds: List<String>
            get() =
                synchronized(events) {
                    events
                        .filter { it.stage == SyncDiagnosticStage.CYCLE && it.outcome == SyncDiagnosticOutcome.STARTED }
                        .mapNotNull { it.cycleId }
                }
    }

    /**
     * The write path, reduced to what an applier asks of it.
     */
    private class FakeSink : PulledDocumentSink {
        val upserts: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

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
            scope: AppSyncScope,
        ): Result<Unit> = Result.success(Unit)
    }

    private companion object {
        /** The token the session source hands over. */
        const val TOKEN: String = "token-1"
    }
}
