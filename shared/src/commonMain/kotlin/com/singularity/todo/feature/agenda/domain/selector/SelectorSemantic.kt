package com.singularity.todo.feature.agenda.domain.selector

import com.singularity.todo.feature.agenda.domain.model.RelativeBucket
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskStatus
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import kotlinx.datetime.LocalDate

/**
 * What a [Selector] means, said without words.
 *
 * A selector is a rule; a rule has to be *shown* to a person, and the words a
 * person reads are the bundle's words. So the meaning and the wording are two
 * different things, and this type is the meaning: the shape of the rule with
 * the data it holds and no language attached.
 *
 * The presentation layer turns a semantic into text — in the language the app
 * is in — and the domain turns it into the English text a saved section is
 * named with. Both read the same semantic, so neither can drift from the rule
 * they are describing.
 *
 * The variants mirror the [Selector] variants one for one: every selector has a
 * semantic, and every semantic has a word in the bundle. A new selector that
 * had no semantic would not compile, and a new semantic with no word would not
 * compile either — that is what makes the mapping exhaustive rather than
 * hopeful.
 *
 * @see Selector.semantic
 * @see SelectorDescriptor
 */
sealed interface SelectorSemantic {
    /** Tasks bucketed by a relative date period. */
    data class DateBucket(val bucket: RelativeBucket) : SelectorSemantic

    /** Tasks due inside an inclusive date range. */
    data class DateRange(val from: LocalDate, val to: LocalDate) : SelectorSemantic

    /** Tasks filtered by completion status. */
    data class Statuses(val statuses: Set<TaskStatus>) : SelectorSemantic

    /** Tasks filtered by priority, at most or not at the listed levels. */
    data class Priorities(val priorities: Set<TaskPriority>, val atMost: Boolean) : SelectorSemantic

    /** Tasks carrying the given tags — all of them, or any one of them. */
    data class Tags(val count: Int, val matchAll: Boolean) : SelectorSemantic

    /** Tasks belonging to the given projects. */
    data class Projects(val count: Int) : SelectorSemantic

    /** Pinned (starred) tasks. */
    data object Pinned : SelectorSemantic

    /** Completed tasks. */
    data object Completed : SelectorSemantic

    /** Tasks past their due date and still open. */
    data object Overdue : SelectorSemantic

    /** Tasks blocked by an unfinished dependency. */
    data object Blocked : SelectorSemantic

    /** Tasks the user claimed a workflow state for. */
    data class WorkflowState(val state: TaskWorkflowState) : SelectorSemantic

    /** Tasks that follow up on another task. */
    data object FollowUp : SelectorSemantic

    /** Undated, idle tasks. */
    data object Stagnant : SelectorSemantic

    /** Tasks whose title matches the user's own regular expression. */
    data class Regexp(val query: String) : SelectorSemantic

    /** Every child has to match. */
    data class AllOf(val children: List<SelectorSemantic>) : SelectorSemantic

    /** At least one child has to match. */
    data class AnyOf(val children: List<SelectorSemantic>) : SelectorSemantic

    /** The child must not match. */
    data class Not(val child: SelectorSemantic) : SelectorSemantic

    /** Every task. */
    data object Anything : SelectorSemantic

    /** Tasks due inside a window of the day, in minutes from midnight. */
    data class TimeOfDay(val minStartMinutes: Int, val maxEndMinutes: Int) : SelectorSemantic
}

/**
 * The meaning of this selector — the single algorithm that reads a rule.
 *
 * Every description of a selector, in every language, is a rendering of what
 * this returns. A second algorithm could only disagree with it, and a
 * disagreement would show up as a section that says one thing and does another.
 *
 * @see SelectorSemantic
 */
val Selector.semantic: SelectorSemantic
    get() =
        when (this) {
            is Selector.DateBucket -> SelectorSemantic.DateBucket(bucket)
            is Selector.DateRange -> SelectorSemantic.DateRange(from, to)
            is Selector.Statuses -> SelectorSemantic.Statuses(statuses)
            is Selector.Priorities -> SelectorSemantic.Priorities(priorities, atMost)
            is Selector.Tags -> SelectorSemantic.Tags(ids.size, matchAll)
            is Selector.Projects -> SelectorSemantic.Projects(ids.size)
            is Selector.Pinned -> SelectorSemantic.Pinned
            is Selector.Completed -> SelectorSemantic.Completed
            is Selector.Overdue -> SelectorSemantic.Overdue
            is Selector.Blocked -> SelectorSemantic.Blocked
            is Selector.WorkflowState -> SelectorSemantic.WorkflowState(state)
            is Selector.FollowUp -> SelectorSemantic.FollowUp
            is Selector.Stagnant -> SelectorSemantic.Stagnant
            is Selector.Regexp -> SelectorSemantic.Regexp(query)
            is Selector.AllOf -> SelectorSemantic.AllOf(children.map { it.semantic })
            is Selector.AnyOf -> SelectorSemantic.AnyOf(children.map { it.semantic })
            is Selector.Not -> SelectorSemantic.Not(child.semantic)
            is Selector.Anything -> SelectorSemantic.Anything
            is Selector.TimeOfDay -> SelectorSemantic.TimeOfDay(minStartMinutes, maxEndMinutes)
        }
