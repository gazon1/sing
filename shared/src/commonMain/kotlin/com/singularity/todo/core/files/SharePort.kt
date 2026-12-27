package com.singularity.todo.core.files

/**
 * Hands text to the platform's share mechanism.
 *
 * The port is the same on both platforms; what the platform *has* is not. Android
 * has a share sheet, the desktop has a clipboard and nothing else, so the two actuals
 * answer differently and say so through [ShareOutcome] rather than through a
 * `Boolean` nobody can read.
 */
interface SharePort {
    /**
     * Offers [text] to the user under the label [title].
     *
     * @return what happened — [ShareOutcome.Shared] when the platform took the text,
     *   [ShareOutcome.CopiedToClipboard] when the text was put on the clipboard
     *   instead, [ShareOutcome.Unsupported] when the platform has no way to share at
     *   all, and [ShareOutcome.Failed] when it refused.
     */
    fun shareText(
        title: String,
        text: String,
    ): ShareOutcome
}
