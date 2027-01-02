@file:Suppress("NoRunBlocking")

package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.test.fakes.FakeClock
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.kind
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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
 * it *and the application that closed the database*, a replaced chain does not come back,
 * a second process is refused the ownership, and closing the scheduler leaves the
 * application's database open.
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
 *
 * ## Why the tests do not wait a fixed second to prove that nothing happened
 *
 * "The job did not run" is not proved by sleeping: the sleep would end whether the engine
 * had polled or not. Every such assertion here is proved by a *state the backend reports*
 * — a registration the backend refused to claim is in the `CANCELLED` state — and by a
 * positive observation that the engine was alive and polling past the deadline (another
 * job of the same scheduler ran). A test that waits for a state has no arbitrary window in
 * it, and it cannot pass by accident.
 */
@Tag("slow")
@Tag("slow:data")
@Suppress("LargeClass") // the scheduler's contract is one story: the fence, the cancellation and the ownership
class KmpWorkManagerBackgroundWorkSchedulerTest {
    private val clock = FakeClock(Instant.parse("2026-03-01T00:00:00Z"))
    private val fixtures = mutableListOf<DatabaseTestFixture>()
    private val scopes = mutableListOf<CoroutineScope>()
    private val schedulers = mutableListOf<KmpWorkManagerBackgroundWorkScheduler>()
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

    @Test
    fun anUnknownJobIdIsRefused() {
        val fixture = newFixture()
        val scheduler = scheduler(TestCatalog(listOf(TestJob("sync-push"))), fixture.database(), newScope())
        assertFailsWith<IllegalStateException> { scheduler.runNow("no-such-job") }
    }

    @Test
    fun runNowRunsTheJob() =
        runBlocking {
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())
            scheduler.runNow(job.id)
            withTimeout(RUN_TIMEOUT) { job.finished.await() }
        }

    @Test
    fun theFailureOfOneJobIdDoesNotTakeTheWorkOfAnother() =
        runBlocking {
            // A failure is the failure of one job: it is reported once, it is retried
            // within the cap and it ends the chain it belongs to. It must not reach the
            // work of another job — the chains are separate, and a job that fails must
            // not take the schedule of its neighbour with it.
            val fixture = newFixture()
            val failing = FailingJob("failing-job")
            val healthy = TestJob("healthy-job")
            val scheduler = scheduler(TestCatalog(listOf(failing, healthy)), fixture.database(), newScope())

            scheduler.runNow(failing.id)
            scheduler.runNow(healthy.id)
            scheduler.awaitIdle()

            withTimeout(RUN_TIMEOUT) { failing.started.await() }
            withTimeout(RUN_TIMEOUT) { healthy.finished.await() }

            val registration = scheduler.registrationsOf(healthy.id).single()
            val state = awaitTerminalState(scheduler, healthy.id, registration.id)
            assertEquals(
                TaskState.Kind.SUCCEEDED,
                state,
                "the failure of the other job took the healthy work with it",
            )

            withTimeout(RUN_TIMEOUT) {
                while (reported.none { it.second == "background_job.failed" }) {
                    delay(POLL_MILLIS)
                }
            }
        }

    @Test
    fun closingTheSchedulerLeavesTheApplicationDatabaseOpen() =
        runBlocking {
            // The application owns the database and its lifecycle; the backend never closes
            // a database it was given. A scheduler that closed it would take the whole
            // application down with it.
            val fixture = newFixture()
            val database = fixture.database()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), database, newScope())
            scheduler.runNow(job.id)
            withTimeout(RUN_TIMEOUT) { job.finished.await() }
            scheduler.close()
            // The database is still usable: a scheduler that had closed it would answer
            // this query with an exception instead of an empty list.
            assertTrue(database.syncStateDao().profileIncarnations().isEmpty())
        }

    @Test
    fun theArmedScheduleSurvivesTheSchedulerThatArmedIt() =
        runBlocking {
            // The first scheduler arms a periodic schedule and goes away. The second one
            // opens the same *file* and finds the schedule still armed — which is the
            // guarantee the in-process scheduler never had. The database is closed and
            // opened again in between, so what survives is the file, not an open handle.
            val fixture = newFixture(onDisk = true)
            val database = fixture.database()
            val scope = newScope()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job))

            val first = scheduler(catalog, database, scope)
            first.schedule(job.id, JobSchedule.Periodic(HOUR))
            first.awaitIdle()
            val armed = first.registrationsOf(job.id).single()
            first.close()
            database.close()

            // The application starts again: a new database over the same file.
            val reopened = fixture.reopen()
            val second = scheduler(catalog, reopened, scope)

            // Half an hour later: a scheduler that re-armed the schedule instead of
            // keeping the armed registration would move the deadline to 01:30.
            clock.setNow(Instant.parse("2026-03-01T00:30:00Z"))
            second.schedule(job.id, JobSchedule.Periodic(HOUR))
            second.awaitIdle()

            val registrations = second.registrationsOf(job.id)
            assertEquals(1, registrations.size, "the schedule was armed twice: $registrations")
            assertEquals(armed.id, registrations.single().id, "the armed registration changed")

            // The original deadline is the one that fires: 01:00, not 01:30.
            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { job.finished.await() }

            // The chain continues: the run armed its own successor.
            val afterRun = second.registrationsOf(job.id)
            assertEquals(2, afterRun.size, "the schedule did not continue: $afterRun")
        }

    @Test
    fun aBoundaryMissedWhileTheApplicationWasClosedIsCaughtUpByOneLateRun() =
        runBlocking {
            // The application arms a daily schedule and closes. Two daily boundaries pass
            // while it is closed: the desktop has nothing behind it that could wake the
            // process up at them, so nothing runs *at* the moment they pass. What the
            // next start does is catch the missed registration up — once, and late — and
            // continue the chain at the next boundary.
            val fixture = newFixture(onDisk = true)
            val database = fixture.database()
            val scope = newScope()
            val job = TestJob("sync-push")
            val opener = TestJob("opener")
            val catalog = TestCatalog(listOf(job, opener))

            val first = scheduler(catalog, database, scope)
            first.schedule(job.id, JobSchedule.Daily(3, 0))
            first.awaitIdle()
            val armed = first.registrationsOf(job.id).single()
            first.close()
            database.close()

            // The application was closed for two days: the boundary of the first day and
            // the one of the second day were both missed.
            clock.setNow(Instant.parse("2026-03-03T05:00:00Z"))

            val reopened = fixture.reopen()
            val second = scheduler(catalog, reopened, scope)
            // Any command opens the backend, and the backend is what runs the work. The
            // opener is due a minute later, so it is the observation that the engine
            // polled *after* the catch-up run.
            second.schedule(opener.id, JobSchedule.Daily(5, 1))
            second.awaitIdle()

            // The registration that was due is executed — late: the clock stands two
            // boundaries past the one that was missed.
            withTimeout(RUN_TIMEOUT) { job.finished.await() }
            assertEquals(1, job.runs.get(), "the missed boundaries were replayed one by one")

            // The chain continues: the successor of the catch-up run is armed.
            val successor = second.registrationsOf(job.id).single { it.state.kind == TaskState.Kind.ENQUEUED }
            assertNotEquals(armed.id, successor.id, "the chain did not continue")

            // The engine polls again, a minute later: the opener runs, and the successor
            // of the catch-up run is still pending — it is not due, so the boundary that
            // was missed is not replayed one boundary after another.
            clock.setNow(Instant.parse("2026-03-03T05:01:00Z"))
            withTimeout(RUN_TIMEOUT) { opener.finished.await() }
            val successorRow = second.registrationsOf(job.id).first { it.id == successor.id }
            assertEquals(
                TaskState.Kind.ENQUEUED,
                successorRow.state.kind,
                "the missed boundary was replayed",
            )
            assertEquals(1, job.runs.get(), "the missed boundaries were replayed one by one")

            // And the next boundary is the next day: the chain is alive, one boundary
            // after the one that was missed.
            clock.setNow(Instant.parse("2026-03-04T03:00:00Z"))
            awaitRuns(job.runs, 2)
        }

    @Test
    fun aCancelledJobNeverRuns() =
        runBlocking {
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val probe = TestJob("probe")
            val scheduler = scheduler(TestCatalog(listOf(job, probe)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
            scheduler.schedule(probe.id, JobSchedule.Daily(4, 0))
            scheduler.awaitIdle()
            scheduler.cancel(job.id)
            scheduler.awaitIdle()

            val cancelled = scheduler.registrationsOf(job.id).single()
            assertEquals(TaskState.Kind.CANCELLED, cancelled.state.kind)

            // The probe is due *after* the cancelled job's deadline, so the probe running
            // is the proof that the engine polled past that deadline.
            clock.setNow(Instant.parse("2026-03-01T04:00:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }

            assertFalse(job.finished.isCompleted, "a cancelled job ran")
            assertEquals(
                TaskState.Kind.CANCELLED,
                scheduler
                    .registrationsOf(job.id)
                    .single()
                    .state.kind,
                "the cancelled registration was claimed after all",
            )
        }

    @Test
    fun aJobThatIsCancelledWhileItRunsDoesNotArmASuccessor() =
        runBlocking {
            // The backend does not stop a running work item, so a cancellation that
            // arrives while the work runs cannot be carried out by the backend. The
            // chain is therefore disarmed in the process instead — and the run that is
            // already on its way must not do the work either and must not leave a
            // successor behind: a cancelled job that comes back is a job the user
            // cancelled and that keeps running.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val probe = TestJob("probe")
            val catalog = TestCatalog(listOf(job, probe), blockedJob = job.id)
            val scheduler = scheduler(catalog, fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.schedule(probe.id, JobSchedule.Daily(2, 0))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            assertTrue(awaitLatch(catalog.entered), "the work was never claimed")

            // The user cancels while the work is running.
            scheduler.cancel(job.id)
            scheduler.awaitIdle()

            catalog.release.countDown()

            // The worker of the cancelled registration runs, and it refuses to do the
            // work: the job was disarmed while the worker was waiting for it.
            val state = awaitTerminalState(scheduler, job.id, FIRST_CHAIN_ID)
            assertTrue(state in TERMINAL_STATES, "the cancelled registration is still alive: $state")

            // The chain did not continue itself: nothing of it is armed any more.
            val armed = scheduler.registrationsOf(job.id).filter { it.state.kind == TaskState.Kind.ENQUEUED }
            assertTrue(armed.isEmpty(), "the cancelled chain came back: $armed")

            // The probe is due after the cancelled job's deadline (01:00), so its running
            // is the proof that the engine polled past that deadline — and the cancelled
            // job did not run at all.
            clock.setNow(Instant.parse("2026-03-01T02:00:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }
            assertFalse(job.finished.isCompleted, "the cancelled job did the work")
        }

    @Test
    fun aCancelledJobStopsTheWorkThatIsRunning() =
        runBlocking {
            // The backend refuses the cancellation of a running work item and says so —
            // it does not stop the work. The adapter is what stops it: the coroutine the
            // worker runs the job in is cancelled, and the job's own `run` sees the
            // cancellation. Without that, the work the user cancelled would go on until
            // it finished on its own.
            val fixture = newFixture()
            val job = BlockingJob("sync-push")
            val probe = TestJob("probe")
            val scheduler = scheduler(TestCatalog(listOf(job, probe)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.schedule(probe.id, JobSchedule.Daily(2, 0))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { job.started.await() }

            // The user cancels while the work is running.
            scheduler.cancel(job.id)
            scheduler.awaitIdle()

            // The work stopped: the job's own run saw the cancellation.
            withTimeout(RUN_TIMEOUT) { job.stopped.await() }

            // Nothing of the chain is armed any more: the successor the fired
            // generation armed before the work went with the cancellation.
            val armed = scheduler.registrationsOf(job.id).filter { it.state.kind == TaskState.Kind.ENQUEUED }
            assertTrue(armed.isEmpty(), "the cancelled chain is armed again: $armed")

            // The probe is due after the cancelled job's deadline: its running is the
            // proof that the engine polled past that deadline without running the
            // cancelled job a second time.
            clock.setNow(Instant.parse("2026-03-01T02:00:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }
            assertEquals(1, job.runs.get(), "the cancelled job ran again")
        }

    @Test
    fun aReplacementStopsTheGenerationThatIsRunning() =
        runBlocking {
            // A replacement is not only a new chain: the generation it replaces must stop
            // doing the work. The side effect of a schedule the user has already changed
            // is the thing a replacement exists to prevent.
            val fixture = newFixture()
            val job = BlockingJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { job.started.await() }

            // The application replaces the schedule while the old generation runs.
            scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
            scheduler.awaitIdle()

            // The old generation stopped.
            withTimeout(RUN_TIMEOUT) { job.stopped.await() }

            // The new chain is the only armed one: the successor of the old generation
            // went with it.
            val armed = scheduler.registrationsOf(job.id).filter { it.state.kind == TaskState.Kind.ENQUEUED }
            assertEquals(
                listOf("bg-sync-push@d3:0@2@first"),
                armed.map { it.id },
                "the replaced chain is armed next to the new one",
            )
        }

    @Test
    fun aRepeatedCancelIsSafe() =
        runBlocking {
            // Cancelling twice is what a user does when a button is pressed twice, and
            // the second cancellation must not undo the first or fail: the job stays
            // cancelled and nothing is armed for it.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            scheduler.cancel(job.id)
            scheduler.awaitIdle()
            scheduler.cancel(job.id)
            scheduler.awaitIdle()

            val armed = scheduler.registrationsOf(job.id).filter { it.state.kind == TaskState.Kind.ENQUEUED }
            assertTrue(armed.isEmpty(), "the cancelled job is armed again: $armed")
            assertTrue(
                reported.none { it.second == "background_job.cancel_failed" },
                "the second cancellation failed: $reported",
            )
        }

    @Test
    fun aNewOwnerTakesOverAfterTheOwnerCrashed() =
        runBlocking {
            // The ownership is a lease, and a process that dies cannot give it back — it
            // is gone. The lease expires and the next owner takes over; the window is
            // short and it is the price of a single owner. What must not happen is two
            // owners running the work at the same time, and it cannot: the crashed
            // owner is dead with its scope.
            val fixture = newFixture(onDisk = true)
            val database = fixture.database()
            val crashedScope = newScope()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job))

            val crashed = scheduler(catalog, database, crashedScope)
            crashed.schedule(job.id, JobSchedule.Periodic(HOUR))
            crashed.awaitIdle()

            // The crash: the process is gone without closing the scheduler, so nothing
            // releases the lease — and the file goes with it, which is what the
            // operating system does to a process that dies. The lease row stays in
            // the file; that is the whole point of a lease.
            crashedScope.cancel()
            database.close()

            // The next owner arrives while the lease is still valid: it is refused, and
            // it says so instead of pretending to schedule.
            val second = scheduler(catalog, fixture.reopen(), newScope())
            second.schedule(job.id, JobSchedule.Periodic(HOUR))
            second.awaitIdle()
            assertTrue(
                reported.any { it.second == "background_job.backend_unavailable" },
                "the lease of the crashed owner was not respected: $reported",
            )

            // The lease expires: the owner that is alive takes the database over, and
            // the schedule that the crashed owner armed is still there.
            clock.setNow(Instant.parse("2026-03-01T00:10:00Z"))
            reported.clear()
            second.schedule(job.id, JobSchedule.Periodic(HOUR))
            second.awaitIdle()

            assertFalse(
                reported.any { it.second == "background_job.backend_unavailable" },
                "the ownership was not taken over after the lease expired: $reported",
            )
            assertTrue(
                second.registrationsOf(job.id).isNotEmpty(),
                "the new owner owns nothing",
            )
        }

    @Test
    fun aDowngradedApplicationLeavesTheSchedulerRowsAlone() =
        runBlocking {
            // The scheduler tables are not Room entities: an older build opens the same
            // database file, validates the same identity hash and ignores the extra
            // tables. The rows are left behind — inert rather than lost — and rolling
            // forward again finds them under the backend's own schema version.
            val fixture = newFixture(onDisk = true)
            val database = fixture.database()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job))

            val scheduler = scheduler(catalog, database, newScope())
            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            val armed = scheduler.registrationsOf(job.id).single()
            scheduler.close()
            database.close()

            // The downgraded build: the same database file, opened by an application
            // that has no scheduler at all.
            val downgraded = fixture.reopen()
            assertTrue(
                downgraded.syncStateDao().profileIncarnations().isEmpty(),
                "the downgraded application cannot use the database",
            )

            // The rows are not its data and it does not touch them.
            val rows =
                fixture.connect().use { connection ->
                    connection.prepare("SELECT COUNT(*) FROM kmp_scheduler_task").use { statement ->
                        assertTrue(statement.step(), "the scheduler's rows cannot be read")
                        statement.getLong(0).toInt()
                    }
                }
            assertEquals(1, rows, "the downgraded application changed the scheduler's rows")

            // Rolling forward again finds the schedule where it was.
            val rolledForward = scheduler(catalog, downgraded, newScope())
            rolledForward.schedule(job.id, JobSchedule.Periodic(HOUR))
            rolledForward.awaitIdle()

            val registrations = rolledForward.registrationsOf(job.id)
            assertEquals(1, registrations.size, "the schedule was armed twice: $registrations")
            assertEquals(armed.id, registrations.single().id, "the armed registration changed")
        }

    @Test
    fun aDifferentScheduleReplacesTheOldChain() =
        runBlocking {
            // A job runs on one schedule, not on two. The old chain is cancelled when a
            // different schedule arrives, so the boundary the old chain was armed for
            // passes without the job running, and the new boundary runs it once.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val probe = TestJob("probe")
            val scheduler = scheduler(TestCatalog(listOf(job, probe)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.schedule(probe.id, JobSchedule.Daily(2, 0))
            scheduler.awaitIdle()
            val old = scheduler.registrationsOf(job.id).single()

            scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
            scheduler.awaitIdle()

            val registrations = scheduler.registrationsOf(job.id)
            assertEquals(2, registrations.size, "the replacement did not take the old chain away: $registrations")
            assertEquals(
                TaskState.Kind.CANCELLED,
                registrations.first { it.id == old.id }.state.kind,
                "the old chain was not cancelled",
            )

            // The probe is due after the old chain's deadline (01:00) and before the new
            // chain's one (03:00): its running is the proof that the engine polled past
            // the old deadline without picking the replaced chain up.
            clock.setNow(Instant.parse("2026-03-01T02:00:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }
            assertFalse(job.finished.isCompleted, "the replaced schedule ran")

            // The new chain fires on its own boundary.
            clock.setNow(Instant.parse("2026-03-01T03:00:00Z"))
            withTimeout(RUN_TIMEOUT) { job.finished.await() }
        }

    @Test
    fun aReplacementOfAPendingChainLeavesTheNewChainArmed() =
        runBlocking {
            // The replacement is armed with the backend's *keep* policy: a registration
            // that is already there is left alone rather than armed twice. The policy
            // is only safe because the id of a registration names the generation it
            // belongs to — the new chain has an id of its own, so the keep policy keeps
            // the old chain's timer and arms the new one instead of swallowing it.
            //
            // This is the state the crash between the two operations of a replacement
            // leaves behind, and the state the generation fencing has to survive: the
            // old chain is still there, and it must neither do the work nor continue
            // itself.
            //
            // The database is a file: the schedule has to survive the application, not
            // only the scheduler.
            val fixture = newFixture(onDisk = true)
            val job = TestJob("sync-push")
            val probe = TestJob("probe")
            val scheduler = scheduler(TestCatalog(listOf(job, probe)), fixture.database(), newScope())

            // The chain of the first generation is armed and waiting.
            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.schedule(probe.id, JobSchedule.Daily(2, 0))
            scheduler.awaitIdle()
            val old = scheduler.registrationsOf(job.id).single()
            assertEquals(FIRST_CHAIN_ID, old.id, "the chain that was armed is not the one of the first generation")
            assertEquals(TaskState.Kind.ENQUEUED, old.state.kind, "the chain was not pending")

            // The replacement arrives before the chain fires.
            scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
            scheduler.awaitIdle()

            val registrations = scheduler.registrationsOf(job.id)
            assertEquals(
                2,
                registrations.size,
                "the replacement left neither the old chain nor the new one behind: $registrations",
            )
            assertEquals(
                TaskState.Kind.CANCELLED,
                registrations.first { it.id == old.id }.state.kind,
                "the old chain can still run",
            )
            val fresh = registrations.first { it.id != old.id }
            assertEquals(
                TaskState.Kind.ENQUEUED,
                fresh.state.kind,
                "the new chain is not armed: $registrations",
            )

            // The deadline of the old chain passes. The probe is due after it and before
            // the deadline of the new chain, so the probe running is the proof that the
            // engine polled past the deadline of the old chain without picking it up.
            clock.setNow(Instant.parse("2026-03-01T02:00:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }
            assertFalse(job.finished.isCompleted, "the replaced chain did the work")

            // The new chain fires on its own boundary: it exists, and it can do the work.
            clock.setNow(Instant.parse("2026-03-01T03:00:00Z"))
            withTimeout(RUN_TIMEOUT) { job.finished.await() }

            // The chain that continued itself is the new one. The old generation has no
            // successor: a replaced chain may not come back.
            val after = scheduler.registrationsOf(job.id)
            assertTrue(
                after.none { it.id.startsWith(SUCCESSOR_PREFIX) && it.id != FIRST_CHAIN_ID },
                "the replaced chain continued itself: $after",
            )
            assertTrue(
                after.any { it.id.startsWith(NEW_CHAIN_PREFIX) },
                "the new chain did not continue itself: $after",
            )
        }

    @Test
    fun aPendingPushDoesNotCancelThePeriodicSchedule() =
        runBlocking {
            // The sync scheduler's push and its periodic schedule are one job. The push
            // must not take the periodic chain away: a sign-in would otherwise cancel
            // the polling the application armed at start-up.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            scheduler.runNow(job.id)
            scheduler.awaitIdle()

            val registrations = scheduler.registrationsOf(job.id)
            assertEquals(2, registrations.size, "the push took the periodic schedule away: $registrations")
            assertTrue(
                registrations.any { it.id.contains("@p3600000@") },
                "the periodic chain is gone: $registrations",
            )
            assertTrue(
                registrations.any { it.id.contains("@ondemand@") },
                "the immediate run is gone: $registrations",
            )
        }

    @Test
    fun aSecondSchedulerOverTheSameDatabaseIsRefusedTheOwnership() =
        runBlocking {
            // The desktop runs a second process over the same database file (the tool
            // server). That process must be able to start, but it must not claim work it
            // does not own: the backend refuses the ownership lease, and the adapter
            // reports the refusal instead of pretending to schedule.
            val fixture = newFixture()
            val database = fixture.database()
            val scope = newScope()
            val ownerJob = TestJob("owner-job")
            val intruderJob = TestJob("intruder-job")
            val catalog = TestCatalog(listOf(ownerJob, intruderJob))
            val owner = scheduler(catalog, database, scope)
            val intruder = scheduler(catalog, database, scope)

            // The first scheduler takes the ownership when it arms its first schedule.
            owner.schedule(ownerJob.id, JobSchedule.Periodic(HOUR))
            owner.awaitIdle()

            intruder.runNow(intruderJob.id)
            intruder.awaitIdle()

            assertTrue(
                reported.any { it.second == "background_job.backend_unavailable" },
                "the refused ownership was not reported: $reported",
            )
            // The intruder armed nothing: it has no backend at all.
            assertTrue(intruder.registrationsOf(intruderJob.id).isEmpty())

            // The owner's own work still runs: the engine that owns the database works.
            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { ownerJob.finished.await() }
            assertFalse(intruderJob.finished.isCompleted, "the intruder ran the work it does not own")
        }

    @Test
    fun theSchedulerReleasesTheOwnershipOnClose() =
        runBlocking {
            // The ownership is a lease, and a lease that is only left to expire would keep
            // the database unusable for the lease duration after every restart. The close
            // releases it, so the next owner takes over at once.
            val fixture = newFixture()
            val database = fixture.database()
            val scope = newScope()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job))

            val first = scheduler(catalog, database, scope)
            first.schedule(job.id, JobSchedule.Periodic(HOUR))
            first.awaitIdle()
            first.close()

            val second = scheduler(catalog, database, scope)
            second.schedule(job.id, JobSchedule.Periodic(HOUR))
            second.awaitIdle()

            assertFalse(
                reported.any { it.second == "background_job.backend_unavailable" },
                "the ownership was not released: $reported",
            )
            // The second scheduler has a backend of its own: the query answers.
            assertTrue(second.registrationsOf(job.id).isNotEmpty())
        }

    @Test
    fun aCommandAfterTheCloseIsRefused() =
        runBlocking {
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())
            scheduler.close()
            scheduler.runNow(job.id)
            assertTrue(
                reported.any { it.second == "background_job.command_rejected" },
                "the refused command was not reported: $reported",
            )
        }

    @Test
    fun closingTheSchedulerTwiceIsSafe() =
        runBlocking {
            val fixture = newFixture()
            val scheduler = scheduler(TestCatalog(listOf(TestJob("sync-push"))), fixture.database(), newScope())
            scheduler.close()
            scheduler.close()
        }

    @Test
    fun closingTheSchedulerWhileTheEngineRunsIsSafe() =
        runBlocking {
            // The close waits for the running work, and the work waits for the test: the
            // close has to finish once the work is let go, and it has to leave the
            // database without an owner behind.
            val fixture = newFixture()
            val database = fixture.database()
            val scope = newScope()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job), blockedJob = job.id)
            val scheduler = scheduler(catalog, database, scope)

            scheduler.runNow(job.id)
            assertTrue(awaitLatch(catalog.entered), "the work was never claimed")

            val closing = async { scheduler.close() }
            catalog.release.countDown()
            withTimeout(RUN_TIMEOUT) { closing.await() }

            // The ownership is gone: another scheduler takes over the same database.
            val second = scheduler(TestCatalog(listOf(job)), database, scope)
            second.schedule(job.id, JobSchedule.Periodic(HOUR))
            second.awaitIdle()
            assertFalse(
                reported.any { it.second == "background_job.backend_unavailable" },
                "the ownership was left behind: $reported",
            )
        }

    @Test
    fun aCancelledScopeRefusesFurtherCommands() =
        runBlocking {
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scope = newScope()
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), scope)
            scope.cancel()
            scheduler.runNow(job.id)
            assertTrue(
                reported.any { it.second == "background_job.command_rejected" },
                "the refused command was not reported: $reported",
            )
            // The close still works on a cancelled scope: it has to release the lease.
            scheduler.close()
        }

    @Test
    fun theOldChainDoesNotComeBackAfterAReplacementWhileTheJobRuns() =
        runBlocking {
            // The race the lock exists for: the old generation is running, the
            // application replaces the schedule, and the old generation then tries to
            // register its successor. The successor must not come back — the backend runs
            // the worker on its own coroutine, so a sequential command processor alone
            // would not have prevented it.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job), blockedJob = job.id)
            val scheduler = scheduler(catalog, fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            assertTrue(awaitLatch(catalog.entered), "the work was never claimed")

            // The application replaces the schedule while the old generation runs.
            scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
            scheduler.awaitIdle()

            // The old generation is let go: it must not arm the old chain again, and it
            // must not do the work either — the schedule it was armed with is not the
            // schedule of the job any more.
            catalog.release.countDown()
            val state = awaitTerminalState(scheduler, job.id, FIRST_CHAIN_ID)
            assertTrue(state in TERMINAL_STATES, "the old generation is still alive: $state")
            assertFalse(job.finished.isCompleted, "the replaced generation did the work")

            val ids = scheduler.registrationsOf(job.id).map { it.id }.toSet()
            assertEquals(
                setOf("bg-sync-push@p3600000@1@first", "bg-sync-push@d3:0@2@first"),
                ids,
                "the old chain came back",
            )
        }

    @Test
    fun aChainThatWasReplacedBeforeTheOldOneWasCancelledDoesNotSurviveTheRestart() =
        runBlocking {
            // The window a crash leaves behind: the new chain is armed, the old one is
            // still armed, and the process that knows about the replacement is gone.
            // After the restart exactly one chain may continue — the newer one — and the
            // stale one must not run at its own deadline any more.
            val fixture = newFixture(onDisk = true)
            val database = fixture.database()
            val scope = newScope()
            val job = TestJob("sync-push")
            val probe = TestJob("probe")
            val catalog = TestCatalog(listOf(job, probe))

            val first = scheduler(catalog, database, scope)
            first.schedule(job.id, JobSchedule.Periodic(HOUR))
            first.awaitIdle()
            // The crash: the new chain is armed and the old one is not cancelled.
            first.armChainWithoutCancelling(job.id, JobSchedule.Daily(3, 0))
            first.awaitIdle()

            val armed = first.registrationsOf(job.id)
            assertEquals(2, armed.size, "the crash window was not reproduced: $armed")
            assertTrue(
                armed.all { it.state.kind == TaskState.Kind.ENQUEUED },
                "the crash window was not reproduced: $armed",
            )

            // The process dies here: nothing is cancelled and nothing is remembered.
            first.close()
            database.close()

            // The application starts again over the same file.
            val reopened = fixture.reopen()
            val second = scheduler(catalog, reopened, scope)

            // The first command opens the backend, and opening the backend is what runs
            // the recovery: the chains that a newer chain has replaced are cancelled
            // there — whether or not the application asks for a schedule of that job.
            // The schedule of the *probe* opens it here on purpose: a job whose
            // schedule the application asks for again would have its stale chain
            // cancelled by that request instead, and the recovery would go untested.
            second.schedule(probe.id, JobSchedule.Daily(1, 30))
            second.awaitIdle()

            val afterRestart = second.registrationsOf(job.id)
            assertEquals(2, afterRestart.size, "the registrations changed: $afterRestart")
            val stale = afterRestart.first { it.id.contains("@p3600000@") }
            val current = afterRestart.first { it.id.contains("@d3:0@") }
            assertEquals(
                TaskState.Kind.CANCELLED,
                stale.state.kind,
                "the stale chain was not cancelled: $afterRestart",
            )
            assertEquals(
                TaskState.Kind.ENQUEUED,
                current.state.kind,
                "the current chain was cancelled: $afterRestart",
            )

            // The probe is due after the stale chain's deadline and before the current
            // chain's one, so its running is the proof that the engine polled past the
            // stale deadline without picking the stale chain up.
            clock.setNow(Instant.parse("2026-03-01T01:30:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }
            assertFalse(job.finished.isCompleted, "the stale chain ran")
        }

    @Test
    fun aChainThatWasReplacedDoesNotArmASuccessorOfItsOwn() =
        runBlocking {
            // The generation is the durable veto. The chain that was replaced may neither
            // arm its successor nor do the work, even though this process still
            // remembers the schedule the chain was armed with: the worker of the old
            // chain runs after the replacement and tries.
            //
            // The veto is what makes a replacement a replacement: the side effect of a
            // schedule the user has already changed is the thing the replacement exists
            // to prevent, and a veto that only guards the *next* generation leaves that
            // side effect in place.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job), blockedJob = job.id)
            val scheduler = scheduler(catalog, fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            // The same crash window, inside this process: the new chain is armed and the
            // old one is not cancelled — and this process still remembers the old tag.
            scheduler.armChainWithoutCancelling(job.id, JobSchedule.Daily(3, 0))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            assertTrue(awaitLatch(catalog.entered), "the work was never claimed")
            catalog.release.countDown()

            // The stale generation runs, sees that it is stale, and does nothing.
            val state = awaitTerminalState(scheduler, job.id, FIRST_CHAIN_ID)
            assertTrue(state in TERMINAL_STATES, "the stale generation is still alive: $state")
            assertFalse(job.finished.isCompleted, "the stale generation did the work")

            // The old chain did not arm a successor of its own: the successor of the
            // generation that fired would be a third registration.
            val ids = scheduler.registrationsOf(job.id).map { it.id }.toSet()
            assertEquals(
                setOf("bg-sync-push@p3600000@1@first", "bg-sync-push@d3:0@2@first"),
                ids,
                "the replaced chain armed a successor",
            )
        }

    @Test
    fun aRegistrationOfABuildThatPredatesTheGenerationIsDisposedOfAndNeverRuns() =
        runBlocking {
            // A registration that carries no generation — the id of a build that predates
            // the generation, and a payload of a build that predates it too — cannot
            // prove that its chain is the current one: the chain it belonged to was
            // replaced long ago, by a build that is not this one. Such a registration may
            // neither do the work nor arm a successor, and the state it lives in is
            // exactly the state a desktop can meet when it is upgraded over its own
            // database.
            //
            // The registration is planted with the backend's own API and not with the
            // adapter's: the adapter cannot write an id or a payload of that shape, and
            // the shape is the thing under test.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val planted = plantRegistrationWithoutAGeneration(fixture.database(), job.id)

            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            // The first question the scheduler asks the backend opens it — and the
            // recovery that goes with the opening is what disposes of the old chain.
            assertEquals(
                TaskState.Kind.ENQUEUED,
                planted,
                "the registration of the old build was not armed in the first place",
            )
            val rows = scheduler.registrationsOf(job.id)
            val old = rows.single { it.id == LEGACY_ID }
            assertEquals(
                TaskState.Kind.CANCELLED,
                old.state.kind,
                "the registration of the old build is still armed: $rows",
            )
            assertEquals(0, job.runs.get(), "the registration of the old build did the work")
            assertEquals(
                1,
                rows.size,
                "the chain of the old build armed a successor: $rows",
            )
        }

    @Test
    fun theCurrentChainArmsItsSuccessor() =
        runBlocking {
            // The other half of the veto: the chain that *is* the current one continues
            // itself, so the generation does not stop the schedule — it stops the stale
            // one.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            val armed = scheduler.registrationsOf(job.id).single()

            // The worker of the chain arms its successor before it does the work.
            val boundary = clock.now().toEpochMilliseconds() + HOUR.inWholeMilliseconds
            scheduler.armSuccessor(
                job.id,
                JobSchedulePayload(JobSchedule.Periodic(HOUR), boundary, 1),
            )

            val ids = scheduler.registrationsOf(job.id).map { it.id }.toSet()
            assertEquals(2, ids.size, "the chain did not continue itself: $ids")
            assertTrue(
                ids.any { it.startsWith("bg-sync-push@p3600000@1@") && it != armed.id },
                "the chain did not continue itself: $ids",
            )
        }

    @Test
    fun theSameScheduleIsArmedOnce() =
        runBlocking {
            // A repeated call must not stack a second chain, and it must not move the
            // deadline of the chain that is armed.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            val armed = scheduler.registrationsOf(job.id).single()

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            val after = scheduler.registrationsOf(job.id)
            assertEquals(1, after.size, "the schedule was armed twice: $after")
            assertEquals(armed.id, after.single().id, "the armed registration changed")
        }

    @Test
    fun aQueryThatFailsIsNotAnEmptyListOfRegistrations() =
        runBlocking {
            // "Nothing is registered" and "the backend could not say" are two different
            // answers, and only one of them is an answer. A query that fails arms nothing
            // and cancels nothing — and says so.
            val fixture = newFixture()
            val database = fixture.database()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), database, newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            // The database the registrations live in is gone: the query cannot be
            // answered any more.
            database.close()

            scheduler.schedule(job.id, JobSchedule.Daily(3, 0))
            scheduler.awaitIdle()

            assertTrue(
                reported.any { it.second == "background_job.query_failed" },
                "the failed query was not reported: $reported",
            )
        }

    @Test
    fun aSchedulerThatWasRefusedTheOwnershipTriesAgainWhenTheLeaseIsFree() =
        runBlocking {
            // A backend that is not there *yet* is not a backend that is never there: the
            // next command tries again, and the schedule is armed once the lease is free.
            val fixture = newFixture()
            val database = fixture.database()
            val scope = newScope()
            val job = TestJob("sync-push")
            val catalog = TestCatalog(listOf(job))

            val owner = scheduler(catalog, database, scope)
            owner.schedule(job.id, JobSchedule.Periodic(HOUR))
            owner.awaitIdle()

            val intruder = scheduler(catalog, database, scope)
            intruder.schedule(job.id, JobSchedule.Periodic(HOUR))
            intruder.awaitIdle()
            assertTrue(
                reported.any { it.second == "background_job.backend_unavailable" },
                "the refused ownership was not reported: $reported",
            )

            // The owner gives the lease back on the way out.
            owner.close()

            intruder.schedule(job.id, JobSchedule.Periodic(HOUR))
            intruder.awaitIdle()

            val registrations = intruder.registrationsOf(job.id)
            assertEquals(1, registrations.size, "the schedule was not armed after the retry: $registrations")
        }

    @Test
    fun aSecondRunNowWhileTheWorkRunsDoesNotCreateAFollowUp() =
        runBlocking {
            // The port promises that a request that arrives while the work is running is
            // satisfied by that work: the caller asked for the job to run, and it runs.
            // A policy that keeps a follow-up runs it twice — the second run is work the
            // caller did not ask for, and it is work the user pays for.
            val fixture = newFixture()
            val job = GatedJob("sync-push")
            val probe = TestJob("probe")
            val scheduler = scheduler(TestCatalog(listOf(job, probe)), fixture.database(), newScope())

            scheduler.schedule(probe.id, JobSchedule.Daily(0, 30))
            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            withTimeout(RUN_TIMEOUT) { job.started.await() }

            // The second request arrives while the work is running.
            scheduler.runNow(job.id)
            scheduler.awaitIdle()

            job.release.complete(Unit)
            withTimeout(RUN_TIMEOUT) { job.finished.await() }

            // The probe is due at 00:30: its running is the proof that the engine polled
            // past the moment a follow-up would have run.
            clock.setNow(Instant.parse("2026-03-01T00:30:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }

            assertEquals(1, job.runs.get(), "the second request created a second run")
        }

    @Test
    fun aSecondRunNowBeforeTheWorkIsOverDoesNotCreateASecondRun() =
        runBlocking {
            // Two requests that arrive before the first run is over are one request: the
            // immediate run is one registration, and the second request is satisfied by
            // the run that is already there — whether it has started yet or not.
            val fixture = newFixture()
            val job = GatedJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            scheduler.runNow(job.id)
            scheduler.awaitIdle()

            job.release.complete(Unit)
            withTimeout(RUN_TIMEOUT) { job.finished.await() }

            assertEquals(1, job.runs.get(), "the second request created a second run")
        }

    @Test
    fun aRunNowAfterTheWorkIsOverRunsTheJobAgain() =
        runBlocking {
            // The request that comes when nothing is running is a new request: the
            // immediate run is not a chain, and it is over as soon as its work is.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            withTimeout(RUN_TIMEOUT) { job.finished.await() }
            // The registration of the run is over: it is terminal, or the backend does
            // not hold it any more.
            awaitSettled(scheduler, job.id, IMMEDIATE_ID)

            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            withTimeout(RUN_TIMEOUT) {
                while (job.runs.get() < 2) {
                    delay(POLL_MILLIS)
                }
            }

            assertEquals(2, job.runs.get(), "the second request did not run the job again")
        }

    @Test
    fun aRunNowAfterTheWorkFailedForGoodRunsTheJobAgain() =
        runBlocking {
            // A work item that failed for good is over: the registration of it is
            // terminal, and the request that comes after it is a new request. The
            // immediate run always carries the same id, so the question this asks is
            // whether the backend lets that id be armed again once the registration
            // that held it is over — or whether the dead registration keeps the id
            // and silences the job for the rest of the session.
            val fixture = newFixture()
            val job = TerminalFailingJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            awaitRuns(job.runs, 1, "the first request did not run the job")
            // The registration of the failed run is over: it is terminal, or the
            // backend does not hold it any more.
            awaitSettled(scheduler, job.id, IMMEDIATE_ID)

            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            awaitRuns(job.runs, 2, "the request after the terminal failure did not run the job again")

            assertEquals(2, job.runs.get(), "the request after the terminal failure was swallowed")
        }

    @Test
    fun aRunNowAfterTheJobWasCancelledRunsTheJobAgain() =
        runBlocking {
            // A cancellation is the end of the registration that was there — not the end
            // of the job. The request that comes after it is a new request and has to
            // run: otherwise one cancellation would silence the job until the
            // application is started again.
            //
            // The work that is running when the cancellation arrives is stopped by the
            // adapter, and the registration it belonged to stays where it is: that is
            // the state the new request meets.
            val fixture = newFixture()
            val job = BlockingJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            withTimeout(RUN_TIMEOUT) { job.started.await() }

            scheduler.cancel(job.id)
            scheduler.awaitIdle()
            withTimeout(RUN_TIMEOUT) { job.stopped.await() }

            val before = job.runs.get()
            scheduler.runNow(job.id)
            scheduler.awaitIdle()
            awaitRuns(job.runs, before + 1, "the request after the cancellation did not run the job again")

            assertTrue(
                job.runs.get() > before,
                "the cancelled registration kept the id and swallowed the new request",
            )
        }

    @Test
    fun aWorkThatFailedForGoodIsNotRunAgain() =
        runBlocking {
            // A failure that no retry can fix ends the work item with its first
            // attempt: the registration is over, and the backend does not arm another
            // attempt behind it. The registration is the evidence — a registration that
            // is terminal (or gone) has no attempt behind it — and the probe is the
            // positive signal that the engine kept polling past the backoff of a
            // retry that was not there.
            val fixture = newFixture()
            val failing = TerminalFailingJob("sync-push")
            val probe = TestJob("probe")
            val scheduler = scheduler(TestCatalog(listOf(failing, probe)), fixture.database(), newScope())

            scheduler.runNow(failing.id)
            scheduler.awaitIdle()
            awaitRuns(failing.runs, 1, "the first request did not run the job")

            val settled = awaitSettled(scheduler, failing.id, IMMEDIATE_ID)
            assertTrue(
                settled == TaskState.Kind.FAILED.name || settled == "gone",
                "the registration of the work that failed for good is still armed: $settled",
            )

            // The engine keeps working: the probe is due an hour later, which is past
            // the backoff of a retry that was not armed.
            scheduler.schedule(probe.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            clock.setNow(clock.now() + HOUR)
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }

            assertEquals(1, failing.runs.get(), "the work that failed for good was run again")
        }

    @Test
    fun aRunNowDoesNotMoveThePeriodicDeadline() =
        runBlocking {
            // The immediate run is a registration of its own: the periodic chain of the
            // same job keeps its own deadline, or a push would postpone the polling.
            val fixture = newFixture()
            val chain = TestJob("chain-job")
            val push = TestJob("push-job")
            val scheduler = scheduler(TestCatalog(listOf(chain, push)), fixture.database(), newScope())

            scheduler.schedule(chain.id, JobSchedule.Periodic(HOUR))
            scheduler.runNow(push.id)
            scheduler.awaitIdle()

            // The chain is due at 01:00, and it is still due at 01:00.
            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { chain.finished.await() }
        }

    @Test
    fun aCancelCancelsAPendingImmediateRun() =
        runBlocking {
            // A cancellation is a cancellation of the job: the immediate run that was
            // asked for and is still waiting does not run.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val probe = TestJob("probe")
            val scheduler = scheduler(TestCatalog(listOf(job, probe)), fixture.database(), newScope())

            scheduler.schedule(probe.id, JobSchedule.Daily(0, 30))
            scheduler.runNow(job.id)
            // The cancellation is queued right after the request, and the two commands
            // are handled one after the other — while the engine polls every 200 ms.
            scheduler.cancel(job.id)
            scheduler.awaitIdle()

            // The probe is due at 00:30: its running is the proof that the engine polled
            // past the deadline of the cancelled run.
            clock.setNow(Instant.parse("2026-03-01T00:30:00Z"))
            withTimeout(RUN_TIMEOUT) { probe.finished.await() }

            assertEquals(0, job.runs.get(), "the cancelled immediate run did the work")
            val rows = scheduler.registrationsOf(job.id)
            assertTrue(
                rows.none { it.state.kind == TaskState.Kind.ENQUEUED || it.state.kind == TaskState.Kind.RUNNING },
                "the cancelled immediate run is still armed: $rows",
            )
        }

    @Test
    fun aBackendThatRefusesTheSuccessorDoesNotRunTheWork() =
        runBlocking {
            // The successor is armed before the work, so that the schedule survives a
            // crash and a terminal failure. A backend that cannot arm the successor
            // leaves the schedule without a next step: the work must not run, because a
            // work that runs without a successor ends the schedule — silently.
            //
            // The refusal is one that may pass, so the attempt is retried: the chain is
            // still there, and the work has not run.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.armAnswers.answer(
                matches = { id -> id.startsWith(SUCCESSOR_PREFIX) && id != FIRST_CHAIN_ID },
                outcome = ArmOutcome.Transient("the storage is busy"),
                times = Int.MAX_VALUE,
            )
            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) {
                while (reported.none { it.second == "background_job.arm_failed" }) {
                    delay(POLL_MILLIS)
                }
            }

            assertEquals(0, job.runs.get(), "the work ran without a successor")
            val rows = scheduler.registrationsOf(job.id)
            assertTrue(
                rows.none { it.state.kind in TERMINAL_STATES },
                "the chain was ended instead of being retried: $rows",
            )
        }

    @Test
    fun aBackendThatRefusesTheSuccessorForGoodDoesNotRunTheWork() =
        runBlocking {
            // A refusal the backend will not take back is not worth another attempt: the
            // adapter answers it as a failure that is not to be retried. The work does
            // not run either — a work that runs without a successor ends the schedule
            // silently — and the refusal is reported, so the application hears that the
            // schedule is not there.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.armAnswers.answer(
                matches = { id -> id.startsWith(SUCCESSOR_PREFIX) && id != FIRST_CHAIN_ID },
                outcome = ArmOutcome.Permanent("the scheduler refused the registration"),
                times = Int.MAX_VALUE,
            )
            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) {
                while (reported.none { it.second == "background_job.arm_failed" }) {
                    delay(POLL_MILLIS)
                }
            }

            assertEquals(0, job.runs.get(), "the work ran without a successor")
            // The chain did not continue itself: the successor of the generation that
            // fired was not armed, so there is no second registration of the job.
            val ids = scheduler.registrationsOf(job.id).map { it.id }.toSet()
            assertTrue(
                ids.none { it != FIRST_CHAIN_ID },
                "the successor of a refused chain was armed: $ids",
            )
            // The chain did not succeed either: the registration never did the work.
            val chain = scheduler.registrationsOf(job.id).first { it.id == FIRST_CHAIN_ID }
            assertNotEquals(
                TaskState.Kind.SUCCEEDED,
                chain.state.kind,
                "the chain succeeded without doing the work",
            )

            // The chain is over: the refusal is terminal, so the registration ends with
            // the attempt that made it and the chain does not stay armed.
            val settled = awaitTheEndOfTheChain(scheduler, job.id)
            assertTrue(
                settled == TaskState.Kind.FAILED.name || settled == "gone",
                "the chain is still armed: $settled",
            )

            // The refusal was reported once: a refusal that will not pass is terminal,
            // and the backend spends no budget of attempts on it.
            assertEquals(
                1,
                armFailures(),
                "the refusal that will not pass was attempted again",
            )
        }

    @Test
    fun theBackendEndsTheChainWhenItsRetryBudgetIsSpent() =
        runBlocking {
            // A backend that cannot arm the successor answers a failure that may pass,
            // and the *backend* owns the retry budget: the adapter answers with a retry
            // and adds no attempt of its own. The chain therefore ends when the budget
            // is spent — and the work never runs, because a work that runs without a
            // successor ends the schedule silently.
            //
            // The budget is the backend's, and the backend retries on its own backoff.
            // The fake clock is the engine's clock, so the backoff is a deadline the
            // test moves past — the attempts are made by the engine, not by the test.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.armAnswers.answer(
                matches = { id -> id.startsWith(SUCCESSOR_PREFIX) && id != FIRST_CHAIN_ID },
                outcome = ArmOutcome.Transient("the storage is busy"),
                times = Int.MAX_VALUE,
            )
            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            // The first attempt: the chain fires and its successor cannot be armed.
            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            awaitArmFailures(1)

            // The attempts that follow: the backend waits out its backoff, which is a
            // deadline on the engine's clock, and tries again — until the budget is
            // spent.
            val settled = awaitTheEndOfTheChain(scheduler, job.id)

            // The budget is spent and the chain is over. The work never ran: it was
            // never registered to run without a successor.
            assertEquals(0, job.runs.get(), "the work ran without a successor")
            assertTrue(
                settled == TaskState.Kind.FAILED.name || settled == "gone",
                "the chain is still armed: $settled",
            )

            // The adapter adds no attempt of its own: the number of refusals is the
            // budget of the backend, and not one more.
            assertEquals(
                MAX_ATTEMPTS,
                armFailures(),
                "the adapter added attempts of its own to the budget of the backend",
            )

            // The chain never continued itself: the successor was armed under no id at
            // all, and the registration of the chain was not armed a second time.
            val ids = scheduler.registrationsOf(job.id).map { it.id }.toSet()
            assertTrue(
                ids.none { it != FIRST_CHAIN_ID },
                "the chain continued itself, or it was armed twice: $ids",
            )
        }

    @Test
    fun theSuccessorIsArmedUnderTheSameIdOnEveryAttempt() =
        runBlocking {
            // The id of the successor is derived from the payload of the generation that
            // fired, so every attempt arms the same registration. The keep policy leaves
            // the armed timer alone, so a retry does not add a second successor — the
            // schedule that is armed twice is the schedule that runs twice.
            val fixture = newFixture()
            val job = TestJob("sync-push")
            val scheduler = scheduler(TestCatalog(listOf(job)), fixture.database(), newScope())

            scheduler.schedule(job.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            val boundary = clock.now().toEpochMilliseconds() + HOUR.inWholeMilliseconds
            val payload = JobSchedulePayload(JobSchedule.Periodic(HOUR), boundary, 1)

            // The first attempt is refused by the backend.
            scheduler.armAnswers.answer(
                matches = { id -> id.startsWith(SUCCESSOR_PREFIX) && id != FIRST_CHAIN_ID },
                outcome = ArmOutcome.Transient("the storage is busy"),
            )
            val refused = scheduler.armSuccessor(job.id, payload)
            assertTrue(refused is ArmOutcome.Transient, "the refusal was not a failure: $refused")

            // The next attempt arms the same registration.
            val armed = scheduler.armSuccessor(job.id, payload)
            assertTrue(armed is ArmOutcome.Armed, "the successor was not armed: $armed")
            scheduler.armSuccessor(job.id, payload)

            val ids = scheduler.registrationsOf(job.id).map { it.id }.toSet()
            assertEquals(
                setOf(FIRST_CHAIN_ID, "bg-sync-push@p3600000@1@$boundary"),
                ids,
                "the successor was armed under another id, or twice",
            )
        }

    @Test
    fun theArmFailureOfOneJobDoesNotTakeTheWorkOfAnother() =
        runBlocking {
            // A backend that refuses the successor of one job refuses nothing else: the
            // chains are separate, and a job whose chain cannot continue itself must not
            // take the schedule of its neighbour with it.
            val fixture = newFixture()
            val failing = TestJob("failing-job")
            val healthy = TestJob("healthy-job")
            val scheduler = scheduler(TestCatalog(listOf(failing, healthy)), fixture.database(), newScope())

            scheduler.armAnswers.answer(
                matches = { id -> id.startsWith("bg-failing-job@p3600000@1@") && !id.endsWith("@first") },
                outcome = ArmOutcome.Transient("the storage is busy"),
                times = Int.MAX_VALUE,
            )
            scheduler.schedule(failing.id, JobSchedule.Periodic(HOUR))
            scheduler.schedule(healthy.id, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            clock.setNow(Instant.parse("2026-03-01T01:00:00Z"))
            withTimeout(RUN_TIMEOUT) { healthy.finished.await() }

            assertEquals(0, failing.runs.get(), "the refused chain did the work")
            assertEquals(1, healthy.runs.get(), "the refusal of the other job took this work with it")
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
        }

    private fun newFixture(onDisk: Boolean = false): DatabaseTestFixture =
        (if (onDisk) DatabaseTestFixture.onDisk() else DatabaseTestFixture.inMemory()).also { fixtures += it }

    /**
     * The scope of the scheduler under test.
     *
     * `Dispatchers.IO` and not `Dispatchers.Default`: the backend runs the worker on the
     * default pool, and a test that blocks a thread there must not take the engine's own
     * threads away from it.
     */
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

    /**
     * Waits until the job has been run [count] times.
     *
     * The counter the job keeps is the observable state here: the wait ends when the
     * work has happened, not when a fixed time has passed. The count the job reached
     * is the diagnosis when the wait times out, so the failure says what happened
     * instead of only that something did not.
     */
    private suspend fun awaitRuns(
        runs: AtomicInteger,
        count: Int,
        why: String = "the job did not run as often as it was asked to",
    ) {
        val reached =
            withTimeoutOrNull(RUN_TIMEOUT) {
                while (runs.get() < count) delay(POLL_MILLIS)
                true
            } ?: false
        assertTrue(reached, "$why: the job ran ${runs.get()} times instead of $count")
    }

    /** Waits for a latch without blocking the test's thread for longer than the timeout. */
    @Suppress("InjectDispatcher") // the latch is waited for on a real thread: the worker it guards is on one too
    private suspend fun awaitLatch(latch: CountDownLatch): Boolean =
        withContext(Dispatchers.IO) {
            latch.await(LOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

    /**
     * Waits until the registration [id] of [jobId] is over.
     *
     * A registration is over when it is in a state it does not leave, or when the
     * backend does not hold it any more: the library deletes the registration of a work
     * item that failed for good, and a registration that is gone is over as well.
     */
    private suspend fun awaitSettled(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
        id: String,
    ): String =
        withTimeout(RUN_TIMEOUT) {
            var settled = ""
            while (settled.isEmpty()) {
                val row = scheduler.registrationsOf(jobId).firstOrNull { it.id == id }
                settled =
                    when {
                        row == null -> "gone"
                        row.state.kind in TERMINAL_STATES -> row.state.kind.name
                        else -> ""
                    }
                if (settled.isEmpty()) delay(POLL_MILLIS)
            }
            settled
        }

    /**
     * Waits until the registration [id] of [jobId] is in a state it does not leave.
     *
     * The backend is a real engine on a real clock, so the only honest way to wait for
     * a registration is to ask the backend about it until the answer is the one the
     * test is waiting for. The wait is bounded, and it ends in a failure that says
     * what the state was — not in a sleep that would pass either way.
     */
    private suspend fun awaitTerminalState(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
        id: String,
    ): TaskState.Kind? =
        withTimeout(RUN_TIMEOUT) {
            var state: TaskState.Kind? = null
            while (state == null) {
                val kind =
                    scheduler
                        .registrationsOf(jobId)
                        .firstOrNull { it.id == id }
                        ?.state
                        ?.kind
                if (kind != null && kind in TERMINAL_STATES) {
                    state = kind
                } else {
                    delay(POLL_MILLIS)
                }
            }
            state
        }

    /** Waits until the backend has refused to arm a successor [times] times. */
    private suspend fun awaitArmFailures(times: Int) =
        withTimeout(RUN_TIMEOUT) {
            while (armFailures() < times) {
                delay(POLL_MILLIS)
            }
        }

    /** How often the backend refused to arm a successor. */
    private fun armFailures(): Int = reported.count { it.second == "background_job.arm_failed" }

    /**
     * Waits for the next attempt of the backend: either it refused the successor once
     * more, or the chain ended.
     *
     * The attempt is the backend's own: the test only moves the clock past the backoff
     * and asks what the backend says afterwards.
     */
    private suspend fun awaitAnotherAttemptOrEnd(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
        before: Int,
    ) {
        withTimeout(RUN_TIMEOUT) {
            while (armFailures() == before && settledStateOf(scheduler, jobId).isEmpty()) {
                delay(POLL_MILLIS)
            }
        }
    }

    /**
     * Drives the chain of [jobId] to its end and answers the state it ended in.
     *
     * The backend retries on its own backoff, and that backoff is a deadline on the
     * engine's clock — which is the clock of the test. Every step of this moves the
     * clock past the backoff and waits for the attempt the backend makes then; the
     * chain ends when the budget of the backend is spent.
     *
     * The attempts are the backend's own: the test moves the clock and asks what the
     * backend says afterwards.
     */
    private suspend fun awaitTheEndOfTheChain(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
    ): String {
        var now = clock.now()
        var settled = settledStateOf(scheduler, jobId)
        repeat(END_OF_CHAIN_STEPS) {
            if (settled.isNotEmpty()) return settled
            // The attempt has to be over before the clock moves: a clock that jumps
            // while the engine still holds the claim makes the claim look expired.
            awaitTheEndOfTheClaim(scheduler, jobId)
            // The count is taken before the clock moves: the attempt the move makes
            // possible may happen right away, and a count taken afterwards would miss
            // it and wait for an attempt that is not due.
            val before = armFailures()
            now += BACKOFF_STEP
            clock.setNow(now)
            awaitAnotherAttemptOrEnd(scheduler, jobId, before)
            settled = settledStateOf(scheduler, jobId)
        }
        return settled
    }

    /** Waits until the engine has given the claim of the chain back. */
    private suspend fun awaitTheEndOfTheClaim(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
    ) {
        withTimeout(RUN_TIMEOUT) {
            while (stateOfTheChain(scheduler, jobId) == TaskState.Kind.RUNNING) {
                delay(POLL_MILLIS)
            }
        }
    }

    /** The kind of the state of the first chain of [jobId], or null when it is gone. */
    private suspend fun stateOfTheChain(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
    ): TaskState.Kind? {
        val registration = scheduler.registrationsOf(jobId).firstOrNull { it.id == FIRST_CHAIN_ID }
        return registration?.state?.kind
    }

    /**
     * The state of the chain of [jobId] when it is over, and an empty string when it is
     * not.
     *
     * A registration that is gone is over as well: the library deletes the registration
     * of a work item that failed for good.
     */
    private suspend fun settledStateOf(
        scheduler: KmpWorkManagerBackgroundWorkScheduler,
        jobId: String,
    ): String {
        val row = scheduler.registrationsOf(jobId).firstOrNull { it.id == FIRST_CHAIN_ID }
        return when {
            row == null -> "gone"
            row.state.kind in TERMINAL_STATES -> row.state.kind.name
            else -> ""
        }
    }

    /**
     * A job that records that it ran.
     *
     * [finished] is completed when the work is *done*, not when it starts: a test that
     * waits for the start would prove nothing about the run.
     */
    private class TestJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        /** Completed when the work finished. */
        val finished = CompletableDeferred<Unit>()

        /** How often the work was entered. */
        val runs = AtomicInteger()

        override suspend fun run(): JobOutcome {
            runs.incrementAndGet()
            finished.complete(Unit)
            return JobOutcome.Success
        }
    }

    /**
     * A job whose work waits for the test to let it go.
     *
     * The wait is what makes the work *running*: a request that arrives while the work
     * is running is the request the port promises to be satisfied by that work.
     */
    private class GatedJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        /** Completed when the work started. */
        val started = CompletableDeferred<Unit>()

        /** Completed by the test to let the work go on. */
        val release = CompletableDeferred<Unit>()

        /** Completed when the work finished. */
        val finished = CompletableDeferred<Unit>()

        /** How often the work was entered. */
        val runs = AtomicInteger()

        override suspend fun run(): JobOutcome {
            runs.incrementAndGet()
            started.complete(Unit)
            release.await()
            finished.complete(Unit)
            return JobOutcome.Success
        }
    }

    /** A job whose work fails: it throws, and the failure is the job's own. */
    private class FailingJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        /** Completed when the work was entered. */
        val started = CompletableDeferred<Unit>()

        override suspend fun run(): JobOutcome {
            started.complete(Unit)
            error("the work of '$id' failed")
        }
    }

    /**
     * A job whose work fails for good: no retry can fix it, so the work item ends
     * with the first attempt.
     *
     * It is the state a registration that cannot be armed again has to survive: the
     * registration of the failed attempt is terminal, and the request that comes
     * after it is a new one.
     */
    private class TerminalFailingJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        /** How often the work was entered. */
        val runs = AtomicInteger()

        override suspend fun run(): JobOutcome {
            runs.incrementAndGet()
            return JobOutcome.FailedPermanently(IllegalStateException("the work of '$id' cannot be fixed"))
        }
    }

    /**
     * A job that only stops when it is cancelled.
     *
     * The work it does is the wait: the job stays in its `run` until the application
     * cancels it, which is the only way to see whether the cancellation reaches the work
     * that is running and not only the schedule that is armed.
     */
    private class BlockingJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        /** Completed when the work started. */
        val started = CompletableDeferred<Unit>()

        /** Completed when the work saw the cancellation. */
        val stopped = CompletableDeferred<Unit>()

        /** How often the work was entered. */
        val runs = AtomicInteger()

        override suspend fun run(): JobOutcome {
            runs.incrementAndGet()
            started.complete(Unit)
            // The work stops when the coroutine is cancelled, and the signal of that is
            // the completion of the coroutine: the cancellation is not caught at all —
            // it travels out of the work on its own, and the rule that bans a swallowed
            // cancellation is satisfied by there being no catch to swallow it.
            currentCoroutineContext()[Job]?.invokeOnCompletion { stopped.complete(Unit) }
            awaitCancellation()
        }
    }

    /**
     * The catalogue the scheduler resolves its jobs in.
     *
     * [blockedJob] is the job whose *worker resolution* waits: the library resolves the
     * worker before the work starts, so a catalogue that waits there holds the work item
     * in the RUNNING state while the application is still free to act — which is the
     * window the race needs.
     *
     * The *second* lookup of that job is the one that waits. The first is the scheduler's
     * own check that the job is known, which happens on the caller's thread; the second
     * is the library's worker resolution, which happens on the backend's thread.
     */
    private class TestCatalog(private val jobs: List<BackgroundJob>, private val blockedJob: String? = null) :
        BackgroundJobCatalog {
        /** Counted down when the worker resolution of [blockedJob] started waiting. */
        val entered = CountDownLatch(1)

        /** Counted down by the test to let the worker resolution go on. */
        val release = CountDownLatch(1)

        private val lookups = ConcurrentHashMap<String, AtomicInteger>()

        override fun find(jobId: String): BackgroundJob? {
            val count = lookups.computeIfAbsent(jobId) { AtomicInteger() }.incrementAndGet()
            if (jobId == blockedJob && count == WORKER_LOOKUP) {
                entered.countDown()
                release.await(LOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
            return jobs.firstOrNull { it.id == jobId }
        }

        override fun all(): List<BackgroundJob> = jobs
    }

    /**
     * Plants a registration of a build that predates the generation.
     *
     * The registration is written with the backend's own API, in the shape a build from
     * before the generation wrote it: an id that carries no generation, and a payload
     * that carries no generation either. The adapter has no way to write that shape —
     * and the shape is the state the adapter has to survive.
     *
     * The registration is due far in the future, so that the engine that plants it does
     * not claim it before the scheduler takes the database over: what is under test is
     * what the scheduler does with the registration it finds, not who runs it first.
     */
    private suspend fun plantRegistrationWithoutAGeneration(
        database: AppDatabase,
        jobId: String,
    ): TaskState.Kind {
        val runtime =
            BackendRuntime.create(
                backend = DurableJvmBackend(database = database),
                workerFactory =
                    object : WorkerFactory {
                        override fun createWorker(workerClassName: String): Worker? = null

                        override fun supportedWorkerKeys(): Set<String> = emptySet()
                    },
                logger = BackendLogger { _, _, _, _ -> },
                scope = newScope(),
            )
        try {
            val planted =
                runtime.operations.enqueue(
                    BackendTaskRequest(
                        id = LEGACY_ID,
                        trigger = TaskTrigger.Exact(LEGACY_DUE),
                        workerKey = jobId,
                        inputJson = LEGACY_PAYLOAD,
                        constraints = Constraints(),
                        tags = setOf(LEGACY_TAG),
                        policy = ExistingPolicy.KEEP,
                    ),
                )
            assertTrue(planted is BackendResult.Success, "the registration was not planted: $planted")
            val rows = runtime.operations.queryTasks(BackendTaskQuery(workerKeys = setOf(jobId)))
            assertTrue(rows is BackendResult.Success, "the planted registration is not there: $rows")
            val armed = rows.value.single { it.id == LEGACY_ID }
            assertEquals(
                TaskState.Kind.ENQUEUED,
                armed.state.kind,
                "the planted registration is not armed: $armed",
            )
            return armed.state.kind
        } finally {
            runtime.close()
        }
    }

    private companion object {
        /** How long a test waits for the engine to pick the work up. */
        val RUN_TIMEOUT: Duration = Duration.parse("30s")

        /** The interval of the periodic schedule the tests arm. */
        val HOUR: Duration = Duration.parse("1h")

        /** The id of the first chain of the `sync-push` job the tests arm. */
        const val FIRST_CHAIN_ID: String = "bg-sync-push@p3600000@1@first"

        /** The prefix every registration of the chain of the `sync-push` job carries. */
        const val SUCCESSOR_PREFIX: String = "bg-sync-push@p3600000@1@"

        /** The prefix every registration of the chain the replacement arms carries. */
        const val NEW_CHAIN_PREFIX: String = "bg-sync-push@d3:0@2@"

        /**
         * How far the clock moves past the backoff of the backend between two attempts.
         *
         * The backoff of the backend grows with every attempt, and the clock of the test
         * is the clock of the engine: moving it past the backoff is what makes the next
         * attempt due. The step is longer than the longest backoff, so one step is
         * enough whatever the attempt is.
         */
        val BACKOFF_STEP: Duration = Duration.parse("5m")

        /**
         * How many times the clock is moved past the backoff before the chain is given
         * up on: the budget of the backend is four attempts, and every attempt but the
         * first one waits for a backoff.
         */
        const val END_OF_CHAIN_STEPS: Int = 6

        /** The id of the immediate run of the `sync-push` job. */
        const val IMMEDIATE_ID: String = "bg-sync-push@ondemand@0@first"

        /** The id of a registration of a build that predates the generation. */
        const val LEGACY_ID: String = "bg-sync-push@d3:0@4102444800000"

        /** The tag of the schedule that registration was armed with. */
        const val LEGACY_TAG: String = "d3:0"

        /** The moment that registration was due at: far enough that no engine claims it. */
        const val LEGACY_DUE: Long = 4102444800000L

        /** The payload of that registration: a schedule, a boundary and no generation. */
        const val LEGACY_PAYLOAD: String = "daily:3:0|4102444800000"

        /** The states a registration does not leave any more. */
        val TERMINAL_STATES: Set<TaskState.Kind> =
            setOf(TaskState.Kind.SUCCEEDED, TaskState.Kind.FAILED, TaskState.Kind.CANCELLED)

        /** How long the tests wait between two questions to the backend. */
        const val POLL_MILLIS: Long = 50

        /** How long a latch wait may take before the test gives up. */
        const val LOCK_TIMEOUT_SECONDS: Long = 30

        /** The lookup that resolves the worker: the second one for the blocked job. */
        const val WORKER_LOOKUP: Int = 2
    }
}
