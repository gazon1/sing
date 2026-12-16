package com.singularity.todo.feature.agenda.domain.selector

import com.singularity.todo.feature.agenda.domain.model.RelativeBucket
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskStatus
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Every selector has a meaning the presentation layer can put into words.
 *
 * The description a user reads is a rendering of the selector's *meaning*, and
 * the meaning is decided in one place — so that the section a user adds and the
 * words that describe it cannot drift apart. This test holds that place to its
 * part: every one of the nineteen selector kinds says what it is, and says it
 * with the data it holds.
 *
 * The words themselves are the bundle's, and they are checked in the bundle
 * tests and in the Compose UI tests; what is checked here is that there is
 * something for them to render.
 */
@Tag("fast")
class SelectorSemanticTest {
    @Test
    fun `a date bucket says which bucket it is`() {
        assertEquals(
            SelectorSemantic.DateBucket(RelativeBucket.Today),
            Selector.DateBucket(RelativeBucket.Today).semantic,
        )
    }

    @Test
    fun `a date range says its bounds`() {
        assertEquals(
            SelectorSemantic.DateRange(LocalDate(2026, 1, 1), LocalDate(2026, 1, 31)),
            Selector.DateRange(LocalDate(2026, 1, 1), LocalDate(2026, 1, 31)).semantic,
        )
    }

    @Test
    fun `statuses say which statuses they are`() {
        assertEquals(
            SelectorSemantic.Statuses(setOf(TaskStatus.Active, TaskStatus.Completed)),
            Selector.Statuses(setOf(TaskStatus.Active, TaskStatus.Completed)).semantic,
        )
    }

    @Test
    fun `priorities say which levels and which direction`() {
        assertEquals(
            SelectorSemantic.Priorities(setOf(TaskPriority.High), atMost = false),
            Selector.Priorities(setOf(TaskPriority.High), atMost = false).semantic,
        )
    }

    @Test
    fun `tags say how many and whether all of them are needed`() {
        assertEquals(
            SelectorSemantic.Tags(count = 2, matchAll = true),
            Selector.Tags(setOf(TagId("a"), TagId("b")), matchAll = true).semantic,
        )
        assertEquals(
            SelectorSemantic.Tags(count = 1, matchAll = false),
            Selector.Tags(setOf(TagId("a")), matchAll = false).semantic,
        )
    }

    @Test
    fun `projects say how many`() {
        assertEquals(
            SelectorSemantic.Projects(count = 2),
            Selector.Projects(setOf(ProjectId("a"), ProjectId("b"))).semantic,
        )
    }

    @Test
    fun `the simple selectors say what they are`() {
        assertEquals(SelectorSemantic.Pinned, Selector.Pinned.semantic)
        assertEquals(SelectorSemantic.Completed, Selector.Completed.semantic)
        assertEquals(SelectorSemantic.Overdue, Selector.Overdue.semantic)
        assertEquals(SelectorSemantic.Blocked, Selector.Blocked.semantic)
        assertEquals(SelectorSemantic.FollowUp, Selector.FollowUp.semantic)
        assertEquals(SelectorSemantic.Stagnant, Selector.Stagnant().semantic)
        assertEquals(SelectorSemantic.Anything, Selector.Anything.semantic)
    }

    @Test
    fun `a workflow state says which state it is`() {
        assertEquals(
            SelectorSemantic.WorkflowState(TaskWorkflowState.InProgress),
            Selector.WorkflowState(TaskWorkflowState.InProgress).semantic,
        )
    }

    @Test
    fun `a pattern says the pattern the user typed`() {
        assertEquals(
            SelectorSemantic.Regexp("meeting|review"),
            Selector.Regexp("meeting|review").semantic,
        )
    }

    @Test
    fun `the composite selectors say their children`() {
        val child = Selector.Overdue
        assertEquals(
            SelectorSemantic.AllOf(listOf(SelectorSemantic.Overdue)),
            Selector.AllOf(listOf(child)).semantic,
        )
        assertEquals(
            SelectorSemantic.AnyOf(listOf(SelectorSemantic.Overdue)),
            Selector.AnyOf(listOf(child)).semantic,
        )
        assertEquals(
            SelectorSemantic.Not(SelectorSemantic.Overdue),
            Selector.Not(child).semantic,
        )
    }

    @Test
    fun `a work block says its bounds`() {
        assertEquals(
            SelectorSemantic.TimeOfDay(minStartMinutes = 540, maxEndMinutes = 720),
            Selector.TimeOfDay(540, 720).semantic,
        )
    }

    /** Every kind of selector is covered: a new one without a meaning would not compile. */
    @Test
    fun `every selector kind has a meaning`() {
        val semantics =
            listOf(
                Selector.DateBucket(RelativeBucket.Today),
                Selector.DateRange(LocalDate(2026, 1, 1), LocalDate(2026, 1, 2)),
                Selector.Statuses(setOf(TaskStatus.Active)),
                Selector.Priorities(setOf(TaskPriority.High)),
                Selector.Tags(setOf(TagId("a"))),
                Selector.Projects(setOf(ProjectId("a"))),
                Selector.Pinned,
                Selector.Completed,
                Selector.Overdue,
                Selector.Blocked,
                Selector.WorkflowState(TaskWorkflowState.Open),
                Selector.FollowUp,
                Selector.Stagnant(),
                Selector.Regexp("x"),
                Selector.AllOf(listOf(Selector.Overdue)),
                Selector.AnyOf(listOf(Selector.Overdue)),
                Selector.Not(Selector.Overdue),
                Selector.Anything,
                Selector.TimeOfDay(0, 1439),
            )
        assertEquals(19, semantics.size, "the selector catalogue has grown or shrunk — say so here")
        semantics.forEach { selector ->
            assertIs<SelectorSemantic>(selector.semantic, "a selector without a meaning")
        }
    }
}
