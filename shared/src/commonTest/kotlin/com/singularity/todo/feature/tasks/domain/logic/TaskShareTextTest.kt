package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for [TaskShareText] — the text a task hands to the platform's share.
 *
 * The property under test is the one the desktop menu used to break: the shared text
 * carries the description, not only the title the list row happens to show.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Domain")
class TaskShareTextTest {
    private val alice = UserId("alice")
    private val fixedInstant = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000)

    private fun task(
        title: String,
        description: String? = null,
    ) = Task(
        id = TaskId("t1"),
        title = title,
        description = description,
        userId = alice,
        createdAt = fixedInstant,
        updatedAt = fixedInstant,
    )

    @Test
    fun `a task without a description shares its title alone`() {
        assertEquals("Pay the rent", TaskShareText.of(task(title = "Pay the rent")))
    }

    @Test
    fun `a task with a description shares the description too`() {
        val text = TaskShareText.of(task(title = "Pay the rent", description = "Before the 5th"))

        assertTrue(text.contains("Pay the rent"), "the title is missing: $text")
        assertTrue(text.contains("Before the 5th"), "the description is missing: $text")
    }

    @Test
    fun `the description is not dropped when it is the only thing there`() {
        val text = TaskShareText.of(task(title = "", description = "Only the description"))

        assertTrue(text.contains("Only the description"), "the description is missing: $text")
    }

    @Test
    fun `a blank description is not padded with an empty line`() {
        val text = TaskShareText.of(task(title = "Pay the rent", description = "   "))

        assertEquals("Pay the rent", text)
        assertFalse(text.contains("\n"), "a blank description left an empty line: $text")
    }

    @Test
    fun `the text is trimmed at both ends`() {
        val text = TaskShareText.of(task(title = "  Pay the rent  ", description = "  Before the 5th  "))

        assertEquals("Pay the rent\n\nBefore the 5th", text)
    }
}
