package com.singularity.todo.feature.recap.domain.logic

import com.singularity.todo.core.ids.RecapId
import com.singularity.todo.feature.recap.domain.model.CompletedTaskFact
import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * The recap a period becomes.
 *
 * Two properties matter and they pull in opposite directions: the recap counts
 * everything the period held, and it names only a few of the tasks. The count
 * is the fact; the list is the illustration, and a list that runs off the
 * screen takes the rest of the recap with it.
 */
@Tag("fast")
class RecapComposerTest {
    private val window =
        RecapWindow(
            Instant.parse("2026-03-09T00:00:00Z"),
            Instant.parse("2026-03-10T00:00:00Z"),
        )
    private val generatedAt = Instant.parse("2026-03-10T07:00:00Z")

    private fun activity(
        completed: List<String> = emptyList(),
        tasksCompleted: Int = completed.size,
        notesCreated: Int = 0,
        trackedMinutes: Int = 0,
    ) = RecapActivity(
        completedTasks = completed.map { title -> CompletedTaskFact(title = title, projectName = null) },
        tasksCompleted = tasksCompleted,
        notesCreated = notesCreated,
        trackedMinutes = trackedMinutes,
    )

    @Test
    fun `the recap carries the counts of the period`() {
        val recap =
            RecapComposer.compose(
                id = RecapId("r1"),
                period = RecapPeriod.Day,
                window = window,
                generatedAt = generatedAt,
                activity =
                    activity(
                        completed = listOf("A", "B"),
                        tasksCompleted = 7,
                        notesCreated = 3,
                        trackedMinutes = 45,
                    ),
            )

        assertEquals(7, recap.tasksCompleted, "the count is the recap's own, not the list's length")
        assertEquals(3, recap.notesCreated)
        assertEquals(45, recap.minutesTracked)
    }

    @Test
    fun `the recap names the tasks the period held`() {
        val recap =
            RecapComposer.compose(
                id = RecapId("r1"),
                period = RecapPeriod.Day,
                window = window,
                generatedAt = generatedAt,
                activity = activity(completed = listOf("A", "B")),
            )

        assertEquals(listOf("A", "B"), recap.highlights)
    }

    @Test
    fun `a day with many completions names only the first few`() {
        val completed = (1..40).map { index -> "Task " + index }
        val recap =
            RecapComposer.compose(
                id = RecapId("r1"),
                period = RecapPeriod.Day,
                window = window,
                generatedAt = generatedAt,
                activity = activity(completed = completed, tasksCompleted = 40),
            )

        assertEquals(
            RecapComposer.MAX_HIGHLIGHTS,
            recap.highlights.size,
            "the list is the illustration; the count is the fact",
        )
        assertEquals(completed.take(RecapComposer.MAX_HIGHLIGHTS), recap.highlights)
    }

    @Test
    fun `an empty period is a recap with nothing in it`() {
        val recap =
            RecapComposer.compose(
                id = RecapId("r1"),
                period = RecapPeriod.Day,
                window = window,
                generatedAt = generatedAt,
                activity = activity(),
            )

        assertEquals(0, recap.tasksCompleted)
        assertEquals(emptyList(), recap.highlights)
    }
}
