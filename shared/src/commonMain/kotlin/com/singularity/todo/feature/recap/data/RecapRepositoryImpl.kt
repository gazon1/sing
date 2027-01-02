package com.singularity.todo.feature.recap.data

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.model.RecapWrite
import com.singularity.todo.feature.recap.domain.port.RecapProfileScope
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.coroutines.coroutineContext

/**
 * The Room-backed [RecapRepository].
 *
 * The recaps are scoped to the current profile: [CurrentUserContext] answers the
 * user, and a profile switch re-subscribes the read with the new one. A device
 * with two profiles therefore shows each of them its own weeks.
 *
 * The subscription follows the *live* identity and not the cached one: the
 * cached identity is corrected a dispatch later, so a subscription that starts
 * right after a profile switch would watch the profile the user just left.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecapRepositoryImpl(private val dao: RecapDao, private val currentUser: CurrentUserContext) :
    RecapRepository {
    override fun watchRecaps(): Flow<List<Recap>> =
        currentUser.observeForCurrentUser { userId ->
            dao.watchAll(userId.value).map { rows -> rows.mapNotNull { row -> row.toDomain() } }
        }

    override suspend fun find(
        period: RecapPeriod,
        window: RecapWindow,
    ): Recap? {
        val userId = scopedUserId()
        return dao
            .find(
                userId = userId.value,
                period = period.wireName,
                periodStart = window.start.toEpochMilliseconds(),
            )?.toDomain()
    }

    override suspend fun save(recap: Recap): Result<RecapWrite> =
        runCatchingCancellable {
            val userId = scopedUserId()
            val rowId = dao.insert(recap.toEntity(userId.value))
            if (rowId == CONFLICT) {
                // The period already had its recap. The first write is the
                // record, so this one does not rewrite it: the recap that is
                // there is the answer to the operation.
                val existing =
                    dao
                        .find(
                            userId = userId.value,
                            period = recap.period.wireName,
                            periodStart = recap.window.start.toEpochMilliseconds(),
                        )?.toDomain()
                RecapWrite.Existing(existing ?: recap)
            } else {
                RecapWrite.Written(recap)
            }
        }

    /**
     * The profile this operation belongs to.
     *
     * The scope of the operation wins over the identity of the moment: the
     * operation is about one profile, and a profile that changes while it runs
     * does not move it to another one.
     */
    private suspend fun scopedUserId(): UserId =
        coroutineContext[RecapProfileScope]?.scopedUserId ?: currentUser.scopedUserId.value

    private companion object {
        /** What the database says when the row was not written: the period had one. */
        const val CONFLICT = -1L
    }
}
