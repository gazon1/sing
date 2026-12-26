@file:Suppress("NoRunBlocking")

package com.singularity.todo.core.work

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The desktop scheduler against the real published backend.
 *
 * These are not tests of a fake: they open the application's own database, let the
 * published Room-backed backend create its scheduler tables inside it, and let the real
 * engine claim and run the work. What they prove is the behaviour the cutover depends on
 * — the work runs, the schedule is armed, the schedule survives the scheduler that armed
 * it, and closing the scheduler leaves the application's database open.
 *
 * ## Why this file uses `runBlocking` and a real dispatcher
 *
 * The backend under test is a real engine on a real clock: it polls the task table every
 * 200 ms of *wall-clock* time and runs the work on threads it owns. Virtual time cannot
 * drive it — `runTest` would advance its own clock past the timeout while the engine was
 * still waiting for the next poll, and the test would fail for a reason that has nothing
 * to do with the code under test. The same is true of the fake clock the tests move: the
 * *schedule* is virtual, the *engine* is not.
 *
 * So the tests block on the real work and the real engine, in the same shape as the
 * repository's performance harnesses (`@file:Suppress("NoRunBlocking")`): the file-level
 * suppression is the escape hatch the `NoRunBlocking` rule documents for the tests that
 * cannot use virtual time.
 */
@Tag("slow")
@Tag("slow:data")
class KmpWorkManagerBackgroundWorkSchedulerTest {
    private val fixture = DatabaseTestFixture.inMemory()
    private val database: AppDatabase = fixture.database()
    private val clock = FakeClock(Instant.parse("2026-03-01T00:00:00Z"))

    @Suppress("InjectDispatcher") // the engine polls on real time; a test dispatcher would never fire it
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val job =
        object : BackgroundJob {
            override val id: String = "sync-push"
            override val requiresNetwork: Boolean = false
            val runs = CompletableDeferred<Unit>()

            override suspend fun run(): JobOutcome {
                runs.complete(Unit)
                return JobOutcome.Success
            }
        }

    private val catalog =
        object : BackgroundJobCatalog {
            override fun find(jobId: String): BackgroundJob? = job.takeIf { it.id == jobId }

            override fun all(): List<BackgroundJob> = listOf(job)
        }

    /** What the scheduler reported, so a test can assert that a refusal was reported. */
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

    private fun scheduler() =
        KmpWorkManagerBackgroundWorkScheduler(
            catalog = catalog,
            database = database,
            clock = clock,
            scope = scope,
            crashReporter = crashReporter,
            zone = TimeZone.UTC,
        )

    @Test
    fun anUnknownJobIdIsRefused() {
        val scheduler = scheduler()
        assertFailsWith<IllegalStateException> { scheduler.runNow("no-such-job") }
    }

    @Test
    fun runNowRunsTheJob() =
        runBlocking {
            val scheduler = scheduler()
            try {
                scheduler.runNow(job.id)
                withTimeout(RUN_TIMEOUT) { job.runs.await() }
            } finally {
                scheduler.close()
            }
        }

    @Test
    fun closingTheSchedulerLeavesTheApplicationDatabaseOpen() =
        runBlocking {
            // The application owns the database and its lifecycle; the backend never closes
            // a database it was given. A scheduler that closed it would take the whole
            // application down with it.
            val scheduler = scheduler()
            scheduler.runNow(job.id)
            withTimeout(RUN_TIMEOUT) { job.runs.await() }
            scheduler.close()
            // The database is still usable: a scheduler that had closed it would answer
            // this query with an exception instead of an empty list.
            assertTrue(database.syncStateDao().profileIncarnations().isEmpty())
        }

    @Test
    fun theArmedScheduleSurvivesTheSchedulerThatArmedIt() =
        runBlocking {
            // The first scheduler arms a periodic schedule and goes away. The second one
            // opens the same database and finds the schedule still armed — which is the
            // guarantee the in-process scheduler never had.
            //
            // The second scheduler re-arms the schedule the way the application does at
            // start-up. That call is also what starts its engine: the engine is created
            // on the first command, so a process that never schedules anything never
            // claims the ownership of the database.
            val first = scheduler()
            first.schedule(job.id, JobSchedule.Periodic(HOUR))
            first.awaitIdle()
            first.close()

            val second = scheduler()
            try {
                // Half an hour later: a scheduler that re-armed the schedule instead of
                // keeping the armed registration would move its boundary to 01:30.
                clock.setNow(Instant.parse("2026-03-01T00:30:00Z"))
                second.schedule(job.id, JobSchedule.Periodic(HOUR))
                second.awaitIdle()
                clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
                withTimeout(RUN_TIMEOUT) { job.runs.await() }
            } finally {
                second.close()
            }
        }

    @Test
    @Suppress("NoRealDelayInTest") // the engine polls on wall-clock time, not on the test clock
    fun aCancelledJobNeverRuns() =
        runBlocking {
            val scheduler = scheduler()
            try {
                scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
                scheduler.awaitIdle()
                scheduler.cancel(job.id)
                scheduler.awaitIdle()
                clock.setNow(Instant.parse("2026-03-01T03:00:00Z"))
                // Nothing is armed any more, so the boundary passes without the job.
                delay(1_000)
                assertFalse(job.runs.isCompleted, "a cancelled job ran")
            } finally {
                scheduler.close()
            }
        }

    @Test
    @Suppress("NoRealDelayInTest") // the engine polls on wall-clock time, not on the test clock
    fun aDifferentScheduleReplacesTheOldChain() =
        runBlocking {
            // A job runs on one schedule, not on two. The old chain is cancelled when a
            // different schedule arrives, so the boundary the old chain was armed for
            // passes without the job running, and the new boundary runs it once.
            val scheduler = scheduler()
            try {
                scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
                scheduler.awaitIdle()
                scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
                scheduler.awaitIdle()

                clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
                delay(1_000)
                assertFalse(job.runs.isCompleted, "the replaced schedule ran")

                clock.setNow(Instant.parse("2026-03-01T03:00:00Z"))
                withTimeout(RUN_TIMEOUT) { job.runs.await() }
            } finally {
                scheduler.close()
            }
        }

    @Test
    @Suppress("NoRealDelayInTest") // the engine polls on wall-clock time, not on the test clock
    fun aSecondSchedulerOverTheSameDatabaseIsRefusedTheOwnership() =
        runBlocking {
            // The desktop runs a second process over the same database file (the tool
            // server). That process must be able to start, but it must not claim work it
            // does not own: the backend refuses the ownership lease, and the adapter
            // reports the refusal instead of pretending to schedule.
            val owner = scheduler()
            val intruder = scheduler()
            try {
                // The first scheduler takes the ownership when it arms its first schedule.
                owner.schedule(job.id, JobSchedule.Periodic(HOUR))
                owner.awaitIdle()

                intruder.runNow(job.id)
                intruder.awaitIdle()

                assertTrue(
                    reported.any { it.second == "background_job.backend_unavailable" },
                    "the refused ownership was not reported: $reported",
                )
                // The intruder armed nothing: the immediate run it asked for belongs to
                // the owner, and the owner has no reason to run it.
                delay(1_000)
                assertFalse(job.runs.isCompleted, "the intruder ran the work it does not own")
            } finally {
                intruder.close()
                owner.close()
            }
        }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        fixture.close()
    }

    private companion object {
        /** How long a test waits for the engine to pick the work up. */
        val RUN_TIMEOUT: Duration = Duration.parse("30s")

        /** The interval of the periodic schedule the tests arm. */
        val HOUR: Duration = Duration.parse("1h")
    }
}
