package com.singularity.todo.feature.recap.domain.port

import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import kotlinx.coroutines.flow.Flow

/**
 * The period the recaps are read in.
 *
 * The choice belongs to the user and survives the process: a device that is
 * restarted reads the same period it read yesterday.
 */
interface RecapSettingsRepository {
    /** The period the recaps are read in. The week, unless the user says otherwise. */
    val period: Flow<RecapPeriod>

    /** Reads the recaps of another period from now on. */
    suspend fun setPeriod(period: RecapPeriod)
}
