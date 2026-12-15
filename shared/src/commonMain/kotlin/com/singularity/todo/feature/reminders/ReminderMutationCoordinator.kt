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
 * Two owners that each hold their own lock do not serialize anything. The task-detail
 * slot locked its own mutex; the Desktop scheduler locked its own mutex around the
 * `systemctl` calls; the calendar sync locked neither. A reminder edited in the task
 * detail while the calendar sync moved the same reminder could therefore interleave:
 * the sync read the old row, stopped its alarm, the slot wrote the user's new row and
 * armed its alarm, and the sync — still holding its old snapshot — armed its own alarm
 * and wrote its own row over the user's. The user's choice was gone, and the row and
 * the alarm could describe different moments.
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
 *
 * ## It is process-local
 *
 * The lock lives in this process. Two processes — the Android app and a Desktop
 * `fire-reminder` unit, say — do not share it, and cannot: a lock is not a thing that
 * crosses a process boundary. What crosses is the state the lock protects, so the
 * operations that run in another process have to be safe on their own (they are: they
 * re-read the row before they act on it).
 */
class ReminderMutationCoordinator {
    private val mutex = Mutex()

    /**
     * Runs [block] with the lock held, and returns what it returns.
     *
     * The block is where the whole change happens: read the row, stop the old alarm,
     * arm the new one, write the row, and — if any of that failed — put back what was
     * there before. A compensation that ran *outside* the lock would race with the next
     * owner, which is the failure this class exists to prevent.
     */
    suspend fun <T> mutate(block: suspend () -> T): T = mutex.withLock { block() }
}
