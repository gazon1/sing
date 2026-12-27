package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.feature.tasks.domain.model.Task

/**
 * The text a task hands to the platform's share.
 *
 * ## Why the task itself and not the row on the screen
 *
 * The list row carries a title and little else, and a share built from it would
 * leave the description behind — the very text the user wrote. So the share is built
 * from the canonical task, and this is where that happens: a pure function, with no
 * platform and no repository, so what is shared is a thing that can be checked.
 *
 * ## What is in it
 *
 * The title, and the description when there is one. The rich description is not put
 * in as markup: [Task.description] is the plain-text projection of it, which is what
 * a receiving app can show without rendering HTML.
 */
object TaskShareText {
    /**
     * The text of [task]: its title, and its description under it when it has one.
     */
    fun of(task: Task): String {
        val title = task.title.trim()
        val body = task.description?.trim().orEmpty()
        return if (body.isEmpty()) title else "$title\n\n$body"
    }
}
