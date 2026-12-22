package com.singularity.todo.core.ui.components

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Which notification the host shows when the next event arrives.
 *
 * The host shows one notification at a time, so an event that is assigned over
 * the open one replaces what the user was reading. [Notification.None] is the
 * exception: it is not a notification but the absence of one — the screen shows
 * that event by other means.
 */
@Tag("fast")
class NotificationHostRoutingTest {
    @Test
    fun `an event with no notification of its own leaves the open one alone`() {
        val open = Notification.Text(title = "AI Result", text = "Buy milk")

        assertEquals(
            open,
            NotificationCenter.route(open, Notification.None),
            "the dialog the user is reading stays",
        )
    }

    @Test
    fun `an event with no notification of its own opens nothing`() {
        assertNull(
            NotificationCenter.route(null, Notification.None),
            "there was nothing on screen and there is nothing to show",
        )
    }

    @Test
    fun `a notification replaces the one on screen`() {
        val open = Notification.Text(title = "AI Result", text = "Buy milk")

        assertEquals(
            Notification.Error("storage is full"),
            NotificationCenter.route(open, Notification.Error("storage is full")),
            "the newer notification is the one the user reads",
        )
    }

    @Test
    fun `a dismiss closes what is on screen`() {
        val open = Notification.Text(title = "AI Result", text = "Buy milk")

        assertEquals(
            Notification.Dismiss,
            NotificationCenter.route(open, Notification.Dismiss),
            "a dismiss replaces what is on screen — the host reads it as 'nothing is on screen'",
        )
    }
}
