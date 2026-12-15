package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.ui.graphics.Color
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The swipe background names the action the gesture performs.
 *
 * ## The defect this pins
 *
 * The background painted the archive colour for every swipe to the right, while
 * the gesture to the right *pinned* the note — so the colour named an action
 * that did not happen. An archived note, whose swipe to the right does nothing
 * at all, got the same archive colour and no icon: a colour that announced an
 * action the gesture would not perform.
 *
 * The colour and the icon are read from the same table the handler reads, so a
 * test that asks "what does this direction do" and a test that asks "what does
 * the background show" cannot drift apart: they are the same answer, written
 * down twice.
 */
@Tag("fast")
class NoteSwipeActionTest {
    @Test
    fun `a swipe to the right pins a note that is not archived`() {
        assertEquals(
            NoteSwipeAction.Pin,
            noteSwipeAction(SwipeToDismissBoxValue.StartToEnd, isArchived = false),
        )
    }

    @Test
    fun `a swipe to the right does nothing to an archived note`() {
        assertEquals(
            NoteSwipeAction.None,
            noteSwipeAction(SwipeToDismissBoxValue.StartToEnd, isArchived = true),
        )
    }

    @Test
    fun `a swipe to the left deletes a note that is not archived`() {
        assertEquals(
            NoteSwipeAction.Delete,
            noteSwipeAction(SwipeToDismissBoxValue.EndToStart, isArchived = false),
        )
    }

    @Test
    fun `a swipe to the left unarchives an archived note`() {
        assertEquals(
            NoteSwipeAction.Unarchive,
            noteSwipeAction(SwipeToDismissBoxValue.EndToStart, isArchived = true),
        )
    }

    @Test
    fun `a direction that performs no action shows no colour and no icon`() {
        val look = noteSwipeLook(NoteSwipeAction.None)

        assertEquals(Color.Transparent, look.color, "a direction that does nothing paints nothing")
        assertNull(look.icon, "a direction that does nothing shows no icon")
    }

    @Test
    fun `every action that is performed is shown with its own colour and icon`() {
        val looks =
            listOf(NoteSwipeAction.Pin, NoteSwipeAction.Unarchive, NoteSwipeAction.Delete)
                .associateWith { noteSwipeLook(it) }

        assertEquals(
            looks.size,
            looks.values
                .map { it.color }
                .toSet()
                .size,
            "two actions wear the same colour: $looks",
        )
        assertEquals(
            looks.size,
            looks.values
                .map { it.icon }
                .toSet()
                .size,
            "two actions wear the same icon: $looks",
        )
        looks.values.forEach { look ->
            assertNotNull(look.icon, "an action that is performed shows its icon")
            assertTrue(look.color != Color.Transparent, "an action that is performed wears a colour")
        }

        // The icon names the action, so a swipe that pins a note cannot wear
        // the icon of a deletion.
        assertTrue(
            noteSwipeLook(NoteSwipeAction.Pin).icon?.name?.endsWith("PushPin") == true,
            "the pin action wears the pin's icon",
        )
        assertTrue(
            noteSwipeLook(NoteSwipeAction.Unarchive)
                .icon
                ?.name
                ?.lowercase()
                ?.contains("renew") == true,
            "the unarchive action wears the restore's icon",
        )
        assertTrue(
            noteSwipeLook(NoteSwipeAction.Delete).icon?.name?.endsWith("Delete") == true,
            "the delete action wears the delete's icon",
        )
    }

    @Test
    fun `each action maps to its exact colour and icon`() {
        assertEquals(com.singularity.todo.core.ui.theme.NoteSwipeColors.Pin, noteSwipeLook(NoteSwipeAction.Pin).color)
        assertTrue(noteSwipeLook(NoteSwipeAction.Pin).icon?.name?.endsWith("PushPin") == true)

        assertEquals(
            com.singularity.todo.core.ui.theme.NoteSwipeColors.UnArchive,
            noteSwipeLook(NoteSwipeAction.Unarchive).color,
        )
        assertTrue(noteSwipeLook(NoteSwipeAction.Unarchive).icon?.name?.endsWith("Autorenew") == true)

        assertEquals(
            com.singularity.todo.core.ui.theme.NoteSwipeColors.Delete,
            noteSwipeLook(NoteSwipeAction.Delete).color,
        )
        assertTrue(noteSwipeLook(NoteSwipeAction.Delete).icon?.name?.endsWith("Delete") == true)

        val none = noteSwipeLook(NoteSwipeAction.None)
        assertEquals(Color.Transparent, none.color, "None must not paint a colour")
        assertNull(none.icon, "None must not show an icon")
    }

    @Test
    fun `every direction and archived state has one action, and the background shows that one`() {
        // The table the handler and the background share, written down here so a
        // change to either of them has to be a deliberate change to this list.
        val expected =
            mapOf(
                (SwipeToDismissBoxValue.StartToEnd to false) to NoteSwipeAction.Pin,
                (SwipeToDismissBoxValue.StartToEnd to true) to NoteSwipeAction.None,
                (SwipeToDismissBoxValue.EndToStart to false) to NoteSwipeAction.Delete,
                (SwipeToDismissBoxValue.EndToStart to true) to NoteSwipeAction.Unarchive,
            )

        expected.forEach { (key, action) ->
            val (direction, isArchived) = key

            assertEquals(
                action,
                noteSwipeAction(direction, isArchived),
                "the action of $direction on an archived=$isArchived note",
            )

            // The action the gesture runs, read from the handler itself: the
            // callback that fires is the one the action names.
            val performed = mutableListOf<NoteSwipeAction>()
            performNoteSwipe(
                action = noteSwipeAction(direction, isArchived),
                onTogglePin = { performed += NoteSwipeAction.Pin },
                onUnarchive = { performed += NoteSwipeAction.Unarchive },
                onDelete = { performed += NoteSwipeAction.Delete },
            )
            assertEquals(
                if (action == NoteSwipeAction.None) emptyList<NoteSwipeAction>() else listOf(action),
                performed.toList(),
                "the gesture of $direction runs another action than the background names",
            )

            // The background is the action's own look: the same colour and the
            // same icon, never a colour of another action.
            val look = noteSwipeLook(noteSwipeAction(direction, isArchived))
            if (action == NoteSwipeAction.None) {
                assertNull(look.icon, "a direction that runs nothing shows no icon")
                assertEquals(Color.Transparent, look.color, "a direction that runs nothing paints nothing")
            } else {
                assertNotNull(look.icon, "a direction that runs an action shows its icon")
                assertTrue(look.color != Color.Transparent, "a direction that runs an action wears a colour")
            }
        }
    }
}
