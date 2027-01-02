package com.singularity.todo.core.commands

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * A command as the current screen offers it: what it is, whether it can run
 * right now, and what it does when it runs.
 *
 * The availability is asked *every time it is needed* rather than stored. A
 * command that was listed a moment ago may have stopped being possible — the
 * task it acts on was closed, the selection was cleared, the sheet it opens is
 * already open — and a command that runs on a stale answer writes to a world
 * that is no longer there. So the answer is a question, asked again at the
 * moment the command is about to run.
 *
 * The handler is a closure, and the closure reads the state it needs when it
 * runs: the task id it acts on is read from the screen's state at that moment,
 * not captured when the action was built.
 *
 * The payload is typed: the handler of this action takes the payload of the
 * command's own type, and the type is checked where the action is built and
 * where it is run.
 *
 * @param command what the command is: its identity and the words a person reads.
 * @param availability whether the command can run right now.
 * @param handler what the command does when it runs.
 * @param boundPayload the payload the command runs with when nobody names one.
 *   The palette and the keyboard name no payload: they run the command of the
 *   screen, and the screen bound the payload its command needs.
 * @param navigates whether the command takes the person to another screen.
 * @param takesFocus whether the command takes the focus for itself: a field it
 *   opens to type into, or a modal surface it opens that owns the focus while
 *   it is up. Such a command runs before the palette lets go of the focus,
 *   and the palette hands nothing back.
 */
@Immutable
class CommandAction<P : Any> internal constructor(
    val command: AppCommand<P>,
    private val availability: () -> Boolean,
    private val handler: CommandHandler<P>,
    private val boundPayload: P,
    val navigates: Boolean = false,
    val takesFocus: Boolean = false,
) {
    /** The stable identity of the command this action runs. */
    val id: CommandId get() = command.id

    /** The key of the command this action runs. */
    val key: CommandKey<P> get() = command.key

    /** Whether the command can run right now. */
    val isAvailable: Boolean get() = availability()

    /**
     * Runs the command, if it can run.
     *
     * The availability is asked again here, and a command that cannot run does
     * nothing at all: no write, no navigation, no sheet.
     *
     * @return whether the command ran.
     */
    fun execute(): Boolean = executeWith(boundPayload)

    /**
     * Runs the command with the payload the caller names.
     *
     * The payload is erased on the way in and restored on the way out: this is
     * the one place in the app where a payload loses its type, and the cast is
     * safe because the caller found this action by the very key that says what
     * the payload is. The dispatcher is that caller.
     */
    @Suppress("UNCHECKED_CAST")
    internal fun executeWith(payload: Any): Boolean {
        if (!isAvailable) return false
        handler.handle(payload as P)
        return true
    }

    /**
     * The command as a list of commands sees it.
     *
     * The projection keeps the answer to "can it run" a question: the entry
     * asks the action, and the action asks the state of the moment.
     */
    internal fun toEntry(): CommandEntry =
        CommandEntry(
            key = key,
            title = command.title,
            keywords = command.keywords,
            availability = { isAvailable },
        )
}

/**
 * The command of a screen, ready to be published.
 *
 * The action is built from the key of the command, so the identity, the words a
 * person reads and the payload the command acts on are one thing: there is no
 * way to publish a command whose name says one thing and whose handler acts on
 * another.
 *
 * @param key the identity of the command and the type of its payload.
 * @param title the words a person reads.
 * @param keywords the words the search matches on besides the title.
 * @param payload the payload the command runs with when nobody names one.
 * @param availability whether the command can run right now.
 * @param navigates whether the command takes the person to another screen.
 * @param takesFocus whether the command takes the focus for itself: a field it
 *   opens to type into, or a modal surface it opens that owns the focus while
 *   it is up.
 * @param handler what the command does when it runs.
 */
fun <P : Any> commandAction(
    key: CommandKey<P>,
    title: String,
    keywords: ImmutableList<String> = persistentListOf(),
    payload: P,
    availability: () -> Boolean = { true },
    navigates: Boolean = false,
    takesFocus: Boolean = false,
    handler: CommandHandler<P>,
): CommandAction<P> =
    CommandAction(
        command = AppCommand(key = key, title = title, keywords = keywords),
        availability = availability,
        handler = handler,
        boundPayload = payload,
        navigates = navigates,
        takesFocus = takesFocus,
    )

/**
 * The command of a screen that carries no payload, ready to be published.
 *
 * The command acts on the screen it is published by and reads what it acts on
 * when it runs, so there is nothing to hand it.
 */
fun commandAction(
    key: CommandKey<NoPayload>,
    title: String,
    keywords: ImmutableList<String> = persistentListOf(),
    availability: () -> Boolean = { true },
    navigates: Boolean = false,
    takesFocus: Boolean = false,
    handler: CommandHandler<NoPayload>,
): CommandAction<NoPayload> =
    commandAction(
        key = key,
        title = title,
        keywords = keywords,
        payload = NoPayload,
        availability = availability,
        navigates = navigates,
        takesFocus = takesFocus,
        handler = handler,
    )
