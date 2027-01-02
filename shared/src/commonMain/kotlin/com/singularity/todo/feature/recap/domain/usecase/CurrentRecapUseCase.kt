package com.singularity.todo.feature.recap.domain.usecase

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.RecapId
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.feature.recap.domain.logic.RecapComposer
import com.singularity.todo.feature.recap.domain.logic.RecapWindows
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource
import com.singularity.todo.feature.recap.domain.port.inRecapProfileScope
import kotlin.time.Clock

/**
 * The recap of the period the user is living in.
 *
 * It is not written: the period has not closed, and a record of a day that is
 * still happening would be wrong the moment the next task is completed. The
 * screen shows it as what it is — the period so far.
 */
class CurrentRecapUseCase(
    private val activity: RecapActivitySource,
    private val clock: Clock,
    private val timeZone: TimeZoneProvider,
    private val currentUser: CurrentUserContext,
) {
    /** The facts of the running period, or a failure when they cannot be read. */
    suspend operator fun invoke(period: RecapPeriod): Result<Recap> =
        runCatchingCancellable {
            currentUser.inRecapProfileScope {
                val zone = timeZone.current()
                val window = RecapWindows.windowOf(period, todayAt(clock, zone), zone)
                RecapComposer.compose(
                    id = RecapId.generate(),
                    period = period,
                    window = window,
                    generatedAt = clock.now(),
                    activity = activity.activityFor(window),
                )
            }
        }
}
