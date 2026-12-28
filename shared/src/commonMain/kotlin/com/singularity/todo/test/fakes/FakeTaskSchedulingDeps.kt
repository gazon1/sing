package com.singularity.todo.test.fakes

import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.TaskReminderCleanup
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskSchedulingDeps

/**
 * The bundle of owners a task's schedule is written through, built from fakes.
 *
 * The task detail and the task create write their reminders through this one
 * bundle, so a test that builds it here is testing the same wiring production
 * uses: the same repository, the same scheduler, and the same lock.
 *
 * The fakes are parameters rather than internals, because a test that asks
 * whether the alarm was armed has to keep a handle on the scheduler, and a test
 * that asks whether the row was written has to keep a handle on the repository.
 * Passing them in is how the test keeps both.
 */
fun fakeTaskSchedulingDeps(
    reminderRepo: ReminderRepository = FakeReminderRepository(),
    reminderScheduler: ReminderScheduler = FakeReminderScheduler(),
    notifier: Notifier = FakeNotifier(),
    unitOfWork: UnitOfWork = FakeUnitOfWork(),
    timeZoneProvider: TimeZoneProvider = TEST_TZ,
): TaskSchedulingDeps {
    // One coordinator for the bundle: the cleanup and the mutation lock are the
    // same lock, and a bundle that gave them two would let a reminder be changed
    // by one owner while the other changed it too.
    val coordinator = ReminderMutationCoordinator()
    return TaskSchedulingDeps(
        reminderRepo = reminderRepo,
        reminderScheduler = reminderScheduler,
        reminderMutationCoordinator = coordinator,
        reminderCleanup =
            TaskReminderCleanup(
                scheduler = reminderScheduler,
                reminderRepo = reminderRepo,
                unitOfWork = unitOfWork,
                coordinator = coordinator,
            ),
        timeZoneProvider = timeZoneProvider,
        notifier = notifier,
    )
}
