package com.singularity.todo.core.work

import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The outcome mapping of the desktop worker, and the one failure that is not a failure.
 *
 * ## Why the mapping is worth its own test
 *
 * The mapping is four lines of `when`, and every one of them is a promise: a failure that
 * may still succeed is retried, a failure that cannot is terminal, and a skipped job is a
 * success. The promises are invisible in the code and expensive when broken — a terminal
 * failure that is retried burns the user's battery to learn the same answer four times,
 * and a retryable failure that is terminal drops the work on the floor.
 *
 * ## Why cancellation is in this file
 *
 * A cancelled job is not a failed job. `runCatching` would turn the cancellation into a
 * `Result.failure`, the worker would report it as a failure, and the scheduler would
 * retry work that has already been stopped. So the worker's body runs the job through
 * `runCatchingCancellable`, which re-throws a `CancellationException`, and this test is
 * the proof: the cancellation propagates, and the crash reporter is not called — a
 * cancellation is not a crash.
 */
@Tag("fast")
class KmpWorkManagerJobWorkerTest {
    private val reported = mutableListOf<Pair<Throwable, String>>()

    private val crashReporter =
        object : CrashReportingPort {
            override fun report(
                error: Throwable,
                issueKey: String,
            ) {
                reported += error to issueKey
            }

            override fun addBreadcrumb(message: String) = Unit
        }

    private fun worker(
        job: BackgroundJob,
        onSuccessorArmed: (String, JobSchedulePayload) -> Unit = { _, _ -> },
    ) = KmpWorkManagerJobWorker(
        job = job,
        armSuccessor = { id, payload -> onSuccessorArmed(id, payload) },
        crashReporter = crashReporter,
    )

    private fun job(outcome: JobOutcome) =
        object : BackgroundJob {
            override val id: String = "sync-push"
            override val requiresNetwork: Boolean = false

            override suspend fun run(): JobOutcome = outcome
        }

    @Test
    fun `a successful job is a success`() =
        runTest {
            val result = worker(job(JobOutcome.Success)).doWork(null, WorkerEnvironment())

            assertIs<WorkerResult.Success>(result)
        }

    @Test
    fun `a skipped job is a success`() =
        runTest {
            // "Auto backup is disabled" is not an error. A failure here would make the
            // scheduler retry a decision that will not change on the next attempt.
            val result = worker(job(JobOutcome.Skipped("nothing to do"))).doWork(null, WorkerEnvironment())

            assertIs<WorkerResult.Success>(result)
        }

    @Test
    fun `a retryable failure is a retry with the attempt cap`() =
        runTest {
            val result =
                worker(job(JobOutcome.Failed(IllegalStateException("the network is down"))))
                    .doWork(null, WorkerEnvironment())

            val retry = assertIs<WorkerResult.Retry>(result)
            assertEquals(MAX_ATTEMPTS, retry.attemptCap)
            assertEquals(RETRY_DELAY_MS, retry.delayMs)
        }

    @Test
    fun `a permanent failure is terminal`() =
        runTest {
            val result =
                worker(job(JobOutcome.FailedPermanently(IllegalStateException("the server refused"))))
                    .doWork(null, WorkerEnvironment())

            assertIs<WorkerResult.Failure>(result)
        }

    @Test
    fun `a cancellation propagates and is not reported as a failure`() =
        runTest {
            val cancelled =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome = throw CancellationException("the work was stopped")
                }

            assertFailsWith<CancellationException> {
                worker(cancelled).doWork(null, WorkerEnvironment())
            }

            assertTrue(
                reported.isEmpty(),
                "a cancellation was reported as a failure: $reported",
            )
        }

    @Test
    fun `the successor is armed before the work runs`() =
        runTest {
            // The order is the whole point of the chain: a crash in the middle of the
            // job must not end the schedule, so the successor is armed first.
            var armed = false
            var armedBeforeTheWork = false
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        armedBeforeTheWork = armed
                        return JobOutcome.Success
                    }
                }

            worker(job) { _, _ -> armed = true }.doWork(null, WorkerEnvironment())

            assertTrue(armedBeforeTheWork, "the work ran before its successor was armed")
        }
}
