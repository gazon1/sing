package com.singularity.todo.feature.tasks.domain

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.test.fakes.FakeTaskRepository
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The fake's write boundary: what counts as a nested write, and what does not.
 *
 * ## Why this is a test of its own
 *
 * The fake holds its writes with a lock and marks the coroutine that holds it
 * with a context element. A context element is inherited, so a **child
 * coroutine** of a write carries the mark as well — and a write made there is
 * not a nested write but a second writer that happens to run inside the first
 * one's critical section. Such a write takes no lock of its own, and its
 * failure rolls back a write it never joined.
 *
 * The fake therefore refuses a write that comes from another coroutine, and
 * this test says that it does. A fake that quietly accepts the write cannot
 * fail a test that production would fail.
 *
 * The second test is the same idea on the other side of the boundary: a
 * decision that changes the series of the task it is about is refused, because
 * the membership of a series is the repository's to decide.
 *
 * The tests in between are about the *ownership* of the write: a write that
 * comes from a child coroutine is refused even when the child entered a
 * non-cancellable section — inside the section the child's current job is the
 * root `NonCancellable` job, and a second writer must not get in through that
 * door.
 *
 * The test after them keeps the callback honest: the callback is the one place
 * where a nested write is expected, and a child coroutine the callback starts
 * is not that place. The child inherits the marker, and a marker that is
 * inherited says nothing about ownership on its own.
 *
 * The two tests after that one close the door the child has left open: a child
 * that detaches itself from the job hierarchy — by entering a non-cancellable
 * section — looks exactly like the callback's own section does, and the write
 * it makes is refused rather than mistaken for a savepoint. The same goes for a
 * child that detaches itself outright: the write it makes cannot be attributed
 * to the write it is nested in, and it is refused.
 *
 * The write in a non-cancellable section of the callback itself is refused for
 * the same reason. The public job API does not link a root job to the
 * coroutine that created it, so the fake cannot tell that continuation from
 * one a coroutine the callback started produced — and it fails closed on both
 * rather than guess which one it is. When the section returns, the callback's
 * own job is restored, and a write made then is a write of the callback again.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Tasks")
class FakeTaskRepositoryWriteBoundaryTest {
    private val now: Instant = Instant.parse("2026-01-15T12:00:00Z")
    private val userId = UserId("test-user")
    private val seriesId = TaskSeriesId("series-1")

    private fun task(
        id: String = "t1",
        title: String = "Pay the rent",
        series: TaskSeriesId? = null,
    ) = Task(
        id = TaskId(id),
        title = title,
        seriesId = series,
        createdAt = now,
        updatedAt = now,
        userId = userId,
    )

    @Test
    fun `a write in a child coroutine of a write is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())
            val childWrite = CompletableDeferred<Result<Task>>()

            // The hook runs inside the write — the critical section. A write made
            // in a child coroutine of the hook is a second writer, not a savepoint.
            repo.writeHook = {
                coroutineScope {
                    launch {
                        childWrite.complete(
                            repo.updateWith(TaskId("t1")) { it.copy(title = "written by the child") },
                        )
                    }
                }
            }

            val written = repo.updateWith(TaskId("t1")) { it.copy(title = "written by the writer") }

            val child = childWrite.await()
            assertTrue(
                child.isFailure,
                "the write in the child coroutine is refused — it is a second writer, not a savepoint",
            )
            assertTrue(
                child.exceptionOrNull() is IllegalStateException,
                "the refusal says what it is: ${child.exceptionOrNull()}",
            )
            assertTrue(
                child.exceptionOrNull()?.message?.contains("second writer") == true,
                "the refusal names the reason: ${child.exceptionOrNull()?.message}",
            )
            assertTrue(written.isSuccess, "the write that owns the critical section still landed")
            assertEquals(
                "written by the writer",
                repo.tasks.value["t1"]?.title,
                "the refused write changed nothing",
            )
        }

    @Test
    fun `a write in a child coroutine of a non-cancellable section is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())
            val childWrite = CompletableDeferred<Result<Task>>()

            // The non-cancellable section replaces the job of the coroutine that
            // enters it. A write from there is still a second writer, and the
            // section must not make it look like a nested write.
            repo.writeHook = {
                withContext(NonCancellable) {
                    coroutineScope {
                        launch {
                            childWrite.complete(
                                repo.updateWith(TaskId("t1")) { it.copy(title = "written by the child") },
                            )
                        }
                    }
                }
            }

            val written = repo.updateWith(TaskId("t1")) { it.copy(title = "written by the writer") }

            val child = childWrite.await()
            assertTrue(
                child.isFailure,
                "the write in the child coroutine is refused — it is a second writer, not a savepoint",
            )
            assertTrue(
                child.exceptionOrNull() is IllegalStateException,
                "the refusal says what it is: ${child.exceptionOrNull()}",
            )
            assertTrue(
                child.exceptionOrNull()?.message?.contains("second writer") == true,
                "the refusal names the reason: ${child.exceptionOrNull()?.message}",
            )
            assertTrue(written.isSuccess, "the write that owns the critical section still landed")
            assertEquals(
                "written by the writer",
                repo.tasks.value["t1"]?.title,
                "the refused write changed nothing",
            )
        }

    @Test
    fun `a write in a non-cancellable section of the callback is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())

            // A non-cancellable section replaces the job of the coroutine that
            // enters it: inside the section the current job is the root
            // `NonCancellable` job, and the job API does not link a root job to
            // the coroutine that created it. The fake cannot tell this
            // continuation from one a coroutine the callback started produced —
            // the two are the same thing to it — so it refuses both and fails
            // closed rather than guess.
            val result =
                repo.updateTaskOrSeries(
                    TaskId("t1"),
                    then = {
                        withContext(NonCancellable) {
                            repo
                                .updateWith(TaskId("t1")) { it.copy(title = "written by the nested write") }
                                .getOrThrow()
                        }
                    },
                ) { addressed, _ -> listOf(addressed) }

            assertTrue(result.isFailure, "the write that cannot be attributed is refused")
            assertTrue(
                result.exceptionOrNull() is IllegalStateException,
                "the refusal says what it is: ${result.exceptionOrNull()}",
            )
            assertTrue(
                result.exceptionOrNull()?.message?.contains("second writer") == true,
                "the refusal names the reason: ${result.exceptionOrNull()?.message}",
            )
            assertEquals(
                "Pay the rent",
                repo.tasks.value["t1"]?.title,
                "the refused write changed nothing",
            )
        }

    @Test
    fun `a write in a detached child of the callback is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())
            val detachedWrite = CompletableDeferred<Result<Task>>()

            // The child detaches itself from the job hierarchy: it replaces the
            // job of the coroutine that starts it, so it is a root job, and the
            // job API does not link a root job to the coroutine that created it.
            // The write it makes while the write is still open cannot be
            // attributed to that write — it is a second writer, not a savepoint —
            // and a write that cannot be attributed is refused.
            val result =
                repo.updateTaskOrSeries(
                    TaskId("t1"),
                    then = {
                        coroutineScope {
                            launch(NonCancellable) {
                                detachedWrite.complete(
                                    repo.updateWith(TaskId("t1")) { it.copy(title = "written by the detached child") },
                                )
                            }
                            // The callback waits for the detached child, so the
                            // write below is made while the write that owns the
                            // critical section is still open.
                            detachedWrite.await()
                        }
                    },
                ) { addressed, _ -> listOf(addressed) }

            val detached = detachedWrite.await()
            assertTrue(
                detached.isFailure,
                "the write in the detached child is refused — it is a second writer, not a savepoint",
            )
            assertTrue(
                detached.exceptionOrNull() is IllegalStateException,
                "the refusal says what it is: ${detached.exceptionOrNull()}",
            )
            assertTrue(
                detached.exceptionOrNull()?.message?.contains("second writer") == true,
                "the refusal names the reason: ${detached.exceptionOrNull()?.message}",
            )
            assertTrue(result.isSuccess, "the write that owns the critical section still landed")
            assertEquals(
                "Pay the rent",
                repo.tasks.value["t1"]?.title,
                "the refused write changed nothing",
            )
        }

    @Test
    fun `a write in a child coroutine of the callback is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())
            val childWrite = CompletableDeferred<Result<Task>>()

            // The callback the repository runs inside the write is the one place
            // where a nested write is expected — but only the callback itself. A
            // child coroutine the callback starts is a second writer: it inherits
            // the callback's marker, and the marker alone must not make it a
            // savepoint.
            val result =
                repo.updateTaskOrSeries(
                    TaskId("t1"),
                    then = {
                        coroutineScope {
                            launch {
                                childWrite.complete(
                                    repo.updateWith(TaskId("t1")) { it.copy(title = "written by the child") },
                                )
                            }
                        }
                    },
                ) { addressed, _ -> listOf(addressed) }

            val child = childWrite.await()
            assertTrue(
                child.isFailure,
                "the write in the child coroutine is refused — it is a second writer, not a savepoint",
            )
            assertTrue(
                child.exceptionOrNull() is IllegalStateException,
                "the refusal says what it is: ${child.exceptionOrNull()}",
            )
            assertTrue(
                child.exceptionOrNull()?.message?.contains("second writer") == true,
                "the refusal names the reason: ${child.exceptionOrNull()?.message}",
            )
            assertTrue(result.isSuccess, "the write that owns the critical section still landed")
            assertEquals(
                "Pay the rent",
                repo.tasks.value["t1"]?.title,
                "the refused write changed nothing",
            )
        }

    @Test
    fun `a write in a child of the callback that entered a non-cancellable section is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())
            val childWrite = CompletableDeferred<Result<Task>>()

            // The child of the callback enters a non-cancellable section: inside
            // the section its current job is the root `NonCancellable` job,
            // exactly like the job the callback's own section runs under. The job
            // hierarchy does not link a root job to the coroutine that created
            // it, so the write cannot be attributed — and a write that cannot be
            // attributed is refused rather than mistaken for a savepoint.
            val result =
                repo.updateTaskOrSeries(
                    TaskId("t1"),
                    then = {
                        coroutineScope {
                            launch {
                                childWrite.complete(
                                    withContext(NonCancellable) {
                                        repo
                                            .updateWith(TaskId("t1")) { it.copy(title = "written by the child") }
                                    },
                                )
                            }
                        }
                    },
                ) { addressed, _ -> listOf(addressed) }

            val child = childWrite.await()
            assertTrue(
                child.isFailure,
                "the write in the child coroutine is refused — it is a second writer, not a savepoint",
            )
            assertTrue(
                child.exceptionOrNull() is IllegalStateException,
                "the refusal says what it is: ${child.exceptionOrNull()}",
            )
            assertTrue(result.isSuccess, "the write that owns the critical section still landed")
            assertEquals(
                "Pay the rent",
                repo.tasks.value["t1"]?.title,
                "the refused write changed nothing",
            )
        }

    @Test
    fun `a write in a child of a child of the callback that entered a non-cancellable section is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())
            val childWrite = CompletableDeferred<Result<Task>>()

            // The same door one step further away: the grandchild of the callback
            // detaches itself from the job hierarchy as well, and the write it
            // makes is refused for the same reason.
            val result =
                repo.updateTaskOrSeries(
                    TaskId("t1"),
                    then = {
                        coroutineScope {
                            launch {
                                launch {
                                    childWrite.complete(
                                        withContext(NonCancellable) {
                                            repo
                                                .updateWith(TaskId("t1")) { it.copy(title = "written by the child") }
                                        },
                                    )
                                }
                            }
                        }
                    },
                ) { addressed, _ -> listOf(addressed) }

            val child = childWrite.await()
            assertTrue(
                child.isFailure,
                "the write in the child coroutine is refused — it is a second writer, not a savepoint",
            )
            assertTrue(
                child.exceptionOrNull() is IllegalStateException,
                "the refusal says what it is: ${child.exceptionOrNull()}",
            )
            assertTrue(result.isSuccess, "the write that owns the critical section still landed")
            assertEquals(
                "Pay the rent",
                repo.tasks.value["t1"]?.title,
                "the refused write changed nothing",
            )
        }

    @Test
    fun `a decision that changes the series of the addressed task is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task(series = seriesId))

            val result =
                repo.updateTaskOrSeries(TaskId("t1"), then = {}) { addressed, _ ->
                    listOf(addressed.copy(seriesId = TaskSeriesId("other")))
                }

            assertTrue(result.isFailure, "the decision that changes the membership is refused")
            assertEquals(
                seriesId,
                repo.tasks.value["t1"]?.seriesId,
                "the membership did not change",
            )
        }

    @Test
    fun `a decision that writes the addressed row twice is refused`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task())

            val result =
                repo.updateTaskOrSeries(TaskId("t1"), then = {}) { addressed, _ ->
                    listOf(addressed.copy(title = "first"), addressed.copy(title = "second"))
                }

            assertTrue(result.isFailure, "the duplicate row is refused before it is written")
            assertEquals("Pay the rent", repo.tasks.value["t1"]?.title, "the row stayed as it was")
        }

    @Test
    fun `updateWith refuses a transform that changes the addressed task ID`() =
        runTest {
            val repo = FakeTaskRepository()
            repo.seed(task(id = "t1"))
            repo.seed(task(id = "t2", title = "Other"))

            val result = repo.updateWith(TaskId("t1")) { task("t2", title = "Stolen") }

            assertTrue(result.isFailure, "the transform may not retarget the write")
            assertEquals("Pay the rent", repo.tasks.value["t1"]?.title, "the addressed task is unchanged")
            assertEquals("Other", repo.tasks.value["t2"]?.title, "the other task is unchanged")
        }
}
