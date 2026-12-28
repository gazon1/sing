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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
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

    /**
     * The composition under callers that arrive at once.
     *
     * The engine and the facade are built lazily, and a lazy that is not safe under
     * a parallel first call would build two of them: two callers would each get a
     * facade, each facade would hold an engine, and two engines over one outbox are
     * two runtimes - the exact defect the composition root exists to prevent. The
     * barrier puts the callers in the window where that window exists, which is the
     * window a coroutine-based version of this test cannot enter: virtual time is
     * single-threaded, so the race would simply not happen.
     *
     * ## What this test is, and what it is not
     *
     * It is a **stress check**, not a deterministic proof, and it says so here
     * rather than only in the name of the test. The barrier releases the callers
     * together; it cannot force them into the critical section of the lazy at the
     * same instant, because between the release and the entry there is a scheduler
     * that decides how long each of them waits. A round in which the four callers
     * really did enter together is a round the test cannot ask for - it can only
     * hope for, and repeat often enough to make a broken lazy unlikely to hide.
     *
     * So the proof this test carries is the observable one: over many rounds, every
     * caller of one composition is answered with the *same* facade, and the engine
     * behind that facade numbers its cycles the way one engine numbers them. A lazy
     * that was not safe would hand two callers two facades in at least one of the
     * rounds, and two facades mean two engines over one outbox.
     *
     * What this test races is the *facade* build: the facade is what the callers ask
     * for, and the engine behind it is built when the first cycle runs. The engine's
     * own build is raced by the test below, which lets the callers go all the way to
     * a cycle.
     *
     * The test also has to end. A worker that is still waiting at the barrier when
     * the test is over would keep a thread of the test JVM alive, and a worker that
     * died inside the round would break the barrier and leave the others waiting -
     * so the failures of the workers are collected and reported, and every worker is
     * interrupted and joined whether the round passed or not.
     */
    @Test
    fun `callers that arrive at once are answered with one facade and one engine`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val diagnostics = RecordingDiagnostics()
            val composed = composition(diagnostics = diagnostics)
            val threads = 4
            val rounds = 50
            val barrier = CyclicBarrier(threads)
            val compositions = List(rounds) { composition() }
            val facades = List(rounds) { ConcurrentLinkedQueue<SingSyncFacade>() }
            val failures = ConcurrentLinkedQueue<Throwable>()

            val workers =
                (0 until threads).map {
                    Thread {
                        try {
                            repeat(rounds) { round ->
                                barrier.await()
                                facades[round] += compositions[round].facade()
                            }
                        } catch (failure: Throwable) {
                            failures += failure
                        }
                    }.apply { isDaemon = true }
                }
            try {
                workers.forEach { it.start() }
                workers.forEach { it.join(JOIN_TIMEOUT_MILLIS) }
            } finally {
                // Nobody may outlive the test: a worker that is still waiting at the
                // barrier would keep a thread of this JVM alive, and the assertion
                // below would read its absence as a missing facade.
                workers.forEach { it.interrupt() }
                workers.forEach { it.join(JOIN_TIMEOUT_MILLIS) }
            }

            assertTrue(
                workers.none { it.isAlive },
                "a worker thread outlived the test; the round never finished",
            )
            assertTrue(
                failures.isEmpty(),
                "a worker failed inside the round: " + failures.joinToString(),
            )
            assertEquals(
                threads * rounds,
                facades.sumOf { it.size },
                "every caller must finish every round; a smaller count means one never got " +
                    "a facade, which is a different failure and should not read as a pass",
            )
            facades.forEach { round ->
                assertEquals(
                    1,
                    round.distinct().size,
                    "a composition handed out " + round.distinct().size + " facades to callers " +
                        "that arrived together. Each of them holds an engine of its own, and " +
                        "two engines over one outbox are two runtimes.",
                )
            }

            // And the engine behind the one facade is the one engine: the cycle ids come
            // from a counter the engine owns, so a second engine would start at cycle-1
            // again and the diagnostics of two cycles would look like one.
            composed.facade().syncOnce()
            composed.facade().syncOnce()

            assertEquals(listOf("cycle-1", "cycle-2"), diagnostics.cycleIds)
        }

    /**
     * The engine's own build, under callers that arrive at once.
     *
     * The facade is a thin wrapper: the engine behind it is built when the first
     * cycle runs, and that is where a lazy that is not safe would build two of them.
     * Two engines over one outbox are two runtimes - the thing the composition root
     * exists to prevent - and the evidence that there are two is the engine's own
     * counter: the cycle ids come from a counter each engine owns, so a second engine
     * over one outbox starts at "cycle-1" again and the diagnostics of two cycles
     * look like one.
     *
     * So the callers here do not stop at the facade: each of them runs a cycle, and
     * the round ends with the claim that can be read from the outside - the cycle ids
     * of one composition repeat themselves or they do not.
     *
     * The round ends with one more cycle on purpose. A burst of callers that arrive
     * together is coalesced by the engine's own coordinator into a single cycle, and
     * a single cycle cannot tell one engine from two: it is the second cycle that
     * shows whether the engine carries on counting where the first stopped or starts
     * at one again. So the round holds two cycles at least, and the ids of a
     * composition that owns one engine are two different numbers.
     *
     * ## What this test is, and what it is not
     *
     * It is a **stress check**, like the round above, and for the same reason: the
     * barrier releases the callers together, but nothing can force them into the
     * critical section of the lazy at the same instant. A round in which two of them
     * really did enter together is a round the test cannot ask for.
     *
     * A *deterministic* proof would need a seam: the lazy initializer would have to
     * hold the first caller inside itself until the others had arrived, and that is a
     * hook in production code that exists only for the test - a latch in the
     * composition, or a counter in it, both of which make the production class carry
     * something that is not its business. The guarantee itself is not the test's to
     * prove: Kotlin's default `lazy` is synchronized by the language, and what this
     * test protects is the *choice* of that default - a lazy that was rewritten
     * unsynchronized would show up here as a repeated cycle id, and a lazy that was
     * rewritten to build a fresh engine per call would show up as repeated ids too.
     */
    @Test
    @Suppress("InjectDispatcher") // the engine's build races on real worker threads
    fun `callers that arrive at once run their cycles on the one engine`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val threads = 4
            val rounds = 10
            val barrier = CyclicBarrier(threads)
            val failures = ConcurrentLinkedQueue<Throwable>()
            // The cycles of the callers run on the thread that released them: the
            // race this test is about is a race between threads, and a coroutine on
            // the test's single-threaded scheduler could not have it. `Unconfined`
            // starts the cycle on the calling thread, which is the thread that
            // waited at the barrier.
            val callers = CoroutineScope(Dispatchers.Unconfined)

            try {
                for (round in 0 until rounds) {
                    val diagnostics = RecordingDiagnostics()
                    val composed = composition(diagnostics = diagnostics)
                    val workers =
                        (0 until threads).map {
                            Thread {
                                try {
                                    barrier.await()
                                    val done = CountDownLatch(1)
                                    callers.launch {
                                        try {
                                            composed.facade().syncOnce()
                                        } catch (failure: Throwable) {
                                            failures += failure
                                        } finally {
                                            done.countDown()
                                        }
                                    }
                                    // The worker waits for its cycle: the round is
                                    // over when every caller has run, not when every
                                    // caller has been started.
                                    done.await(JOIN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                                } catch (failure: Throwable) {
                                    failures += failure
                                }
                            }.apply { isDaemon = true }
                        }
                    try {
                        workers.forEach { it.start() }
                        workers.forEach { it.join(JOIN_TIMEOUT_MILLIS) }
                    } finally {
                        // Nobody may outlive the test: a worker that is still waiting at the
                        // barrier would keep a thread of this JVM alive.
                        workers.forEach { it.interrupt() }
                        workers.forEach { it.join(JOIN_TIMEOUT_MILLIS) }
                    }

                    assertTrue(
                        workers.none { it.isAlive },
                        "a worker thread outlived the test; the round never finished",
                    )

                    // One more cycle after the burst, so that the round holds more than
                    // one cycle at all. A burst of callers that arrive together is
                    // coalesced into a single cycle by the engine's own coordinator, and
                    // a single cycle cannot tell one engine from two: it is the second
                    // cycle that shows whether the second one carries on counting where
                    // the first stopped, or starts at one again.
                    composed.facade().syncOnce()

                    val ids = diagnostics.cycleIds
                    assertEquals(
                        ids.distinct().size,
                        ids.size,
                        "round $round: a composition built more than one engine: " +
                            "the cycle ids repeat " +
                            "(${ids.joinToString()}), because each engine numbers its own " +
                            "cycles from one",
                    )
                }
            } finally {
                callers.cancel()
            }

            assertTrue(
                failures.isEmpty(),
                "a worker failed inside the round: " + failures.joinToString(),
            )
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

        /** How long a worker of the parallel round may take before it is given up on. */
        const val JOIN_TIMEOUT_MILLIS: Long = 30_000
    }
}
