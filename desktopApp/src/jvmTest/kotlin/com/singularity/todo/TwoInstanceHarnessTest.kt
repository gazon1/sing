package com.singularity.todo

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.SyncApiClient
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.sync.SyncStateRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.helpers.TwoInstanceHarness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Two app instances, two databases, one server.
 *
 * These are the two facts every desktop sync carrier rests on, and neither of
 * them could be shown by a single instance:
 *
 * - the instances do **not** share a database, so a row written on one is not
 *   on the other;
 * - they do share a **server**, so a change pushed by one is seen by the other.
 *
 * The carriers that follow build on the same harness; this class is the proof
 * that the harness is wired the way they need it.
 *
 * @see com.singularity.todo.test.helpers.TwoInstanceHarness
 */
@Tag("slow")
@Tag("slow:data")
class TwoInstanceHarnessTest {
    /**
     * A row written on instance A is invisible to instance B.
     *
     * The two database files are asserted first: if the instances shared one
     * file, the absence below would prove nothing — the row would simply not
     * have been written yet.
     */
    @Test
    fun `a row written on one instance is absent from the other instance's database`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                assertNotEquals(
                    harness.instanceA.databasePath,
                    harness.instanceB.databasePath,
                    "the two instances must not open the same database file",
                )
                // The paths are strings the harness built. These two say the graphs
                // actually use those files rather than the in-memory fake.
                assertSame(
                    harness.instanceA.database,
                    harness.instanceA.koin.get<AppDatabase>(),
                    "instance A's graph must resolve A's Room database",
                )
                assertSame(
                    harness.instanceB.database,
                    harness.instanceB.koin.get<AppDatabase>(),
                    "instance B's graph must resolve B's Room database",
                )

                val taskId = TaskId("two-instance-task")
                val userA =
                    harness.instanceA.koin
                        .get<ProfileAwareCurrentUser>()
                        .scopedUserId.value
                val userB =
                    harness.instanceB.koin
                        .get<ProfileAwareCurrentUser>()
                        .scopedUserId.value
                // Repository reads are owner-scoped. Unless both instances scope to
                // the same user, B's null below also happens when the two graphs share
                // one file, so the assertion would prove nothing.
                assertEquals(userA, userB, "both instances must scope to the same user")
                val userId = userA
                val written =
                    harness.instanceA.koin.get<TaskRepository>().create(
                        Task(
                            id = taskId,
                            title = "Written on A",
                            description = null,
                            userId = userId,
                            createdAt = Clock.System.now(),
                            updatedAt = Clock.System.now(),
                        ),
                    )
                assertTrue(written.isSuccess, "the write on instance A failed: ${written.exceptionOrNull()}")

                assertNotNull(
                    harness.instanceA.koin
                        .get<TaskRepository>()
                        .get(taskId),
                    "instance A must see the row it wrote",
                )
                assertNull(
                    harness.instanceB.koin
                        .get<TaskRepository>()
                        .get(taskId),
                    "instance B must not see a row written on instance A",
                )
            }
        }

    /**
     * A change pushed by instance A is pulled by instance B.
     *
     * Both instances act as the same account — a sync is a conversation between
     * two devices of one account — and the event crosses the server rather than
     * a direct call from A to B.
     */
    @Test
    fun `a change pushed on one instance is retrieved by the other instance's client`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                assertEquals(
                    harness.instanceA.account,
                    harness.instanceB.account,
                    "both instances must act as the same account",
                )
                assertNotSame(
                    harness.instanceA.syncClient,
                    harness.instanceB.syncClient,
                    "the instances must not share a client object",
                )
                // The push and pull below go through the graphs, not the handles the
                // harness handed out. If the SyncApiClient override ever stopped
                // winning, these two assertions fail instead of the test staying green
                // while both graphs talk to the production transport.
                assertSame(
                    harness.instanceA.syncClient,
                    harness.instanceA.koin.get<SyncApiClient>(),
                    "instance A's graph must resolve the shared server's client",
                )
                assertSame(
                    harness.instanceB.syncClient,
                    harness.instanceB.koin.get<SyncApiClient>(),
                    "instance B's graph must resolve the shared server's client",
                )

                // A patch is a set of field operations under a clock: the server
                // owns the row's identity and counts, and it merges what a
                // patch names field by field. A patch without a clock and
                // without an operation is refused — there is nothing to order
                // and nothing to write.
                val patch =
                    DeltaPatch(
                        patchId = "patch-1",
                        entityId = "task-1",
                        entityType = DocType.Task,
                        baseVersion = 0L,
                        hlc = Hlc.of(1_000L, 0, "device-a"),
                        ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Written on A"))),
                    )
                val response =
                    harness.instanceA.koin.get<SyncApiClient>().batchPush(
                        BatchPushRequest(
                            deviceId = "device-a",
                            profileId = "profile-1",
                            patches = listOf(patch),
                        ),
                    )
                assertTrue(response.results.single().ok, "the push must be accepted by the server")

                val events =
                    harness.instanceB.koin
                        .get<SyncApiClient>()
                        .getEventsSince(0L)
                assertEquals(1, events.size, "instance B must pull exactly the event instance A pushed")
                assertEquals("task-1", events.single().entityId)
            }
        }

    /**
     * A change pushed on one instance lands in the other instance's own rows.
     *
     * The row is written where the pull happens: the receiving instance's
     * database, through the app's own pull path. The pushing instance is left
     * with nothing, because it never wrote the row — it pushed a change, and a
     * push is not a row.
     *
     * The pull is asked for, not waited for: nothing in the harness polls, so
     * what the instance holds afterwards is decided by the test.
     */
    @Test
    fun `a change pushed on one instance lands in the other instance's rows`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val taskId = TaskId("pulled-task")
                val task =
                    Task(
                        id = taskId,
                        title = "Pushed on A",
                        description = null,
                        userId = UserId(harness.instanceA.account),
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now(),
                    )

                val response =
                    harness.instanceA.syncClient.batchPush(
                        BatchPushRequest(
                            deviceId = "device-a",
                            profileId = ProfileId.default.value,
                            patches = listOf(taskPatch(task)),
                        ),
                    )
                assertTrue(response.results.single().ok, "the push must be accepted by the server")

                harness.instanceB.pull()

                val onB =
                    assertNotNull(
                        harness.instanceB.tasks.get(taskId),
                        "the pushed task must reach the receiving instance's own rows",
                    )
                assertEquals(task.title, onB.title)
                assertNull(
                    harness.instanceA.tasks.get(taskId),
                    "the pushing instance must not hold the row it pushed",
                )
            }
        }

    @Test
    fun `conflicting patches converge on both instances and replay preserves the rows and cursor`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val a = harness.instanceA
                val b = harness.instanceB
                val taskId = TaskId("conflicting-task")
                val task =
                    Task(
                        id = taskId,
                        title = "Original",
                        description = null,
                        userId = UserId(a.account),
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now(),
                    )
                val original = taskPatch(task)
                val profileId = ProfileId.default.value
                val created =
                    a.syncClient.batchPush(
                        BatchPushRequest(deviceId = "device-a", profileId = profileId, patches = listOf(original)),
                    )
                assertTrue(created.results.single().ok)
                a.pull()
                b.pull()
                assertEquals("Original", a.tasks.get(taskId)?.title)
                assertEquals("Original", b.tasks.get(taskId)?.title)

                // Both edits start from the same version. The older title arrives last,
                // while its description is newer than the original description.
                val newer =
                    original.copy(
                        patchId = "newer-title",
                        baseVersion = 1L,
                        hlc = Hlc.of(3_000L, 0, "device-a"),
                        ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Newer title"))),
                    )
                val older =
                    original.copy(
                        patchId = "older-title-and-description",
                        baseVersion = 1L,
                        hlc = Hlc.of(2_000L, 0, "device-b"),
                        ops =
                            listOf(
                                FieldChange("title", FieldOp.SET, JsonPrimitive("Older title")),
                                FieldChange("description", FieldOp.SET, JsonPrimitive("Description from B")),
                            ),
                    )
                assertTrue(
                    a.syncClient
                        .batchPush(
                            BatchPushRequest(deviceId = "device-a", profileId = profileId, patches = listOf(newer)),
                        ).results
                        .single()
                        .ok,
                )
                assertTrue(
                    b.syncClient
                        .batchPush(
                            BatchPushRequest(deviceId = "device-b", profileId = profileId, patches = listOf(older)),
                        ).results
                        .single()
                        .ok,
                )
                a.pull()
                b.pull()

                val onA = assertNotNull(a.tasks.get(taskId))
                val onB = assertNotNull(b.tasks.get(taskId))
                assertEquals("Newer title", onA.title)
                assertEquals("Description from B", onA.description)
                assertEquals(onA.title, onB.title)
                assertEquals(onA.description, onB.description)

                // Simulate process death after applying events but before committing the cursor.
                // The existing server delivers the same events again through the normal pull path.
                val state = b.koin.get<SyncStateRepository>()
                val scope = SyncScope(b.account, profileId)
                val cursor = state.get(scope).lastLsn
                assertTrue(cursor > 0)
                state.setLastLsn(scope, 0L)
                b.pull()

                assertEquals(cursor, state.get(scope).lastLsn)
                val replayed = assertNotNull(b.tasks.get(taskId))
                assertEquals(onB.title, replayed.title)
                assertEquals(onB.description, replayed.description)
                assertEquals(
                    listOf(taskId),
                    b.tasks
                        .observeAll()
                        .first()
                        .map { it.id },
                )
            }
        }

    /**
     * The patch that carries a task to the server.
     *
     * The whole task travels, minus the four fields the server owns: the id is
     * the row's key, the owner comes from the session, and the version and the
     * clock are the server's and the writer's.
     */
    private fun taskPatch(task: Task): DeltaPatch =
        DeltaPatch(
            patchId = "patch-${task.id.value}",
            entityId = task.id.value,
            entityType = DocType.Task,
            baseVersion = 0L,
            hlc = Hlc.of(1_000L, 0, "device-a"),
            ops =
                task
                    .toJson()
                    .filterKeys { it !in SERVER_OWNED_FIELDS }
                    .map { (field, value) -> FieldChange(field, FieldOp.SET, value) },
        )

    /**
     * A restart is the same application, opened again.
     *
     * The file is the same one — that is what makes it a restart and not a
     * second application — and the new graph really works on it: the row the
     * first graph wrote is still there, read through the new one. The old
     * graph is closed, because a graph that outlived its database would keep
     * answering with rows nobody can write to any more.
     */
    @Test
    fun `a restart keeps the database file and what is in it`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceA = harness.instanceA
                val path = deviceA.databasePath
                val database = deviceA.database
                val koin = deviceA.koin

                val taskId = TaskId("restart-task")
                deviceA.tasks
                    .create(
                        Task(
                            id = taskId,
                            title = "Written before the restart",
                            description = null,
                            userId = UserId(deviceA.account),
                            createdAt = Clock.System.now(),
                            updatedAt = Clock.System.now(),
                        ),
                    ).getOrThrow()

                val restarted = harness.restart(deviceA)

                assertEquals(path, restarted.databasePath, "the restart opens the same file")
                assertNotSame(koin, restarted.koin, "the restart builds a new graph")
                assertDatabaseClosed(database, "the old database is closed")
                assertNotNull(
                    restarted.tasks.get(taskId),
                    "the new graph reads the file the old graph wrote",
                )
            }
        }

    /**
     * A restart keeps the queue.
     *
     * The queue is in the database, so it survives the restart like any other
     * row — and a restart that lost it would lose the user's work, which is
     * the one thing a restart may not do.
     */
    @Test
    fun `a restart keeps the changes that are waiting to be sent`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceA = harness.instanceA
                deviceA.connection.online = false

                deviceA.tasks
                    .create(
                        Task(
                            id = TaskId("restart-queued"),
                            title = "Queued before the restart",
                            description = null,
                            userId = UserId(deviceA.account),
                            createdAt = Clock.System.now(),
                            updatedAt = Clock.System.now(),
                        ),
                    ).getOrThrow()
                assertEquals(1, deviceA.pendingChanges(), "the change is waiting to be sent")

                val restarted = harness.restart(deviceA)

                assertEquals(
                    1,
                    restarted.pendingChanges(),
                    "the queue lives in the database, so the restart keeps it",
                )
            }
        }

    /**
     * A restart that cannot rebuild leaves nothing open behind it.
     *
     * The old instance is closed before the new one is built, so a build that
     * fails cannot leave the old graph and its database open on the side —
     * holding a file that is about to be thrown away.
     */
    @Test
    fun `a restart that cannot rebuild leaves the old instance closed`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceA = harness.instanceA
                val database = deviceA.database

                // The file the instance works on is replaced by a directory of
                // the same name: the new graph cannot open it.
                val path = File(deviceA.databasePath)
                assertTrue(path.delete(), "the database file must be there to be replaced")
                assertTrue(path.mkdirs(), "the directory must be there instead")

                assertFailsWith<Exception> {
                    harness.restart(deviceA)
                }

                assertDatabaseClosed(
                    database,
                    "the old database is closed even though the rebuild failed",
                )
            }
        }

    /**
     * A profile switch that fails does not leave the pull waiting at the gate.
     *
     * The gate holds a pull inside the server so a device-side action can
     * happen while that pull is in flight. If the action fails and the gate is
     * not released, the pull waits for ever — and the failure that caused it
     * is swallowed by the hang it left behind: the scenario does not fail, it
     * stops.
     *
     * So the pull that was waiting is released whatever happened, and it goes
     * through.
     */
    @Test
    fun `a failed profile switch releases the pull it was holding`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceB = harness.instanceB

                // The pull waits at the gate, and the switch that follows is
                // expected to fail. What matters is that the failure does not
                // leave the pull waiting: the gate is released on the way out
                // of the critical section, whatever happened inside it.
                val gate = harness.server.pausePulls()
                val pulling = async { deviceB.pull() }
                try {
                    gate.awaitPull()
                    assertFailsWith<IllegalStateException> {
                        // A profile that does not exist: the switch cannot happen.
                        deviceB.switchToProfile(ProfileId.fromString("no-such-profile"))
                    }
                } finally {
                    gate.release()
                }

                // The pull went through: the gate did not hold it for ever.
                val outcome =
                    withContext(Dispatchers.Default) {
                        withTimeout(30.seconds) {
                            pulling.await()
                        }
                    }
                assertNotNull(outcome, "the pull finished once the gate was released")
            }
        }

    /**
     * Closing the harness closes everything it opened.
     *
     * Both graphs, both databases, and the temporary directory they lived in:
     * a harness that left a database open would hold a file that nothing can
     * clean up, and one that left the directory would leave the rows behind
     * for the next test to find.
     */
    @Test
    fun `closing the harness closes both graphs and both databases and removes the files`() =
        runTest {
            val harness = TwoInstanceHarness.start()
            val pathA = harness.instanceA.databasePath
            val pathB = harness.instanceB.databasePath
            val databaseA = harness.instanceA.database
            val databaseB = harness.instanceB.database

            harness.close()

            assertDatabaseClosed(databaseA, "instance A's database is closed")
            assertDatabaseClosed(databaseB, "instance B's database is closed")
            assertFalse(File(pathA).exists(), "instance A's file is gone with the directory")
            assertFalse(File(pathB).exists(), "instance B's file is gone with the directory")
            assertFailsWith<Exception> {
                harness.instanceA.koin.get<SyncApiClient>()
            }
        }

    private companion object {
        /** The fields the server owns: a patch that names one of them is refused whole. */
        val SERVER_OWNED_FIELDS = setOf("id", "userId", "serverVersion", "hlc")
    }

    /**
     * Asserts that the database is closed.
     *
     * Room 3 has no `isOpen` to read, so the closed state is observed the way a
     * caller meets it: the next query on the database fails, because the
     * database answers nothing any more.
     */
    private suspend fun assertDatabaseClosed(
        database: AppDatabase,
        message: String,
    ) {
        val failure =
            assertFailsWith<IllegalStateException> {
                database.profileDao().getById("closed-database-probe")
            }
        assertEquals("Database is closed", failure.message, message)
    }
}
