package com.singularity.todo.feature.tasks.domain

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.Either
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSchedulingDeps
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskFromDraftUseCase
import com.singularity.todo.feature.tasks.domain.usecase.MaterializeRecurringSeriesUseCase
import com.singularity.todo.test.fakes.FakeAttachmentRepository
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeReminderScheduler
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import com.singularity.todo.test.fakes.fakeTaskSchedulingDeps
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The reminder a draft asks for becomes the task's reminder.
 *
 * The create screen could not ask for a reminder at all: the draft carried no
 * reminder, so a task created through it could never remind anybody. The task
 * detail could, and it wrote the reminder through the owners of the task's
 * schedule. This is the create path doing the same thing, and this test is what
 * says so.
 *
 * The refusal cases are here too, because a reminder is a promise: a reminder
 * that cannot fire, or one that would fire at once, is worse than no reminder,
 * and the save is refused rather than quietly dropping what the person asked
 * for.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Domain")
class CreateTaskFromDraftReminderTest {
    private val today = LocalDate(2026, 6, 15)
    private val clock = FakeClock(Instant.parse("2026-06-15T10:00:00Z"))
    private val repo = FakeTaskRepository()
    private val unitOfWork = FakeUnitOfWork()
    private val reminderRepo = FakeReminderRepository()
    private val scheduler = FakeReminderScheduler()
    private val notifier = FakeNotifier()
    private val currentUser = FakeProfileAwareCurrentUser()

    /**
     * The due moment of a draft with a date and no time: noon of that day, in
     * the test's zone. Written out rather than computed by the code under test,
     * so that a change in the rule shows up as a failing expectation.
     */
    private val noon = Instant.parse("2026-06-15T12:00:00Z").toEpochMilliseconds()

    private fun useCase(scheduling: TaskSchedulingDeps = scheduling()) =
        CreateTaskFromDraftUseCase(
            repo = repo,
            clock = clock,
            scheduling = scheduling,
            currentUser = currentUser,
            checklistRepository = FakeChecklistRepository(),
            attachmentRepository = FakeAttachmentRepository(),
            unitOfWork = unitOfWork,
            materialize = MaterializeRecurringSeriesUseCase(repo, unitOfWork, clock),
        )

    private fun scheduling() =
        fakeTaskSchedulingDeps(
            reminderRepo = reminderRepo,
            reminderScheduler = scheduler,
            notifier = notifier,
            unitOfWork = unitOfWork,
        )

    private fun draft(
        date: LocalDate? = today,
        reminder: ReminderOffset? = null,
    ) = TaskDraft(
        title = FieldOwnedText.empty().seeded("Buy bread"),
        dueDate = date?.let { DueDateOption.Custom(it, it.toString()) } ?: DueDateOption.None,
        reminderOffset = reminder,
    )

    @Test
    fun `a draft with a reminder writes the reminder and arms the alarm`() =
        runTest {
            val result = useCase()(draft(reminder = ReminderOffset.FIFTEEN_MIN))

            val id = assertIs<Either.Right<TaskId>>(result).value
            val written = reminderRepo.reminders.value.values
            assertEquals(
                1,
                written.size,
                "the save wrote one reminder row — the draft asked for one reminder",
            )
            val row = written.single()
            assertEquals(id.value, row.taskId.value, "the reminder belongs to the task the save created")
            assertEquals(-15, row.offsetMinutes, "the offset counts back from the due moment")
            assertEquals(
                noon - 15 * 60_000L,
                row.fireAt,
                "the reminder fires a quarter of an hour before the due moment",
            )
            assertEquals(
                1,
                scheduler.scheduled.size,
                "and the alarm was armed — a row without an alarm never notifies",
            )
        }

    @Test
    fun `a draft without a reminder writes no reminder and arms no alarm`() =
        runTest {
            val result = useCase()(draft())

            assertIs<Either.Right<TaskId>>(result)
            assertTrue(reminderRepo.reminders.value.isEmpty(), "no reminder was asked for, so none was written")
            assertTrue(scheduler.scheduled.isEmpty(), "and no alarm was armed")
        }

    @Test
    fun `a reminder without a due date is refused and no task is written`() =
        runTest {
            val result = useCase()(draft(date = null, reminder = ReminderOffset.FIFTEEN_MIN))

            val error = assertIs<Either.Left<AppError>>(result).error
            assertEquals("task.reminder.no_due_date", error.code)
            assertTrue(repo.tasks.value.isEmpty(), "the refused save left no task behind")
            assertTrue(scheduler.scheduled.isEmpty(), "and no alarm was armed")
        }

    @Test
    fun `a reminder is refused when the notifications are off`() =
        runTest {
            val result =
                useCase(
                    fakeTaskSchedulingDeps(
                        reminderRepo = reminderRepo,
                        reminderScheduler = scheduler,
                        notifier = FakeNotifier(supported = false),
                        unitOfWork = unitOfWork,
                    ),
                ).invoke(draft(reminder = ReminderOffset.FIFTEEN_MIN))

            val error = assertIs<Either.Left<AppError>>(result).error
            assertEquals("task.reminder.notifications_off", error.code)
            assertTrue(repo.tasks.value.isEmpty(), "the refused save left no task behind")
        }

    @Test
    fun `a reminder is refused when the host cannot arm an alarm`() =
        runTest {
            val result =
                useCase(
                    fakeTaskSchedulingDeps(
                        reminderRepo = reminderRepo,
                        reminderScheduler = FakeReminderScheduler(isSupported = false),
                        notifier = notifier,
                        unitOfWork = unitOfWork,
                    ),
                ).invoke(draft(reminder = ReminderOffset.FIFTEEN_MIN))

            val error = assertIs<Either.Left<AppError>>(result).error
            assertEquals("task.reminder.unsupported", error.code)
        }

    @Test
    fun `a reminder that would fire in the past is refused`() =
        runTest {
            val result =
                useCase().invoke(
                    draft(
                        date = today.minus(1, DateTimeUnit.DAY),
                        reminder = ReminderOffset.FIFTEEN_MIN,
                    ),
                )

            val error = assertIs<Either.Left<AppError>>(result).error
            assertEquals("task.reminder.past_due", error.code)
            assertTrue(repo.tasks.value.isEmpty(), "the refused save left no task behind")
        }

    @Test
    fun `a failed write drops the alarm it had armed`() =
        runTest {
            // The row cannot be written, so the whole save fails — and the alarm
            // that was armed for it has to go: an alarm for a task that does not
            // exist fires into nothing.
            reminderRepo.upsertException = IllegalStateException("the row could not be written")

            val result = useCase().invoke(draft(reminder = ReminderOffset.FIFTEEN_MIN))

            assertIs<Either.Left<AppError>>(result)
            assertEquals(1, scheduler.scheduled.size, "the alarm was armed before the write")
            assertEquals(
                scheduler.scheduled.map { it.id },
                scheduler.cancelled,
                "and the failed write dropped it — half a reminder is not a reminder",
            )
        }
}
