package com.singularity.todo.update

import android.util.Log
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.config.RemoteConfigSnapshot
import com.singularity.todo.core.config.UpdateStoreType
import com.singularity.todo.core.config.UpdateTarget
import com.singularity.todo.core.config.resolveUpdateTarget
import com.singularity.todo.core.observability.CrashReportingPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

private const val RELEASES_URL = "https://github.com/gazon1/sing/releases"
private const val TAG = "AppUpdateGate"

/**
 * Coordinates update offers across different app stores.
 *
 * Observes [RemoteConfigPort.observe] for [RemoteConfigSnapshot.updatePriority].
 * When the priority threshold is met and cooldown has expired, delegates to the
 * appropriate store based on [RemoteConfigSnapshot.updateStoreType].
 *
 * For priority ≥ [SHOW_IMMEDIATELY_THRESHOLD]: immediate offer, without waiting out
 * the cooldown — but not without waiting out the session (see below).
 * For priority < [SHOW_IMMEDIATELY_THRESHOLD]: cooldown of [COOLDOWN_DAYS] days applies.
 *
 * Call [tryOfferUpdate] from [android.app.Activity.onResume].
 *
 * ## Store selection
 * - [UpdateStoreType.GOOGLE_PLAY] → Google Play, through [PlayUpdateClient] and [PlayUpdateHost]
 * - [UpdateStoreType.RUSTORE] → [RuStoreUpdateStore] (SDK stub; falls back to browser)
 * - [UpdateStoreType.SAMSUNG] → [DirectUrlStore] (browser fallback until SDK added)
 * - [UpdateStoreType.DIRECT_URL] → [DirectUrlStore] using [RemoteConfigSnapshot.updateStoreUrl]
 *
 * This build is the GitHub Releases sideload channel, so a default
 * `GOOGLE_PLAY` config whose Play update check finds nothing falls back to the
 * releases page. It must not silently suppress the offer for an APK that Play
 * did not install. A Play-distributed build can pass no sideload URL and keeps
 * the previous behavior; a build that carries one and was installed by Play
 * all the same is a Play build too, and the package manager is what says so.
 *
 * ## What the offer costs
 *
 * The cooldown is recorded when an offer was actually made — the Play dialog
 * was shown, or the page was opened. A check that found nothing and a check
 * that failed leave the cooldown alone, and so does a flow that never got as
 * far as a dialog. A dialog the user *refused* is an offer that was made:
 * the user saw it, and asking again on the next resume is the re-prompt loop
 * the cooldown exists to prevent.
 *
 * The cooldown counts days, and days are not the only thing that keeps a
 * second dialog away. An offer that was made in this session is not made
 * again in this session, and an offer that is on the screen right now is not
 * joined by a second one. The priority that asks for the dialog to appear
 * without waiting out the cooldown does not override either: it says "do not
 * wait seven days", not "ask the user who has just closed the dialog again".
 */
class AppUpdateGate(
    private val playClient: PlayUpdateClient,
    private val ruStore: UpdateStorePort,
    private val directUrlStore: DirectUrlStore,
    private val remoteConfigPort: RemoteConfigPort,
    private val cooldown: UpdateCooldown,
    private val installSource: InstallSourcePort,
    private val crashReporter: CrashReportingPort,
    private val scope: CoroutineScope,
    private val sideloadUpdateUrl: String? = RELEASES_URL,
) {
    companion object {
        const val SHOW_IMMEDIATELY_THRESHOLD = 4
        const val COOLDOWN_DAYS = 7L

        /**
         * The issue key a failed Play check is grouped under.
         *
         * A fixed literal, never the exception's message or type: the key is
         * transmitted off-device, and the stack trace is what tells two
         * failures apart.
         */
        const val PLAY_CHECK_FAILED_ISSUE_KEY = "update.play_check_failed"
    }

    /**
     * Whether the first failed Play check was already reported.
     *
     * The check is retried on every resume, and the sideload build's check
     * fails on every single one of them. One report per process is what
     * makes the failure visible without turning every resume into an event
     * in the dashboard.
     */
    private val failedCheckReported = AtomicBoolean(false)

    /**
     * Whether an offer is on the screen right now.
     *
     * Play's dialog is its own Activity, and this app's Activity resumes the
     * moment the dialog is dismissed — which is before Play has answered
     * with the user's choice. The resume asks for an update again, and the
     * answer to the first offer has not arrived yet. The flag closes that
     * window: while an offer is in flight, no second one starts.
     */
    private val offerInFlight = AtomicBoolean(false)

    /**
     * Whether an offer was already made in this session.
     *
     * The cooldown is stored in preferences and counts days; this counts the
     * session. An offer the user has already seen is not put in front of them
     * again while the app is running — not by the seven-day cooldown, and not
     * by the priority that skips it.
     */
    private val offerMadeThisSession = AtomicBoolean(false)

    /**
     * Checks the store and offers an update if appropriate.
     *
     * Returns true when an offer was actually made — the Play dialog was
     * shown, or the page was opened. A refused dialog is an offer that was
     * made; a flow that never started is not.
     *
     * The work is asynchronous: the Play check is a Task, and a Task that has
     * not answered yet is not a store that has nothing to offer. The scope
     * runs on the main thread, so the update flow is launched from the thread
     * Play requires, and the caller is not blocked while Play thinks.
     */
    fun tryOfferUpdate(play: PlayUpdateHost) {
        scope.launch { checkAndOfferUpdate(play) }
    }

    internal suspend fun checkAndOfferUpdate(play: PlayUpdateHost): Boolean {
        val snapshot = remoteConfigPort.observe().value
        val state = readPlayState(snapshot)

        if (state?.downloadCompleted == true) {
            // The update finished downloading while the app was away. Asking
            // Play to complete it is what lets the user install it.
            //
            // This happens before the priority and the cooldown are read: a
            // finished download is not a new offer, it is the end of one the
            // user already accepted. Gating it on the priority would leave a
            // downloaded update uninstalled for as long as the priority was
            // low, and the second dialog would only compete with the
            // install prompt for the same attention.
            playClient.completeDownloadedUpdate()
            return false
        }

        return if (mayOffer(snapshot)) offerUpdate(snapshot, state, play) else false
    }

    /**
     * Whether the snapshot allows a new offer at all.
     *
     * Three things say no: the configuration names no priority, the user has
     * already been asked in this session, and the cooldown is still running
     * and the priority is not the immediate one.
     */
    private fun mayOffer(snapshot: RemoteConfigSnapshot): Boolean {
        val priority = snapshot.updatePriority ?: return false

        // The user has already been asked in this session. The cooldown below
        // would keep them away for seven days, but the priority that skips the
        // cooldown would put the dialog in front of them again — and the
        // dialog is what they have just closed.
        if (offerMadeThisSession.get()) return false

        val isImmediate = priority >= SHOW_IMMEDIATELY_THRESHOLD
        val isCooldownExpired = cooldown.daysSinceLastOffer() >= COOLDOWN_DAYS
        return isImmediate || isCooldownExpired
    }

    /**
     * Puts the offer in front of the user, through the store the snapshot
     * names.
     *
     * Returns true when the offer was made — the Play dialog was shown, or
     * the page was opened.
     */
    private suspend fun offerUpdate(
        snapshot: RemoteConfigSnapshot,
        state: PlayUpdateState?,
        play: PlayUpdateHost,
    ): Boolean {
        // One offer at a time. The check that comes back while the dialog is
        // on the screen finds the flag taken and offers nothing.
        if (!offerInFlight.compareAndSet(false, true)) return false
        return try {
            offerUpdateOnce(snapshot, state, play)
        } finally {
            offerInFlight.set(false)
        }
    }

    /**
     * Puts the offer in front of the user, through the store the snapshot
     * names. The caller holds the in-flight flag.
     */
    private suspend fun offerUpdateOnce(
        snapshot: RemoteConfigSnapshot,
        state: PlayUpdateState?,
        play: PlayUpdateHost,
    ): Boolean {
        // Direct URL offers have no programmatic availability check. Google Play
        // reaches this point only when it really has an update.
        val playAvailable = state != null && state.updateAvailable && state.flexibleAllowed
        return when (
            val target =
                resolveUpdateTarget(
                    snapshot = snapshot,
                    googlePlayUpdateAvailable = playAvailable,
                    sideloadFallbackUrl = sideloadUpdateUrl,
                    defaultDirectUrl = RELEASES_URL,
                )
        ) {
            UpdateTarget.GooglePlay -> {
                // A Play build with no update has nothing to offer, and a
                // destroyed Activity cannot host the flow.
                if (!playAvailable || !play.isAlive) return false
                when (play.startUpdateFlow()) {
                    // An acceptance is an offer that was made, and so is a
                    // refusal: the dialog was in front of the user either
                    // way, and asking again on the next resume is the
                    // re-prompt loop the cooldown exists to prevent.
                    PlayUpdateFlowResult.Accepted -> recordOfferMade()

                    PlayUpdateFlowResult.Declined -> recordOfferMade()

                    // The flow never started — nothing was shown, so nothing
                    // is owed a cooldown.
                    PlayUpdateFlowResult.Failed -> false
                }
            }

            UpdateTarget.RuStore -> {
                ruStore.offerUpdate().also { if (it) recordOfferMade() }
            }

            is UpdateTarget.DirectUrl -> {
                directUrlStore.open(target.url).also { if (it) recordOfferMade() }
            }
        }
    }

    /**
     * Records that the user was shown an offer.
     *
     * The cooldown is written at the moment the offer was made — the dialog
     * was on the screen, or the page was opened — and not when the check that
     * led to it returned.
     */
    private fun recordOfferMade(): Boolean {
        offerMadeThisSession.set(true)
        cooldown.recordUpdateOffered()
        return true
    }

    /**
     * The state Play reports, or null when the check failed.
     *
     * Play is asked whatever store the configuration names. The store type
     * says where a *new* offer goes; it does not say whether the offer the
     * user already accepted can be finished. A flexible update that Play has
     * downloaded has to be completed, or the user can never install it — and
     * the build that downloaded it is a build Play installed, whatever the
     * configuration points at today.
     *
     * A failed check is not an answer of "no update": it is reported and
     * logged, and the next resume checks again. The sideload build still
     * falls back to the releases page, because Play cannot see an update for
     * an APK it did not install — that fallback is the channel's behaviour,
     * not a reading of the failed Task.
     */
    @Suppress("TooGenericExceptionCaught") // Play answers with a Task, and a Task can fail with anything
    private suspend fun readPlayState(snapshot: RemoteConfigSnapshot): PlayUpdateState? =
        try {
            playClient.updateState()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportFailedCheck(e, snapshot)
            null
        }

    /**
     * Makes a failed Play check visible, and says how loud it is.
     *
     * ## The failure reaches crash-reporting in every build
     *
     * The log level below is chosen by whether Play could have answered, and
     * in the shipped build the answer is "no": the build carries a sideload
     * fallback URL, so the level is the debug one — and the failure that
     * matters would have gone nowhere but a debug line. A failure nobody can
     * see is a failure nobody fixes, so the report does not depend on the
     * channel: it is made once per process, and the crash-reporting sink
     * groups it under one issue key.
     *
     * Once, not every time: the check is retried on every resume, and the
     * sideload build's check fails on every one of them. A stack trace per
     * resume is the noise that hides the failures worth reading — and the
     * first one is enough to say that the check does not answer.
     *
     * ## The log line keeps its level
     *
     * A build that Play did not install has no Play state at all, and a
     * channel that is not Play does not read one. That is not a failure worth
     * a warning on every resume — the question is asked because a download
     * Play made has to be completable whatever the channel says today.
     */
    private fun reportFailedCheck(
        error: Throwable,
        snapshot: RemoteConfigSnapshot,
    ) {
        if (failedCheckReported.compareAndSet(false, true)) {
            crashReporter.report(error, PLAY_CHECK_FAILED_ISSUE_KEY)
        }
        if (playCouldHaveAnswered(snapshot)) {
            Log.w(TAG, "The Google Play update check failed — it is retried on the next resume", error)
        } else {
            Log.d(TAG, "Google Play cannot answer for this build — there is no Play state")
        }
    }

    /**
     * Whether Play was the channel that could have answered.
     *
     * Two things have to hold: the configuration names Play as the channel a
     * new offer goes to, and this is a build that Play installed.
     *
     * The second is a fact about the build, and the package manager is what
     * knows it. The sideload fallback URL is not that fact: a build can carry
     * a fallback URL and still have been installed by Play, and a build with
     * no fallback URL is a Play build by configuration. So the URL is a way
     * of saying "this build expects to fall back", and the install source is
     * a way of saying "Play installed it" — and only the second one answers
     * the question. A build that Play did not install has no Play state, its
     * check fails on every resume, and that is not a failure to warn about.
     */
    internal fun playCouldHaveAnswered(snapshot: RemoteConfigSnapshot): Boolean {
        if (snapshot.updateStoreType != UpdateStoreType.GOOGLE_PLAY) return false
        // A build with no sideload fallback is a Play build by configuration.
        if (sideloadUpdateUrl == null) return true
        // Otherwise the build itself is the only thing that can say.
        return installSource.installedByPlay()
    }
}
