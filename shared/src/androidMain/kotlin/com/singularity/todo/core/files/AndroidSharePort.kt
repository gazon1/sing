package com.singularity.todo.core.files

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent

/**
 * Android implementation of [SharePort] — `ACTION_SEND` with `text/plain` behind a
 * system chooser.
 *
 * The chooser is mandatory here rather than an optimisation: `startActivity` on a bare
 * `ACTION_SEND` resolves against whichever app the system picks, which varies by OEM and
 * Android version. `createChooser` makes the user the chooser, which is both predictable
 * and what a "Share" affordance is expected to look like.
 */
class AndroidSharePort(private val context: Context) : SharePort {
    override fun shareText(
        title: String,
        text: String,
    ): ShareOutcome {
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra(Intent.EXTRA_SUBJECT, title)
            }
        val chooser = Intent.createChooser(send, title)
        // Launched from a Composable, so the caller is (transitively) an Activity and the
        // share lands in the back stack when the target app finishes.
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(chooser)
            // The system took the handoff. Whether any app ever delivers the text
            // is not something this process can know, and the message the user
            // sees says so.
            ShareOutcome.Shared
        } catch (_: ActivityNotFoundException) {
            // No app claims text/plain — on a stock device this is near-impossible, but a
            // stripped AOSP image or work profile can get here. Reporting false lets the
            // caller show a message instead of crashing.
            ShareOutcome.Unsupported
        } catch (failure: SecurityException) {
            // The chooser was refused by the platform — a locked-down profile, a
            // missing permission, a policy that forbids handing text out. The caller
            // is told what happened rather than left with a share that did nothing.
            ShareOutcome.Failed(reasonOf(failure, "The system refused the share"))
        } catch (failure: RuntimeException) {
            // Any other failure of the platform's own handoff — a window that cannot
            // host the chooser, a device in a state the chooser cannot be shown in —
            // is a share that did not happen. The port promises an outcome, so the
            // failure is the outcome: it is reported to the caller that is waiting
            // for a message to show, rather than thrown at it.
            //
            // An `Error` is not caught: a failure of that kind is not something the
            // process can be expected to keep running through, and pretending
            // otherwise would hide it.
            ShareOutcome.Failed(reasonOf(failure, "The system could not share the text"))
        }
    }

    /**
     * What the user is told when the handoff failed.
     *
     * The reason the platform gave is kept whenever there is one: a share that
     * failed for a reason nobody can read is a share nobody can act on. When the
     * failure has no words of its own, the fallback says what happened.
     */
    private fun reasonOf(
        failure: Throwable,
        fallback: String,
    ): String = failure.message?.takeIf { it.isNotBlank() } ?: fallback
}
