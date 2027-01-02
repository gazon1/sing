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
 * Where a publisher's screen sits in the navigation.
 *
 * The holder does not know what a screen is. It knows that two publishers sit
 * at two different places in the navigation, and that the place that is
 * further along is the one that is drawn on top. The place is this path: one
 * number per level of the navigation, from the outermost stack down to the
 * screen itself.
 *
 * The path is compared the way a path is compared: the first level that
 * differs decides, and a path that continues below an equal prefix is deeper
 * — and a deeper screen is on top of the screen that holds it.
 *
 * The path is the navigation's own answer and not a guess. The navigation
 * knows the order of the entries it draws, and the entry that publishes says
 * which place it was given. The holder therefore never has to guess which
 * screen is on top from the order in which the screens happened to publish.
 *
 * @param path the place, one number per level of the navigation.
 */
data class ScreenOrder(val path: List<Int>) : Comparable<ScreenOrder> {
    override fun compareTo(other: ScreenOrder): Int {
        val shared = minOf(path.size, other.path.size)
        for (level in 0 until shared) {
            val compared = path[level].compareTo(other.path[level])
            if (compared != 0) return compared
        }
        return path.size.compareTo(other.path.size)
    }

    companion object {
        /**
         * The place of a publisher that is not under any navigation.
         *
         * It is the smallest place there is: a screen the navigation knows
         * about is always above a screen it does not know about.
         */
        val Root: ScreenOrder = ScreenOrder(emptyList())
    }
}

/**
 * The place of the screen that is being composed.
 *
 * The navigation provides it: an entry of a back stack knows its place in
 * that stack, and a stack knows the place of the entry that holds it. A screen
 * that publishes commands reads the place it was given — it does not work it
 * out, and it does not keep it.
 */
val LocalScreenOrder = compositionLocalOf { ScreenOrder.Root }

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
 * Which screen is on top is answered by the navigation, not by the holder:
 * every publisher says where its screen sits (see [ScreenOrder]), and the
 * holder keeps the commands of the screen whose place is the furthest along.
 * The order in which the screens published is not that answer — a screen
 * below the one on top can compose later, and the commands on offer must not
 * follow it.
 *
 * Android has no holder: the platform provides no keyboard adapter and no
 * palette, so the local is null there and publishing is a no-op. Nothing in
 * the common code has to know which platform it runs on — it publishes, and a
 * platform that has no reader ignores it.
 */
class CommandScopeHolder {
    private class Entry(val publisher: Any, val actions: ImmutableList<CommandAction<*>>, val order: ScreenOrder)

    private val published = mutableListOf<Entry>()

    /** The commands of the app itself, published by the shell. */
    var global: ImmutableList<CommandAction<*>> by mutableStateOf(persistentListOf())
        private set

    /** The commands of the screen on top. */
    var surface: ImmutableList<CommandAction<*>> by mutableStateOf(persistentListOf())
        private set

    /** Every command that can be run right now, app ones first. */
    val actions: ImmutableList<CommandAction<*>>
        get() = (global + surface).toImmutableList()

    /**
     * The action of this key, the screen on top first.
     *
     * A key may be offered by more than one publisher: the app offers a
     * command of its own, and the screen on top may offer the same key with
     * its own payload bound to it. The screen on top is the screen the person
     * is on, and its action is the one that carries what the command acts
     * on — so the action of the screen on top is the one that runs. This is
     * the rule the holder already follows for the commands it offers: the
     * screen on top wins over the app-wide command.
     *
     * The key is the identity of the command, and it is matched by its
     * identity and not by its name: two keys that carry the same name are
     * two commands, and only the key says which of them is meant.
     */
    internal fun actionFor(key: CommandKey<*>): CommandAction<*>? = (surface + global).firstOrNull { it.key === key }

    /**
     * Every command that can be run right now, as a list of commands sees it.
     *
     * The palette draws this and searches in it. The projection carries no
     * payload and no handler: the palette names a command, and the command is
     * run through the dispatcher. It carries the *key* of the command — the
     * identity, and not the name — so that a palette that offers two
     * commands of the same name still runs the one the person picked.
     *
     * A key may be offered by more than one publisher, and the two offers
     * are one command: the key is the identity, and a command that is listed
     * twice is one command that a person sees twice. The list shows one row
     * for it — the row of the action that would run, which is the action of
     * the screen on top, because that is the one that carries what the
     * command acts on.
     */
    val entries: ImmutableList<CommandEntry>
        get() = effectiveActions().map { it.toEntry() }.toImmutableList()

    /**
     * The actions the list of commands is made of.
     *
     * One key is one command, and one command is one row: of the actions that
     * offer the same key, the one that runs is kept — the action of the
     * screen on top, as [actionFor] answers it. The place of the row is the
     * place the key was offered first, so a command that is offered twice
     * does not move the rows that follow it, and the order of the list stays
     * the order it was in.
     *
     * The keys are compared by their identity and not by their name: two keys
     * that go by the same name are two commands, and a list that merged them
     * would offer one of them twice and run the other one's handler.
     */
    private fun effectiveActions(): List<CommandAction<*>> {
        val effective = mutableListOf<CommandAction<*>>()
        val seen = mutableListOf<CommandKey<*>>()
        for (action in actions) {
            val key = action.key
            if (seen.any { it === key }) continue
            seen.add(key)
            effective.add(actionFor(key) ?: action)
        }
        return effective
    }

    /** Publishes the app-wide commands. Called once by the shell. */
    fun publishGlobal(actions: List<CommandAction<*>>) {
        global = actions.toImmutableList()
    }

    /**
     * Publishes the commands of a screen.
     *
     * The [order] says where the screen is in the navigation, and it is what
     * makes the screen on top the screen on top: the holder never has to
     * guess from the order in which the screens published. A screen that
     * publishes again keeps its place and offers its new commands.
     *
     * @param publisher the identity of the screen that publishes.
     * @param actions the commands the screen offers.
     * @param order where the screen sits in the navigation.
     */
    fun publish(
        publisher: Any,
        actions: List<CommandAction<*>>,
        order: ScreenOrder,
    ) {
        val immutable = actions.toImmutableList()
        val index = published.indexOfFirst { it.publisher === publisher }
        if (index >= 0) {
            published[index] = Entry(publisher, immutable, order)
        } else {
            published.add(Entry(publisher, immutable, order))
        }
        publishSurface()
    }

    /** Takes down the commands of a screen that left the composition. */
    fun release(publisher: Any) {
        if (published.removeAll { it.publisher === publisher }) publishSurface()
    }

    /**
     * The surface is the commands of the screen on top.
     *
     * "On top" is a fact about the navigation, not about the order the
     * screens happened to publish in: the screen that is drawn over the
     * others is the one whose place in the navigation is the furthest along.
     * Two publishers at the same place are one screen publishing in two
     * places, and their commands are offered together.
     */
    private fun publishSurface() {
        val top = published.maxOfOrNull { it.order }
        surface =
            if (top == null) {
                persistentListOf()
            } else {
                published
                    .filter { it.order == top }
                    .flatMap { it.actions }
                    .toImmutableList()
            }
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
fun PublishCommands(actions: ImmutableList<CommandAction<*>>) {
    val scope = LocalCommandScope.current ?: return
    // The place of this screen in the navigation. It is read on every
    // composition, so a screen that moves keeps its place and the scope that
    // reads it knows who is on top.
    val order = LocalScreenOrder.current
    val publisher = remember { Any() }
    SideEffect { scope.publish(publisher, actions, order) }
    DisposableEffect(scope, publisher) {
        onDispose { scope.release(publisher) }
    }
}
