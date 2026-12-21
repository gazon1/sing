package com.singularity.todo.feature.tasks.domain.model

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The one declaration of the draft keys, and what it says about them.
 *
 * ## The names are data
 *
 * A draft key is not a name inside the app: it is the name the draft is stored
 * under, on the user's disk, in a file the app does not own. A key that is
 * renamed is a draft the user cannot get back — the editor opens empty and the
 * text is simply gone. So the names are pinned here, as they are.
 *
 * ## The decision is part of the declaration
 *
 * Every key says what a profile reset does with it, and the flag has no default:
 * a key that does not say is a key the compiler refuses. A key that is *not*
 * cleared on a reset is a decision, and it is made here rather than by leaving a
 * key out of a list somewhere else.
 */
@Tag("fast")
class EditorDraftKeyTest {
    @Test
    fun `the keys keep the names the app has always used`() {
        assertEquals("task_create_draft", EditorDraftKey.TaskCreate.key, "the generic create draft")
        assertEquals("calendar_create_draft", EditorDraftKey.CalendarMultiDate.key, "the calendar's prefill draft")
        assertEquals("agenda_multi_date_draft", EditorDraftKey.AgendaMultiDate.key, "the agenda's prefill draft")
        assertEquals("section_create_draft_", EditorDraftKey.AgendaSectionPrefix.key, "the agenda section drafts")
    }

    @Test
    fun `the section draft key is the prefix and the section id`() {
        assertEquals(
            "section_create_draft_inbox",
            TaskDraftKeys.agendaSection("inbox"),
            "the section id is the tail of the key",
        )
    }

    @Test
    fun `the cleanup list holds every key the declaration clears on a profile reset`() {
        val cleared =
            EditorDraftKey.entries
                .filter { it.clearedOnProfileReset }
                .map { it.key }

        assertEquals(
            cleared,
            TaskDraftKeys.EDITOR_RESTORE_PREFIXES,
            "the cleanup is read off the declaration, so the two cannot drift apart",
        )
    }

    @Test
    fun `the cleanup reaches every section draft`() {
        assertTrue(
            TaskDraftKeys.EDITOR_RESTORE_PREFIXES.contains(TaskDraftKeys.AGENDA_SECTION_PREFIX),
            "the section ids are not known ahead of time, so the prefix is what a clear has " +
                "to name — a clear that reaches one section and not the next is a clear that " +
                "reached the prefix by luck",
        )
    }
}
