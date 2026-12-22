package com.singularity.todo.core.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Generic one-shot notification overlay.
 *
 * Collects events from [events] flow, maps each through [mapper] to a [Notification],
 * and renders the appropriate transient UI (dialog or navigation).
 *
 * Replaces the manual `var dialogText by remember { mutableStateOf<String?>(null) }`
 * + `CollectEvents { ... when (event) { ... } }` + `ResultDialog` boilerplate
 * that was copy-pasted across 8 screens.
 *
 * @param events     The feature-specific event flow (e.g. `Flow<TaskDetailUiEvent>`).
 * @param mapper     Pure function that translates a feature event into a [Notification].
 *                   Keeping it as a lambda lets each screen keep its formatting logic
 *                   without leaking domain types into this widget.
 * @param onNavigateBack Called when [Notification.NavigateBack] is mapped.
 * @param modifier   Standard Compose modifier.
 *
 * ## Why the undo toast is a Popup
 *
 * The snackbar used to be an in-window sibling of the screen content, which
 * put it behind two other layers at once: the content's opaque background
 * (the host was composed before it) and the shell-level FAB (drawn after the
 * whole entry). The toast was laid out and timed correctly but never visible
 * — and its action label sat under the FAB even when it was. Rendering the
 * snackbar in its own [Popup] — its own semantics root, drawn above the app's
 * window — anchored to the host's bounds, puts it above both. Dialog
 * notifications were already separate windows.
 */
@Composable
fun <T> NotificationHost(
    events: Flow<T>,
    mapper: (T) -> Notification,
    onNavigateBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    // The mapping happens in the flow, not in a second collector: the events
    // live in a channel and a channel has one consumer. Collecting the raw
    // stream here and mapping the other events somewhere else would split the
    // events between the two collectors, and each collector would take only
    // the ones it recognises.
    NotificationHost(
        events = events.map(mapper),
        onNavigateBack = onNavigateBack,
        modifier = modifier,
    )
}

/**
 * Renders notifications the caller has already mapped.
 *
 * For a screen that has to react to the same events in two places — a toast
 * here, a snackbar there — and therefore has to collect the events itself.
 * The caller owns the single collection and hands the mapped notifications
 * over; this host consumes them.
 */
@Composable
fun NotificationHost(
    events: Flow<Notification>,
    onNavigateBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var notification by remember { mutableStateOf<Notification?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    CollectEvents(events) { event ->
        // [Notification.None] means "this event has no notification of its own" —
        // it is not a request to take the one on screen away.
        //
        // The host holds a single notification, so an event that is assigned over
        // it replaces what the user was reading. A screen that maps some of its
        // events to None (the note editor maps its autosave pulse to None) would
        // then close the open dialog on the next event of any kind: the AI result
        // and the failure the user was reading would vanish before they had read
        // them. Only [Notification.Dismiss] closes what is on screen.
        notification = NotificationCenter.route(notification, event)
    }

    // The notices the host shows in its snackbar. The undo offer lives there
    // because it is the one notification that asks the user for an answer.
    NotificationSnackbar(notification, snackbarHostState) { notification = null }

    // The undo toast lives in its own window: composed as an in-window sibling it
    // lost the z-order fight twice — the content's opaque background is drawn after
    // it, and the shell FAB is drawn around the whole entry. It was laid out and
    // timed correctly but never visible, so a flow could assert on a node that
    // existed in the semantics tree while being painted under two opaque layers.
    //
    // A Popup has its own semantics root, so the app-root testTagsAsResourceId does
    // not reach inside it — the tagged host re-asserts the mapping, and without it
    // the action button is unaddressable by UI automation. That is also why the
    // action is selected by id rather than by its label: this project's device runs
    // in Russian, and `text: "Undo"` can never match.
    Box(modifier = modifier.fillMaxSize()) {
        Popup(
            popupPositionProvider = BottomCenterAnchorPositionProvider(),
            properties = PopupProperties(focusable = false),
        ) {
            // The popup is drawn above the app's window, so the toast covers the
            // shell's button instead of the other way round — the button is
            // hidden and untappable while the toast is up, which is the same
            // defect as the one the agenda's own host had (#2752). The host
            // therefore keeps the clearance the shell publishes, and the toast
            // sits above the button.
            //
            // On a route without a button the shell publishes `0.dp`, so the
            // toast stays where it was: the clearance follows the button, not
            // the host.
            TaggedSnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.mapTestTagsAsResourceIds(),
            )
        }
    }

    NotificationDialogs(
        notification = notification,
        onNavigateBack = onNavigateBack,
        onDismiss = { notification = null },
    )
}

/**
 * The notices the host shows in its snackbar: the plain notice and the undo
 * offer.
 *
 * `showSnackbar` suspends until the toast is dismissed, so the effect both
 * presents the notice and keeps the next one from stacking behind it. Taking
 * the result here — rather than from a button callback — means a swipe-away
 * dismissal cannot fire the action by accident.
 *
 * The queue is cleared only AFTER the snackbar finishes: the effect is keyed
 * on the notification, so nulling it up front would change the key and cancel
 * `showSnackbar` on the very next frame — the toast never reaches the screen
 * (regression covered by Maestro tasks/06-delete-undo).
 *
 * The two endings are told apart: the action was taken, or the offer was
 * declined. A screen that has to leave waits for the second one — the toast
 * lives in this composition, so a navigation before the offer ends would take
 * the way back with it.
 */
@Composable
private fun NotificationSnackbar(
    notification: Notification?,
    snackbarHostState: SnackbarHostState,
    onShown: () -> Unit,
) {
    LaunchedEffect(notification) {
        when (val presentation = notification?.let(NotificationCenter::presentationOf)) {
            // A plain notice: no action, no answer expected. It shows in the
            // same snackbar host as the undo toast — one host, one queue, so a
            // notice cannot appear on top of an offer that is still running.
            is NotificationCenter.Presentation.Toast -> {
                snackbarHostState.showSnackbar(
                    message = presentation.message,
                    duration = SnackbarDuration.Short,
                )
                onShown()
            }

            is NotificationCenter.Presentation.UndoOffer -> {
                // The undo offer is an answer the user has to give, not a notice
                // they only read. Material 3's own guidance is the rule here: a
                // snackbar that carries an action lives longer than one that does
                // not (`Short` is four seconds, `Long` is ten).
                //
                // Four seconds is also what made the undo unreachable in practice:
                // on a busy device the tap that presses "Undo" needs seconds to
                // land, and the offer was gone before the tap arrived — the tap
                // then hit whatever the snackbar had been covering. Ten seconds
                // is the difference between an offer and a race.
                val result =
                    snackbarHostState.showSnackbar(
                        message = presentation.title,
                        actionLabel = presentation.actionLabel,
                        duration = SnackbarDuration.Long,
                    )
                if (result == SnackbarResult.ActionPerformed) presentation.onAction() else presentation.onDeclined()
                onShown()
            }

            // The dialogs are presented by `NotificationDialogs` — that is where
            // the host's state lives. These branches exist only to keep the
            // switch exhaustive: a presentation nobody gives a branch to is a
            // notification that reaches the screen as silence.
            is NotificationCenter.Presentation.Dialog -> {
                Unit
            }

            is NotificationCenter.Presentation.ErrorDialog -> {
                Unit
            }

            NotificationCenter.Presentation.NavigateBack -> {
                Unit
            }

            NotificationCenter.Presentation.Dismiss -> {
                Unit
            }

            NotificationCenter.Presentation.Nothing -> {
                Unit
            }

            null -> {
                Unit
            }
        }
    }
}

/**
 * The dialogs the host draws: the ones that ask the user to read something, and
 * the two that ask for the screen to go away.
 *
 * They are drawn here rather than in the host so that the host keeps to the two
 * things only it can do — holding the notification and feeding the snackbar
 * queue. The switch is exhaustive over [NotificationCenter.Presentation], so a
 * notification nobody gave a rendering to is a compile error and not a silence.
 */
@Composable
private fun NotificationDialogs(
    notification: Notification?,
    onNavigateBack: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    when (val presentation = notification?.let(NotificationCenter::presentationOf)) {
        is NotificationCenter.Presentation.Dialog -> {
            ResultDialog(
                title = presentation.title,
                text = presentation.text,
                onDismiss = onDismiss,
            )
        }

        is NotificationCenter.Presentation.ErrorDialog -> {
            ErrorResultDialog(
                text = presentation.message,
                onDismiss = onDismiss,
            )
        }

        // The undo toast is presented by the LaunchedEffect above — that is where the
        // host state lives. This branch exists only to keep `when` exhaustive.
        is NotificationCenter.Presentation.UndoOffer -> {
            Unit
        }

        // The plain notice is presented by the same effect and the same host
        // state, for the same reason.
        is NotificationCenter.Presentation.Toast -> {
            Unit
        }

        NotificationCenter.Presentation.NavigateBack -> {
            onDismiss()
            onNavigateBack?.invoke()
        }

        NotificationCenter.Presentation.Dismiss -> {
            onDismiss()
        }

        NotificationCenter.Presentation.Nothing -> { /* handled via other UI (e.g. animation) */ }

        null -> { /* nothing to show */ }
    }
}

/**
 * Positions the popup bottom-center of its anchor (the host's full-screen
 * Box) — the same place the in-window snackbar used to sit, above the shell
 * bottom bar but inside the nav-entry area.
 */
private class BottomCenterAnchorPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset =
        IntOffset(
            x = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2,
            y = anchorBounds.bottom - popupContentSize.height,
        )
}

// ===== Preview =====
// NotificationHost itself requires a Flow<T> and CollectEvents, so we preview
// the individual dialog outcomes that it can produce via ResultDialog.

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun NotificationHostTextDialogPreview() =
    PreviewThemed(darkTheme = false) {
        ResultDialog(
            title = "Task saved",
            text = "Your changes have been saved successfully.",
            onDismiss = {},
        )
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun NotificationHostErrorDialogDarkPreview() =
    PreviewThemed(darkTheme = true) {
        ErrorResultDialog(
            text = "Failed to save task. Please try again.",
            onDismiss = {},
        )
    }
