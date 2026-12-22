package com.singularity.todo.core.ui.components

/**
 * The routing table for notifications: what is on screen, and how it is shown.
 *
 * ## What this owns
 *
 * Two questions the host used to answer with `when` blocks of its own:
 *
 * 1. **What is on screen after an event?** — an event replaces the notification
 *    on screen, except when the event carries no notification of its own.
 * 2. **How is a notification shown?** — a dialog, an error dialog, a toast, an
 *    undo offer, a navigation, or nothing at all.
 *
 * ## Why the answers live here and not in the host
 *
 * The host is a `@Composable`: it can only be exercised by mounting it in a
 * window. But the rule that decides what the user is allowed to keep reading —
 * *an event with no notification of its own must not close the dialog the user
 * is reading* — is a rule about routing, not about pixels. It belongs to a
 * place a plain JVM test can reach, so that the rule is pinned by a test that
 * needs no window and no device.
 *
 * The same is true of the presentation table. A notification that nobody
 * decided how to show is a notification that renders nothing — the app runs,
 * the build is green, and the user is told nothing at all. Here that mistake is
 * a compile error instead: [presentationOf] switches over every variant of
 * [Notification], so a new variant that nobody gave a presentation to does not
 * compile until somebody says what it looks like.
 *
 * ## The routing is total
 *
 * Every notification has exactly one presentation, and the compiler holds that
 * claim. There is no variant that reaches the screen as silence.
 */
object NotificationCenter {
    /**
     * How a notification reaches the user.
     *
     * The variants are what the host draws; the values are what the routing
     * table produces. A notification maps to exactly one of them.
     */
    sealed interface Presentation {
        /** A dialog with a title and a body — the "AI Result" shape. */
        data class Dialog(val title: String, val text: String) : Presentation

        /** A dialog that says what went wrong. */
        data class ErrorDialog(val message: String) : Presentation

        /** A notice that appears and goes away on its own. */
        data class Toast(val message: String) : Presentation

        /** A notice that offers to reverse what just happened. */
        data class UndoOffer(
            val title: String,
            val actionLabel: String,
            val onAction: () -> Unit,
            val onDeclined: () -> Unit,
        ) : Presentation

        /** The screen asked to be left. */
        data object NavigateBack : Presentation

        /** The screen asked for what is on screen to go away. */
        data object Dismiss : Presentation

        /** Nothing is shown — the event was shown by other means. */
        data object Nothing : Presentation
    }

    /**
     * How [notification] reaches the user.
     *
     * Total by construction: the `when` has a branch for every variant of
     * [Notification], so a variant added without a branch is a compile error.
     */
    fun presentationOf(notification: Notification): Presentation =
        when (notification) {
            is Notification.Text -> {
                Presentation.Dialog(notification.title, notification.text)
            }

            is Notification.Error -> {
                Presentation.ErrorDialog(notification.message)
            }

            is Notification.Toast -> {
                Presentation.Toast(notification.message)
            }

            is Notification.Undo -> {
                Presentation.UndoOffer(
                    title = notification.title,
                    actionLabel = notification.actionLabel,
                    onAction = notification.onAction,
                    onDeclined = notification.onDeclined,
                )
            }

            Notification.NavigateBack -> {
                Presentation.NavigateBack
            }

            Notification.Dismiss -> {
                Presentation.Dismiss
            }

            Notification.None -> {
                Presentation.Nothing
            }
        }

    /**
     * The notification on screen after [next] arrives.
     *
     * [Notification.None] is not a notification: it is what a screen returns for
     * an event it shows by other means (a pulse, an animation, a snackbar of
     * its own). Such an event must leave the notification that is on screen
     * alone — otherwise the next event of any kind closes a dialog the user is
     * still reading.
     *
     * Everything else replaces what is on screen: the host shows one
     * notification at a time, and [Notification.Dismiss] is how a screen asks for
     * the one on screen to go away.
     */
    fun route(
        current: Notification?,
        next: Notification,
    ): Notification? = if (next == Notification.None) current else next
}
