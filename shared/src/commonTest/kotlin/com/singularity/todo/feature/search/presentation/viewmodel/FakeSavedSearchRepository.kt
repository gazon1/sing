package com.singularity.todo.feature.search.presentation.viewmodel

import com.singularity.todo.feature.search.domain.SavedSearch
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.feature.search.domain.port.SavedSearchRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

/**
 * In-memory [SavedSearchRepository] for [SearchViewModel] tests.
 *
 * Only implements what the VM touches; the rest throws so a test that
 * accidentally depends on an unimplemented method fails loudly.
 *
 * It lives in its own file because it is a fake of a domain port, not part of
 * the test that happens to use it: the test file was already at the size
 * limit, and a fake shared by several tests should not belong to one of them.
 */
internal class FakeSavedSearchRepository : SavedSearchRepository {
    private val searches = MutableStateFlow<List<SavedSearch>>(emptyList())
    val allSavedSearches: List<SavedSearch> get() = searches.value

    fun seedSavedSearch(search: SavedSearch) {
        searches.value = searches.value + search
    }

    fun clear() {
        searches.value = emptyList()
    }

    override fun observeAll(): Flow<List<SavedSearch>> = searches

    override suspend fun currentUserId(): String = "user-a"

    override suspend fun get(id: SavedSearchId): SavedSearch? = searches.value.find { it.id == id }

    override suspend fun upsert(search: SavedSearch): Result<SavedSearch> {
        searches.value = searches.value.filterNot { it.id == search.id } + search
        return Result.success(search)
    }

    override suspend fun delete(id: SavedSearchId): Result<Unit> {
        searches.value = searches.value.filterNot { it.id == id }
        return Result.success(Unit)
    }

    override suspend fun findByNameForUser(
        userId: String,
        name: String,
    ): SavedSearch? = searches.value.find { it.name == name }

    override fun observe(id: SavedSearchId): Flow<SavedSearch?> =
        searches.let { flow -> flowOf(flow.value.find { it.id == id }) }
}
