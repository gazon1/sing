@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.search

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.search.domain.SavedSearch
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.feature.search.presentation.nav.PreviewSearchNavigator
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickTagFirst
import com.singularity.todo.test.helpers.longClickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.jupiter.api.Tag as JunitTag

/**
 * The rename dialog of the real search screen survives a rebuild of the
 * composition, and it is still the dialog of the search it was opened for.
 *
 * ## What this pins
 *
 * - The dialog is opened the way a person opens it: a long press on the
 *   saved-search chip and the menu's rename button. Nothing is shown
 *   programmatically.
 * - The holder saves itself, and the registry really hands it back.
 * - The payload survives. Two saved searches are on screen, so a dialog that
 *   came back naming whichever search happened to be first would pass by
 *   accident — the search the dialog renames has to be the one that was
 *   pressed, and the rename it sends says which.
 * - The form survives: what the person typed into the field is still in the
 *   field when the composition comes back.
 *
 * The harness is a real [SaveableStateRegistry] and a composition that is
 * thrown away and built again the way a rotation builds it.
 */
@JunitTag("slow")
@JunitTag("slow:compose")
class SearchOverlayRestorationUiTest {
    private val epoch = Instant.fromEpochMilliseconds(0)
    private val userId = UserId("user-a")

    private fun makeSavedSearch(
        id: String,
        name: String,
    ): SavedSearch =
        SavedSearch(
            id = SavedSearchId.fromString(id),
            userId = userId,
            name = name,
            queryString = "tag:${name.lowercase()}",
            createdAt = epoch,
            updatedAt = epoch,
        )

    private val work = makeSavedSearch("s-work", "Work")
    private val home = makeSavedSearch("s-home", "Home")

    /** The state the screen is mounted with: two saved searches, so that the
     *  restored dialog can be asked which one it belongs to. */
    private fun screenState() = SearchUiState(savedSearches = persistentListOf(work, home))

    /** The text the rename dialog's field holds. */
    private fun DesktopComposeUiTest.renameFieldText(): String =
        awaitTag(TestTags.SavedSearches.RENAME_DIALOG_NAME)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()

    @Test
    fun `the rename dialog comes back and renames the search it was opened for`() =
        runIsolatedComposeTest {
            val intents = mutableListOf<SearchIntent>()
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        SearchScreenContent(
                            state = screenState(),
                            onIntent = { intents += it },
                            navigator = PreviewSearchNavigator(),
                        )
                    }
                }
            }
            waitForIdle()

            // A person opens the dialog by long-pressing the second chip and
            // pressing rename in the menu.
            longClickTag(TestTags.SavedSearches.chip(home.name))
            clickTagFirst(TestTags.SavedSearches.SEARCH_MENU_RENAME_BUTTON)
            waitForIdle()
            assertTagDisplayed(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)

            // What a rotation hands to the next composition.
            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The composition comes back from nothing, the way a rotation
            // rebuilds it.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            // The dialog is back...
            assertTagDisplayed(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)

            // ... and it is the dialog of the search that was pressed: the
            // rename it sends names that search, not the one that happened to
            // be first in the list.
            typeIntoTag(TestTags.SavedSearches.RENAME_DIALOG_NAME, "Household")
            waitForIdle()
            clickTagFirst(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)
            waitForIdle()

            val rename = intents.filterIsInstance<SearchIntent.OnRenameSavedSearch>().singleOrNull()
            assertTrue(rename != null, "the restored dialog sent no rename — it sent $intents")
            assertEquals(home.id, rename.id, "the restored dialog renamed the wrong saved search")
            assertEquals("Household", rename.newName)
        }

    @Test
    fun `the name the person typed comes back after the composition is rebuilt`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        SearchScreenContent(
                            state = screenState(),
                            onIntent = {},
                            navigator = PreviewSearchNavigator(),
                        )
                    }
                }
            }
            waitForIdle()

            longClickTag(TestTags.SavedSearches.chip(home.name))
            clickTagFirst(TestTags.SavedSearches.SEARCH_MENU_RENAME_BUTTON)
            waitForIdle()
            assertTagDisplayed(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)

            // The person types a new name over the old one.
            typeIntoTag(TestTags.SavedSearches.RENAME_DIALOG_NAME, "Household")
            waitForIdle()
            assertEquals("Household", renameFieldText(), "the person typed a new name")

            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            assertTagDisplayed(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)
            assertEquals(
                "Household",
                renameFieldText(),
                "the name the person typed did not survive the rebuild",
            )
        }
}
