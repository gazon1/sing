@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The one-time upload of data that existed before the user signed in.
 *
 * ## What is actually being asserted
 *
 * Not "the planner called enqueue N times" — that describes the implementation.
 * The two properties that matter are behavioural and pull in opposite directions:
 * a second sign-in on the same account must upload nothing, and an interrupted
 * seed must resume rather than lose the rest. Both are checked, and the second one
 * is checked *through* the outbox rather than against a call count, because
 * "resumes without duplicates" is a claim about what the queue ends up holding.
 */
@Tag("fast")
class SeedPlannerTest {
    private val state = FakeSyncStateRepository()
    private val scope = SyncScope(ownerId = "owner-1", profileId = "work")

    /** One entry per entity, the way the real outbox coalesces. */
    private val outbox = LinkedHashMap<String, SyncableEntity>()

    private val enqueued = mutableListOf<String>()

    @Test
    fun `existing documents are queued through the ordinary push path`() =
        runTest {
            val tasks = FakeTaskRepository().apply { seed(task("t1"), task("t2")) }

            val count = planner(tasks).plan(scope).getOrThrow()

            assertEquals(2, count)
            assertEquals(listOf("t1", "t2"), enqueued)
            assertEquals(setOf("t1", "t2"), outbox.keys, "each entity occupies one outbox row")
        }

    @Test
    fun `a second sign-in on the same account uploads nothing`() =
        runTest {
            val tasks = FakeTaskRepository().apply { seed(task("t1")) }
            val planner = planner(tasks)

            assertEquals(1, planner.plan(scope).getOrThrow())
            assertEquals(0, planner.plan(scope).getOrThrow(), "the second sign-in must upload nothing")
            assertEquals(listOf("t1"), enqueued)
        }

    @Test
    fun `the marker is per scope, so a second profile still seeds`() =
        runTest {
            // The requirement is about a second sign-in on the *same* account. A flag
            // keyed by device would answer that question and this one wrong, and the
            // user's other profile would silently never reach the server.
            val tasks = FakeTaskRepository().apply { seed(task("t1")) }
            val planner = planner(tasks)

            planner.plan(scope).getOrThrow()
            planner.plan(SyncScope(ownerId = "owner-1", profileId = "home")).getOrThrow()

            assertEquals(listOf("t1", "t1"), enqueued)
        }

    @Test
    fun `an interrupted seed resumes and leaves no duplicate`() =
        runTest {
            val tasks = FakeTaskRepository().apply { seed(task("t1"), task("t2"), task("t3")) }
            val planner = planner(tasks, failing = setOf("t2"))

            // The first attempt loses one document, and the scope is NOT marked
            // complete — the marker is written last, and only as complete when
            // every document was queued. Marking it complete would strand
            // whatever was not yet queued with no way back.
            val firstRun = planner.plan(scope).getOrThrow()
            assertEquals(2, firstRun)
            assertFalse(
                state.isSeedCompleted(scope),
                "a seed that lost a document must not mark the scope complete: the marker " +
                    "says there is nothing to come back for, and the document is still only " +
                    "on the device.",
            )

            val secondRun = planner(tasks).plan(scope).getOrThrow()

            assertEquals(3, secondRun, "the missed document is retried")
            assertEquals(
                setOf("t1", "t2", "t3"),
                outbox.keys,
                "resuming replaces an entity's row rather than adding a second one",
            )
        }

    @Test
    fun `an entity that cannot be queued does not stop the others`() =
        runTest {
            val tasks = FakeTaskRepository().apply { seed(task("t1"), task("t2"), task("t3")) }

            val count = planner(tasks, failing = setOf("t2")).plan(scope).getOrThrow()

            assertEquals(2, count)
            assertEquals(listOf("t1", "t3"), enqueued)
        }

    @Test
    fun `a device with nothing to seed still marks the scope`() =
        runTest {
            // Otherwise every sync re-scans every table for a user who has no data,
            // which is a cost paid on the common path to serve a rare one.
            assertEquals(0, planner(FakeTaskRepository()).plan(scope).getOrThrow())
            assertTrue(state.isSeedCompleted(scope))
        }

    @Test
    fun `the documents are queued in the contributors' order`() =
        runTest {
            // The order is the application's — the application says which features
            // contribute and in which order — and this is where that order reaches
            // the queue. The receiving device applies the documents in the order they
            // were queued, so a change here is a change on every other device too.
            val planner =
                SeedPlanner(
                    stateRepository = state,
                    enqueue = { entity ->
                        enqueued += entity.syncId
                        Result.success(Unit)
                    },
                    contributors =
                        listOf(
                            contributor(DocType.Task, "t1"),
                            contributor(DocType.Note, "n1"),
                        ),
                )

            planner.plan(scope).getOrThrow()

            assertEquals(listOf("t1", "n1"), enqueued)
        }

    @Test
    fun `a contributor that returns another type's document fails the seed`() =
        runTest {
            // The declaration is the contract: a contributor says which type it
            // produces, and the planner checks it. A contributor wired to the
            // wrong repository would otherwise upload a document of a type the
            // seed never meant to send — and the receiving side would apply a
            // document under a type the account never declared.
            val planner =
                SeedPlanner(
                    stateRepository = state,
                    enqueue = { entity ->
                        enqueued += entity.syncId
                        Result.success(Unit)
                    },
                    contributors =
                        listOf(
                            contributor(DocType.Task, "t1", entityDocType = DocType.Note),
                        ),
                )

            val result = planner.plan(scope)

            assertTrue(result.isFailure, "the seed must fail on a type mismatch")
            val error = result.exceptionOrNull()
            assertTrue(error is AppError.Validation, "the failure is a validation failure, but was $error")
            assertEquals("sync.seed.type_mismatch", (error as AppError).code)
            assertTrue(error.message.orEmpty().contains(DocType.Task.key), "the error names the declared type")
            assertTrue(error.message.orEmpty().contains(DocType.Note.key), "the error names the actual type")
            assertTrue(enqueued.isEmpty(), "the mismatched document must not reach the outbox")
            assertFalse(state.isSeedCompleted(scope), "a failed seed must not mark the scope seeded")
        }

    @Test
    fun `a contributor that cannot read its documents leaves the scope unmarked`() =
        runTest {
            // Reading the documents can fail — a broken table, a closed database.
            // The seed fails, and what matters is what it did not do: it did not
            // mark the scope, so the next run tries again instead of finding a
            // scope that says there is nothing left to seed.
            val planner =
                SeedPlanner(
                    stateRepository = state,
                    enqueue = { entity ->
                        enqueued += entity.syncId
                        Result.success(Unit)
                    },
                    contributors =
                        listOf(
                            object : SeedContributor {
                                override val docType = DocType.Task

                                override suspend fun collect(): List<SyncableEntity> =
                                    throw IllegalStateException("the table is gone")
                            },
                        ),
                )

            val result = planner.plan(scope)

            assertTrue(result.isFailure, "a contributor that cannot read its documents fails the seed")
            assertTrue(enqueued.isEmpty(), "nothing is queued when the documents could not be read")
            assertFalse(state.isSeedCompleted(scope), "a failed read must not mark the scope seeded")
        }

    // ── Infrastructure ──────────────────────────────────────────────────────

    private fun planner(
        tasks: FakeTaskRepository,
        failing: Set<String> = emptySet(),
    ) = SeedPlanner(
        stateRepository = state,
        enqueue = { entity ->
            if (entity.syncId in failing) {
                Result.failure(AppError.Persistence("queue is full"))
            } else {
                enqueued += entity.syncId
                // The outbox coalesces per entity: delete-then-insert, never two rows.
                outbox.remove(entity.syncId)
                outbox[entity.syncId] = entity
                Result.success(Unit)
            }
        },
        // The planner is generic: it asks its contributors for the documents they
        // own. Which contributors the application runs is the bootstrap package's
        // decision, and it is asserted there.
        contributors =
            listOf(
                object : SeedContributor {
                    override val docType = DocType.Task

                    override suspend fun collect(): List<SyncableEntity> = tasks.observeAll().firstOrNull().orEmpty()
                },
            ),
    )

    private fun task(id: String) =
        Task(
            id = TaskId.fromString(id),
            title = "task $id",
            userId = TestUsers.DEFAULT,
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )

    /** A contributor that holds one document and says which one. */
    private fun contributor(
        docType: DocType,
        syncId: String,
        entityDocType: DocType = docType,
    ): SeedContributor =
        object : SeedContributor {
            override val docType: DocType = docType

            override suspend fun collect(): List<SyncableEntity> =
                listOf(
                    object : SyncableEntity {
                        override val syncId: String = syncId
                        override val docType: DocType = entityDocType
                        override val syncServerVersion: Long = 0
                        override val syncHlc: Hlc? = null

                        override fun toJson() = kotlinx.serialization.json.JsonObject(emptyMap())
                    },
                )
        }
}
