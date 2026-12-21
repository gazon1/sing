package com.singularity.todo.feature.flows.sync

import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.helpers.TwoInstanceHarness
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Clock

/**
 * Covers `SYNC-OFFLINE-01` — see
 * `scripts/src/traceability/scenarios/sync/offline/SYNC-OFFLINE-01.yaml`.
 *
 * The scenario is about work done with no network: the changes queue up, the
 * queue survives a restart, and the queue drains when the connection returns.
 * The last step is the one that is easy to get wrong: a connection that comes
 * and goes leaves the client unsure whether its work landed, and a retry that
 * is answered twice must not make a second task on the other device.
 *
 * The connection is the harness's seam (SwitchableSyncApiClient): offline
 * means the request never leaves, and flapping means the request reaches the
 * server and the answer is lost. Nothing here waits for a timer: every cycle
 * is asked for.
 */
@Tag("slow")
class SyncOffline01ScenarioTest {
    @Test
    @DisplayName("SYNC-OFFLINE-01 Changes made offline survive a restart and drain when the connection returns")
    fun changes_made_offline_survive_a_restart_and_drain_when_the_connection_returns() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceA = harness.instanceA
                val deviceB = harness.instanceB

                // ── The network is off ───────────────────────────────────────────
                deviceA.connection.online = false

                val first = createTask(deviceA.tasks, "offline-1")
                val second = createTask(deviceA.tasks, "offline-2")
                val third = createTask(deviceA.tasks, "offline-3")
                rename(deviceA.tasks, first, "offline-1, changed")
                rename(deviceA.tasks, second, "offline-2, changed")
                deviceA.tasks.delete(third).getOrThrow()

                assertEquals(
                    3,
                    deviceA.pendingChanges(),
                    "the three changes are waiting to be pushed",
                )

                // ── The app restarts, still offline ──────────────────────────────
                val restarted = harness.restart(deviceA)
                assertEquals(
                    3,
                    restarted.pendingChanges(),
                    "the queue lives in the database, so the restart keeps it",
                )

                // ── The connection comes back ───────────────────────────────────
                restarted.connection.online = true
                restarted.pull()
                assertEquals(
                    0,
                    restarted.pendingChanges(),
                    "the queue drains to zero once the connection is back",
                )

                // ── The other device has each change once ───────────────────────
                deviceB.pull()
                assertEquals("offline-1, changed", deviceB.tasks.get(first)?.title)
                assertEquals("offline-2, changed", deviceB.tasks.get(second)?.title)
                assertNotNull(
                    deviceB.tasks.get(third)?.archivedAt,
                    "the deletion reaches the other device as the row's own state",
                )
                assertEquals(
                    2,
                    deviceB.tasks
                        .observeAll()
                        .first()
                        .size,
                    "the deleted task is not an open task on the other device",
                )

                // ── A connection that comes and goes ────────────────────────────
                //
                // The answer of every call is lost: the server has the work, and
                // the device never hears about it, so the work is queued again.
                val fourth = createTask(restarted.tasks, "flapping-1")
                val fifth = createTask(restarted.tasks, "flapping-2")
                val sixth = createTask(restarted.tasks, "flapping-3")
                rename(restarted.tasks, fourth, "flapping-1, changed")
                rename(restarted.tasks, fifth, "flapping-2, changed")
                restarted.tasks.delete(sixth).getOrThrow()
                assertEquals(3, restarted.pendingChanges(), "the three changes are waiting again")

                restarted.connection.failEveryNth = 1
                restarted.pull()
                assertEquals(
                    3,
                    restarted.pendingChanges(),
                    "a lost answer leaves the work queued: the device cannot know it landed",
                )

                // The connection settles down and the retry goes through.
                restarted.connection.failEveryNth = null
                restarted.pull()
                assertEquals(0, restarted.pendingChanges(), "the retry drains the queue")

                deviceB.pull()
                assertEquals("flapping-1, changed", deviceB.tasks.get(fourth)?.title)
                assertEquals("flapping-2, changed", deviceB.tasks.get(fifth)?.title)
                assertEquals(
                    4,
                    deviceB.tasks
                        .observeAll()
                        .first()
                        .size,
                    "the flapping connection produced no duplicated task on the second device",
                )
                assertEquals(
                    6,
                    restarted.syncClient.getEventsSince(0L).size,
                    "the retry was answered from the server's own memory, so no second event was recorded",
                )
            }
        }

    /** Creates a task under the instance's own user and returns its id. */
    private suspend fun createTask(
        repository: TaskRepository,
        title: String,
    ): TaskId {
        val id = TaskId("sync-offline-01-$title")
        repository
            .create(
                Task(
                    id = id,
                    title = title,
                    description = null,
                    userId = repository.currentUserId(),
                    createdAt = Clock.System.now(),
                    updatedAt = Clock.System.now(),
                ),
            ).getOrThrow()
        return id
    }

    /** Changes the title of a task the instance holds. */
    private suspend fun rename(
        repository: TaskRepository,
        id: TaskId,
        title: String,
    ) {
        val task = assertNotNull(repository.get(id), "the task must be there to be renamed")
        repository.update(task.copy(title = title)).getOrThrow()
    }
}
