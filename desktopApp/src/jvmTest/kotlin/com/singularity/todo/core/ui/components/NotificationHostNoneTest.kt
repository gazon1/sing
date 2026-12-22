@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.core.ui.components

import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.countNodesWithTagInAnyRoot
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * An event with no notification of its own does not close the open dialog.
 *
 * The host holds one notification at a time, so an event assigned over it
 * replaces what the user was reading. The note editor maps its autosave pulse to
 * [Notification.None] — the pulse shows itself — and the pulse arrives on a
 * timer of its own: a dialog the user was reading (an AI result, a failure) was
 * closed by the next autosave, before it had been read.
 */
@Tag("fast")
class NotificationHostNoneTest {
    @Test
    fun `the open dialog survives an event with no notification of its own`() =
        runIsolatedComposeTest {
            val events = MutableSharedFlow<Notification>(extraBufferCapacity = 8)
            setContent {
                NotificationHost(events = events)
            }
            waitForIdle()

            events.emit(Notification.Text(title = "AI Result", text = "Buy milk"))
            waitForIdle()
            assertTrue(
                countNodesWithTagInAnyRoot(TestTags.RESULT_DIALOG) > 0,
                "the dialog showed",
            )

            events.emit(Notification.None)
            waitForIdle()

            assertTrue(
                countNodesWithTagInAnyRoot(TestTags.RESULT_DIALOG) > 0,
                "the dialog the user was reading is still there",
            )
        }
}
