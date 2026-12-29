package com.singularity.todo.feature.recap.domain.port

import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapWindow

/**
 * What the user did inside a window.
 *
 * The port is the seam between the recap and the tables it reads: the recap
 * asks for the facts of a period and does not care where they come from.
 */
interface RecapActivitySource {
    /** The facts of the window, as they are now. */
    suspend fun activityFor(window: RecapWindow): RecapActivity
}
