package com.singularity.todo.feature.tasks.domain.state

import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.timetracking.domain.model.TaskTimeSlotState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf

/**
 * Partition that combines time tracking, first-run state, and AI proposals into
 * one flow, so the coordinator's top-level [com.singularity.todo.core.ui.featureSlot.combineStates]
 * stays at eight inputs instead of growing an overload per concern.
 */
sealed interface TaskDetailExtras {
    /** No partition has resolved yet — the screen holds its loading shell. */
    data object Unresolved : TaskDetailExtras

    /**
     * Every partition resolved.
     *
     * @property proposalFailures Why the last attempt to apply or to change a change
     *   failed, by the change it belongs to. The reason sits next to the change rather
     *   than in one message about a batch: a user who cannot see *which* change failed
     *   cannot act on it.
     *
     * The collections are persistent: the screen hands them to composables as they
     * are, and the compiler is then free to compare them by their contents.
     */
    data class Ready(
        val timeSlotState: TaskTimeSlotState,
        val firstRun: FirstRun,
        val proposals: ImmutableList<AiProposal> = persistentListOf(),
        val proposalFailures: ImmutableMap<ProposalItemId, String> = persistentMapOf(),
        /**
         * Previews under the title, in title-then-description source order.
         *
         * Folded in here rather than added as an eleventh input to the coordinator's
         * combine: this partition exists to keep that combine bounded, and a preview is
         * another slice of "the rest of the screen", not a sixth top-level concern.
         */
        val linkPreviews: ImmutableList<TaskLinkPreviewItem> = persistentListOf(),
    ) : TaskDetailExtras
}

data class TaskLinkPreviewItem(val key: String, val state: LinkPreviewState)

/**
 * Whether the task-detail screen should offer first-run scaffolding.
 *
 * Three states, not a boolean: a task that *may* still turn out to be empty and a task
 * that is known to be empty are different situations, and collapsing them makes the
 * banner flash on every keystroke.
 */
sealed interface FirstRun {
    /** Cheap answers are still outstanding — do not decide yet. */
    data object Unresolved : FirstRun

    /** Newly created and empty: offer the three suggested actions. */
    data object Offer : FirstRun

    /** Has content, or is old enough that suggestions would be noise. */
    data object Established : FirstRun
}
