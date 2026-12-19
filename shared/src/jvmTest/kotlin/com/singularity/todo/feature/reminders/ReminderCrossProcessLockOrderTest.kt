package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.reminderSlotWithScheduleProbe
import com.singularity.todo.test.fakes.FakeReminderRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The order of the locks: the coordinator, then the cross-process lock, then the platform.
 *
 * ## What this proves, and what it cannot
 *
 * The Desktop has two processes that share one set of reminders: the app and the
 * `fire-reminder` unit systemd runs. Their mutexes do not overlap, so the thing that
 * serializes them is a **file** the kernel locks, and the thing that serializes the
 * coroutines of one process is the coordinator's mutex.
 *
 * The order is fixed: coordinator, then the file lock, then the platform call. The file
 * lock has to be *inside* the coordinator, because a platform call made outside it is a
 * platform call that another owner can interleave with — and on the Desktop that other
 * owner may be another process, whose only shared state is this very file.
 *
 * A test with a fake lock would prove nothing about a lock the kernel holds, so this one
 * uses the real [JvmCrossProcessReminderLock] over a temporary file and asks the kernel
 * the only question that matters: *is the lock free right now?* The answer is asked from
 * inside the platform call, so it is asked while the critical section is open.
 *
 * The lock is asked for with `tryLock`, which answers `null` when another **process** holds
 * it and throws [OverlappingFileLockException] when the same **JVM** holds it — and the
 * owner here is a coroutine of this JVM, so the second answer is the one that arrives.
 * Both mean the same thing for this test: the lock is not free.
 */
@Tag("fast")
@Suppress("InjectDispatcher") // the kernel file lock is asked from a real thread, not a test dispatcher
class ReminderCrossProcessLockOrderTest {
    private companion object {
        /** A budget for every wait, in seconds. A wait that runs out is a failure, never a hang. */
        const val TIMEOUT_SECONDS = 30L
    }

    @TempDir
    lateinit var tempDir: File

    private fun lockFile() = File(tempDir, "reminder.lock")

    /** Whether the operating system's lock on the file is free right now. */
    private fun lockIsFree(file: File): Boolean =
        FileChannel
            .open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            .use { channel ->
                try {
                    val lock = channel.tryLock()
                    if (lock == null) {
                        false
                    } else {
                        lock.release()
                        true
                    }
                } catch (_: OverlappingFileLockException) {
                    false
                }
            }

    /**
     * Setting a reminder arms a platform alarm — and that call happens inside the
     * coordinator's critical section, with the cross-process lock held.
     *
     * The production path is the task detail screen's reminders slot: it takes the
     * coordinator, writes the row and arms the alarm inside one critical section. The
     * platform scheduler here is a fake that asks the kernel whether the lock is free at
     * the moment it is asked to arm the alarm.
     */
    @Test
    fun `the cross-process lock is held while the alarm is armed`() {
        val file = lockFile()
        val coordinator =
            ReminderMutationCoordinator(
                crossProcessLock = JvmCrossProcessReminderLock(file),
            )
        assertTrue(lockIsFree(file), "precondition: the lock is free before the operation")

        val armed = AtomicReference<Boolean?>(null)
        val refusal = AtomicReference<String?>(null)
        val reached = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val slot =
                reminderSlotWithScheduleProbe(
                    coordinator = coordinator,
                    onSchedule = {
                        armed.set(!lockIsFree(file))
                        reached.countDown()
                    },
                    scope = scope,
                    onError = {
                        refusal.set(it)
                        reached.countDown()
                    },
                )

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))

            assertTrue(
                reached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the slot never reached the platform, so the lock was never held for it",
            )
            assertNull(refusal.get(), "the slot refused the reminder: ${refusal.get()}")
            assertTrue(
                armed.get() == true,
                "the cross-process lock must be held while the platform alarm is armed: " +
                    "another process could otherwise change the reminder between the " +
                    "write of the row and the arm of the alarm.",
            )

            // The critical section ends: taking the coordinator again is possible only
            // after the slot released it, and the lock is free once the block is done.
            val released = CountDownLatch(1)
            scope.launch {
                coordinator.mutate { }
                released.countDown()
            }
            assertTrue(
                released.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the coordinator was never released, so the critical section never ended",
            )
            assertTrue(lockIsFree(file), "the cross-process lock must be released after the operation")
        } finally {
            scope.cancel()
        }
    }

    /**
     * The launch-time re-arm asks the platform what is armed — and that question is asked
     * inside the same critical section.
     *
     * The re-arm reads the row and arms the alarm as one act: a row that is read outside
     * the lock and armed inside it is a reminder armed for a moment somebody else has
     * already moved.
     */
    @Test
    fun `the cross-process lock is held while the re-arm asks the platform`() {
        val file = lockFile()
        val coordinator =
            ReminderMutationCoordinator(
                crossProcessLock = JvmCrossProcessReminderLock(file),
            )
        val repository = FakeReminderRepository()
        val reminder = reminder()
        repository.seed(reminder)
        val observed = AtomicReference<Boolean?>(null)
        val arming = ProbingArming(observed) { !lockIsFree(file) }

        val report = AtomicReference<JvmReminderRearm.Report?>(null)
        val finished = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            scope.launch {
                report.set(
                    JvmReminderRearm.run(
                        scheduler = arming,
                        reminders = listOf(reminder),
                        nowEpochMs = reminder.fireAt - 60_000L,
                        coordinator = coordinator,
                        repository = repository,
                    ),
                )
                finished.countDown()
            }

            assertTrue(
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the re-arm never finished, so the platform was never asked",
            )
            assertTrue(report.get()?.supported == true, "the re-arm must have run")
            assertTrue(
                observed.get() == true,
                "the cross-process lock must be held while the platform is asked what is armed",
            )
            assertTrue(lockIsFree(file), "the cross-process lock must be released after the operation")
        } finally {
            scope.cancel()
        }
    }

    private fun reminder() =
        Reminder(
            id = ReminderId("r1"),
            taskId = TaskId("t1"),
            userId = UserId("u1"),
            type = ReminderType.Gentle,
            offsetMinutes = -15,
            fireAt = 1_800_000_000_000L,
            recurringPattern = null,
        )

    /**
     * A platform that answers the question it was asked, and reports whether the
     * cross-process lock was held while it answered.
     */
    private class ProbingArming(private val observed: AtomicReference<Boolean?>, private val probe: () -> Boolean) :
        ReminderArming {
        override val isSupported: Boolean = true

        override suspend fun ensureArmed(reminder: Reminder): ReminderArming.Outcome {
            observed.set(probe())
            return ReminderArming.Outcome.Armed
        }

        override suspend fun schedule(reminder: Reminder) = Unit

        override suspend fun cancel(
            id: ReminderId,
            userId: UserId,
        ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled

        override suspend fun cancelByTask(
            taskId: TaskId,
            userId: UserId,
        ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled
    }
}
