package com.singularity.todo.feature.search.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.search.FreeTextRule
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.feature.search.SearchUseCase
import com.singularity.todo.feature.search.SearchViewModel
import com.singularity.todo.feature.search.query.Query
import com.singularity.todo.feature.search.query.ResolvedSearchQuery
import com.singularity.todo.feature.search.query.SearchQueryResolver
import com.singularity.todo.feature.search.query.SingularityQueryParser
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeSearchTextIndex
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Instant

/** The moment the search viewmodel tests believe it is. */
internal val SEARCH_TEST_NOW: Instant = Instant.fromEpochMilliseconds(1_760_000_000_000)

/**
 * Resolver that returns an empty resolved query — a search returns empty results.
 *
 * The plan of an empty rule: the mode says what the index could do for it, and
 * the stub answers the same way the real resolver does.
 */
internal object EmptySearchQueryResolver : SearchQueryResolver {
    override suspend fun resolve(
        query: Query,
        userId: String,
        mode: SearchMode,
    ): ResolvedSearchQuery =
        ResolvedSearchQuery(
            taskFilter = null,
            dateRange = null,
            sortOrder = query.sortOrder,
            sortDescending = query.sortDescending,
            options = query.options,
            textMatchPlan = FreeTextRule().plan(mode),
        )
}

/**
 * A [SearchViewModel] wired to fakes, the way the production DI wires it.
 *
 * Every test class that needs a viewmodel builds one through here, so the
 * wiring is written once: a test that constructs its own viewmodel is a test
 * that can pass while the production wiring is broken.
 */
internal fun searchViewModelUnderTest(
    scope: CoroutineScope,
    taskRepo: FakeTaskRepository,
    noteRepo: FakeNotesRepository,
    projectRepo: FakeProjectsRepository,
    tagRepo: FakeTagsRepository,
    savedSearchRepo: FakeSavedSearchRepository,
    parseQuery: (String) -> Query = { input -> SingularityQueryParser(input).parse() },
): SearchViewModel =
    SearchViewModel(
        searchUseCase =
            SearchUseCase(
                taskRepo = taskRepo,
                noteRepo = noteRepo,
                projectRepo = projectRepo,
                tagRepo = tagRepo,
                textIndex =
                    FakeSearchTextIndex(
                        taskRepo = taskRepo,
                        noteRepo = noteRepo,
                        projectRepo = projectRepo,
                        tagRepo = tagRepo,
                    ),
                queryResolver = EmptySearchQueryResolver,
            ),
        savedSearchRepo = savedSearchRepo,
        taskRepo = taskRepo,
        projectRepo = projectRepo,
        parseQuery = parseQuery,
        clock = FakeClock(SEARCH_TEST_NOW),
        scope = AutoCloseableCoroutineScope(scope.coroutineContext),
    )
