package com.singularity.todo.feature.recap.data

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/**
 * The Room-backed [RecapRepository].
 *
 * The recaps are scoped to the current profile: [ProfileAwareCurrentUser] answers
 * the user, and a profile switch re-subscribes the read with the new one. A
 * device with two profiles therefore shows each of them its own weeks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecapRepositoryImpl(private val dao: RecapDao, private val currentUser: ProfileAwareCurrentUser) :
    RecapRepository {
    override fun watchRecaps(): Flow<List<Recap>> =
        currentUser.scopedUserId.flatMapLatest { userId ->
            dao.watchAll(userId.value).map { rows -> rows.mapNotNull { row -> row.toDomain() } }
        }

    override suspend fun find(
        period: RecapPeriod,
        window: RecapWindow,
    ): Recap? {
        val userId = currentUser.scopedUserId.value
        return dao
            .find(
                userId = userId.value,
                period = period.wireName,
                periodStart = window.start.toEpochMilliseconds(),
            )?.toDomain()
    }

    override suspend fun save(recap: Recap): Result<Unit> =
        runCatchingCancellable {
            val userId = currentUser.scopedUserId.value
            dao.insert(recap.toEntity(userId.value))
        }
}
