package com.singularity.todo.feature.search.presentation.viewmodel

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.search.domain.SavedSearch
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The saved searches the viewmodel reads, as the production collector reads them.
 *
 * ## Why this is a class of its own
 *
 * The flag `savedSearchesLoaded` is what the screen waits for: a rename dialog
 * for a saved search that has not been read yet is a dialog about a search
 * nobody has seen. So the flag has to be raised by the production collector —
 * the one that reads the repository — and not only by the tests that put the
 * state together by hand.
 *
 * It lives beside `SearchViewModelTest` rather than inside it: that class is
 * at the size the size rule allows, and a test that answers a question of its
 * own deserves a class that answers it.
 */
@Tag("fast")
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelSavedSearchesTest {
    private val fakeTaskRepo = FakeTaskRepository()
    private val fakeNotesRepo = FakeNotesRepository()
    private val fakeProjectsRepo = FakeProjectsRepository()
    private val fakeTagsRepo = FakeTagsRepository()
    private val fakeSavedSearchRepo = FakeSavedSearchRepository()

    @Test
    fun `the saved searches are loaded and the state says so`() =
        runTest {
            fakeSavedSearchRepo.seedSavedSearch(
                SavedSearch(
                    id = SavedSearchId("ss-1"),
                    userId = UserId("user-a"),
                    name = "My saved search",
                    queryString = "state:completed",
                    createdAt = SEARCH_TEST_NOW,
                    updatedAt = SEARCH_TEST_NOW,
                ),
            )

            val vm =
                searchViewModelUnderTest(
                    scope = backgroundScope,
                    taskRepo = fakeTaskRepo,
                    noteRepo = fakeNotesRepo,
                    projectRepo = fakeProjectsRepo,
                    tagRepo = fakeTagsRepo,
                    savedSearchRepo = fakeSavedSearchRepo,
                )
            runCurrent()

            val state = vm.stateFlow.value
            assertTrue(
                state.savedSearchesLoaded,
                "the repository emitted the saved searches and the state does not say they " +
                    "have been loaded — the screen waits for this flag before it shows a " +
                    "dialog about a saved search",
            )
            assertEquals(
                listOf("My saved search"),
                state.savedSearches.map { it.name },
                "the saved searches the repository holds are not in the state",
            )
        }
}
