package com.singularity.todo.core.commands

import androidx.compose.runtime.Immutable

/**
 * A keyboard shortcut, as the app states it.
 *
 * The key is a **canonical token** rather than a platform key code: `K`,
 * `Comma`, `Enter`, `Delete`, `F1`. The token is the name Compose gives the
 * key, so the same shortcut reads the same on every platform and can be
 * compared without a window (#3951 asks for one command identity across the
 * adapters, not one per platform).
 *
 * A shortcut is a *modifier plus a key*. A bare letter is not a shortcut in
 * this app: an ordinary text field would swallow it, and the person typing
 * would lose a character to a command nobody asked for.
 */
@Immutable
data class CommandShortcut(
    val key: String,
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
    val meta: Boolean = false,
) {
    init {
        require(key.isNotBlank()) { "A shortcut needs a key" }
        require(ctrl || shift || alt || meta) {
            "A shortcut needs a modifier: '`key`' on its own would be swallowed by the field being typed into"
        }
    }

    /** The shortcut as it is shown to a person: `Ctrl+Shift+P`. */
    val display: String
        get() =
            buildString {
                if (ctrl) append("Ctrl+")
                if (shift) append("Shift+")
                if (alt) append("Alt+")
                if (meta) append("Meta+")
                append(key.displayName())
            }

    /** The shortcut as one comparable token: `ctrl+shift+p`. */
    val canonical: String
        get() =
            buildString {
                if (ctrl) append("ctrl+")
                if (shift) append("shift+")
                if (alt) append("alt+")
                if (meta) append("meta+")
                append(key.lowercase())
            }

    /**
     * Whether the shortcut is `Ctrl` and the key — and no other modifier.
     *
     * A binding that says "Ctrl+Q" must not fire on "Ctrl+Shift+Q": a window
     * that quits on keys it did not bind is a window that closes itself while
     * the person is reaching for something else.
     */
    val isPlainCtrl: Boolean
        get() = listOf(ctrl, shift, alt, meta) == listOf(true, false, false, false)
}

/**
 * The name a key is shown under.
 *
 * The punctuation keys are spelled the way a person would read them out;
 * the rest keep the canonical token, which is what the shortcut table in the
 * docs speaks in.
 */
internal fun String.displayName(): String =
    when (this) {
        "Comma" -> ","
        "Period" -> "."
        "Slash" -> "/"
        "Semicolon" -> ";"
        "Quote" -> "'"
        "Backquote" -> "`"
        "BracketLeft" -> "["
        "BracketRight" -> "]"
        "Backslash" -> "\\"
        "Minus" -> "-"
        "Equal" -> "="
        else -> this
    }
