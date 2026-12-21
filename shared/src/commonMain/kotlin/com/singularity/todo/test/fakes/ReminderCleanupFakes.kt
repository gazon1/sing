package com.singularity.todo.test.fakes

import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.TaskReminderCleanup
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository

/**
 * A [TaskReminderCleanup] over the fakes: the real policy, on fake storage.
 *
 * The policy is the part a test wants to be real — what may fail during a cleanup, and
 * what a failure means for the task — so the collaborator is the production one and only
 * the two halves it holds are fakes.
 *
 * The pieces are parameters so a test can hand in the same fakes it inspects: a test that
 * asserts that the reminder row is gone has to look at the repository the cleanup wrote
 * to.
 */
fun testReminderCleanup(
    scheduler: ReminderScheduler = FakeReminderScheduler(),
    reminderRepo: ReminderRepository = FakeReminderRepository(),
    coordinator: ReminderMutationCoordinator = ReminderMutationCoordinator(),
): TaskReminderCleanup =
    TaskReminderCleanup(
        scheduler = scheduler,
        reminderRepo = reminderRepo,
        coordinator = coordinator,
    )
