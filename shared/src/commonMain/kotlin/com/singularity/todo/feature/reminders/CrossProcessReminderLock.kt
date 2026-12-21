package com.singularity.todo.feature.reminders

/**
 * A lock that spans the **processes** that share one set of reminders.
 *
 * ## Why the in-process mutex is not enough
 *
 * [ReminderMutationCoordinator] is a `Mutex`: it serializes the coroutines of one
 * process, and nothing else. On Android that is the whole story — the app owns the
 * reminders, and the alarm fires in the app's own process.
 *
 * On the Desktop there is a second process. The `fire-reminder` unit that systemd runs
 * for a one-shot reminder is a separate JVM with its own `Mutex`, its own Koin graph and
 * its own copy of nothing: the rows are in the shared database, and the alarm is in
 * systemd. Two owners with two mutexes do not serialize anything — they only fail to.
 *
 * The interleaving that follows is not subtle:
 *
 * 1. the delivery process reads the row and sees the fire moment it was armed for;
 * 2. the app process moves the reminder and writes the new fire moment;
 * 3. the delivery process shows the notification — for the old moment, after the user
 *    moved it — and then re-reads the row, finds it changed, and does not delete it.
 *
 * Step 3's re-read protects the *data*. It cannot take the notification back: it is
 * already on the user's screen by then. Re-reading a row is not a lock.
 *
 * ## What the lock has to cover
 *
 * The whole act: **check the row and show the notification**, for the delivery, and the
 * whole act of **changing a reminder**, for every owner. Otherwise the check and the
 * show are two steps with a gap in them, and the gap is exactly where the race lives.
 *
 * Every owner goes through [ReminderMutationCoordinator], and the coordinator takes this
 * lock, so the protocol cannot be forgotten by a path that forgot it: there is one place
 * that takes it.
 *
 * ## Hosts that need one
 *
 * A host where one process owns the reminders does not need this: [ProcessLocalReminderLock]
 * is the implementation there, and it does nothing. The Desktop is the host that needs
 * one, and it implements it with a lock file the operating system releases when the
 * holder dies.
 */
interface CrossProcessReminderLock {
    /**
     * Runs [block] with the lock held, and returns what it returns.
     *
     * The lock is held for the whole of [block] — including the notification being shown,
     * which is the point: a check that is not held together with the show is a check with
     * a gap in it.
     */
    suspend fun <T> withLock(block: suspend () -> T): T
}

/**
 * The implementation for hosts where one process owns the reminders.
 *
 * Android: the app process owns the reminders and fires them itself, so the in-process
 * mutex of [ReminderMutationCoordinator] is the whole guarantee and this lock has nothing
 * to add. It is deliberately inert rather than absent: the coordinator asks for the lock
 * on every host, and a host that had to answer whether it has one would be a second
 * thing to keep in sync.
 */
object ProcessLocalReminderLock : CrossProcessReminderLock {
    override suspend fun <T> withLock(block: suspend () -> T): T = block()
}
