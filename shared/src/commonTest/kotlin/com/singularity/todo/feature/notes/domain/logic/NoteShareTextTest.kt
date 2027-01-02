package com.singularity.todo.feature.notes.domain.logic

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for [NoteShareText] — the text a note hands to the platform's share.
 *
 * The property under test is that the shared text carries the body, not only the title
 * the list row happens to show — and that a body which is only markup is shared as the
 * text the user wrote, not as the markup.
 */
@Tag("fast")
@Epic("Notes")
@Feature("Domain")
class NoteShareTextTest {
    private val alice = UserId("alice")
    private val fixedInstant = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000)

    private fun note(
        title: String = "",
        bodyMarkdown: String? = null,
        bodyHtml: String? = null,
    ) = Note(
        id = NoteId("n1"),
        userId = alice,
        title = title,
        bodyMarkdown = bodyMarkdown,
        bodyHtml = bodyHtml,
        createdAt = fixedInstant,
        updatedAt = fixedInstant,
    )

    @Test
    fun `a note without a body shares its title alone`() {
        assertEquals("Shopping list", NoteShareText.of(note(title = "Shopping list")))
    }

    @Test
    fun `a note with a body shares the body too`() {
        val text = NoteShareText.of(note(title = "Shopping list", bodyMarkdown = "Milk\nBread"))

        assertTrue(text.contains("Shopping list"), "the title is missing: $text")
        assertTrue(text.contains("Milk"), "the body is missing: $text")
        assertTrue(text.contains("Bread"), "the body is missing: $text")
    }

    @Test
    fun `a note without a title shares its body alone`() {
        val text = NoteShareText.of(note(title = "", bodyMarkdown = "Milk"))

        assertEquals("Milk", text)
    }

    @Test
    fun `a rich body is shared as its text, not as its markup`() {
        val text = NoteShareText.of(note(title = "Note", bodyHtml = "<p>Hello <b>world</b></p>"))

        assertTrue(text.contains("Hello"), "the body is missing: $text")
        assertFalse(text.contains("<p>"), "the markup leaked into the shared text: $text")
    }

    @Test
    fun `a blank body is not padded with an empty line`() {
        val text = NoteShareText.of(note(title = "Shopping list", bodyMarkdown = "   "))

        assertEquals("Shopping list", text)
    }
}
