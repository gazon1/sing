package com.singularity.todo.core.notifications

/**
 * Posts a user-visible notification.
 *
 * ## Why this port is new rather than resurrected
 *
 * The deleted `NotificationPort` is not coming back, and the reason is specific enough
 * that reusing its name would invite the same mistake. Its JVM half shelled out to the
 * `at(1)` daemon: `cancelAll()` ran `atq`/`atrm` across **every** `at` job on the host,
 * including jobs the user had queued outside this app, and `scheduleAt()` fell back to
 * firing immediately whenever `at` exited non-zero — so an 18:00 reminder fired at once
 * on any host without `atd`. See
 * `docs/decisions/2026-10-06-notification-port-deleted-because-it-cancelled-other-peoples-jobs.md`.
 *
 * The shape here is deliberately different: this port **only displays something**. It
 * never schedules, never cancels, and never enumerates system-wide jobs. Scheduling
 * belongs to `ReminderScheduler`; showing a message belongs here. A port that can only
 * show a notification has no way to reach outside the app's own namespace, which is the
 * property whose absence caused the original deletion.
 *
 * ## Why `isSupported`
 *
 * `notify-send` is not present on a headless host, and a desktop session without a
 * notification daemon will silently drop what it is given. A caller is expected to check
 * this the same way it checks `ReminderScheduler.isSupported`, and for the same reason:
 * a notification that never appears is worse than one the user was told to expect.
 */
interface Notifier {
    /**
     * Whether this platform can *attempt* to show a notification to the user.
     *
     * A runtime probe rather than a constant, because the answer depends on the host:
     * a machine with no `notify-send`, or one with no session bus, cannot show one.
     *
     * ## What the flag promises, and what it does not
     *
     * The flag answers "can a notification be attempted here at all", not "will a
     * notification appear". No platform can promise the second before the attempt: the
     * daemon may be absent, the channel may be muted, the user may have dismissed it.
     * A platform that could promise it would have to send a notification to find out, and
     * that notification would be a side effect on the user's screen.
     *
     * So the contract is **best effort and observable**: a caller reads this flag before
     * it persists anything, and the attempt itself reports the outcome. A failed delivery
     * is a failure — not a silent success — and the caller keeps the row it wrote, so a
     * reminder that could not be shown is not silently forgotten.
     */
    val isSupported: Boolean

    /**
     * Show [title] and [body] to the user.
     *
     * [tag] identifies the notification, so a platform that can address a notification
     * replaces an earlier one with the same tag rather than stacking a second copy. That
     * is a platform **capability**, not a promise of this port: Android derives a
     * notification id from the tag and can replace it, while the Desktop frontend
     * (`notify-send`) can only replace by a numeric id the notification daemon issued —
     * an id it hands out, not one this app can make up. A platform that cannot express the
     * tag shows a plain notification instead of failing the delivery.
     *
     * [viewId] is an opaque deep-link target the notification carries, or null. It is part
     * of the port rather than an Android extra because **both** production callers have it
     * and Android's `post` already took it: `AlarmReceiver.handleReminderFire`, and the
     * `ReminderDelivery`, which a `systemd --user` unit invokes on Desktop. A port without it
     * would have made the Desktop implementation drop the tap-through on the floor.
     */
    fun post(
        tag: String,
        title: String,
        body: String,
        viewId: String? = null,
    )
}
