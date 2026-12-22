package com.singularity.todo.core.ui.components

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The routing table: every notification has exactly one presentation, and the
 * event that carries no notification of its own leaves the open one alone.
 *
 * The property is pinned here rather than per call site, because it is a
 * property of the *host* and not of any screen that happens to use it: a
 * variant of [Notification] that nobody decided how to show is a notification
 * that renders nothing, and the next person to add one would not find out
 * until a user did.
 */
@Tag("fast")
class NotificationCenterTest {
    @Test
    fun `a text is shown as a dialog`() {
        val presentation =
            NotificationCenter.presentationOf(Notification.Text(title = "AI Result", text = "Buy milk"))

        assertEquals(
            NotificationCenter.Presentation.Dialog(title = "AI Result", text = "Buy milk"),
            presentation,
        )
    }

    @Test
    fun `an error is shown as an error dialog`() {
        val presentation = NotificationCenter.presentationOf(Notification.Error("storage is full"))

        assertEquals(
            NotificationCenter.Presentation.ErrorDialog("storage is full"),
            presentation,
        )
    }

    @Test
    fun `a notice is shown as a toast`() {
        val presentation = NotificationCenter.presentationOf(Notification.Toast("refreshed"))

        assertEquals(NotificationCenter.Presentation.Toast("refreshed"), presentation)
    }

    @Test
    fun `an undo offer keeps the callbacks it was given`() {
        var undone = false
        var declined = false
        val presentation =
            NotificationCenter.presentationOf(
                Notification.Undo(
                    title = "Task deleted",
                    onAction = { undone = true },
                    onDeclined = { declined = true },
                ),
            )

        val offer = assertIs<NotificationCenter.Presentation.UndoOffer>(presentation)
        offer.onAction()
        offer.onDeclined()

        assertTrue(undone, "the action the offer was made with is the one that runs")
        assertTrue(declined, "the decline is told apart from the action")
    }

    @Test
    fun `a navigation and a dismiss are shown as themselves`() {
        assertEquals(
            NotificationCenter.Presentation.NavigateBack,
            NotificationCenter.presentationOf(Notification.NavigateBack),
        )
        assertEquals(
            NotificationCenter.Presentation.Dismiss,
            NotificationCenter.presentationOf(Notification.Dismiss),
        )
    }

    @Test
    fun `an event with no notification of its own shows nothing`() {
        assertEquals(
            NotificationCenter.Presentation.Nothing,
            NotificationCenter.presentationOf(Notification.None),
        )
    }

    @Test
    fun `the notification on screen survives an event with no notification of its own`() {
        val open = Notification.Text(title = "AI Result", text = "Buy milk")

        assertSame(
            open,
            NotificationCenter.route(open, Notification.None),
            "the dialog the user is reading stays",
        )
    }

    @Test
    fun `a notification replaces the one on screen`() {
        val open = Notification.Text(title = "AI Result", text = "Buy milk")

        assertEquals(
            Notification.Error("storage is full"),
            NotificationCenter.route(open, Notification.Error("storage is full")),
        )
    }
}
