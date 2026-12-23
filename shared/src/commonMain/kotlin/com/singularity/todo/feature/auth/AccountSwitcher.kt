package com.singularity.todo.feature.auth

import com.singularity.todo.core.auth.AuthDomain
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.original
import com.singularity.todo.core.error.runCatchingResult
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.SyncOutcome
import com.singularity.todo.core.sync.SyncRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Replacing the signed-in account: deliver, then sign in, then erase.
 *
 * ## Why this is a separate entry point and not a flag on sign-out
 *
 * Signing out keeps local data. Switching accounts erases it. Those are opposite
 * outcomes of the same gesture, and folding them into one method with a boolean would
 * make the destructive one reachable by a caller that thought it was doing the safe one
 * — which is the same reason `signOut` has no parameters here at all.
 *
 * The two live on different objects for the same reason: `signOut` is a verb of
 * [AuthRepository], and this one is not, because it needs three collaborators that
 * repository has no business holding.
 *
 * ## The order, and why erasing first is not an option
 *
 * The departing account's queued work is the user's unsent edits. Erasing first would
 * destroy them locally before anything had sent them, and no later cycle could recover
 * them — they only ever existed on this device. So the queue goes out first, under the
 * departing account's own session, and only a delivery that did not fail is followed by
 * the rest of the switch.
 *
 * ## The sign-in comes before the erase
 *
 * The erase is irreversible and the sign-in is not. A wrong password, a provider that is
 * down, a network that is not there — any of them can make the sign-in fail, and a
 * sign-in that failed *after* the erase left the user signed in to their old account
 * with its data gone: the account they were using, emptied, and nothing to go back to.
 * So the provider is asked whether the new credentials are good before anything is
 * destroyed.
 *
 * The format check that precedes the switch is not a substitute for that. It proves the
 * address looks like an address and the password looks like a password; it cannot prove
 * that the password opens an account, that the account exists, or that the provider can
 * be reached. Only the sign-in can prove those, so only the sign-in may stand between
 * the user and the erase.
 *
 * The order is therefore delivery, sign-in, erase — and not sign-in, delivery, erase:
 * the queued work belongs to the departing account and has to go out under the session
 * that owns it, and a session that has already been replaced cannot send it.
 *
 * ## The cycle is held still for the whole of it
 *
 * The delivery, the erase and the sign-in are one operation, and a sync cycle that
 * runs in the middle of it undoes the erase. The cycle that was already running when
 * the switch started is not the only one: a request that arrives during a cycle leaves
 * a follow-up behind it, and that follow-up runs while — or after — the erase. A cycle
 * that runs after the erase reads the incarnation the erase has just rotated, so the
 * guard that rejects work captured before the erase does not reject it, and the
 * departing account's documents come back.
 *
 * So the whole operation runs inside the sync layer's barrier, which holds the cycle
 * still until the operation is over. The barrier is not a lock around this class: it is
 * the gate the sync cycle itself goes through, so every other caller of the cycle — the
 * periodic driver, the pull-to-refresh gesture, the background job — is held by it too.
 *
 * ## When the switch is refused
 *
 * A refused switch is the common case on a plane: there is no network, the provider
 * cannot be reached, or the password is wrong. Every one of those is a refusal, and a
 * refusal leaves the device as it was — signed in to the same account, with the same
 * local data — because the erase is the last step and it only runs once the sign-in has
 * succeeded.
 *
 * The one failure that is not a clean refusal is the erase itself. The sign-in has
 * already happened by then, so the device is signed in to the new account and the
 * departing account's rows are still on disk. That is reported as a failure whose
 * message says what is true, and the transaction that removes the rows rolls back, so
 * nothing is half erased.
 *
 * See `2026-10-05-switching-users-delivers-then-erases-the-departing-user` and
 * `2026-12-23-the-switch-signs-in-before-it-erases`.
 *
 * @param progress what the switch is doing, so a slow step cannot be mistaken for a
 * hang. See [SwitchStep].
 */
class AccountSwitcher(
    private val authRepository: AuthRepository,
    private val syncRepository: SyncRepository,
    private val resolver: OwnerRowIdResolver,
    private val eraser: OwnerScopedEraser,
    private val calculator: OwnerCountsCalculator,
) {
    private val _progress = MutableStateFlow<SwitchStep>(SwitchStep.Idle)
    val progress: StateFlow<SwitchStep> = _progress.asStateFlow()

    /**
     * Signs [email] in, replacing the current account and erasing the one it replaces.
     *
     * Nothing is erased unless the departing account's queued work has been delivered
     * **and** the provider has accepted the new credentials. Every failure before the
     * erase leaves the device exactly as it was, still signed in to the same account with
     * the same local data.
     *
     * The erase itself can fail, and that failure is not clean: the sign-in has already
     * happened by then, so the device is signed in to the new account while the
     * departing account's rows are still there. The operation reports a failure and says
     * so — the erase runs in one transaction, so a failure leaves nothing half erased.
     */
    suspend fun switchTo(
        email: String,
        password: String,
    ): Result<Unit> {
        val departing = (authRepository.currentSession.value as? Session.SignedIn)?.userId
        if (departing == null) {
            return Result.failure(
                AppError.Validation(
                    "Switching accounts requires a signed-in account to replace",
                    code = "auth.switch_not_signed_in",
                ),
            )
        }

        // Each step is a separate function so that the sequence reads top to bottom and
        // the early return lives in one place per step rather than in the middle of the
        // one that follows it. The order is the design: credentials, then delivery, then
        // the new session, then the erase — and the delivery, the sign-in and the erase
        // happen with the sync cycle held still.
        //
        // `fold` rather than `mapCatching`: the chain has to short-circuit on failure,
        // so a step that did not happen cannot have the next one run after it, and it has
        // to let a cancellation travel on. `mapCatching` catches a cancellation and
        // reports it as a refusal, which is a lie about why the switch did not happen.
        val outcome =
            validateCredentials(email, password).fold(
                onSuccess = { runExclusiveSwitch(departing, email, password) },
                onFailure = { Result.failure(it) },
            )

        return outcome.fold(
            onSuccess = {
                _progress.value = SwitchStep.Done
                Result.success(Unit)
            },
            onFailure = { refuse(it.toAppError()) },
        )
    }

    /**
     * Checks the shape of the credentials before the switch starts.
     *
     * This is a cheap local check, not an authentication: it rejects an address that is
     * not an address and a password that cannot be one, without a round trip. What
     * protects the departing account's data is the sign-in that comes later — this check
     * only keeps nonsense off the network.
     */
    private fun validateCredentials(
        email: String,
        password: String,
    ): Result<Unit> {
        _progress.value = SwitchStep.CheckingCredentials
        return runCatchingResult {
            AuthDomain.validateEmail(email)
            AuthDomain.validatePassword(password)
        }
    }

    /**
     * The switch, with the sync cycle held still.
     *
     * The barrier delivers the departing account's queued work under the session that
     * owns it, and then keeps the cycle still while the new account is signed in and the
     * departing one is erased. The delivery is the step that cannot be reordered —
     * erasing first would destroy edits that exist nowhere but this device — and the
     * sign-in cannot be moved after the erase, because the erase cannot be undone and the
     * sign-in can fail. The barrier is what keeps a cycle from running between the
     * delivery and the erase.
     */
    private suspend fun runExclusiveSwitch(
        departing: UserId,
        email: String,
        password: String,
    ): Result<Unit> {
        _progress.value = SwitchStep.Delivering(departing)
        return syncRepository.withExclusiveCycle { delivery ->
            val failure = switchDeliveryFailure(delivery)
            if (failure != null) {
                Result.failure(failure)
            } else {
                // Sign in before erasing. The erase is the only irreversible step, and a
                // sign-in that failed after it left the user signed in to their old
                // account with its data gone. The owner to erase was captured before the
                // sign-in, because afterwards the current session is the *new* account
                // and reading it would erase the wrong one.
                signIn(email, password).fold(
                    onSuccess = { erase(departing) },
                    onFailure = { Result.failure(it) },
                )
            }
        }
    }

    /**
     * The erase, and the one failure that means the switch is only half done.
     *
     * The sign-in has already happened by the time this runs, so a failure here is not
     * "the switch did not happen": the device is signed in to the new account and the
     * departing account's rows are still on disk. The message says exactly that, because
     * a message claiming the user was still signed in to the old account would be false.
     */
    private suspend fun erase(departing: UserId): Result<Unit> {
        val resolved = resolver.resolve(departing)
        val (_, eraseCounts) = calculator.compute(resolved)
        _progress.value = SwitchStep.Erasing(departing, eraseCounts)
        // `erase` returns counts and throws; the trailing `Unit` is what keeps this a
        // `Result<Unit>` step rather than a `Result<EraseCounts>` one, so the chain
        // below does not have to know what was removed.
        return runCatchingResult {
            eraser.erase(resolved)
            Unit
        }.fold(
            onSuccess = { Result.success(Unit) },
            onFailure = { failure -> Result.failure(cleanupFailure(failure)) },
        )
    }

    /**
     * The failure of the erase, said in terms of what is true afterwards.
     *
     * The cause is the original throwable rather than the [AppError] the run captured it
     * in, so the stack trace of the transaction that failed is the one a crash report
     * reads.
     */
    private fun cleanupFailure(failure: Throwable): AppError =
        AppError.Persistence(
            message =
                "Signed in to the new account, but the previous account's local data could not be removed",
            code = "auth.switch_cleanup_failed",
            cause = (failure as? AppError)?.original() ?: failure,
        )

    /**
     * `getOrThrow()` is what makes this a step rather than a no-op.
     *
     * `runCatchingResult` only catches a *thrown* throwable. Wrapping a call that
     * returns `Result<Unit>` gives `Result<Result<Unit>>`: the inner failure is a
     * successful block returning a failed value, so the chain would sail through it and
     * report the whole switch as done — with nobody signed in and the departing
     * account's data still on disk. Throwing first is what turns the inner failure into
     * a real one.
     */
    private suspend fun signIn(
        email: String,
        password: String,
    ): Result<Unit> {
        _progress.value = SwitchStep.SigningIn
        return runCatchingResult { authRepository.signIn(email, password).getOrThrow() }
    }

    /** Records a refusal so a screen can show it rather than spin. */
    private fun refuse(reason: AppError): Result<Unit> {
        _progress.value = SwitchStep.Refused(reason)
        return Result.failure(reason)
    }

    /**
     * Whether a cycle leaves the departing account with nothing unsent.
     *
     * `null` means "delivered": the outcome is a failure to read rather than a statement
     * that everything reached the server, which is what [SyncOutcome.Failure] and a
     * failed `Result` both are. A discarded push response counts as not delivered —
     * `PushSummary.discarded` is work this account has not seen acknowledged, and
     * erasing the rows would lose it.
     */
    private fun switchDeliveryFailure(outcome: SyncOutcome): AppError? =
        when (outcome) {
            // The cycle never ran — a local read failed. Nothing was sent, so nothing may
            // be erased.
            is SyncOutcome.CouldNotStart -> {
                outcome.error
            }

            // No cycle ran and none will: no active sync scope or the coordinator is closed.
            // Also nothing sent.
            is SyncOutcome.NothingToDo -> {
                AppError.Unknown(
                    "Sync is not running, so the queued changes were not sent",
                    code = "auth.switch_delivery_skipped",
                )
            }

            is SyncOutcome.Completed -> {
                val push =
                    outcome.push.getOrElse {
                        return AppError.Network(
                            "The queued changes could not be sent before switching accounts",
                            code = "auth.switch_delivery_failed",
                        )
                    }
                if (push.failed > 0) {
                    AppError.Network(
                        "${push.failed} queued change(s) could not be sent before switching accounts",
                        code = "auth.switch_delivery_failed",
                    )
                } else if (push.pending > 0) {
                    AppError.Network(
                        "${push.pending} change(s) remain unsent before switching accounts",
                        code = "auth.switch_delivery_failed",
                    )
                } else if (push.discarded > 0) {
                    AppError.Network(
                        "${push.discarded} queued change(s) were not acknowledged before switching accounts",
                        code = "auth.switch_delivery_discarded",
                    )
                } else {
                    null
                }
            }
        }
}

/** What a switch is doing right now, for the UI to show rather than a spinner. */
sealed interface SwitchStep {
    data object Idle : SwitchStep

    /** Validating the incoming credentials, before anything irreversible. */
    data object CheckingCredentials : SwitchStep

    /** Sending the departing account's queued work. */
    data class Delivering(val owner: UserId) : SwitchStep

    /** Removing the departing account's local rows. */
    data class Erasing(val owner: UserId, val counts: EraseCounts) : SwitchStep

    data object SigningIn : SwitchStep

    data object Done : SwitchStep

    /**
     * The switch did not complete, and why.
     *
     * A state rather than a thrown error because the refusal is an ordinary outcome — a
     * device with no network is the common case — and a screen that has to render it is
     * better served by a value it can draw than by an exception it has to catch.
     *
     * Most refusals leave the device exactly as it was: signed in to the same account,
     * with the same local data. One does not — the erase can fail after the sign-in has
     * succeeded, and then the device is signed in to the new account while the departing
     * account's rows are still there. The reason carries that distinction, so a screen
     * that renders it says what is true.
     */
    data class Refused(val reason: AppError) : SwitchStep
}

/** [AppError] from a throwable, matching the auth repository's own mapping. */
private fun Throwable.toAppError(): AppError =
    this as? AppError ?: AppError.Unknown(message ?: "unknown", code = "auth.switch_failed")
