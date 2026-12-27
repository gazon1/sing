package com.singularity.todo.core.work

import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.systemTimeZone
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.IOException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The failure paths of the JVM adapter, over the published backend.
 *
 * Everything here is a *failure* the adapter has to survive: a job that fails, an exception
 * a job throws, a successor that cannot be armed, a runtime that never comes up, a backend
 * that refuses every command, and an owner whose scope dies.
 *
 * The rules the tests hold the adapter to:
 *
 * - a failure is **reported once** - the log line and the crash report describe one event;
 * - a failure is **never silent** - a worker whose successor could not be armed does not
 *   report success, it retries;
 * - a cancellation is **not a failure** - it is neither reported nor retried;
 * - a command that the backend refuses **is** reported, whatever the command was.
 *
 * The backend is the published `kmpworkmanager-jvm` v4.1.0, so the failures are the ones
 * the production artifact produces: the engine refuses, delays and retries on its own
 * terms, and the adapter has to live with them.
 */
@Tag("fast")
class KmpWorkManagerBackgroundWorkSchedulerFailureTest {
    @Test
    fun `a failed outcome is retried`() =
        runTest {
            val reporter = RecordingCrashReporter()
            val job = RecordingBackgroundJob("job") { JobOutcome.Failed(IllegalStateException("boom")) }
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), reporter)

            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the job did not run")

            // The engine backs off before the next attempt (30s, then 60s, then
            // 120s), so the retry is due a little later - not in the same millisecond.
            advanceTimeBy(1.minutes)

            assertEquals(2, job.runs, "a failed outcome was not retried")
            assertTrue(
                reporter.countOf("background_job.failed") >= 1,
                "the failed outcome was not reported",
            )

            // The cap of the existing retry policy bounds the chain: four attempts,
            // no more.
            advanceTimeBy(4.minutes)
            assertEquals(4, job.runs, "the retry cap was not honoured")
        }

    @Test
    fun `a thrown exception is handled as a failure`() =
        runTest {
            val reporter = RecordingCrashReporter()
            val job =
                RecordingBackgroundJob("job") {
                    throw IOException("no route to host")
                }
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), reporter)

            scheduler.runNow("job")
            runCurrent()

            assertEquals(1, job.runs, "the job did not run")
            assertTrue(
                reporter.errors().any { it is IOException },
                "the thrown exception was not reported: ${reporter.issueKeys()}",
            )

            advanceTimeBy(1.minutes)
            assertEquals(2, job.runs, "the thrown exception was not retried")

            advanceTimeBy(4.minutes)
            assertEquals(4, job.runs, "the retry cap was not honoured")
        }

    @Test
    fun `a cancellation is neither reported nor retried`() =
        runTest {
            val reporter = RecordingCrashReporter()
            val job =
                RecordingBackgroundJob("job") {
                    throw CancellationException("the owner went away")
                }
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), reporter)

            scheduler.runNow("job")
            runCurrent()

            assertEquals(1, job.runs, "the job did not run")
            assertEquals(
                0,
                reporter.countOf("background_job.failed"),
                "a cancellation was reported as a failure: ${reporter.issueKeys()}",
            )

            advanceTimeBy(5.minutes)
            assertEquals(1, job.runs, "a cancellation was retried")
        }

    @Test
    fun `a successor that cannot be armed is not masked as a success`() =
        runTest {
            val reporter = RecordingCrashReporter()
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("broken")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    reporter,
                    backend = backend,
                )

            // Bring the runtime up. The command is a no-op for the backend, but the
            // adapter has to have a runtime before it can arm anything.
            scheduler.cancel("warmup")
            runCurrent()

            // A task whose input names an impossible wall-clock time: the successor
            // cannot be built, so the re-arm fails. The failure has to reach the worker.
            val receipt =
                backend.enqueue(
                    BackendTaskRequest(
                        id = "broken",
                        trigger = TaskTrigger.OneTime(0),
                        workerKey = KmpWorkManagerBackgroundWorkScheduler.WORKER_KEY,
                        inputJson = "broken\ndaily:99:99",
                        constraints = Constraints(),
                        policy = ExistingPolicy.REPLACE,
                    ),
                )
            assertTrue(receipt is BackendResult.Success, "the task was not armed: $receipt")

            runCurrent()
            assertEquals(1, job.runs, "the job did not run")
            assertTrue(
                reporter.countOf("background_job.rearm_failed") >= 1,
                "the failed successor was not reported: ${reporter.issueKeys()}",
            )
            assertEquals(
                0,
                reporter.countOf("background_job.failed"),
                "the job itself did not fail; only its successor did",
            )

            // A worker that could not arm its successor must not end as a success: it
            // retries, and the cap of the existing retry policy bounds the chain.
            advanceTimeBy(5.minutes)
            assertEquals(4, job.runs, "the worker did not retry after the failed successor")
        }

    @Test
    fun `a runtime that cannot come up is reported once`() =
        runTest {
            val reporter = RecordingCrashReporter()
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)

            // Another runtime owns the backend: the SPI allows one runtime per backend
            // instance, so the adapter's own runtime cannot be created.
            BackendRuntime.create(backend, NoWorkers, scope = backgroundScope)

            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    reporter,
                    backend = backend,
                )

            scheduler.runNow("job")
            runCurrent()

            assertEquals(
                1,
                reporter.countOf("background_runtime.unavailable"),
                "the runtime failure was not reported exactly once: ${reporter.issueKeys()}",
            )
            assertEquals(0, job.runs, "the job ran although no runtime existed")
        }

    @Test
    fun `a backend that refuses every command is reported`() =
        runTest {
            val reporter = RecordingCrashReporter()
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    reporter,
                    backend = backend,
                )

            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the job did not run")

            // A closed backend refuses everything it is asked: the commands that follow
            // have to fail loudly instead of pretending the work was armed.
            backend.close()

            scheduler.schedule("job", JobSchedule.Periodic(1.hours))
            scheduler.cancel("job")
            scheduler.runNow("job")
            runCurrent()

            assertEquals(
                3,
                reporter.countOf("background_command.failed"),
                "a refused command was not reported: ${reporter.issueKeys()}",
            )
        }

    @Test
    fun `two immediate requests do not run the job twice at once`() =
        runTest {
            val job = BlockingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.runNow("job")
            scheduler.runNow("job")
            runCurrent()

            assertEquals(1, job.runs, "the job ran more than once at once")
            assertEquals(1, job.maxInFlight, "the job ran in parallel copies")

            job.gate.complete(Unit)
            runCurrent()

            // The two requests did not become two separate executions: the backend
            // keeps one successor and runs it after the running one is over.
            assertEquals(2, job.runs, "the two requests produced more than one successor")
            assertEquals(1, job.maxInFlight, "the job ran in parallel copies")
        }

    @Test
    fun `several immediate requests during a run leave one successor`() =
        runTest {
            val job = BlockingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the job did not start")

            // Five more requests arrive while the job runs: the backend keeps one
            // successor and coalesces the rest into it.
            repeat(5) { scheduler.runNow("job") }
            runCurrent()

            assertEquals(1, job.runs, "a request was lost into a second execution")
            assertEquals(1, job.maxInFlight, "the job ran in parallel copies")

            job.gate.complete(Unit)
            runCurrent()

            assertEquals(2, job.runs, "the requests did not leave exactly one successor")
            assertEquals(1, job.maxInFlight, "the job ran in parallel copies")
        }

    @Test
    fun `an immediate request and a daily schedule keep both contracts`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = BlockingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    RecordingCrashReporter(),
                    backend = backend,
                )

            scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
            advanceTimeBy(3.hours + 1.minutes)
            runCurrent()
            assertEquals(1, job.runs, "the daily boundary did not start the job")

            // An immediate request while the job runs: it must neither be lost behind
            // the scheduled successor nor run next to it.
            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the immediate request started a parallel copy")
            assertEquals(1, job.maxInFlight, "the job ran in parallel copies")

            job.gate.complete(Unit)
            runCurrent()
            assertEquals(2, job.runs, "the immediate request was lost")

            // And the daily boundary is still armed: the immediate run did not replace
            // the schedule.
            advanceTimeBy(24.hours)
            assertEquals(3, job.runs, "the immediate request replaced the daily schedule")
        }

    @Test
    fun `a schedule followed by a cancel leaves the work cancelled`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    RecordingCrashReporter(),
                    backend = backend,
                )

            scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
            scheduler.cancel("job")
            runCurrent()

            assertEquals(
                TaskState.Cancelled,
                taskStateOf(backend, "job"),
                "the work was not cancelled",
            )

            advanceTimeBy(3.hours + 1.minutes)
            assertEquals(0, job.runs, "the job ran after it was cancelled")
        }

    @Test
    fun `a cancel followed by an immediate request is honoured`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    RecordingCrashReporter(),
                    backend = backend,
                )

            scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
            scheduler.cancel("job")
            scheduler.runNow("job")
            runCurrent()

            assertEquals(1, job.runs, "the explicit request was not honoured")
        }

    @Test
    fun `a schedule after a cancel arms the schedule again`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    RecordingCrashReporter(),
                    backend = backend,
                )

            scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
            scheduler.cancel("job")
            // The cancellation is the caller's last word, but a schedule that comes after
            // it is a new decision: the job has to run again.
            scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
            runCurrent()

            advanceTimeBy(3.hours + 1.minutes)

            assertEquals(1, job.runs, "the schedule after the cancel did not arm the job")
        }

    @Test
    fun `a schedule and a cancel that race end in the order they were called`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    RecordingCrashReporter(),
                    backend = backend,
                )

            // The two calls come from two coroutines, but the order in which they reach the
            // scheduler is fixed by the barrier: the schedule is in first, the cancel after.
            val scheduleEntered = CompletableDeferred<Unit>()
            val schedule =
                async {
                    scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
                    // The signal goes out after the call: the cancel can only start once
                    // the schedule has reached the scheduler.
                    scheduleEntered.complete(Unit)
                }
            val cancel =
                async {
                    scheduleEntered.await()
                    scheduler.cancel("job")
                }
            schedule.await()
            cancel.await()
            runCurrent()

            assertEquals(
                TaskState.Cancelled,
                taskStateOf(backend, "job"),
                "the cancel that came after the schedule did not win",
            )
        }

    @Test
    fun `an immediate request and a cancel that race end in the order they were called`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    RecordingCrashReporter(),
                    backend = backend,
                )

            val requestEntered = CompletableDeferred<Unit>()
            val request =
                async {
                    scheduler.runNow("job")
                    requestEntered.complete(Unit)
                }
            val cancel =
                async {
                    requestEntered.await()
                    scheduler.cancel("job")
                }
            request.await()
            cancel.await()
            runCurrent()

            assertEquals(
                TaskState.Cancelled,
                taskStateOf(backend, "job"),
                "the cancel that came after the request did not win",
            )
        }

    @Test
    fun `cancelling the owner scope leaves no live work`() =
        runTest {
            val clock = virtualClock()
            val owner = CoroutineScope(SupervisorJob() + testScheduler)
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = owner)
            val job = RecordingBackgroundJob("job")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(job),
                    clock,
                    RecordingCrashReporter(),
                    backend = backend,
                    ownerScope = owner,
                )

            scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
            runCurrent()

            owner.cancel()
            runCurrent()

            advanceTimeBy(3.hours + 1.minutes)
            assertEquals(0, job.runs, "the job ran after its owner was cancelled")
        }

    @Test
    fun `the jvm graph resolves the real adapter`(
        @TempDir tempRoot: Path,
    ) {
        val app =
            koinApplication {
                modules(
                    listOf(jvmPlatformModule(tempRoot.toFile())) +
                        module {
                            // The three common bindings the platform module resolves
                            // through. They are bound here so the test can ask the
                            // *platform* module for the scheduler without the rest of
                            // the application graph - the database and the repositories
                            // are not what this test is about.
                            single<Clock> { Clock.System }
                            single<TimeZoneProvider> { systemTimeZone }
                            single<BackgroundJobCatalog> { ListBackgroundJobCatalog(emptyList()) }
                        },
                )
            }
        try {
            val scheduler = app.koin.get<BackgroundWorkScheduler>()
            assertTrue(
                scheduler is KmpWorkManagerBackgroundWorkScheduler,
                "the jvm graph bound a different scheduler: ${scheduler::class.simpleName}",
            )
        } finally {
            app.close()
        }
    }

    /** A factory that resolves no worker at all - used to own a backend for a test. */
    private object NoWorkers : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? = null
    }
}
