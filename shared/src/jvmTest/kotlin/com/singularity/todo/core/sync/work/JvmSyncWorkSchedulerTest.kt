package com.singularity.todo.core.sync.work

import com.singularity.todo.core.work.BackgroundWorkScheduler
import com.singularity.todo.core.work.JobSchedule
import com.singularity.todo.core.work.SyncPeriodicJob
import com.singularity.todo.core.work.SyncPushJob
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.time.Duration

/**
 * The desktop sync scheduler's mapping onto the background work scheduler.
 *
 * ## What is actually being tested
 *
 * [JvmSyncWorkScheduler] has no logic of its own: it maps four verbs onto two job
 * identities. The risk is not arithmetic — it is that the mapping says something its
 * callers do not expect, and what it must say is that the *reactive* push and the
 * *polling* are two pieces of work with two names.
 *
 * ## Why the two identities matter
 *
 * Both verbs used to address one job id, and the consequence was measured against the
 * real backend: the runner cancels the polling when the user turns auto-sync off, and
 * that cancellation took the pending sign-in push with it — so a sign-in with auto-sync
 * off never ran its sync cycle on the desktop, while Android ran it. Two identities make
 * the two independently addressable, which is the contract Android already had (#4113).
 *
 * The behaviour that follows from that — the push survives the cancellation of the
 * polling, and the polling survives the cancellation of the push — is checked against
 * the real backend in `SyncLifecycleAgainstTheDurableBackendTest`; what is checked here
 * is the mapping that produces it.
 */
@Tag("fast")
class JvmSyncWorkSchedulerTest {
    /** Records the calls instead of arming anything. */
    private class RecordingScheduler : BackgroundWorkScheduler {
        val calls = mutableListOf<String>()
        val schedules = mutableListOf<Pair<String, JobSchedule>>()

        override fun schedule(
            jobId: String,
            schedule: JobSchedule,
        ) {
            calls += "schedule:$jobId"
            schedules += jobId to schedule
        }

        override fun cancel(jobId: String) {
            calls += "cancel:$jobId"
        }

        override fun runNow(jobId: String) {
            calls += "runNow:$jobId"
        }
    }

    @Test
    fun `the push and the polling are two identities`() {
        assertNotEquals(
            SyncPushJob.ID,
            SyncPeriodicJob.ID,
            "the push and the polling share one identity: cancelling one takes the other with it",
        )
    }

    @Test
    fun `a push is an immediate run of the push identity`() {
        val scheduler = RecordingScheduler()

        JvmSyncWorkScheduler(scheduler).enqueuePush()

        // Not a schedule of its own: the push is the job, once, now. The polling is a
        // schedule of another identity and stays armed.
        assertEquals(listOf("runNow:${SyncPushJob.ID}"), scheduler.calls)
    }

    @Test
    fun `the periodic sync is a periodic schedule of the polling identity`() {
        val scheduler = RecordingScheduler()

        JvmSyncWorkScheduler(scheduler).enqueuePeriodic(ONE_HOUR.inWholeMilliseconds)

        assertEquals(listOf("schedule:${SyncPeriodicJob.ID}"), scheduler.calls)
        assertEquals(JobSchedule.Periodic(ONE_HOUR), scheduler.schedules.single().second)
    }

    @Test
    fun `a push does not cancel the periodic schedule`() {
        val scheduler = RecordingScheduler()
        val adapter = JvmSyncWorkScheduler(scheduler)

        adapter.enqueuePeriodic(ONE_HOUR.inWholeMilliseconds)
        adapter.enqueuePush()

        // The push is an immediate run; it must not take the polling away, or every
        // sign-in would cancel the schedule the application armed at start-up.
        assertFalse(
            scheduler.calls.any { it.startsWith("cancel:") },
            "the push cancelled something: ${scheduler.calls}",
        )
        assertEquals(2, scheduler.calls.size, "the push was not an immediate run: ${scheduler.calls}")
    }

    @Test
    fun `cancelling the push leaves the polling alone`() {
        val scheduler = RecordingScheduler()

        JvmSyncWorkScheduler(scheduler).cancelPush()

        assertEquals(listOf("cancel:${SyncPushJob.ID}"), scheduler.calls)
    }

    @Test
    fun `cancelling the polling leaves the push alone`() {
        val scheduler = RecordingScheduler()

        JvmSyncWorkScheduler(scheduler).cancelPeriodic()

        // The cancellation that used to take the pending sign-in push with it: the two
        // identities are apart, so the polling is cancelled and the push is not.
        assertEquals(listOf("cancel:${SyncPeriodicJob.ID}"), scheduler.calls)
    }

    private companion object {
        /** The interval the periodic schedule is armed with. */
        val ONE_HOUR: Duration = Duration.parse("1h")
    }
}
