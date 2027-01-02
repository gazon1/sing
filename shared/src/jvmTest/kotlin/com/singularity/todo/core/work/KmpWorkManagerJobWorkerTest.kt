package com.singularity.todo.core.work

import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The outcome mapping of the desktop worker, and the two cancellations that are not one.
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
 * retry work that has already been stopped. So the worker's body runs the job through a
 * `try`/`catch` that lets the cancellation through, and this test is the proof: the
 * cancellation propagates, and the crash reporter is not called — a cancellation is not
 * a crash.
 *
 * ## Why there are two cancellations here
 *
 * The cancellation the *application* asked for is a different thing: the user cancelled
 * the job, the work stopped, and the work item is over. It is answered as a success — a
 * failure would be retried, and the work the user cancelled would run again — while a
 * cancellation that came from the outside is propagated, because it is not the worker's
 * to swallow.
 */
@Tag("fast")
class KmpWorkManagerJobWorkerTest {
    private val reported = mutableListOf<Pair<Throwable, String>>()

    /**
     * The payload of an immediate registration.
     *
     * A registration always carries one: the payload says which schedule it was armed
     * for and which generation of the chain it belongs to. A registration without a
     * payload is damaged state, and the worker does not run it.
     */
    private val immediatePayload =
        JobSchedulePayloadCodec.encode(
            JobSchedulePayload(schedule = JobSchedule.OnDemand),
        )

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

    /** The gate of a worker that may do its work. */
    private fun openGate(onBegin: (Job) -> Unit = {}) =
        WorkerGate(
            begin = { _, _, worker ->
                onBegin(worker)
                ExecutionVerdict.Current
            },
            end = { _, _ -> },
        )

    private fun worker(
        job: BackgroundJob,
        gate: WorkerGate = openGate(),
    ) = KmpWorkManagerJobWorker(
        job = job,
        gate = gate,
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
            val result = worker(job(JobOutcome.Success)).doWork(immediatePayload, WorkerEnvironment())

            assertIs<WorkerResult.Success>(result)
        }

    @Test
    fun `a skipped job is a success`() =
        runTest {
            // "Auto backup is disabled" is not an error. A failure here would make the
            // scheduler retry a decision that will not change on the next attempt.
            val result = worker(job(JobOutcome.Skipped("nothing to do"))).doWork(immediatePayload, WorkerEnvironment())

            assertIs<WorkerResult.Success>(result)
        }

    @Test
    fun `a retryable failure is a retry with the attempt cap`() =
        runTest {
            val result =
                worker(job(JobOutcome.Failed(IllegalStateException("the network is down"))))
                    .doWork(immediatePayload, WorkerEnvironment())

            val retry = assertIs<WorkerResult.Retry>(result)
            assertEquals(MAX_ATTEMPTS, retry.attemptCap)
            assertEquals(RETRY_DELAY_MS, retry.delayMs)
        }

    @Test
    fun `a permanent failure is terminal`() =
        runTest {
            val result =
                worker(job(JobOutcome.FailedPermanently(IllegalStateException("the server refused"))))
                    .doWork(immediatePayload, WorkerEnvironment())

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
                worker(cancelled).doWork(immediatePayload, WorkerEnvironment())
            }

            assertTrue(
                reported.isEmpty(),
                "a cancellation was reported as a failure: $reported",
            )
        }

    @Test
    fun `the worker asks the gate before it does the work`() =
        runTest {
            // The gate is what decides whether the registration may do the work at all:
            // a registration that was replaced must not do it.
            val asked = mutableListOf<String>()
            val gate =
                WorkerGate(
                    begin = { jobId, _, worker ->
                        asked += jobId
                        ExecutionVerdict.Current
                    },
                    end = { _, _ -> },
                )

            worker(job(JobOutcome.Success), gate).doWork(immediatePayload, WorkerEnvironment())

            assertEquals(listOf("sync-push"), asked)
        }

    @Test
    fun `a replaced registration does not do the work`() =
        runTest {
            // The schedule was replaced or the job was cancelled while the worker waited:
            // the work is the side effect the replacement exists to prevent.
            var ran = false
            val gate =
                WorkerGate(
                    begin = { _, _, _ -> ExecutionVerdict.Replaced },
                    end = { _, _ -> },
                )
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        ran = true
                        return JobOutcome.Success
                    }
                }

            val result = worker(job, gate).doWork(immediatePayload, WorkerEnvironment())

            assertFalse(ran, "a replaced registration did the work")
            assertIs<WorkerResult.Success>(result)
        }

    @Test
    fun `an unknown chain is retried and the work is not done`() =
        runTest {
            // The adapter cannot say which chain is current, so the work does not run: it
            // might be a replaced one. The registration is retried.
            var ran = false
            val gate =
                WorkerGate(
                    begin = { _, _, _ -> ExecutionVerdict.Unknown("the backend is not available") },
                    end = { _, _ -> },
                )
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        ran = true
                        return JobOutcome.Success
                    }
                }

            val result = worker(job, gate).doWork(immediatePayload, WorkerEnvironment())

            assertFalse(ran, "an unknown chain did the work")
            assertIs<WorkerResult.Retry>(result)
        }

    @Test
    fun `a successor that could not be armed is retried and the work is not done`() =
        runTest {
            // The successor is armed before the work, so that a crash or a terminal
            // failure does not end the schedule. A work that runs without a successor
            // ends the schedule anyway — only silently, which is worse.
            //
            // The failure is one that may pass — a backend that is busy, a storage that
            // is momentarily unavailable — so the attempt is worth repeating, and the
            // attempt arms the same successor under the same id.
            var ran = false
            val gate =
                WorkerGate(
                    begin = { _, _, _ -> ExecutionVerdict.ArmFailed("the storage is busy", permanent = false) },
                    end = { _, _ -> },
                )
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        ran = true
                        return JobOutcome.Success
                    }
                }

            val result = worker(job, gate).doWork(immediatePayload, WorkerEnvironment())

            assertFalse(ran, "a chain without a successor did the work")
            val retry = assertIs<WorkerResult.Retry>(result)
            assertEquals(MAX_ATTEMPTS, retry.attemptCap)
        }

    @Test
    fun `a successor that could not be armed for good is terminal`() =
        runTest {
            // A refusal the backend will not take back is not worth another attempt:
            // the chain ends here, and the work does not run — a work that runs without
            // a successor ends the schedule silently.
            var ran = false
            val gate =
                WorkerGate(
                    begin = { _, _, _ -> ExecutionVerdict.ArmFailed("the request was refused", permanent = true) },
                    end = { _, _ -> },
                )
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        ran = true
                        return JobOutcome.Success
                    }
                }

            val result = worker(job, gate).doWork(immediatePayload, WorkerEnvironment())

            assertFalse(ran, "a chain without a successor did the work")
            assertIs<WorkerResult.Failure>(result)
        }

    @Test
    fun `a payload that cannot be read does not run the work`() =
        runTest {
            // The payload of a registration is persisted state: it may be damaged. A
            // damaged registration must not run the job — it would run outside the
            // schedule it was armed for — and it must not arm a successor either, because
            // a chain that cannot be read cannot continue itself.
            var ran = false
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        ran = true
                        return JobOutcome.Success
                    }
                }

            val result = worker(job).doWork("not-a-schedule", WorkerEnvironment())

            assertFalse(ran, "a registration nobody could read did the work")
            assertIs<WorkerResult.Failure>(result)
            assertTrue(
                reported.any { it.second == "background_job.payload_invalid" },
                "the damaged payload was not reported: $reported",
            )
        }

    @Test
    fun `the cancellation of the application stops the work and ends the work item`() =
        runTest {
            // The backend does not stop a running work item, so the adapter is what stops
            // it: the gate holds the coroutine of the worker, and cancelling that coroutine
            // is what reaches the work.
            //
            // The answer is a success and not a failure: a failure would be retried, and
            // the work the user cancelled would run again.
            val started = CompletableDeferred<Unit>()
            var held: Job? = null
            val gate = openGate { worker -> held = worker }
            val job =
                object : BackgroundJob {
                    override val id: String = "sync-push"
                    override val requiresNetwork: Boolean = false

                    override suspend fun run(): JobOutcome {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }

            val running = async { worker(job, gate).doWork(immediatePayload, WorkerEnvironment()) }
            started.await()
            checkNotNull(held) { "the gate did not hold the coroutine of the worker" }
                .cancel(WorkCancelledByApplication("sync-push"))

            val result = running.await()

            assertIs<WorkerResult.Success>(result)
            assertTrue(
                reported.isEmpty(),
                "a cancellation was reported as a failure: $reported",
            )
        }
}
