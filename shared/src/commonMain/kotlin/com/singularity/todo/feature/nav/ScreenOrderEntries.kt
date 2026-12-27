package com.singularity.todo.feature.nav

import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import com.singularity.todo.core.commands.LocalScreenOrder
import com.singularity.todo.core.commands.ScreenOrder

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
            val own = place() + inherited + listOf(stack.indexOf(entryKey).coerceAtLeast(0))
            CompositionLocalProvider(LocalScreenOrder provides ScreenOrder(own)) {
                entry.Content()
            }
        })
    }
