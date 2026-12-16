package com.singularity.todo.feature.tasks.domain.state

/**
 * What the create editor has to say about the draft, said as a value and not as a sentence.
 *
 * The ViewModel knows what happened; the screen knows the words. A sentence held here
 * would be a sentence no other language could read, so the editor says *which* failure
 * happened and the screen says it in the app's language (#2330).
 */
sealed interface TaskCreateError {
    /**
     * The title is blank, so the task cannot be saved yet.
     *
     * The screen shows it under the title field, in the wording the editors have always
     * used — the rule and its wording live in [TaskTitleValidation].
     */
    data object TitleRequired : TaskCreateError

    /**
     * The recurrence rule was dropped, because the task was given several due dates.
     *
     * A task with several dates is not a series, and the screen says so in a snackbar.
     */
    data object RecurrenceDropped : TaskCreateError
}
