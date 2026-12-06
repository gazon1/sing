package com.singularity.todo.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.debug.OverlayTestHostActivity
import com.singularity.todo.debug.OverlayTestHostContent
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsScreen
import com.singularity.todo.feature.tags.TagsViewModel
import com.singularity.todo.feature.tags.domain.usecase.CreateTagUseCase
import com.singularity.todo.feature.tags.domain.usecase.UpdateTagUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTagsRepository
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Instant

/**
 * The rename dialog of the real tags screen survives the platform's own
 * saved-instance-state lifecycle.
 *
 * ## What only the device can prove
 *
 * The desktop suite drives a saveable-state registry directly: it saves the
 * values and hands them back. That proves the holder saves itself and that
 * its entry is what comes back — but not that the value survives the trip
 * through the platform's bundle, which is where a value that is not
 * bundle-safe dies quietly.
 *
 * This test drives that trip for real: the activity is destroyed and
 * recreated, the platform hands the saved state to the next one, and the
 * screen comes back on the new activity.
 *
 * ## Why the host is a debug activity
 *
 * The harness' own host activity does not create its composition in
 * onCreate — the test sets the screen afterwards. The composition then sits
 * under a different parent, and the platform's saveable-state registry is
 * keyed by that parent: the saved state reaches the next instance under a
 * key the next composition never asks for, and the state survives the trip
 * without being read. The host used here creates its composition in onCreate,
 * the way the production activity does, so the key is the same on both sides
 * of the recreation.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class TagsOverlaySavedStateTest {
    @get:Rule
    val compose = createAndroidComposeRule<OverlayTestHostActivity>()

    private val epoch = Instant.fromEpochMilliseconds(0)
    private val userId = UserId("test-user")

    @After
    fun tearDown() {
        OverlayTestHostContent.clear()
    }

    private fun makeTag(
        id: String,
        name: String,
    ): Tag =
        Tag(
            id = TagId(id),
            name = name,
            color = 0xE91E63.toInt(),
            createdAt = epoch,
            updatedAt = epoch,
            userId = userId,
        )

    private fun makeViewModel(vararg tags: Tag): TagsViewModel {
        val repo = FakeTagsRepository().apply { seed(*tags) }
        return TagsViewModel(
            tagRepo = repo,
            createTag = CreateTagUseCase(repo, FakeClock()),
            updateTag = UpdateTagUseCase(repo, FakeClock()),
            currentUser = FakeProfileAwareCurrentUser(),
        )
    }

    /**
     * The value a text field holds.
     *
     * The field's own text property carries the label, not the value: the
     * value is the editable text. A field that holds "home" and a label
     * "Name" says a text check for "home" is false while the field plainly
     * shows "home", so the value is matched where it actually lives.
     */
    private fun hasEditableText(text: String): SemanticsMatcher =
        SemanticsMatcher("hasEditableText($text)") { node ->
            node.config.getOrNull(SemanticsProperties.EditableText)?.text == text
        }

    @Test
    fun the_rename_dialog_comes_back_after_the_activity_is_recreated() {
        val viewModel = makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home"))

        OverlayTestHostContent.set {
            TagsScreen(viewModel = viewModel)
        }

        // The tag list arrives from the repository; the pencil that opens the
        // rename dialog comes with it.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTag(TestTags.tagRename("home")).fetchSemanticsNodes().isNotEmpty()
        }

        // A person opens the dialog by pressing the pencil on the card.
        compose.onNodeWithTag(TestTags.tagRename("home")).performClick()
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithText("Rename Tag").fetchSemanticsNodes().isNotEmpty()
        }

        // The platform destroys the activity and hands the saved state to the
        // next one.
        compose.activityRule.scenario.recreate()

        // The screen is back on the new activity: the list is there.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTag(TestTags.tagRename("home")).fetchSemanticsNodes().isNotEmpty()
        }

        // The dialog is back, and it is the dialog of the tag that was pressed:
        // only the id was saved, so the name in the field is the name the
        // loaded list gives that id. The field is what is checked — the tag
        // card in the list carries the same word and would pass a text check on
        // its own.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodes(hasSetTextAction() and hasEditableText("home")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasSetTextAction() and hasEditableText("home")).assertExists()
        compose.onNode(hasSetTextAction() and hasEditableText("work")).assertDoesNotExist()
    }
}
