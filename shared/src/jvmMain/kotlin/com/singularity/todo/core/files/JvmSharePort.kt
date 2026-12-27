package com.singularity.todo.core.files

import java.awt.HeadlessException
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/**
 * JVM implementation of [SharePort].
 *
 * Desktop has no system-wide "share sheet": `Desktop.Action.MAIL` opens a mail
 * composer, which is not a share, and `browse` opens a browser at a URL, which is
 * not a share either. So the one thing the desktop really has is the clipboard, and
 * the text goes there.
 *
 * The clipboard is the fallback, and it is said out loud: the outcome is
 * [ShareOutcome.CopiedToClipboard], so the caller can tell the user the text is on
 * the clipboard instead of pretending a share sheet opened. The old version opened a
 * `mailto:` composer and swallowed the failure, so the action looked like it had
 * worked and the user got a mail window they never asked for.
 *
 * @param copyToClipboard how the text reaches the clipboard. A parameter so that the
 *   outcome can be tested without a desktop session: the headless case is the one
 *   that has to be right, and it cannot be produced by a test that needs a screen.
 */
class JvmSharePort(
    private val copyToClipboard: (String) -> Unit = { text ->
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    },
) : SharePort {
    override fun shareText(
        title: String,
        text: String,
    ): ShareOutcome =
        try {
            copyToClipboard(text)
            ShareOutcome.CopiedToClipboard
        } catch (failure: HeadlessException) {
            // There is no display, so there is no clipboard either. Nothing was
            // shared, and the caller is told so rather than left guessing.
            ShareOutcome.Unsupported
        } catch (failure: IllegalStateException) {
            // The clipboard exists but is not available — another application holds
            // it, or the desktop session is locked. The text is still the user's;
            // it simply did not reach the clipboard.
            ShareOutcome.Failed(failure.message ?: "The clipboard is not available")
        } catch (failure: RuntimeException) {
            ShareOutcome.Failed(failure.message ?: "The text could not be copied")
        }
}
