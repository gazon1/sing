@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.tags

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.projects.presentation.theme.ProjectColorPalette
import com.singularity.todo.feature.tags.domain.usecase.CreateTagUseCase
import com.singularity.todo.feature.tags.domain.usecase.UpdateTagUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.jupiter.api.Tag as JunitTag

/**
 * The rename dialog of the real [TagsScreen] survives a rebuild of the
 * composition, and does not come back as a dialog about nothing.
 *
 * ## What this pins
 *
 * - The dialog is opened the way a person opens it: by pressing the pencil on
 *   the tag card. Nothing is shown programmatically.
 * - The holder saves itself. The saved state is not empty, and the registry
 *   really hands it back: a holder that was downgraded to a plain `remember`
 *   saves nothing, and this test fails there.
 * - The payload survives. The rename dialog names a tag, and only the tag's id
 *   is saved; the dialog that comes back has to be the dialog of the tag that
 *   was pressed, not of whatever tag happens to be first.
 * - A tag that is gone when the composition comes back closes the dialog
 *   instead of showing one about nothing.
 * - The colour the person picked is still the picked one: the dialog that comes
 *   back does not quietly put the old colour back under the person's finger.
 * - The restore replays no snackbar: a delete that is still open when the
 *   composition is rebuilt does not raise its undo snackbar again.
 *
 * The harness is a real [SaveableStateRegistry] and a composition that is
 * thrown away and built again the way a rotation builds it. `StateRestorationTester`
 * is not used: the desktop runtime does not implement the saved-instance-state
 * callbacks it drives, so the registry is driven directly instead.
 */
@JunitTag("slow")
@JunitTag("slow:compose")
class TagsOverlayRestorationUiTest {
    private val testUserId = UserId("test-user")
    private val epoch = Instant.fromEpochMilliseconds(0)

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
            userId = testUserId,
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
    fun `the rename dialog comes back with its tag after the composition is rebuilt`() =
        runIsolatedComposeTest {
            var viewModel by mutableStateOf(makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home")))
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        TagsScreen(viewModel = viewModel)
                    }
                }
            }
            waitForIdle()

            // A person opens the dialog by pressing the pencil on the card.
            // The second tag is the one: with only one tag in the list, a
            // dialog that named whichever tag came first would pass.
            clickTag(TestTags.tagRename("home"))
            assertTextDisplayed("Rename Tag")

            // What a rotation hands to the next composition.
            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The composition is rebuilt from nothing, the way a rotation
            // rebuilds it — and the screen that comes back is a new screen with
            // a new ViewModel, so the restored dialog has to resolve the saved
            // id against a list that was loaded again.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            viewModel = makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home"))
            mounted = true
            waitForIdle()

            // The dialog is back, and it is the dialog of the tag that was
            // pressed: only the id was saved, so the name in the field is the
            // name the loaded list gives that id.
            assertTextDisplayed("Rename Tag")
            assertEquals(
                "home",
                onNode(hasSetTextAction())
                    .fetchSemanticsNode()
                    .config
                    .getOrNull(SemanticsProperties.EditableText)
                    ?.text,
                "the restored dialog names the tag that was pressed",
            )
        }

    @Test
    fun `a rename whose tag is gone comes back as no dialog`() =
        runIsolatedComposeTest {
            var viewModel by mutableStateOf(makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home")))
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        TagsScreen(viewModel = viewModel)
                    }
                }
            }
            waitForIdle()

            clickTag(TestTags.tagRename("work"))
            assertTextDisplayed("Rename Tag")

            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The tag is gone when the composition comes back: the screen that
            // comes back knows nothing about a tag it cannot see.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            viewModel = makeViewModel()
            mounted = true
            waitForIdle()

            onAllNodesWithText("Rename Tag").assertCountEquals(0)
        }

    @Test
    fun `the colour the person picked comes back after the composition is rebuilt`() =
        runIsolatedComposeTest {
            var viewModel by mutableStateOf(makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home")))
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        TagsScreen(viewModel = viewModel)
                    }
                }
            }
            waitForIdle()

            clickTag(TestTags.tagRename("home"))
            assertTextDisplayed("Rename Tag")

            // The person picks another colour: the tag is pink, the pick is blue.
            val picked = ProjectColorPalette.all.first()
            clickTag(TestTags.tagColorSwatch(picked))
            onAllNodesWithTag(TestTags.tagColorSelected(picked), useUnmergedTree = true).assertCountEquals(1)

            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            viewModel = makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home"))
            mounted = true
            waitForIdle()

            assertTextDisplayed("Rename Tag")
            onAllNodesWithTag(TestTags.tagColorSelected(picked), useUnmergedTree = true).assertCountEquals(1)
        }

    @Test
    fun `a pending delete does not come back as a snackbar after the composition is rebuilt`() =
        runIsolatedComposeTest {
            var viewModel by mutableStateOf(makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home")))
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        TagsScreen(viewModel = viewModel)
                    }
                }
            }
            waitForIdle()

            // A person deletes a tag: the undo snackbar stands on screen, and
            // the delete is still open.
            viewModel.onIntent(TagsIntent.Delete(TagId("tg1")))
            assertTextDisplayed("Undo")

            // And opens the rename dialog of another tag while the snackbar
            // stands there, so that the saved entry carries an overlay.
            clickTag(TestTags.tagRename("home"))
            assertTextDisplayed("Rename Tag")
            assertTextDisplayed("Undo")

            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The composition comes back to a screen that knows nothing of the
            // delete: the ViewModel is new, so the pending delete is gone.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            viewModel = makeViewModel(makeTag("tg1", "work"), makeTag("tg2", "home"))
            mounted = true
            waitForIdle()

            // The overlay comes back...
            assertTextDisplayed("Rename Tag")

            // ... and the rebuild raises no snackbar: the undo-delete snackbar
            // belongs to the delete, and the delete did not survive the
            // rebuild.
            onAllNodesWithText("Undo").assertCountEquals(0)
        }
}
