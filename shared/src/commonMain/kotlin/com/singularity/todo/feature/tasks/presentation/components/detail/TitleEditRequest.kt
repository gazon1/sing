package com.singularity.todo.feature.tasks.presentation.components.detail

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * A request to enter the title's editor, made from outside the title row.
 *
 * The title is text until it is tapped, and the tap is what turns it into a
 * field. The keyboard needs the same door: a command that says "edit the
 * title" runs outside the row — it is a window key event, or a palette row —
 * so the row cannot be handed a callback and asked to call it. It is handed a
 * request instead, and it watches for it.
 *
 * The request is a counter and not a flag: the same request twice is two
 * requests, and a flag that is already true would swallow the second one.
 *
 * The request says *that* the title is to be edited; it does not say *where
 * the focus goes*. The row that owns the field asks for the focus when the
 * field appears, exactly as it does after a tap.
 */
class TitleEditRequest {
    /** How many times the title was asked to become a field. */
    var requests: Int by mutableIntStateOf(0)
        private set

    // How many of the requests have been acted upon. The request is owned by
    // the screen, and the row that watches it may leave and come back: a row
    // that came back would find the counter at one and open the field again
    // without anybody asking. The count of what was acted upon travels with
    // the request, so a request is spent once and only once.
    private var spent: Int = 0

    /** Asks the title to become a field. */
    fun request() {
        requests++
    }

    /**
     * Whether a request has arrived that nobody has acted on yet.
     *
     * The request is spent by the act: asking is the same as acting, so the
     * second row that watches the same request finds nothing to do.
     */
    fun take(): Boolean {
        if (requests <= spent) return false
        spent = requests
        return true
    }
}

/**
 * The request the screen owns, for the title row to watch.
 *
 * `null` where there is no screen that owns a title — the create screen, a
 * preview, a component test — and a title that sees `null` behaves exactly as
 * it did before: text until it is tapped.
 */
val LocalTitleEditRequest = compositionLocalOf<TitleEditRequest?> { null }
