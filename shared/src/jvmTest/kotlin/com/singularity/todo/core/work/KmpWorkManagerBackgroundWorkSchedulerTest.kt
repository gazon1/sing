package com.singularity.todo.core.work

import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The JVM adapter over the published KMP WorkManager backend, tested as behaviour.
 *
 * ## What is real here and what is not
 *
 * The backend is the published `kmpworkmanager-jvm` v4.1.0 - the same artifact the
 * application ships - and the time is the test scheduler's virtual time. Nothing is mocked:
 * a test that asserts "the job ran" asserts it against the engine that will run it in
 * production, and a test that asserts "the schedule survived" asserts it against the
 * engine's own registry.
 *
 * ## Why `advanceTimeBy`, never `advanceUntilIdle`
 *
 * A daily, a weekly and a periodic schedule all re-arm themselves, so a scheduler that
 * waits for "nothing left to do" waits forever. Time is advanced by a bounded amount and
 * the run count is asserted against that bound. A boundary that falls exactly on the end of
 * an advance is *not* run - `advanceTimeBy` runs the tasks that come before the new time -
 * so every advance that has to cross a boundary overshoots it by a minute.
 *
 * ## The clock is frozen at a known instant
 *
 * The virtual clock starts at Monday 2026-01-05 00:00 UTC. A Monday, so a weekly
 * schedule has its first boundary on the day the test starts, and a known midnight, so a
 * daily boundary is a whole number of hours away. A test that depended on the wall clock
 * would pass or fail by accident of the hour it was run in.
 */
@Tag("fast")
class KmpWorkManagerBackgroundWorkSchedulerTest {
    @Test
    fun `runNow runs the registered job`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.runNow("job")
            runCurrent()

            assertEquals(1, job.runs, "runNow did not run the job")
        }

    @Test
    fun `an unknown job id is refused before any work is started`() =
        runTest {
            val scheduler = schedulerUnderTest(this, emptyList(), virtualClock(), RecordingCrashReporter())

            assertFailsWith<IllegalArgumentException> { scheduler.runNow("nope") }
            assertFailsWith<IllegalArgumentException> { scheduler.schedule("nope", JobSchedule.OnDemand) }
            assertFailsWith<IllegalArgumentException> { scheduler.scheduleNext("nope", JobSchedule.OnDemand) }
        }

    @Test
    fun `cancelling an unknown job id is a no-op`() =
        runTest {
            val reporter = RecordingCrashReporter()
            val scheduler = schedulerUnderTest(this, emptyList(), virtualClock(), reporter)

            scheduler.cancel("never-scheduled")
            runCurrent()

            assertTrue(reporter.issueKeys().isEmpty(), "cancelling an unknown id reported something")
        }

    @Test
    fun `two schedules of one job arm one schedule`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.schedule("job", JobSchedule.Periodic(1.hours))
            scheduler.schedule("job", JobSchedule.Periodic(1.hours))
            advanceTimeBy(2.hours + 1.minutes)

            assertEquals(2, job.runs, "the second schedule started a second loop")
        }

    @Test
    fun `runNow without a schedule creates one execution`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.runNow("job")
            runCurrent()

            assertEquals(1, job.runs, "runNow did not create an execution for an unscheduled job")
        }

    @Test
    fun `runNow does not reset a periodic schedule`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.schedule("job", JobSchedule.Periodic(1.hours))
            advanceTimeBy(30.minutes)
            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the immediate run did not happen")

            // The periodic boundary was at +1h, measured from the moment the schedule was
            // armed. A run-now that re-armed the schedule would move it to +1h30m.
            advanceTimeBy(31.minutes)

            assertEquals(2, job.runs, "runNow moved the periodic boundary")
        }

    @Test
    fun `runNow does not reset a daily schedule`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.schedule("job", JobSchedule.Daily(atHour = 3, atMinute = 0))
            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the immediate run did not happen")

            // The daily boundary is at 03:00, three hours after the test started.
            advanceTimeBy(2.hours + 59.minutes)
            assertEquals(1, job.runs, "the daily boundary fired early")
            advanceTimeBy(2.minutes)

            assertEquals(2, job.runs, "runNow reset the daily schedule")
        }

    @Test
    fun `runNow does not reset a weekly schedule`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.schedule("job", JobSchedule.Weekly(DayOfWeek.MONDAY, atHour = 3, atMinute = 0))
            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the immediate run did not happen")

            advanceTimeBy(2.hours + 59.minutes)
            assertEquals(1, job.runs, "the weekly boundary fired early")
            advanceTimeBy(2.minutes)

            assertEquals(2, job.runs, "runNow reset the weekly schedule")
        }

    @Test
    fun `a daily job arms its successor before the worker finishes`() =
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

            // The worker is still running: the registration that owns the successor is
            // still there, and it is the same one - not a second schedule.
            assertEquals(
                TaskState.Running,
                taskStateOf(backend, "job"),
                "the schedule was lost while the job ran",
            )

            job.gate.complete(Unit)
            runCurrent()

            // The successor is the next boundary - not an immediate re-run. The check is
            // before the first advance: a successor that runs at once is visible here.
            assertEquals(1, job.runs, "the successor ran before the next boundary")

            // The successor is the next boundary - not an immediate re-run.
            advanceTimeBy(1.minutes)
            assertEquals(1, job.runs, "the successor ran immediately instead of at the next boundary")

            advanceTimeBy(24.hours)
            assertEquals(2, job.runs, "the successor did not fire at the next daily boundary")
        }

    @Test
    fun `a weekly job arms its successor before the worker finishes`() =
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

            scheduler.schedule("job", JobSchedule.Weekly(DayOfWeek.MONDAY, atHour = 3, atMinute = 0))
            advanceTimeBy(3.hours + 1.minutes)
            runCurrent()
            assertEquals(1, job.runs, "the weekly boundary did not start the job")

            assertEquals(
                TaskState.Running,
                taskStateOf(backend, "job"),
                "the schedule was lost while the job ran",
            )

            job.gate.complete(Unit)
            runCurrent()

            assertEquals(1, job.runs, "the successor ran before the next boundary")

            advanceTimeBy(1.minutes)
            assertEquals(1, job.runs, "the successor ran immediately instead of at the next boundary")

            advanceTimeBy(7.days)
            assertEquals(2, job.runs, "the successor did not fire at the next weekly boundary")
        }

    @Test
    fun `a periodic job gets no successor of its own`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.schedule("job", JobSchedule.Periodic(1.hours))
            advanceTimeBy(3.hours + 1.minutes)

            assertEquals(3, job.runs, "the periodic job ran more often than its period")
        }

    @Test
    fun `an on-demand job gets no successor of its own`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.runNow("job")
            runCurrent()
            assertEquals(1, job.runs, "the immediate request did not run the job")

            // A job that runs on demand has no schedule behind it: nothing may run it a
            // second time without a new request.
            advanceTimeBy(24.hours)

            assertEquals(1, job.runs, "an on-demand job armed a successor of its own")
        }

    @Test
    fun `the work of one job id does not block the work of another`() =
        runTest {
            val blocked = BlockingBackgroundJob("blocked")
            val quick = RecordingBackgroundJob("quick")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(blocked, quick),
                    virtualClock(),
                    RecordingCrashReporter(),
                )

            scheduler.schedule("blocked", JobSchedule.Daily(atHour = 3, atMinute = 0))
            scheduler.schedule("quick", JobSchedule.Daily(atHour = 3, atMinute = 0))
            advanceTimeBy(3.hours + 1.minutes)

            // The blocked job holds its execution open. The other one has run anyway: the
            // ids do not share a lock.
            assertEquals(1, blocked.runs, "the blocked job did not start")
            assertEquals(1, quick.runs, "the work of one id waited for the other")

            blocked.gate.complete(Unit)
        }

    @Test
    fun `the cancellation of one job id leaves the other job id alone`() =
        runTest {
            val cancelled = RecordingBackgroundJob("cancelled")
            val kept = RecordingBackgroundJob("kept")
            val scheduler =
                schedulerUnderTest(
                    this,
                    listOf(cancelled, kept),
                    virtualClock(),
                    RecordingCrashReporter(),
                )

            scheduler.schedule("cancelled", JobSchedule.Daily(atHour = 3, atMinute = 0))
            scheduler.schedule("kept", JobSchedule.Daily(atHour = 3, atMinute = 0))
            scheduler.cancel("cancelled")
            runCurrent()

            advanceTimeBy(3.hours + 1.minutes)

            assertEquals(0, cancelled.runs, "the cancelled job ran")
            assertEquals(1, kept.runs, "the cancellation of one id reached the other")
        }

    @Test
    fun `a successful run keeps the recurrence armed`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job") { JobOutcome.Success }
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

            assertEquals(1, job.runs)
            assertEquals(
                TaskState.Enqueued,
                taskStateOf(backend, "job"),
                "a successful run left the recurrence unarmed",
            )

            advanceTimeBy(24.hours)
            assertEquals(2, job.runs, "a successful run ended the recurrence")
        }

    @Test
    fun `a skipped run keeps the recurrence armed`() =
        runTest {
            val clock = virtualClock()
            val backend = JvmBackend(clock = JavaClockAdapter(clock), scope = backgroundScope)
            val job = RecordingBackgroundJob("job") { JobOutcome.Skipped("nothing to do") }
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

            assertEquals(1, job.runs)
            assertEquals(
                TaskState.Enqueued,
                taskStateOf(backend, "job"),
                "a skipped run left the recurrence unarmed",
            )

            advanceTimeBy(24.hours)
            assertEquals(2, job.runs, "a skipped run ended the recurrence")
        }

    @Test
    fun `the codec round-trips every schedule`() {
        val schedules =
            listOf(
                JobSchedule.OnDemand,
                JobSchedule.Periodic(1.hours),
                JobSchedule.Daily(atHour = 3, atMinute = 20),
                JobSchedule.Weekly(DayOfWeek.WEDNESDAY, atHour = 22, atMinute = 5),
            )

        schedules.forEach { schedule ->
            assertEquals(schedule, JobScheduleCodec.decode(JobScheduleCodec.encode(schedule)))
        }
    }

    @Test
    fun `the serialization state of a job id is released when it falls idle`() =
        runTest {
            val job = RecordingBackgroundJob("job")
            val scheduler = schedulerUnderTest(this, listOf(job), virtualClock(), RecordingCrashReporter())

            scheduler.schedule("job", JobSchedule.OnDemand)
            runCurrent()

            assertEquals(
                0,
                scheduler.activeLaneCount(),
                "the state of a job id nobody uses any more outlived the work it ordered",
            )
        }

    @Test
    fun `a command that arrives after the state was released still reaches the backend`() =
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
            runCurrent()
            assertEquals(0, scheduler.activeLaneCount(), "the state of the id was not released")

            // The next command of the same id has to find the backend again: the released
            // state must not swallow it.
            scheduler.cancel("job")
            runCurrent()

            assertEquals(
                TaskState.Cancelled,
                taskStateOf(backend, "job"),
                "the command after the release did not reach the backend",
            )
        }
}

/** Monday 2026-01-05 00:00 UTC: a Monday, so a weekly boundary falls on the first day. */
internal const val SCHEDULER_TEST_BASE_EPOCH_MS = 1_767_571_200_000L

/** A clock that reads the virtual time of the test scheduler on top of a known instant. */
internal class SchedulerTestClock(private val baseEpochMs: Long, private val currentTimeMs: () -> Long) : Clock {
    override fun now(): Instant = Instant.fromEpochMilliseconds(baseEpochMs + currentTimeMs())
}

/** A job that counts its runs and answers whatever the test asks it to answer. */
internal class RecordingBackgroundJob(
    override val id: String,
    private val onRun: suspend (Int) -> JobOutcome = { JobOutcome.Success },
) : BackgroundJob {
    var runs: Int = 0
        private set

    override suspend fun run(): JobOutcome {
        runs++
        return onRun(runs)
    }
}

/** A crash reporter that keeps what it was told, so a test can count the reports. */
internal class RecordingCrashReporter : CrashReportingPort {
    private val reports = mutableListOf<Pair<Throwable, String>>()

    override fun report(
        error: Throwable,
        issueKey: String,
    ) {
        reports += error to issueKey
    }

    override fun addBreadcrumb(message: String) = Unit

    fun issueKeys(): List<String> = reports.map { it.second }

    /** The errors the reporter was told about, in the order it was told. */
    fun errors(): List<Throwable> = reports.map { it.first }

    fun countOf(issueKey: String): Int = reports.count { it.second == issueKey }
}

/** The clock the tests run on: the virtual time of the test scheduler over a known instant. */
internal fun TestScope.virtualClock(): SchedulerTestClock =
    SchedulerTestClock(SCHEDULER_TEST_BASE_EPOCH_MS) { testScheduler.currentTime }

/** The adapter under test, over the published backend and the test's own scope. */
internal fun schedulerUnderTest(
    scope: TestScope,
    jobs: List<BackgroundJob>,
    clock: Clock,
    reporter: CrashReportingPort,
    zone: TimeZone = TimeZone.UTC,
    backend: JvmBackend? = null,
    ownerScope: CoroutineScope = scope.backgroundScope,
): KmpWorkManagerBackgroundWorkScheduler =
    KmpWorkManagerBackgroundWorkScheduler(
        catalog = ListBackgroundJobCatalog(jobs),
        clock = clock,
        scope = ownerScope,
        zone = zone,
        crashReporter = reporter,
        backend = backend ?: JvmBackend(clock = JavaClockAdapter(clock), scope = ownerScope),
    )

/** The state the backend holds for [taskId], or null when it holds none. */
internal suspend fun taskStateOf(
    backend: JvmBackend,
    taskId: String,
): TaskState? = (backend.observeTaskState(taskId) as? BackendResult.Success)?.value?.first()

/**
 * A job that holds its execution open until the test lets it go.
 *
 * The gate is what makes "the worker has not finished yet" observable: the test opens it
 * at the moment it wants to look at the state of the work, and the job counts how many
 * copies of itself were in flight at once - the property a second, parallel execution
 * would break.
 */
internal class BlockingBackgroundJob(override val id: String) : BackgroundJob {
    /** The test opens the gate; the worker waits for it before it returns. */
    val gate = CompletableDeferred<Unit>()

    var runs: Int = 0
        private set

    /** How many copies of this job were running at the same time. */
    var maxInFlight: Int = 0
        private set

    private var inFlight: Int = 0

    override suspend fun run(): JobOutcome {
        runs++
        inFlight++
        maxInFlight = maxOf(maxInFlight, inFlight)
        try {
            gate.await()
        } finally {
            inFlight--
        }
        return JobOutcome.Success
    }
}
