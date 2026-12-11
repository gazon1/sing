package com.singularity.todo.feature.agenda.presentation.screen

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * The glyphs of the agenda top bar's actions.
 *
 * Three metaphors that cannot be mistaken for one another at the size a top bar
 * draws them:
 *
 * - **multi date** — a calendar range: "put a task on several dates";
 * - **saved views** — a list: "the views you saved";
 * - **save current** — a bookmark with a plus: "add this agenda to the saved
 *   views".
 *
 * The first pair was a filled bookmark next to an outlined one. Both said
 * "bookmark", the difference was a hairline the eye cannot resolve on a phone,
 * and nothing on screen said which button opened the list and which saved the
 * view that was open. "Saved views" is a list now — the same glyph the saved-views
 * destination carries, so the button and the screen it opens agree — and the only
 * bookmark left in the bar is the one with a plus, which is the one that creates
 * a saved view. A second bookmark is not an option: two of them in one bar is the
 * defect this replaced.
 *
 * Two of the three are rows of the bar's overflow menu now, where the row's own
 * label says what it is. The glyph still has to tell them apart: the menu shows
 * the row's icon next to its label, and two rows with one silhouette read as one
 * action.
 *
 * The icons are named here rather than written inline in the composable, so a
 * test can hold the rule that they differ.
 */
internal object AgendaTopBarIcons {
    /** "Task on several dates" — a calendar range. */
    val multiDate: ImageVector = Icons.Outlined.DateRange

    /** "Saved views" — the list of saved views. */
    val savedViews: ImageVector = Icons.Filled.ViewList

    /** "Save current agenda" — add this agenda to the saved views. */
    val saveCurrent: ImageVector = Icons.Filled.BookmarkAdd

    /**
     * "Smart lists" — the built-in views the app offers.
     *
     * A grid, where the saved views are a list: the two screens hold the same
     * kind of thing — views of the tasks — and the difference is whose they are.
     * The saved views are the ones the user made, so they are a list; the smart
     * lists are the app's own, so they are a board of them.
     */
    val smartLists: ImageVector = Icons.Filled.GridView
}
