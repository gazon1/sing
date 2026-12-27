package com.singularity.todo.core.sync.work

import com.singularity.todo.core.work.BackgroundWorkScheduler
import com.singularity.todo.core.work.JobSchedule
import com.singularity.todo.core.work.SyncPushJob
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The desktop sync scheduler's mapping onto the background work scheduler.
 *
 * ## What is actually being tested
 *
 * [JvmSyncWorkScheduler] has no logic of its own: it maps four verbs onto one job id.
 * The risk is not arithmetic — it is that the mapping says something its callers do not
 * expect, and the one thing it does say is a *coupling*: the immediate push and the
 * periodic schedule are the same job, so cancelling one cancels the other.
 *
 * ## Why the coupling is pinned rather than fixed here
 *
 * The coupling is a property of the worker identity: both verbs address
 * [SyncPushJob.ID]. Uncoupling them means a second catalogue entry with its own worker
 * id, and on Android the matching unique-work name — a change to the identity of the
 * work, which the cutover decided and this adapter may not take on its own.
 *
 * What the callers do with the coupling is what is checked here, and the answer is that
 * it holds: every `cancelPush` happens in a state where there is nothing to sync (the
 * session is not signed in), and in that state the periodic sync must not run either.
 * The periodic schedule is re-armed when the session becomes active again, because the
 * scope the runner watches is derived from that same session.
 *
 * The pin is what makes the coupling visible: a change that breaks it fails here rather
 * than in a desktop that silently stops syncing.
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
    fun `a push is an immediate run of the sync job`() {
        val scheduler = RecordingScheduler()

        JvmSyncWorkScheduler(scheduler).enqueuePush()

        // Not a schedule of its own: the push is the job, once, now. The periodic
        // schedule of the same job is a different registration and stays armed.
        assertEquals(listOf("runNow:${SyncPushJob.ID}"), scheduler.calls)
    }

    @Test
    fun `the periodic sync is a periodic schedule of the same job`() {
        val scheduler = RecordingScheduler()

        JvmSyncWorkScheduler(scheduler).enqueuePeriodic(ONE_HOUR.inWholeMilliseconds)

        assertEquals(listOf("schedule:${SyncPushJob.ID}"), scheduler.calls)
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
    fun `cancelling the push and cancelling the periodic are the same call`() {
        val scheduler = RecordingScheduler()
        val adapter = JvmSyncWorkScheduler(scheduler)

        adapter.cancelPush()
        adapter.cancelPeriodic()

        // The coupling, written down: both cancellations address the same job, so one of
        // them takes the other with it. The callers tolerate it — a cancellation only
        // happens in a state where nothing is to be synced — and the consequence is that
        // a second catalogue entry is the remedy, not a change here.
        assertEquals(
            listOf("cancel:${SyncPushJob.ID}", "cancel:${SyncPushJob.ID}"),
            scheduler.calls,
        )
        assertTrue(scheduler.calls.all { it == "cancel:${SyncPushJob.ID}" })
    }

    private companion object {
        /** The interval the periodic schedule is armed with. */
        val ONE_HOUR: Duration = Duration.parse("1h")
    }
}
