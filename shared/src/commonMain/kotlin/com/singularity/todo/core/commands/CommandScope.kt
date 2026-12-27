package com.singularity.todo.core.commands

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/**
 * Who publishes commands, and who reads them.
 *
 * The commands of an app come from two places: the app itself (open the
 * palette, make a task, find something) and the screen on top (complete *this*
 * task, schedule *this* task). The holder keeps both, and the screen on top
 * wins over the one underneath it — a task screen opened over the agenda
 * offers its own commands, and the agenda's commands come back when the task
 * screen leaves the composition.
 *
 * This is a holder, not a store: it holds no task, no screen and no state of
 * its own. What it holds is a list of actions, and the actions belong to
 * whoever published them.
 *
 * Android has no holder: the platform provides no keyboard adapter and no
 * palette, so the local is null there and publishing is a no-op. Nothing in
 * the common code has to know which platform it runs on — it publishes, and a
 * platform that has no reader ignores it.
 */
class CommandScopeHolder {
    private class Entry(val publisher: Any, val actions: ImmutableList<CommandAction>)

    private val entries = mutableListOf<Entry>()

    /** The commands of the app itself, published by the shell. */
    var global: ImmutableList<CommandAction> by mutableStateOf(persistentListOf())
        private set

    /** The commands of the screen on top. */
    var surface: ImmutableList<CommandAction> by mutableStateOf(persistentListOf())
        private set

    /** Every command that can be run right now, app ones first. */
    val actions: ImmutableList<CommandAction>
        get() = (global + surface).toImmutableList()

    /** Publishes the app-wide commands. Called once by the shell. */
    fun publishGlobal(actions: List<CommandAction>) {
        global = actions.toImmutableList()
    }

    /** Publishes the commands of a screen. */
    fun publish(
        publisher: Any,
        actions: List<CommandAction>,
    ) {
        val immutable = actions.toImmutableList()
        val index = entries.indexOfFirst { it.publisher === publisher }
        if (index >= 0) {
            entries[index] = Entry(publisher, immutable)
        } else {
            entries.add(Entry(publisher, immutable))
        }
        publishSurface()
    }

    /** Takes down the commands of a screen that left the composition. */
    fun release(publisher: Any) {
        if (entries.removeAll { it.publisher === publisher }) publishSurface()
    }

    private fun publishSurface() {
        surface = entries.lastOrNull()?.actions ?: persistentListOf()
    }
}

/**
 * The holder a shell provides to the screens it draws.
 *
 * `null` everywhere else: without a shell that reads commands, nobody has to
 * know who publishes them.
 */
val LocalCommandScope = compositionLocalOf<CommandScopeHolder?> { null }

/**
 * Publishes the commands of this screen for as long as it is composed.
 *
 * The screen publishes on every recomposition, because its commands depend on
 * its state: a task that was closed is no longer a task the commands act on,
 * and a screen that published its commands once would keep offering them.
 *
 * A screen that leaves the composition takes its commands down, and the screen
 * underneath it — if there is one — takes over.
 */
@Composable
fun PublishCommands(actions: ImmutableList<CommandAction>) {
    val scope = LocalCommandScope.current ?: return
    val publisher = remember { Any() }
    SideEffect { scope.publish(publisher, actions) }
    DisposableEffect(scope, publisher) {
        onDispose { scope.release(publisher) }
    }
}
