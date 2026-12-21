package com.singularity.todo.feature.reminders

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.singularity.todo.core.ids.UserId

/**
 * The command-line form of [ReminderDelivery], parsed without starting anything.
 *
 * Split out from the desktop entry point so the parsing is testable without a Koin graph,
 * a database, or a display — and so the argv contract the systemd unit depends on has a
 * test of its own rather than being asserted only through a manual `systemd-run`.
 *
 * ## Shape
 *
 * ```
 * singularity-todo fire-reminder <reminderId> <userId> <fireAt>
 * ```
 *
 * `<fireAt>` is the fire moment the alarm was armed for, in epoch milliseconds. It
 * travels with the unit because the row it belongs to can move: the user re-times the
 * reminder, or a calendar sync moves the task, and the row keeps the same id — so the id
 * alone cannot tell the delivery that this unit is no longer the unit the row has. The
 * delivery compares the two and skips a fire that belongs to a moment the row no longer
 * names.
 *
 * It is optional in the parsing: a unit armed by an older version carries no moment, and
 * the delivery then has no expectation to check. A moment that is present but not a number
 * is a malformed invocation and is refused, like any other malformed one.
 *
 * The launcher binary is the packaged Desktop app itself, not a second artifact: a
 * reminder that needs a helper binary installed next to it is a reminder that silently
 * does not fire on every machine where the helper was forgotten. `main` returns before
 * `singleWindowApplication`, so no window or AWT toolkit is initialised.
 */
object JvmReminderFireCommand {
    const val COMMAND = "fire-reminder"

    /** A parsed, validated `fire-reminder` invocation. */
    data class Request(
        val reminderId: ReminderId,
        val userId: UserId,
        /** The fire moment the alarm was armed for; null when the unit carries none. */
        val fireAt: Long? = null,
    )

    /**
     * Parse [args] exactly as `fun main(args: Array<String>)` receives them, or return
     * null when [args] is not a fire request.
     *
     * ## `args[0]` is the program name, not the command
     *
     * This is the bug this method had, and it shipped: it read `args[0]` as the command,
     * so it never matched anything.
     *
     * A JVM entry point's `args[0]` is the **path the OS used to launch the process**. For
     * the unit systemd runs, that is `/usr/bin/singularity-todo`, and `fire-reminder`
     * arrives at index **1**. Every reminder therefore parsed as "not a fire request",
     * `main` fell through to the GUI branch, a window was created and destroyed, and the
     * notification never appeared — with `systemd-run` reporting success, because the unit
     * exited 0.
     *
     * Nothing about that failure points at the argv contract. A user sees a reminder that
     * fires exactly once (before WS4's re-arm landed) or not at all, and the log shows a
     * clean exit.
     *
     * So the command is located rather than assumed to be first. The alternative — skipping
     * index 0 — is correct too, and less forgiving: it makes every caller reconstruct
     * that `args` here is the raw argv rather than the arguments after the program name.
     *
     * Null rather than an exception, because "not a fire request" is the overwhelmingly
     * common case: every ordinary launch arrives here too, with no arguments at all.
     */
    fun parse(args: Array<String>): Request? {
        val commandIndex = args.indexOfFirst { it == COMMAND }
        if (commandIndex < 0) return null
        // The command is present: parse only the arguments it consumes.
        // Return null for any malformed/mismatched invocation so a bad fire-reminder
        // command is never mistaken for a valid request or handled as a GUI launch.
        return parseArguments(args.drop(commandIndex + 1).take(3))
    }

    /** Parses the arguments after the command; null for any malformed invocation. */
    private fun parseArguments(arguments: List<String>): Request? {
        val parsed =
            try {
                val cmd = FireReminderCli()
                cmd.parse(arguments)
                Triple(cmd.reminderId, cmd.userId, cmd.fireAt)
            } catch (_: Exception) {
                return null
            }
        val (reminderId, userId, fireAtText) = parsed
        if (reminderId.isBlank() || userId.isBlank()) return null
        // A moment that is present but not a number is malformed, not absent: the unit
        // was written by something that did not understand the contract, and firing it
        // with no expectation would show the notification the delivery was told to skip.
        val fireAt =
            when (fireAtText) {
                null -> null
                else -> fireAtText.toLongOrNull() ?: return null
            }
        return Request(ReminderId(reminderId), UserId(userId), fireAt)
    }

    private class FireReminderCli : CliktCommand(name = COMMAND) {
        val reminderId: String by argument()
        val userId: String by argument()
        val fireAt: String? by argument(name = "fireAt").optional()

        override fun run() = Unit
    }
}
