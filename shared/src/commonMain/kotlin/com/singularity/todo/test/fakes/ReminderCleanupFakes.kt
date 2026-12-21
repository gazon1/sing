package com.singularity.todo.test.fakes

import com.singularity.todo.core.database.UnitOfWork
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
 *
 * [unitOfWork] defaults to [FakeUnitOfWork], which carries the transaction *shape* (the
 * block runs, and after-commit work runs only when it returns normally) but not real
 * rollback. A test that asserts an actual database rollback binds a real
 * `RoomUnitOfWork` against a real database instead — see `TaskReminderCleanupAtomicityTest`.
 */
fun testReminderCleanup(
    scheduler: ReminderScheduler = FakeReminderScheduler(),
    reminderRepo: ReminderRepository = FakeReminderRepository(),
    coordinator: ReminderMutationCoordinator = ReminderMutationCoordinator(),
    unitOfWork: UnitOfWork = FakeUnitOfWork(),
): TaskReminderCleanup =
    TaskReminderCleanup(
        scheduler = scheduler,
        reminderRepo = reminderRepo,
        unitOfWork = unitOfWork,
        coordinator = coordinator,
    )
