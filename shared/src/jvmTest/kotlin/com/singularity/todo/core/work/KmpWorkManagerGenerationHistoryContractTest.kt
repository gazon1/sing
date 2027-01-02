@file:Suppress("NoRunBlocking")

package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.test.fakes.FakeClock
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.kind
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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The contract of the published durable backend that the generation fencing rests on.
 *
 * ## What the adapter needs from the backend
 *
 * The chains of a job are told apart by a generation that is part of the id of every
 * registration of the chain. The *current* chain of a job is the chain with the highest
 * generation **the job ever had** - not the highest generation that is still armed. A
 * chain that was replaced and whose cancellation never happened is found by exactly that:
 * the generations of the registrations that are already over.
 *
 * That is only possible when the backend keeps the registrations of a job after they are
 * over: a registration that ran (SUCCEEDED) and a registration that was cancelled
 * (CANCELLED) have to stay in the answer of the query. A backend that deleted them
 * would answer the question "which generation is the newest one?" with a number that
 * goes *back* in time - and the adapter would arm a generation that is already in use.
 *
 * Nothing here is a promise of the adapter's own code: this file asks the published
 * kmpworkmanager-jvm-durable backend itself, over a real file-backed database, and
 * reads the answer through the backend's own query. If a future version of the library
 * stops keeping that history, this test fails - which is the point of it: the change of
 * a published library is a change of a contract, and it has to be noticed here rather
 * than in a production database.
 *
 * ## Why the tests wait for a state instead of sleeping
 *
 * The backend is a real engine on a real clock: it polls the task table and runs the
 * work on threads it owns. Every wait in this file is a wait for a state the backend
 * reports, bounded by a timeout - never a sleep that would end whether the engine had
 * worked or not.
 */
@Tag("slow")
@Tag("slow:data")
class KmpWorkManagerGenerationHistoryContractTest {
    private val clock = FakeClock(Instant.parse("2026-03-01T00:00:00Z"))

    /** The plan the generations are read with - the adapter's own grammar of an id. */
    private val plan = SchedulerPlan(clock, TimeZone.UTC)

    private val fixtures = mutableListOf<DatabaseTestFixture>()
    private val scopes = mutableListOf<CoroutineScope>()
    private val schedulers = mutableListOf<KmpWorkManagerBackgroundWorkScheduler>()

    private val crashReporter =
        object : CrashReportingPort {
            override fun report(
                error: Throwable,
                issueKey: String,
            ) = Unit

            override fun addBreadcrumb(message: String) = Unit
        }

    @Test
    fun theRegistrationThatRanStaysInTheQuery() =
        runBlocking {
            val history = history()

            val rows = history.scheduler.registrationsOf(history.job.id)
            val finished = rows.firstOrNull { it.id == history.finishedId }
            assertNotNull(finished, "the registration that ran is not in the query any more: $rows")
            assertEquals(
                TaskState.Kind.SUCCEEDED,
                finished.state.kind,
                "the registration that ran is not in the state it ended in",
            )
        }

    @Test
    fun theRegistrationThatWasCancelledStaysInTheQuery() =
        runBlocking {
            val history = history()

            val rows = history.scheduler.registrationsOf(history.job.id)
            val cancelled = rows.firstOrNull { it.id == history.cancelledId }
            assertNotNull(cancelled, "the registration that was cancelled is not in the query any more: $rows")
            assertEquals(
                TaskState.Kind.CANCELLED,
                cancelled.state.kind,
                "the registration that was cancelled is not in the state it ended in",
            )
            // The registration that ran is still there as well: the two histories live
            // side by side, and both of them are what the generation is read from.
            assertTrue(
                rows.any { it.id == history.finishedId },
                "the cancelled registration took the finished one with it: $rows",
            )
        }

    @Test
    fun theLastGenerationIsReadFromTheQuery() =
        runBlocking {
            val history = history()

            val rows = history.scheduler.registrationsOf(history.job.id)
            val generations = rows.mapNotNull { plan.generationOfRegistration(history.job.id, it.id) }
            assertTrue(
                generations.contains(FIRST_GENERATION),
                "the generation of the chain that ran is not in the query: $rows",
            )
            assertEquals(
                SECOND_GENERATION,
                generations.maxOrNull(),
                "the generations of the job cannot be read from the query: $rows",
            )
        }

    @Test
    fun theNextChainDoesNotReuseAGenerationTheHistoryAlreadyUsed() =
        runBlocking {
            val history = history()

            history.scheduler.schedule(history.job.id, JobSchedule.Periodic(HOUR))
            history.scheduler.awaitIdle()

            val rows = history.scheduler.registrationsOf(history.job.id)
            // The history is still there - the two generations that are over are in the
            // answer as well - and the chain that is armed now is the only one that is
            // still waiting.
            val armed = rows.filter { it.state.kind == TaskState.Kind.ENQUEUED }
            assertEquals(1, armed.size, "the schedule was not armed exactly once: $rows")
            val generation = plan.generationOfRegistration(history.job.id, armed.single().id)
            assertEquals(
                THIRD_GENERATION,
                generation,
                "the new chain took a generation the history already used: " + armed.single().id,
            )
        }

    @Test
    fun theHistoryOfTheGenerationsIsStillThereAfterARestart() =
        runBlocking {
            // The generation is read from the registrations of the job, so it is only
            // durable if the registrations that are *over* survive the restart of the
            // application. A backend that kept only the armed ones would answer "which
            // generation is the newest?" with a number that goes back in time, and the
            // chain that is armed next would take a generation the history already used.
            val fixture = DatabaseTestFixture.onDisk().also { fixtures += it }
            val database = fixture.database()
            val scope = newScope()
            val job = HistoryJob("sync-push")
            val catalog = HistoryCatalog(listOf(job))
            val scheduler =
                KmpWorkManagerBackgroundWorkScheduler(
                    catalog = catalog,
                    database = database,
                    clock = clock,
                    scope = scope,
                    crashReporter = crashReporter,
                    zone = TimeZone.UTC,
                ).also { schedulers += it }

            // The first chain runs and ends in SUCCEEDED.
            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            val first = scheduler.registrationsOf(job.id).single { it.id.endsWith(FIRST_PARENT) }
            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { job.finished.await() }
            awaitState(scheduler, job.id, first.id, TaskState.Kind.SUCCEEDED)

            // The application is closed and started again over the same file.
            scheduler.close()
            database.close()
            val reopened = fixture.reopen()
            val restarted =
                KmpWorkManagerBackgroundWorkScheduler(
                    catalog = catalog,
                    database = reopened,
                    clock = clock,
                    scope = scope,
                    crashReporter = crashReporter,
                    zone = TimeZone.UTC,
                ).also { schedulers += it }

            // The registration that ran is still in the answer of the query.
            val rows = restarted.registrationsOf(job.id)
            val finished = rows.firstOrNull { it.id == first.id }
            assertNotNull(finished, "the registration that ran is gone after the restart: $rows")
            assertEquals(
                TaskState.Kind.SUCCEEDED,
                finished.state.kind,
                "the registration that ran did not survive the restart: $rows",
            )

            // And the chain that is armed next does not take the generation of the
            // history: only one chain of a job is current at a time.
            restarted.schedule(job.id, JobSchedule.Periodic(TWO_HOURS))
            restarted.awaitIdle()
            val armed = restarted.registrationsOf(job.id).filter { it.state.kind == TaskState.Kind.ENQUEUED }
            assertEquals(1, armed.size, "the schedule was not armed exactly once: $armed")
            assertEquals(
                SECOND_GENERATION,
                plan.generationOfRegistration(job.id, armed.single().id),
                "the chain took a generation the history already used: " + armed.single().id,
            )
        }

    @AfterEach
    fun tearDown() =
        runBlocking {
            schedulers.forEach { scheduler ->
                runCatching { scheduler.close() }.onFailure { failure ->
                    Logger.withTag("bg-history-test").e(failure) { "the scheduler did not close cleanly" }
                }
            }
            schedulers.clear()
            scopes.forEach { it.cancel() }
            scopes.clear()
            fixtures.forEach { it.close() }
            fixtures.clear()
        }

    /**
     * A job whose history the query can be asked about.
     *
     * The first chain runs and ends in SUCCEEDED, the second chain is cancelled and
     * ends in CANCELLED. Between them the job has two generations, and the newest one
     * is the second - a number that only the history can tell.
     */
    private suspend fun history(): History {
        val fixture = DatabaseTestFixture.onDisk().also { fixtures += it }
        val database = fixture.database()
        val scope = newScope()
        val job = HistoryJob("sync-push")
        val scheduler =
            KmpWorkManagerBackgroundWorkScheduler(
                catalog = HistoryCatalog(listOf(job)),
                database = database,
                clock = clock,
                scope = scope,
                crashReporter = crashReporter,
                zone = TimeZone.UTC,
            ).also { schedulers += it }

        // The first chain: it runs at the deadline of the schedule and ends in
        // SUCCEEDED.
        scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
        scheduler.awaitIdle()
        val first = scheduler.registrationsOf(job.id).single { it.id.endsWith(FIRST_PARENT) }
        clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
        withTimeout(RUN_TIMEOUT) { job.finished.await() }
        awaitState(scheduler, job.id, first.id, TaskState.Kind.SUCCEEDED)

        // The second chain: a *different* schedule replaces the first one, and the job
        // is cancelled, so that the second chain ends in CANCELLED.
        scheduler.schedule(job.id, JobSchedule.Periodic(TWO_HOURS))
        scheduler.awaitIdle()
        val second = scheduler.registrationsOf(job.id).single { it.id.endsWith(FIRST_PARENT) && it.id != first.id }
        scheduler.cancel(job.id)
        scheduler.awaitIdle()
        awaitState(scheduler, job.id, second.id, TaskState.Kind.CANCELLED)

        return History(scheduler = scheduler, job = job, finishedId = first.id, cancelledId = second.id)
    }

    /**
     * The scope of the scheduler under test.
     *
     * Dispatchers.IO and not Dispatchers.Default: the backend runs the worker on the
     * default pool, and a test that blocks a thread there must not take the engine's
     * own threads away from it.
     */
    @Suppress("InjectDispatcher") // the backend runs its engine on real threads; a test dispatcher would not be it
    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /**
     * Waits until the registration [id] of [jobId] is in the state [expected].
     *
     * The only honest way to wait for a registration of a real engine is to ask the
     * engine about it until it answers the expected state. The wait is bounded, and it
     * fails with the state it found instead of passing on a sleep.
     */
    private suspend fun awaitState(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
        id: String,
        expected: TaskState.Kind,
    ) {
        withTimeout(RUN_TIMEOUT) {
            while (true) {
                val row = scheduler.registrationsOf(jobId).firstOrNull { it.id == id }
                val found = row?.state?.kind
                if (found == expected) return@withTimeout
                delay(POLL_MILLIS)
            }
        }
    }

    /** What one test needs to know about the history it asked the backend for. */
    private class History(
        val scheduler: KmpWorkManagerBackgroundWorkScheduler,
        val job: HistoryJob,
        /** The id of the registration that ran and ended in SUCCEEDED. */
        val finishedId: String,
        /** The id of the registration that was cancelled and ended in CANCELLED. */
        val cancelledId: String,
    )

    /** A job that runs once and says that it ran. */
    private class HistoryJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        /** Completed when the work finished. */
        val finished = CompletableDeferred<Unit>()

        override suspend fun run(): JobOutcome {
            finished.complete(Unit)
            return JobOutcome.Success
        }
    }

    /** The catalogue the scheduler resolves the job in. */
    private class HistoryCatalog(private val jobs: List<BackgroundJob>) : BackgroundJobCatalog {
        override fun find(jobId: String): BackgroundJob? = jobs.firstOrNull { it.id == jobId }

        override fun all(): List<BackgroundJob> = jobs
    }

    private companion object {
        /** How long a test waits for the engine to reach a state. */
        val RUN_TIMEOUT: Duration = Duration.parse("30s")

        /** The interval of the first schedule the tests arm. */
        val HOUR: Duration = Duration.parse("1h")

        /** The interval of the second schedule the tests arm. */
        val TWO_HOURS: Duration = Duration.parse("2h")

        /** How long the tests wait between two questions to the backend. */
        const val POLL_MILLIS: Long = 50

        /** What the parent of the first registration of a chain is. */
        const val FIRST_PARENT: String = "@first"

        /** The generation of the chain that ran. */
        const val FIRST_GENERATION: Long = 1

        /** The generation of the chain that was cancelled. */
        const val SECOND_GENERATION: Long = 2

        /** The generation of the chain that is armed after the two of them. */
        const val THIRD_GENERATION: Long = 3
    }
}
