package com.singularity.todo.feature.tags.presentation.screen

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.components.ContentState
import com.singularity.todo.feature.tags.domain.model.TagGroup
import com.singularity.todo.feature.tags.domain.model.TagGroupId
import com.singularity.todo.feature.tags.presentation.viewmodel.TagGroupsUiState
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Instant

/**
 * The tag groups screen's projection of its own state.
 *
 * The projection was inlined into the screen when the shared mapper was deleted,
 * and nothing tested it: a branch that was dropped, or an error code that changed,
 * would have shown up as a screen that says something else — not as a failing test.
 *
 * The tests here pin the projection: loading is loading, empty is empty, the error
 * branch keeps the message and the screen's own error code, and the ready branch is
 * the list of groups.
 */
@Tag("fast")
class TagGroupsContentStateTest {
    @Test
    fun `a loading state is loading`() {
        assertIs<ContentState.Loading>(TagGroupsUiState.Loading.toContentState())
    }

    @Test
    fun `an empty state is empty`() {
        assertIs<ContentState.Empty>(TagGroupsUiState.Empty.toContentState())
    }

    @Test
    fun `an error keeps its message and the screen's own error code`() {
        val error =
            assertIs<ContentState.Error>(TagGroupsUiState.Error("the groups did not come").toContentState())

        assertEquals("the groups did not come", error.error.message)
        assertEquals("tags.groups.render_failed", error.error.code)
    }

    @Test
    fun `the ready branch is the list of groups`() {
        val group =
            TagGroup(
                id = TagGroupId.fromString("g1"),
                name = "Work",
                color = 0xFFE91E63.toInt(),
                createdAt = Instant.fromEpochMilliseconds(0),
                updatedAt = Instant.fromEpochMilliseconds(0),
                userId = UserId.anonymous,
            )

        val ready =
            TagGroupsUiState.Content(listOf(group)).toContentState() as? ContentState.Ready<*>
                ?: fail("the ready branch carries the groups")

        assertEquals(listOf(group), ready.value)
    }
}
