package com.singularity.todo.update

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.config.RemoteConfigSnapshot
import com.singularity.todo.core.config.UpdateStoreType
import com.singularity.todo.core.config.UpdateTarget
import com.singularity.todo.core.config.resolveUpdateTarget

private const val RELEASES_URL = "https://github.com/gazon1/sing/releases"

/**
 * Coordinates update offers across different app stores.
 *
 * Observes [RemoteConfigPort.observe] for [RemoteConfigSnapshot.updatePriority].
 * When the priority threshold is met and cooldown has expired, delegates to the
 * appropriate [UpdateStorePort] implementation based on
 * [RemoteConfigSnapshot.updateStoreType].
 *
 * For priority ≥ [SHOW_IMMEDIATELY_THRESHOLD]: immediate offer regardless of cooldown.
 * For priority < [SHOW_IMMEDIATELY_THRESHOLD]: cooldown of [COOLDOWN_DAYS] days applies.
 *
 * Call [tryOfferUpdate] from [Activity.onResume][android.app.Activity.onResume].
 *
 * ## Store selection
 * - [UpdateStoreType.GOOGLE_PLAY] → [GooglePlayUpdateStore]
 * - [UpdateStoreType.RUSTORE] → [RuStoreUpdateStore] (SDK stub; falls back to browser)
 * - [UpdateStoreType.SAMSUNG] → [DirectUrlUpdateStore] (browser fallback until SDK added)
 * - [UpdateStoreType.DIRECT_URL] → [DirectUrlUpdateStore] using [RemoteConfigSnapshot.updateStoreUrl]
 *
 * This build is the GitHub Releases sideload channel, so a default
 * `GOOGLE_PLAY` config whose Play update check finds nothing falls back to the
 * releases page. It must not silently suppress the offer for an APK that Play
 * did not install. A Play-distributed build can pass no sideload URL and keeps
 * the previous behavior.
 */
class AppUpdateGate(
    private val googlePlayStore: GooglePlayUpdateStore,
    private val ruStore: RuStoreUpdateStore,
    private val directUrlStore: DirectUrlUpdateStore,
    private val remoteConfigPort: RemoteConfigPort,
    private val prefs: AppUpdatePrefs,
    private val sideloadUpdateUrl: String? = RELEASES_URL,
) {
    companion object {
        const val SHOW_IMMEDIATELY_THRESHOLD = 4
        const val COOLDOWN_DAYS = 7L
    }

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Checks the store and offers an update if appropriate.
     *
     * Must be called on the main thread. Internally uses [Handler.post] to
     * ensure the check runs on the main looper. For background callers, wrap
     * with `Dispatchers.Main.immediate` to avoid an extra dispatch.
     */
    fun tryOfferUpdateOnMain(activity: Activity) {
        handler.post {
            val offered = checkAndOfferUpdate(activity)
            if (offered) prefs.recordUpdateOffered()
        }
    }

    private fun checkAndOfferUpdate(activity: Activity): Boolean {
        val snapshot = remoteConfigPort.observe().value
        val priority = snapshot.updatePriority ?: return false

        val selected = selectStore(snapshot, activity)

        val daysSinceLastOffer = prefs.daysSinceLastOffer()
        val isImmediate = priority >= SHOW_IMMEDIATELY_THRESHOLD
        val isCooldownExpired = daysSinceLastOffer >= COOLDOWN_DAYS

        if (!isImmediate && !isCooldownExpired) return false

        // Direct URL offers have no programmatic availability check. Google Play
        // reaches this point only when it really has an update.
        if (!selected.isAvailable && selected.isPlayStore) return false

        return selected.store.offerUpdate(activity)
    }

    private data class SelectedStore(val store: UpdateStorePort, val isPlayStore: Boolean, val isAvailable: Boolean)

    private fun selectStore(
        snapshot: RemoteConfigSnapshot,
        activity: Activity,
    ): SelectedStore {
        val googlePlayAvailable =
            snapshot.updateStoreType == UpdateStoreType.GOOGLE_PLAY &&
                googlePlayStore.isUpdateAvailable(activity)
        return when (
            val target =
                resolveUpdateTarget(
                    snapshot = snapshot,
                    googlePlayUpdateAvailable = googlePlayAvailable,
                    sideloadFallbackUrl = sideloadUpdateUrl,
                    defaultDirectUrl = RELEASES_URL,
                )
        ) {
            UpdateTarget.GooglePlay -> {
                SelectedStore(googlePlayStore, true, googlePlayAvailable)
            }

            UpdateTarget.RuStore -> {
                SelectedStore(ruStore, false, false)
            }

            is UpdateTarget.DirectUrl -> {
                if (target.url == sideloadUpdateUrl && target.url == RELEASES_URL) {
                    SelectedStore(directUrlStore, false, false)
                } else {
                    SelectedStore(
                        DirectUrlUpdateStore(activity.applicationContext, target.url),
                        isPlayStore = false,
                        isAvailable = false,
                    )
                }
            }
        }
    }
}
