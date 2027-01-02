package com.singularity.todo.feature.recap.domain.logic

import com.singularity.todo.core.ids.RecapId
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import kotlin.time.Instant

/**
 * Builds a recap out of the facts of a period.
 *
 * Pure: the same facts and the same window always produce the same recap, and
 * the composer holds no state of its own. That is what makes a recap
 * reproducible — the tests can say what a period becomes without a database.
 */
object RecapComposer {
    /**
     * How many completed tasks a recap names.
     *
     * The count is the recap's; the list is the illustration. A day with forty
     * completions says forty, and shows the last five — the list that runs off
     * the screen takes the rest of the recap with it.
     */
    const val MAX_HIGHLIGHTS = 5

    /** The recap of the period [window] covers, made of the facts [activity] holds. */
    fun compose(
        id: RecapId,
        period: RecapPeriod,
        window: RecapWindow,
        generatedAt: Instant,
        activity: RecapActivity,
    ): Recap =
        Recap(
            id = id,
            period = period,
            window = window,
            generatedAt = generatedAt,
            tasksCompleted = activity.tasksCompleted,
            notesCreated = activity.notesCreated,
            minutesTracked = activity.trackedMinutes,
            highlights = activity.completedTasks.take(MAX_HIGHLIGHTS).map { it.title },
        )
}
