package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.KeyEvent
import co.touchlab.kermit.Logger
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandDispatcher
import com.singularity.todo.core.commands.CommandId
import io.github.gazon1.keymap.compose.KeymapHost
import io.github.gazon1.keymap.core.ActionId
import io.github.gazon1.keymap.core.Binding
import io.github.gazon1.keymap.core.ContextId
import io.github.gazon1.keymap.core.DefaultKeymapRuntime
import io.github.gazon1.keymap.core.KeymapConfig
import io.github.gazon1.keymap.core.ScopeDefinition
import io.github.gazon1.keymap.core.ScopeId
import io.github.gazon1.keymap.core.ScopePath
import io.github.gazon1.keymap.core.parseKeySequence
import kotlinx.coroutines.CoroutineScope

/**
 * The scopes of the desktop keymap.
 *
 * The scopes are a chain, and the chain is the state of the app as far as the
 * keyboard is concerned: the window is the root, the chords that stay
 * available whatever the context is are below it, the chords of the app-wide
 * commands are below those, and the chords of the screen on top are below
 * those.
 *
 * The path of the scopes that are active is what says which chords are
 * offered. A field that owns the keyboard leaves the two lower scopes out of
 * the path, and the chords of the app and of the screen are not offered then.
 */
internal object DesktopKeymapScopes {
    /** The window itself: the chord that leaves the app. */
    val App: ScopeId = ScopeId("app")

    /** The chords that stay available in every context. */
    val Any: ScopeId = ScopeId("app.any")

    /** The chords of the app-wide commands, offered when the keyboard is free. */
    val Idle: ScopeId = ScopeId("app.idle")

    /** The chords of the commands of the screen on top. */
    val Screen: ScopeId = ScopeId("app.screen")
}

/**
 * What the keyboard is answering to right now.
 *
 * The context decides which scopes are active and it is the identity a
 * pending sequence belongs to: a sequence that was started in one context is
 * not finished in another.
 */
internal enum class DesktopKeymapContext(val scopePath: ScopePath, val contextId: ContextId) {
    /** Nothing holds the keyboard: every chord of the app is offered. */
    IDLE(
        scopePath =
            ScopePath(
                listOf(
                    DesktopKeymapScopes.App,
                    DesktopKeymapScopes.Any,
                    DesktopKeymapScopes.Idle,
                    DesktopKeymapScopes.Screen,
                ),
            ),
        contextId = ContextId("idle"),
    ),

    /** A text field owns the keyboard: only the chords that never steal a keystroke. */
    TYPING(
        scopePath =
            ScopePath(
                listOf(
                    DesktopKeymapScopes.App,
                    DesktopKeymapScopes.Any,
                ),
            ),
        contextId = ContextId("typing"),
    ),

    /** The palette is open: the keyboard belongs to the palette. */
    PALETTE(
        scopePath = ScopePath(listOf(DesktopKeymapScopes.App)),
        contextId = ContextId("palette"),
    ),
}

/** The action of the chord that leaves the app. */
internal const val QUIT_ACTION = "app.quit"

/**
 * The desktop keyboard: the bindings of the commands, and the way a key
 * press becomes a command.
 *
 * The runtime of the keymap library owns the mechanics — the strokes, the
 * chords, the scopes and the resolution. This class owns the parts that are
 * the app's: which command every chord runs, which scopes are active, and
 * where the resolved action goes.
 *
 * The adapter is thin on purpose. A resolved action is a command id, and the
 * command is run through the dispatcher of the app, so a chord and a palette
 * row are the same command and go through the same path — including the
 * second reading of the availability, which happens inside the command itself.
 *
 * @param dispatcher the one path an app command runs through.
 * @param onQuit what the window does when the chord that leaves the app is pressed.
 * @param scope the scope that hosts the timeout of a pending sequence.
 */
internal class DesktopKeymap(
    private val dispatcher: CommandDispatcher,
    private val onQuit: () -> Unit,
    scope: CoroutineScope,
) {
    private val logger = Logger.withTag("desktop-keymap")
    private val runtime = DefaultKeymapRuntime(keymapConfig(emptyList(), emptyList()))
    private val host = KeymapHost(runtime, scope)
    private var activeConfig: KeymapConfig = runtime.activeConfig

    init {
        host.onAction { actionId -> dispatch(actionId) }
    }

    /**
     * Publishes the commands that are on offer right now.
     *
     * The configuration is rebuilt when the commands change: the chords of the
     * screen on top are the chords of that screen, and a screen that leaves
     * the composition takes its chords with it. A configuration that did not
     * change is not published again, because publishing cancels the pending
     * sequence of the runtime, and a person who is halfway through a chord
     * would lose it to a recomposition that changed nothing.
     *
     * @param global the commands of the app itself.
     * @param surface the commands of the screen on top.
     */
    fun publish(
        global: List<CommandAction<*>>,
        surface: List<CommandAction<*>>,
    ) {
        val config = keymapConfig(global, surface)
        if (config == activeConfig) return
        val result = runtime.replaceConfig(config)
        if (!result.isValid) {
            // The runtime keeps the configuration it had, so the chords that
            // worked keep working. The mistake is reported: a chord that is
            // bound twice is a chord that runs the wrong command.
            logger.e {
                "The keymap configuration was rejected, the previous one stays: " +
                    result.errors.joinToString { it.message }
            }
            return
        }
        activeConfig = config
    }

    /**
     * Offers a key press to the runtime.
     *
     * @param event the key press of the window.
     * @param context what the keyboard is answering to right now.
     * @return whether the runtime claimed the key. A claimed key belongs to the
     *   runtime and must not be handled again.
     */
    fun handle(
        event: KeyEvent,
        context: DesktopKeymapContext,
    ): Boolean = host.handle(event, context.scopePath, context.contextId)

    /** Detaches the host from the runtime. */
    fun detach() {
        host.detach()
    }

    /**
     * Runs the command the resolved action names.
     *
     * The action of a command is the id of the command: the runtime knows
     * nothing about commands, and the app decides what an action means. The
     * chord that leaves the app is not a command — it has no id in the command
     * model and no place in the palette — and it is answered here.
     */
    private fun dispatch(actionId: ActionId) {
        if (actionId.value == QUIT_ACTION) {
            onQuit()
            return
        }
        dispatcher.execute(CommandId(actionId.value))
    }
}

/**
 * The configuration of the desktop keymap.
 *
 * The scopes are the chain of the states of the app, and every command is
 * bound in the scope that says when its chord is offered: the chords that
 * never steal a keystroke are bound above the app-wide chords, and the chords
 * of the screen on top are bound below them. The screen on top is the deepest
 * scope, so its chord wins over a chord of the app with the same sequence.
 */
internal fun keymapConfig(
    global: List<CommandAction<*>>,
    surface: List<CommandAction<*>>,
): KeymapConfig =
    KeymapConfig(
        scopes =
            listOf(
                ScopeDefinition(
                    id = DesktopKeymapScopes.App,
                    parentId = null,
                    bindings =
                        listOf(
                            Binding(
                                sequence =
                                    parseKeySequence(DesktopKeymapBindings.QUIT),
                                actionId = ActionId.of(QUIT_ACTION),
                            ),
                        ),
                ),
                ScopeDefinition(
                    id = DesktopKeymapScopes.Any,
                    parentId = DesktopKeymapScopes.App,
                    bindings = bindingsOf(global.filter { DesktopKeymapBindings.isAlwaysAvailable(it.id) }),
                ),
                ScopeDefinition(
                    id = DesktopKeymapScopes.Idle,
                    parentId = DesktopKeymapScopes.Any,
                    bindings = bindingsOf(global.filterNot { DesktopKeymapBindings.isAlwaysAvailable(it.id) }),
                ),
                ScopeDefinition(
                    id = DesktopKeymapScopes.Screen,
                    parentId = DesktopKeymapScopes.Idle,
                    bindings = bindingsOf(surface),
                ),
            ),
    )

/** The bindings of the commands that have a chord. */
private fun bindingsOf(actions: List<CommandAction<*>>): List<Binding> =
    actions.mapNotNull { action ->
        DesktopKeymapBindings.sequence(action.id)?.let { sequence ->
            Binding(sequence = sequence, actionId = ActionId.of(action.id.value))
        }
    }
