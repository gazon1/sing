package com.singularity.todo.feature.agenda.domain

import com.singularity.todo.feature.agenda.domain.logic.AgendaEvaluator
import com.singularity.todo.feature.agenda.domain.model.AgendaDefinition
import com.singularity.todo.feature.agenda.domain.model.DateGrouping
import com.singularity.todo.feature.agenda.domain.model.RelativeBucket
import com.singularity.todo.feature.agenda.domain.model.RenderedSection
import com.singularity.todo.feature.agenda.domain.model.Section
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import kotlinx.datetime.plus
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The group closure as the agenda renders it: the rows of a section stand
 * together, and a row carries the depth it sits at in its group.
 */
@Tag("fast")
class AgendaGroupClosureEvaluatorTest {
    private val today: LocalDate = LocalDate(2026, Month.SEPTEMBER, 16)

    private val definition =
        AgendaDefinition(
            title = "Today",
            sections =
                listOf(
                    Section(
                        id = "today",
                        name = "Today",
                        selector = Selector.DateBucket(RelativeBucket.Today),
                    ),
                ),
        )

    @Test
    fun `a parent and its child stand together, and the child is one level down`() {
        val sections =
            evaluate(
                listOf(
                    task("child", "Wash the dishes", parent = "parent"),
                    task("parent", "Clean the kitchen", parent = null),
                ),
            )

        val rows = sections.single().tasks
        assertEquals(listOf("parent", "child"), rows.map { it.task.id.value })
        assertEquals(listOf(0, 1), rows.map { it.depth })
    }

    @Test
    fun `a child whose parent is in another section is not indented`() {
        // The parent is due tomorrow, so it is in the tomorrow section and the
        // child stands on its own in today's.
        val sections =
            evaluate(
                listOf(
                    task("child", "Wash the dishes", parent = "parent"),
                    task("parent", "Clean the kitchen", parent = null, dueDate = today.plus(1, DateTimeUnit.DAY)),
                ),
            )

        val rows = sections.single().tasks
        assertEquals(listOf("child"), rows.map { it.task.id.value })
        assertEquals(listOf(0), rows.map { it.depth })
    }

    @Test
    fun `a child in another date group is not indented under a parent that is not there`() {
        // The section is split into one group per day, and the parent falls into
        // tomorrow's group while the child falls into today's. The child must
        // stand on its own: there is no row above it to be nested under.
        val sections =
            evaluate(
                listOf(
                    task("child", "Wash the dishes", parent = "parent"),
                    task("parent", "Clean the kitchen", parent = null, dueDate = today.plus(1, DateTimeUnit.DAY)),
                ),
                definition =
                    AgendaDefinition(
                        title = "Upcoming",
                        sections =
                            listOf(
                                Section(
                                    id = "upcoming",
                                    name = "Upcoming",
                                    selector =
                                        Selector.DateRange(
                                            from = today,
                                            to = today.plus(1, DateTimeUnit.DAY),
                                        ),
                                    groupBy = DateGrouping.Day,
                                ),
                            ),
                    ),
            )

        assertEquals(2, sections.size, "the section must split into one group per day")
        val todaySection = sections.first { it.tasks.any { row -> row.task.id.value == "child" } }
        val tomorrowSection = sections.first { it.tasks.any { row -> row.task.id.value == "parent" } }

        assertEquals(listOf(0), todaySection.tasks.map { it.depth })
        assertEquals(listOf(0), tomorrowSection.tasks.map { it.depth })
    }

    private fun evaluate(
        tasks: List<Task>,
        definition: AgendaDefinition = this.definition,
    ): List<RenderedSection> =
        AgendaEvaluator.evaluate(
            tasks = tasks,
            definition = definition,
            today = today,
            now = kotlin.time.Instant.fromEpochMilliseconds(0),
        )

    private fun task(
        id: String,
        title: String,
        parent: String?,
        dueDate: LocalDate = today,
    ): Task =
        Task(
            id = TaskId(id),
            title = title,
            dueDate = dueDate,
            parentTaskId = parent?.let { TaskId(it) },
            createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            userId =
                com.singularity.todo.core.ids
                    .UserId("test-user"),
        )
}
