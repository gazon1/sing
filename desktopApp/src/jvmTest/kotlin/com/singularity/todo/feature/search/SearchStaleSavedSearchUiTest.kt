@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.search.domain.SavedSearch
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.feature.search.presentation.nav.PreviewSearchNavigator
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickTagFirst
import com.singularity.todo.test.helpers.longClickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import org.junit.jupiter.api.Tag as JunitTag

/**
 * The rename dialog of the real search screen closes when the saved search it
 * names is gone, and waits while the saved searches have not been read yet.
 *
 * ## What this pins
 *
 * - A restored dialog that names a saved search nobody has any more does not
 *   stay on screen asking to rename it: the person would be renaming nothing.
 * - A list that has not been read is not an answer. The dialog waits for the
 *   list rather than closing on a list nobody has looked at — a saved search
 *   that is still there must not lose its dialog because the screen had not
 *   finished loading.
 *
 * The screen is mounted without its ViewModel: state in, intents out. What is
 * under test is the screen's own resolution of the restored id against the
 * saved searches it holds.
 */
@JunitTag("slow")
@JunitTag("slow:compose")
class SearchStaleSavedSearchUiTest {
    private val epoch = kotlin.time.Instant.fromEpochMilliseconds(0)
    private val userId = UserId("user-a")

    private fun savedSearch(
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

    private val work = savedSearch("s-work", "Work")
    private val home = savedSearch("s-home", "Home")

    @Test
    fun `the rename dialog closes when the saved search is gone`() =
        runIsolatedComposeTest {
            var state by
                mutableStateOf(
                    SearchUiState(
                        savedSearches = persistentListOf(work, home),
                        savedSearchesLoaded = true,
                    ),
                )

            setContent {
                SearchScreenContent(
                    state = state,
                    onIntent = {},
                    navigator = PreviewSearchNavigator(),
                )
            }
            waitForIdle()

            // A person opens the dialog by long-pressing the chip and pressing
            // rename in the menu.
            longClickTag(TestTags.SavedSearches.chip(home.name))
            clickTagFirst(TestTags.SavedSearches.SEARCH_MENU_RENAME_BUTTON)
            waitForIdle()
            assertTagDisplayed(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)

            // The saved search is deleted while the dialog is open, and the
            // list that says so has been read.
            state = state.copy(savedSearches = persistentListOf(work))
            waitForIdle()

            awaitTagGone(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)
        }

    @Test
    fun `the rename dialog waits while the saved searches have not been read`() =
        runIsolatedComposeTest {
            var state by
                mutableStateOf(
                    SearchUiState(
                        savedSearches = persistentListOf(work, home),
                        savedSearchesLoaded = true,
                    ),
                )

            setContent {
                SearchScreenContent(
                    state = state,
                    onIntent = {},
                    navigator = PreviewSearchNavigator(),
                )
            }
            waitForIdle()

            longClickTag(TestTags.SavedSearches.chip(home.name))
            clickTagFirst(TestTags.SavedSearches.SEARCH_MENU_RENAME_BUTTON)
            waitForIdle()
            assertTagDisplayed(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)

            // The list has not been read yet. The saved search may well be
            // there, so the dialog waits.
            state = state.copy(savedSearches = persistentListOf(), savedSearchesLoaded = false)
            waitForIdle()

            assertTagDisplayed(TestTags.SavedSearches.RENAME_DIALOG_CONFIRM)
        }
}
