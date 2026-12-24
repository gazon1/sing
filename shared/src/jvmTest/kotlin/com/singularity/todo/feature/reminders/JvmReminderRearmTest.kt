package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.process.Subprocess
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Re-arming after the user manager restarts.
 *
 * ## What was untested before this file
 *
 * This logic lived in `desktopApp/src/main/kotlin/com/singularity/todo/main.kt` as a private `suspend fun`, which means **no
 * test executed it** — not because it was hard to test, but because it was written where the tests cannot reach. It is the code
 * that decides whether a Desktop reminder works once or works after a reboot, so "it compiles and it reads correctly" was not
 * good enough.
 *
 * ## The property under test
 *
 * [ReminderScheduler.schedule] throws when `systemd-run` fails. That is correct for a single arming — a caller that returns
 * normally believes it armed something. In a loop it is a defect waiting to happen: one uncaught throw and every reminder after
 * it is silently unarmed, which the user discovers at 18:00 when nothing arrives. So the loop continues, and that is what the
 * first test below pins.
 *
 * ## The property under test, part two
 *
 * The list the pass starts from is a snapshot. The row behind it can move while the pass runs, and a pass that armed the
 * snapshot's moment would replace the timer of a reminder that has been moved: the row says one moment, the timer says
 * another, and the delivery drops the notification as superseded. The row is therefore read again, under the coordinator, and
 * the arm uses the row that was read.
 */
@Tag("fast")
class JvmReminderRearmTest {
    private val now = 1_800_000_000_000L

    /** A scheduler that records what it was asked to arm, and fails on chosen ids. */
    private class RecordingScheduler(
        private val supported: Boolean = true,
        private val failing: Set<String> = emptySet(),
        private val alreadyArmed: Set<String> = emptySet(),
        private val lock: RecordingCrossProcessLock? = null,
    ) : ReminderArming {
        val scheduled = mutableListOf<ReminderId>()

        /** The moment every arm was asked for: the moment the row said, not the moment of the snapshot. */
        val scheduledFireAt = mutableListOf<Long>()

        /** Whether the scheduler was called while the cross-process lock was held. */
        var armedUnderLock: Boolean? = null

        override val isSupported: Boolean get() = supported

        override suspend fun ensureArmed(reminder: Reminder): ReminderArming.Outcome {
            if (reminder.id.value in failing) {
                throw IllegalStateException("systemd-run exited 1 for ${reminder.id.value}")
            }
            scheduled += reminder.id
            scheduledFireAt += reminder.fireAt
            armedUnderLock = lock?.held
            return if (reminder.id.value in alreadyArmed) {
                ReminderArming.Outcome.AlreadyArmed
            } else {
                ReminderArming.Outcome.Armed
            }
        }

        /** The port's replacement arming. The re-arm never uses it; it is here for the port. */
        override suspend fun schedule(reminder: Reminder) {
            ensureArmed(reminder)
        }

        override suspend fun cancel(
            id: ReminderId,
            userId: UserId,
        ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled

        override suspend fun cancelByTask(
            taskId: TaskId,
            userId: UserId,
        ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled
    }

    /**
     * A cross-process lock that remembers whether it was held while a caller was inside it.
     *
     * It is what proves that the read of the row and the arm of the timer happen in one critical section, and not in two
     * steps with a gap in between.
     */
    private class RecordingCrossProcessLock : CrossProcessReminderLock {
        var held: Boolean = false
            private set

        private var depth = 0

        override suspend fun <T> withLock(block: suspend () -> T): T {
            depth += 1
            held = true
            try {
                return block()
            } finally {
                depth -= 1
                held = depth > 0
            }
        }
    }

    /** A repository that remembers whether the row was read while the lock was held. */
    private class LockAwareRepository(private val lock: RecordingCrossProcessLock) : FakeReminderRepository() {
        var readUnderLock: Boolean? = null
            private set

        override suspend fun get(
            id: ReminderId,
            userId: UserId,
        ): Reminder? {
            val row = super.get(id, userId)
            readUnderLock = lock.held
            return row
        }
    }

    private fun reminder(
        fireAt: Long = now + 3_600_000L,
        index: Int = 0,
    ) = Reminder(
        id = ReminderId("r$index"),
        taskId = TaskId("t$index"),
        userId = TestUsers.DEFAULT,
        type = ReminderType.Gentle,
        offsetMinutes = 15,
        fireAt = fireAt,
        recurringPattern = null,
    )

    /**
     * The load-bearing test.
     *
     * Without the per-arm catch, the exception from `r1` propagates out of the loop and `r2` and `r3` are never attempted — so the
     * user's 19:00 reminder silently does not fire because an unrelated 18:00 one hit a bad unit.
     */
    @Test
    fun `one reminder that fails to arm does not abandon the rest`() =
        runTest {
            val scheduler = RecordingScheduler(failing = setOf("r1"))
            val seen = mutableListOf<String>()
            val rows = listOf(reminder(index = 1), reminder(index = 2), reminder(index = 3))

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                    onFailure = { r, _ -> seen += r.id.value },
                )

            assertEquals(listOf("r2", "r3"), scheduler.scheduled.map { it.value })
            assertEquals(listOf("r1"), seen, "the failure must be reported, not swallowed")
            assertEquals(2, report.armed)
            assertEquals(listOf(ReminderId("r1")), report.failed)
        }

    /**
     * A failure is counted and named, never quietly dropped.
     *
     * The "continue past failures" behaviour above would be a defect on its own if it also swallowed the evidence: a batch where
     * every arm failed must be distinguishable from a batch that never ran.
     */
    @Test
    fun `the report names what failed so it can be logged`() =
        runTest {
            val scheduler = RecordingScheduler(failing = setOf("r0", "r2"))
            val rows = listOf(reminder(index = 0), reminder(index = 1), reminder(index = 2))

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )

            assertEquals(1, report.armed)
            assertEquals(2, report.failed.size)
            assertTrue("FAILED" in report.describe(), "the summary must be loud, got: ${report.describe()}")
        }

    /**
     * Nothing is armed on a host that cannot arm.
     *
     * Asking anyway would fill the launch log with failures for an operation the platform says is impossible — and would make a
     * working configuration indistinguishable from a broken one in the only place anyone looks.
     */
    @Test
    fun `an unsupported platform arms nothing and says so`() =
        runTest {
            val scheduler = RecordingScheduler(supported = false)
            val rows = listOf(reminder(index = 0), reminder(index = 1))

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )

            assertTrue(scheduler.scheduled.isEmpty())
            assertEquals(false, report.supported)
            assertTrue(
                "cannot" in report.describe(),
                "the summary must distinguish 'cannot arm' from 'armed nothing'; got ${report.describe()}",
            )
        }

    /**
     * A reminder whose moment has passed is not armed.
     *
     * Same rule as `schedule` itself, applied before the call rather than inside it, so a bulk pass does not generate a failure
     * for every reminder in the past.
     */
    @Test
    fun `reminders already past due are skipped, not attempted`() =
        runTest {
            val scheduler = RecordingScheduler()
            val rows =
                listOf(
                    reminder(index = 0, fireAt = now - 1),
                    reminder(index = 1, fireAt = now),
                    reminder(index = 2, fireAt = now + 1),
                )

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )

            assertEquals(listOf("r2"), scheduler.scheduled.map { it.value })
            assertEquals(2, report.skippedPastDue)
        }

    /** The happy path, so the failure tests above are not the only thing exercised. */
    @Test
    fun `every future reminder is armed`() =
        runTest {
            val scheduler = RecordingScheduler()
            val rows = listOf(reminder(index = 0), reminder(index = 1))

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )

            assertEquals(2, report.armed)
            assertTrue(report.failed.isEmpty())
            assertTrue(report.supported)
        }

    /**
     * A reminder whose alarm is armed already is armed, and nothing more.
     *
     * The pass runs on every launch, over reminders that are usually already armed. The
     * pass asks the alarm store what is armed, so an alarm that is armed for this reminder
     * and this moment is left alone — and the report says so, because a launch that found
     * everything armed is not a launch that armed nothing.
     */
    @Test
    fun `a reminder whose alarm is armed already is not armed again`() =
        runTest {
            val scheduler = RecordingScheduler(alreadyArmed = setOf("r0"))
            val rows = listOf(reminder(index = 0), reminder(index = 1))

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )

            assertEquals(2, report.armed)
            assertEquals(1, report.alreadyArmed)
            assertTrue(
                "already armed" in report.describe(),
                "the summary must say that an alarm was left alone: ${report.describe()}",
            )
        }

    /**
     * Calling it twice must not stack duplicate timers.
     *
     * It runs on every launch, so idempotency is not a nicety — it is the difference between one timer per reminder and one per
     * launch-until-the-user-manager-dies. The guarantee comes from `systemd-run` refusing to redefine a live unit, which is why
     * this is a documented precondition rather than something this class enforces.
     */
    @Test
    fun `re-arming is safe to repeat because it is a launch-time pass`() =
        runTest {
            val scheduler = RecordingScheduler()
            val rows = listOf(reminder(index = 0))

            val first =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )
            val second =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )

            assertEquals(1, first.armed)
            assertEquals(1, second.armed, "a second launch must re-request the arm, not accumulate")
            assertTrue("already past due" in second.describe() || "re-armed 1" in second.describe())
        }

    /**
     * Cancellation is not a reminder failure.
     *
     * The re-arm loop runs during app startup; if startup is cancelled, cancellation must propagate instead of being reported as a
     * failed arm or swallowed as success.
     */
    @Test
    fun `cancellation during re-arm propagates`() =
        runTest {
            val scheduler =
                object : ReminderArming {
                    override val isSupported: Boolean = true

                    override suspend fun schedule(reminder: Reminder): Unit = throw CancellationException("cancelled")

                    override suspend fun ensureArmed(reminder: Reminder): ReminderArming.Outcome =
                        throw CancellationException("cancelled")

                    override suspend fun cancel(
                        id: ReminderId,
                        userId: UserId,
                    ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled

                    override suspend fun cancelByTask(
                        taskId: TaskId,
                        userId: UserId,
                    ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled
                }
            val rows = listOf(reminder(index = 0))

            assertFailsWith<CancellationException> {
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = seeded(rows),
                )
            }
        }

    /**
     * The arm uses the moment the row has now, not the moment the snapshot had.
     *
     * The user moves the reminder between the snapshot and the arm. The snapshot still says the old moment, and a pass that
     * armed the snapshot would stop the timer of the moved reminder and put a timer for the old moment in its place: the row says
     * one moment, the timer says another, and the delivery drops the notification as superseded. The reminder would stay in the
     * database and never fire again.
     *
     * The row is read again, so the timer is armed for the moment the row has now.
     */
    @Test
    fun `the re-arm arms the moment the row has now, not the moment of the snapshot`() =
        runTest {
            val moved = reminder(index = 0, fireAt = now + 7_200_000L)
            val repository = seeded(listOf(moved))
            // The snapshot the caller started from: the same row, before it was moved.
            val snapshot = reminder(index = 0, fireAt = now + 60_000L)
            val scheduler = RecordingScheduler()

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = listOf(snapshot),
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = repository,
                )

            assertEquals(
                listOf(now + 7_200_000L),
                scheduler.scheduledFireAt,
                "the timer must be armed for the current row",
            )
            assertEquals(1, report.armed)
        }

    /**
     * The read of the row and the arm of the timer are one critical section.
     *
     * Two steps with a gap in between are two owners' worth of a race: a move that lands in the gap would leave the timer and the
     * row describing different moments again — the very thing the re-read is supposed to prevent.
     */
    @Test
    fun `the row is read and the timer is armed under one lock`() =
        runTest {
            val lock = RecordingCrossProcessLock()
            val repository = LockAwareRepository(lock)
            val rows = listOf(reminder(index = 0))
            repository.seed(*rows.toTypedArray())
            val scheduler = RecordingScheduler(lock = lock)

            JvmReminderRearm.run(
                scheduler = scheduler,
                reminders = rows,
                nowEpochMs = now,
                coordinator = ReminderMutationCoordinator(lock),
                repository = repository,
            )

            assertEquals(true, repository.readUnderLock, "the row must be read under the lock")
            assertEquals(true, scheduler.armedUnderLock, "the timer must be armed under the same lock")
        }

    /**
     * A reminder that was deleted while the pass was running is not armed.
     *
     * The row is gone, so there is nothing to arm; the pass is not a failure either, and the summary says so rather than
     * counting a deleted reminder as a failed arm.
     */
    @Test
    fun `a reminder that is gone when its row is read again is not armed`() =
        runTest {
            val scheduler = RecordingScheduler()
            val rows = listOf(reminder(index = 0))

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    // The repository has no row: it was deleted after the snapshot.
                    repository = FakeReminderRepository(),
                )

            assertTrue(scheduler.scheduled.isEmpty())
            assertEquals(0, report.armed)
            assertEquals(1, report.skippedMissing)
            assertTrue(report.failed.isEmpty(), "a deleted reminder is not a failed arm")
        }

    /**
     * A host where one reminder's delivery is running and nothing else is there.
     *
     * The timer of the running reminder is inactive — it has fired — and its service is
     * active: the delivery is in flight. Every other unit is gone, which is the ordinary
     * state of a reminder whose timer died with the user manager.
     */
    private class DeliveryAwareHost(private val deliveringReminderId: String) {
        val calls = mutableListOf<List<String>>()

        fun exitFor(argv: List<String>): Int =
            when {
                argv.getOrNull(2) == "is-active" -> {
                    val unit = argv.getOrNull(3).orEmpty()
                    if (unit.endsWith("-$deliveringReminderId.timer")) {
                        INACTIVE
                    } else if (unit.endsWith("-$deliveringReminderId.service")) {
                        ACTIVE
                    } else {
                        NO_SUCH_UNIT
                    }
                }

                argv.getOrNull(2) == "stop" -> {
                    0
                }

                argv.getOrNull(0) == "systemd-run" -> {
                    0
                }

                else -> {
                    0
                }
            }

        /** Whether the unit of the given reminder was stopped. */
        fun stoppedUnitOf(reminderId: String): Boolean =
            calls.any {
                it.getOrNull(2) == "stop" &&
                    (
                        it.getOrNull(3)?.endsWith("-$reminderId.timer") == true ||
                            it.getOrNull(3)?.endsWith("-$reminderId.service") == true
                    )
            }

        companion object {
            /** `systemctl is-active` exit code: the unit is loaded but not running. */
            const val INACTIVE = 3

            /** `systemctl is-active` exit code: the manager answered and the unit is running. */
            const val ACTIVE = 0

            /** `systemctl is-active` exit code: there is no such unit. */
            const val NO_SUCH_UNIT = 4
        }
    }

    /**
     * The re-arm and the running delivery, end to end.
     *
     * The re-arm pass runs on every launch, over reminders that are usually already armed.
     * A reminder whose delivery is *in flight* — the timer has fired, the service is still
     * delivering — must not be touched: the re-arm used to read the inactive timer as "no
     * unit here", stopped the unit, and killed the delivery that was about to show the
     * notification. The reminder stayed in the database and nothing arrived.
     *
     * So the pass leaves that reminder alone, reports it as failed — the state it found is
     * not a success and not a success-looking skip — and carries on with the rest of the
     * batch.
     */
    @Test
    fun `a reminder whose delivery is running is reported and the batch continues`() =
        runTest {
            val rows = listOf(reminder(index = 0), reminder(index = 1), reminder(index = 2))
            val repository = seeded(rows)
            val host = DeliveryAwareHost(deliveringReminderId = "r1")
            val scheduler =
                JvmReminderScheduler(
                    clock = FakeClock(),
                    reminderRepo = repository,
                    notifier = FakeNotifier(supported = true),
                    sessionBusAddress = "unix:path=/run/user/1000/bus",
                    launcherPath = "/opt/singularity-todo/bin/singularity-todo",
                    runCommand = { argv ->
                        host.calls += argv
                        host.exitFor(argv)
                    },
                    runCommandCapturing = { argv ->
                        host.calls += argv
                        Subprocess.CapturedCommand(0, "")
                    },
                    hostCapability =
                        SystemdHostCapability(
                            installed = { true },
                            managerReachable = { true },
                        ),
                )
            val seen = mutableListOf<String>()

            val report =
                JvmReminderRearm.run(
                    scheduler = scheduler,
                    reminders = rows,
                    nowEpochMs = now,
                    coordinator = ReminderMutationCoordinator(),
                    repository = repository,
                    onFailure = { r, _ -> seen += r.id.value },
                )

            assertEquals(listOf("r1"), seen, "the running delivery must be reported, not swallowed")
            assertEquals(listOf(ReminderId("r1")), report.failed)
            assertEquals(2, report.armed, "the rest of the batch must still be armed")
            assertFalse(
                host.stoppedUnitOf("r1"),
                "a running delivery must not be stopped: ${host.calls}",
            )
        }

    private fun seeded(rows: List<Reminder>): FakeReminderRepository =
        FakeReminderRepository().apply { seed(*rows.toTypedArray()) }
}
