package com.singularity.todo.feature.recap.domain.usecase

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.RecapId
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.feature.recap.domain.logic.RecapComposer
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.model.RecapWrite
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import com.singularity.todo.feature.recap.domain.port.inRecapProfileScope
import kotlin.time.Clock

/**
 * Writes the recap of one period.
 *
 * A period that has been recapped is not recapped again: the recap of a closed
 * period is a record of that period, and a task completed today does not belong
 * to yesterday's record. So the use case reads the period first, and writes
 * nothing when the period already has its recap.
 *
 * The whole generation happens under one profile: the read of the stored recap,
 * the read of the facts and the write of the record are one operation, and one
 * operation is about one profile.
 */
class GenerateRecapUseCase(
    private val activity: RecapActivitySource,
    private val repository: RecapRepository,
    private val clock: Clock,
    private val currentUser: CurrentUserContext,
) {
    /**
     * The recap of the period, written if the period did not have one.
     *
     * @return what the write did — the recap that was written, or the one that
     *   was already there.
     */
    suspend operator fun invoke(
        period: RecapPeriod,
        window: RecapWindow,
    ): Result<RecapWrite> =
        runCatchingCancellable {
            currentUser.inRecapProfileScope {
                val existing = repository.find(period, window)
                if (existing != null) {
                    RecapWrite.Existing(existing)
                } else {
                    val facts = activity.activityFor(window)
                    val recap =
                        RecapComposer.compose(
                            id = RecapId.generate(),
                            period = period,
                            window = window,
                            generatedAt = clock.now(),
                            activity = facts,
                        )
                    repository.save(recap).getOrThrow()
                }
            }
        }
}
