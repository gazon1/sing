package com.singularity.todo.feature.nav

import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import com.singularity.todo.core.commands.LocalScreenOrder
import com.singularity.todo.core.commands.ScreenOrder

/**
 * The number that marks a place as "no place".
 *
 * It is the answer `indexOf` gives for a key that is not in the stack. A
 * screen that has left the navigation has no place in it, and the place it is
 * given starts with this number: the first number of the place of a screen
 * that is still drawn is the place of the stack it lives in, and the place of
 * a stack is a position among the stacks the navigation draws. A marked place
 * starts below every one of those positions, and so it is below every place a
 * screen that is still drawn has.
 */
private const val GONE_PLACE = -1

/**
 * The place of every entry of a stack, handed to the screens that live in it.
 *
 * ## What this is for
 *
 * The command scope answers one question: whose commands are on offer? The
 * answer is "the screen on top", and "on top" is a fact about the
 * navigation — the entry that is drawn over the others. A screen that
 * publishes its commands late must not take the commands of the screen above
 * it, and the scope cannot tell the two apart on its own: it only knows the
 * order in which the screens published.
 *
 * So the navigation says where each screen sits, and the scope reads that
 * place. This is the seam: the navigation knows the order of the entries it
 * draws, and it hands that order to the screens as it draws them.
 *
 * ## The place is a path
 *
 * The place of a screen is a path, one number per level: the place of the
 * stack the screen lives in, then the place of the screen in that stack, and
 * — for a screen in a nested graph — the place of the screen in that graph.
 * A path that continues below an equal prefix is deeper, and a deeper screen
 * is drawn over the screen that holds it.
 *
 * The path is read when the screen is composed, not when the entry is
 * created: an entry outlives the stack it was made for, and a place that was
 * read once would go stale the moment the stack moved.
 *
 * ## The screen that left
 *
 * A screen that has left the stack has no place in the navigation: the
 * navigation does not know where it is any more. The transition keeps it on
 * the screen for a while — that is what a transition is — and a screen that has
 * left must not keep the commands of the navigation while it is being drawn:
 * a shortcut would act on a screen that is no longer there. So the place of a
 * screen that has left is marked as gone, and a marked place is below every
 * place a screen that is still in the navigation has.
 *
 * @param stack the stack whose entries are given their place.
 * @param entryProvider the provider of the entries of the stack.
 * @param place the place of the stack itself, read when a screen is composed.
 *   A stack that stands beside other stacks — the outer path draws the start
 *   tab's stack beside the selected tab's — says which of them it is. A
 *   nested graph has no such place: it is drawn inside the entry that holds
 *   it, and the path it inherits says where that is.
 * @return the provider to hand to `NavDisplay`.
 */
fun <T : NavKey> screenOrderEntryProvider(
    stack: NavBackStack<T>,
    entryProvider: (T) -> NavEntry<T>,
    place: () -> List<Int> = { emptyList() },
): (T) -> NavEntry<T> =
    { key ->
        val entry = entryProvider(key)
        NavEntry(navEntry = entry, content = { entryKey ->
            // The place of the entry that holds this stack — read where the entry
            // is composed, so it is never a stale answer.
            val inherited = LocalScreenOrder.current.path
            // The place of the entry in its own stack, and the place of the stack
            // itself. Both are read here, where the screen is composed: the stack
            // moves, and the screen must be told where it stands now.
            val index = stack.indexOf(entryKey)
            val own =
                if (index < 0) {
                    // The entry has left the stack: it has no place in the
                    // navigation any more, and the place it is given says so.
                    listOf(GONE_PLACE) + place() + inherited
                } else {
                    place() + inherited + listOf(index)
                }
            CompositionLocalProvider(LocalScreenOrder provides ScreenOrder(own)) {
                entry.Content()
            }
        })
    }
