package com.singularity.todo.feature.recap.data

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.feature.recap.domain.logic.RecapComposer
import com.singularity.todo.feature.recap.domain.model.CompletedTaskFact
import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource
import com.singularity.todo.feature.recap.domain.port.RecapProfileScope
import kotlin.coroutines.coroutineContext

/**
 * The Room-backed [RecapActivitySource].
 *
 * Every read is scoped to the current profile: the recap is a statement about
 * one person's work, and a query that read another profile's rows would put
 * another person's week on this screen.
 */
class RecapActivitySourceImpl(private val dao: RecapActivityDao, private val currentUser: CurrentUserContext) :
    RecapActivitySource {
    override suspend fun activityFor(window: RecapWindow): RecapActivity {
        val userId = scopedUserId().value
        val startMs = window.start.toEpochMilliseconds()
        val endMs = window.end.toEpochMilliseconds()
        val tasks = dao.completedTasks(userId, startMs, endMs, RecapComposer.MAX_HIGHLIGHTS)
        return RecapActivity(
            completedTasks =
                tasks.map { row ->
                    CompletedTaskFact(
                        title = row.title,
                        projectName = row.projectName,
                    )
                },
            tasksCompleted = dao.completedCount(userId, startMs, endMs),
            notesCreated = dao.notesCreated(userId, startMs, endMs),
            trackedMinutes = (dao.trackedMillis(userId, startMs, endMs) / MILLIS_PER_MINUTE).toInt(),
        )
    }

    /**
     * The profile this operation belongs to.
     *
     * The scope of the operation wins over the identity of the moment: the
     * facts of a period are read for one profile, and a profile that changes
     * while they are being read does not turn them into another profile's facts.
     */
    private suspend fun scopedUserId(): UserId =
        coroutineContext[RecapProfileScope]?.scopedUserId ?: currentUser.scopedUserId.value

    private companion object {
        /** A minute of tracked time, in milliseconds. */
        const val MILLIS_PER_MINUTE = 60_000L
    }
}
