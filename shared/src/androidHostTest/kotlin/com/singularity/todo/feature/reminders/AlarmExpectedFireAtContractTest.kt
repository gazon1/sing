package com.singularity.todo.feature.reminders

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.feature.alarms.AlarmContract
import com.singularity.todo.feature.alarms.AlarmReceiver
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Instant

/**
 * The Android contract of the expected fire moment - the one thing only Android can show.
 *
 * A reminder is two halves: a row and an alarm. The alarm has to say **which** moment it
 * was armed for, because the row keeps its id when the user re-times the reminder - the
 * id alone cannot tell a delivery that the alarm it woke belongs to a moment the row no
 * longer names. The moment therefore travels with the alarm, in the `PendingIntent` on
 * Android, and the delivery compares it with the row before it shows anything.
 *
 * Three links make that chain, and only the framework can hold all three at once:
 *
 * 1. the scheduler puts the moment into the `PendingIntent` it arms;
 * 2. the receiver reads that very moment out of the `Intent` it is handed;
 * 3. the value arrives at the delivery unchanged, and the delivery acts on it.
 *
 * The middle link is the one that can rot silently: a receiver that drops the extra, or
 * reads the wrong one, turns the guard into a no-op - every alarm then delivers whatever
 * the row says, which is exactly the bug the guard exists to prevent. So the test does
 * not check the links separately and hope; it fires the **armed** alarm through the real
 * receiver and watches what the delivery does with a row that has moved.
 *
 * The delivery runs in the receiver's own coroutine, so the test waits for the moment the
 * delivery's critical section ends rather than for a sleep: the lock the test installs
 * answers exactly that question, and it answers it when the delivery is done.
 */
@RunWith(RobolectricTestRunner::class)
class AlarmExpectedFireAtContractTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()

    private val userId = UserId("u1")
    private val now = 1_800_000_000_000L

    /**
     * The alarm the framework holds for this host, with the intent it will fire.
     *
     * Robolectric exposes the armed `PendingIntent` only through a deprecated field of the
     * scheduled alarm, and it has no getter for it. The whole access is therefore confined to
     * this one helper; the rest of the test talks to the framework's current API.
     */
    @Suppress("DEPRECATION")
    private fun armedAlarm(): PendingIntent {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val armed = shadowOf(alarmManager).getScheduledAlarms().filter { it.operation != null }
        assertEquals(
            "the framework holds a different number of armed alarms than the test armed",
            1,
            armed.size,
        )
        return armed.single().operation!!
    }

    private fun reminder(fireAt: Long) =
        Reminder(
            id = ReminderId("r1"),
            taskId = TaskId("t1"),
            userId = userId,
            type = ReminderType.Gentle,
            offsetMinutes = -15,
            fireAt = fireAt,
            recurringPattern = null,
        )

    /**
     * The first link: the armed alarm carries the moment it was armed for.
     *
     * Without it the delivery has nothing to compare the row with, and the guard against
     * a stale delivery silently becomes "deliver whatever the row says now".
     */
    @Test
    fun `the armed alarm carries the moment it was armed for`() =
        runTest {
            val reminder = reminder(fireAt = now + 60_000L)
            scheduler().schedule(reminder)

            val intent = shadowOf(armedAlarm()).savedIntent

            assertEquals(
                "The alarm was armed without the moment it was armed for, so a delivery cannot " +
                    "tell an alarm for the current moment from an alarm for a moment the " +
                    "reminder has left behind.",
                reminder.fireAt,
                intent.getLongExtra(AlarmContract.EXTRA_REMINDER_FIRE_AT, -1L),
            )
            assertEquals(reminder.id.value, intent.getStringExtra(AlarmContract.EXTRA_REMINDER_ID))
            assertEquals(reminder.userId.value, intent.getStringExtra(AlarmContract.EXTRA_USER_ID))
        }

    /**
     * The whole chain, for an alarm whose row still says the same moment.
     *
     * The notification is shown and the one-shot row is retired - which is what the row
     * and the alarm agreeing looks like from the outside.
     */
    @Test
    fun `an alarm for the current moment delivers and retires the row`() =
        runTest {
            val fireAt = now + 60_000L
            val reminder = reminder(fireAt = fireAt)
            scheduler().schedule(reminder)
            val graph = startGraph(row = reminder)

            AlarmReceiver().onReceive(context, shadowOf(armedAlarm()).savedIntent)
            assertTrue(
                "The delivery never finished, so nothing about the alarm was observed.",
                graph.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )

            assertEquals(
                "The armed alarm did not reach the notifier: the moment never made it from " +
                    "the PendingIntent through the receiver to the delivery.",
                1,
                graph.notifier.posts.size,
            )
            assertNull(
                "The one-shot row was not retired after a successful delivery, so the reminder " +
                    "would fire again.",
                graph.reminderRepo.get(reminder.id, userId),
            )
        }

    /**
     * The whole chain, for an alarm whose row has moved on.
     *
     * The user re-timed the reminder after the alarm was armed. The alarm that fires is
     * the old one; the row names the new moment. Nothing is shown and nothing is retired -
     * and this only holds if the moment really travelled with the alarm. A receiver that
     * dropped the extra would deliver the moved reminder at the old moment, and a
     * receiver that read the wrong extra would do the same.
     */
    @Test
    fun `an alarm for a moment the row has left delivers nothing and retires nothing`() =
        runTest {
            val fireAt = now + 60_000L
            val armed = reminder(fireAt = fireAt)
            scheduler().schedule(armed)
            val moved = armed.copy(fireAt = now + 120_000L)
            val graph = startGraph(row = moved)

            AlarmReceiver().onReceive(context, shadowOf(armedAlarm()).savedIntent)
            assertTrue(
                "The delivery never finished, so nothing about the alarm was observed.",
                graph.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )

            assertTrue(
                "A reminder the user had already re-timed was shown at the old moment: the " +
                    "alarm's own moment did not reach the delivery.",
                graph.notifier.posts.isEmpty(),
            )
            assertEquals(
                "The row of a moved reminder was retired by an alarm for the old moment; the " +
                    "reminder the user actually set is gone.",
                moved,
                graph.reminderRepo.get(moved.id, userId),
            )
        }

    // -- Fixtures ----------------------------------------------------------------

    private fun scheduler() =
        AlarmManagerReminderScheduler(
            context = context,
            clock = FakeClock(Instant.fromEpochMilliseconds(now)),
            reminderRepo = FakeReminderRepository(),
        )

    /**
     * The graph the receiver runs against: a real handler, a real delivery, and a lock
     * that says when the delivery's critical section is over.
     */
    private fun startGraph(row: Reminder): Graph {
        // The graph is replaced per test, and the previous one is stopped here rather
        // than in an `@After`: the receiver runs its delivery in a coroutine of its own,
        // and that coroutine reports a failure through the crash reporter it injects.
        // A graph stopped while the receiver is still running would take the reporter
        // with it, and the failure would surface as a broken test rather than as the
        // report it is.
        if (GlobalContext.getOrNull() != null) stopKoin()
        val currentUser = FakeProfileAwareCurrentUser(initialUserId = userId)
        val reminderRepo = FakeReminderRepository(currentUser = currentUser)
        reminderRepo.seed(row)
        val taskRepo = FakeTaskRepository(explicitCurrentUser = currentUser)
        taskRepo.seed(
            Task(
                id = row.taskId,
                title = "Buy milk",
                createdAt = Instant.fromEpochMilliseconds(now),
                updatedAt = Instant.fromEpochMilliseconds(now),
                userId = userId,
            ),
        )
        val notifier = FakeNotifier()
        val lock = FinishedLock()
        val clock = FakeClock(Instant.fromEpochMilliseconds(now))
        val scheduler = AlarmManagerReminderScheduler(context, clock, reminderRepo)
        // One coordinator for the whole graph, exactly as production has it: the handler's
        // catch-up and the delivery take the same lock.
        val coordinator = ReminderMutationCoordinator(crossProcessLock = lock)
        val delivery =
            ReminderDelivery(
                reminderRepo = reminderRepo,
                taskRepo = taskRepo,
                notifier = notifier,
                reminderMutationCoordinator = coordinator,
            )
        val handler =
            AlarmHandler(
                reminderRepo = reminderRepo,
                reminderScheduler = scheduler,
                delivery = delivery,
                notifier = notifier,
                clock = clock,
                reminderMutationCoordinator = coordinator,
            )
        startKoin {
            modules(
                module {
                    single { handler }
                    single<CrashReportingPort> { RecordingCrashReportingPort() }
                },
            )
        }
        return Graph(reminderRepo = reminderRepo, notifier = notifier, finished = lock.finished)
    }

    private class Graph(
        val reminderRepo: FakeReminderRepository,
        val notifier: FakeNotifier,
        val finished: CountDownLatch,
    )

    /**
     * A lock that answers one question: is the delivery over?
     *
     * The receiver runs its delivery in its own coroutine, so a test cannot simply read
     * the state afterwards and hope the coroutine has run. The lock is the end of the
     * delivery's critical section - the check, the show and the retirement all happen
     * inside it - so its completion is the signal that the delivery is done.
     */
    private class FinishedLock : CrossProcessReminderLock {
        val finished = CountDownLatch(1)

        override suspend fun <T> withLock(block: suspend () -> T): T =
            try {
                block()
            } finally {
                finished.countDown()
            }
    }

    private companion object {
        /** A budget for the delivery to finish, in seconds. */
        const val TIMEOUT_SECONDS = 30L
    }
}
