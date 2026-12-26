package com.singularity.todo.core.ui.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester

/**
 * Asks for the focus — once, for the field whose screen was opened to be typed into.
 *
 * The policy this encodes is the one the desktop focus work settled on (see
 * `docs/decisions/2026-12-24-desktop-primary-input-focus-policy.md`):
 *
 * - A screen whose immediate purpose is text entry may take the focus, and it takes
 *   it when the field first appears — not a frame later, not on every recomposition.
 * - It takes it **once**. A recomposition, a query that changed, a navigation state
 *   that changed, or the person moving the focus to another field are all reasons to
 *   leave the focus where it is. A screen that pulls the focus back is a screen that
 *   fights the person typing in it.
 * - A screen that is not about text entry does not ask at all. There is no default
 *   that grabs the first focusable control on a screen: a detail screen that grabs
 *   the keyboard costs the person the screen they came for.
 *
 * [enabled] says whether the field is there to be typed into *right now*. A title
 * that is drawn as text until it is tapped is not, and asking for the focus of a
 * field that is not composed fails rather than waits — so the request follows the
 * field instead of the other way round.
 *
 * The request is not a platform decision: the screens that ask for it are the same
 * on both platforms, and Android's tap-to-focus is untouched by it. What Android
 * adds on top is the soft keyboard, which is why a screen that is *not* about text
 * entry must not ask.
 */
@Composable
fun RequestPrimaryInputFocus(
    focusRequester: FocusRequester,
    enabled: Boolean = true,
) {
    LaunchedEffect(focusRequester, enabled) {
        if (enabled) {
            focusRequester.requestFocus()
        }
    }
}
