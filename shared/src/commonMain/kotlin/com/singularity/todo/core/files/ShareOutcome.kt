package com.singularity.todo.core.files

/**
 * What the platform did with the text it was given.
 *
 * ## Why this is a type and not a `Boolean`
 *
 * A share that was started and a share that was copied to the clipboard are different
 * things to the person who asked for it, and a `false` cannot say which of them
 * happened. The old port answered `true` for both, so a caller that wanted to tell
 * the user "copied to the clipboard" had nothing to tell — and the desktop share
 * *looked* like it had worked while it had quietly opened a mail composer.
 *
 * The outcome is what the screen shows, so it says the truth about the handoff:
 * the app knows that the operating system took the text, and it does **not** know
 * that any receiving app ever delivered it.
 */
sealed interface ShareOutcome {
    /**
     * The platform's share sheet took the text and the user is choosing where it goes.
     *
     * The app knows the handoff happened; it does not know what the user did with it.
     */
    data object Shared : ShareOutcome

    /**
     * There was no share sheet, so the text went to the clipboard instead.
     *
     * A fallback the user has to be told about: the text is on the clipboard, and it
     * is theirs to paste where they want it.
     */
    data object CopiedToClipboard : ShareOutcome

    /** The platform has no way to share the text at all — not even a clipboard. */
    data object Unsupported : ShareOutcome

    /**
     * The platform refused, or the handoff failed.
     *
     * @property reason what went wrong, in words the user can be shown.
     */
    data class Failed(val reason: String) : ShareOutcome
}
