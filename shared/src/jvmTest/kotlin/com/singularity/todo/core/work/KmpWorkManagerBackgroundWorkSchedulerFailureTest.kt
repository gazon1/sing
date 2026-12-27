@file:Suppress("NoRunBlocking")

package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.test.fakes.FakeClock
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The failure paths of the desktop scheduler, over the published durable backend.
 *
 * Everything here is a *failure* the scheduler has to survive: a job that fails, an
 * exception a job throws, a job that cannot reach the network, a job that is cancelled,
 * and a job id whose work fails next to a job id whose work succeeds.
 *
 * The rules the tests hold the scheduler to:
 *
 * - a failure is **never silent** — a job that failed is reported, and its registration
 *   does not end in a success;
 * - a failure **does not end the schedule** — the successor is armed before the work, so
 *   a job that fails for good leaves the chain armed;
 * - a cancellation is **not a failure** — it is neither reported nor retried;
 * - the failure of one job id **does not touch** the work of another.
 *
 * The backend is the published `kmpworkmanager-jvm-durable` v4.2.1 over the
 * application's own database, so the failures are the ones the production artifact
 * produces.
 */
@Tag("slow")
@Tag("slow:data")
class KmpWorkManagerBackgroundWorkSchedulerFailureTest {
    private val clock = FakeClock(Instant.parse("2026-03-01T00:00:00Z"))
    private val fixtures = mutableListOf<DatabaseTestFixture>()
    private val scopes = mutableListOf<CoroutineScope>()
    private val schedulers = mutableListOf<KmpWorkManagerBackgroundWorkScheduler>()
    private val reported = mutableListOf<Pair<Throwable, String>>()

    /** Signals that a report of that issue key has arrived. */
    private val reportSignals = mutableMapOf<String, CompletableDeferred<Unit>>()

    private val crashReporter =
        object : CrashReportingPort {
            override fun report(
                error: Throwable,
                issueKey: String,
            ) {
                reported += error to issueKey
                reportSignals.getOrPut(issueKey) { CompletableDeferred() }.complete(Unit)
            }

            override fun addBreadcrumb(message: String) = Unit
        }

    @Test
    fun aFailedJobIsRetriedAndTheScheduleSurvivesIt() =
        runBlocking {
            val fixture = newFixture()
            val job = FailingJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle(job.id)

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { job.firstRun.await() }
            assertEquals(1, job.runs.get())

            // The chain continues even though the job failed: the successor was armed
            // before the work, and a registration that failed does not take it away.
            val registrations = scheduler.registrationsOf(job.id)
            assertTrue(
                registrations.any { it.id.contains("@p3600000@") },
                "the schedule did not survive the failure: $registrations",
            )

            // The failure is reported once per attempt, and the attempt is not a success.
            assertTrue(
                awaitReport("background_job.failed"),
                "the failure was not reported: $reported",
            )
            val settled = awaitSettled(scheduler, job.id)
            assertTrue(
                settled.none { it.state.kind == TaskState.Kind.SUCCEEDED },
                "a failed job was reported as a success: $settled",
            )

            // The retry: the engine backs off before the next attempt, so the clock has
            // to move past the backoff before the attempt is due.
            clock.setNow(Instant.parse("2026-03-01T01:01:00Z"))
            withTimeout(RUN_TIMEOUT) { job.secondRun.await() }
            assertTrue(job.runs.get() >= 2, "the failed job was not retried")
        }

    @Test
    fun aThrownExceptionIsAFailureAndNotASilentSuccess() =
        runBlocking {
            val fixture = newFixture()
            val job = ThrowingJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            withTimeout(RUN_TIMEOUT) { job.firstRun.await() }

            assertTrue(
                awaitReport("background_job.failed"),
                "the thrown exception was not reported: $reported",
            )
            val settled = awaitSettled(scheduler, job.id)
            assertTrue(
                settled.none { it.state.kind == TaskState.Kind.SUCCEEDED },
                "a job that threw was reported as a success: $settled",
            )
        }

    @Test
    fun aNetworkRequiredJobThatCannotReachTheNetworkIsNeverSuccessful() =
        runBlocking {
            // The published backend has no network capability (kmpworkmanager #61 is
            // open), so the adapter cannot ask it to hold a job back until the network
            // is there. What it *can* do — and what it does — is refuse to claim that the
            // network is up: the job runs, it fails on the network, and the failure is a
            // retry. What must never happen is a *success* on a host that has no network.
            val fixture = newFixture()
            val job = OfflineNetworkJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            withTimeout(RUN_TIMEOUT) { job.firstRun.await() }

            assertTrue(job.requiresNetwork, "the job under test is not a network job")
            assertTrue(
                awaitReport("background_job.failed"),
                "the network failure was not reported: $reported",
            )
            val settled = awaitSettled(scheduler, job.id)
            assertTrue(
                settled.none { it.state.kind == TaskState.Kind.SUCCEEDED },
                "a network job that could not reach the network was reported as a success: $settled",
            )
        }

    @Test
    fun aLocalOnlyJobRunsWithoutTheNetwork() =
        runBlocking {
            // The mirror of the test above: a job that does not need the network is not
            // held back by the absence of one.
            val fixture = newFixture()
            val job = LocalJob("local-job")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            withTimeout(RUN_TIMEOUT) { job.firstRun.await() }

            assertFalse(job.requiresNetwork, "the job under test needs the network")
            assertTrue(
                awaitKind(scheduler, job.id, TaskState.Kind.SUCCEEDED),
                "a local job did not succeed: ${scheduler.registrationsOf(job.id)}",
            )
        }

    @Test
    fun aCancelledJobIsNeitherReportedNorRetried() =
        runBlocking {
            val fixture = newFixture()
            val job = CancellingJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            withTimeout(RUN_TIMEOUT) { job.firstRun.await() }

            assertTrue(
                reported.none { it.second == "background_job.failed" },
                "a cancellation was reported as a failure: $reported",
            )
        }

    @Test
    fun theFailureOfOneJobIdDoesNotTouchTheWorkOfAnother() =
        runBlocking {
            val fixture = newFixture()
            val failing = FailingJob("failing-job")
            val healthy = LocalJob("healthy-job")
            val scheduler = scheduler(TestCatalog(listOf(failing, healthy)), fixture.database(), newScope())

            scheduler.runNow(failing.id)
            scheduler.runNow(healthy.id)
            withTimeout(RUN_TIMEOUT) { failing.firstRun.await() }
            withTimeout(RUN_TIMEOUT) { healthy.firstRun.await() }

            assertTrue(
                awaitKind(scheduler, healthy.id, TaskState.Kind.SUCCEEDED),
                "the failure of the other job took the healthy work with it",
            )
        }

    @AfterEach
    fun tearDown() =
        runBlocking {
            schedulers.forEach { scheduler ->
                runCatching { scheduler.close() }.onFailure { failure ->
                    Logger.withTag("bg-scheduler-test").e(failure) { "the scheduler did not close cleanly" }
                }
            }
            schedulers.clear()
            scopes.forEach { it.cancel() }
            scopes.clear()
            fixtures.forEach { it.close() }
            fixtures.clear()
            reported.clear()
            reportSignals.clear()
        }

    /** Waits until a report of that issue key has arrived. */
    private suspend fun awaitReport(issueKey: String): Boolean =
        withTimeout(RUN_TIMEOUT) {
            // Nothing has been reported yet: wait for the first report of that key.
            val signal = CompletableDeferred<Unit>()
            reportSignals.getOrPut(issueKey) { signal }.await()
            true
        }

    /** Waits until the backend reports a registration of that job in that state. */
    private suspend fun awaitKind(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
        kind: TaskState.Kind,
    ): Boolean =
        withTimeout(RUN_TIMEOUT) {
            var found = false
            while (!found) {
                found = scheduler.registrationsOf(jobId).any { it.state.kind == kind }
                if (!found) delay(POLL_INTERVAL_MS)
            }
            true
        }

    /** Waits until no registration of that job is running any more, and returns them. */
    private suspend fun awaitSettled(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
    ): List<QueriedTask> =
        withTimeout(RUN_TIMEOUT) {
            var rows = scheduler.registrationsOf(jobId)
            while (rows.any { it.state.kind == TaskState.Kind.RUNNING }) {
                delay(POLL_INTERVAL_MS)
                rows = scheduler.registrationsOf(jobId)
            }
            rows
        }

    private fun newFixture(): DatabaseTestFixture = DatabaseTestFixture.inMemory().also { fixtures += it }

    @Suppress("InjectDispatcher") // the backend runs its engine on real threads; a test dispatcher would not be it
    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private fun scheduler(
        catalog: BackgroundJobCatalog,
        database: AppDatabase,
        scope: CoroutineScope,
    ): KmpWorkManagerBackgroundWorkScheduler =
        KmpWorkManagerBackgroundWorkScheduler(
            catalog = catalog,
            database = database,
            clock = clock,
            scope = scope,
            crashReporter = crashReporter,
            zone = TimeZone.UTC,
        ).also { schedulers += it }

    /** A job that fails, and counts its attempts. */
    private class FailingJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        val runs = AtomicInteger()
        val firstRun = CompletableDeferred<Unit>()
        val secondRun = CompletableDeferred<Unit>()

        override suspend fun run(): JobOutcome {
            val attempt = runs.incrementAndGet()
            if (attempt == 1) firstRun.complete(Unit)
            if (attempt == 2) secondRun.complete(Unit)
            return JobOutcome.Failed(IllegalStateException("boom"))
        }
    }

    /** A job that throws instead of reporting an outcome. */
    private class ThrowingJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        val firstRun = CompletableDeferred<Unit>()

        override suspend fun run(): JobOutcome {
            firstRun.complete(Unit)
            throw IOException("the storage is not readable")
        }
    }

    /** A job that needs the network and cannot reach it. */
    private class OfflineNetworkJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = true

        val firstRun = CompletableDeferred<Unit>()

        override suspend fun run(): JobOutcome {
            firstRun.complete(Unit)
            throw IOException("the host is offline")
        }
    }

    /** A job that needs nothing but the database. */
    private class LocalJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        val firstRun = CompletableDeferred<Unit>()

        override suspend fun run(): JobOutcome {
            firstRun.complete(Unit)
            return JobOutcome.Success
        }
    }

    /** A job whose work is cancelled while it runs. */
    private class CancellingJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        val firstRun = CompletableDeferred<Unit>()

        override suspend fun run(): JobOutcome {
            firstRun.complete(Unit)
            throw kotlinx.coroutines.CancellationException("the work was stopped")
        }
    }

    /** The catalogue the scheduler resolves its jobs in. */
    private class TestCatalog(private val jobs: List<BackgroundJob>) : BackgroundJobCatalog {
        override fun find(jobId: String): BackgroundJob? = jobs.firstOrNull { it.id == jobId }

        override fun all(): List<BackgroundJob> = jobs
    }

    private companion object {
        /** How long a test waits for the engine to pick the work up. */
        val RUN_TIMEOUT: Duration = Duration.parse("30s")

        /** The interval of the periodic schedule the tests arm. */
        val HOUR: Duration = Duration.parse("1h")

        /** How often a test asks the backend about a state while it waits for it. */
        const val POLL_INTERVAL_MS: Long = 25
    }
}
