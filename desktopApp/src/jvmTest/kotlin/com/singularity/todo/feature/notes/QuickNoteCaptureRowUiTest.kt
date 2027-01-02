package com.singularity.todo.feature.notes

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.notes.components.QuickNoteCaptureRow
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import com.singularity.todo.test.helpers.submitTag
import com.singularity.todo.test.helpers.typeIntoTag
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The quick capture of a note, on a surface that is not the notes list.
 *
 * The capture is what the task lists, the project list and the tag list share:
 * one line where a note's title is written, and the note that comes out of it.
 * These tests hold what the capture owes the person who used it — a note that
 * exists, a note that belongs to nothing in particular, and a failure that is
 * said out loud instead of swallowed.
 */
@Tag("fast")
@OptIn(ExperimentalTestApi::class)
class QuickNoteCaptureRowUiTest {
    @Test
    fun `the capture writes a plain note and says which one it wrote`() =
        runIsolatedComposeTest {
            val notes = FakeNotesRepository()
            var created: NoteId? = null

            setContent {
                QuickNoteCaptureRow(
                    notes = notes,
                    onCreated = { created = it },
                )
            }

            typeIntoTag(TestTags.QUICK_NOTE_CAPTURE_INPUT, "buy milk")
            submitTag(TestTags.QUICK_NOTE_CAPTURE_INPUT)

            awaitTag(TestTags.QUICK_NOTE_CAPTURE_INPUT)
            val id = created
            assertTrue(id != null, "the capture must hand back the note it wrote")
            val note = notes.notes[id.value]
            assertTrue(note != null, "the note must be in the repository")
            assertEquals("buy milk", note.title)
            assertNull(note.taskId, "a note captured from a list belongs to no task")
            assertNull(note.projectId, "a note captured from a list belongs to no project")
        }

    @Test
    fun `a blank row is not a capture`() =
        runIsolatedComposeTest {
            val notes = FakeNotesRepository()
            var created: NoteId? = null

            setContent {
                QuickNoteCaptureRow(
                    notes = notes,
                    onCreated = { created = it },
                )
            }

            typeIntoTag(TestTags.QUICK_NOTE_CAPTURE_INPUT, "   ")
            submitTag(TestTags.QUICK_NOTE_CAPTURE_INPUT)

            assertNull(created, "a blank row must not write a note")
            assertTrue(notes.notes.isEmpty(), "a blank row must not write a note")
        }

    @Test
    fun `a failed write is said, not swallowed`() =
        runIsolatedComposeTest {
            val notes = FakeNotesRepository()
            notes.createNoteWithTitleOverride = Result.failure(IllegalStateException("the disk is full"))
            var created: NoteId? = null

            setContent {
                QuickNoteCaptureRow(
                    notes = notes,
                    onCreated = { created = it },
                )
            }

            typeIntoTag(TestTags.QUICK_NOTE_CAPTURE_INPUT, "buy milk")
            submitTag(TestTags.QUICK_NOTE_CAPTURE_INPUT)

            assertTagDisplayed(TestTags.QUICK_NOTE_CAPTURE_ERROR)
            assertNull(created, "a failed write must not report a note")
        }
}
