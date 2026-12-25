package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The profile snapshot and the feed overlap, and the overlap must not undo the snapshot.
 *
 * ## Why the boundary exists
 *
 * The snapshot is the account's state *now*; a feed event is the document as it was
 * when its event was committed. An event that was committed before the snapshot was
 * read is already carried by the snapshot — and applying it afterwards would put the
 * older document back on top of the newer one, which the cursor would then make
 * permanent.
 *
 * The snapshot therefore states the LSN it was taken at, and the events at or below
 * that LSN are superseded by it. The ordering does not depend on which of the two is
 * read first, which is what makes the recovery safe to run before the feed.
 *
 * The types whose catch-up is a snapshot are the ones the boundary speaks about: a
 * task event is never superseded by a profile snapshot, however old it is. The rule
 * is [SyncContract.catchUp]'s, not this file's.
 */
@Tag("fast")
class ProfileSnapshotBoundaryTest {
    private val clock = MutableClock()
    private val log = Logger.withTag("ProfileSnapshotBoundaryTest")
    private val scope = SyncScope("owner-boundary", "profile-1")

    /** The ids the handler was asked to apply, in order. */
    private val appliedIds = mutableListOf<String>()

    private fun TestScope.phase(
        api: SyncApiClient,
        /** What the profile handler does with a document; the default applies it. */
        profileOutcome: (entityId: String) -> ApplyOutcome = { ApplyOutcome.Applied },
    ): Pair<PullPhase, AutoCloseableCoroutineScope> {
        val phaseScope = testScope(this)
        val state = SyncEngineState(log, NoOpCrashReportingPort())
        val phase =
            PullPhase(
                api = api,
                authRepository =
                    FakeSyncAuthRepository(
                        Session.SignedIn(UserId("owner-boundary"), "a@x.com", "access", "refresh"),
                    ),
                stateRepository = FakeSyncStateRepository(),
                clock = clock,
                scopeProvider = FakeSyncScopeProvider(scope),
                phases = state.phases,
                getHandlers = {
                    mapOf(
                        DocType.Profile to
                            EntityApply { event ->
                                val outcome = profileOutcome(event.entityId)
                                if (outcome is ApplyOutcome.Applied) appliedIds += event.entityId
                                outcome
                            },
                        DocType.Task to
                            EntityApply { event ->
                                appliedIds += event.entityId
                                ApplyOutcome.Applied
                            },
                    )
                },
                scope = phaseScope,
                hlcFactory = FakeHlcFactory(),
                deadLetterDao = FakeSyncDeadLetterDao(),
                shadowDao = FakeSyncShadowDao(),
            )
        return phase to phaseScope
    }

    private fun profileEvent(
        lsn: Long,
        entityId: String,
    ) = syncEvent {
        serverLsn = lsn
        this.entityId = entityId
        entityType = DocType.Profile
        eventType = SyncEventType.CREATED
        data = JsonObject(mapOf("id" to JsonPrimitive(entityId)))
    }

    private fun taskEvent(
        lsn: Long,
        entityId: String,
    ) = syncEvent {
        serverLsn = lsn
        this.entityId = entityId
        entityType = DocType.Task
        eventType = SyncEventType.CREATED
        data = JsonObject(mapOf("id" to JsonPrimitive(entityId)))
    }

    private fun snapshotDoc(entityId: String) = JsonObject(mapOf("id" to JsonPrimitive(entityId)))

    @Test
    fun `an event at or below the boundary is superseded by the snapshot`() =
        runTest {
            val api =
                object : FakeSyncApiClient(pullEvents = listOf(profileEvent(10, "old"), profileEvent(30, "new"))) {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        ProfileSnapshot(documents = listOf(snapshotDoc("snap")), boundaryLsn = 20)
                }
            val (phase, phaseScope) = phase(api)

            val result = phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            assertIs<PhaseResult.Ok<PullSummary>>(result)
            assertEquals(
                listOf("snap", "new"),
                appliedIds,
                "the event the snapshot already carries is not applied on top of it",
            )
        }

    @Test
    fun `an event above the boundary applies`() =
        runTest {
            val api =
                object : FakeSyncApiClient(pullEvents = listOf(profileEvent(30, "new"))) {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        ProfileSnapshot(documents = listOf(snapshotDoc("snap")), boundaryLsn = 20)
                }
            val (phase, phaseScope) = phase(api)

            phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            assertEquals(listOf("snap", "new"), appliedIds)
        }

    @Test
    fun `a server that states no boundary supersedes nothing`() =
        runTest {
            // The old behaviour, and the safe one to fall back to: without a boundary
            // the feed is applied exactly as it was before the boundary existed.
            val api =
                object : FakeSyncApiClient(pullEvents = listOf(profileEvent(10, "old"))) {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        ProfileSnapshot(documents = listOf(snapshotDoc("snap")), boundaryLsn = 0)
                }
            val (phase, phaseScope) = phase(api)

            phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            assertEquals(listOf("snap", "old"), appliedIds)
        }

    @Test
    fun `a task event is never superseded by a profile snapshot`() =
        runTest {
            // The snapshot says nothing about a task, so a task event is applied
            // however old it is — the boundary only speaks about the types whose
            // catch-up is a snapshot.
            val api =
                object : FakeSyncApiClient(pullEvents = listOf(taskEvent(10, "task-old"))) {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        ProfileSnapshot(documents = listOf(snapshotDoc("snap")), boundaryLsn = 20)
                }
            val (phase, phaseScope) = phase(api)

            phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            assertEquals(listOf("snap", "task-old"), appliedIds)
        }

    @Test
    fun `catching up twice applies the same snapshot and leaves the same state`() =
        runTest {
            val api =
                object : FakeSyncApiClient() {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        ProfileSnapshot(documents = listOf(snapshotDoc("snap")), boundaryLsn = 20)
                }
            val (phase, phaseScope) = phase(api)
            phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            val (phase2, phaseScope2) = phase(api)
            phase2.pull(scope, sinceLsn = 0)
            phaseScope2.close()

            assertEquals(
                listOf("snap", "snap"),
                appliedIds,
                "the snapshot is applied again, and the state it leaves is the same",
            )
        }

    @Test
    fun `a snapshot that fails to apply leaves the boundary unset`() =
        runTest {
            // The first snapshot states a boundary of 20 and fails to apply; the
            // second states 5 and applies. The boundary that counts is the one the
            // successful snapshot stated — a boundary from a snapshot that was never
            // applied must not supersede anything, and the event at lsn 10 lies
            // between the two boundaries, so it says which one is in force.
            val boundaries = ArrayDeque(listOf(20L, 5L))
            var snapshotCalls = 0
            val api =
                object : FakeSyncApiClient(pullEvents = listOf(profileEvent(10, "old"))) {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot {
                        snapshotCalls++
                        return ProfileSnapshot(
                            documents = listOf(snapshotDoc("snap")),
                            boundaryLsn = boundaries.removeFirst(),
                        )
                    }
                }
            var failNext = true
            val (phase, phaseScope) =
                phase(api) { _ ->
                    if (failNext) {
                        failNext = false
                        ApplyOutcome.Failed("the write failed")
                    } else {
                        ApplyOutcome.Applied
                    }
                }

            val first = phase.pull(scope, 0)
            assertIs<PhaseResult.Failed<*>>(first)
            assertEquals(emptyList(), appliedIds, "a snapshot that failed applied nothing")

            val second = phase.pull(scope, 0)
            phaseScope.close()

            assertIs<PhaseResult.Ok<PullSummary>>(second)
            assertEquals(
                2,
                snapshotCalls,
                "a snapshot that failed to apply is not remembered as handled",
            )
            assertEquals(
                listOf("snap", "old"),
                appliedIds,
                "the boundary in force is the successful snapshot's, so the event above it applies",
            )
        }

    @Test
    fun `a partially applied snapshot is applied again on the next pull`() =
        runTest {
            // The second document fails, so the snapshot stops half-way. The next
            // pull applies the whole snapshot again: the documents are upserts, so
            // applying the first one twice is the same state as applying it once.
            var failNext = true
            val api =
                object : FakeSyncApiClient(pullEvents = listOf(profileEvent(10, "old"))) {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        ProfileSnapshot(
                            documents = listOf(snapshotDoc("a"), snapshotDoc("b")),
                            boundaryLsn = 20,
                        )
                }
            val (phase, phaseScope) =
                phase(api) { entityId ->
                    if (entityId == "b" && failNext) {
                        failNext = false
                        ApplyOutcome.Failed("the write failed")
                    } else {
                        ApplyOutcome.Applied
                    }
                }

            val first = phase.pull(scope, 0)
            assertIs<PhaseResult.Failed<*>>(first)
            assertEquals(
                listOf("a"),
                appliedIds,
                "the snapshot stopped at the document that failed",
            )

            val second = phase.pull(scope, 0)
            phaseScope.close()

            assertIs<PhaseResult.Ok<PullSummary>>(second)
            assertEquals(
                listOf("a", "a", "b"),
                appliedIds,
                "the whole snapshot is applied again, and the event it carries is not",
            )
        }

    @Test
    fun `another account's boundary does not supersede this account's events`() =
        runTest {
            // One process, two accounts. The first account's snapshot states a
            // boundary of 20 and the second account's states 5; the event at lsn 10
            // is below the first boundary and above the second. A boundary is about
            // one account's events, so the second account applies the event.
            val boundaries = ArrayDeque(listOf(20L, 5L))
            val api =
                object : FakeSyncApiClient(pullEvents = listOf(profileEvent(10, "old"))) {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        ProfileSnapshot(
                            documents = listOf(snapshotDoc("snap")),
                            boundaryLsn = boundaries.removeFirst(),
                        )
                }
            val (phase, phaseScope) = phase(api)

            phase.pull(SyncScope("owner-a", "profile-1"), 0)
            phase.pull(SyncScope("owner-b", "profile-1"), 0)
            phaseScope.close()

            assertEquals(
                listOf("snap", "snap", "old"),
                appliedIds,
                "the first account's boundary does not supersede the second account's event",
            )
        }
}
