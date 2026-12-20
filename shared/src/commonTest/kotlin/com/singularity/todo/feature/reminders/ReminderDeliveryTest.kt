package com.singularity.todo.feature.reminders

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testTask
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What happens to a reminder once its platform has decided to fire it.
 *
 * ## Why this is in `commonTest`
 *
 * This used to be a JVM-only test over `JvmReminderFire.fire`, which was one of **three**
 * copies of these four steps: the Android `AlarmReceiver` single-fire path, its boot
 * catch-up loop, and the Desktop launcher. A JVM-only test could only ever cover one of
 * them, which is how three copies survived a codebase this disciplined.
 *
 * The logic now lives in [ReminderDelivery], which both platforms call, so the coverage
 * belongs in `commonTest` where it constrains every caller. If Android's receiver ever
 * goes back to assembling its own notification, these tests stop saying anything true
 * about the Android path — which is the point, and is detectable only because the class
 * is shared rather than duplicated.
 */
@Tag("fast")
class ReminderDeliveryTest {
    /** The lock every reminder change takes; one per test, as in production. */
    private val coordinator = ReminderMutationCoordinator()

    private fun reminder(
        taskId: TaskId = TaskId("t1"),
        recurring: String? = null,
    ) = Reminder(
        id = ReminderId.generate(),
        taskId = taskId,
        userId = TestUsers.DEFAULT,
        type = ReminderType.Gentle,
        offsetMinutes = 15,
        fireAt = 1_800_000_000_000L,
        recurringPattern = recurring,
    )

    private fun delivery(
        reminderRepo: FakeReminderRepository = FakeReminderRepository(),
        taskRepo: FakeTaskRepository = FakeTaskRepository(),
        notifier: com.singularity.todo.core.notifications.Notifier = FakeNotifier(supported = true),
        logger: Logger = Logger.withTag("ReminderDelivery"),
    ) = ReminderDelivery(reminderRepo, taskRepo, notifier, coordinator, logger)

    /**
     * The title is read now, not remembered from arm time.
     *
     * The whole reason the Desktop backend runs a launcher that opens the database rather
     * than printing a title baked into a systemd unit. Renaming a task after arming must
     * change what the notification says.
     */
    @Test
    fun `the notification carries the task title as it is at fire time`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val taskRepo = FakeTaskRepository()
            val notifier = FakeNotifier()
            val reminder = reminder()
            reminderRepo.seed(reminder)
            taskRepo.seed(testTask(id = reminder.taskId, title = "Renamed after arming"))

            val outcome = delivery(reminderRepo, taskRepo, notifier).fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(ReminderDelivery.Outcome.Posted, outcome)
            assertEquals(
                "Reminder: Renamed after arming",
                notifier.posts.single().title,
                "a stale title here is the defect the launcher's database read exists to avoid",
            )
        }

    /**
     * A deleted task still produces a notification, with the generic title.
     *
     * `ReminderFireLogic` decides this, and it is deliberate: the user asked to be
     * reminded about something, and "Task Reminder" is more use than silence.
     */
    @Test
    fun `a reminder whose task is gone falls back to the generic title`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier()
            val reminder = reminder()
            reminderRepo.seed(reminder)

            delivery(reminderRepo, taskRepo = FakeTaskRepository(), notifier = notifier)
                .fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals("Task Reminder", notifier.posts.single().title)
        }

    /** The tag is the same one every other reminder uses, so nothing can double-post. */
    @Test
    fun `the notification is tagged by the firing profile`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier()
            val reminder = reminder()
            reminderRepo.seed(reminder)

            delivery(reminderRepo, notifier = notifier).fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(
                "reminder:${reminder.userId.value}:${reminder.id.value}",
                notifier.posts.single().tag,
            )
        }

    /**
     * A one-shot is retired; a recurring one is kept for its caller to re-arm.
     *
     * Retiring the one-shot is what stops a notification reappearing on every launch: the
     * desktop entry point re-arms everything in the database, so a row left behind would be
     * armed again forever.
     */
    @Test
    fun `a one-shot reminder is deleted after it fires`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)

            delivery(reminderRepo).fire(reminder.id, reminder.userId, reminder.fireAt)

            assertNull(
                reminderRepo.reminders.value[reminder.id.value],
                "a one-shot that is not deleted is re-armed on every launch, forever",
            )
        }

    @Test
    fun `a recurring reminder survives its fire`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder(recurring = "FREQ=DAILY")
            reminderRepo.seed(reminder)

            delivery(reminderRepo).fire(reminder.id, reminder.userId, reminder.fireAt)

            assertTrue(
                reminderRepo.reminders.value.containsKey(reminder.id.value),
                "the caller re-arms a recurring reminder; deleting it here would end the series",
            )
        }

    /**
     * A fire for a moment the row no longer names shows nothing and retires nothing.
     *
     * The delivery acts on a row it did not write: it reads the reminder that fired,
     * shows it, and deletes it because a one-shot has been shown. The row it acts on is
     * keyed by id — and the task detail screen *edits* the reminder under the same id.
     * So a row that changed in between belongs to whoever changed it: the user picked a
     * new time in the task detail, and this fire belongs to the moment they moved away
     * from.
     *
     * Showing it would deliver the reminder at the old moment — the very thing the user
     * undid by moving it. Deleting it would retire the reminder they have not seen yet,
     * while the alarm armed for the new moment would find no row and show nothing. So
     * neither happens, and the outcome says so: [ReminderDelivery.Outcome.Superseded] is
     * not an error and there is nothing to retry.
     *
     * The row is what both owners can agree on — a delivery that runs in another
     * process does not share the lock — so the comparison is made against the row as it
     * is now, not against the snapshot the caller held.
     */
    @Test
    fun `a fire for a moment the row no longer names shows nothing and retires nothing`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)
            // Somebody else changed the row after the alarm was armed: the user picked
            // a new time in the task detail.
            val changed = reminder.copy(fireAt = reminder.fireAt + 3_600_000)
            reminderRepo.upsert(changed)

            val outcome = delivery(reminderRepo, notifier = notifier).fireKnown(reminder)

            assertEquals(ReminderDelivery.Outcome.Superseded, outcome)
            assertTrue(
                notifier.posts.isEmpty(),
                "the notification would carry a moment the user has moved away from",
            )
            assertEquals(
                changed.fireAt,
                assertNotNull(reminderRepo.reminders.value[reminder.id.value]).fireAt,
                "the row belongs to whoever changed it; the delivery does not retire it",
            )
        }

    /**
     * A host that cannot display anything says so instead of pretending.
     *
     * `NoNotifier` is a distinct outcome rather than a silent `Posted`, because a reminder
     * that was armed and then could not be shown is the one case where the user is worse
     * off than if it had never been created — and the log is the only place that fact will
     * ever appear.
     */
    @Test
    fun `nothing is posted and the row is kept when the host cannot display`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier(supported = false)
            val reminder = reminder()
            reminderRepo.seed(reminder)

            val outcome =
                delivery(
                    reminderRepo,
                    notifier = notifier,
                ).fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(ReminderDelivery.Outcome.NoNotifier, outcome)
            assertTrue(notifier.posts.isEmpty())
            assertTrue(
                reminderRepo.reminders.value.containsKey(reminder.id.value),
                "the row must survive so the reminder can fire once the host can display again",
            )
        }

    /** A row that is gone, or belongs to another profile, is not an error worth shouting about. */
    @Test
    fun `a missing reminder reports NotFound without posting anything`() =
        runTest {
            val notifier = FakeNotifier()

            val outcome = delivery(notifier = notifier).fire(ReminderId("never-existed"), TestUsers.DEFAULT, null)

            assertEquals(ReminderDelivery.Outcome.NotFound, outcome)
            assertTrue(notifier.posts.isEmpty())
        }

    /**
     * The boot catch-up path, which enumerates rows instead of looking each one up.
     *
     * It exists as a separate entry point because re-reading each row through `get()` would
     * filter it by the active profile — dropping reminders from a batch that was built
     * precisely to be profile-complete. Pinned here because that is the one behavioural
     * difference between the two entry points, and it is the kind of difference that gets
     * "tidied up" into a bug.
     */
    @Test
    fun `fireKnown posts and retires a row the caller already holds`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier()
            val reminder = reminder()
            reminderRepo.seed(reminder)

            val outcome = delivery(reminderRepo, notifier = notifier).fireKnown(reminder)

            assertEquals(ReminderDelivery.Outcome.Posted, outcome)
            assertEquals(
                "reminder:${reminder.userId.value}:${reminder.id.value}",
                notifier.posts.single().tag,
                "an enumerated row is charged to its own profile",
            )
            assertNull(reminderRepo.reminders.value[reminder.id.value])
        }

    @Test
    fun `fireKnown keeps a recurring row`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder(recurring = "FREQ=DAILY")
            reminderRepo.seed(reminder)

            delivery(reminderRepo).fireKnown(reminder)

            assertTrue(reminderRepo.reminders.value.containsKey(reminder.id.value))
        }

    /**
     * The row is read with the owner the alarm was armed for — not with the active
     * profile.
     *
     * The alarm is keyed by `(profile, reminder)`, and the profile in the key is the
     * profile that owns the reminder. So the fire is charged to that profile and the row
     * is read with it: a Desktop unit that fires a reminder of a profile that is not the
     * active one still delivers it, instead of reporting `NotFound` for a reminder that
     * exists.
     *
     * The other profile's rows are untouched — that is the half of the isolation that
     * matters, and it is asserted here: the fire retires the row it was charged to and
     * nothing else.
     */
    @Test
    fun `a fire is charged to the profile the alarm was armed for`() =
        runTest {
            val notifier = FakeNotifier()
            val reminder = reminder()
            val otherProfile = reminder().copy(id = ReminderId.generate(), userId = UserId("someone-else"))
            // Seeded regardless of who is active: `seed` writes the store directly.
            val reminderRepo =
                FakeReminderRepository(
                    currentUser = FakeProfileAwareCurrentUser(UserId("someone-else")),
                ).apply {
                    seed(reminder, otherProfile)
                }

            val outcome =
                ReminderDelivery(reminderRepo, FakeTaskRepository(), notifier, coordinator)
                    .fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(
                ReminderDelivery.Outcome.Posted,
                outcome,
                "the row belongs to the profile the alarm was armed for, and that profile " +
                    "charged the fire",
            )
            assertNull(
                reminderRepo.reminders.value[reminder.id.value],
                "the one-shot that fired is retired",
            )
            assertTrue(
                reminderRepo.reminders.value.containsKey(otherProfile.id.value),
                "another profile's reminder must not be touched",
            )
        }

    /**
     * The alarm-driven path carries the moment it was armed for, and a fire whose moment
     * the row no longer names is skipped.
     *
     * This is the defect the whole `expectedFireAt` plumbing exists for: the reminder id
     * does not change when the user re-times the reminder, so the delivery — which reads
     * the row by id — cannot tell that the alarm it is serving belongs to a moment the row
     * has moved away from. Without the expectation, the notification arrives at the old
     * moment: the user gets a reminder for a time they moved the reminder away from, and
     * the reminder they actually set arrives later as well.
     */
    @Test
    fun `an alarm for a moment the row no longer names shows nothing`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)
            // The user re-timed the reminder: the row says another moment, and the alarm
            // that woke this delivery was armed for the old one.
            val changed = reminder.copy(fireAt = reminder.fireAt + 3_600_000)
            reminderRepo.upsert(changed)

            val outcome =
                delivery(reminderRepo, notifier = notifier)
                    .fire(reminder.id, reminder.userId, expectedFireAt = reminder.fireAt)

            assertEquals(ReminderDelivery.Outcome.Superseded, outcome)
            assertTrue(notifier.posts.isEmpty(), "the notification would be for the old moment")
            assertEquals(
                changed.fireAt,
                assertNotNull(reminderRepo.reminders.value[reminder.id.value]).fireAt,
                "the row belongs to whoever changed it; the delivery does not retire it",
            )
        }

    /**
     * A fire with no expectation to check is delivered as it is.
     *
     * An alarm armed before the moment travelled with it carries none, and the delivery
     * then has nothing to compare the row against. Refusing to deliver would lose a
     * reminder the user is owed, so the row is shown as it is.
     */
    @Test
    fun `a fire with no expectation is delivered`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)

            val outcome =
                delivery(reminderRepo, notifier = notifier)
                    .fire(reminder.id, reminder.userId, expectedFireAt = null)

            assertEquals(ReminderDelivery.Outcome.Posted, outcome)
            assertEquals(1, notifier.posts.size)
        }

    /**
     * A failed delete must not un-post the notification.
     *
     * The notification was shown, which is what the user was promised. Leaving the row
     * behind means the reminder fires again, which is recoverable; withholding the
     * notification is not. This is the one place where the two platforms previously had
     * no shared code and could have disagreed about whether a failed delete is a failure.
     */
    @Test
    fun `a failed delete still reports Posted`() =
        runTest {
            val reminderRepo =
                FakeReminderRepository().apply {
                    deleteWithUserIdOverride = Result.failure(IllegalStateException("db gone"))
                }
            val notifier = FakeNotifier()
            val reminder = reminder()
            reminderRepo.seed(reminder)

            val outcome =
                delivery(
                    reminderRepo,
                    notifier = notifier,
                ).fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(ReminderDelivery.Outcome.Posted, outcome)
            assertEquals(1, notifier.posts.size)
        }

    /**
     * A delete that **failed** is logged, not just survived.
     *
     * The repository answers with a `Result` of its own, so a failed delete can arrive in
     * two ways: the call throws, or the call comes back with `Result.failure`. The second
     * one used to pass through the outer `Result` unnoticed — the outer result said the
     * *call* succeeded — so a row that stayed behind was a reminder that would fire again,
     * with no trace of why it was still there.
     */
    @Test
    fun `a delete that failed is logged and still reports Posted`() =
        runTest {
            val writer = CapturingLogWriter()
            val reminderRepo =
                FakeReminderRepository().apply {
                    deleteWithUserIdOverride = Result.failure(IllegalStateException("db gone"))
                }
            val notifier = FakeNotifier()
            val reminder = reminder()
            reminderRepo.seed(reminder)

            val outcome =
                delivery(reminderRepo, notifier = notifier, logger = logger(writer))
                    .fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(ReminderDelivery.Outcome.Posted, outcome)
            assertEquals(1, notifier.posts.size)
            val warning =
                writer.entries
                    .firstOrNull { it.severity == Severity.Warn }
            assertNotNull(warning, "the failed delete is recorded: ${writer.entries}")
            assertTrue(
                warning.message.contains("delete"),
                "the warning says what failed: ${warning.message}",
            )
            assertTrue(
                warning.throwable is IllegalStateException,
                "the warning carries the cause: ${warning.throwable}",
            )
        }

    /**
     * A delete that **threw** is logged the same way.
     *
     * The two ways a delete fails arrive at the caller differently, and both are the same
     * answer: the row is still there, and the notification was shown anyway.
     */
    @Test
    fun `a delete that threw is logged and still reports Posted`() =
        runTest {
            val writer = CapturingLogWriter()
            val reminderRepo =
                FakeReminderRepository().apply {
                    deleteException = IllegalStateException("db gone")
                }
            val notifier = FakeNotifier()
            val reminder = reminder()
            reminderRepo.seed(reminder)

            val outcome =
                delivery(reminderRepo, notifier = notifier, logger = logger(writer))
                    .fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(ReminderDelivery.Outcome.Posted, outcome)
            assertEquals(1, notifier.posts.size)
            val warning =
                writer.entries
                    .firstOrNull { it.severity == Severity.Warn }
            assertNotNull(warning, "the failed delete is recorded: ${writer.entries}")
            assertTrue(
                warning.throwable is IllegalStateException,
                "the warning carries the cause: ${warning.throwable}",
            )
        }

    @Test
    fun `notification failure does not delete one-shot reminder`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)
            val notifier =
                object : com.singularity.todo.core.notifications.Notifier {
                    override val isSupported: Boolean = true

                    override fun post(
                        tag: String,
                        title: String,
                        body: String,
                        viewId: String?,
                    ): Unit = error("notify-send exited 1")
                }

            val outcome =
                delivery(
                    reminderRepo,
                    notifier = notifier,
                ).fire(reminder.id, reminder.userId, reminder.fireAt)

            assertEquals(ReminderDelivery.Outcome.NoNotifier, outcome)
            assertTrue(
                reminderRepo.reminders.value.containsKey(reminder.id.value),
                "a one-shot row must survive when notification delivery failed",
            )
        }

    @Test
    fun `notification failure does not delete known one-shot reminder`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)
            val notifier =
                object : com.singularity.todo.core.notifications.Notifier {
                    override val isSupported: Boolean = true

                    override fun post(
                        tag: String,
                        title: String,
                        body: String,
                        viewId: String?,
                    ): Unit = error("notify-send exited 1")
                }

            val outcome = delivery(reminderRepo, notifier = notifier).fireKnown(reminder)

            assertEquals(ReminderDelivery.Outcome.NoNotifier, outcome)
            assertTrue(
                reminderRepo.reminders.value.containsKey(reminder.id.value),
                "catch-up/known fire must not delete a one-shot row when notification delivery failed",
            )
        }

    /**
     * A notifier that throws `CancellationException` must not have that CE mapped to
     * [ReminderDelivery.Outcome.NoNotifier] or swallowed. `runCatchingCancellable` rethrows CE so
     * coroutine cancellation propagates; the one-shot delete after a successful post is therefore
     * not reached and the row survives. Covers the [ReminderDelivery.fire] entry point.
     */
    @Test
    fun `notifier cancellation propagates from fire instead of becoming NoNotifier`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)
            val cancelling =
                object : com.singularity.todo.core.notifications.Notifier {
                    override val isSupported: Boolean = true

                    override fun post(
                        tag: String,
                        title: String,
                        body: String,
                        viewId: String?,
                    ): Unit = throw kotlinx.coroutines.CancellationException("delivery cancelled")
                }

            assertFailsWith<kotlinx.coroutines.CancellationException> {
                delivery(reminderRepo, notifier = cancelling).fire(reminder.id, reminder.userId, reminder.fireAt)
            }
            assertTrue(
                reminderRepo.reminders.value.containsKey(reminder.id.value),
                "a cancelled delivery must not delete the one-shot row",
            )
        }

    /**
     * The same CE propagation for the boot/catch-up entry point [ReminderDelivery.fireKnown],
     * which shares the post path but enumerates rows rather than looking one up.
     */
    @Test
    fun `notifier cancellation propagates from fireKnown instead of becoming NoNotifier`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder(recurring = null)
            reminderRepo.seed(reminder)
            val cancelling =
                object : com.singularity.todo.core.notifications.Notifier {
                    override val isSupported: Boolean = true

                    override fun post(
                        tag: String,
                        title: String,
                        body: String,
                        viewId: String?,
                    ): Unit = throw kotlinx.coroutines.CancellationException("delivery cancelled")
                }

            assertFailsWith<kotlinx.coroutines.CancellationException> {
                delivery(reminderRepo, notifier = cancelling).fireKnown(reminder)
            }
            assertTrue(
                reminderRepo.reminders.value.containsKey(reminder.id.value),
                "a cancelled catch-up delivery must not delete the one-shot row",
            )
        }

    /**
     * A failure reading the task title is an infrastructure error, not a delivery outcome.
     *
     * The title read happens outside the notifier `runCatchingCancellable` boundary, so it
     * propagates instead of being reported as a posted notification or a [ReminderDelivery.Outcome.NoNotifier].
     * Nothing is posted and the one-shot row is not deleted: a failed read must never look like a
     * successfully delivered reminder.
     */
    @Test
    fun `a task read failure does not post delete or report a false delivery`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val reminder = reminder()
            reminderRepo.seed(reminder)
            val taskRepo =
                object : FakeTaskRepository() {
                    override suspend fun get(id: TaskId): Task? = error("task db read failed")
                }
            val notifier = FakeNotifier()

            val failure =
                assertFailsWith<IllegalStateException> {
                    delivery(reminderRepo, taskRepo, notifier).fire(reminder.id, reminder.userId, reminder.fireAt)
                }
            assertTrue(failure.message?.contains("task db read failed") == true)
            assertTrue(notifier.posts.isEmpty(), "the title read fails before the notifier is called")
            assertTrue(
                reminderRepo.reminders.value.containsKey(reminder.id.value),
                "the row must survive when delivery did not succeed",
            )
        }
}

/** Captures what the delivery logs, so the diagnosis of a failed delete can be asserted. */
private class CapturingLogWriter : LogWriter() {
    data class Entry(val severity: Severity, val message: String, val tag: String, val throwable: Throwable?)

    val entries: MutableList<Entry> = mutableListOf()

    override fun log(
        severity: Severity,
        message: String,
        tag: String,
        throwable: Throwable?,
    ) {
        entries += Entry(severity, message, tag, throwable)
    }
}

/** A logger that writes into [writer] instead of into the platform's log. */
private fun logger(writer: CapturingLogWriter): Logger = Logger(loggerConfigInit(writer), "ReminderDelivery")
