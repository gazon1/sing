package com.singularity.todo.feature.tags

import com.singularity.todo.core.ui.components.ContentState
import com.singularity.todo.feature.tags.preview.TagPreviewSamples
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * The tags screen's projection of its own state.
 *
 * The projection was inlined into the screen when the shared mapper was deleted,
 * and nothing tested it: a branch that was dropped, or an error code that changed,
 * would have shown up as a screen that says something else — not as a failing test.
 *
 * The tests here pin the projection: loading is loading, empty is empty, the error
 * branch keeps the message and the screen's own error code, and the ready branch is
 * the list of tags.
 */
@Tag("fast")
class TagsContentStateTest {
    @Test
    fun `a loading state is loading`() {
        assertIs<ContentState.Loading>(TagsUiState.Loading.toContentState())
    }

    @Test
    fun `an empty state is empty`() {
        assertIs<ContentState.Empty>(TagsUiState.Empty.toContentState())
    }

    @Test
    fun `an error keeps its message and the screen's own error code`() {
        val error = assertIs<ContentState.Error>(TagsUiState.Error("the tags did not come").toContentState())

        assertEquals("the tags did not come", error.error.message)
        assertEquals("tags.render.failed", error.error.code)
    }

    @Test
    fun `the ready branch is the list of tags`() {
        val tag = TagPreviewSamples.tag(id = "tg1", name = "work")

        val ready =
            TagsUiState.Content(listOf(tag)).toContentState() as? ContentState.Ready<*>
                ?: fail("the ready branch carries the tags")

        assertEquals(listOf(tag), ready.value)
    }
}
