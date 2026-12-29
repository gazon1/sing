package com.singularity.todo.feature.recap.data

import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.recap.domain.model.CompletedTaskFact
import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource

/**
 * The Room-backed [RecapActivitySource].
 *
 * Every read is scoped to the current profile: the recap is a statement about
 * one person's work, and a query that read another profile's rows would put
 * another person's week on this screen.
 */
class RecapActivitySourceImpl(private val dao: RecapActivityDao, private val currentUser: ProfileAwareCurrentUser) :
    RecapActivitySource {
    override suspend fun activityFor(window: RecapWindow): RecapActivity {
        val userId = currentUser.scopedUserId.value.value
        val startMs = window.start.toEpochMilliseconds()
        val endMs = window.end.toEpochMilliseconds()
        val tasks = dao.completedTasks(userId, startMs, endMs, HIGHLIGHT_LIMIT)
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

    private companion object {
        /** How many completed tasks the activity carries; the count is a separate query. */
        const val HIGHLIGHT_LIMIT = 50

        /** A minute of tracked time, in milliseconds. */
        const val MILLIS_PER_MINUTE = 60_000L
    }
}
