package com.singularity.todo.feature.agenda.domain.selector

import com.singularity.todo.feature.agenda.domain.model.RelativeBucket
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskStatus
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState

/**
 * The kind of section the editor offers — what the user picks, before its
 * parameters are chosen.
 *
 * A [SelectorTemplate] is a *kind*, not a sentence. The sentence belongs to the
 * bundle: the editor shows "By tag" in English and "По тегу" in Russian, and
 * the bundle is the only place that knows both. What the domain holds is the
 * kind, so the picker can say it in the language the app is in without the
 * domain knowing what a language is.
 *
 * The enum is exhaustive on purpose: the presentation layer maps every kind to
 * a word, and a kind added here without a word would not compile there. A new
 * section type cannot slip past the translation.
 *
 * @see SelectorTemplate.kind
 */
enum class SelectorTemplateKind {
    ActiveTasks,
    CompletedTasks,
    DueToday,
    Overdue,
    NoDate,
    ThisWeek,
    NextWeek,
    InProgress,
    NextUp,
    NoState,
    Blocked,
    FollowUps,
    ByTag,
    ByProject,
    ByPriority,
    ByStatus,
    ByTextPattern,
    ByDateRange,
}

/**
 * A section type the editor can offer, before its parameters are chosen.
 *
 * A [Selector] like Selector.Tags(ids = …) is meaningless without those ids —
 * an empty set matches nothing, so a section built from one renders as a
 * permanently empty header. That is why the editor could not offer these types at
 * all: it had a way to pick a *kind* of section but no way to pick the *values*.
 *
 * So the editor picks a [SelectorTemplate] first, and only templates that
 * [requiresParameters] open a second step where the user chooses values. The
 * result is a concrete [Selector] via [resolve].
 *
 * This is a pure domain type with no UI and no repositories: the options come
 * from the ViewModel, the resolution happens here, and both are testable
 * without a device. It holds no words either: the word for a template is the
 * bundle's, and [kind] is what says which word.
 */
sealed interface SelectorTemplate {
    /** What this template is — the thing the editor names in the bundle's words. */
    val kind: SelectorTemplateKind

    /**
     * Whether picking this template has to open a value picker.
     *
     * False for templates that are fully determined by their type — a date
     * bucket has no free parameters. Those add the section immediately.
     */
    val requiresParameters: Boolean

    /**
     * Builds the concrete selector from the ids the user chose.
     *
     * @param chosenIds raw ids from the option list. An empty selection resolves
     *   to `null` so the UI can refuse to add a section that would match nothing
     *   — Selector.Tags(emptySet()) matches no task, and a section header that
     *   can never have content is worse than not offering it.
     */
    fun resolve(chosenIds: Set<String>): Selector?

    /** Fixed types — picking one adds the section with no second step. */
    data class Fixed(override val kind: SelectorTemplateKind, val selector: Selector) : SelectorTemplate {
        override val requiresParameters: Boolean = false

        override fun resolve(chosenIds: Set<String>): Selector = selector
    }

    /** Tags: any of the chosen tags (matchAny, the default). */
    data class ByTags(val matchAll: Boolean = false) : SelectorTemplate {
        override val kind: SelectorTemplateKind = SelectorTemplateKind.ByTag
        override val requiresParameters: Boolean = true

        override fun resolve(chosenIds: Set<String>): Selector? {
            val ids = chosenIds.mapNotNull { TagId.fromString(it) }.toSet()
            return if (ids.isEmpty()) null else Selector.Tags(ids, matchAll)
        }
    }

    /** Projects: tasks in any of the chosen projects. */
    data object ByProjects : SelectorTemplate {
        override val kind: SelectorTemplateKind = SelectorTemplateKind.ByProject
        override val requiresParameters: Boolean = true

        override fun resolve(chosenIds: Set<String>): Selector? {
            val ids = chosenIds.mapNotNull { ProjectId.fromString(it) }.toSet()
            return if (ids.isEmpty()) null else Selector.Projects(ids)
        }
    }

    /** Priority threshold: at most (or at least) the chosen levels. */
    data class ByPriority(val atMost: Boolean = true) : SelectorTemplate {
        override val kind: SelectorTemplateKind = SelectorTemplateKind.ByPriority
        override val requiresParameters: Boolean = true

        override fun resolve(chosenIds: Set<String>): Selector? {
            val levels = chosenIds.mapNotNull { key -> TaskPriority.entries.firstOrNull { it.name == key } }.toSet()
            return if (levels.isEmpty()) null else Selector.Priorities(levels, atMost)
        }
    }

    /** Status: active or completed. */
    data object ByStatus : SelectorTemplate {
        override val kind: SelectorTemplateKind = SelectorTemplateKind.ByStatus
        override val requiresParameters: Boolean = true

        override fun resolve(chosenIds: Set<String>): Selector? {
            val statuses =
                chosenIds
                    .mapNotNull { key -> TaskStatus.entries.firstOrNull { it.name == key } }
                    .toSet()
            return if (statuses.isEmpty()) null else Selector.Statuses(statuses)
        }
    }

    /**
     * Tasks whose title matches the given regular expression (case-insensitive).
     * [pattern] is set by the UI after the user types it; [resolve] ignores [chosenIds]
     * because this template has no multi-select option list.
     */
    data class ByRegexp(val pattern: String = "") : SelectorTemplate {
        override val kind: SelectorTemplateKind = SelectorTemplateKind.ByTextPattern
        override val requiresParameters: Boolean = false

        override fun resolve(chosenIds: Set<String>): Selector? {
            val p = pattern.takeIf { it.isNotBlank() } ?: return null
            return Selector.Regexp(p)
        }
    }

    /**
     * Tasks with dueDate in the inclusive date range [from]..[to].
     * Both dates are set by the UI via [copy]; [resolve] ignores [chosenIds]
     * because this template has no multi-select option list.
     */
    data class ByDateRange(val from: kotlinx.datetime.LocalDate? = null, val to: kotlinx.datetime.LocalDate? = null) :
        SelectorTemplate {
        override val kind: SelectorTemplateKind = SelectorTemplateKind.ByDateRange
        override val requiresParameters: Boolean = false

        override fun resolve(chosenIds: Set<String>): Selector? {
            val f = from ?: return null
            val t = to ?: return null
            return Selector.DateRange(f, t)
        }
    }

    companion object {
        /**
         * The catalogue the editor offers, fixed types first.
         *
         * Kept in one place so the sheet and any future entry point cannot
         * disagree about what the editor can build.
         */
        val catalogue: List<SelectorTemplate> =
            listOf(
                Fixed(SelectorTemplateKind.ActiveTasks, Selector.Statuses(setOf(TaskStatus.Active))),
                Fixed(SelectorTemplateKind.CompletedTasks, Selector.Statuses(setOf(TaskStatus.Completed))),
                Fixed(SelectorTemplateKind.DueToday, Selector.DateBucket(RelativeBucket.Today)),
                Fixed(SelectorTemplateKind.Overdue, Selector.DateBucket(RelativeBucket.Overdue)),
                Fixed(SelectorTemplateKind.NoDate, Selector.DateBucket(RelativeBucket.NoDate)),
                Fixed(SelectorTemplateKind.ThisWeek, Selector.DateBucket(RelativeBucket.ThisWeek)),
                Fixed(SelectorTemplateKind.NextWeek, Selector.DateBucket(RelativeBucket.NextWeek)),
                // The stored state and the two derived dependency conditions. `Blocked`
                // has been in the hierarchy since before this catalogue existed; the
                // entry is what makes it reachable at all.
                Fixed(SelectorTemplateKind.InProgress, Selector.WorkflowState(TaskWorkflowState.InProgress)),
                Fixed(SelectorTemplateKind.NextUp, Selector.WorkflowState(TaskWorkflowState.NextUp)),
                Fixed(SelectorTemplateKind.NoState, Selector.WorkflowState(TaskWorkflowState.Open)),
                Fixed(SelectorTemplateKind.Blocked, Selector.Blocked),
                Fixed(SelectorTemplateKind.FollowUps, Selector.FollowUp),
                ByTags(),
                ByProjects,
                ByPriority(),
                ByStatus,
                ByRegexp(),
                ByDateRange(),
            )
    }
}

/** One selectable value in a template's parameter picker. */
data class SelectorOption(val id: String, val label: String)

/**
 * A [SelectorTemplate] together with the values available for it.
 *
 * The option list is the validator, not just the UI's data: [resolve] drops any
 * chosen id that is not in [options]. Without that, a stale picker — the user
 * had the sheet open when a tag was deleted, say — would build a selector
 * referencing an id that no longer resolves to anything, producing a section
 * that silently matches nothing.
 */
data class ConfigurableSelector(val template: SelectorTemplate, val options: List<SelectorOption>) {
    /** Resolves the template against the chosen values, or `null` if unusable. */
    fun resolve(chosen: Set<String>): Selector? =
        template.resolve(chosen.filterTo(mutableSetOf()) { it in options.mapTo(mutableSetOf()) { o -> o.id } })
}
