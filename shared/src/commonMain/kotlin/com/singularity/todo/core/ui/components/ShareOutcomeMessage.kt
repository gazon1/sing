package com.singularity.todo.core.ui.components

import com.singularity.todo.core.files.ShareOutcome
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.getString
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.share_copied_to_clipboard
import singularity_todo.shared.generated.resources.share_failed
import singularity_todo.shared.generated.resources.share_handed_over
import singularity_todo.shared.generated.resources.share_unsupported

/**
 * The words the app shows after a share.
 *
 * The outcome is the truth of what the platform did, and the message is the truth
 * of what the app can say about it. They are kept apart on purpose: the app knows
 * the operating system took the text, and it does **not** know that any receiving
 * app ever delivered it — so the words say "Shared", not "Sent successfully".
 *
 * The failure case carries the platform's own reason, because "could not share" on
 * its own tells the user nothing they can act on.
 *
 * @param environment the environment the words are read in — the language the screen
 *   is drawn in.
 * @param outcome what the platform did with the text.
 */
suspend fun shareOutcomeMessage(
    environment: ResourceEnvironment,
    outcome: ShareOutcome,
): String =
    when (outcome) {
        ShareOutcome.Shared -> getString(environment, Res.string.share_handed_over)
        ShareOutcome.CopiedToClipboard -> getString(environment, Res.string.share_copied_to_clipboard)
        ShareOutcome.Unsupported -> getString(environment, Res.string.share_unsupported)
        is ShareOutcome.Failed -> getString(environment, Res.string.share_failed, outcome.reason)
    }
