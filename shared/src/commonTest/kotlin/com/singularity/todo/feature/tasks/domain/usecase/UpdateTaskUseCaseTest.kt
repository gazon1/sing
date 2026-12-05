package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeTaskRepository
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Covers the read-modify-write in [UpdateTaskUseCase].
 *
 * Both tests drive the same window: one write is held open while a second starts, which is
 * what the task detail screen does whenever a debounced title write overlaps an entity edit.
 * The order is set by a gate, never by a sleep.
 *
 * The window is held open *inside* the write: the repository reads the row and writes it in
 * one critical section, and the gate is in that section — so the second caller cannot get
 * past it. That is the property the use case inherited from the repository, and the property
 * this test checks.

 * ## What this test is, and is not
 *
 * This is a **caller-level** test: it shows that the caller hands over a *change* and
 * never reads the row to decide what to write, and that the write it asks for does not
 * overlap another write. It runs against [FakeTaskRepository], so what it proves about
 * the ordering is a property of the fake. The production property — the read is inside
 * the transaction that writes it — is proved against a real database in
 * `TaskRepositoryAtomicWriteTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Use cases")
class UpdateTaskUseCaseTest {
    private val now: Instant = Instant.parse("2026-01-15T12:00:00Z")
    private val userId = UserId("test-user")

    private fun task() =
        Task(
            id = TaskId("t1"),
            title = "Original",
            priority = TaskPriority.None,
            createdAt = now,
            updatedAt = now,
            userId = userId,
        )

    /**
     * A repository whose first write is held open inside the write itself.
     *
     * The gate is inside the repository's critical section, so the second write waits for
     * it — the way a second writer waits for the database's one write connection.
     */
    private class GatedTaskRepository : FakeTaskRepository() {
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()

        /** How many writes reached the critical section. */
        var writes = 0
            private set

        init {
            writeHook = {
                writes++
                if (writes == 1) {
                    writeStarted.complete(Unit)
                    releaseWrite.await()
                }
            }
        }
    }

    @Test
    fun `two concurrent updates keep both fields`() =
        runTest {
            val repo = GatedTaskRepository()
            repo.seed(task())
            val useCase = UpdateTaskUseCase(repo, FakeClock(now))

            val settingPriority = launch { useCase(TaskId("t1")) { it.copy(priority = TaskPriority.High) } }
            repo.writeStarted.await()

            val renaming = launch { useCase(TaskId("t1")) { it.copy(title = "Renamed") } }
            // Let the second caller reach the write. Without the boundary it reads and writes now.
            runCurrent()

            assertEquals(
                1,
                repo.writes,
                "the second write must wait for the first, not race it",
            )

            repo.releaseWrite.complete(Unit)
            settingPriority.join()
            renaming.join()

            val stored = repo.tasks.value["t1"]
            assertEquals(TaskPriority.High, stored?.priority, "the first update must survive")
            assertEquals("Renamed", stored?.title, "the second update must survive")
        }

    @Test
    fun `a transform sees what the update before it wrote`() =
        runTest {
            val repo = GatedTaskRepository()
            repo.seed(task())
            val useCase = UpdateTaskUseCase(repo, FakeClock(now))

            val settingPriority = launch { useCase(TaskId("t1")) { it.copy(priority = TaskPriority.High) } }
            repo.writeStarted.await()

            var sawPriority: TaskPriority? = null
            val renaming =
                launch {
                    useCase(TaskId("t1")) {
                        sawPriority = it.priority
                        it.copy(title = "Renamed")
                    }
                }
            runCurrent()
            repo.releaseWrite.complete(Unit)
            settingPriority.join()
            renaming.join()

            assertTrue(
                sawPriority == TaskPriority.High,
                "the second read must see the first write, not the row it read before it",
            )
        }
}
