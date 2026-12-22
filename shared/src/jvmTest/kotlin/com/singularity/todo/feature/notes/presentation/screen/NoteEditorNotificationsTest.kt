package com.singularity.todo.feature.notes.presentation.screen

import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The note editor's events, as the notifications the editor shows.
 *
 * The editor's notification host holds one notification at a time, so what an
 * event maps to is what the user sees — and an event that maps to
 * [Notification.None] must not take the notification that is on screen away
 * (the host's rule is pinned by NotificationHostRoutingTest).
 */
@Tag("fast")
class NoteEditorNotificationsTest {
    @Test
    fun `the AI result is shown as a dialog`() {
        val notification = NotesUiEvent.AiResult("Buy milk").toNotification()

        val text = assertIs<Notification.Text>(notification)
        assertEquals("AI Result", text.title)
        assertEquals("Buy milk", text.text)
    }

    @Test
    fun `a failure is shown as an error`() {
        assertEquals(
            Notification.Error("storage is full"),
            NotesUiEvent.SaveFailed("storage is full").toNotification(),
        )
        assertEquals(
            Notification.Error("the note is gone"),
            NotesUiEvent.CloseFailed("the note is gone").toNotification(),
        )
        assertEquals(
            Notification.Error("the write failed"),
            NotesUiEvent.Error("the write failed").toNotification(),
        )
    }

    @Test
    fun `the events with no notification of their own map to None`() {
        assertEquals(
            Notification.None,
            NotesUiEvent.NavigateToEditor(NoteId.fromString("n1")).toNotification(),
        )
        assertEquals(Notification.None, NotesUiEvent.SavedPulse.toNotification())
        assertEquals(
            Notification.None,
            NotesUiEvent.UndoDelete(NoteId.fromString("n1"), "A note").toNotification(),
        )
    }

    @Test
    fun `the write that succeeded asks the editor to leave`() {
        assertEquals(Notification.NavigateBack, NotesUiEvent.NavigateBack.toNotification())
    }
}
