@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.tasks.presentation.components.detail

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.singularity.todo.core.text.OwnedText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * The detail editor's fields on the way out.
 *
 * The bridge pushes a field's text upstream asynchronously — the push is observed, so
 * it lands a beat after the keystroke. A user who types the last character of a title
 * and leaves the screen in the same frame would leave the draft without it, and the
 * screen's own write would store the text from before that keystroke.
 *
 * The editor owns the fields, so the editor asks for the push when it leaves the
 * composition, and the screen writes the draft after it — the editor is the child, and
 * the children are disposed before the parent. The ask has to happen there: the bridge
 * unbinds a handle when the field leaves, so a screen that asked in its own disposal
 * would be asking a handle that is already unbound, and the flush would do nothing.
 *
 * ## What the test pins
 *
 * Two things, both observable from the outside: the typed character reaches the
 * upstream, and it reaches it **before** the screen's write — the write is what says
 * the ordering was right, because the write carries what the upstream holds.
 *
 * ## What the test does not isolate
 *
 * The bridge's own observed push wins the race in this harness: the push is queued
 * when the keystroke lands, and the teardown is queued after it, so the value arrives
 * through the observed push and not through the flush. The test therefore pins the
 * contract (the character is not lost, and it arrives before the write) and not the
 * flush's own contribution to it — removing the flush does not turn this test red.
 * The flush's decision logic is pinned in TextFieldStateBridgeTest; what the
 * composition cannot show is the moment the value leaves the field.
 *
 * Tagged slow + slow:compose: a Compose harness mounts a real window and counts
 * as slow by the tag convention.
 */
@Tag("slow")
@Tag("slow:compose")
class TaskEditorContentFlushTest {
    @Test
    fun `the title typed before an immediate leave reaches the repository before the write`() =
        runIsolatedComposeTest {
            val draft = FakeDraft()
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    SingularityTheme {
                        DetailScreen(draft)
                    }
                }
            }

            // The title is text until it is tapped — the document-style rule.
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT).performTextInput("!")

            // The screen leaves in the same frame as the keystroke.
            visible = false
            waitForIdle()

            assertEquals(
                listOf("title:!", "write:!"),
                draft.events.filter { it.startsWith("title:") || it.startsWith("write:") },
                "the typed character must reach the upstream, and reach it before the write",
            )
        }

    @Test
    fun `the description typed before an immediate leave reaches the repository before the write`() =
        runIsolatedComposeTest {
            val draft = FakeDraft()
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    SingularityTheme {
                        DetailScreen(draft)
                    }
                }
            }

            // The description is text until it is tapped, like the title.
            awaitTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT).performClick()
            awaitTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT).performTextInput("!")

            visible = false
            waitForIdle()

            val descriptionPushes = draft.events.filter { it.startsWith("description:") }
            assertEquals(
                1,
                descriptionPushes.size,
                "the description is dispatched once, on the way out: " + draft.events,
            )
            assertEquals(
                "write:",
                draft.events.last(),
                "the write comes after the dispatch, and carries what the upstream holds",
            )
        }

    /**
     * The shape of the detail screen: the screen writes the draft when it leaves, and
     * the editor is a child of it.
     */
    @Composable
    private fun DetailScreen(draft: FakeDraft) {
        // The screen's own disposal: it writes what the draft holds. The editor is the
        // child, and the children are disposed first — so the fields have pushed their
        // text into the draft before this write reads it.
        DisposableEffect(Unit) {
            onDispose { draft.write() }
        }

        TaskEditorContent(
            model = TaskEditorModel(taskId = TaskId("t1")),
            titleSource = OwnedText("", 0),
            descriptionSource = OwnedText("", 0),
            onTitleChange = { text -> draft.onTitle(text) },
            onDescriptionChange = { html -> draft.onDescription(html) },
            callbacks = callbacks(),
            now = NOW,
            sheets = rememberOverlayState(),
        )
    }

    /** The callbacks the editor needs; the screen under test wires none of them. */
    private fun callbacks() =
        TaskEditorCallbacks(
            onBack = {},
            onCheckToggle = null,
            startDate = null,
            project = null,
            tags = null,
            recurrence = null,
            pin = null,
            dependencies = null,
            checklist = null,
            attachments = null,
            estimate = null,
            onTimeEntryAdd = null,
            onTimeEntrySave = null,
        )

    /**
     * The draft the screen writes when it leaves.
     *
     * The draft is what the fields push into, and the write is what the screen does
     * on the way out. Both are recorded in one list, in the order they happened: the
     * order is the part that says the fields pushed before the screen wrote.
     */
    private class FakeDraft {
        /** What happened, in the order it happened. */
        val events = mutableListOf<String>()

        /** The title the draft holds. */
        var title = ""

        /** The description the draft holds. */
        var description = ""

        fun onTitle(text: String) {
            title = text
            events += "title:$text"
        }

        fun onDescription(html: String) {
            description = html
            events += "description:$html"
        }

        /** The screen's write: it carries what the draft holds. */
        fun write() {
            events += "write:$title"
        }
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-03T12:00:00Z")
    }
}
