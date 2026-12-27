package com.singularity.todo.core.work

import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.IOException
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
 * The mapping is a `when` over three outcomes, and every branch is a promise: a failure
 * that may still succeed is retried under the cap, a skipped job is a success, and a
 * cancellation is neither. The promises are invisible in the code and expensive when
 * broken — a failure that is not retried drops the work on the floor, and a cancellation
 * that is turned into a failure makes the scheduler retry work that has already been
 * stopped.
 *
 * ## Why the successor is armed *before* the work
 *
 * The worker arms the successor of a schedule before it runs the job. A job that fails
 * for good therefore leaves the schedule armed: the registration of a work item that
 * failed is deleted by the backend, and a schedule that lived in that registration would
 * die with it. The test below proves the order, because the order is the whole point.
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
    fun `a failed job is a retry under the attempt cap`() =
        runTest {
            val result =
                worker(job(JobOutcome.Failed(IllegalStateException("the network is down"))))
                    .doWork(null, WorkerEnvironment())

            val retry = assertIs<WorkerResult.Retry>(result)
            assertEquals(MAX_ATTEMPTS, retry.attemptCap)
            assertEquals(RETRY_DELAY_MS, retry.delayMs)
        }

    @Test
    fun `a thrown exception is a retry, not a crash of the scheduler`() =
        runTest {
            // An `IOException` is not a `RuntimeException`, and the worker must not draw
            // the line there: it becomes the same retry a reported failure becomes.
            val throwing =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = true

                    override suspend fun run(): JobOutcome = throw IOException("the host is offline")
                }

            val result = worker(throwing).doWork(null, WorkerEnvironment())

            assertIs<WorkerResult.Retry>(result)
            assertTrue(
                reported.any { it.second == "background_job.failed" },
                "the failure of the job was not reported: $reported",
            )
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
                reported.none { it.second == "background_job.failed" },
                "a cancellation was reported as a failure: $reported",
            )
        }

    @Test
    fun `the successor is armed before the work runs`() =
        runTest {
            val order = mutableListOf<String>()
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        order += "work"
                        return JobOutcome.Success
                    }
                }

            worker(job, onSuccessorArmed = { _, _ -> order += "successor" })
                .doWork(null, WorkerEnvironment())

            assertEquals(listOf("successor", "work"), order, "the successor was not armed before the work")
        }

    @Test
    fun `the worker decodes the schedule it was armed with`() =
        runTest {
            var seen: JobSchedulePayload? = null
            val worker =
                worker(job(JobOutcome.Success)) { _, payload -> seen = payload }

            val payload = JobSchedulePayload(JobSchedule.Daily(3, 15), boundaryEpochMillis = 1_700_000_000_000L)
            worker.doWork(JobSchedulePayloadCodec.encode(payload), WorkerEnvironment())

            assertEquals(payload, seen, "the payload did not reach the worker")
        }
}
