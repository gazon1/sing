package com.singularity.todo.feature.recap.domain.usecase

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.feature.recap.domain.logic.RecapWindows
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWrite
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import com.singularity.todo.feature.recap.domain.port.inRecapProfileScope
import kotlin.time.Clock

/**
 * Makes sure every closed period has its recap.
 *
 * This is where "periodical" happens: the recaps of the periods that have
 * closed are written when the user reads them, and the period that is still
 * running is not among them. The work is bounded — a device that was off for a
 * month does not write a month of recaps at once — and a period that already
 * has its recap is left alone.
 */
class EnsureRecapsUseCase(
    private val generate: GenerateRecapUseCase,
    private val repository: RecapRepository,
    private val clock: Clock,
    private val timeZone: TimeZoneProvider,
    private val currentUser: CurrentUserContext,
) {
    /**
     * Writes the recaps of the closed periods that have none.
     *
     * @return how many recaps were written.
     */
    suspend operator fun invoke(
        period: RecapPeriod,
        limit: Int = period.catchUpLimit,
    ): Result<Int> =
        runCatchingCancellable {
            currentUser.inRecapProfileScope {
                val zone = timeZone.current()
                val today = todayAt(clock, zone)
                var written = 0
                RecapWindows
                    .closedWindows(period, today, zone, limit)
                    .forEach { window ->
                        if (repository.find(period, window) == null) {
                            // The period is only counted when this catch-up wrote
                            // it: a period that somebody else wrote in the
                            // meantime is written, but not by us.
                            if (generate(period, window).getOrThrow() is RecapWrite.Written) {
                                written++
                            }
                        }
                    }
                written
            }
        }
}
