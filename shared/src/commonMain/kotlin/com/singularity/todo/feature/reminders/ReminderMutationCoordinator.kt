package com.singularity.todo.feature.reminders

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One lock for every change to a reminder, whoever makes it.
 *
 * ## What is being serialized
 *
 * A reminder is two things at once: a row in the database and an alarm in the OS. A change
 * to one of them is a change to the pair, and the pair only means something while both
 * halves agree. So the unit of serialization is not "the row" and not "the alarm" — it is
 * *one reminder, changed by one owner, from one snapshot of the row*.
 *
 * Three owners change reminders, and they used to hold three different locks:
 *
 * - the task detail screen held a mutex of its own around its reminder writes;
 * - the Desktop scheduler held a mutex of its own around the `systemctl` calls;
 * - the calendar sync held neither.
 *
 * Locks that do not overlap do not serialize anything. Two confirmed interleavings followed.
 *
 * **The sync overwrote the user's change.** The sync read the reminder row, the user changed
 * the reminder in the task detail screen, and the sync went on to write its own row and arm
 * its own alarm over the user's. The user's choice was gone, and the row and the alarm could
 * describe different moments. The scheduler's mutex did not help: the repository write
 * happened outside it.
 *
 * **The reminder was moved twice.** The task write — which is what makes the new due moment
 * known — happened *outside* the lock. A reminder the user wrote after that point already
 * accounted for the new due moment, and the move then shifted that row by the same delta a
 * second time, landing the notification a whole delta away from the moment the user picked.
 *
 * The delivery had the same shape of problem: it acts on a row it did not write (it reads the
 * reminder that fired, shows it, and deletes it because a one-shot has been shown), and the
 * task detail screen edits the same row under the same id.
 *
 * ## What the lock guarantees, and where it stops
 *
 * The mutex below serializes the **coroutines of one process**. That is the whole
 * guarantee on Android, where the app owns the reminders and fires them itself.
 *
 * On the Desktop it is not enough, and the difference is not a detail. The
 * `fire-reminder` unit systemd runs for a one-shot is a **separate process** with its own
 * mutex, so the app's lock and the delivery's lock are two locks that do not overlap — and
 * the delivery would then read the row, let the app move the reminder, and show the
 * notification for the old moment. Re-reading the row before deleting it protects the
 * *data*; it cannot unshow a notification.
 *
 * So the coordinator takes a [CrossProcessReminderLock] as well, and holds it for the same
 * critical section: the check and the show, for the delivery; the whole change, for every
 * other owner. On a host with one process that lock is
 * [ProcessLocalReminderLock] — nothing. On the Desktop it is a lock file the operating
 * system releases if the holder dies.
 *
 * The two locks are always taken in this order: the mutex, then the cross-process lock.
 * No path takes them the other way round.
 *
 * ## The order
 *
 * **coordinator → scheduler.** A caller takes the coordinator first and only then calls
 * the scheduler. The scheduler's own mutex (the one that serializes `systemctl` calls)
 * is therefore always the inner one, and no path takes them in the other order — a
 * scheduler call that reached back for the coordinator would deadlock against a caller
 * that holds the coordinator and waits for the scheduler.
 *
 * ## It is not reentrant
 *
 * [Mutex] is not reentrant: a block that holds the lock and takes it again waits for
 * itself. An owner that needs two steps takes the lock once and does both inside it.
 */
class ReminderMutationCoordinator(
    /**
     * The lock that spans processes, for the hosts that have more than one.
     *
     * The default is the inert implementation: a host with one process has nothing to
     * span, and a unit test that does not care about processes should not have to know
     * about lock files.
     */
    private val crossProcessLock: CrossProcessReminderLock = ProcessLocalReminderLock,
) {
    private val mutex = Mutex()

    /**
     * Runs [block] with the lock held, and returns what it returns.
     *
     * The block is where the whole change happens: read the row, stop the old alarm,
     * arm the new one, write the row, and — if any of that failed — put back what was
     * there before. A compensation that ran *outside* the lock would race with the next
     * owner, which is the failure this class exists to prevent.
     *
     * The block is also where the notification is shown, for the delivery. That is the
     * point of the cross-process lock: a check of the row that is not held together with
     * the show is a check with a gap in it.
     */
    suspend fun <T> mutate(block: suspend () -> T): T =
        mutex.withLock {
            crossProcessLock.withLock { block() }
        }
}
