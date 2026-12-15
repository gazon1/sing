package com.singularity.todo.feature.tags.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.usecase.CreateTagUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.helpers.awaitAnyDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import org.junit.jupiter.api.Tag as JUnitTag

/**
 * The tag rows of the picker, as a screen reader meets them.
 *
 * A row is one tag, and one tag is one switch: the row itself says whether the
 * tag is chosen, and the little box next to the name only draws that answer.
 * Two checkboxes for one tag would leave the person guessing which of them to
 * press, so the merged tree — the tree a screen reader reads — must carry one
 * control per row, and that control must say whether the tag is chosen.
 */
@OptIn(ExperimentalTestApi::class)
@JUnitTag("fast")
class TagsPickerSheetSemanticsTest {
    @Test
    fun `a tag row is one logical checkbox in the merged tree`() =
        runIsolatedComposeTest {
            val repo = FakeTagsRepository().apply { seed(tag("a", "Alpha"), tag("b", "Beta")) }
            setContent { Picker(repo) }

            awaitAnyDisplayed(TagsPickerTestTags.row("Alpha"))
            awaitAnyDisplayed(TagsPickerTestTags.row("Beta"))

            for (name in listOf("Alpha", "Beta")) {
                val row = onNodeWithTag(TagsPickerTestTags.row(name)).fetchSemanticsNode()
                val switches = row.switchNodes()
                assertEquals(
                    1,
                    switches.size,
                    "the row of '$name' must be one switch, but the merged tree has " +
                        "${switches.size}: ${switches.map { it.describe() }}",
                )
                assertEquals(
                    row.id,
                    switches.single().id,
                    "the switch of '$name' must be the row itself, not a box inside it",
                )
            }
        }

    @Test
    fun `the nested box adds no second control to the row`() =
        runIsolatedComposeTest {
            val repo = FakeTagsRepository().apply { seed(tag("a", "Alpha")) }
            setContent { Picker(repo) }

            awaitAnyDisplayed(TagsPickerTestTags.row("Alpha"))

            val row = onNodeWithTag(TagsPickerTestTags.row("Alpha")).fetchSemanticsNode()
            val clickable =
                row.descendants().filter { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null
                }
            assertEquals(
                1,
                clickable.size,
                "only the row may act; the drawn box must not be a control of its own: " +
                    "${clickable.map { it.describe() }}",
            )
            assertEquals(row.id, clickable.single().id)
        }

    @Test
    fun `a chosen tag says it is chosen`() =
        runIsolatedComposeTest {
            val repo = FakeTagsRepository().apply { seed(tag("a", "Alpha"), tag("b", "Beta")) }
            setContent { Picker(repo, persistentListOf(TagId("a"))) }

            awaitAnyDisplayed(TagsPickerTestTags.row("Alpha"))
            awaitAnyDisplayed(TagsPickerTestTags.row("Beta"))

            onNodeWithTag(TagsPickerTestTags.row("Alpha"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            onNodeWithTag(TagsPickerTestTags.row("Beta"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        }

    @Test
    fun `pressing a row toggles the tag exactly once`() =
        runIsolatedComposeTest {
            val repo = FakeTagsRepository().apply { seed(tag("a", "Alpha"), tag("b", "Beta")) }
            setContent { Picker(repo) }

            awaitAnyDisplayed(TagsPickerTestTags.row("Alpha"))
            awaitAnyDisplayed(TagsPickerTestTags.row("Beta"))

            onNodeWithTag(TagsPickerTestTags.row("Alpha")).performClick()
            waitForIdle()

            onNodeWithTag(TagsPickerTestTags.row("Alpha"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            onNodeWithTag(TagsPickerTestTags.row("Beta"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        }

    @Test
    fun `pressing the same row again puts the tag back`() =
        runIsolatedComposeTest {
            val repo = FakeTagsRepository().apply { seed(tag("a", "Alpha")) }
            setContent { Picker(repo) }

            awaitAnyDisplayed(TagsPickerTestTags.row("Alpha"))

            onNodeWithTag(TagsPickerTestTags.row("Alpha")).performClick()
            waitForIdle()
            onNodeWithTag(TagsPickerTestTags.row("Alpha")).performClick()
            waitForIdle()

            onNodeWithTag(TagsPickerTestTags.row("Alpha"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        }

    @Test
    fun `the row keeps the answer the parent hands in`() =
        runIsolatedComposeTest {
            val repo = FakeTagsRepository().apply { seed(tag("a", "Alpha"), tag("b", "Beta")) }
            var selectedIds by mutableStateOf(persistentListOf<TagId>())
            setContent { Picker(repo, selectedIds) }

            awaitAnyDisplayed(TagsPickerTestTags.row("Alpha"))
            awaitAnyDisplayed(TagsPickerTestTags.row("Beta"))

            runOnIdle { selectedIds = persistentListOf(TagId("b")) }
            waitForIdle()

            onNodeWithTag(TagsPickerTestTags.row("Alpha"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            onNodeWithTag(TagsPickerTestTags.row("Beta"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        }

    /** This node and every node below it that answers like a switch. */
    private fun SemanticsNode.switchNodes(): List<SemanticsNode> =
        descendants().filter { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox ||
                node.config.getOrNull(SemanticsProperties.ToggleableState) != null
        }

    /** This node and every node below it. */
    private fun SemanticsNode.descendants(): List<SemanticsNode> = listOf(this) + children.flatMap { it.descendants() }

    /** A short account of the node, for the failure message. */
    private fun SemanticsNode.describe(): String {
        val role = config.getOrNull(SemanticsProperties.Role)
        val state = config.getOrNull(SemanticsProperties.ToggleableState)
        val tag = config.getOrNull(SemanticsProperties.TestTag)
        val click = config.getOrNull(SemanticsActions.OnClick) != null
        return "[tag=$tag, role=$role, state=$state, click=$click]"
    }

    @Composable
    private fun Picker(
        repo: FakeTagsRepository,
        selectedIds: ImmutableList<TagId> = persistentListOf(),
        onSelect: (ImmutableList<TagId>) -> Unit = {},
    ) {
        val currentUser: ProfileAwareCurrentUser = remember { FakeProfileAwareCurrentUser() }
        TagsPickerSheet(
            selectedIds = selectedIds,
            onSelect = onSelect,
            onDismiss = {},
            tagsRepo = repo,
            createTag = remember { CreateTagUseCase(repo, FakeClock(NOW)) },
            currentUser = currentUser,
        )
    }

    private fun tag(
        id: String,
        name: String,
    ) = Tag(
        id = TagId(id),
        name = name,
        color = 0xFF00FF00.toInt(),
        createdAt = NOW,
        updatedAt = NOW,
        userId = TestUsers.DEFAULT,
    )

    private companion object {
        val NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }
}
