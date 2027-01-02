package com.singularity.todo.feature.recap.domain.port

import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.model.RecapWrite
import kotlinx.coroutines.flow.Flow

/**
 * The recaps that have been written.
 *
 * The recaps of the current profile. The repository reads the profile itself —
 * a caller must not pass a user id — because the recaps of one profile are not
 * the recaps of another, and a device with two profiles on it must not show one
 * profile's weeks to the other.
 *
 * The profile it reads is the one the operation belongs to: an operation that
 * pins a profile (see [RecapProfileScope]) is read and written under that
 * profile, and an operation that pins none is read under the profile that is
 * active at the moment of the read.
 */
interface RecapRepository {
    /** Every recap of the current profile, newest period first. */
    fun watchRecaps(): Flow<List<Recap>>

    /** The recap of one period, or null when that period has not been recapped. */
    suspend fun find(
        period: RecapPeriod,
        window: RecapWindow,
    ): Recap?

    /**
     * Writes the recap of a period.
     *
     * The period of a closed recap holds one recap: the write that comes second
     * does not rewrite the one that came first, and it is told that the period
     * already has its recap.
     */
    suspend fun save(recap: Recap): Result<RecapWrite>
}
