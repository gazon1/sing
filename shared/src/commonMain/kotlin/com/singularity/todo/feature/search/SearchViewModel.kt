package com.singularity.todo.feature.search

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.core.text.StaticText
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviEvent
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.core.ui.featureSlot.combineStates
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.search.domain.SavedSearch
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.feature.search.domain.port.SavedSearchRepository
import com.singularity.todo.feature.search.query.Query
import com.singularity.todo.feature.search.query.SimpleFilter
import com.singularity.todo.feature.search.query.SimpleFilterMapper
import com.singularity.todo.feature.search.query.UnsupportedSimpleFilterException
import com.singularity.todo.feature.search.query.effectiveQueryText
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

// ─── UI contracts ─────────────────────────────────────────────────────────────

/**
 * Persistent UI state for the search screen.
 *
 * @param query The query as the field wrote it, and the one a saved search seeded.
 *                     It is a [FieldOwnedText] so that every write to it is named: the
 *                     field's own text, a seed, or a clear.
 * @param parsedQuery The last successfully parsed [Query] AST, used for execution.
 *                     Null when the current [query] has not yet parsed successfully.
 * @param activeFilter The [SimpleFilter] derived from [parsedQuery], or null if
 *                      the query cannot be expressed as a SimpleFilter.
 * @param activeSavedSearchId The [SavedSearchId] currently loaded, or null if the
 *                             user is editing a free-form query.
 * @param savedSearches All saved searches for the current user.
 * @param savedSearchesLoaded True once the saved searches have been read at
 *                              least once. A list that has not been read is not
 *                              an answer, so a restored overlay that names a
 *                              saved search waits for it instead of closing.
 * @param results The latest search results.
 * @param isSearching True while a search is in flight.
 * @param mode The mode the free text is matched in — the escape-hatch the
 *   surface states next to the field: the word mode finds a word by its
 *   beginning, the contains mode finds the term wherever it occurs. The mode
 *   is part of what was asked, so it is part of the state of the screen.
 * @param projectsById The projects of the profile, by id. A result row names the
 *   project its task belongs to, and the lookup is one subscription for the
 *   screen — not one per search and not one per row.
 */
data class SearchUiState(
    val query: FieldOwnedText = FieldOwnedText.empty(),
    val parsedQuery: Query? = null,
    val activeFilter: SimpleFilter? = null,
    val activeSavedSearchId: SavedSearchId? = null,
    val savedSearches: ImmutableList<SavedSearch> = persistentListOf(),
    val savedSearchesLoaded: Boolean = false,
    val results: SearchResults = SearchResults(emptyList(), emptyList(), emptyList(), emptyList()),
    val isSearching: Boolean = false,
    val mode: SearchMode = SearchMode.Word,
    val projectsById: ImmutableMap<ProjectId, Project> = persistentMapOf(),
) {
    /**
     * The query as the field's source.
     *
     * The ViewModel holds the query the user typed and hands it back unchanged; a saved search
     * replaces it with a query the field never produced, which the field takes as it stands. So
     * the value is never rewritten with one the field produced: the field's echo guard needs no
     * lifting, and there is no counter to read.
     *
     * The promise is in the type of the value, not in this sentence: the query is a
     * [FieldOwnedText], and the only ways to write one are the field's own text, a seed and a
     * clear.
     */
    val querySource: StaticText get() = StaticText(query.text)
}

/**
 * One-shot events emitted by [SearchViewModel].
 */
sealed interface SearchUiEvent : MviEvent {
    /** The query string failed to parse. */
    data class QueryParseError(val message: String, val position: Int) : SearchUiEvent

    /** A saved search operation succeeded. */
    data object SavedSuccessfully : SearchUiEvent

    /** A generic error (e.g. repository failure). */
    data class Error(val message: String) : SearchUiEvent
}

/**
 * User intents for the search screen.
 */
sealed interface SearchIntent : MviIntent {
    data class OnQueryChange(val query: String) : SearchIntent

    /**
     * The filter sheet was applied.
     *
     * The filter is not nullable: "no filter" is a filter — the empty one — and a
     * nullable argument made the path that cleared the filter a path that could
     * clear the *display* of the filter and leave its predicates in the executed
     * query. The no-results state clears the structured constraints by sending
     * the filter without them.
     */
    data class OnApplyFilter(val filter: SimpleFilter) : SearchIntent

    data class OnSaveCurrentSearch(val name: String) : SearchIntent

    data class OnLoadSavedSearch(val id: SavedSearchId) : SearchIntent

    data class OnDeleteSavedSearch(val id: SavedSearchId) : SearchIntent

    data class OnRenameSavedSearch(val id: SavedSearchId, val newName: String) : SearchIntent

    data class OnTogglePin(val taskId: TaskId) : SearchIntent

    /** The mode the free text is matched in was changed. */
    data class OnModeChange(val mode: SearchMode) : SearchIntent
}

// ─── ViewModel ─────────────────────────────────────────────────────────────────

/**
 * Canonical 6-argument constructor for [SearchViewModel].
 *
 * @param searchUseCase Executes a parsed [Query] against the data layer.
 * @param savedSearchRepo Persists and observes saved searches.
 * @param projectRepo Supplies the project a result row names.
 * @param scope Coroutine scope for all ViewModel coroutine work.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class SearchViewModel(
    private val searchUseCase: SearchUseCase,
    private val savedSearchRepo: SavedSearchRepository,
    private val taskRepo: TaskRepository,
    private val projectRepo: ProjectsRepository,
    private val parseQuery: (String) -> Query,
    private val clock: Clock,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    private val scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<SearchUiState, SearchIntent, SearchUiEvent>(
        initialState = SearchUiState(),
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /**
     * Secondary constructor used by Koin, which does not supply a query parser.
     *
     * The scope default lives on the *primary* constructor, not here. It used to live only
     * here, which meant the primary still required a scope and any caller reaching it directly
     * had to choose one independently of [crashReporter] — the divergence
     * `NoDivergentScopeAndReporter` was written to catch, and which it did catch here.
     */
    constructor(
        searchUseCase: SearchUseCase,
        savedSearchRepo: SavedSearchRepository,
        taskRepo: TaskRepository,
        projectRepo: ProjectsRepository,
        clock: Clock,
        crashReporter: CrashReportingPort,
    ) : this(
        searchUseCase = searchUseCase,
        savedSearchRepo = savedSearchRepo,
        taskRepo = taskRepo,
        projectRepo = projectRepo,
        parseQuery = { input ->
            com.singularity.todo.feature.search.query
                .SingularityQueryParser(input)
                .parse()
        },
        clock = clock,
        crashReporter = crashReporter,
    )

    // ─── Internal state ────────────────────────────────────────────────────────

    private val _queryString = MutableStateFlow(FieldOwnedText.empty())
    private val _parsedQuery = MutableStateFlow<Query?>(null)
    private val _activeSavedSearchId = MutableStateFlow<SavedSearchId?>(null)
    private val _activeFilter = MutableStateFlow<SimpleFilter?>(null)
    private val _mode = MutableStateFlow(SearchMode.Word)

    /**
     * One question the screen asked: the text, the AST it parsed to, and the
     * mode the free text is matched in.
     *
     * The three are one value because they are one question, and because an
     * answer has to be attributable to the question it answers. [parsed] is null
     * when the text did not parse, which is a question whose answer is already
     * known: nothing.
     */
    private data class SearchRequest(val text: String, val parsed: Query?, val mode: SearchMode)

    /** The question the screen is asking now. */
    private fun currentRequest(): SearchRequest =
        SearchRequest(text = _queryString.value.text, parsed = _parsedQuery.value, mode = _mode.value)

    /**
     * True when the question on the screen is one the search will actually run.
     *
     * A blank query is not a question, and a query that did not parse has its
     * answer already — neither leaves anything to wait for, so neither may raise
     * the pending flag. The flag is only ever lowered by an answer, and these two
     * have none coming.
     */
    private fun awaitsAnswer(): Boolean = isRunnable(_queryString.value.text, _parsedQuery.value)

    /**
     * True when a question with this text and this AST will be run.
     *
     * One answer to one question: the intent paths and the pipeline must agree on
     * what "the search will run" means, or a flag raised by one would be lowered —
     * or not — by the other's rules. The rule lives here and nowhere else.
     */
    private fun isRunnable(
        text: String,
        parsed: Query?,
    ): Boolean = text.isNotBlank() && parsed != null

    // ─── Observations ──────────────────────────────────────────────────────────

    init {
        // Observe saved searches
        vmScope.launch {
            savedSearchRepo.observeAll().collect { saved ->
                updateState { it.copy(savedSearches = saved.toImmutableList(), savedSearchesLoaded = true) }
            }
        }

        // The projects a result row names.
        //
        // The lookup includes closed projects, so a badge never vanishes because
        // the project was finished — the same lookup the agenda does. It is one
        // subscription for the screen: the search itself does not read the
        // projects table (a query of filters only reads nothing but the tasks
        // it filters), and no row looks a project up.
        vmScope.launch {
            projectRepo.observeAllIncludingClosed().collect { projects ->
                updateState {
                    it.copy(projectsById = projects.associateBy { project -> project.id }.toImmutableMap())
                }
            }
        }

        // Execute search whenever the parsed query, the query string or the mode
        // changes. The mode is part of the question: the same query asks a
        // different thing in the contains mode, so the answer has to be asked
        // again when the mode changes.
        //
        // Every request is answered, and every answer names the request it
        // answers. Both halves matter:
        //
        //  * The answer names its request because the debounce sits *upstream*
        //    of `flatMapLatest`: for up to 300 ms after a keystroke the previous
        //    search is still running and still emitting, and its answer answers
        //    a question the user has already changed. Applying it would report
        //    results — or "no results" — for a query that has not run.
        //  * A request that cannot be run is answered with the empty answer
        //    rather than with silence. Silence is what left the pending flag
        //    raised forever: the flag is lowered in the collector below, and
        //    that collector must be reached by every request an intent raises.
        vmScope.launch {
            combine(_queryString, _parsedQuery, _mode) { qs, pq, mode ->
                SearchRequest(text = qs.text, parsed = pq, mode = mode)
            }.debounce(300.milliseconds)
                .flatMapLatest { request ->
                    val parsed = request.parsed
                    if (request.text.isBlank() || parsed == null) {
                        flowOf(request to SearchResults(emptyList(), emptyList(), emptyList(), emptyList()))
                    } else {
                        channelFlow {
                            // Every request is answered, including the one the
                            // search fails on. A throw out of this builder would
                            // cancel the collector below — and with it the flag,
                            // which is only ever lowered by an answer: the screen
                            // would keep the spinner of a question that will never
                            // be answered, for the rest of the ViewModel's life,
                            // and no later query would run either. So a failure is
                            // answered with the empty answer and reported through
                            // the same spelling every other failure uses.
                            val answer =
                                try {
                                    val userId = savedSearchRepo.currentUserId()
                                    searchUseCase(parsed, userId, request.mode).collect { send(request to it) }
                                    null
                                } catch (e: CancellationException) {
                                    // A cancelled search is a question the user
                                    // withdrew, not a failure: it is re-thrown, and
                                    // `flatMapLatest` has already stopped wanting
                                    // the answer.
                                    throw e
                                } catch (e: Exception) {
                                    e
                                }
                            if (answer != null) {
                                reportSearchError(answer)
                                send(
                                    request to SearchResults(emptyList(), emptyList(), emptyList(), emptyList()),
                                )
                            }
                        }
                    }
                }.collect { (request, results) ->
                    // The answer belongs to the question it answers. An answer
                    // for a superseded request is dropped, and the flag stays
                    // raised until the question now on the screen is answered.
                    if (request != currentRequest()) return@collect
                    updateState {
                        it.copy(results = results, isSearching = false)
                    }
                }
        }

        // Mirror the five backing flows into state. `combineStates` gives a typed
        // 5-parameter transform, so the `listOf` packing and the index casts this used
        // to need are gone — the cast was only ever an assertion about a tuple the
        // previous line had just built. The transform returns the reducer so the write
        // happens in the collector, not in the projection.
        vmScope.launch {
            combineStates(
                _queryString,
                _parsedQuery,
                _activeFilter,
                _activeSavedSearchId,
                _mode,
            ) { qs, pq, af, asid, mode ->
                { current: SearchUiState ->
                    current.copy(
                        query = qs,
                        parsedQuery = pq,
                        activeFilter = af,
                        activeSavedSearchId = asid,
                        mode = mode,
                    )
                }
            }.collect { reduce -> updateState { reduce(it) } }
        }
    }

    // ─── Intent processing ──────────────────────────────────────────────────────

    override fun onIntent(intent: SearchIntent) {
        when (intent) {
            is SearchIntent.OnQueryChange -> onQueryChange(intent.query)
            is SearchIntent.OnApplyFilter -> onApplyFilter(intent.filter)
            is SearchIntent.OnSaveCurrentSearch -> onSaveCurrentSearch(intent.name)
            is SearchIntent.OnLoadSavedSearch -> onLoadSavedSearch(intent.id)
            is SearchIntent.OnDeleteSavedSearch -> onDeleteSavedSearch(intent.id)
            is SearchIntent.OnRenameSavedSearch -> onRenameSavedSearch(intent.id, intent.newName)
            is SearchIntent.OnTogglePin -> onTogglePin(intent.taskId)
            is SearchIntent.OnModeChange -> onModeChange(intent.mode)
        }
    }

    /**
     * The mode the free text is matched in was changed.
     *
     * The mode is stated by the surface, and it changes the question: the word
     * mode asks whether a record carries a word beginning with the term, the
     * contains mode asks whether the term occurs anywhere in it. The search is
     * asked again, and the state carries the mode, so the screen shows which
     * question the answer is the answer to.
     */
    private fun onModeChange(mode: SearchMode) {
        // The same mode again is not a new question: the pipeline deduplicates an
        // unchanged `SearchRequest`, so nothing would be asked and nothing would
        // ever lower the flag. Raising it here would leave a spinner over an
        // answer that has already arrived.
        if (mode == _mode.value) return
        // The mode is part of the question, so the answer has to be asked again —
        // and the screen has to know that it is waiting for it. Only a question
        // that will actually be run raises the flag: a blank query and one that
        // did not parse have no answer coming, and the flag is only ever lowered
        // by an answer. It is raised *before* the mode is written, so that no
        // observer can see the new question beside the previous answer with the
        // flag already down — that combination is the "no results for a query
        // that has not run" defect the flag exists to prevent.
        updateState { it.copy(isSearching = awaitsAnswer()) }
        _mode.value = mode
    }

    /**
     * The search is over: nothing is in flight, and there is no answer to show.
     *
     * The results are cleared as well as the flag. A query that cannot be run
     * has no answer, and the results of the previous query would be the answer
     * to a question the user is no longer asking.
     */
    private fun stopSearching() {
        updateState {
            it.copy(
                isSearching = false,
                results = SearchResults(emptyList(), emptyList(), emptyList(), emptyList()),
            )
        }
    }

    private fun onQueryChange(query: String) {
        _activeSavedSearchId.value = null

        if (query.isBlank()) {
            // The field's own text: the field wrote it, and the field already shows it.
            stopUnanswerable(_queryString.value.echoed(query))
            return
        }

        val parsed =
            try {
                parseQuery(query)
            } catch (e: com.singularity.todo.feature.search.query.QueryParseException) {
                // The query cannot be executed, so there is no answer to wait for:
                // the screen must not sit on a spinner for a query that will never
                // run. The error is reported by the event.
                stopUnanswerable(_queryString.value.echoed(query))
                vmScope.launch { emit(SearchUiEvent.QueryParseError(e.message, e.position)) }
                return
            } catch (e: Exception) {
                stopUnanswerable(_queryString.value.echoed(query))
                reportSearchError(e)
                return
            }

        // Try to derive a SimpleFilter; unsupported conditions → null. The null
        // is the documented signal, not an error — the query still runs.
        //
        // Every other failure keeps the surface it had when the mapper was
        // reached through the parser's `catch (Exception)`: it is reported as a
        // [SearchUiEvent.Error] and the query is not run. Narrowing the parser's
        // catch to [QueryParseException] must not narrow this one with it — the
        // mapper has its own failure modes, and `onIntent` is not a place to let
        // one escape.
        val filter =
            try {
                SimpleFilterMapper().fromQuery(parsed).getOrNull()
            } catch (_: UnsupportedSimpleFilterException) {
                null
            } catch (e: Exception) {
                stopUnanswerable(_queryString.value.echoed(query))
                reportSearchError(e)
                return
            }

        showQuestion(_queryString.value.echoed(query), parsed, filter)
    }

    /**
     * Puts a question on the screen.
     *
     * The pending flag is raised *before* the flows that carry the question are
     * written. An observer that saw the new query beside the previous answer
     * with the flag already down would draw that answer — or "no results" — for
     * a question that has not run, which is the defect the flag exists to
     * prevent. Raising it first leaves no such window: every state the screen
     * can observe carries the question and the pending flag together.
     *
     * A question identical to the one already on the screen raises nothing: the
     * pipeline deduplicates an unchanged request, so no answer would come and
     * the flag would never be lowered.
     */
    private fun showQuestion(
        text: FieldOwnedText,
        parsed: Query?,
        filter: SimpleFilter?,
    ) {
        val pending =
            isRunnable(text.text, parsed) &&
                !(text.text == _queryString.value.text && parsed == _parsedQuery.value)
        if (pending) updateState { it.copy(isSearching = true) }
        _queryString.value = text
        _parsedQuery.value = parsed
        _activeFilter.value = filter
    }

    /**
     * Shows a question that cannot be run, and stops waiting for it.
     *
     * No answer is coming, so no spinner is left behind, and the results of the
     * previous question are not left under the new one.
     */
    private fun stopUnanswerable(text: FieldOwnedText) {
        showQuestion(text, parsed = null, filter = null)
        stopSearching()
    }

    /**
     * Reports a failure that stopped a question from being asked or run.
     *
     * One spelling for the message, because the surface a failure reaches is part
     * of the promise the pending state makes: a question that cannot be run stops
     * waiting and says why, rather than leaving the spinner up or throwing out of
     * the intent's coroutine.
     */
    private fun reportSearchError(cause: Throwable) {
        vmScope.launch { emit(SearchUiEvent.Error("Search error: ${cause.message ?: "unknown"}")) }
    }

    /**
     * The filter sheet was applied, or the no-results state asked for the
     * structured constraints to be taken away.
     *
     * The filter *is* the executed query: it is turned back into a [Query] and
     * that query is what the pipeline runs. The path that used to accept a null
     * filter cleared the displayed filter and returned without touching the
     * parsed query — so the predicates stayed in force and the screen said "no
     * results" for a query that was still filtered. The null is gone; the
     * filter without its structured constraints is a filter like any other.
     */
    private fun onApplyFilter(filter: SimpleFilter) {
        _activeSavedSearchId.value = null
        // What the surface states before this intent, kept so the failure branch
        // can put it back: a filter that cannot be applied must not be left
        // standing as the one the screen says it is showing.
        val previousFilter = _activeFilter.value

        // Convert SimpleFilter back to Query for execution
        val queryResult = SimpleFilterMapper().toQuery(filter)
        queryResult.fold(
            onSuccess = { query ->
                // Keep _queryString as-is; raw text + filter coexist in state.
                // The flag is raised before the new question is written, so no
                // observer sees the new question beside the previous answer with
                // the flag already down. A filter that yields the question already
                // on screen raises nothing: the pipeline would not emit for it.
                if (query != _parsedQuery.value) updateState { it.copy(isSearching = true) }
                _parsedQuery.value = query
                _activeFilter.value = filter
            },
            onFailure = { e ->
                // The filter cannot be turned back into a query, so no question
                // is asked and none is answered. This is the same shape as a
                // query that does not parse, and it is answered the same way:
                // the flag is lowered, the results of the question the user is
                // no longer asking are cleared, the filter the surface states is
                // put back, and the failure is reported in the one spelling
                // `reportSearchError` gives it. Leaving the flag up here was the
                // one place the pending state promised an answer nobody owed.
                _activeFilter.value = previousFilter
                stopSearching()
                reportSearchError(e)
            },
        )
    }

    private fun onLoadSavedSearch(id: SavedSearchId) {
        vmScope.launch {
            val saved = savedSearchRepo.get(id)
            if (saved == null) {
                emit(SearchUiEvent.Error("Saved search not found"))
                return@launch
            }

            // A seed: the saved search's query came from outside the field, so the
            // field never produced it and takes it as it stands. It is written on
            // every path — the field has to show the query the saved search
            // carries, whether or not that query can run.
            val seeded = _queryString.value.seeded(saved.queryString)

            val parsed =
                try {
                    parseQuery(saved.queryString)
                } catch (e: com.singularity.todo.feature.search.query.QueryParseException) {
                    // The saved query cannot be executed, so there is no answer to
                    // wait for: the screen must not sit on a spinner for a query
                    // that will never run. The error is reported by the event.
                    _activeSavedSearchId.value = id
                    stopUnanswerable(seeded)
                    emit(SearchUiEvent.QueryParseError(e.message, e.position))
                    return@launch
                } catch (e: Exception) {
                    _activeSavedSearchId.value = id
                    stopUnanswerable(seeded)
                    reportSearchError(e)
                    return@launch
                }

            // The mapper's failure surface is the one `onQueryChange` keeps: an
            // unsupported condition means "no filter" and the query still runs,
            // every other failure is reported and the query is not run. A throwable
            // escaping here would escape the intent's coroutine instead of reaching
            // the screen as `SearchUiEvent.Error`.
            val filter =
                try {
                    SimpleFilterMapper().fromQuery(parsed).getOrNull()
                } catch (_: UnsupportedSimpleFilterException) {
                    null
                } catch (e: Exception) {
                    _activeSavedSearchId.value = id
                    stopUnanswerable(seeded)
                    reportSearchError(e)
                    return@launch
                }

            _activeSavedSearchId.value = id
            showQuestion(seeded, parsed, filter)
        }
    }

    private fun onSaveCurrentSearch(name: String) {
        vmScope.launch {
            val queryString =
                effectiveQueryText(
                    raw = _queryString.value.text,
                    executed = _parsedQuery.value,
                    activeFilter = _activeFilter.value,
                    parse = parseQuery,
                )
            val existingId = _activeSavedSearchId.value
            val now = clock.now()

            // Fetch once — avoid duplicate get() calls
            val existingEntity = existingId?.let { savedSearchRepo.get(it) }

            val savedSearch =
                SavedSearch(
                    id = existingEntity?.id ?: SavedSearchId.generate(),
                    userId = UserId.anonymous,
                    name = name,
                    queryString = queryString,
                    createdAt = existingEntity?.createdAt ?: now,
                    updatedAt = now,
                )

            savedSearchRepo.upsert(savedSearch).fold(
                onSuccess = { updated ->
                    _activeSavedSearchId.value = updated.id
                    emit(SearchUiEvent.SavedSuccessfully)
                },
                onFailure = { e ->
                    emit(SearchUiEvent.Error("Save failed: ${e.message ?: "unknown"}"))
                },
            )
        }
    }

    private fun onDeleteSavedSearch(id: SavedSearchId) {
        vmScope.launch {
            savedSearchRepo.delete(id).fold(
                onSuccess = {
                    if (_activeSavedSearchId.value == id) {
                        _activeSavedSearchId.value = null
                    }
                },
                onFailure = { e ->
                    emit(SearchUiEvent.Error("Delete failed: ${e.message ?: "unknown"}"))
                },
            )
        }
    }

    private fun onRenameSavedSearch(
        id: SavedSearchId,
        newName: String,
    ) {
        vmScope.launch {
            val existing =
                savedSearchRepo.get(id) ?: run {
                    emit(SearchUiEvent.Error("Saved search not found"))
                    return@launch
                }
            val updated = existing.copy(name = newName, updatedAt = clock.now())
            savedSearchRepo.upsert(updated).fold(
                onSuccess = {},
                onFailure = { e ->
                    emit(SearchUiEvent.Error("Rename failed: ${e.message ?: "unknown"}"))
                },
            )
        }
    }

    private fun onTogglePin(taskId: TaskId) {
        emitError("Pin failed", { msg -> SearchUiEvent.Error("Pin failed: $msg") }) {
            taskRepo.togglePinned(taskId)
        }
    }
}
