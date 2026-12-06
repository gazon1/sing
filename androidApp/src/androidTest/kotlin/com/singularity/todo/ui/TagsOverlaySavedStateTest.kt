package com.singularity.todo.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsScreen
import com.singularity.todo.feature.tags.TagsViewModel
import com.singularity.todo.feature.tags.domain.usecase.CreateTagUseCase
import com.singularity.todo.feature.tags.domain.usecase.UpdateTagUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTagsRepository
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
 * The desktop suite drives a [androidx.compose.runtime.saveable.SaveableStateRegistry]
 * directly: it saves the values and hands them back. That proves the holder
 * saves itself and that its entry is what comes back — but not that the value
 * survives the trip through the platform's bundle, which is where a value that
 * is not bundle-safe dies quietly.
 *
 * [StateRestorationTester] drives that trip for real: the activity is
 * destroyed and recreated, and the saved state is handed over the way the
 * platform hands it over.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class TagsOverlaySavedStateTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val epoch = Instant.fromEpochMilliseconds(0)
    private val userId = UserId("test-user")

    private fun makeTag(
        id: String,
        name: String,
    ): Tag =
        Tag(
            id = TagId(id),
            name = name,
            color = 0xFFE91E63.toInt(),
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

    @Test
    fun the_rename_dialog_comes_back_after_the_activity_is_recreated() {
        val viewModel = makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home"))
        val tester = StateRestorationTester(compose)

        // The tester owns the content: it wraps it in the registry that it
        // later hands back, so the holder saves itself into the registry the
        // tester restores from.
        tester.setContent {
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
        tester.emulateSavedInstanceStateRestore()

        // The dialog is back, and it is the dialog of the tag that was pressed:
        // only the id was saved, so the name in the field is the name the
        // loaded list gives that id. The field is what is checked — the tag card
        // in the list carries the same word and would pass a text check on its
        // own.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithText("Rename Tag").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasSetTextAction() and hasText("home")).assertExists()
        compose.onNode(hasSetTextAction() and hasText("work")).assertDoesNotExist()
    }
}
