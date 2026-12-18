package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.alarms.AlarmContract
import com.singularity.todo.feature.pomodoro.PomodoroPhase
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What an alarm arrival actually does.
 *
 * ## Why this test file exists at all
 *
 * These decisions used to live inside `AlarmReceiver`, a `BroadcastReceiver`. Testing that
 * would mean Robolectric, and `androidHostTest` declares no tests — the JUnit 4 / Vintage
 * stack it needs is not wired, and the ADR on that records a live trap: Vintage does not
 * map Jupiter's `@Tag`, so such tests are silently skipped. A test that can vanish is worse
 * than no test.
 *
 * So the decisions moved into [AlarmHandler], which takes plain parameters and is tested
 * here in `commonTest`. What is left untested is the `Intent` parsing and `goAsync()`
 * bookkeeping, which are the parts only a receiver can supply and the parts with no
 * decisions in them.
 *
 * ## What was genuinely uncovered
 *
 * The pomodoro branch had **no** test at all: three phases mapping to three titles, one
 * body that flips on a single phase, and a tag that has to include the timestamp or two
 * phase ends replace one another.
 */
@Tag("fast")
class AlarmHandlerTest {
    /** The lock every reminder change takes; one per test, as in production. */
    private val coordinator = ReminderMutationCoordinator()

    private val clock = FakeClock()
    private val notifier = FakeNotifier()
    private val reminderRepo = FakeReminderRepository()

    /** Records what was armed; the catch-up is the only thing that schedules. */
    private class RecordingScheduler : ReminderScheduler {
        val scheduled = mutableListOf<ReminderId>()

        /** Ids whose arm should throw the raced-past-due refusal, simulating the scheduler. */
        var notArmedIds: Set<ReminderId> = emptySet()

        /**
         * Optional side effect run at the start of every arm, before the refusal. Lets a test
         * advance the clock or mutate the repository while an arm is in flight, modelling the
         * future→past race deterministically without real delays.
         */
        var onArm: (suspend (Reminder) -> Unit)? = null

        override val isSupported: Boolean = true

        override suspend fun schedule(reminder: Reminder) {
            onArm?.invoke(reminder)
            if (reminder.id in notArmedIds) {
                throw ReminderNotArmedException("raced past due: ${reminder.id.value}")
            }
            scheduled += reminder.id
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

    private fun handler(scheduler: RecordingScheduler = RecordingScheduler()) =
        AlarmHandler(
            reminderRepo = reminderRepo,
            reminderScheduler = scheduler,
            delivery = ReminderDelivery(reminderRepo, FakeTaskRepository(), notifier, coordinator),
            notifier = notifier,
            clock = clock,
            reminderMutationCoordinator = coordinator,
        )

    private fun reminder(
        index: Int,
        fireAt: Long,
        recurring: String? = null,
        userId: UserId = TestUsers.DEFAULT,
    ) = Reminder(
        id = ReminderId("r$index"),
        taskId = TaskId("t$index"),
        userId = userId,
        type = ReminderType.Gentle,
        offsetMinutes = 15,
        fireAt = fireAt,
        recurringPattern = recurring,
    )

    // ─── Pomodoro ──────────────────────────────────────────────────────────────

    /**
     * The three phases produce three distinguishable titles.
     *
     * Previously untested, and untestable without pulling Robolectric in for four `when`
     * branches. "Work session ended" and "Short break ended" are the only thing telling a
     * user which one just finished.
     */
    @Test
    fun `each pomodoro phase announces itself distinctly`() =
        runTest {
            val handler = handler()

            handler.pomodoroPhaseEnded(PomodoroPhase.Work)
            handler.pomodoroPhaseEnded(PomodoroPhase.ShortBreak)
            handler.pomodoroPhaseEnded(PomodoroPhase.LongBreak)

            assertEquals(
                listOf("Work session ended", "Short break ended", "Long break ended"),
                notifier.posts.map { it.title },
            )
        }

    /**
     * The body says what to do next, and only a work session suggests a break.
     *
     * This is the whole point of the notification: the other two phases say "Back to
     * work!", which would be nonsense advice after a break.
     */
    @Test
    fun `only a work session suggests a break`() =
        runTest {
            val handler = handler()

            handler.pomodoroPhaseEnded(PomodoroPhase.Work)
            handler.pomodoroPhaseEnded(PomodoroPhase.ShortBreak)

            assertEquals("Time for a break ☕", notifier.posts[0].body)
            assertEquals("Back to work!", notifier.posts[1].body)
        }

    /**
     * Successive phase ends must not replace one another.
     *
     * `Notifier.post`'s tag is a *replace* key. A tag without the timestamp would mean
     * the second phase end silently overwrites the first, and the user sees one
     * notification instead of two.
     */
    @Test
    fun `the pomodoro tag distinguishes successive phase ends`() =
        runTest {
            val handler = handler()

            handler.pomodoroPhaseEnded(PomodoroPhase.Work)
            // Advance the clock: the tag carries the millisecond precisely so that two phase
            // ends in the same session do not share a replace key. Without moving it, both
            // calls land on 0 and the assertion below would be testing the clock, not the tag.
            clock.advance(1.seconds)
            handler.pomodoroPhaseEnded(PomodoroPhase.Work)

            val tags = notifier.posts.map { it.tag }
            assertTrue(
                tags.all { it.startsWith("pomodoro:Work:") },
                "the tag must carry the phase, got $tags",
            )
            assertEquals(
                tags.size,
                tags.distinct().size,
                "two phase ends one second apart must not share a replace key: $tags",
            )
        }

    // ─── Catch-up ──────────────────────────────────────────────────────────────

    /**
     * The load-bearing one: fire what was missed, **then** re-arm.
     *
     * Reversed, a past-due one-shot would be deleted by the fire and re-armed in the same
     * pass, and fire again on the next boot. Retiring a one-shot is its entire job.
     */
    @Test
    fun `catch-up fires the missed ones and re-arms only what is still ahead`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val missed = reminder(0, fireAt = now - 1_000)
            val upcoming = reminder(1, fireAt = now + 3_600_000)
            reminderRepo.seed(missed, upcoming)
            val scheduler = RecordingScheduler()

            handler(scheduler).catchUp()

            assertEquals(
                listOf(upcoming.id.value),
                scheduler.scheduled.map { it.value },
                "a reminder that already fired must not be re-armed, or it fires forever",
            )
            assertTrue(
                reminderRepo.reminders.value.containsKey(missed.id.value) == false,
                "the past-due one-shot was retired by the fire",
            )
        }

    /**
     * A recurring reminder survives its catch-up fire and is re-armed.
     *
     * The mirror of the one-shot case, and the reason the delete decision exists at all.
     */
    @Test
    fun `a recurring reminder that is past due is re-armed, not retired`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val series = reminder(0, fireAt = now - 1_000, recurring = "FREQ=DAILY")
            reminderRepo.seed(series)
            val scheduler = RecordingScheduler()

            handler(scheduler).catchUp()

            assertTrue(
                reminderRepo.reminders.value.containsKey(series.id.value),
                "the caller re-arms a series; deleting it here would end it",
            )
            assertEquals(1, notifier.posts.size, "and it was still shown")
        }

    /**
     * The catch-up is capped.
     *
     * A device off for a week has no business presenting forty notifications on first
     * unlock. The cap is the difference between "catch up" and "flood".
     */
    @Test
    fun `catch-up fires at most the capped number of reminders`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            reminderRepo.seed(*(1..30).map { reminder(it, fireAt = now - 1_000 - it) }.toTypedArray())

            handler().catchUp()

            assertEquals(
                20,
                notifier.posts.size,
                "the past-due query is capped; 30 missed reminders must not become 30 notifications",
            )
        }

    /** Nothing missed, nothing to do — and importantly, nothing armed from the stale rows. */
    @Test
    fun `catch-up with nothing due is a no-op`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            reminderRepo.seed(reminder(0, fireAt = now + 3_600_000))
            val scheduler = RecordingScheduler()

            handler(scheduler).catchUp()

            assertTrue(notifier.posts.isEmpty())
            assertEquals(1, scheduler.scheduled.size)
        }

    // ─── Single fire ───────────────────────────────────────────────────────────

    @Test
    fun `a fired reminder is delivered through the shared delivery path`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val notifier = FakeNotifier()
            val notifierPort = notifier
            val r = reminder(7, fireAt = clock.now().toEpochMilliseconds() + 1_000)
            reminderRepo.seed(r)
            AlarmHandler(
                reminderRepo = reminderRepo,
                reminderScheduler = RecordingScheduler(),
                delivery = ReminderDelivery(reminderRepo, FakeTaskRepository(), notifierPort, coordinator),
                notifier = notifierPort,
                clock = clock,
                reminderMutationCoordinator = coordinator,
            ).reminderFired(r.id, r.userId)

            assertEquals(1, notifierPort.posts.size)
        }

    /**
     * A reminder belonging to another profile is still armed at boot.
     *
     * This is the gap the cross-profile read closes. Before it, `catchUp` armed from the
     * profile-scoped query, so a reminder for a profile that was not active on this boot
     * simply never fired — the row existed, the UI said it was set, and nothing reminded
     * anyone until its owner switched to that profile and relaunched.
     *
     * Both halves are asserted: the other profile's reminder is armed, and the active
     * profile's is not special-cased into being the only one.
     */
    @Test
    fun `catch-up arms reminders belonging to other profiles`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val repo = FakeReminderRepository()
            val scheduler = RecordingScheduler()
            val notifier = FakeNotifier()
            val other =
                Reminder(
                    id = ReminderId("other-profile"),
                    taskId = TaskId("t9"),
                    userId = UserId("someone-else"),
                    type = ReminderType.Gentle,
                    offsetMinutes = 15,
                    fireAt = now + 60_000,
                    recurringPattern = null,
                )
            val mine =
                Reminder(
                    id = ReminderId("active-profile"),
                    taskId = TaskId("t10"),
                    userId = TestUsers.DEFAULT,
                    type = ReminderType.Gentle,
                    offsetMinutes = 15,
                    fireAt = now + 120_000,
                    recurringPattern = null,
                )
            repo.seed(mine, other)

            AlarmHandler(
                reminderRepo = repo,
                reminderScheduler = scheduler,
                delivery = ReminderDelivery(repo, FakeTaskRepository(), notifier, coordinator),
                notifier = notifier,
                clock = clock,
                reminderMutationCoordinator = coordinator,
            ).catchUp()

            assertEquals(
                listOf("active-profile", "other-profile"),
                scheduler.scheduled.map { it.value }.sorted(),
                "arming at boot is a device-wide operation and must not stop at the active profile",
            )
        }

    /**
     * A raced past-due refusal during the future-only re-arm must not abort the whole batch.
     *
     * The re-arm loop filters `fireAt > now`, but wall-clock time advances between that filter
     * and each arm, so an imminent reminder can reach the scheduler already past due and be
     * refused with [ReminderNotArmedException]. `AlarmHandler.catchUp` narrow-catches just that
     * refusal for the one raced item and continues arming the rest; other arm failures still
     * propagate to the receiver/worker. This pins the boot/data-changed caller safety for the
     * new throw contract without modifying the Android receiver or its alarm guarantees.
     */
    @Test
    fun `a raced past-due refusal during re-arm skips that item and continues the batch`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val raced = reminder(0, fireAt = now + 60_000)
            val later = reminder(1, fireAt = now + 120_000)
            reminderRepo.seed(raced, later)
            val scheduler =
                RecordingScheduler().apply {
                    notArmedIds = setOf(raced.id)
                }

            // Must not throw: the raced item is skipped and the remaining future reminder arms.
            handler(scheduler).catchUp()

            assertEquals(
                listOf(later.id.value),
                scheduler.scheduled.map { it.value },
                "a raced past-due refusal must skip only that item and still arm the rest",
            )
            // Both rows were future relative to the captured `now`, so the past-due fire loop did
            // not retire them; the narrow re-arm catch skips the arm but deletes nothing.
            assertTrue(
                reminderRepo.reminders.value.containsKey(raced.id.value),
                "the skipped raced row is not deleted by the re-arm catch",
            )
            assertTrue(
                reminderRepo.reminders.value.containsKey(later.id.value),
                "the armed reminder's row remains",
            )
        }

    /**
     * MAJOR-1 regression: a reminder that is future when the re-arm snapshot is read can be
     * past due by the time its arm runs. The scheduler refuses that stale arm with
     * [ReminderNotArmedException]; the catch must not merely log and skip, or the row is left
     * with no timer and no guaranteed delivery. It re-reads the row's CURRENT state and, when
     * it is still genuinely due, delivers it through the same [ReminderDelivery] path the
     * past-due queue uses, retiring a one-shot only after successful delivery.
     *
     * The raced row is seeded under a non-active profile on purpose: the fresh read has to be
     * the cross-profile `observeAllProfiles` seam, because the profile-scoped `get(id)` would
     * return null for another profile and falsely report it deleted. `fire(id, userId)` reads
     * through that same scoped `get`, so it is not the cross-profile seam; `fireKnown(fresh)`
     * delivers the fresh row using its own owner.
     */
    @Test
    fun `a raced future-to-past reminder is delivered from its fresh row and retired`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val raced = reminder(0, fireAt = now + 60_000, userId = UserId("raced-profile"))
            val later = reminder(1, fireAt = now + 120_000)
            reminderRepo.seed(raced, later)
            val scheduler =
                RecordingScheduler().apply {
                    notArmedIds = setOf(raced.id)
                    onArm = { r ->
                        if (r.id == raced.id) {
                            // Time crosses the reminder's fireAt while its arm is in flight,
                            // so the stale snapshot is past due when schedule() refuses it.
                            clock.advance(120.seconds)
                        }
                    }
                }

            handler(scheduler).catchUp()

            // The refused arm is not recorded as armed, but the batch was not aborted: the
            // remaining future reminder still armed.
            assertEquals(
                listOf(later.id.value),
                scheduler.scheduled.map { it.value },
                "a raced refusal must deliver that item and continue arming the rest",
            )

            // The raced reminder is nevertheless delivered, with its profile-scoped tag.
            val post =
                notifier.posts.singleOrNull {
                    it.tag == AlarmContract.tagFor(raced.userId, raced.id)
                }
            assertNotNull(
                post,
                "a reminder that raced future→past must still be delivered from its fresh row",
            )
            assertEquals(
                AlarmContract.tagFor(raced.userId, raced.id),
                post.tag,
                "the notification tag/profile must be preserved through the fresh delivery",
            )

            // A one-shot is retired only after successful delivery.
            assertFalse(
                reminderRepo.reminders.value.containsKey(raced.id.value),
                "the delivered one-shot raced reminder must be deleted, not left with no alarm",
            )
            // The other future reminder is armed, not delivered; exactly one post happened.
            assertTrue(
                notifier.posts.none {
                    it.tag == AlarmContract.tagFor(later.userId, later.id)
                },
                "a still-future reminder must not be posted by the catch-up delivery",
            )
            assertEquals(1, notifier.posts.size, "only the raced, now-due reminder is posted")
        }

    /**
     * MAJOR-1 branch: if the fresh cross-profile re-read finds the raced row was deleted,
     * the catch skips delivery rather than posting from the stale held snapshot.
     */
    @Test
    fun `a raced refusal whose fresh row was deleted delivers nothing and continues`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val raced = reminder(0, fireAt = now + 60_000)
            val later = reminder(1, fireAt = now + 120_000)
            reminderRepo.seed(raced, later)
            val scheduler =
                RecordingScheduler().apply {
                    notArmedIds = setOf(raced.id)
                    onArm = { r ->
                        if (r.id == raced.id) {
                            // The row is deleted by another path while the arm is in flight.
                            reminderRepo.delete(r.id, r.userId)
                            clock.advance(120.seconds)
                        }
                    }
                }

            handler(scheduler).catchUp()

            assertTrue(
                notifier.posts.none {
                    it.tag == AlarmContract.tagFor(raced.userId, raced.id)
                },
                "a deleted raced reminder must not be delivered from the stale snapshot",
            )
            assertEquals(
                listOf(later.id.value),
                scheduler.scheduled.map { it.value },
                "the batch must continue after a deleted raced item",
            )
            assertFalse(reminderRepo.reminders.value.containsKey(raced.id.value))
        }

    /**
     * MAJOR-1 branch: if the fresh row was rescheduled to a time still strictly in the future,
     * the catch must not deliver the stale snapshot and must not re-arm a stale timer; the new
     * future time is owned by the reschedule path / a later catch-up.
     */
    @Test
    fun `a raced refusal whose fresh row is still future is not delivered or stale-armed`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val raced = reminder(0, fireAt = now + 60_000)
            reminderRepo.seed(raced)
            val newFireAt = now + 3_600_000L
            val scheduler =
                RecordingScheduler().apply {
                    notArmedIds = setOf(raced.id)
                    onArm = { r ->
                        if (r.id == raced.id) {
                            // The stale arm's time has passed ...
                            clock.advance(120.seconds)
                            // ... but the row was concurrently rescheduled well into the future.
                            reminderRepo.upsert(r.copy(fireAt = newFireAt))
                        }
                    }
                }

            handler(scheduler).catchUp()

            assertTrue(
                notifier.posts.none {
                    it.tag == AlarmContract.tagFor(raced.userId, raced.id)
                },
                "a rescheduled future reminder must not be delivered from the stale past-due snapshot",
            )
            val fresh = reminderRepo.reminders.value[raced.id.value]
            assertNotNull(fresh, "the rescheduled row still exists")
            assertEquals(newFireAt, fresh.fireAt, "the fresh future time is retained")
            assertTrue(
                scheduler.scheduled.none { it == raced.id },
                "the catch must not retry the stale arm; the future row is armed by its own path",
            )
        }
}
